import Db.given
import com.augustnagro.magnum.*
import com.augustnagro.magnum.pg.PgCodec.given
import com.augustnagro.magnum.ziomagnum.*
import com.jamesward.zio_http_guard.guard.Guard
import com.jamesward.zio_mavencentral.MavenCentral
import com.jamesward.zio_mavencentral.MavenCentral.{Listings, MavenCentralRepo, Mirror}
import zio.*
import zio.http.*
import zio.test.*

import javax.sql.DataSource

/**
 * `metadata-miss`: one client asking for many names `MavenCache` doesn't have, on any route
 * that reads a group listing or an artifact's versions, gets the guard's 429 once over its
 * budget, and those requests never reach repo1. Names that are cached (here, repo1's
 * remembered "not found") stay free, and other clients have budgets of their own. Before it,
 * each new name was a repo1 request with no limit, and repo1's one 20/s budget is everyone's.
 * repo1 and the GCS mirror are fakes on a local server that know no artifact.
 */
object MetadataMissSpec extends ZIOSpecDefault:

  given CanEqual[String, String] = CanEqual.derived
  given CanEqual[Status, Status] = CanEqual.derived

  /** The budget the spec's guard allows each client. */
  private val budget = 3

  /** The paths the fake repo1 was asked for. */
  final case class Repo1(asked: Ref[Chunk[String]], port: Int)

  private val repo1Layer: ZLayer[Server, Nothing, Repo1] =
    ZLayer.fromZIO:
      for
        asked <- Ref.make(Chunk.empty[String])
        handler = Handler.fromFunctionZIO[Request]: request =>
                    val segments = request.path.segments
                    val record   = if segments.headOption.contains("repo1") then asked.update(_ :+ segments.drop(2).mkString("/")) else ZIO.unit
                    record.as(Response.status(Status.NotFound))
        port  <- Server.install(Routes(Method.ANY / trailing -> handler))
      yield Repo1(asked, port)

  private val repoLayer: ZLayer[Client & Repo1, Nothing, MavenCentralRepo] =
    ZLayer.service[Repo1].flatMap: env =>
      def url(mirror: String) = URL.decode(s"http://localhost:${env.get.port}/$mirror/maven2/").toOption.get
      MavenCentralRepo.custom(
        mirrors = List(Mirror(url("repo1"), authoritative = true, Listings.Html), Mirror(url("gcs"), authoritative = false, Listings.Unsupported)),
        requestTimeout = 2.seconds,
      )

  private type Env = Scope & Guard & MavenCache & SourceDocsStore & Extractor.JavadocCache & Extractor.SourcesCache & Extractor.LatestCache &
    Client & MavenCentralRepo & SymbolIndex & SymbolSearch.HerokuInference & SymbolSearch.SymbolSearchGuard

  private def send(request: Request, ip: String): ZIO[Env, Nothing, (Status, String)] =
    Web.appWithMiddleware.runZIO(request.addHeader(Header.Custom("X-Forwarded-For", ip)))
      .flatMap(r => r.body.asString.orDie.map(r.status -> _))

  private def get(path: Path, query: (String, String)*): Request =
    Request.get(URL(path, queryParams = QueryParams(query.map((k, v) => k -> Chunk(v))*)))

  private def latestVersionCall(name: String): Request =
    // snake_case arguments, as some Claude clients send: they used to skip the guard's budgets.
    Request.post(URL(Path.root / "mcp"), Body.fromString(
      s"""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_latest_version",""" +
        s""""arguments":{"group_id":"com.mcp","artifact_id":"$name"}}}"""))
      .addHeader(Header.ContentType(MediaType.application.json))
      .addHeader(Header.Accept(MediaType.application.json, MediaType.text.`event-stream`))

  /** The routes that read metadata, each with a request for the name `n`. */
  private val routes: List[(String, String => Request)] = List(
    "group listing"         -> (n => get(Path.root / s"com.listing.$n")),
    "artifact page"         -> (n => get(Path.root / "com.page" / n)),
    "latest"                -> (n => get(Path.root / "com.latest" / n / "latest")),
    "latest page"           -> (n => get(Path.root / "com.latestpage" / n / "latest" / "index.html")),
    "badge"                 -> (n => get(Path.root / "com.badge" / n / "badge.svg")),
    "llms artifact"         -> (n => get(Path.root / "llms" / "com.llms" / n)),
    "api latest-version"    -> (n => get(Path.root / "api" / "latest-version", "groupId" -> "com.api", "artifactId" -> n)),
    "api symbol-source"     -> (n => get(Path.root / "api" / "symbol-source", "groupId" -> "com.symbol", "artifactId" -> n, "symbol" -> "Foo")),
    "mcp get_latest_version" -> latestVersionCall,
  )

  private def overBudget(name: String, route: String => Request, client: Int) =
    test(s"$name: refused over the budget, before repo1; cached names and other clients pass") {
      val ip    = s"10.9.$client.1"
      val other = s"10.9.$client.2"
      for
        repo1   <- ZIO.service[Repo1]
        fresh   <- ZIO.foreach((1 to budget).toList)(i => send(route(s"fresh$i"), ip))
        _       <- repo1.asked.set(Chunk.empty)
        (status, body) <- send(route("over"), ip)
        reached <- repo1.asked.get
        again   <- ZIO.foreach((1 to budget).toList)(i => send(route(s"fresh$i"), ip))
        elsewhere <- send(route("other"), other)
      yield assertTrue(
        fresh.forall(_._1 != Status.TooManyRequests),
        status == Status.TooManyRequests,
        body == "Too many new resources requested; try again later.",
        reached.isEmpty,
        again.forall(_._1 != Status.TooManyRequests),
        elsewhere._1 != Status.TooManyRequests,
      )
    }

  /** Rows as if repo1 had answered: `com.cached` lists `lib`, which has versions. */
  private val seedCached: ZIO[DataSource, Throwable, Unit] =
    ZIO.serviceWithZIO[DataSource]: ds =>
      given DataSource = ds
      val versions = Vector("1.0")
      val ids      = Vector("lib")
      sql"""insert into artifact_metadata (group_id, artifact_id, versions, from_fallback, fetched_at)
            values ('com.cached', 'lib', $versions, false, now())""".zUpdate *>
        sql"""insert into group_listing (group_id, artifact_ids, from_fallback, fetched_at)
              values ('com.cached', $ids, false, now())""".zUpdate.unit

  private val cachedIsFree =
    test("names MavenCache has cost nothing, however often they're read") {
      val cached = List(
        get(Path.root / "com.cached"),
        get(Path.root / "com.cached" / "lib"),
        get(Path.root / "com.cached" / "lib" / "badge.svg"),
        get(Path.root / "com.cached" / "lib" / "latest"),
        get(Path.root / "llms" / "com.cached" / "lib"),
        get(Path.root / "api" / "latest-version", "groupId" -> "com.cached", "artifactId" -> "lib"),
      )
      for
        _        <- seedCached.orDie
        repo1    <- ZIO.service[Repo1]
        statuses <- ZIO.foreach((1 to budget + 1).toList.flatMap(_ => cached))(send(_, "10.9.100.1"))
        reached  <- repo1.asked.get
      yield assertTrue(statuses.forall(_._1 != Status.TooManyRequests), reached.isEmpty)
    }

  def spec = suite("MetadataMiss")(
    (cachedIsFree :: routes.zipWithIndex.map { case ((name, route), i) => overBudget(name, route, i) }) *
  ).provide(
    Server.defaultWith(_.onAnyOpenPort),
    Client.default,
    repo1Layer,
    repoLayer,
    App.javadocCacheLayer,
    App.sourcesCacheLayer,
    App.latestCacheLayer,
    PostgresContainer.freshDatabase,
    SymbolIndex.layer,
    MavenCache.layer,
    SourceDocsStore.layer,
    MockInference.layer,
    ZLayer.scopedEnvironment(
      ZIO.withConfigProvider(ConfigProvider.fromMap(Map("GUARD_METADATA_NEW_KEYS_PER_CLIENT" -> budget.toString)).orElse(ConfigProvider.defaultProvider)):
        JavadocsGuard.layer.build
    ) : ZLayer[Extractor.JavadocCache & Extractor.SourcesCache & MavenCache, Config.Error, Guard],
    App.symbolSearchGuardLayer,
    Scope.default,
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(3.minutes)
