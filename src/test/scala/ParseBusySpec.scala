import com.jamesward.zio_http_guard.guard.Guard
import com.jamesward.zio_mavencentral.MavenCentral
import com.jamesward.zio_mavencentral.MavenCentral.*
import zio.*
import zio.http.*
import zio.test.*

/**
 * While a long sources parse holds the one parse permit (#283: ~65 s per microsoft-graph
 * version), a version without a sources jar still answers at once, and a request that
 * waits for a parse gets a logged, counted `JarBusy`.
 */
object ParseBusySpec extends ZIOSpecDefault:

  private val ip = Header.Custom("X-Forwarded-For", "192.168.7.83")

  private val missWait = 2.seconds

  /** Holds the parse permit until the returned fiber is interrupted. */
  private val holdPermit: ZIO[SourceDocsStore, Nothing, Fiber[Nothing, Nothing]] =
    for
      store  <- ZIO.service[SourceDocsStore]
      holder <- store.parsing.withPermit(ZIO.never).forkDaemon
      _      <- store.parsing.available.repeatUntil(_ == 0)
    yield holder

  def spec = suite("ParseBusy")(
    test("a coordinate without a sources jar doesn't wait behind a parse") {
      for
        holder                <- holdPermit
        (took, parsed)        <- SourceDocsStore.parsed(gav("com.example.nonexistent", "nope", "1.0")).timed
        (pageTook, response)  <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "org" / "codehaus" / "jackson")).addHeader(ip)).timed
        _                     <- holder.interrupt
      yield assertTrue(
        parsed.isEmpty,
        took < missWait,
        // Not a version: redirected to the artifact page (the reported 503 after 20 s).
        response.status.code == 307,
        pageTook < missWait,
      )
    } @@ MavenCentralRetry.aspect,
    test("waiting for a parse answers JarBusy, logged and counted") {
      val target = gav("com.jamesward", "zio-mavencentral_3", "0.18.0")
      for
        store  <- ZIO.service[SourceDocsStore]
        before  = store.busy.sum()
        holder <- holdPermit
        result <- SourceDocsStore.parsed(target).either
        logs   <- ZTestLogger.logOutput
        _      <- holder.interrupt
      yield
        val busyLogs = logs.filter(_.message() == "Sources parse busy")
        assertTrue(
          result match
            case Left(Extractor.JarBusy(g, _)) => g == target
            case _                              => false
          ,
          store.busy.sum() == before + 1,
          busyLogs.exists(_.annotations.get("gav").contains(target.toString)),
        )
    } @@ MavenCentralRetry.aspect,
  ).provide(
    LoggingClient.layer,
    MavenCentral.MavenCentralRepo.live,
    App.latestCacheLayer,
    App.javadocCacheLayer,
    App.sourcesCacheLayer,
    PostgresContainer.freshDatabase,
    SymbolIndex.layer,
    MavenCache.layer,
    SourceDocsStore.layerWith(missWait),
    MockInference.layer,
    ZLayer.scopedEnvironment(
      ZIO.withConfigProvider(ConfigProvider.fromMap(Map("GUARD_NEW_KEYS_PER_CLIENT" -> "10000", "GUARD_METADATA_NEW_KEYS_PER_CLIENT" -> "10000")).orElse(ConfigProvider.defaultProvider)):
        JavadocsGuard.layer.build
    ) : ZLayer[Extractor.JavadocCache & Extractor.SourcesCache & MavenCache, Config.Error, Guard],
    App.symbolSearchGuardLayer,
    Scope.default,
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(3.minutes)
