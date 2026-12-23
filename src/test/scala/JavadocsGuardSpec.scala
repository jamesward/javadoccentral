import com.jamesward.zio_http_guard.guard.*
import com.jamesward.zio_mavencentral.JarCache
import com.jamesward.zio_mavencentral.MavenCentral.*
import nl.vroste.rezilience.Bulkhead
import zio.*
import zio.http.*
import zio.test.*

import java.io.File
import java.nio.file.Files

object JavadocsGuardSpec extends ZIOSpecDefault:

  private def gav(path: String): Option[String] =
    JavadocsGuard.browsedGav(Request.get(URL.decode(path).toOption.get)).map(_.toString)

  /** Empty caches: every GAV is uncached, so every jar-fetching request costs budget. Nothing downloads. */
  private val caches: ZLayer[Any, Nothing, Extractor.JavadocCache & Extractor.SourcesCache] =
    val never: (GroupArtifactVersion, File) => ZIO[Client & MavenCentralRepo, JarCache.DownloadError, JarMeta] =
      (gav, _) => ZIO.dieMessage(s"no download expected: $gav")
    def cache(label: String) =
      for
        dir    <- ZIO.attemptBlockingIO(Files.createTempDirectory(s"guard-spec-$label").nn.toFile).orDie
        jars   <- JarCache.make(dir, never, label = label)
        misses <- Bulkhead.make(maxInFlightCalls = 1, maxQueueing = 1)
      yield (jars, misses)
    ZLayer.scoped(cache("javadoc").map(Extractor.JavadocCache(_, _))) ++
      ZLayer.scoped(cache("sources").map(Extractor.SourcesCache(_, _)))

  /** A guard allowing each client 2 uncached jars. Its `MavenCache` is empty, and never asked for more. */
  private val guard: ZLayer[Any, Throwable, Guard] =
    (caches ++ (PostgresContainer.freshDatabase >>> MavenCache.layer)) >>> ZLayer.scopedEnvironment:
      ZIO.withConfigProvider(ConfigProvider.fromMap(Map("GUARD_NEW_KEYS_PER_CLIENT" -> "2"))):
        JavadocsGuard.layer.build

  private def metadata(path: String): Option[JavadocsGuard.Metadata] =
    JavadocsGuard.metadata(Request.get(URL.decode(path).toOption.get))

  private def limited(request: Request, client: String): ZIO[Guard, Nothing, Boolean] =
    ZIO.serviceWithZIO[Guard](_.judge(request, ClientIp(client))).map(_.exists(_.reason == NewKeyPerClient.reason))

  private def api(operation: String, version: String) =
    Request.get(URL(Path.root / "api" / operation, queryParams = QueryParams(
      "groupId" -> "com.example", "artifactId" -> "foo", "version" -> version, "link" -> "Foo.java")))

  private def toolCall(tool: String, version: String) =
    Request.post(URL(Path.root / "mcp"), Body.fromString(
      s"""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool",""" +
        s""""arguments":{"groupId":"com.example","artifactId":"foo","version":"$version","link":"Foo.java"}}}"""))

  def spec = suite("JavadocsGuard")(
    suite("browsedGav")(
      test("browse pages and /llms version listings name the GAV whose jar they fetch") {
        assertTrue(
          gav("/com.example/foo/1.0") == Some("com.example/foo/1.0"),
          gav("/com.example/foo/1.0/index.html") == Some("com.example/foo/1.0"),
          gav("/llms/com.example/foo/1.0") == Some("com.example/foo/1.0"),
          // `/llms` doesn't resolve `latest`: it looks for a jar of a version named "latest".
          gav("/llms/com.example/foo/latest") == Some("com.example/foo/latest"),
        )
      },
      test("routes that fetch no jar name none") {
        assertTrue(
          gav("/llms/com.example/foo").isEmpty,
          gav("/llms/com.example").isEmpty,
          gav("/llms.txt").isEmpty,
          gav("/llms/com.example/foo/1.0/extra").isEmpty,
          gav("/api/latest-version").isEmpty,
          gav("/com.example/foo/latest").isEmpty,
          gav("/com.example/foo/badge.svg").isEmpty,
          gav("/sitemap/com.example/foo/1.0").isEmpty,
        )
      },
    ),
    suite("metadata")(
      test("routes that read a listing or versions name it") {
        import JavadocsGuard.Metadata.*
        val ga = GroupArtifact(GroupId("com.example"), ArtifactId("foo"))
        assertTrue(
          metadata("/com.example") == Some(Listing(GroupId("com.example"))),
          metadata("/api") == Some(Listing(GroupId("api"))),
          metadata("/com.example/foo") == Some(ArtifactPage(ga)),
          metadata("/api/foo") == Some(ArtifactPage(GroupArtifact(GroupId("api"), ArtifactId("foo")))),
          metadata("/com.example/foo/latest") == Some(Versions(ga)),
          metadata("/com.example/foo/latest/index.html") == Some(Versions(ga)),
          metadata("/com.example/foo/badge.svg") == Some(Versions(ga)),
          metadata("/llms/com.example/foo") == Some(Versions(ga)),
          metadata("/api/latest-version?groupId=com.example&artifactId=foo") == Some(Versions(ga)),
          metadata("/api/symbol-source?groupId=com.example&artifactId=foo&symbol=Foo") == Some(Versions(ga)),
          metadata("/api/symbol-source?groupId=com.example&artifactId=foo&version=&symbol=Foo") == Some(Versions(ga)),
        )
      },
      test("routes that read no metadata, or redirect first, name none") {
        assertTrue(
          metadata("/com.example/") == None,
          metadata("/com.example?artifactId=foo") == None,
          metadata("/com.example/foo/") == None,
          metadata("/com.example/foo?version=1.0") == None,
          metadata("/com.example/foo/1.0") == None,
          metadata("/com.example/foo/1.0/index.html") == None,
          metadata("/llms/com.example") == None,
          metadata("/sitemap/com.example") == None,
          metadata("/api/latest-version") == None,
          metadata("/api/symbol-source?groupId=com.example&artifactId=foo&version=1.0&symbol=Foo") == None,
          metadata("/api/search-artifacts?query=foo") == None,
        )
      },
      test("of the app's routes, only the browse ones read metadata") {
        // Each route's pattern with its parameters filled in, e.g. `/llms/x/x`.
        val paths = Web.app.routes.map(_.routePattern.pathCodec.render).distinct.map: pattern =>
          pattern -> "\\{[^}]*\\}|\\.\\.\\.".r.replaceAllIn(pattern, "x")
        val browse = Set(
          "/{groupId}", "/{groupId}/{artifactId}", "/{groupId}/{artifactId}/badge.svg",
          "/llms/{groupId}/{artifactId}", "/api/latest-version", "/api/symbol-source",
        )
        val reading = paths.filter((_, path) => metadata(if path.startsWith("/api/") then path + "?groupId=g&artifactId=a" else path).isDefined).map(_._1).toSet
        assertTrue(paths.nonEmpty, reading == browse)
      },
    ),
    suite("new-key budget")(
      test("REST calls that fetch a jar spend it; others don't") {
        for
          free   <- ZIO.foreach(1 to 5)(_ => limited(Request.get(URL(Path.root / "api" / "latest-version",
                      queryParams = QueryParams("groupId" -> "com.example", "artifactId" -> "foo"))), "10.0.0.1"))
          first  <- limited(api("source-file", "1.0"), "10.0.0.1")
          second <- limited(api("list-javadoc-symbols", "2.0"), "10.0.0.1")
          third  <- limited(api("javadoc-index", "3.0"), "10.0.0.1")
          other  <- limited(api("javadoc-index", "3.0"), "10.0.0.2")
        yield assertTrue(!free.exists(identity), !first, !second, third, !other)
      },
      test("MCP tool calls that fetch a jar spend it, and the body is still there for the MCP server") {
        val search = Request.post(URL(Path.root / "mcp"), Body.fromString(
          """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"search_artifacts","arguments":{"query":"foo"}}}"""))
        val call = toolCall("get_source_file", "1.0")
        for
          free   <- ZIO.foreach(1 to 5)(_ => limited(search, "10.0.1.1"))
          first  <- limited(call, "10.0.1.1")
          body   <- call.body.asString
          second <- limited(toolCall("get_javadoc_symbol", "2.0"), "10.0.1.1")
          third  <- limited(toolCall("list_javadoc_symbols", "3.0"), "10.0.1.1")
        yield assertTrue(!free.exists(identity), !first, body.contains("get_source_file"), !second, third)
      },
      test("a version named latest spends it on /api: the API looks for that jar, it doesn't resolve latest") {
        for
          first  <- limited(api("javadoc-index", "latest"), "10.0.3.1")
          _      <- limited(api("source-file", "1.0"), "10.0.3.1")
          third  <- limited(api("list-source-files", "latest"), "10.0.3.1")
        yield assertTrue(!first, third)
      },
      test("MCP tool calls with snake_case arguments spend it too") {
        def snake(version: String) = Request.post(URL(Path.root / "mcp"), Body.fromString(
          s"""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_source_files",""" +
            s""""arguments":{"group_id":"com.example","artifact_id":"foo","version":"$version"}}}"""))
        for
          first  <- limited(snake("1.0"), "10.0.4.1")
          second <- limited(snake("2.0"), "10.0.4.1")
          third  <- limited(snake("3.0"), "10.0.4.1")
        yield assertTrue(!first, !second, third)
      },
      test("a conditional request for a version page spends it: only jar entries get an early 304") {
        def page(version: String) = Request.get(URL(Path.root / "com.example" / "foo" / version)).addHeader(Header.IfNoneMatch.Any)
        val entry = Request.get(URL(Path.root / "com.example" / "foo" / "9.0" / "index.html")).addHeader(Header.IfNoneMatch.Any)
        for
          entries <- ZIO.foreach(1 to 5)(_ => limited(entry, "10.0.2.1"))
          first   <- limited(page("1.0"), "10.0.2.1")
          second  <- limited(page("2.0"), "10.0.2.1")
          third   <- limited(page("3.0"), "10.0.2.1")
        yield assertTrue(!entries.exists(identity), !first, !second, third)
      },
    ).provideShared(guard),
  )
