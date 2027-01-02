import com.jamesward.zio_http_guard.guard.Guard
import com.jamesward.zio_mavencentral.JarCache
import com.jamesward.zio_mavencentral.MavenCentral
import com.jamesward.zio_mavencentral.MavenCentral.*
import nl.vroste.rezilience.Bulkhead
import zio.*
import zio.http.*
import zio.test.*

import java.io.{File, IOException}
import java.nio.file.Files
import java.sql.SQLTransientConnectionException

/**
 * What heroku-ops sees of a failure: a defect is ERROR with its cause, wherever it happens, and
 * trouble that passes by itself isn't ERROR.
 */
object FailureLoggingSpec extends ZIOSpecDefault:

  private val ip        = Header.Custom("X-Forwarded-For", "192.168.7.90")
  private val requestId = Header.Custom("X-Request-ID", "0f1c5e0a-8f6b-4a53-9a55-3c1d2b7e9f10")

  private def artifact(name: String) = gav("com.example", name, "1.0")

  /** AI search whose next answer a test sets. */
  final class StubInference(val answer: Ref[Task[Response]]) extends SymbolSearch.HerokuInference:
    def req(prompt: String): ZIO[Client & Scope, Throwable, Response] = answer.get.flatten

  private val inference: ULayer[StubInference] =
    ZLayer(Ref.make[Task[Response]](ZIO.dieMessage("no answer set")).map(StubInference(_)))

  private def says(content: String): Task[Response] =
    ZIO.succeed(Response(body = Body.json(SymbolSearch.MessageResponse(
      "stub", "chat.completion", 0, "stub",
      List(SymbolSearch.MessageChoice(0, SymbolSearch.Message("assistant", content), "stop")),
      SymbolSearch.MessageUsage(0, 0, 0),
    ))))

  /** Fetching `broken` is a defect; `slow-broken` too, after the request stopped waiting; anything else finds upstream down. */
  private val javadocCache: ULayer[Extractor.JavadocCache] =
    ZLayer.scoped:
      val download: (GroupArtifactVersion, File) => ZIO[Client & MavenCentralRepo, JarCache.DownloadError, JarMeta] = (g, _) =>
        g.artifactId.toString match
          case "broken"      => ZIO.dieMessage("boom")
          case "slow-broken" => ZIO.dieMessage("boom").delay(200.millis)
          case _             => ZIO.fail(JarCache.UpstreamUnavailableError(g, "down"))
      for
        dir    <- ZIO.attemptBlockingIO(Files.createTempDirectory("failure-logging-spec").nn.toFile).orDie
        cache  <- JarCache.make(dir, download, label = "javadoc")
        misses <- Bulkhead.make(maxInFlightCalls = 8, maxQueueing = 8)
      yield Extractor.JavadocCache(cache, misses, missWait = 50.millis)

  private def logged(message: String): UIO[Chunk[ZTestLogger.LogEntry]] =
    ZTestLogger.logOutput.map(_.filter(_.message() == message))

  /** `message`'s entries, once there are some: daemons log after the call returns. */
  private def awaitLogged(message: String): UIO[Chunk[ZTestLogger.LogEntry]] =
    (ZIO.sleep(10.millis) *> logged(message)).repeatUntil(_.nonEmpty)

  private def levels(entries: Chunk[ZTestLogger.LogEntry]): List[String] = entries.map(_.logLevel.label).toList

  private def search(symbol: String) =
    Web.appWithMiddleware.runZIO(Request.get(URL(Path.root, queryParams = QueryParams(symbol -> ""))).addHeader(ip).addHeader(requestId))

  def spec = suite("Failure logging")(
    test("logDefect logs a defect at ERROR with its cause, but no typed failure or interruption") {
      def run(name: String)(effect: IO[String, Unit]) =
        AppLogging.logDefect(name, LogAnnotation("gav", name))(effect).forkDaemon.flatMap(_.await) *> logged(name)
      for
        defect      <- run("defect")(ZIO.dieMessage("boom"))
        typed       <- run("typed")(ZIO.fail("not found"))
        interrupted <- run("interrupted")(ZIO.interrupt)
      yield assertTrue(
        levels(defect) == List("ERROR"),
        defect.forall(_.cause.isDie),
        defect.forall(_.annotations.get("gav").contains("defect")),
        typed.isEmpty,
        interrupted.isEmpty,
      )
    },
    test("a defect from the database being unavailable isn't a bug; any other defect is") {
      assertTrue(
        Db.isBug(Cause.die(NullPointerException("parser"))),
        !Db.isBug(Cause.die(SQLTransientConnectionException("Connection is not available"))),
        !Db.isBug(Cause.fail(IllegalArgumentException("typed, not from the database"))),
      )
    },
    test("a request's defect is one ERROR with its cause, request_id and client_ip, answered 500 and in the request log") {
      for
        inference <- ZIO.service[StubInference]
        _         <- inference.answer.set(ZIO.dieMessage("boom"))
        response  <- search("nosuchsymboldefect")
        logs      <- ZTestLogger.logOutput
      yield
        val errors = logs.filter(_.logLevel.label == "ERROR")
        val lines  = (errors ++ logs.filter(_.message() == "Http request served")).map(_.annotations)
        assertTrue(
          response.status.code == 500,
          errors.map(_.cause.isDie) == Chunk(true),
          lines.map(_.get("request_id")) == Chunk.fill(2)(Some(requestId.value.toString)),
          lines.map(_.get("client_ip")) == Chunk.fill(2)(Some("192.168.7.90")),
          lines.last.get("status_code").contains("500"),
        )
    },
    test("a failed AI search is one line, by what it means, without the query") {
      def answers(answer: Task[Response]) =
        for
          inference <- ZIO.service[StubInference]
          before    <- logged("aiSearch failed")
          _         <- inference.answer.set(answer)
          _         <- search("nosuchsymbolfailure")
          after     <- logged("aiSearch failed")
        yield after.drop(before.size)
      for
        refused     <- answers(ZIO.succeed(Response(Status.Unauthorized, body = Body.fromString("bad key"))))
        throttled   <- answers(ZIO.succeed(Response(Status.TooManyRequests)))
        down        <- answers(ZIO.succeed(Response(Status.ServiceUnavailable)))
        unreachable <- answers(ZIO.fail(IOException("connection reset")))
        rejected    <- answers(ZIO.succeed(Response(Status.BadRequest)))
        unreadable  <- answers(ZIO.succeed(Response(body = Body.fromString("{}"))))
      yield assertTrue(
        levels(refused) == List("FATAL"),
        refused.forall(_.annotations.get("error").exists(_.contains("bad key"))),
        levels(throttled) == List("WARN"),
        levels(down) == List("WARN"),
        levels(unreachable) == List("WARN"),
        levels(rejected) == List("ERROR"),
        levels(unreadable) == List("ERROR"),
        unreadable.forall(_.cause.isFailure),
        (refused ++ rejected ++ unreadable).forall(!_.annotations.values.exists(_.contains("nosuchsymbolfailure"))),
      )
    },
    test("an AI answer that isn't the expected JSON finds nothing and is WARN; an empty list isn't logged") {
      for
        inference <- ZIO.service[StubInference]
        _         <- inference.answer.set(says("[]"))
        empty     <- ZIO.scoped(SymbolSearch.aiSearch("a"))
        quiet     <- logged("AI search answer isn't the expected JSON")
        _         <- inference.answer.set(says("I think it is zio"))
        prose     <- ZIO.scoped(SymbolSearch.aiSearch("a"))
        warned    <- logged("AI search answer isn't the expected JSON")
      yield assertTrue(empty.isEmpty, prose.isEmpty, quiet.isEmpty, levels(warned) == List("WARN"))
    },
    test("a jar fetch's defect is logged though its request stopped waiting; upstream being down isn't") {
      for
        busy  <- ZIO.serviceWithZIO[Extractor.JavadocCache](_.get(artifact("slow-broken"))).either
        down  <- ZIO.serviceWithZIO[Extractor.JavadocCache](_.get(artifact("down"))).either
        fetch <- awaitLogged("Jar fetch failed")
      yield assertTrue(
        busy match
          case Left(_: Extractor.JarBusy) => true
          case _                          => false
        ,
        down.isLeft,
        levels(fetch) == List("ERROR"),
        fetch.forall(_.cause.isDie),
        fetch.map(_.annotations.get("gav")) == Chunk(Some(artifact("slow-broken").toString)),
      )
    },
    test("an index load is ERROR when a defect stops it, WARN when upstream is down") {
      for
        _      <- SymbolSearch.indexJavadocContents(artifact("down"))
        down   <- awaitLogged("Index load failed")
        _      <- SymbolSearch.indexJavadocContents(artifact("broken"))
        broken <- (ZIO.sleep(10.millis) *> logged("Index load failed")).repeatUntil(_.size == 2).map(_.drop(1))
      yield assertTrue(levels(down) == List("WARN"), levels(broken) == List("ERROR"), broken.forall(_.cause.isDie))
    },
  ).provide(
    javadocCache,
    App.sourcesCacheLayer,
    App.latestCacheLayer,
    Client.default,
    MavenCentral.MavenCentralRepo.live,
    PostgresContainer.freshDatabase,
    SymbolIndex.layer,
    MavenCache.layer,
    SourceDocsStore.layer,
    inference,
    ZLayer.scopedEnvironment(
      ZIO.withConfigProvider(ConfigProvider.fromMap(Map("GUARD_NEW_KEYS_PER_CLIENT" -> "10000", "GUARD_METADATA_NEW_KEYS_PER_CLIENT" -> "10000")).orElse(ConfigProvider.defaultProvider)):
        JavadocsGuard.layer.build
    ) : ZLayer[Extractor.JavadocCache & Extractor.SourcesCache & MavenCache, Config.Error, Guard],
    App.symbolSearchGuardLayer,
    Scope.default,
  ) @@ TestAspect.withLiveClock @@ TestAspect.timeout(2.minutes)
