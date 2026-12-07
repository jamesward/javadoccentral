import com.jamesward.zio_mavencentral.MavenCentral
import zio.*
import zio.concurrent.ConcurrentMap
import zio.http.*
import zio.http.Header.Authorization
import zio.json.{DecoderOps, JsonCodec}
import zio.schema.*
import zio.schema.annotation.*

object SymbolSearch:

  import MavenCentral.MavenCentralRepo

  /** Artifacts being indexed right now, so concurrent requests for one artifact index it once. */
  case class SymbolSearchGuard(active: ConcurrentMap[MavenCentral.GroupArtifact, Unit])

  case class InferenceError(message: String)
  case class SearchError(message: String)

  // for deserializing inference responses
  given JsonCodec[MavenCentral.GroupArtifact] = zio.schema.codec.JsonCodec.jsonCodec(MavenCentral.GroupArtifact.schema)

  case class Message(role: String = "user", content: String) derives Schema

  case class InferenceRequest(model: String, messages: List[Message]) derives Schema

  case class MessageChoice(
    index: Int,
    message: Message,
    @fieldName("finish_reason") finishReason: String
  ) derives Schema

  case class MessageUsage(
    @fieldName("prompt_tokens") promptTokens: Int,
    @fieldName("completion_tokens") completionTokens: Int,
    @fieldName("total_tokens") totalTokens: Int
  ) derives Schema

  case class MessageResponse(
    id: String,
    `object`: String,
    created: Int,
    model: String,
    choices: List[MessageChoice],
    usage: MessageUsage
  ) derives Schema

  trait HerokuInference:
    def req(prompt: String): ZIO[Client & Scope, Throwable, Response]

  object HerokuInference:
    case class Live(inferenceUrl: String, inferenceKey: String, inferenceModelId: String) extends HerokuInference:
      private val url = URL.decode(inferenceUrl).getOrElse(throw new RuntimeException("invalid inference url"))

      def req(prompt: String): ZIO[Client & Scope, Throwable, Response] =
        val inferenceRequest = InferenceRequest(inferenceModelId, List(Message(content = prompt)))
        ZIO.serviceWithZIO[Client]:
          _.addHeader(Authorization.Bearer(token = inferenceKey)).url(url).post("/v1/chat/completions")(Body.json(inferenceRequest))

  val herokuInferenceLayer: ZLayer[Any, Throwable, HerokuInference] =
    ZLayer.fromZIO:
      for
        inferenceUrl     <- requiredEnv("INFERENCE_URL")
        inferenceKey     <- requiredEnv("INFERENCE_KEY")
        inferenceModelId <- requiredEnv("INFERENCE_MODEL_ID")
      yield HerokuInference.Live(inferenceUrl, inferenceKey, inferenceModelId)

  private def requiredEnv(name: String): Task[String] =
    ZIO.systemWith(_.env(name)).map(_.filter(_.nonEmpty)).someOrFail(new RuntimeException(s"$name env var not set"))

  // todo: heroku inference structured output??
  def aiSearch(symbol: String): ZIO[HerokuInference & Client & Scope, InferenceError, Set[MavenCentral.GroupArtifact]] =
    val prompt =
      s"""List the most probable maven central artifacts that contain the symbol: `$symbol`
        |If you don't know the maven group id or artifact id, just return an empty list.
        |The response must be JSON structured in this format:
        |[
        |  {
        |    groupId: "the maven group id",
        |    artifactId: "the maven artifact id"
        |  }
        |]
        |""".stripMargin
    for
      resp   <- ZIO.serviceWithZIO[HerokuInference](_.req(prompt)).mapError(e => InferenceError(e.getMessage))
      _      <- failUnlessSuccess(resp)
      body   <- resp.body.asJson[MessageResponse].tapError: e =>
                  ZIO.logAnnotate(LogAnnotation("error", e.getMessage))(ZIO.logError("Failed to parse inference response"))
                .mapError(e => InferenceError(s"Failed to parse inference response: ${e.getMessage}"))
      choice <- ZIO.fromOption(body.choices.headOption).orElseFail(InferenceError("no llm messages found in response"))
    yield
      val workaroundForMarkdownContent = choice.message.content.replace("```json", "").replace("```", "").trim
      workaroundForMarkdownContent.fromJson[Set[MavenCentral.GroupArtifact]].getOrElse(Set.empty)

  private def failUnlessSuccess(resp: Response): IO[InferenceError, Unit] =
    if resp.status.isSuccess then ZIO.unit
    else
      resp.body.asString.mapError(e => InferenceError(e.getMessage)).flatMap: errorBody =>
        ZIO.fail(InferenceError(s"Inference request failed with status ${resp.status}: $errorBody"))

  /** How a symbol query was matched. */
  enum Match derives CanEqual:
    case Exact, Containing, Similar

  // Substring and similarity lookups can't use the trigram indexes below 3 characters.
  private val minFuzzyLength = 3
  private val similarLimit = 20

  private def lookup(tier: Match, symbol: String): ZIO[SymbolIndex, Throwable, Set[MavenCentral.GroupArtifact]] =
    val query = tier match
      case Match.Exact      => SymbolIndex.exact(symbol)
      case Match.Containing => SymbolIndex.containing(symbol)
      case Match.Similar    => SymbolIndex.similar(symbol, similarLimit)
    query.timed.tap: (duration, results) =>
      ZIO.logAnnotate(
        LogAnnotation("symbol", symbol),
        LogAnnotation("match", tier.toString),
        LogAnnotation("results", results.size.toString),
        LogAnnotation("durationMs", duration.toMillis.toString),
      )(ZIO.logInfo("Symbol search"))
    .map(_._2)

  /**
   * Resolving a query to artifacts (`search`), as a [[StateMachine]]:
   * {{{
   * Query ──name match──▶ Found
   *   └──▶ SymbolTiers ──▶ Found
   *         ├──▶ SymbolTiers (next tier)
   *         └──▶ NotIndexed ──AI search──▶ Found
   * }}}
   * Symbol tiers: names containing the query (any case) first, then close spellings. An
   * exact name match is always a containing match too, so stopping at exact matches would
   * hide other artifacts ("jev" is one artifact's `Mode.Jev` and part of other artifacts'
   * `JevJudge`). Queries too short for trigrams only match exactly. A dotted query is a
   * qualified name: when nothing contains it, the artifact is most likely not indexed yet,
   * so it goes to AI search (which indexes it) rather than to spelling matches of its last
   * segment (`zio.cache.Cache` → every `Cache`).
   *
   * A failing index lookup fails the search; there is deliberately no error edge from
   * `Query` / `SymbolTiers` to `NotIndexed`. AI search costs money per call, and an index
   * outage would send every query to it. Revisit if a cheap model handles AI search.
   * The name search (`byName`) runs the [[NameSearch]] machine inside its transition.
   */
  object Resolution:
    /** The query as typed: the machine's input. */
    case class Query(symbol: String)
    /** The symbol tiers not tried yet, in order: never empty (see [[tiersFor]]). */
    private case class SymbolTiers(symbol: String, tiers: ::[Match])
    /** Nothing in the index matches. */
    private case class NotIndexed(symbol: String)
    case class Found private[Resolution] (artifacts: Set[MavenCentral.GroupArtifact])

    private def byName(query: Query): ZIO[SymbolIndex, Throwable, Found | SymbolTiers] =
      searchGroupArtifacts(query.symbol).map: found =>
        if found.nonEmpty then Found(found) else tiersFor(query.symbol)

    /** The tiers for a symbol: the only way to make a `SymbolTiers`. */
    private def tiersFor(symbol: String): SymbolTiers =
      val trimmed = symbol.trim
      val tiers =
        if trimmed.length < minFuzzyLength then ::(Match.Exact, Nil)
        else if trimmed.contains('.') then ::(Match.Containing, Nil)
        else ::(Match.Containing, List(Match.Similar))
      SymbolTiers(symbol, tiers)

    private def bySymbol(tiers: SymbolTiers): ZIO[SymbolIndex, Throwable, Found | SymbolTiers | NotIndexed] =
      lookup(tiers.tiers.head, tiers.symbol).map: found =>
        if found.nonEmpty then Found(found)
        else tiers.tiers.tail match
          case next :: rest => SymbolTiers(tiers.symbol, ::(next, rest))
          case Nil          => NotIndexed(tiers.symbol)

    private def byAi(notIndexed: NotIndexed): ZIO[HerokuInference & Client & MavenCentralRepo & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolIndex & SymbolSearchGuard, SearchError, Found] =
      aiSearchAndIndex(notIndexed.symbol).map(Found(_))

    /** The inner machine both machines below share: each tier in turn, until one matches. */
    private val tiers: StateMachine[SymbolIndex, Throwable, SymbolTiers, Found | NotIndexed] =
      StateMachine.step(bySymbol).loop[SymbolTiers, Found | NotIndexed]

    /** The symbol tiers alone, without AI search: nothing matching is an empty set. */
    val symbols: StateMachine[SymbolIndex, Throwable, String, Set[MavenCentral.GroupArtifact]] =
      tiers.contramap(tiersFor).map:
        case Found(artifacts) => artifacts
        case _: NotIndexed    => Set.empty
      .named("symbol-search")

    val machine: StateMachine[
      SymbolIndex & HerokuInference & Client & MavenCentralRepo & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolSearchGuard,
      Throwable | SearchError, Query, Found,
    ] =
      StateMachine.step(byName)
        .on[SymbolTiers, Found](tiers)
        .on[NotIndexed, Found](StateMachine.step(byAi))
        .named("search")

  def symbolArtifacts(symbol: String): ZIO[SymbolIndex, Throwable, Set[MavenCentral.GroupArtifact]] =
    Resolution.symbols.run(symbol).mapError(_.error)

  def search(symbol: String): ZIO[SymbolIndex & HerokuInference & Client & MavenCentralRepo & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolSearchGuard, SearchError, Set[MavenCentral.GroupArtifact]] =
    Resolution.machine.run(Resolution.Query(symbol)).mapBoth(
      failed =>
        failed.error match
          case e: SearchError => e
          case e: Throwable   => SearchError(e.toString),
      _.artifacts,
    )

  /** Asks AI search for the artifacts, keeps the real ones, and schedules indexing them. */
  private def aiSearchAndIndex(symbol: String): ZIO[HerokuInference & Client & MavenCentralRepo & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolIndex & SymbolSearchGuard, SearchError, Set[MavenCentral.GroupArtifact]] =
    // `aiSearch` needs a `Scope` for its HTTP response body; that
    // scope is local to the AI call (the body is fully materialized
    // here) so we don't propagate `Scope` out of `search`.
    for
      aiResults <- ZIO.scoped(aiSearch(symbol)).mapError(e => SearchError(e.message)).tapError: e =>
                     ZIO.logAnnotate(
                       LogAnnotation("symbol", symbol),
                       LogAnnotation("error", e.message),
                     )(ZIO.logError("aiSearch failed"))
      _         <- ZIO.logAnnotate(
                     LogAnnotation("symbol", symbol),
                     LogAnnotation("results", aiResults.size.toString),
                   )(ZIO.logInfo("AI search"))
      validated <- ZIO.filterPar(aiResults)(ga => MavenCentral.isArtifact(ga.groupId, ga.artifactId).orElseSucceed(false))
      _         <- ZIO.logAnnotate(
                     LogAnnotation("symbol", symbol),
                     LogAnnotation("artifacts", validated.size.toString),
                   )(ZIO.logInfo("Scheduling index load"))
      // This runs inside the search machine's run, whose `Scope` closes when the search
      // returns, and `forkDaemon` inherits it. Nothing here needs a `Scope`
      // (`indexJavadocContents` forks its own daemon, `Extractor.latest` doesn't), so
      // keep it that way: a `Scope` used here would be closed under the daemon.
      _         <- ZIO.collectAllParDiscard(validated.map(indexLatest)).forkDaemon
    yield validated

  private def indexLatest(groupArtifact: MavenCentral.GroupArtifact): ZIO[Client & MavenCentralRepo & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolIndex & SymbolSearchGuard, Nothing, Unit] =
    Extractor.latest(groupArtifact).flatMap: latest =>
      indexJavadocContents(MavenCentral.GroupArtifactVersion(groupArtifact.groupId, groupArtifact.artifactId, latest))
    .ignore

  def queryParts(query: String): List[String] =
    query.toLowerCase.split("\\s+").nn.map(_.nn.replaceAll("[^a-z0-9._:-]", "")).toList.filter(_.nonEmpty)

  private val versionLike = "^v?\\d+([._-][0-9a-z]+)*$".r

  /** A standalone version token such as `3`, `3.0.0`, `2.1.0-m1` or `v1.2`. */
  def isVersionToken(part: String): Boolean = versionLike.matches(part)

  /**
   * Artifact-name search (`searchGroupArtifacts`, the `search_artifacts` tool), as a
   * [[StateMachine]]: indexed artifacts whose `groupId:artifactId` contains every part of
   * the query.
   * {{{
   * ByName ──▶ Matched
   *   └──▶ WithoutVersions ──▶ Matched
   * }}}
   * Agents routinely append a version to a name query ("jackson-databind 3.0.0"), which
   * can never match a `groupId:artifactId`. If the full query finds nothing, it is retried
   * without the version-like tokens.
   */
  object NameSearch:
    /** The query as typed: the machine's input. Any string is valid; [[queryParts]] normalizes it. */
    case class ByName(query: String)
    /** The full query matched nothing: its parts without the version-like tokens. */
    private case class WithoutVersions(parts: List[String])
    case class Matched private[NameSearch] (artifacts: Set[MavenCentral.GroupArtifact])

    private def byName(byName: ByName): ZIO[SymbolIndex, Throwable, Matched | WithoutVersions] =
      val parts = queryParts(byName.query)
      SymbolIndex.groupArtifactsContainingAll(parts).map: found =>
        val withoutVersions = parts.filterNot(isVersionToken)
        if found.nonEmpty || withoutVersions.size == parts.size then Matched(found)
        else WithoutVersions(withoutVersions)

    private def withoutVersions(query: WithoutVersions): ZIO[SymbolIndex, Throwable, Matched] =
      SymbolIndex.groupArtifactsContainingAll(query.parts).map(Matched(_))

    val machine: StateMachine[SymbolIndex, Throwable, ByName, Matched] =
      StateMachine.step(byName)
        .on[WithoutVersions, Matched](StateMachine.step(withoutVersions))
        .named("artifact-search")

  def searchGroupArtifacts(query: String): ZIO[SymbolIndex, Throwable, Set[MavenCentral.GroupArtifact]] =
    NameSearch.machine.run(NameSearch.ByName(query)).mapBoth(_.error, _.artifacts)

  /**
   * Indexing one parsed artifact version, as a [[StateMachine]]:
   * {{{
   * Candidate ──compare──▶ Stale ──claim──▶ Claimed ──write──▶ Written
   *   └──▶ Skipped.UpToDate   └──▶ Skipped.Busy    └──▶ Skipped.Superseded
   * }}}
   * Outside this object the machine is `Candidate` in, `Written | Skipped` out: `Stale`,
   * `Claimed` and the transitions are private, so no caller can start partway or run a step
   * on its own. The claim's guard entry is released by the run's `Scope`.
   */
  object Indexing:
    /** Parsed symbols for a version, not yet compared with the index. The machine's input. */
    case class Candidate(gav: MavenCentral.GroupArtifactVersion, symbols: Set[Extractor.Content])

    /** Newer than the indexed version (or nothing is indexed). */
    private case class Stale(candidate: Candidate)

    /** This fiber holds the artifact's [[SymbolSearchGuard]] entry. */
    private case class Claimed(candidate: Candidate)

    /** The candidate's symbols are now the artifact's indexed symbols. */
    case class Written private[Indexing] (gav: MavenCentral.GroupArtifactVersion)

    /** Why a candidate wasn't written. A sealed trait, not an enum: enum cases can't have private constructors. */
    sealed trait Skipped
    object Skipped:
      /** The same or a newer version is already indexed (so there is one: never "nothing"). */
      case class UpToDate private[Indexing] (indexed: MavenCentral.Version) extends Skipped
      /** Another fiber is indexing this artifact (`replace` would also serialize them). */
      case object Busy extends Skipped
      /** A newer version was indexed (another dyno, the backfill) between `compare` and `write`. */
      case object Superseded extends Skipped

    private def compare(candidate: Candidate): ZIO[SymbolIndex, Throwable, Stale | Skipped] =
      SymbolIndex.indexedVersion(candidate.gav.noVersion).map: indexed =>
        val version = candidate.gav.version
        indexed match
          case Some(current) if indexed.contains(version) || !SymbolIndex.supersedes(version, indexed) =>
            Skipped.UpToDate(current)
          case _ => Stale(candidate)

    private def claim(stale: Stale): ZIO[SymbolSearchGuard & Scope, Nothing, Claimed | Skipped] =
      val groupArtifact = stale.candidate.gav.noVersion
      ZIO.serviceWithZIO[SymbolSearchGuard]: guard =>
        ZIO.acquireRelease(guard.active.putIfAbsent(groupArtifact, ()).map(_.isEmpty)): acquired =>
          ZIO.when(acquired)(guard.active.remove(groupArtifact))
        .map(acquired => if acquired then Claimed(stale.candidate) else Skipped.Busy)

    private def write(claimed: Claimed): ZIO[SymbolIndex, Throwable, Written | Skipped] =
      val Candidate(gav, symbols) = claimed.candidate
      for
        (duration, written) <- SymbolIndex.replace(gav, symbols.map(_.fqn)).timed
        _                   <- ZIO.logAnnotate(
                                 LogAnnotation("gav", gav.toString),
                                 LogAnnotation("symbols", symbols.size.toString),
                                 LogAnnotation("written", written.toString),
                                 LogAnnotation("durationMs", duration.toMillis.toString),
                               )(ZIO.logInfo("Updated symbol index"))
      yield if written then Written(gav) else Skipped.Superseded

    val machine: StateMachine[SymbolIndex & SymbolSearchGuard, Throwable, Candidate, Written | Skipped] =
      StateMachine.step(compare)
        .on[Stale, Skipped](StateMachine.step(claim))
        .on[Claimed, Skipped](StateMachine.step(write))
        .named("indexing")

    type Failure = StateMachine.Failed[Throwable]

    /** Runs the machine. The claim is released when it stops, even if `write` fails. */
    def run(candidate: Candidate): ZIO[SymbolIndex & SymbolSearchGuard, Failure, Written | Skipped] =
      machine.run(candidate)

  def update(groupArtifactVersion: MavenCentral.GroupArtifactVersion, symbols: Set[Extractor.Content]): ZIO[SymbolIndex & SymbolSearchGuard, Indexing.Failure, Unit] =
    Indexing.run(Indexing.Candidate(groupArtifactVersion, symbols)).unit

  // We only want to trigger symbol cache loading when the index page is loaded;
  // this is a lazy way to populate the cache. The returned effect forks a
  // daemon. With `JarCache`'s append-only model the daemon's `JarHandle` stays
  // valid until app shutdown — no Scope coordination needed.
  def indexJavadocContents(groupArtifactVersion: MavenCentral.GroupArtifactVersion):
    ZIO[Client & MavenCentralRepo & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolIndex & SymbolSearch.SymbolSearchGuard, Nothing, Unit] =

    val getContentsAndUpdateIndex =
      for
        (parseDuration, contents) <- ApiDocs.contents(groupArtifactVersion).timed
        _                         <- ZIO.logAnnotate(
                                       LogAnnotation("gav", groupArtifactVersion.toString),
                                       LogAnnotation("symbols", contents.size.toString),
                                       LogAnnotation("durationMs", parseDuration.toMillis.toString),
                                     )(ZIO.logInfo("Index load parsed"))
        _                         <- SymbolSearch.update(groupArtifactVersion, contents)
      yield ()

    // Reading a jar's contents (or parsing its sources) is only worth it if the index can be written.
    SymbolIndex.writable.flatMap(writable => if writable then getContentsAndUpdateIndex else ZIO.unit)
      .catchAllCause: cause =>
        // An SQL timeout keeps its stack trace, and the log says where indexing failed.
        val (logged, failedIn) = StateMachine.Failed.unwrap(cause)
        val annotations = Set(LogAnnotation("gav", groupArtifactVersion.toString)) ++ failedIn.map(LogAnnotation("failedIn", _))
        // A query bug is ERROR (heroku-ops reports it); a jar or an unavailable database, WARN.
        ZIO.logAnnotate(annotations):
          if Db.isQueryBug(logged) then ZIO.logErrorCause("Index load failed", logged)
          else ZIO.logWarningCause("Index load failed", logged)
      .forkDaemon.unit
