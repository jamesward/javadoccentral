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

  /**
   * Artifacts being indexed right now, so concurrent requests for one artifact index it once,
   * and the budget of AI search calls.
   */
  case class SymbolSearchGuard(active: ConcurrentMap[MavenCentral.GroupArtifact, Unit], ai: AiBudget)

  object SymbolSearchGuard:
    def make(settings: AiBudget.Settings = AiBudget.Settings()): UIO[SymbolSearchGuard] =
      ConcurrentMap.empty[MavenCentral.GroupArtifact, Unit].zipWith(AiBudget.make(settings))(SymbolSearchGuard(_, _))

    /** Settings from `AI_SEARCH_*` config vars (see [[AiBudget.settings]]). */
    val layer: ZLayer[Any, Config.Error, SymbolSearchGuard] =
      ZLayer.fromZIO(ZIO.config(AiBudget.settings).flatMap(make))

  /**
   * How many AI search calls run per `window`: at most `perClient` for one client (by the
   * guard's `client_ip`) and `total` in all. Each call costs money, and any query that matches
   * nothing in the index made one, from the browse search, `/api/symbol-to-artifact` and the
   * `symbol_to_artifact` tool, with no limit (its fallout too: every suggested artifact is
   * looked up on Maven Central and indexed). Over budget, a search answers that AI search is
   * busy ([[SearchError]] `expected`), and the index tiers still answer.
   */
  final class AiBudget private (settings: AiBudget.Settings, calls: Ref[AiBudget.Calls]):
    /** Records a call and returns true if `client` (`None`: unknown) is within budget. */
    def tryCall(client: Option[String]): UIO[Boolean] =
      Clock.instant.flatMap: now =>
        def recent(times: Chunk[java.time.Instant]) = times.filter(t => java.time.Duration.between(t, now).compareTo(settings.window.asJava) < 0)
        calls.modify: current =>
          val all      = recent(current.all)
          val byClient = current.byClient.view.mapValues(recent).filter(_._2.nonEmpty).toMap
          val mine     = client.map(c => byClient.getOrElse(c, Chunk.empty))
          val allowed  = all.size < settings.total && mine.forall(_.size < settings.perClient)
          if !allowed then (false, AiBudget.Calls(all, byClient))
          else (true, AiBudget.Calls(all :+ now, client.fold(byClient)(c => byClient.updated(c, mine.getOrElse(Chunk.empty) :+ now))))

  object AiBudget:
    final case class Settings(perClient: Int = 20, total: Int = 300, window: Duration = 1.hour)

    /** `AI_SEARCH_PER_CLIENT` (20), `AI_SEARCH_TOTAL` (300) and `AI_SEARCH_WINDOW` (1h). */
    val settings: Config[Settings] =
      (Config.int("AI_SEARCH_PER_CLIENT").withDefault(20) ++
        Config.int("AI_SEARCH_TOTAL").withDefault(300) ++
        Config.duration("AI_SEARCH_WINDOW").withDefault(1.hour)).map(Settings(_, _, _))

    private[SymbolSearch] final case class Calls(all: Chunk[java.time.Instant], byClient: Map[String, Chunk[java.time.Instant]])

    def make(settings: Settings): UIO[AiBudget] =
      Ref.make(Calls(Chunk.empty, Map.empty)).map(AiBudget(settings, _))

  /**
   * @param cause    what failed, for the log
   * @param logLevel WARN for trouble that passes by itself, FATAL for a refused key, ERROR for the rest
   */
  case class InferenceError(message: String, cause: Cause[Throwable] = Cause.empty, logLevel: LogLevel = LogLevel.Error)

  object InferenceError:
    /** The request or its answer didn't get through (the network, a timeout). */
    def unreachable(e: Throwable): InferenceError =
      InferenceError(s"Inference request failed: ${e.getMessage}", Cause.fail(e), LogLevel.Warning)

    def refused(status: Status, body: String): InferenceError =
      val logLevel = status.code match
        case 401 | 403                                         => LogLevel.Fatal
        case code if code == 408 || code == 429 || code >= 500 => LogLevel.Warning
        case _                                                 => LogLevel.Error
      InferenceError(s"Inference request failed with status ${status.code}: ${body.take(maxLoggedBody)}", logLevel = logLevel)

    private val maxLoggedBody = 500

  /** @param expected a refusal by design (AI search over budget, a query too long), not a fault: not logged as an error. */
  case class SearchError(message: String, expected: Boolean = false)

  /** Longer queries never go to AI search: no symbol name is this long, and every character is paid for. */
  val maxAiQueryChars: Int = 200

  /** At most this many of AI search's suggestions are looked up and indexed. */
  val maxAiResults: Int = 5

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
    // The query is the caller's: it can't close the quote or start new lines of instructions.
    val quoted = symbol.replaceAll("[`\\p{Cntrl}]", " ").nn.trim
    val prompt =
      s"""List the most probable maven central artifacts that contain the symbol: `$quoted`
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
      resp   <- ZIO.serviceWithZIO[HerokuInference](_.req(prompt)).flatMap(_.collect).mapError(InferenceError.unreachable)
      _      <- failUnlessSuccess(resp)
      body   <- resp.body.asJson[MessageResponse]
                  .mapError(e => InferenceError(s"Failed to parse inference response: ${e.getMessage}", Cause.fail(e)))
      choice <- ZIO.fromOption(body.choices.headOption).orElseFail(InferenceError("no llm messages found in response"))
      workaroundForMarkdownContent = choice.message.content.replace("```json", "").replace("```", "").trim
      // WARN: the model's text, which the caller's query partly decides, isn't always the JSON it was asked for.
      found  <- ZIO.fromEither(workaroundForMarkdownContent.fromJson[Set[MavenCentral.GroupArtifact]]).catchAll: error =>
                  ZIO.logAnnotate(LogAnnotation("error", error))(ZIO.logWarning("AI search answer isn't the expected JSON")).as(Set.empty)
    yield found

  private def failUnlessSuccess(resp: Response): IO[InferenceError, Unit] =
    if resp.status.isSuccess then ZIO.unit
    else
      resp.body.asString.mapError(InferenceError.unreachable).flatMap: errorBody =>
        ZIO.fail(InferenceError.refused(resp.status, errorBody))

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
    // An index failure is logged here; clients get what to do, not the driver's message (it can hold the SQL).
    Resolution.machine.run(Resolution.Query(symbol))
      .tapError: failed =>
        failed.error match
          case e: Throwable => ZIO.logAnnotate(LogAnnotation("symbol", symbol))(Db.logQueryFailure("Symbol search failed", Cause.fail(e)))
          case _            => ZIO.unit
      .mapBoth(
        failed =>
          failed.error match
            case e: SearchError => e
            case _: Throwable   => SearchError("The symbol index is unavailable right now. Retry shortly."),
        _.artifacts,
      )

  /** Asks AI search for the artifacts, keeps the real ones, and schedules indexing them. */
  private def aiSearchAndIndex(symbol: String): ZIO[HerokuInference & Client & MavenCentralRepo & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolIndex & SymbolSearchGuard, SearchError, Set[MavenCentral.GroupArtifact]] =
    // `aiSearch` needs a `Scope` for its HTTP response body; that
    // scope is local to the AI call (the body is fully materialized
    // here) so we don't propagate `Scope` out of `search`.
    for
      _         <- aiAllowed(symbol)
      // The provider's error (its response body) is logged, not returned. The query isn't on this
      // line, which can be ERROR: the request's "Symbol search" lines have it.
      aiResults <- ZIO.scoped(aiSearch(symbol))
                     .tapError: e =>
                       ZIO.logAnnotate(LogAnnotation("error", e.message)):
                         ZIO.logLevel(e.logLevel)(ZIO.logCause("aiSearch failed", e.cause))
                     .mapBoth(_ => SearchError(s"No indexed artifact has a symbol matching `$symbol`, and AI search failed. Retry later."), _.take(maxAiResults))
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

  /** Fails with an `expected` [[SearchError]] for a query AI search won't take: too long, or over the [[AiBudget]]. */
  private def aiAllowed(symbol: String): ZIO[SymbolSearchGuard, SearchError, Unit] =
    if symbol.length > maxAiQueryChars then
      ZIO.fail(SearchError(s"No indexed artifact has a symbol matching the query, and queries over $maxAiQueryChars " +
        "characters aren't sent to AI search. Search for a class name or a fully-qualified name.", expected = true))
    else
      for
        client  <- ZIO.logAnnotations.map(_.get("client_ip"))
        allowed <- ZIO.serviceWithZIO[SymbolSearchGuard](_.ai.tryCall(client))
        _       <- ZIO.logAnnotate(LogAnnotation("symbol", symbol))(ZIO.logInfo("AI search over budget")).unless(allowed)
        _       <- ZIO.fail(SearchError(s"No indexed artifact has a symbol matching `$symbol`, and AI search, which " +
                     "finds artifacts that aren't indexed yet, is over its limit right now. Retry later, or find the " +
                     "artifact by name with search_artifacts.", expected = true)).unless(allowed)
      yield ()

  private def indexLatest(groupArtifact: MavenCentral.GroupArtifact): ZIO[Client & MavenCentralRepo & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolIndex & SymbolSearchGuard, Nothing, Unit] =
    AppLogging.logDefect("Index latest failed", LogAnnotation("artifact", groupArtifact.toString)):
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
      .tapError(e => Db.logQueryFailure("Artifact search failed", Cause.fail(e)))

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
        // A query bug or a defect is ERROR (heroku-ops reports it); a jar or an unavailable database, WARN.
        ZIO.logAnnotate(annotations):
          if Db.isBug(logged) then ZIO.logErrorCause("Index load failed", logged)
          else ZIO.logWarningCause("Index load failed", logged)
      .forkDaemon.unit
