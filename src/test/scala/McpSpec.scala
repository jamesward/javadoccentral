import com.jamesward.zio_mavencentral.MavenCentral
import io.modelcontextprotocol.client.McpClient
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport
import io.modelcontextprotocol.spec.McpSchema as JMcpSchema
import zio.*
import zio.http.*
import zio.test.*
import zio.test.TestAspect.*

import java.time.Duration as JDuration

object McpSpec extends ZIOSpecDefault:

  private def withClient[A](port: Int)(f: io.modelcontextprotocol.client.McpSyncClient => A): Task[A] =
    ZIO.attemptBlocking:
      val transport = HttpClientStreamableHttpTransport.builder(s"http://localhost:$port")
        .endpoint("/mcp")
        .build()
      val client = McpClient.sync(transport)
        .requestTimeout(JDuration.ofSeconds(30))
        .clientInfo(JMcpSchema.Implementation.builder("javadoccentral-mcp-spec", "1.0.0").build())
        .build()
      try
        client.initialize()
        f(client)
      finally
        client.close()

  // The raw initialize result, for the serverInfo fields the Java SDK doesn't model (icons, websiteUrl, description).
  private def rawInitialize(port: Int): Task[String] =
    ZIO.scoped:
      for
        response <- Client.batched(
                      Request.post(
                        URL.decode(s"http://localhost:$port/mcp").toOption.get,
                        Body.fromString("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"spec","version":"1"}}}"""),
                      ).addHeader(Header.ContentType(MediaType.application.json))
                        .addHeader(Header.Accept(MediaType.application.json, MediaType.text.`event-stream`))
                    )
        body     <- response.body.asString
      yield body
    .provide(Client.default)

  private def callTool(client: io.modelcontextprotocol.client.McpSyncClient, name: String, args: java.util.Map[String, Object]): JMcpSchema.CallToolResult =
    client.callTool(JMcpSchema.CallToolRequest(name, args, null))

  private def resultText(result: JMcpSchema.CallToolResult): String =
    result.content().get(0).asInstanceOf[JMcpSchema.TextContent].text()

  private def assertNotError(result: JMcpSchema.CallToolResult) =
    assertTrue(result.isError == null || !result.isError)

  private def assertIsError(result: JMcpSchema.CallToolResult) =
    assertTrue(result.isError != null && result.isError)

  // Java artifact (modular javadoc)
  private val javaGroupId = "org.webjars"
  private val javaArtifactId = "webjars-locator-lite"
  private val javaVersion = "1.1.3"

  // Scala artifact
  private val scalaGroupId = "dev.zio"
  private val scalaArtifactId = "zio_3"
  private val scalaVersion = "2.1.9"

  // Kotlin artifact
  private val kotlinGroupId = "io.ktor"
  private val kotlinArtifactId = "ktor-io-jvm"
  private val kotlinVersion = "3.2.3"

  private def listJavadocSymbolsTest(label: String, gid: String, aid: String, ver: String) =
    test(s"list_javadoc_symbols returns non-empty contents for $label"):
      for
        port   <- Server.install(Web.appWithMiddleware)
        result <- withClient(port): client =>
          callTool(client, "list_javadoc_symbols", java.util.Map.of("groupId", gid, "artifactId", aid, "version", ver))
      yield
        val text = resultText(result)
        assertNotError(result) && assertTrue(text.contains("\"link\""), text.contains("\"fqn\""), text != "[]")
    @@ MavenCentralRetry.aspect

  private def javadocSymbolTest(label: String, gid: String, aid: String, ver: String) =
    test(s"get_javadoc_symbol works for $label"):
      for
        port   <- Server.install(Web.appWithMiddleware)
        result <- withClient(port): client =>
          val contentList = resultText(callTool(client, "list_javadoc_symbols", java.util.Map.of[String, Object]("groupId", gid, "artifactId", aid, "version", ver, "full", java.lang.Boolean.TRUE)))
          val linkPattern = """"link"\s*:\s*"([^"]+)"""".r
          val link = linkPattern.findFirstMatchIn(contentList).get.group(1)
          callTool(client, "get_javadoc_symbol", java.util.Map.of("groupId", gid, "artifactId", aid, "version", ver, "link", link))
      yield
        val text = resultText(result)
        assertNotError(result) && assertTrue(text.length > 10)
    @@ MavenCentralRetry.aspect

  private def sourceFilesTest(label: String, gid: String, aid: String, ver: String, ext: String) =
    test(s"list and get source contents for $label"):
      for
        port   <- Server.install(Web.appWithMiddleware)
        result <- withClient(port): client =>
          val sourceList = resultText(callTool(client, "list_source_files", java.util.Map.of("groupId", gid, "artifactId", aid, "version", ver)))
          assertTrue(sourceList.contains(ext) && sourceList != "[]") // assert inline to fail fast
          val filePattern = (""""([^"]+\.""" + ext.stripPrefix(".") + """)"""").r
          val link = filePattern.findFirstMatchIn(sourceList).get.group(1)
          callTool(client, "get_source_file", java.util.Map.of("groupId", gid, "artifactId", aid, "version", ver, "link", link))
      yield
        val text = resultText(result)
        assertNotError(result) && assertTrue(text.length > 50)
    @@ MavenCentralRetry.aspect

  override def spec =
    suite("MCP Integration")(

      // --- tools/list validation ---
      test("tools/list returns all tools with valid schemas"):
        for
          port   <- Server.install(Web.appWithMiddleware)
          tools  <- withClient(port): client =>
            client.listTools().tools()
        yield
          import scala.jdk.CollectionConverters.*
          val toolList = tools.asScala.toList
          val toolNames = toolList.map(_.name()).toSet
          // all tools present
          assertTrue(
            toolNames == Set("get_latest_version", "get_javadoc_index", "list_javadoc_symbols", "get_javadoc_symbol",
              "list_source_files", "get_source_file", "get_symbol_source", "search_artifacts", "symbol_to_artifact"),
          ) &&
          // outputSchema, if present, must have type "object"
          assertTrue(toolList.forall: tool =>
            val schema = tool.outputSchema()
            schema == null || schema.get("type").asInstanceOf[String] == "object"
          ) &&
          // tools that return structured data must advertise an object outputSchema
          assertTrue({
            val structured = Set("get_latest_version", "list_javadoc_symbols", "list_source_files", "search_artifacts", "symbol_to_artifact")
            toolList.filter(t => structured.contains(t.name())).forall: t =>
              t.outputSchema() != null && t.outputSchema().get("type").asInstanceOf[String] == "object"
          }) &&
          // inputSchema must have type "object"
          assertTrue(toolList.forall(_.inputSchema().get("type").asInstanceOf[String] == "object")) &&
          // every tool has a human-readable title (MCPJam conformance flags tools without one)
          assertTrue(toolList.forall(t => t.annotations() != null && Option(t.annotations().title()).exists(_.nonEmpty))) &&
          // data-class field descriptions flow through into the output schemas
          assertTrue(
            toolList.find(_.name() == "list_javadoc_symbols").exists(_.outputSchema().toString.contains("Fully-qualified name of the documented symbol")),
            toolList.find(_.name() == "search_artifacts").exists(_.outputSchema().toString.contains("The Maven groupId")),
            toolList.find(_.name() == "list_source_files").exists(_.outputSchema().toString.contains("Uncompressed size in bytes")),
          )
      ,

      // --- handshake metadata ---
      test("initialize advertises title, description, website, icon and instructions"):
        for
          port   <- Server.install(Web.appWithMiddleware)
          result <- withClient(port)(client => (client.getServerInfo, client.getServerInstructions))
          (info, instructions) = result
          raw    <- rawInitialize(port)
        yield assertTrue(
          info.name() == "javadocs.dev",
          info.version() == "0.0.2",
          info.title() == "JavaDoc Central",
          instructions.contains("get_symbol_source"),
          raw.contains("\"description\":\"Browse and read Javadoc/Scaladoc"),
          raw.contains("\"websiteUrl\":\"https://www.javadocs.dev\""),
          raw.contains("\"icons\":[{\"src\":\"https://www.javadocs.dev/favicon.png\",\"mimeType\":\"image/png\",\"sizes\":[\"192x192\"]}]"),
          raw.contains("\"tools\":"),
        )
      ,

      // --- snake_case argument names ---
      test("tools also accept the snake_case spelling of camelCase arguments"):
        for
          port <- Server.install(Web.appWithMiddleware)
          (latest, sources, range) <- withClient(port): client =>
            (
              resultText(callTool(client, "get_latest_version", java.util.Map.of[String, Object](
                "group_id", "io.netty", "artifact_id", "netty-codec", "include_pre_releases", java.lang.Boolean.TRUE))),
              resultText(callTool(client, "list_source_files", java.util.Map.of[String, Object](
                "group_id", javaGroupId, "artifact_id", javaArtifactId, "version", javaVersion))),
              resultText(callTool(client, "get_source_file", java.util.Map.of[String, Object](
                "group_id", "com.jamesward", "artifact_id", "zio-mavencentral_3", "version", "0.12.0",
                "link", "com/jamesward/zio_mavencentral/MavenCentral.scala",
                "start_line", Integer.valueOf(1), "end_line", Integer.valueOf(3)))),
            )
        yield assertTrue(
          latest.contains("\"result\":\"5."), // a 5.x pre-release, so include_pre_releases was read
          sources.contains(".java"),
          range.linesIterator.next().startsWith("Lines 1-3 of "),
        )
      @@ MavenCentralRetry.aspect
      ,

      // --- get_latest_version ---
      test("get_latest_version returns a version"):
        for
          port   <- Server.install(Web.appWithMiddleware)
          result <- withClient(port): client =>
            callTool(client, "get_latest_version", java.util.Map.of("groupId", javaGroupId, "artifactId", javaArtifactId))
        yield
          val text = resultText(result)
          // Output is now structured: `{"result":"<version>"}` (McpOutput wraps
          // a non-object value under `result`), so match a version anywhere.
          assertNotError(result) && assertTrue(text.matches(".*\\d+\\.\\d+.*"), result.structuredContent() != null)
      @@ MavenCentralRetry.aspect
      ,
      test("get_latest_version errors for nonexistent artifact"):
        for
          port   <- Server.install(Web.appWithMiddleware)
          result <- withClient(port): client =>
            callTool(client, "get_latest_version", java.util.Map.of("groupId", "com.nonexistent.fake", "artifactId", "does-not-exist"))
        yield
          // an actionable message, not the error case class's toString
          val text = resultText(result)
          assertIsError(result) && assertTrue(
            text.contains("com.nonexistent.fake:does-not-exist"),
            text.contains("search_artifacts"),
            !text.contains("GroupIdOrArtifactIdNotFoundError"),
          )
      @@ MavenCentralRetry.aspect
      ,

      // --- list_javadoc_symbols ---
      listJavadocSymbolsTest("java (modular)", javaGroupId, javaArtifactId, javaVersion),
      listJavadocSymbolsTest("scala", scalaGroupId, scalaArtifactId, scalaVersion),
      listJavadocSymbolsTest("kotlin", kotlinGroupId, kotlinArtifactId, kotlinVersion),
      test("list_javadoc_symbols errors for nonexistent version"):
        for
          port   <- Server.install(Web.appWithMiddleware)
          result <- withClient(port): client =>
            callTool(client, "list_javadoc_symbols", java.util.Map.of("groupId", javaGroupId, "artifactId", javaArtifactId, "version", "0.0.0-does-not-exist"))
        yield assertIsError(result)
      @@ MavenCentralRetry.aspect
      ,

      // --- get_javadoc_symbol ---
      javadocSymbolTest("java (modular)", javaGroupId, javaArtifactId, javaVersion),
      javadocSymbolTest("scala", scalaGroupId, scalaArtifactId, scalaVersion),
      javadocSymbolTest("kotlin", kotlinGroupId, kotlinArtifactId, kotlinVersion),
      test("get_javadoc_symbol errors for nonexistent link"):
        for
          port   <- Server.install(Web.appWithMiddleware)
          result <- withClient(port): client =>
            callTool(client, "get_javadoc_symbol", java.util.Map.of("groupId", javaGroupId, "artifactId", javaArtifactId, "version", javaVersion, "link", "nonexistent/FakeClass.html"))
        yield
          val text = resultText(result)
          assertIsError(result) && assertTrue(
            text.contains("'nonexistent/FakeClass.html'"),
            text.contains("list_javadoc_symbols"),
            !text.contains("JavadocFileNotFound"),
          )
      @@ MavenCentralRetry.aspect
      ,

      // --- list_source_files / get_source_file ---
      sourceFilesTest("java", javaGroupId, javaArtifactId, javaVersion, ".java"),
      sourceFilesTest("scala", scalaGroupId, scalaArtifactId, scalaVersion, ".scala"),
      sourceFilesTest("kotlin", kotlinGroupId, kotlinArtifactId, kotlinVersion, ".kt"),
      test("list_source_files errors for nonexistent artifact"):
        for
          port   <- Server.install(Web.appWithMiddleware)
          result <- withClient(port): client =>
            callTool(client, "list_source_files", java.util.Map.of("groupId", "com.nonexistent.fake", "artifactId", "does-not-exist", "version", "1.0.0"))
        yield
          val text = resultText(result)
          assertIsError(result) && assertTrue(
            text.contains("No sources jar"),
            text.contains("get_latest_version"),
            text.contains("list_javadoc_symbols"),
          )
      @@ MavenCentralRetry.aspect
      ,
      test("get_source_file errors for nonexistent file"):
        for
          port   <- Server.install(Web.appWithMiddleware)
          result <- withClient(port): client =>
            callTool(client, "get_source_file", java.util.Map.of("groupId", javaGroupId, "artifactId", javaArtifactId, "version", javaVersion, "link", "com/fake/NonExistent.java"))
        yield
          val text = resultText(result)
          assertIsError(result) && assertTrue(text.contains("sources jar"), text.contains("list_source_files"))
      @@ MavenCentralRetry.aspect
      ,
      test("get_source_file grep and line range narrow a file and are optional inputs"):
        val file = java.util.Map.of[String, Object]("groupId", "com.jamesward", "artifactId", "zio-mavencentral_3", "version", "0.12.0",
          "link", "com/jamesward/zio_mavencentral/MavenCentral.scala")
        def withArgs(extra: (String, Object)*): java.util.Map[String, Object] =
          val args = java.util.HashMap[String, Object](file)
          extra.foreach((k, v) => args.put(k, v))
          args
        for
          port  <- Server.install(Web.appWithMiddleware)
          tools <- withClient(port)(_.listTools().tools())
          (whole, grepped, range, badRange) <- withClient(port): client =>
            (
              resultText(callTool(client, "get_source_file", file)),
              resultText(callTool(client, "get_source_file", withArgs("grep" -> "DEF LATEST("))),
              resultText(callTool(client, "get_source_file", withArgs("startLine" -> Integer.valueOf(1), "endLine" -> Integer.valueOf(3)))),
              callTool(client, "get_source_file", withArgs("startLine" -> Integer.valueOf(100000))),
            )
        yield
          import scala.jdk.CollectionConverters.*
          val schema = tools.asScala.find(_.name() == "get_source_file").get.inputSchema()
          val required = Option(schema.get("required")).map(_.asInstanceOf[java.util.List[String]].asScala.toSet).getOrElse(Set.empty)
          val properties = schema.get("properties").toString
          val grepLines = grepped.linesIterator.drop(1).toList
          assertTrue(
            List("startLine", "endLine", "grep").forall(properties.contains),
            required == Set("groupId", "artifactId", "version", "link"),
            grepped.linesIterator.next().contains(" match"),
            grepLines.nonEmpty,
            grepLines.forall(line => line.matches("^\\d+: .*") && line.toLowerCase.contains("def latest(")),
            range.linesIterator.next().startsWith("Lines 1-3 of "),
            range.linesIterator.drop(1).toList == whole.linesIterator.take(3).toList.zipWithIndex.map((l, i) => s"${i + 1}: $l"),
            resultText(badRange).contains("startLine=100000"),
          ) && assertIsError(badRange)
      @@ MavenCentralRetry.aspect
      ,

      // --- get_symbol_source ---
      test("get_symbol_source reads a definition by name; version and full are optional inputs"):
        val args = java.util.Map.of[String, Object]("groupId", javaGroupId, "artifactId", javaArtifactId, "version", javaVersion,
          "symbol", "org.webjars.WebJarVersionLocator.version")
        for
          port  <- Server.install(Web.appWithMiddleware)
          tools <- withClient(port)(_.listTools().tools())
          (found, missing) <- withClient(port): client =>
            (
              callTool(client, "get_symbol_source", args),
              callTool(client, "get_symbol_source", java.util.Map.of[String, Object]("groupId", javaGroupId, "artifactId", javaArtifactId,
                "symbol", "org.webjars.WebJarVersionLocator.versoin")),
            )
        yield
          import scala.jdk.CollectionConverters.*
          val schema = tools.asScala.find(_.name() == "get_symbol_source").get.inputSchema()
          val required = Option(schema.get("required")).map(_.asInstanceOf[java.util.List[String]].asScala.toSet).getOrElse(Set.empty)
          assertNotError(found) && assertIsError(missing) && assertTrue(
            required == Set("groupId", "artifactId", "symbol"),
            resultText(found).contains("public String version(final String webJarName) {"),
            resultText(missing).contains("org.webjars.WebJarVersionLocator.version"),
          )
      @@ MavenCentralRetry.aspect
      ,

      // --- get_latest_version pre-releases ---
      test("get_latest_version returns the latest release by default and a pre-release on request"):
        for
          port <- Server.install(Web.appWithMiddleware)
          (stable, any) <- withClient(port): client =>
            val ga = java.util.Map.of[String, Object]("groupId", "io.netty", "artifactId", "netty-codec")
            val withPre = java.util.Map.of[String, Object]("groupId", "io.netty", "artifactId", "netty-codec", "includePreReleases", java.lang.Boolean.TRUE)
            (resultText(callTool(client, "get_latest_version", ga)), resultText(callTool(client, "get_latest_version", withPre)))
        yield
          // netty-codec publishes 4.x releases alongside 5.0.0 alphas
          assertTrue(stable.contains(".Final"), !stable.contains("Alpha"), any.contains("5."))
      @@ MavenCentralRetry.aspect
      ,

      test("get_latest_version takes a versionPrefix (or version_prefix) for the newest version in a line (#287)"):
        for
          port <- Server.install(Web.appWithMiddleware)
          (camel, snake, none) <- withClient(port): client =>
            def args(key: String, prefix: String) =
              java.util.Map.of[String, Object]("groupId", "org.scala-lang", "artifactId", "scala3-library_3", key, prefix)
            (callTool(client, "get_latest_version", args("versionPrefix", "3.3.")),
              callTool(client, "get_latest_version", args("version_prefix", "3.3")),
              callTool(client, "get_latest_version", args("versionPrefix", "0.0.")))
        yield
          assertNotError(camel) && assertNotError(snake) && assertIsError(none) && assertTrue(
            resultText(camel).contains("\"3.3."), !resultText(camel).contains("RC"),
            resultText(snake) == resultText(camel),
            resultText(none).contains("no version starting with \"0.0.\""),
          )
      @@ MavenCentralRetry.aspect
      ,

      // --- list_javadoc_symbols filter ---
      test("list_javadoc_symbols filter narrows the listing and is an optional input"):
        for
          port   <- Server.install(Web.appWithMiddleware)
          tools  <- withClient(port)(_.listTools().tools())
          (all, filtered) <- withClient(port): client =>
            val base = java.util.Map.of[String, Object]("groupId", scalaGroupId, "artifactId", scalaArtifactId, "version", scalaVersion, "full", java.lang.Boolean.TRUE)
            val withFilter = java.util.Map.of[String, Object]("groupId", scalaGroupId, "artifactId", scalaArtifactId, "version", scalaVersion, "filter", "zlayer")
            (callTool(client, "list_javadoc_symbols", base), callTool(client, "list_javadoc_symbols", withFilter))
        yield
          import scala.jdk.CollectionConverters.*
          val schema = tools.asScala.find(_.name() == "list_javadoc_symbols").get.inputSchema()
          val required = Option(schema.get("required")).map(_.asInstanceOf[java.util.List[String]].asScala.toSet).getOrElse(Set.empty)
          val fqns = "\"fqn\"\\s*:\\s*\"([^\"]+)\"".r
          val allFqns = fqns.findAllMatchIn(resultText(all)).map(_.group(1)).toList
          val filteredFqns = fqns.findAllMatchIn(resultText(filtered)).map(_.group(1)).toList
          assertNotError(filtered) && assertTrue(
            schema.get("properties").toString.contains("filter"),
            !required.contains("filter"),
            filteredFqns.nonEmpty,
            filteredFqns.size < allFqns.size,
            filteredFqns.forall(_.toLowerCase.contains("zlayer")),
          )
      @@ MavenCentralRetry.aspect
      ,

      // --- list_javadoc_symbols: a big listing is shortened, and says so ---
      test("list_javadoc_symbols shortens a big listing and says how to get the rest"):
        for
          port   <- Server.install(Web.appWithMiddleware)
          (short, full) <- withClient(port): client =>
            val base = java.util.Map.of[String, Object]("groupId", scalaGroupId, "artifactId", scalaArtifactId, "version", scalaVersion)
            val all  = java.util.Map.of[String, Object]("groupId", scalaGroupId, "artifactId", scalaArtifactId, "version", scalaVersion, "full", java.lang.Boolean.TRUE)
            (callTool(client, "list_javadoc_symbols", base), callTool(client, "list_javadoc_symbols", all))
        yield
          val shortText = resultText(short)
          val fullText  = resultText(full)
          assertNotError(short) && assertNotError(full) && assertTrue(
            shortText.length <= Extractor.maxListingChars + 1000,
            shortText.contains("\"complete\":false"),
            shortText.contains("`filter`"),
            shortText.contains("`full: true`"),
            fullText.contains("\"complete\":true"),
            fullText.length > shortText.length * 5,
          )
      @@ MavenCentralRetry.aspect
      ,

      // --- symbol_to_artifact ---
      test("symbol_to_artifact returns matching artifacts with groupId and artifactId"):
        for
          port   <- Server.install(Web.appWithMiddleware)
          result <- withClient(port): client =>
            callTool(client, "symbol_to_artifact", java.util.Map.of[String, Object]("query", "zio.cache.Cache"))
        yield
          val text = resultText(result)
          assertNotError(result) && assertTrue(text.contains("\"groupId\""), text.contains("\"artifactId\""), text.contains("zio-cache"), result.structuredContent() != null)
      @@ MavenCentralRetry.aspect
      ,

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
      JavadocsGuard.layer,
      App.symbolSearchGuardLayer,
    ) @@ withLiveClock @@ timeout(3.minutes) @@ sequential
