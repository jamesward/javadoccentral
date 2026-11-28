import com.jamesward.zio_mavencentral.MavenCentral
import com.jamesward.zio_mavencentral.MavenCentral.{*, given}
import com.jamesward.zio_http_guard.guard.Guard
import io.modelcontextprotocol.client.McpClient
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport
import io.modelcontextprotocol.spec.McpSchema as JMcpSchema
import zio.*
import zio.direct.*
import zio.http.*
import zio.json.*
import zio.json.ast.Json
import zio.test.*
import zio.test.Assertion.failsWithA
import zio.test.TestAspect.*

import java.time.Duration as JDuration

/**
 * Kotlin libraries across every javadocs.dev surface: `Extractor`, the REST API, the browse
 * pages, `/llms` and the MCP tools.
 *
 * Kotlin Multiplatform libraries publish differently from Java and Scala ones, and these
 * three show the shapes seen on Maven Central (checked Nov 2026):
 *
 *  - **kotlinx.coroutines** (`kotlinx-coroutines-core`): the KMP root module publishes no
 *    javadoc jar at all (404), and the `-jvm` module an empty one (just a manifest). Their
 *    sources jars are laid out by source set (`commonMain/`, `concurrentMain/`, `jvmMain/`),
 *    not by package.
 *  - **Splitties App Context** (`splitties-appctx`): an Android library whose javadoc jar is
 *    empty and whose sources sit under `androidMain/splitties/init/`.
 *  - **Okio** (`okio-jvm`): an empty javadoc jar, sources under `jvmMain/okio/`, and files big
 *    enough (`Buffer.kt`, ~22 KB) that agents need `grep` / line ranges.
 *
 * Neither their POMs nor their Gradle `.module` metadata point anywhere else for docs (the
 * `.module` files only declare `documentation`/`sources` variants), so on Maven Central the
 * KDoc comments in the sources jars are the only docs. The javadoc side must say so, pointing
 * at the sources tools (never a 5xx, and never "pass a valid link" when no link can work),
 * and the sources side must carry the agent. The Kotlin dokka HTML format (`scripts/pages.json`) is covered by
 * `ExtractorSpec` / `McpSpec` with ktor-io-jvm; dokka's markdown (GFM) format, which
 * okio-jvm 3.0.0-3.16.0 shipped, is covered here.
 *
 * Versions are pinned, except where a test checks "latest", which compares against
 * `Extractor.latest` rather than a fixed version.
 */
object KotlinLibsSpec extends ZIOSpecDefault:

  /** What a library's javadoc jar looks like on Maven Central. */
  private enum JavadocJar derives CanEqual:
    /** No `-javadoc.jar` is published (Maven Central answers 404). */
    case Missing
    /** A `-javadoc.jar` holding nothing but `META-INF/MANIFEST.MF`. */
    case Empty

  /** A Kotlin library under test.
   *  @param sourceFile a `.kt` file in its sources jar
   *  @param declaration text that file must contain (a public declaration), used as a `grep` */
  private case class Lib(label: String, gav: GroupArtifactVersion, javadoc: JavadocJar, sourceFile: String, declaration: String, sourceRoot: String)

  private val coroutines = Lib(
    "kotlinx.coroutines (KMP root)",
    gav("org.jetbrains.kotlinx", "kotlinx-coroutines-core", "1.11.0"),
    JavadocJar.Missing,
    "commonMain/Builders.common.kt",
    "public fun CoroutineScope.launch(",
    "commonMain/",
  )

  private val coroutinesJvm = Lib(
    "kotlinx.coroutines (JVM)",
    gav("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.11.0"),
    JavadocJar.Empty,
    "jvmMain/Dispatchers.kt",
    "public actual object Dispatchers",
    "jvmMain/",
  )

  private val splitties = Lib(
    "Splitties appctx",
    gav("com.louiscad.splitties", "splitties-appctx", "3.0.0"),
    JavadocJar.Empty,
    "androidMain/splitties/init/AppCtx.kt",
    "val appCtx: Context",
    "androidMain/",
  )

  private val okio = Lib(
    "Okio (JVM)",
    gav("com.squareup.okio", "okio-jvm", "3.18.2"),
    JavadocJar.Empty,
    "jvmMain/okio/Buffer.kt",
    "actual class Buffer",
    "jvmMain/",
  )

  private val libs = List(coroutines, coroutinesJvm, splitties, okio)

  /** The last okio-jvm with docs: 3.0.0-3.16.0 publish dokka's markdown (GFM) output, not HTML. */
  private val okioDokka = gav("com.squareup.okio", "okio-jvm", "3.16.0")

  // --- helpers (kept out of `defer`: zio-direct rejects mutable collections inside it) ---

  private val ff = Header.Custom("X-Forwarded-For", "192.168.1.101")

  private def get(url: URL): ZIO[Guard & MavenCache & SourceDocsStore & Extractor.JavadocCache & Extractor.SourcesCache & Extractor.LatestCache & Client & MavenCentralRepo & SymbolIndex & SymbolSearch.HerokuInference & SymbolSearch.SymbolSearchGuard & Scope, Nothing, (Response, String)] =
    Web.appWithMiddleware.runZIO(Request.get(url).addHeader(ff)).flatMap: response =>
      response.body.asString.orDie.map(response -> _)

  private def apiUrl(endpoint: String, lib: Lib, extra: (String, String)*): URL =
    URL(Path.root / "api" / endpoint, queryParams = QueryParams(
      "groupId" -> lib.gav.groupId.toString, ("artifactId" -> lib.gav.artifactId.toString) +: ("version" -> lib.gav.version.toString) +: extra*
    ))

  private def versionPath(lib: Lib): Path =
    Path.root / lib.gav.groupId.toString / lib.gav.artifactId.toString / lib.gav.version.toString

  private def jsonLinks(body: String): List[String] =
    body.fromJson[List[Json.Obj]].toOption.toList.flatten.flatMap(_.get("link").flatMap(_.asString))

  private def isNumberedLine(line: String): Boolean =
    "^\\d+: ".r.findFirstIn(line).isDefined

  private def numberedLines(text: String): List[String] =
    text.linesIterator.filter(isNumberedLine).toList

  private def hasPackage(text: String): Boolean =
    text.linesIterator.exists(_.startsWith("package "))

  /** Every file in the sources jar is Kotlin source or jar metadata (a JVM module also
   *  ships its `module-info.java`, e.g. `jvmMain/module-info.java` in coroutines). */
  private def onlyKotlin(paths: Set[String]): Boolean =
    paths.forall(path => path.endsWith(".kt") || path.endsWith("/module-info.java") || path.startsWith("META-INF/"))

  /**
   * The suite's guard, with a big `new-key` budget: every request for an uncached GAV costs
   * one, and `MavenCentralRetry` retries during an outage would otherwise run it out (see
   * `AppSpec.suiteGuard`).
   */
  private val suiteGuard: ZLayer[Extractor.JavadocCache, Config.Error, Guard] =
    ZLayer.scopedEnvironment:
      ZIO.withConfigProvider(ConfigProvider.fromMap(Map("GUARD_NEW_KEYS_PER_CLIENT" -> "10000")).orElse(ConfigProvider.defaultProvider)):
        JavadocsGuard.layer.build

  // --- MCP client (same transport as McpSpec) ---

  private def withMcpClient[A](port: Int)(f: io.modelcontextprotocol.client.McpSyncClient => A): Task[A] =
    ZIO.attemptBlocking:
      val transport = HttpClientStreamableHttpTransport.builder(s"http://localhost:$port").endpoint("/mcp").build()
      val client = McpClient.sync(transport)
        .requestTimeout(JDuration.ofSeconds(30))
        .clientInfo(JMcpSchema.Implementation.builder("javadoccentral-kotlin-spec", "1.0.0").build())
        .build()
      try
        client.initialize()
        f(client)
      finally
        client.close()

  private def gavArgs(lib: Lib, extra: (String, Object)*): java.util.Map[String, Object] =
    val map = java.util.HashMap[String, Object]()
    map.put("groupId", lib.gav.groupId.toString)
    map.put("artifactId", lib.gav.artifactId.toString)
    map.put("version", lib.gav.version.toString)
    extra.foreach((k, v) => map.put(k, v))
    map

  private def callTool(client: io.modelcontextprotocol.client.McpSyncClient, name: String, args: java.util.Map[String, Object]): JMcpSchema.CallToolResult =
    client.callTool(JMcpSchema.CallToolRequest(name, args, null))

  private def resultText(result: JMcpSchema.CallToolResult): String =
    result.content().get(0).asInstanceOf[JMcpSchema.TextContent].text()

  private def isError(result: JMcpSchema.CallToolResult): Boolean =
    result.isError != null && result.isError

  private val emptyResult = "\"result\"\\s*:\\s*\\[\\s*\\]".r

  // --- tests ---

  private def extractorTests(lib: Lib) =
    suite(s"Extractor - ${lib.label}")(
      test("javadoc symbols: none to list"):
        lib.javadoc match
          case JavadocJar.Missing =>
            assertZIO(Extractor.javadocContents(lib.gav).exit)(failsWithA[NotFoundError])
          case JavadocJar.Empty =>
            defer:
              val handle   = Extractor.javadocJar(lib.gav).run
              val html     = handle.filterEntryNames(_.endsWith(".html")).run
              val contents = Extractor.javadocContents(lib.gav).run
              assertTrue(html.isEmpty, contents.isEmpty)
      @@ MavenCentralRetry.aspect,

      test("javadoc index: a typed error, not a defect"):
        lib.javadoc match
          case JavadocJar.Missing =>
            assertZIO(Extractor.index(lib.gav).exit)(failsWithA[NotFoundError])
          case JavadocJar.Empty =>
            assertZIO(Extractor.index(lib.gav).exit)(failsWithA[Extractor.EmptyJar])
      @@ MavenCentralRetry.aspect,

      test("javadoc page: any link in an empty jar says the jar is empty"):
        lib.javadoc match
          case JavadocJar.Missing =>
            assertZIO(Extractor.javadocSymbolContents(lib.gav, "index.html", Extractor.LinkBase.Jar).exit)(failsWithA[NotFoundError])
          case JavadocJar.Empty =>
            assertZIO(Extractor.javadocSymbolContents(lib.gav, "kotlinx/Anything.html", Extractor.LinkBase.Jar).exit)(failsWithA[Extractor.EmptyJar])
      @@ MavenCentralRetry.aspect,

      test("sources: Kotlin files laid out by source set, with sizes"):
        defer:
          val files = Extractor.sourceContents(lib.gav).run
          val paths = files.map(_.link)
          assertTrue(
            files.exists(f => f.link == lib.sourceFile && f.sizeBytes.exists(_ > 0)),
            paths.exists(_.startsWith(lib.sourceRoot)),
            paths.exists(_.endsWith(".kt")),
            onlyKotlin(paths),
          )
      @@ MavenCentralRetry.aspect,

      test("sources: a file reads back and grep finds its declaration"):
        defer:
          val text     = Extractor.sourceFileContents(lib.gav, lib.sourceFile).run
          val selected = Extractor.selectLines(lib.sourceFile, text, None, None, Some(java.util.regex.Pattern.quote(lib.declaration).nn))
          val lines    = selected.toOption.map(numberedLines).getOrElse(Nil)
          assertTrue(
            text.contains(lib.declaration),
            hasPackage(text),
            lines.nonEmpty,
            lines.forall(_.contains(lib.declaration)),
          )
      @@ MavenCentralRetry.aspect,
    )

  private def restApiTests(lib: Lib) =
    test(s"REST API - ${lib.label}"):
      defer:
        val expectedLatest = Extractor.latest(lib.gav.noVersion).run
        val (latest, latestBody) = get(URL(Path.root / "api" / "latest-version", queryParams = QueryParams(
          "groupId" -> lib.gav.groupId.toString, "artifactId" -> lib.gav.artifactId.toString,
        ))).run
        val (symbols, symbolsBody) = get(apiUrl("list-javadoc-symbols", lib)).run
        val (index, indexBody)     = get(apiUrl("javadoc-index", lib)).run
        val (page, pageBody)       = get(apiUrl("javadoc-symbol", lib, "link" -> "index.html")).run
        val (files, filesBody)     = get(apiUrl("list-source-files", lib)).run
        val (source, sourceBody)   = get(apiUrl("source-file", lib, "link" -> lib.sourceFile)).run
        val (grep, grepBody)       = get(apiUrl("source-file", lib, "link" -> lib.sourceFile, "grep" -> lib.declaration)).run
        val (range, rangeBody)     = get(apiUrl("source-file", lib, "link" -> lib.sourceFile, "startLine" -> "1", "endLine" -> "5")).run

        val javadocAnswered = lib.javadoc match
          // The listing says there is no javadoc jar and points at the sources tools.
          case JavadocJar.Missing =>
            symbols.status == Status.NotFound && symbolsBody.contains("list_source_files") &&
              index.status == Status.NotFound && indexBody.contains("list_source_files")
          // An empty listing is an answer (the tool description tells agents to fall back
          // to list_source_files); reading a page says the jar is empty and where to go.
          case JavadocJar.Empty =>
            symbols.status == Status.Ok && symbolsBody.fromJson[List[Json]].toOption.exists(_.isEmpty) &&
              index.status == Status.NotFound && indexBody.contains("is empty") && indexBody.contains("list_source_files") &&
              page.status == Status.NotFound && pageBody.contains("is empty") && !pageBody.contains("Pass a `link`")

        assertTrue(
          latest.status == Status.Ok,
          latestBody == s"\"$expectedLatest\"",
          javadocAnswered,
          files.status == Status.Ok,
          jsonLinks(filesBody).contains(lib.sourceFile),
          source.status == Status.Ok,
          sourceBody.contains(lib.declaration),
          grep.status == Status.Ok,
          grepBody.contains(lib.declaration),
          numberedLines(grepBody.fromJson[String].getOrElse(grepBody)).nonEmpty,
          range.status == Status.Ok,
          rangeBody.contains("Lines 1-5 of"),
        )
    @@ MavenCentralRetry.aspect

  private def browseTests(lib: Lib) =
    test(s"browse pages - ${lib.label}"):
      defer:
        val expectedLatest = Extractor.latest(lib.gav.noVersion).run
        val (latest, _)        = get(URL(Path.root / lib.gav.groupId.toString / lib.gav.artifactId.toString / "latest")).run
        val (artifact, _)      = get(URL(Path.root / lib.gav.groupId.toString / lib.gav.artifactId.toString)).run
        val (version, html)    = get(URL(versionPath(lib))).run
        val (llms, llmsBody)   = get(URL(Path.root / "llms" / lib.gav.groupId.toString / lib.gav.artifactId.toString / lib.gav.version.toString)).run
        val (indexHtml, _)     = get(URL(versionPath(lib) / "index.html")).run

        val versionAnswered = lib.javadoc match
          // No javadoc jar: the "no javadoc" page, listing the versions that exist.
          case JavadocJar.Missing => version.status == Status.NotFound && html.contains(lib.gav.version.toString)
          // An empty jar: the page says so and links to the sources, not an empty file list.
          case JavadocJar.Empty =>
            version.status == Status.Ok && html.contains("is empty") && !html.contains("does not contain an index.html") &&
              html.contains(s"/api/list-source-files?groupId=${lib.gav.groupId}")

        val indexAnswered = lib.javadoc match
          // No javadoc jar: back to the version page, which explains.
          case JavadocJar.Missing =>
            indexHtml.status.isRedirection && indexHtml.headers.get(Header.Location).exists(_.url.path == versionPath(lib))
          case JavadocJar.Empty => indexHtml.status == Status.NotFound

        val llmsAnswered = lib.javadoc match
          case JavadocJar.Missing => llms.status == Status.NotFound
          case JavadocJar.Empty   =>
            llms.status == Status.Ok && llmsBody.contains(s"# ${lib.gav.groupId}:${lib.gav.artifactId} ${lib.gav.version}") &&
              llmsBody.contains("documents no symbols") && llmsBody.contains("list_source_files")

        assertTrue(
          latest.status.isRedirection,
          latest.headers.get(Header.Location).exists(_.url.path == Path.root / lib.gav.groupId.toString / lib.gav.artifactId.toString / expectedLatest.toString),
          artifact.status.isSuccess || artifact.status.isRedirection,
          versionAnswered,
          llmsAnswered,
          indexAnswered,
        )
    @@ MavenCentralRetry.aspect

  private def mcpTests(lib: Lib) =
    test(s"MCP tools - ${lib.label}"):
      for
        port <- Server.install(Web.appWithMiddleware)
        results <- withMcpClient(port): client =>
          (
            callTool(client, "get_latest_version", java.util.Map.of[String, Object]("groupId", lib.gav.groupId.toString, "artifactId", lib.gav.artifactId.toString)),
            callTool(client, "list_javadoc_symbols", gavArgs(lib)),
            callTool(client, "get_javadoc_index", gavArgs(lib)),
            callTool(client, "list_source_files", gavArgs(lib)),
            callTool(client, "get_source_file", gavArgs(lib, "link" -> lib.sourceFile, "grep" -> lib.declaration)),
          )
        expectedLatest <- Extractor.latest(lib.gav.noVersion)
      yield
        val (latest, symbols, index, files, source) = results
        val javadocAnswered = lib.javadoc match
          case JavadocJar.Missing => isError(symbols) && resultText(symbols).contains("list_source_files")
          case JavadocJar.Empty   => !isError(symbols) && emptyResult.findFirstIn(resultText(symbols)).isDefined
        assertTrue(
          !isError(latest),
          resultText(latest).contains(expectedLatest.toString),
          javadocAnswered,
          isError(index),
          // A worded error, not zio-http-mcp's generic defect message, pointing at the sources.
          resultText(index).contains(lib.gav.artifactId.toString),
          resultText(index).contains("list_source_files"),
          !isError(files),
          resultText(files).contains(lib.sourceFile),
          files.structuredContent() != null,
          !isError(source),
          resultText(source).contains(lib.declaration),
          numberedLines(resultText(source)).nonEmpty,
        )
    @@ MavenCentralRetry.aspect

  def spec = suite("Kotlin libraries")(
    suite("Extractor")(libs.map(extractorTests)*),
    suite("REST API")(libs.map(restApiTests)*),
    suite("browse")(libs.map(browseTests)*),
    suite("MCP")(libs.map(mcpTests)*),

    suite("dokka markdown (GFM) javadoc")(
      test("parseDokkaPackageList keeps classes and top-level declarations, skips members"):
        // As dokka writes it: a unit separator (<US>) between the DRI and the page path.
        val contents = Extractor.parseDokkaPackageList(
          """$dokka.format:gfm-v1
            |$dokka.linkExtension:md
            |$dokka.location:okio////PointingToDeclaration/<US>okio/okio/index.md
            |$dokka.location:okio/Buffer///PointingToDeclaration/<US>okio/okio/-buffer/index.md
            |$dokka.location:okio/Buffer/clear/#/PointingToDeclaration/<US>okio/okio/-buffer/clear.md
            |$dokka.location:okio/Buffer.UnsafeCursor///PointingToDeclaration/<US>okio/okio/-buffer/-unsafe-cursor/index.md
            |$dokka.location:okio//buffer/okio.Sink#/PointingToDeclaration/<US>okio/okio/buffer.md
            |$dokka.location:okio//buffer/okio.Source#/PointingToDeclaration/<US>okio/okio/buffer.md
            |$dokka.location:okio/Buffer/write/#kotlin.ByteArray/PointingToCallableParameters(0)/<US>okio/okio/-buffer/write.md
            |$dokka.location:/RootClass///PointingToDeclaration/root/-root-class/index.md
            |okio
            |""".stripMargin.replace("<US>", "\u001f"))
        assertTrue(
          contents.map(c => c.fqn -> c.link) == Set(
            "okio.Buffer"              -> "okio/okio/-buffer/index.md",
            "okio.Buffer.UnsafeCursor" -> "okio/okio/-buffer/-unsafe-cursor/index.md",
            "okio.buffer"              -> "okio/okio/buffer.md",
            "RootClass"                -> "root/-root-class/index.md",
          ),
          // A plain javadoc package-list has no dokka locations.
          Extractor.parseDokkaPackageList("okio\nokio.internal\n").isEmpty,
        )
      ,
      test("Extractor: symbols from okio-jvm 3.16.0, each linking to a page in the jar"):
        defer:
          val handle   = Extractor.javadocJar(okioDokka).run
          val contents = Extractor.javadocContents(okioDokka).run
          val missing  = ZIO.filter(contents.toList)(c => handle.hasEntry(c.link).map(!_)).run
          val fqns     = contents.map(_.fqn)
          val hasIndexHtml = handle.hasEntry("index.html").run
          assertTrue(
            !hasIndexHtml,
            contents.exists(c => c.fqn == "okio.Buffer" && c.link == "okio/okio/-buffer/index.md"),
            fqns.contains("okio.Buffer.UnsafeCursor"),
            fqns.contains("okio.FileSystem"),
            fqns.contains("okio.buffer"),
            !fqns.contains("okio.Buffer.clear"),
            missing.isEmpty,
          )
      @@ MavenCentralRetry.aspect,

      test("Extractor: okio 3.0.0 (the KMP root module) lists its symbols too"):
        defer:
          val contents = Extractor.javadocContents(gav("com.squareup.okio", "okio", "3.0.0")).run
          assertTrue(contents.exists(c => c.fqn == "okio.Buffer" && c.link == "okio/okio/-buffer/index.md"))
      @@ MavenCentralRetry.aspect,

      test("REST API: index, filtered symbols, a page with jar-path links, and symbol search"):
        val dokka = okio.copy(gav = okioDokka)
        defer:
          val (index, indexBody)     = get(apiUrl("javadoc-index", dokka)).run
          val (symbols, symbolsBody) = get(apiUrl("list-javadoc-symbols", dokka, "filter" -> "UnsafeCursor")).run
          val (page, pageBody)       = get(apiUrl("javadoc-symbol", dokka, "link" -> "okio/okio/-buffer/index.md")).run
          val (found, foundBody)     = get(URL(Path.root / "api" / "symbol-to-artifact", queryParams = QueryParams("query" -> "okio.Buffer.UnsafeCursor"))).run
          assertTrue(
            index.status == Status.Ok,
            indexBody.contains("](okio/okio/index.md)"),
            symbols.status == Status.Ok,
            jsonLinks(symbolsBody) == List("okio/okio/-buffer/-unsafe-cursor/index.md"),
            page.status == Status.Ok,
            pageBody.contains("# Buffer"),
            // `../-buffered-source/index.md` in the page, resolved against its jar path.
            pageBody.contains("](okio/okio/-buffered-source/index.md)"),
            !pageBody.contains("](../"),
            found.status == Status.Ok,
            foundBody.contains("okio-jvm"),
          )
      @@ MavenCentralRetry.aspect,

      test("MCP: list_javadoc_symbols feeds get_javadoc_symbol"):
        val dokka = okio.copy(gav = okioDokka)
        for
          port <- Server.install(Web.appWithMiddleware)
          results <- withMcpClient(port): client =>
            val symbols = callTool(client, "list_javadoc_symbols", gavArgs(dokka, "filter" -> "okio.Buffer UnsafeCursor"))
            val link    = "\"link\"\\s*:\\s*\"([^\"]+)\"".r.findFirstMatchIn(resultText(symbols)).map(_.group(1)).getOrElse("")
            (symbols, link, callTool(client, "get_javadoc_symbol", gavArgs(dokka, "link" -> link)), callTool(client, "get_javadoc_index", gavArgs(dokka)))
        yield
          val (symbols, link, page, index) = results
          assertTrue(
            !isError(symbols),
            link == "okio/okio/-buffer/-unsafe-cursor/index.md",
            !isError(page),
            resultText(page).contains("UnsafeCursor"),
            !isError(index),
            resultText(index).contains("okio"),
          )
      @@ MavenCentralRetry.aspect,

      test("browse: the version page lists the markdown pages, served as text/markdown; /llms lists symbols"):
        val okio316 = versionPath(okio.copy(gav = okioDokka))
        defer:
          val (version, html) = get(URL(okio316)).run
          val (page, md)      = get(URL(okio316 / "okio" / "okio" / "-buffer" / "index.md")).run
          val (llms, llmsMd)  = get(URL(Path.root / "llms" / "com.squareup.okio" / "okio-jvm" / "3.16.0")).run
          assertTrue(
            version.status == Status.Ok,
            html.contains("okio/okio/-buffer/index.md"),
            page.status == Status.Ok,
            page.header(Header.ContentType).exists(_.mediaType.matches(MediaType.text.markdown)),
            md.contains("# Buffer"),
            llms.status == Status.Ok,
            llmsMd.contains("[okio.Buffer](https://www.javadocs.dev/com.squareup.okio/okio-jvm/3.16.0/okio/okio/-buffer/index.md)"),
          )
      @@ MavenCentralRetry.aspect,
    ),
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
