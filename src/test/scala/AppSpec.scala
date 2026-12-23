import com.jamesward.zio_mavencentral.MavenCentral
import com.jamesward.zio_mavencentral.MavenCentral.given
import com.jamesward.zio_http_guard.guard.Guard
import zio.*
import zio.concurrent.ConcurrentMap
import zio.http.*
import zio.json.*
import zio.test.*

object AppSpec extends ZIOSpecDefault:

  private def utf8(chunk: Chunk[Byte]): String =
    new String(chunk.toArray, java.nio.charset.StandardCharsets.UTF_8)
  private def sha256Hex(chunk: Chunk[Byte]): String =
    "sha256:" + java.security.MessageDigest.getInstance("SHA-256")
      .digest(chunk.toArray).map(b => f"${b & 0xff}%02x").mkString

  private def apiUrl(endpoint: String, first: (String, String), rest: (String, String)*): URL =
    URL(Path.root / "api" / endpoint, queryParams = QueryParams(first, rest*))

  private val metaCrawler = Header.Custom("User-Agent", "Mozilla/5.0 (compatible; meta-externalagent/1.1)")

  private def crawlerFetch(path: Path, ip: String) =
    Web.appWithMiddleware.runZIO(Request.get(URL(path)).addHeader(Header.Custom("X-Forwarded-For", ip)).addHeader(metaCrawler))

  // GUARD_NEW_KEYS_PER_CLIENT defaults to 30; fake GAVs are uncached and 404
  // upstream, but each still costs a fetch, so each counts.
  private def crawlerBudget =
    // Half browse pages, half `/llms` version listings: both fetch a jar, so both cost budget.
    val budgetPaths = (1 to 30).toList.map: i =>
      val path =
        if i % 2 == 0 then Path.root / "com.example.nope" / "crawler-budget" / s"1.0.$i" / "index.html"
        else Path.root / "llms" / "com.example.nope" / "crawler-budget" / s"1.0.$i"
      (path, s"10.9.${i / 250}.${i % 250}")
    for
      first          <- crawlerFetch(Path.root / "org.webjars" / "webjars-locator-core" / "0.52" / "index.html", "10.8.0.1")
      _              <- ZIO.foreachDiscard(budgetPaths)((path, ip) => crawlerFetch(path, ip))
      overBudget     <- crawlerFetch(Path.root / "com.example.nope" / "crawler-budget" / "2.0.0" / "index.html", "10.8.0.2")
      overBudgetLlms <- crawlerFetch(Path.root / "llms" / "com.example.nope" / "crawler-budget" / "2.0.1", "10.8.0.4")
      cached         <- crawlerFetch(Path.root / "org.webjars" / "webjars-locator-core" / "0.52" / "index.html", "10.8.0.2")
      cachedBody     <- cached.body.asString
      browser        <- Web.appWithMiddleware.runZIO(
        Request.get(URL(Path.root / "com.example.nope" / "crawler-budget" / "3.0.0" / "index.html")).addHeader(Header.Custom("X-Forwarded-For", "10.8.0.3"))
      )
    yield
      assertTrue(
        first.status == Status.Ok,
        overBudget.status == Status.TooManyRequests,
        overBudgetLlms.status == Status.TooManyRequests,
        cached.status == Status.Ok,
        cachedBody.nonEmpty,
        browser.status != Status.TooManyRequests,
      )

  /**
   * The suite's guard. Its tests share it, and every request for an uncached GAV costs
   * `new-key` budget (30 per IP per 10 minutes by default), so `MavenCentralRetry`'s retries
   * during a Maven Central outage would run it out and get 429s even once Maven Central is
   * back. Only the crawler-budget test checks the limit, on a guard of its own.
   */
  private val suiteGuard: ZLayer[Extractor.JavadocCache & Extractor.SourcesCache & MavenCache, Config.Error, Guard] =
    ZLayer.scopedEnvironment:
      ZIO.withConfigProvider(ConfigProvider.fromMap(Map("GUARD_NEW_KEYS_PER_CLIENT" -> "10000", "GUARD_METADATA_NEW_KEYS_PER_CLIENT" -> "10000")).orElse(ConfigProvider.defaultProvider)):
        JavadocsGuard.layer.build

  def spec = suite("App")(
    test("routing"):
      val forwardedForHeader = Header.Custom("X-Forwarded-For", "192.168.1.100")

      for
        groupIdResp      <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root, queryParams = QueryParams("groupId" -> "com.jamesward"))).addHeader(forwardedForHeader))
        artifactIdResp   <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "com.jamesward", queryParams = QueryParams("artifactId" -> "travis-central-test"))).addHeader(forwardedForHeader))
        versionResp      <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "com.jamesward" / "travis-central-test", queryParams = QueryParams("version" -> "0.0.15"))).addHeader(forwardedForHeader))
        // An artifact with no new releases since 2018, so its latest version stays 0.0.15.
        latest           <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "com.jamesward" / "travis-central-test" / "latest")).addHeader(forwardedForHeader))

        groupIdRedir     <- Web.appWithMiddleware.runZIO(Request.get(URL((Path.root / "com.jamesward").addTrailingSlash)).addHeader(forwardedForHeader))
        artifactIdRedir  <- Web.appWithMiddleware.runZIO(Request.get(URL((Path.root / "com.jamesward" / "travis-central-test").addTrailingSlash)).addHeader(forwardedForHeader))

        indexPath        <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "org.webjars" / "webjars-locator-core" / "0.52" / "index.html")).addHeader(forwardedForHeader))
        filePath         <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "org.webjars" / "webjars-locator-core" / "0.52" / "org" / "webjars" / "package-summary.html")).addHeader(forwardedForHeader))
        notFoundFilePath <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "org.webjars" / "webjars-locator-core" / "0.52" / "asdf")).addHeader(forwardedForHeader))
        notFoundGroupId  <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "asdfqwerzzxcv")).addHeader(forwardedForHeader))
        emptyPathResp    <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.empty)).addHeader(forwardedForHeader))
        rootResp         <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root)).addHeader(forwardedForHeader))

      yield
        assertTrue(
          emptyPathResp.status.isSuccess,
          rootResp.status.isSuccess,
          groupIdResp.status.isRedirection,
          groupIdResp.headers.get(Header.Location).exists(_.url.path == Path.decode("/com.jamesward")),
          artifactIdResp.status.isRedirection,
          artifactIdResp.headers.get(Header.Location).exists(_.url.path == Path.decode("/com.jamesward/travis-central-test")),
          versionResp.status.isRedirection,
          versionResp.headers.get(Header.Location).exists(_.url.path == Path.decode("/com.jamesward/travis-central-test/0.0.15")),
          latest.status.isRedirection,
          latest.headers.get(Header.Location).exists(_.url.path == Path.decode("/com.jamesward/travis-central-test/0.0.15")),
          groupIdRedir.status.isRedirection,
          groupIdRedir.headers.get(Header.Location).exists(_.url.path == Path.decode("/com.jamesward")),
          artifactIdRedir.status.isRedirection,
          artifactIdRedir.headers.get(Header.Location).exists(_.url.path == Path.decode("/com.jamesward/travis-central-test")),
          indexPath.status.isSuccess,
          indexPath.header(Header.CacheControl).exists(_.renderedValue.contains("immutable")),
          indexPath.header(Header.CacheControl).exists(_.renderedValue.contains("max-age=31536000")),
          indexPath.header(Header.ETag).contains(Header.ETag.Weak("/org.webjars/webjars-locator-core/0.52/index.html")),
          indexPath.header(Header.LastModified).map(_.value.toInstant).contains(java.time.Instant.EPOCH),
          filePath.status.isSuccess,
          filePath.header(Header.CacheControl).exists(_.renderedValue.contains("immutable")),
          notFoundFilePath.status == Status.NotFound,
          notFoundGroupId.status == Status.NotFound,
          // /latest must not get immutable caching (it redirects to a changing version)
          latest.header(Header.CacheControl).forall(!_.renderedValue.contains("immutable")),
          // top-level and groupId pages don't get immutable caching
          groupIdResp.header(Header.CacheControl).forall(!_.renderedValue.contains("immutable")),
        )
    @@ MavenCentralRetry.aspect
    , test("304 Not Modified for immutable assets with If-None-Match or If-Modified-Since"):
      val forwardedForHeader = Header.Custom("X-Forwarded-For", "192.168.1.100")
      // Use a GAV that doesn't exist on Maven Central — the whole point is to prove
      // we never try to download it, returning 304 before any route/download runs.
      val neverDownloadedPath = Path.root / "com.example.nonexistent" / "no-such-artifact" / "99.99.99" / "index.html"
      for
        withIfNoneMatch     <- Web.appWithMiddleware.runZIO(
          Request.get(URL(neverDownloadedPath))
            .addHeader(forwardedForHeader)
            .addHeader(Header.IfNoneMatch.Any)
        )
        withIfModifiedSince <- Web.appWithMiddleware.runZIO(
          Request.get(URL(neverDownloadedPath))
            .addHeader(forwardedForHeader)
            .addHeader(Header.IfModifiedSince(java.time.ZonedDateTime.ofInstant(java.time.Instant.EPOCH, java.time.ZoneOffset.UTC)))
        )
      yield
        assertTrue(
          withIfNoneMatch.status == Status.NotModified,
          withIfNoneMatch.header(Header.ETag).isDefined,
          withIfNoneMatch.header(Header.LastModified).map(_.value.toInstant).contains(java.time.Instant.EPOCH),
          withIfModifiedSince.status == Status.NotModified,
        )
    , test("version page for javadoc without index.html"):
      val forwardedForHeader = Header.Custom("X-Forwarded-For", "192.168.1.100")
      for
        versionPage <- Web.appWithMiddleware.runZIO(
          Request.get(URL(Path.root / "tools.jackson.core" / "jackson-core" / "3.1.1"))
            .addHeader(forwardedForHeader)
            .addHeader(Header.Accept(MediaType.text.html))
        )
        filePage    <- Web.appWithMiddleware.runZIO(
          Request.get(URL(Path.root / "tools.jackson.core" / "jackson-core" / "3.1.1" / "tools.jackson.core" / "tools" / "jackson" / "core" / "tree" / "ArrayTreeNode.html"))
            .addHeader(forwardedForHeader)
        )
        body        <- versionPage.body.asString
      yield
        assertTrue(
          versionPage.status.isSuccess,
          body.contains("ArrayTreeNode.html"),
          filePage.status.isSuccess,
        )
    @@ MavenCentralRetry.aspect
    , test("artifact page: versions, a groupId split across the path, an unknown artifact, an unknown group"):
      val forwardedForHeader = Header.Custom("X-Forwarded-For", "192.168.1.101")
      def get(path: Path) = Web.appWithMiddleware.runZIO(Request.get(URL(path)).addHeader(forwardedForHeader))
      for
        versions            <- get(Path.root / "com.jamesward" / "travis-central-test")
        versionsBody        <- versions.body.asString
        splitGroup          <- get(Path.root / "com" / "jamesward")
        unknownArtifact     <- get(Path.root / "com.jamesward" / "zzz-no-such-artifact")
        unknownArtifactBody <- unknownArtifact.body.asString
        unknownGroup        <- get(Path.root / "asdfqwerzzxcv" / "zzz-no-such-artifact")
        unknownGroupBody    <- unknownGroup.body.asString
      yield
        assertTrue(
          versions.status == Status.Ok,
          versionsBody.contains("0.0.15"),
          splitGroup.status.isRedirection,
          splitGroup.headers.get(Header.Location).exists(_.url.path == Path.decode("/com.jamesward")),
          unknownArtifact.status == Status.NotFound,
          unknownArtifactBody.contains("ArtifactId &#x27;zzz-no-such-artifact&#x27; not found."),
          unknownArtifactBody.contains("travis-central-test"),
          unknownGroup.status == Status.NotFound,
          unknownGroupBody.contains("GroupID is invalid"),
        )
    @@ MavenCentralRetry.aspect
    , test("version page: a missing version lists the versions, and an unknown artifact redirects to its artifact page"):
      val forwardedForHeader = Header.Custom("X-Forwarded-For", "192.168.1.102")
      def get(path: Path) =
        Web.appWithMiddleware.runZIO(Request.get(URL(path)).addHeader(forwardedForHeader).addHeader(Header.Accept(MediaType.text.html)))
      for
        withIndex          <- get(Path.root / "org.webjars" / "webjars-locator-core" / "0.52")
        missingVersion     <- get(Path.root / "com.jamesward" / "travis-central-test" / "99.99.99")
        missingVersionBody <- missingVersion.body.asString
        unknownArtifact    <- get(Path.root / "asdfqwerzzxcv" / "zzz-no-such-artifact" / "1.0")
      yield
        assertTrue(
          withIndex.status.isRedirection,
          withIndex.headers.get(Header.Location).exists(_.url.path == Path.decode("/org.webjars/webjars-locator-core/0.52/index.html")),
          missingVersion.status == Status.NotFound,
          missingVersionBody.contains("Version 99.99.99 of that artifact does not exist"),
          missingVersionBody.contains("0.0.15"),
          unknownArtifact.status.isRedirection,
          unknownArtifact.headers.get(Header.Location).exists(_.url.path == Path.decode("/asdfqwerzzxcv/zzz-no-such-artifact")),
        )
    @@ MavenCentralRetry.aspect
    , test("HEAD behaves like GET but returns no body"):
      val forwardedForHeader = Header.Custom("X-Forwarded-For", "192.168.1.100")
      val assetPath = Path.root / "org.webjars" / "webjars-locator-core" / "0.52" / "org" / "webjars" / "package-summary.html"
      for
        getResp  <- Web.appWithMiddleware.runZIO(
          Request.get(URL(assetPath)).addHeader(forwardedForHeader)
        )
        headResp <- Web.appWithMiddleware.runZIO(
          Request.head(URL(assetPath)).addHeader(forwardedForHeader)
        )
        getBody  <- getResp.body.asString
        headBody <- headResp.body.asString
      yield
        assertTrue(
          getResp.status.isSuccess,
          headResp.status == getResp.status,
          headBody.isEmpty,
          getBody.nonEmpty,
          // HEAD should expose the same Content-Length as GET would
          headResp.header(Header.ContentLength).map(_.length).contains(getBody.length.toLong),
          // Other significant headers should match
          headResp.header(Header.ContentType).map(_.renderedValue) == getResp.header(Header.ContentType).map(_.renderedValue),
          headResp.header(Header.ETag).map(_.renderedValue) == getResp.header(Header.ETag).map(_.renderedValue),
          headResp.header(Header.CacheControl).map(_.renderedValue) == getResp.header(Header.CacheControl).map(_.renderedValue),
        )
    @@ MavenCentralRetry.aspect
    , test("HEAD /mcp does not return 500"):
      val forwardedForHeader = Header.Custom("X-Forwarded-For", "192.168.1.100")
      for
        headResp <- Web.appWithMiddleware.runZIO(
          Request.head(URL(Path.root / "mcp")).addHeader(forwardedForHeader)
        )
        headBody <- headResp.body.asString
      yield
        assertTrue(
          headResp.status != Status.InternalServerError,
          // GET /mcp returns 405 (MCP is POST-only); HEAD should mirror that.
          headResp.status == Status.MethodNotAllowed,
          headBody.isEmpty,
        )
    , test("GET /mcp serves MCP setup instructions to browsers (Accept: text/html)"):
      val forwardedForHeader = Header.Custom("X-Forwarded-For", "192.168.1.100")
      for
        resp <- Web.appWithMiddleware.runZIO(
          Request.get(URL(Path.root / "mcp"))
            .addHeader(forwardedForHeader)
            .addHeader(Header.Accept(MediaType.text.html))
        )
        body <- resp.body.asString
      yield
        assertTrue(
          resp.status.isSuccess,
          resp.header(Header.ContentType).exists(_.renderedValue.contains("text/html")),
          // The endpoint and per-agent setup snippets are all present.
          body.contains("https://www.javadocs.dev/mcp"),
          body.contains("Kiro"),
          body.contains("Claude Code"),
          body.contains("Cursor"),
          body.contains("VS Code"),
          body.contains("Windsurf"),
          body.contains("mcp-remote"),
          // Copy-to-clipboard affordance on the code blocks.
          body.contains("copyCode"),
          body.contains(">Copy<"),
        )
    , test("GET /mcp returns 405 to MCP clients (no text/html in Accept)"):
      val forwardedForHeader = Header.Custom("X-Forwarded-For", "192.168.1.100")
        // An MCP client opening the server->client SSE stream sends text/event-stream.
      for
        sseResp   <- Web.appWithMiddleware.runZIO(
          Request.get(URL(Path.root / "mcp"))
            .addHeader(forwardedForHeader)
            .addHeader("Accept", "application/json, text/event-stream")
        )
        // A bare request (curl-style, no Accept) must also stay 405.
        plainResp <- Web.appWithMiddleware.runZIO(
          Request.get(URL(Path.root / "mcp")).addHeader(forwardedForHeader)
        )
        sseBody   <- sseResp.body.asString
      yield
        assertTrue(
          sseResp.status == Status.MethodNotAllowed,
          plainResp.status == Status.MethodNotAllowed,
          // Must not accidentally serve the HTML page to a protocol client.
          !sseBody.contains("Claude Code"),
        )
    , test("HEAD for unknown path returns 404 like GET (no body)"):
      val forwardedForHeader = Header.Custom("X-Forwarded-For", "192.168.1.100")
      for
        headResp <- Web.appWithMiddleware.runZIO(
          Request.head(URL(Path.root / "asdfqwerzzxcv")).addHeader(forwardedForHeader)
        )
        headBody <- headResp.body.asString
      yield
        assertTrue(
          headResp.status == Status.NotFound,
          headBody.isEmpty,
        )
    @@ MavenCentralRetry.aspect
    , test("badge redirects to shields.io with the latest version"):
      val forwardedForHeader = Header.Custom("X-Forwarded-For", "192.168.1.100")
      for
        badge      <- Web.appWithMiddleware.runZIO(
          Request.get(URL(Path.root / "com.jamesward" / "travis-central-test" / "badge.svg")).addHeader(forwardedForHeader)
        )
        // Unknown artifact -> still a redirect, but to a "not found" badge.
        notFound   <- Web.appWithMiddleware.runZIO(
          Request.get(URL(Path.root / "asdfqwerzzxcv" / "no-such-artifact" / "badge.svg")).addHeader(forwardedForHeader)
        )

        location   = badge.headers.get(Header.Location).map(_.renderedValue).getOrElse("")
        locationNF = notFound.headers.get(Header.Location).map(_.renderedValue).getOrElse("")

      yield
        assertTrue(
          badge.status.isRedirection,
          location.startsWith("https://img.shields.io/static/v1?"),
          location.contains("label=javadocs.dev"),
          // A real version string should land in the message; we don't pin a
          // specific version (it could change), just assert it's present and
          // non-empty.
          location.contains("&message="),
          !location.contains("&message=&"),
          location.contains("&color=blue"),
          badge.header(Header.CacheControl).exists(_.renderedValue.contains("max-age=3600")),
          badge.header(Header.CacheControl).exists(_.renderedValue.contains("public")),

          notFound.status.isRedirection,
          locationNF.startsWith("https://img.shields.io/static/v1?"),
          locationNF.contains("label=javadocs.dev"),
          locationNF.contains("&color=red"),
          notFound.header(Header.CacheControl).exists(_.renderedValue.contains("max-age=300")),
        )
    @@ MavenCentralRetry.aspect
    , test("latest with Accept: application/json returns just the latest version"):
      val forwardedForHeader = Header.Custom("X-Forwarded-For", "192.168.1.100")
      for
        resp <- Web.appWithMiddleware.runZIO(
          Request.get(URL(Path.root / "com.jamesward" / "travis-central-test" / "latest"))
            .addHeader(forwardedForHeader)
            .addHeader(Header.Accept(MediaType.application.json))
        )
        body <- resp.body.asString
      yield
        assertTrue(
          resp.status.isSuccess,
          resp.header(Header.ContentType).exists(_.mediaType.matches(MediaType.application.json)),
          body == """{"version":"0.0.15"}""",
        )
    @@ MavenCentralRetry.aspect
    , test("a page under latest redirects to the same page in the newest version"):
      val forwardedForHeader = Header.Custom("X-Forwarded-For", "192.168.1.100")
      val ga = MavenCentral.GroupArtifact(MavenCentral.GroupId("org.webjars"), MavenCentral.ArtifactId("webjars-locator-core"))
      def get(url: URL) = Web.appWithMiddleware.runZIO(Request.get(url).addHeader(forwardedForHeader))
      val latestPath = Path.root / "org.webjars" / "webjars-locator-core" / "latest"
      for
        newest     <- Extractor.latest(ga)
        page       <- get(URL(latestPath / "org" / "webjars" / "package-summary.html", queryParams = QueryParams("x" -> "1")))
        markdown   <- Web.appWithMiddleware.runZIO(Request.get(URL(latestPath / "org" / "webjars" / "package-summary.html")).addHeader(forwardedForHeader).addHeader(Header.Accept(MediaType.text.markdown)))
        missing    <- get(URL(latestPath / "no" / "such" / "Page.html"))
        // No javadoc jar at all: the version page explains.
        noJavadoc  <- get(URL(Path.root / "com.jamesward" / "travis-central-test" / "latest" / "Foo.html"))
        noArtifact <- get(URL(Path.root / "com.jamesward" / "asdfqwerzzxcv" / "latest" / "Foo.html"))
      yield
        val versioned = Path.root / "org.webjars" / "webjars-locator-core" / newest.toString
        assertTrue(
          page.status.isRedirection,
          page.headers.get(Header.Location).exists(_.url.path == versioned / "org" / "webjars" / "package-summary.html"),
          page.headers.get(Header.Location).exists(_.url.queryParams.getAll("x") == Chunk("1")),
          page.header(Header.CacheControl).forall(!_.renderedValue.contains("immutable")),
          markdown.headers.get(Header.Location).exists(_.url.path == versioned / "org" / "webjars" / "package-summary.html"),
          missing.status.isRedirection,
          missing.headers.get(Header.Location).exists(_.url.path == versioned),
          noJavadoc.status.isRedirection,
          noJavadoc.headers.get(Header.Location).exists(_.url.path == Path.decode("/com.jamesward/travis-central-test/0.0.15")),
          noArtifact.status.isRedirection,
          noArtifact.headers.get(Header.Location).exists(_.url.path == Path.decode("/com.jamesward/asdfqwerzzxcv")),
        )
    @@ MavenCentralRetry.aspect
    , test("probe paths get a 404, then the client is blocked"):
      // Its own IP: the guard flags it, and the suite shares one guard.
      val prober = Header.Custom("X-Forwarded-For", "192.168.1.200")
      val other = Header.Custom("X-Forwarded-For", "192.168.1.201")
      for
        probe           <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / ".env")).addHeader(prober))
        afterProbe      <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root)).addHeader(prober))
        afterProbeBody  <- afterProbe.body.asString
        otherClient     <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root)).addHeader(other))
        otherClientBody <- otherClient.body.asString

      yield
        assertTrue(
          probe.status == Status.NotFound,
          afterProbe.status == Status.Ok,
          afterProbeBody.isEmpty,
          otherClient.status == Status.Ok,
          otherClientBody.nonEmpty,
        )
    , test("a crawler shares one budget of uncached GAVs across its IPs, and still gets cached pages"):
      // Its own guard, with the default budget: the suite's guard has a roomy one, and
      // each retry starts this test's budget from zero. The guard is released with the attempt.
      ZIO.scoped:
        JavadocsGuard.layer.build.orDie.flatMap(env => crawlerBudget.updateService[Guard](_ => env.get[Guard]))
    @@ MavenCentralRetry.aspect
    , test("MCP OAuth discovery under /mcp/.well-known is not a probe"):
      // Codex tries these before connecting; flagging them locked it out of /mcp.
      val client = Header.Custom("X-Forwarded-For", "192.168.1.202")
      val discovery = List(
        Path.root / "mcp" / ".well-known" / "oauth-protected-resource",
        Path.root / "mcp" / ".well-known" / "openid-configuration",
        Path.root / ".well-known" / "oauth-protected-resource" / "mcp",
      )
      for
        _          <- ZIO.foreachDiscard(discovery)(path => Web.appWithMiddleware.runZIO(Request.get(URL(path)).addHeader(client)))
        home       <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root)).addHeader(client))
        homeBody   <- home.body.asString
        stillProbe <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "mcp" / ".well-known" / ".env")).addHeader(client))

      yield
        assertTrue(
          home.status == Status.Ok,
          homeBody.nonEmpty,
          stillProbe.status == Status.NotFound,
        )

    , test("loading an index.html populates the symbol index so later search finds the artifact"):
      // Reproduces: user loads <gav>/index.html, then searches for a substring
      // of the artifact id (e.g. "zio") and expects the artifact in the results.
      // `withFile` forks `SymbolSearch.indexJavadocContents` as a daemon when
      // the request path is `index.html`; that daemon parses the javadoc's
      // symbols and writes them to the symbol index.
      val forwardedForHeader = Header.Custom("X-Forwarded-For", "192.168.1.100")
      // Any modular-javadoc artifact will do; zio_3 is small and well-behaved.
      val gid = "com.jamesward"
      val aid = "zio-http-mcp_3"
      val ver = "0.0.7"
      val indexPath = Path.root / gid / aid / ver / "index.html"
      for
        indexResp     <- Web.appWithMiddleware.runZIO(
          Request.get(URL(indexPath)).addHeader(forwardedForHeader)
        )
        // Drain the body so the scope on the response closes (mirroring what a
        // real HTTP client does). Only then does the background indexing fiber
        // see its parent scope release.
        _             <- indexResp.body.asArray

        // Wait up to 30s for the daemon fiber to finish indexing.
        groupArtifact = com.jamesward.zio_mavencentral.MavenCentral.GroupArtifact(
          com.jamesward.zio_mavencentral.MavenCentral.GroupId(gid),
          com.jamesward.zio_mavencentral.MavenCentral.ArtifactId(aid),
        )
        _             <- SymbolIndex.allGroupArtifacts
          .map(_.contains(groupArtifact))
          .repeatUntil(identity)
          .timeoutFail(new RuntimeException("index never populated"))(30.seconds)
          .orDie

        // Now search for "zio" — should return the artifact.
        searchResp    <- Web.appWithMiddleware.runZIO(
          Request.get(URL(Path.root, queryParams = zio.http.QueryParams("zio" -> "")))
            .addHeader(forwardedForHeader)
            .addHeader(Header.Accept(MediaType.text.markdown))
        )
        searchBody    <- searchResp.body.asString

      yield
        assertTrue(
          indexResp.status.isSuccess,
          searchResp.status.isSuccess,
          searchBody.contains(s"$gid:$aid"),
        )
    @@ MavenCentralRetry.aspect

    , test("agent-readiness endpoints: Content-Signal, MCP server card, homepage Link header"):
      val ff = Header.Custom("X-Forwarded-For", "192.168.1.100")
      for
        robotsResp <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "robots.txt")).addHeader(ff))
        robotsBody <- robotsResp.body.asString

        cardResp   <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / ".well-known" / "mcp" / "server-card.json")).addHeader(ff))
        cardBody   <- cardResp.body.asString

        homeResp   <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root)).addHeader(ff))
        linkHeader = homeResp.rawHeader("Link")
        homeBody   <- homeResp.body.asString

        // Agents may probe with HEAD; per RFC 9110 it must return the same
        // headers as GET (minus body). Same handler + headStripBody should do this.
        headResp   <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root)).copy(method = Method.HEAD).addHeader(ff))
        headBody   <- headResp.body.asString

        verifyResp <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / ".well-known" / "manufact-verification.txt")).addHeader(ff))
        verifyBody <- verifyResp.body.asString

        policyResp <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "privacy")).addHeader(ff))
        policyBody <- policyResp.body.asString

      yield
        assertTrue(
          policyResp.status.isSuccess,
          policyBody.contains("<h1>Privacy policy</h1>"),
          policyBody.contains("Heroku Managed Inference"),
          policyBody.contains("""href="/privacy""""),          // footer link, on every page
          linkHeader.exists(_.contains("""</privacy>; rel="privacy-policy"""")),
          verifyResp.status.isSuccess,
          verifyBody == "manufact-verification=193a56a6341d9ea90b7786287d001036552410d7",
          // (1) Content Signals declared in robots.txt -> reaches "Bot-Aware"
          robotsResp.status.isSuccess,
          robotsBody.contains("Content-Signal:"),
          robotsBody.contains("search=yes"),
          robotsBody.contains("ai-input=yes"),
          robotsBody.contains("ai-train=yes"),
          // (2) MCP Server Card discoverable at the well-known path; schema-derived
          //     record still emits the non-identifier keys via @fieldName
          cardResp.status.isSuccess,
          cardResp.header(Header.ContentType).exists(_.renderedValue.contains("application/json")),
          cardBody.contains("\"$schema\""),
          cardBody.contains("\"type\":\"streamable-http\"") || cardBody.contains("\"type\": \"streamable-http\""),
          cardBody.contains("https://www.javadocs.dev/mcp"),
          cardBody.contains("server-card.schema.json"),
          // (3) Homepage advertises a Link HEADER (what scanners read) ...
          linkHeader.exists(_.contains("mcp-server-card")),
          linkHeader.exists(_.contains("alternate")),
          linkHeader.exists(_.contains("service-desc")),
          linkHeader.exists(_.contains("openapi.json")),
          linkHeader.exists(_.contains("agent-skills")),
          // ... and also emits the links as <link> tags in the page <head>
          homeBody.contains("rel=\"mcp-server-card\""),
          homeBody.contains("rel=\"alternate\""),
          homeBody.contains("rel=\"service-desc\""),
          homeBody.contains("rel=\"agent-skills\""),
          // (4) HEAD / carries the same Link header, with an empty body
          headResp.rawHeader("Link").exists(_.contains("mcp-server-card")),
          headResp.rawHeader("Link") == linkHeader,
          headBody.isEmpty,
        )

    , test("agent skills: /SKILL.md and discovery index with a matching digest"):
      val ff = Header.Custom("X-Forwarded-For", "192.168.1.100")
      for
        skillResp  <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "SKILL.md")).addHeader(ff))
        skillChunk <- skillResp.body.asChunk
        skillBody  = utf8(skillChunk)

        idxResp    <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / ".well-known" / "agent-skills" / "index.json")).addHeader(ff))
        idxBody    <- idxResp.body.asString

        llmsResp   <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "llms.txt")).addHeader(ff))
        llmsBody   <- llmsResp.body.asString

        // Independently recompute the digest of the served SKILL.md bytes.
        digest     = sha256Hex(skillChunk)

      yield
        assertTrue(
          // /SKILL.md is a valid Agent Skill (markdown + required frontmatter)
          skillResp.status.isSuccess,
          skillResp.header(Header.ContentType).exists(_.renderedValue.contains("markdown")),
          // without a charset, browsers show the UTF-8 em dashes as "â€”"
          skillResp.header(Header.ContentType).exists(_.renderedValue.toLowerCase.contains("charset=utf-8")),
          skillBody.contains("—"),
          skillBody.contains("name: javadocs"),
          skillBody.contains("description:"),
          // discovery index has the v0.2.0 shape and required per-skill fields
          idxResp.status.isSuccess,
          idxResp.header(Header.ContentType).exists(_.renderedValue.contains("application/json")),
          idxBody.contains("\"$schema\":\"https://schemas.agentskills.io/discovery/0.2.0/schema.json\""),
          idxBody.contains("\"type\":\"skill-md\""),
          idxBody.contains("\"url\":\"/SKILL.md\""),
          idxBody.contains("\"name\":\"javadocs\""),
          // the index digest matches the exact bytes served at /SKILL.md
          idxBody.contains(s"\"digest\":\"$digest\""),
          // llms.txt advertises the skill + discovery index
          llmsResp.status.isSuccess,
          llmsResp.header(Header.ContentType).exists(_.renderedValue.toLowerCase.contains("charset=utf-8")),
          llmsBody.contains("https://www.javadocs.dev/SKILL.md"),
          llmsBody.contains("/.well-known/agent-skills/index.json"),
          llmsBody.contains("https://www.javadocs.dev/openapi.json"),
          llmsBody.contains("https://www.javadocs.dev/api/doc"),
        )

    , test("REST API mirrors all nine MCP operations with GET query parameters"):
      val ff = Header.Custom("X-Forwarded-For", "192.168.1.100")
      val gid = "org.webjars"
      val aid = "webjars-locator-core"
      val ver = "0.52"
        // Deterministic index data for both search endpoints; no inference needed.
      val seededGav = MavenCentral.GroupArtifactVersion(
        MavenCentral.GroupId("com.example"),
        MavenCentral.ArtifactId("api-fixture"),
        MavenCentral.Version("1.0.0"),
      )
      for
        _                    <- SymbolSearch.update(
          seededGav,
          Set(Extractor.Content("com/example/ApiFixture.html", false, "com.example.ApiFixture", "class ApiFixture", "class", "")),
        )

        latestResp           <- Web.appWithMiddleware.runZIO(Request.get(apiUrl(
          "latest-version", "groupId" -> "org.webjars", "artifactId" -> "jquery",
        )).addHeader(ff))
        latestBody           <- latestResp.body.asString

        indexResp            <- Web.appWithMiddleware.runZIO(Request.get(apiUrl(
          "javadoc-index", "groupId" -> gid, "artifactId" -> aid, "version" -> ver,
        )).addHeader(ff))
        indexBody            <- indexResp.body.asString

        listResp             <- Web.appWithMiddleware.runZIO(Request.get(apiUrl(
          "list-javadoc-symbols", "groupId" -> gid, "artifactId" -> aid, "version" -> ver,
        )).addHeader(ff))
        listBody             <- listResp.body.asString

        symbolResp           <- Web.appWithMiddleware.runZIO(Request.get(apiUrl(
          "javadoc-symbol", "groupId" -> gid, "artifactId" -> aid,
          "version" -> ver, "link" -> "index.html",
        )).addHeader(ff))
        symbolBody           <- symbolResp.body.asString

        sourceListResp       <- Web.appWithMiddleware.runZIO(Request.get(apiUrl(
          "list-source-files", "groupId" -> gid, "artifactId" -> aid, "version" -> ver,
        )).addHeader(ff))
        sourceListBody       <- sourceListResp.body.asString
        sourceFiles          <- ZIO.fromEither(sourceListBody.fromJson[List[zio.json.ast.Json.Obj]])
          .orDieWith(message => new RuntimeException(message))
        sourcePaths          = sourceFiles.flatMap(_.get("link").flatMap(_.asString))
        sourceLink           <- ZIO.fromOption(sourcePaths.find(path => path.endsWith(".java") || path.endsWith(".scala")))
          .orDieWith(_ => new RuntimeException("sources jar contained no Java/Scala source file"))

        sourceResp           <- Web.appWithMiddleware.runZIO(Request.get(apiUrl(
          "source-file", "groupId" -> gid, "artifactId" -> aid,
          "version" -> ver, "link" -> sourceLink,
        )).addHeader(ff))
        sourceBody           <- sourceResp.body.asString

        symbolSourceResp     <- Web.appWithMiddleware.runZIO(Request.get(apiUrl(
          "symbol-source", "groupId" -> gid, "artifactId" -> aid,
          "version" -> ver, "symbol" -> "org.webjars.WebJarAssetLocator",
        )).addHeader(ff))
        symbolSourceBody     <- symbolSourceResp.body.asString

        searchResp           <- Web.appWithMiddleware.runZIO(Request.get(apiUrl(
          "search-artifacts", "query" -> "api-fixture",
        )).addHeader(ff))
        searchBody           <- searchResp.body.asString

        symbolToArtifactResp <- Web.appWithMiddleware.runZIO(Request.get(apiUrl(
          "symbol-to-artifact", "query" -> "com.example.ApiFixture",
        )).addHeader(ff))
        symbolToArtifactBody <- symbolToArtifactResp.body.asString

      yield
        assertTrue(
          // The old global redirect middleware would turn this into a redirect;
          // 200 proves /api query params reach the Endpoint decoder.
          latestResp.status.isSuccess,
          latestResp.header(Header.ContentType).exists(_.renderedValue.contains("application/json")),
          latestBody.startsWith("\"") && latestBody.endsWith("\""),
          indexResp.status.isSuccess,
          indexBody.length > 2,
          listResp.status.isSuccess,
          listBody.contains("\"link\""),
          symbolResp.status.isSuccess,
          symbolBody.length > 2,
          sourceListResp.status.isSuccess,
          sourcePaths.nonEmpty,
          sourceResp.status.isSuccess,
          sourceBody.contains("class") || sourceBody.contains("package"),
          symbolSourceResp.status.isSuccess,
          symbolSourceBody.contains("public class WebJarAssetLocator"),
          searchResp.status.isSuccess,
          searchBody.contains("api-fixture"),
          symbolToArtifactResp.status.isSuccess,
          symbolToArtifactBody.contains("api-fixture"),
        )
    @@ MavenCentralRetry.aspect

    , test("OpenAPI, SwaggerUI, and RFC 9264 API catalog describe the REST API"):
      val ff = Header.Custom("X-Forwarded-For", "192.168.1.100")
      for
        openApiResp <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "openapi.json")).addHeader(ff))
        openApiBody <- openApiResp.body.asString

        swaggerResp <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / "api" / "doc")).addHeader(ff))
        swaggerBody <- swaggerResp.body.asString

        catalogResp <- Web.appWithMiddleware.runZIO(Request.get(URL(Path.root / ".well-known" / "api-catalog")).addHeader(ff))
        catalogBody <- catalogResp.body.asString

      yield
        assertTrue(
          openApiResp.status.isSuccess,
          openApiResp.header(Header.ContentType).exists(_.renderedValue.contains("application/json")),
          openApiBody.contains("\"openapi\""),
          openApiBody.contains("/api/latest-version"),
          openApiBody.contains("/api/javadoc-index"),
          openApiBody.contains("/api/list-javadoc-symbols"),
          openApiBody.contains("/api/javadoc-symbol"),
          openApiBody.contains("/api/list-source-files"),
          openApiBody.contains("/api/source-file"),
          openApiBody.contains("/api/symbol-source"),
          openApiBody.contains("/api/search-artifacts"),
          openApiBody.contains("/api/symbol-to-artifact"),
          openApiBody.contains(MCP.Descriptions.getLatest.take(40)),
          swaggerResp.status.isSuccess,
          swaggerBody.toLowerCase.contains("swagger"),
          catalogResp.status.isSuccess,
          catalogResp.header(Header.ContentType).exists(_.renderedValue.contains("application/linkset+json")),
          catalogBody.contains("\"service-desc\""),
          catalogBody.contains("https://www.javadocs.dev/openapi.json"),
          catalogBody.contains("\"service-doc\""),
          catalogBody.contains("https://www.javadocs.dev/llms.txt"),
        )

  ).provide(
    App.javadocCacheLayer,
    App.sourcesCacheLayer,
    App.latestCacheLayer,
    LoggingClient.layer,
    MavenCentral.MavenCentralRepo.live,
    PostgresContainer.freshDatabase,
    SymbolIndex.layer,
    MavenCache.layer,
    SourceDocsStore.layer,
    SymbolSearch.herokuInferenceLayer.orElse(MockInference.layer),
    suiteGuard,
    App.symbolSearchGuardLayer,
    // Test-level Scope: `Handler#runZIO` returns `ZIO[Scope & R, ...]`,
    // so invoking the app from test bodies needs a `Scope`.
    Scope.default,
  ) @@ TestAspect.withLiveClock @@ TestAspect.withLiveRandom @@ TestAspect.withLiveSystem @@ TestAspect.sequential
