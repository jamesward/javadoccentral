import com.jamesward.zio_mavencentral.MavenCentral
import com.jamesward.zio_mavencentral.MavenCentral.{*, given}
import com.jamesward.zio_http_guard.guard.Guard
import io.modelcontextprotocol.client.McpClient
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport
import io.modelcontextprotocol.spec.McpSchema as JMcpSchema
import zio.*
import zio.http.*
import zio.json.*
import zio.json.ast.Json
import zio.test.*
import zio.test.TestAspect.*

import java.time.Duration as JDuration

/**
 * Docs read from sources jars ([[SourceDocs]], [[ApiDocs]], [[SourceDocsStore]]) for real
 * versions without a usable javadoc jar (checked Nov 2026):
 *
 *  - log4j-api 3.0.0-beta2: Java, no javadoc jar at all;
 *  - quarkus-core 4.0.1: Java, a javadoc jar of empty directories;
 *  - circe-core_3 0.15.0-M1: Scala, a manifest-only javadoc jar.
 */
object SourceDocsFallbackSpec extends ZIOSpecDefault:

  private val log4j   = gav("org.apache.logging.log4j", "log4j-api", "3.0.0-beta2")
  private val quarkus = gav("io.quarkus", "quarkus-core", "4.0.1")
  private val circe   = gav("io.circe", "circe-core_3", "0.15.0-M1")

  private val ff = Header.Custom("X-Forwarded-For", "192.168.1.102")

  private def get(url: URL): ZIO[Guard & MavenCache & SourceDocsStore & Extractor.JavadocCache & Extractor.SourcesCache & Extractor.LatestCache & Client & MavenCentralRepo & SymbolIndex & SymbolSearch.HerokuInference & SymbolSearch.SymbolSearchGuard & Scope, Nothing, (Response, String)] =
    Web.appWithMiddleware.runZIO(Request.get(url).addHeader(ff)).flatMap(r => r.body.asString.orDie.map(r -> _))

  private def apiUrl(endpoint: String, g: GroupArtifactVersion, extra: (String, String)*): URL =
    URL(Path.root / "api" / endpoint, queryParams = QueryParams(
      "groupId" -> g.groupId.toString, ("artifactId" -> g.artifactId.toString) +: ("version" -> g.version.toString) +: extra*
    ))

  private def jsonLinks(body: String): List[String] =
    body.fromJson[List[Json.Obj]].toOption.toList.flatten.flatMap(_.get("link").flatMap(_.asString))

  private val suiteGuard: ZLayer[Extractor.JavadocCache & Extractor.SourcesCache & MavenCache, Config.Error, Guard] =
    ZLayer.scopedEnvironment:
      ZIO.withConfigProvider(ConfigProvider.fromMap(Map("GUARD_NEW_KEYS_PER_CLIENT" -> "10000", "GUARD_METADATA_NEW_KEYS_PER_CLIENT" -> "10000")).orElse(ConfigProvider.defaultProvider)):
        JavadocsGuard.layer.build

  private def withMcpClient[A](port: Int)(f: io.modelcontextprotocol.client.McpSyncClient => A): Task[A] =
    ZIO.attemptBlocking:
      val transport = HttpClientStreamableHttpTransport.builder(s"http://localhost:$port").endpoint("/mcp").build()
      val client = McpClient.sync(transport)
        .requestTimeout(JDuration.ofSeconds(30))
        .clientInfo(JMcpSchema.Implementation.builder("javadoccentral-source-docs-spec", "1.0.0").build())
        .build()
      try
        client.initialize()
        f(client)
      finally
        client.close()

  private def args(g: GroupArtifactVersion, extra: (String, Object)*): java.util.Map[String, Object] =
    val map = java.util.HashMap[String, Object]()
    map.put("groupId", g.groupId.toString)
    map.put("artifactId", g.artifactId.toString)
    map.put("version", g.version.toString)
    extra.foreach((k, v) => map.put(k, v))
    map

  private def text(result: JMcpSchema.CallToolResult): String =
    result.content().get(0).asInstanceOf[JMcpSchema.TextContent].text()

  private def isError(result: JMcpSchema.CallToolResult): Boolean =
    result.isError != null && result.isError

  def spec = suite("Source docs fallback")(
    test("Java without a javadoc jar (log4j-api): symbols, a page and the index, read from the sources"):
      for
        contents <- ApiDocs.contents(log4j)
        logger   = contents.find(_.fqn == "org.apache.logging.log4j.LogManager")
        page     <- ApiDocs.page(log4j, "source-docs/org.apache.logging.log4j.LogManager")
        index    <- ApiDocs.index(log4j)
      yield
        assertTrue(
          contents.size > 100,
          logger.exists(_.link == "source-docs/org.apache.logging.log4j.LogManager"),
          logger.exists(_.kind == "class"),
          logger.exists(_.`type`.startsWith("public class LogManager")),
          contents.exists(c => c.fqn == "org.apache.logging.log4j.Logger" && c.kind == "interface"),
          page.startsWith("# class org.apache.logging.log4j.LogManager"),
          page.contains("org/apache/logging/log4j/LogManager.java"),
          page.contains("### getLogger"),
          page.contains("public static Logger getLogger()"),
          index.contains("## org.apache.logging.log4j\n"),
          index.contains("[org.apache.logging.log4j.LogManager](source-docs/org.apache.logging.log4j.LogManager)"),
        )
    @@ MavenCentralRetry.aspect,

    test("Java with an empty javadoc jar (quarkus-core): read from the sources"):
      for
        contents <- ApiDocs.contents(quarkus)
        page     <- ApiDocs.page(quarkus, "source-docs/io.quarkus.runtime.Quarkus")
      yield
        assertTrue(
          contents.exists(_.fqn == "io.quarkus.runtime.Quarkus"),
          page.contains("The entry point for applications that use a main method."),
          page.contains("`waitForExit()`"),
        )
    @@ MavenCentralRetry.aspect,

    test("Scala with an empty javadoc jar (circe-core_3): a class and its companion object"):
      for
        contents <- ApiDocs.contents(circe)
        cls      <- ApiDocs.page(circe, "source-docs/io.circe.Json")
        obj      <- ApiDocs.page(circe, "source-docs/io.circe.Json$")
      yield
        assertTrue(
          contents.exists(c => c.fqn == "io.circe.Json" && c.kind == "class" && c.link == "source-docs/io.circe.Json"),
          contents.exists(c => c.fqn == "io.circe.Json" && c.kind == "object" && c.link == "source-docs/io.circe.Json$"),
          cls.startsWith("# class io.circe.Json"),
          cls.contains("A data type representing possible JSON values."),
          cls.contains("```scala\nsealed abstract class Json extends Product with Serializable\n```"),
          cls.contains("### noSpaces"),
          obj.startsWith("# object io.circe.Json"),
        )
    @@ MavenCentralRetry.aspect,

    test("a version is parsed once: later reads come from Postgres"):
      for
        _      <- ApiDocs.contents(circe)
        _      <- ApiDocs.contents(circe)
        _      <- ApiDocs.page(circe, "source-docs/io.circe.Json")
        parses <- ZTestLogger.logOutput.map(_.count(_.message() == "Sources parsed"))
        stored <- SourceDocsStore.summaries(circe)
        row    <- SourceDocsStore.declaration(circe, "io.circe.Json")
      yield assertTrue(
          parses == 1,
          stored.exists(_.exists(_.id == "io.circe.Json$")),
          row.exists(_.members.exists(_.name == "noSpaces")),
        )
    @@ MavenCentralRetry.aspect,

    test("an unknown source-docs link is a missing page, not a re-parse"):
      for
        _       <- ApiDocs.contents(circe)
        missing <- ApiDocs.page(circe, "source-docs/io.circe.NoSuchThing").exit
      yield
        assertTrue(missing match
          case Exit.Failure(cause) => cause.failureOption.exists(_.isInstanceOf[Extractor.JavadocFileNotFound])
          case _                   => false
        )
    @@ MavenCentralRetry.aspect,

    test("REST API: listing, filtered listing, page and index"):
      for
        (list, listBody)   <- get(apiUrl("list-javadoc-symbols", log4j, "filter" -> "LogManager"))
        (page, pageBody)   <- get(apiUrl("javadoc-symbol", log4j, "link" -> "source-docs/org.apache.logging.log4j.LogManager"))
        (index, indexBody) <- get(apiUrl("javadoc-index", log4j))
      yield
        assertTrue(
          list.status == Status.Ok,
          jsonLinks(listBody).contains("source-docs/org.apache.logging.log4j.LogManager"),
          page.status == Status.Ok,
          pageBody.contains("getLogger"),
          index.status == Status.Ok,
          indexBody.contains("sources jar"),
        )
    @@ MavenCentralRetry.aspect,

    test("MCP: list_javadoc_symbols links feed get_javadoc_symbol"):
      for
        port    <- Server.install(Web.appWithMiddleware)
        results <- withMcpClient(port): client =>
          val list = client.callTool(JMcpSchema.CallToolRequest("list_javadoc_symbols", args(circe, "filter" -> "io.circe.Json"), null))
          val page = client.callTool(JMcpSchema.CallToolRequest("get_javadoc_symbol", args(circe, "link" -> "source-docs/io.circe.Json"), null))
          (list, page)
      yield
        val (list, page) = results
        assertTrue(
          !isError(list),
          text(list).contains("source-docs/io.circe.Json"),
          !isError(page),
          text(page).contains("A data type representing possible JSON values."),
        )
    @@ MavenCentralRetry.aspect,

    test("/llms lists the symbols, linking to the REST API page"):
      for
        (llms, body) <- get(URL(Path.root / "llms" / "io.circe" / "circe-core_3" / "0.15.0-M1"))
      yield
        assertTrue(
          llms.status == Status.Ok,
          body.contains("[io.circe.Json](https://www.javadocs.dev/api/javadoc-symbol?groupId=io.circe&artifactId=circe-core_3&version=0.15.0-M1&link=source-docs%2Fio.circe.Json)"),
        )
    @@ MavenCentralRetry.aspect,

    test("browse: the version page lists the declarations, each with an HTML page"):
      val base = Path.root / "io.circe" / "circe-core_3" / "0.15.0-M1"
      for
        (version, index)    <- get(URL(base))
        (page, html)        <- get(URL(base / "source-docs" / "io.circe.Json"))
        (obj, objHtml)      <- get(URL(base / "source-docs" / "io.circe.Json$"))
        (markdown, md)      <- Web.appWithMiddleware.runZIO(
                                 Request.get(URL(base / "source-docs" / "io.circe.Json")).addHeader(ff).addHeader(Header.Accept(MediaType.text.markdown))
                               ).flatMap(r => r.body.asString.orDie.map(r -> _))
        (unknown, _)        <- get(URL(base / "source-docs" / "io.circe.NoSuchThing"))
        (missingJar, log4j) <- get(URL(Path.root / "org.apache.logging.log4j" / "log4j-api" / "3.0.0-beta2"))
      yield assertTrue(
        version.status == Status.Ok,
        index.contains("no usable javadoc jar"),
        // `<wbr/>`: line-break hints in long names (UI.breakable).
        index.replace("<wbr/>", "").contains("<h2>io.circe</h2>"),
        index.contains("href=\"/io.circe/circe-core_3/0.15.0-M1/source-docs/io.circe.Json\""),
        index.contains("href=\"/io.circe/circe-core_3/0.15.0-M1/source-docs/io.circe.Json$\""),
        page.status == Status.Ok,
        page.header(Header.ContentType).exists(_.mediaType.matches(MediaType.text.html)),
        html.replace("<wbr/>", "").contains("<h2>class io.circe.Json</h2>"),
        html.contains("A data type representing possible JSON values."),
        html.contains("<h3 id=\"member-"),
        html.contains("noSpaces"),
        html.contains("io/circe/Json.scala"),
        obj.status == Status.Ok,
        objHtml.replace("<wbr/>", "").contains("<h2>object io.circe.Json</h2>"),
        markdown.status == Status.Ok,
        md.startsWith("# class io.circe.Json"),
        unknown.status == Status.NotFound,
        missingJar.status == Status.Ok,
        log4j.contains("/org.apache.logging.log4j/log4j-api/3.0.0-beta2/source-docs/org.apache.logging.log4j.LogManager"),
      )
    @@ MavenCentralRetry.aspect,

    test("symbol search finds a class read from the sources"):
      for
        contents <- ApiDocs.contents(log4j)
        _        <- SymbolSearch.update(log4j, contents)
        found    <- SymbolSearch.search("org.apache.logging.log4j.LogManager")
      yield
        assertTrue(found.exists(_.artifactId.toString == "log4j-api"))
    @@ MavenCentralRetry.aspect,
  ).provide(
    Server.defaultWith(_.onAnyOpenPort),
    LoggingClient.layer,
    MavenCentral.MavenCentralRepo.live,
    App.latestCacheLayer,
    App.javadocCacheLayer,
    App.sourcesCacheLayer,
    PostgresContainer.freshDatabase,
    SymbolIndex.layer,
    MavenCache.layer,
    SourceDocsStore.layer,
    SymbolSearch.herokuInferenceLayer.orElse(MockInference.layer),
    suiteGuard,
    App.symbolSearchGuardLayer,
    Scope.default,
  ) @@ withLiveClock @@ withLiveRandom @@ withLiveSystem @@ timeout(5.minutes) @@ sequential
