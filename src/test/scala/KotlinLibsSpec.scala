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
 * KDoc comments in the sources jars are the only docs. The raw javadoc reads say the jar is
 * missing or empty (never a 5xx, never "pass a valid link"), and every docs surface (MCP,
 * REST, browse, `/llms`) serves the declarations `KotlinSource` reads from the sources. The Kotlin dokka HTML format (`scripts/pages.json`) is covered by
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
  private case class Lib(label: String, gav: GroupArtifactVersion, javadoc: JavadocJar, sourceFile: String, declaration: String, sourceRoot: String, expected: Expected)

  /** A declaration the docs read from the sources must have; `doc` is part of its KDoc. */
  private case class Expected(fqn: String, id: String, kind: String, doc: Option[String]):
    def link: String = s"source-docs/$id"

  private val coroutines = Lib(
    "kotlinx.coroutines (KMP root)",
    gav("org.jetbrains.kotlinx", "kotlinx-coroutines-core", "1.11.0"),
    JavadocJar.Missing,
    "commonMain/Builders.common.kt",
    "public fun CoroutineScope.launch(",
    "commonMain/",
    Expected("kotlinx.coroutines.launch", "kotlinx.coroutines.launch", "fun", Some("Launches a new *child coroutine*")),
  )

  private val coroutinesJvm = Lib(
    "kotlinx.coroutines (JVM)",
    gav("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.11.0"),
    JavadocJar.Empty,
    "jvmMain/Dispatchers.kt",
    "public actual object Dispatchers",
    "jvmMain/",
    Expected("kotlinx.coroutines.Dispatchers", "kotlinx.coroutines.Dispatchers$", "object", Some("Groups various implementations of `CoroutineDispatcher`.")),
  )

  private val splitties = Lib(
    "Splitties appctx",
    gav("com.louiscad.splitties", "splitties-appctx", "3.0.0"),
    JavadocJar.Empty,
    "androidMain/splitties/init/AppCtx.kt",
    "val appCtx: Context",
    "androidMain/",
    Expected("splitties.init.appCtx", "splitties.init.appCtx", "val", Some("is initialized before")),
  )

  private val okio = Lib(
    "Okio (JVM)",
    gav("com.squareup.okio", "okio-jvm", "3.18.2"),
    JavadocJar.Empty,
    "jvmMain/okio/Buffer.kt",
    "actual class Buffer",
    "jvmMain/",
    // The jvm module carries only the `actual`, which has no KDoc of its own.
    Expected("okio.Buffer", "okio.Buffer", "class", None),
  )

  private val libs = List(coroutines, coroutinesJvm, splitties, okio)

  /** The last okio-jvm with docs: 3.0.0-3.16.0 publish dokka's markdown (GFM) output, not HTML. */
  private val okioDokka = gav("com.squareup.okio", "okio-jvm", "3.16.0")

  // --- helpers ---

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
  private val suiteGuard: ZLayer[Extractor.JavadocCache & Extractor.SourcesCache & MavenCache, Config.Error, Guard] =
    ZLayer.scopedEnvironment:
      ZIO.withConfigProvider(ConfigProvider.fromMap(Map("GUARD_NEW_KEYS_PER_CLIENT" -> "10000", "GUARD_METADATA_NEW_KEYS_PER_CLIENT" -> "10000")).orElse(ConfigProvider.defaultProvider)):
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


  // --- tests ---

  private def extractorTests(lib: Lib) =
    suite(s"Extractor - ${lib.label}")(
      test("javadoc symbols: none to list"):
        lib.javadoc match
          case JavadocJar.Missing =>
            assertZIO(Extractor.javadocContents(lib.gav).exit)(failsWithA[NotFoundError])
          case JavadocJar.Empty =>
            for
              handle   <- Extractor.javadocJar(lib.gav)
              html     <- handle.filterEntryNames(_.endsWith(".html"))
              contents <- Extractor.javadocContents(lib.gav)
            yield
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

      test("API docs: declarations read from the Kotlin sources, with their KDoc"):
        for
          contents <- ApiDocs.contents(lib.gav)
          page     <- ApiDocs.page(lib.gav, lib.expected.link)
          index    <- ApiDocs.index(lib.gav)
        yield assertTrue(
          contents.exists(c => c.fqn == lib.expected.fqn && c.link == lib.expected.link && c.kind == lib.expected.kind),
          page.startsWith(s"# ${lib.expected.kind} ${lib.expected.fqn}"),
          page.contains("```kotlin\n"),
          lib.expected.doc.forall(page.contains),
          index.contains("sources jar"),
        )
      @@ MavenCentralRetry.aspect,

      test("sources: Kotlin files laid out by source set, with sizes"):
        for
          files <- Extractor.sourceContents(lib.gav)
          paths = files.map(_.link)
        yield
          assertTrue(
            files.exists(f => f.link == lib.sourceFile && f.sizeBytes.exists(_ > 0)),
            paths.exists(_.startsWith(lib.sourceRoot)),
            paths.exists(_.endsWith(".kt")),
            onlyKotlin(paths),
          )
      @@ MavenCentralRetry.aspect,

      test("sources: a file reads back and grep finds its declaration"):
        for
          text     <- Extractor.sourceFileContents(lib.gav, lib.sourceFile)
          selected = Extractor.selectLines(lib.sourceFile, text, None, None, Some(java.util.regex.Pattern.quote(lib.declaration).nn))
          lines    = selected.toOption.map(numberedLines).getOrElse(Nil)
        yield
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
      for
        expectedLatest         <- Extractor.latest(lib.gav.noVersion)
        (latest, latestBody)   <- get(URL(Path.root / "api" / "latest-version", queryParams = QueryParams(
          "groupId" -> lib.gav.groupId.toString, "artifactId" -> lib.gav.artifactId.toString,
        )))
        (symbols, symbolsBody) <- get(apiUrl("list-javadoc-symbols", lib))
        (index, indexBody)     <- get(apiUrl("javadoc-index", lib))
        (page, pageBody)       <- get(apiUrl("javadoc-symbol", lib, "link" -> "index.html"))
        (decl, declBody)       <- get(apiUrl("javadoc-symbol", lib, "link" -> lib.expected.link))
        (files, filesBody)     <- get(apiUrl("list-source-files", lib))
        (source, sourceBody)   <- get(apiUrl("source-file", lib, "link" -> lib.sourceFile))
        (grep, grepBody)       <- get(apiUrl("source-file", lib, "link" -> lib.sourceFile, "grep" -> lib.declaration))
        (range, rangeBody)     <- get(apiUrl("source-file", lib, "link" -> lib.sourceFile, "startLine" -> "1", "endLine" -> "5"))

        // A jar path that isn't there: for an empty jar, the error says the jar is empty.
        pageAnswered           = lib.javadoc match
          case JavadocJar.Missing => page.status == Status.NotFound && pageBody.contains("list_source_files")
          case JavadocJar.Empty   => page.status == Status.NotFound && pageBody.contains("is empty") && !pageBody.contains("Pass a `link`")

      yield
        assertTrue(
          latest.status == Status.Ok,
          latestBody == s"\"$expectedLatest\"",
          symbols.status == Status.Ok,
          jsonLinks(symbolsBody).contains(lib.expected.link),
          index.status == Status.Ok,
          indexBody.contains("sources jar"),
          decl.status == Status.Ok,
          lib.expected.doc.forall(d => declBody.fromJson[String].exists(_.contains(d))),
          pageAnswered,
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
      for
        expectedLatest   <- Extractor.latest(lib.gav.noVersion)
        (latest, _)      <- get(URL(Path.root / lib.gav.groupId.toString / lib.gav.artifactId.toString / "latest"))
        (artifact, _)    <- get(URL(Path.root / lib.gav.groupId.toString / lib.gav.artifactId.toString))
        (version, html)  <- get(URL(versionPath(lib)))
        (llms, llmsBody) <- get(URL(Path.root / "llms" / lib.gav.groupId.toString / lib.gav.artifactId.toString / lib.gav.version.toString))
        (indexHtml, _)   <- get(URL(versionPath(lib) / "index.html"))

        (decl, declHtml) <- get(URL(versionPath(lib) / "source-docs" / lib.expected.id))

        indexAnswered    = lib.javadoc match
          // No javadoc jar: back to the version page, which explains.
          case JavadocJar.Missing =>
            indexHtml.status.isRedirection && indexHtml.headers.get(Header.Location).exists(_.url.path == versionPath(lib))
          case JavadocJar.Empty => indexHtml.status == Status.NotFound


      yield
        assertTrue(
          latest.status.isRedirection,
          latest.headers.get(Header.Location).exists(_.url.path == Path.root / lib.gav.groupId.toString / lib.gav.artifactId.toString / expectedLatest.toString),
          artifact.status.isSuccess || artifact.status.isRedirection,
          // The version page lists the declarations read from the sources.
          version.status == Status.Ok,
          html.contains("no usable javadoc jar"),
          html.contains(s"${versionPath(lib)}/${lib.expected.link}"),
          decl.status == Status.Ok,
          // `<wbr/>`: line-break hints in long names (UI.breakable).
          declHtml.replace("<wbr/>", "").contains(s"<h2>${lib.expected.kind} ${lib.expected.fqn}</h2>"),
          // The doc's text up to its first markup, which the HTML renders as tags.
          lib.expected.doc.forall(d => declHtml.contains(d.takeWhile(c => c != '`' && c != '*'))),
          llms.status == Status.Ok,
          llmsBody.contains(s"[${lib.expected.fqn}]("),
          indexAnswered,
        )
    @@ MavenCentralRetry.aspect

  private def mcpTests(lib: Lib) =
    test(s"MCP tools - ${lib.label}"):
      for
        port           <- Server.install(Web.appWithMiddleware)
        results        <- withMcpClient(port): client =>
          (
            callTool(client, "get_latest_version", java.util.Map.of[String, Object]("groupId", lib.gav.groupId.toString, "artifactId", lib.gav.artifactId.toString)),
            callTool(client, "list_javadoc_symbols", gavArgs(lib, "full" -> java.lang.Boolean.TRUE)),
            callTool(client, "get_javadoc_index", gavArgs(lib)),
            callTool(client, "list_source_files", gavArgs(lib)),
            callTool(client, "get_source_file", gavArgs(lib, "link" -> lib.sourceFile, "grep" -> lib.declaration)),
            callTool(client, "get_javadoc_symbol", gavArgs(lib, "link" -> lib.expected.link)),
          )
        expectedLatest <- Extractor.latest(lib.gav.noVersion)
      yield
        val (latest, symbols, index, files, source, decl) = results
        assertTrue(
          !isError(latest),
          resultText(latest).contains(expectedLatest.toString),
          !isError(symbols),
          resultText(symbols).contains(lib.expected.link),
          !isError(index),
          resultText(index).contains("sources jar"),
          !isError(decl),
          lib.expected.doc.forall(resultText(decl).contains),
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
        for
          handle       <- Extractor.javadocJar(okioDokka)
          contents     <- Extractor.javadocContents(okioDokka)
          missing      <- ZIO.filter(contents.toList)(c => handle.hasEntry(c.link).map(!_))
          fqns         = contents.map(_.fqn)
          hasIndexHtml <- handle.hasEntry("index.html")
        yield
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
        for
          contents <- Extractor.javadocContents(gav("com.squareup.okio", "okio", "3.0.0"))
        yield
          assertTrue(contents.exists(c => c.fqn == "okio.Buffer" && c.link == "okio/okio/-buffer/index.md"))
      @@ MavenCentralRetry.aspect,

      test("REST API: index, filtered symbols, a page with jar-path links, and symbol search"):
        val dokka = okio.copy(gav = okioDokka)
        for
          (index, indexBody)     <- get(apiUrl("javadoc-index", dokka))
          (symbols, symbolsBody) <- get(apiUrl("list-javadoc-symbols", dokka, "filter" -> "UnsafeCursor"))
          (page, pageBody)       <- get(apiUrl("javadoc-symbol", dokka, "link" -> "okio/okio/-buffer/index.md"))
          (found, foundBody)     <- get(URL(Path.root / "api" / "symbol-to-artifact", queryParams = QueryParams("query" -> "okio.Buffer.UnsafeCursor")))
        yield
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
          port    <- Server.install(Web.appWithMiddleware)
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
        for
          (version, html) <- get(URL(okio316))
          (page, md)      <- get(URL(okio316 / "okio" / "okio" / "-buffer" / "index.md"))
          (llms, llmsMd)  <- get(URL(Path.root / "llms" / "com.squareup.okio" / "okio-jvm" / "3.16.0"))
        yield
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

      // Browsing a version page is what adds most artifacts to search. These two versions have no
      // `index.html` (whose load used to be the only browse trigger), and no other test indexes them.
      test("browse: a version page with no index.html adds the artifact to search"):
        val pages = List(
          gav("com.louiscad.splitties", "splitties-toast", "3.0.0"), // docs from the sources jar
          gav("com.squareup.okio", "okio", "3.0.0"),                 // dokka markdown pages
        )
        def indexed(g: GroupArtifactVersion) =
          SymbolIndex.indexedVersion(g.noVersion).repeat(
            Schedule.recurUntil[Option[MavenCentral.Version]](_.contains(g.version)) && Schedule.spaced(500.millis) && Schedule.recurs(60)
          ).map(_._1)
        for
          before   <- ZIO.foreach(pages)(g => SymbolIndex.indexedVersion(g.noVersion))
          statuses <- ZIO.foreach(pages)(g => get(URL(Path.root / g.groupId.toString / g.artifactId.toString / g.version.toString)).map(_._1.status))
          after    <- ZIO.foreach(pages)(indexed)
          found    <- ZIO.foreach(pages)(g => SymbolSearch.searchGroupArtifacts(g.artifactId.toString))
        yield
          assertTrue(
            before.forall(_.isEmpty),
            statuses.forall(_ == Status.Ok),
            after == pages.map(g => Some(g.version)),
            pages.zip(found).forall((g, artifacts) => artifacts.contains(g.noVersion)),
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
