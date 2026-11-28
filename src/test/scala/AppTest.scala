import com.jamesward.zio_mavencentral.MavenCentral
import zio.*
import zio.http.*

object AppTest extends ZIOAppDefault:

  // Dev: human-readable text logs at a DEBUG floor (mirrors prod's Loom
  // executor) so the debug-level request / MCP tools-list / notification logs
  // are visible locally. See AppLogging.scala.
  override val bootstrap =
    AppLogging.debug ++ Runtime.enableLoomBasedBlockingExecutor

  def run =
    Server.serve(Web.appWithMiddleware).provide(
      App.server,
      Client.default,
      MavenCentral.MavenCentralRepo.live,
      App.latestCacheLayer,
      App.javadocCacheLayer,
      App.sourcesCacheLayer,
      PostgresContainer.freshDatabase,
      SymbolIndex.layer,
      MavenCache.layer,
      SourceDocsStore.layer,
      SymbolSearch.herokuInferenceLayer.orElse(MockInference.layer),
      JavadocsGuard.layer,
      App.symbolSearchGuardLayer,
    )
