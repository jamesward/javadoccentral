import com.jamesward.zio_http_guard.guard.*
import com.jamesward.zio_mavencentral.{GavCacheMiddleware, MavenCentral}
import zio.*
import zio.http.*

/**
 * javadocs.dev's configuration of zio-http-guard.
 *
 * Crawlers on cloud IPs walk every version of an artifact
 * (`/com.vaadin/flow-html-components/<each version>/...`), and each GAV not
 * yet cached is a javadoc jar download. `new-key` limits each client to
 * `GUARD_NEW_KEYS_PER_CLIENT` (default 30) uncached GAVs per
 * `GUARD_NEW_KEYS_WINDOW` (default 10m) and answers the rest with `429`,
 * without blocking the client's other requests. A declared crawler is one
 * client across all its IPs (Meta's crawler rotated through 56 addresses in
 * 3.5 minutes, so a per-IP limit never fired); anyone else is one per IP.
 * Cached GAVs never count, so browsing is free. The same budget covers every
 * route that fetches a jar: browse pages, `/llms/{g}/{a}/{v}`, the `/api`
 * operations and the MCP tools that read a javadoc or sources jar (a
 * `tools/call` is judged by its tool and arguments, [[mcpAsApi]]). `probe-shape` answers
 * scanner paths (`.env`, `.php`, `wp-admin`, …; zio-http-guard's
 * `Probe.suspectPath`) with a cheap `404` before any route
 * can read them as Maven coordinates; the client is then flagged, so its
 * later requests get the block response for `GUARD_FLAG_FOR`.
 * `metadata-miss` is the same kind of budget for what a request reads before
 * any jar: a group listing or an artifact's versions that `MavenCache` doesn't
 * have ([[Metadata]]), `GUARD_METADATA_NEW_KEYS_PER_CLIENT` (default 300) per
 * `GUARD_METADATA_NEW_KEYS_WINDOW` (default 10m). Without it one client asking
 * for random names spent repo1's whole budget (20/s), so everyone else's
 * metadata came from the day-old GCS mirror and big group listings failed.
 * `client-hints` blocks requests whose Chrome client hints contradict their
 * User-Agent.
 * Thresholds and actions are `GUARD_*` config vars (see zio-http-guard's
 * README).
 */
object JavadocsGuard:

  // First path segments that are routes of their own, not a groupId
  // (`llms` is handled separately: its version page fetches a jar).
  private val nonGavRoots = Set("api", "llms", "sitemap", ".well-known", "mcp")

  private given CanEqual[MavenCentral.Version, MavenCentral.Version] = CanEqual.derived
  private given CanEqual[Method, Method] = CanEqual.derived

  /**
   * The GAV a request would fetch a jar for, if any: a browse path
   * (`/{g}/{a}/{v}/...`) or the markdown symbol listing `/llms/{g}/{a}/{v}`,
   * which downloads and parses the javadoc jar too. Leaving `/llms` out let
   * Meta's crawler download ~7 uncached jars a minute without touching its
   * budget (Nov 2026: half of all jar downloads).
   */
  def browsedGav(request: Request): Option[MavenCentral.GroupArtifactVersion] =
    val segments = request.path.segments
    val gavPath =
      if segments.headOption.contains("llms") then
        Option.when(segments.size == 4)(segments.drop(1).foldLeft(Path.root)(_ / _))
      else if segments.headOption.exists(nonGavRoots.contains) then None
      else Some(request.path)
    // Browse paths resolve `latest` to a version; `/llms` doesn't, so `/llms/{g}/{a}/latest`
    // fetches a jar for a version named "latest".
    val redirects = !segments.headOption.contains("llms")
    gavPath.flatMap(GavCacheMiddleware.gavFromPath)
      .filterNot(gav => (redirects && gav.version == MavenCentral.Version.latest) || gav.version.toString == "badge.svg")

  /** Which of a version's jars a request would fetch. */
  enum Jar derives CanEqual:
    case Javadoc, Sources

  /** A jar a request would fetch: what `new-key` budgets. */
  final case class Costly(gav: MavenCentral.GroupArtifactVersion, jar: Jar) derives CanEqual

  /** The REST operations that fetch a jar, by their path under `/api`. */
  private val apiJars: Map[String, Jar] = Map(
    "javadoc-index"        -> Jar.Javadoc,
    "list-javadoc-symbols" -> Jar.Javadoc,
    "javadoc-symbol"       -> Jar.Javadoc,
    "list-source-files"    -> Jar.Sources,
    "source-file"          -> Jar.Sources,
    "symbol-source"        -> Jar.Sources,
  )

  /** The MCP tools the guard budgets, by the REST operation each mirrors (same parameters). */
  private val mcpTools: Map[String, String] = Map(
    "get_javadoc_index"    -> "javadoc-index",
    "list_javadoc_symbols" -> "list-javadoc-symbols",
    "get_javadoc_symbol"   -> "javadoc-symbol",
    "list_source_files"    -> "list-source-files",
    "get_source_file"      -> "source-file",
    "get_symbol_source"    -> "symbol-source",
    "get_latest_version"   -> "latest-version",
  )

  private def gav(groupId: Option[String], artifactId: Option[String], version: Option[String]): Option[MavenCentral.GroupArtifactVersion] =
    for
      g <- groupId.flatMap(MavenCentral.GroupId.unapply)
      a <- artifactId.flatMap(MavenCentral.ArtifactId.unapply)
      // No `latest` here: the API reads a version named "latest" (and finds no jar), so it costs too.
      v <- version.flatMap(MavenCentral.Version.unapply)
    yield MavenCentral.GroupArtifactVersion(g, a, v)

  /**
   * The jar a REST call would fetch (`/api/source-file?groupId=…&artifactId=…&version=…`).
   * These, and the MCP tools ([[mcpAsApi]]), fetched and parsed jars for any coordinates
   * with no budget at all: the hole `/llms` had, and bigger, as a sources parse is stored.
   * `symbol-source` without a version reads the latest, once per artifact: not counted.
   */
  def apiJar(request: Request): Option[Costly] =
    request.path.segments.toList match
      case List("api", operation) =>
        apiJars.get(operation).flatMap: jar =>
          gav(request.queryParam("groupId"), request.queryParam("artifactId"), request.queryParam("version")).map(Costly(_, jar))
      case _ => None

  /** MCP bodies the guard reads: a `tools/call` is a few hundred bytes. */
  private val maxMcpBody = 64 * 1024

  /**
   * An MCP `tools/call` of a tool that fetches a jar or metadata, as the `/api` request that
   * mirrors it, for [[apiJar]] and [[metadata]]; any other request as it is. The guard sees
   * the request before the MCP server reads it; the body is already in memory (zio-http
   * aggregates request bodies), so reading it here doesn't consume it.
   */
  def mcpAsApi(request: Request): UIO[Request] =
    val isCall = request.method == Method.POST && request.path.segments.toList == List("mcp") &&
      request.body.isComplete && request.body.knownContentLength.exists(_ <= maxMcpBody)
    if !isCall then ZIO.succeed(request)
    else
      request.body.asString.option.map: body =>
        body.flatMap(toolCall).fold(request): (operation, arguments) =>
          request.copy(url = URL(Path.root / "api" / operation, queryParams = QueryParams(arguments.view.mapValues(Chunk(_)).toMap)))

  /** The REST operation and arguments of a JSON-RPC `tools/call` of a budgeted tool. */
  private def toolCall(body: String): Option[(String, Map[String, String])] =
    import zio.json.*
    import zio.json.ast.Json
    for
      message   <- body.fromJson[Json].toOption.flatMap(_.asObject)
      method    <- message.get("method").flatMap(_.asString)
      if method == "tools/call"
      params    <- message.get("params").flatMap(_.asObject)
      operation <- params.get("name").flatMap(_.asString).flatMap(mcpTools.get)
      arguments <- params.get("arguments").flatMap(_.asObject)
    yield operation -> arguments.fields.collect { case (name, Json.Str(value)) => camelCase(name) -> value }.toMap

  /**
   * Tools also take snake_case arguments (`group_id`, MCP's `@fieldNameAliases`); the `/api`
   * request they mirror uses camelCase. Without this, `group_id` skipped the budget.
   */
  private def camelCase(name: String): String =
    "_([a-z])".r.replaceAllIn(name, m => m.group(1).nn.toUpperCase.nn)

  // `GavCacheMiddleware` answers a conditional request for a jar entry with a 304 before any
  // jar is fetched. Only those: `/{g}/{a}/{v}` (the version page) with `If-None-Match: x` used
  // to skip the budget and still fetch the jar.
  private def notModifiedEarly(request: Request): Boolean =
    GavCacheMiddleware.isImmutableAssetPath(request) &&
      (request.headers.contains(Header.IfNoneMatch.name) || request.headers.contains(Header.IfModifiedSince.name))

  def costly(request: Request): Option[Costly] =
    if notModifiedEarly(request) then None
    else browsedGav(request).map(Costly(_, Jar.Javadoc)).orElse(apiJar(request))

  /**
   * A Maven Central metadata lookup a request would make: what `metadata-miss` budgets. Each is
   * a repo1 request or two on a `MavenCache` miss (a listing is repo1's HTML page plus the
   * group's `maven-metadata.xml`), and repo1's one budget (20/s) is shared by every caller.
   */
  enum Metadata derives CanEqual:
    /** A group's listing: `/{groupId}`. */
    case Listing(groupId: MavenCentral.GroupId)
    /** `/{groupId}/{artifactId}`: its versions, and when it isn't an artifact the listings of `g.a` and `g` ([[Web.ArtifactPage]]). */
    case ArtifactPage(ga: MavenCentral.GroupArtifact)
    /** An artifact's versions: `latest`, the badge, `/llms/{g}/{a}`, `latest-version`, `symbol-source` without a version. */
    case Versions(ga: MavenCentral.GroupArtifact)

  // One-segment routes that aren't a groupId. Any other first segment is (`/api` alone is
  // the group "api"); `JavadocsGuardSpec` checks this against the route table.
  private val rootRoutes = Set("favicon.ico", "favicon.png", "robots.txt", "privacy", "SKILL.md", "llms.txt", "sitemap.xml", "openapi.json", "mcp")
  // First segments of deeper routes that read no metadata (`/llms/{g}/{a}` is matched first).
  private val metadataFreeRoots = Set("llms", "sitemap", ".well-known", "mcp")

  private def groupArtifact(groupId: Option[String], artifactId: Option[String]): Option[MavenCentral.GroupArtifact] =
    for
      g <- groupId.flatMap(MavenCentral.GroupId.unapply)
      a <- artifactId.flatMap(MavenCentral.ArtifactId.unapply)
    yield MavenCentral.GroupArtifact(g, a)

  // `/api/{operation}` is the group "api" unless an `/api` route serves it.
  private def isApiRoute(path: Path): Boolean =
    Api.routes.routes.exists(_.routePattern.matches(Method.GET, path))

  /**
   * The metadata a request would read, if any. Paths that redirect first (a trailing slash, a
   * form's `?artifactId=` / `?version=`) read nothing. Version pages read versions too, but
   * only when they fetch a jar, behind the jar budget ([[costly]]).
   */
  def metadata(request: Request): Option[Metadata] =
    def query(name: String) = request.queryParam(name).filterNot(_.isBlank)
    val browse = !request.path.hasTrailingSlash
    request.path.segments.toList match
      case List("api", "latest-version") =>
        groupArtifact(query("groupId"), query("artifactId")).map(Metadata.Versions(_))
      case List("api", "symbol-source") if query("version").isEmpty =>
        groupArtifact(query("groupId"), query("artifactId")).map(Metadata.Versions(_))
      case List("llms", g, a) =>
        groupArtifact(Some(g), Some(a)).map(Metadata.Versions(_))
      case List(g) if browse && !rootRoutes.contains(g) && query("artifactId").isEmpty =>
        MavenCentral.GroupId.unapply(g).map(Metadata.Listing(_))
      case List(g, a) if browse && !metadataFreeRoots.contains(g) && !(g == "api" && isApiRoute(request.path)) && query("version").isEmpty =>
        groupArtifact(Some(g), Some(a)).map(Metadata.ArtifactPage(_))
      case List(g, a, "badge.svg") if browse && !metadataFreeRoots.contains(g) =>
        groupArtifact(Some(g), Some(a)).map(Metadata.Versions(_))
      case g :: a :: "latest" :: _ if browse && !metadataFreeRoots.contains(g) =>
        groupArtifact(Some(g), Some(a)).map(Metadata.Versions(_))
      case _ => None

  /** Whether answering `metadata` would wait on Maven Central: what `MavenCache` would do, without doing it. */
  private def isMetadataMiss(metadata: Metadata): ZIO[MavenCache, Nothing, Boolean] =
    import MavenCache.Lookup
    metadata match
      case Metadata.Listing(groupId) => MavenCache.listingLookup(groupId, None).map(_ == Lookup.Upstream)
      case Metadata.Versions(ga)     => MavenCache.versionsLookup(ga).map(_ == Lookup.Upstream)
      case Metadata.ArtifactPage(ga) =>
        MavenCache.versionsLookup(ga).flatMap:
          case Lookup.Found    => ZIO.succeed(false)
          case Lookup.Upstream => ZIO.succeed(true)
          case Lookup.NotFound =>
            // Not an artifact: the page tries `g.a` as a group, then lists `g`.
            MavenCache.listingLookup(MavenCentral.GroupId(s"${ga.groupId}.${ga.artifactId}"), None).flatMap:
              case Lookup.Found    => ZIO.succeed(false)
              case Lookup.Upstream => ZIO.succeed(true)
              case Lookup.NotFound => MavenCache.listingLookup(ga.groupId, Some(ga.artifactId)).map(_ == Lookup.Upstream)

  /**
   * How long the guard remembers that a lookup is cached, so a hot name (a README badge, a build
   * tool's `latest-version`) costs Postgres one lookup a minute instead of one or two per request
   * from a 5-connection pool. A row that goes stale within the minute is still treated as cached
   * until it ends; that's at most a minute of repo1 reads outside the budget per name.
   */
  val metadataCachedFor: Duration = 1.minute

  /**
   * [[isMetadataMiss]] with a memo of its `false` answers ("cached") for [[metadataCachedFor]].
   * Only cached names enter it, never misses, so a client asking for random names can't grow it
   * beyond what the budget lets it fetch; a sweep drops expired entries every minute.
   */
  private def memoizedMiss(cache: MavenCache): ZIO[Scope, Nothing, Metadata => UIO[Boolean]] =
    for
      cached <- zio.concurrent.ConcurrentMap.empty[Metadata, Long]
      ttl     = metadataCachedFor.toNanos
      _      <- (Clock.nanoTime.flatMap(now => cached.removeIf((_, until) => until <= now)))
                  .repeat(Schedule.spaced(1.minute)).forkScoped
    yield metadata =>
      Clock.nanoTime.flatMap: now =>
        cached.get(metadata).flatMap:
          case Some(until) if until > now => ZIO.succeed(false)
          case _ =>
            isMetadataMiss(metadata).provideEnvironment(ZEnvironment(cache)).tap: miss =>
              cached.put(metadata, now + ttl).unless(miss)

  val metadataMissName: DetectorName = DetectorName("metadata-miss")
  val metadataMissReason: Reason     = Reason("metadata-miss")

  /**
   * Metadata cache misses per client (`GUARD_METADATA_NEW_KEYS_PER_CLIENT` per
   * `GUARD_METADATA_NEW_KEYS_WINDOW`). Sized like the jar budget: well above what a person, a
   * build tool or an agent asks for (cached names are free), and far below what one client
   * needs to spend repo1's budget: at 300 per 10 minutes a client gets at most ~2.5 repo1
   * requests a second (an artifact page for a name that isn't one costs up to 5: its versions
   * and two listings), an eighth of the 20/s, instead of all of it.
   */
  val metadataDefaults: NewKeyPerClient.Settings = NewKeyPerClient.Settings(perClient = 300, window = 10.minutes)

  // MCP clients' OAuth / OIDC discovery also tries `.well-known` under the
  // endpoint (`/mcp/.well-known/oauth-protected-resource`), but
  // `Probe.suspectPath` allows it only as the first segment. A probe flags the
  // whole client, so that locked Codex out of `/mcp`: judge the path without
  // its `.well-known` segments.
  private def isProbe(request: Request): Boolean =
    Probe.suspectPath(request.path.segments.filterNot(_ == ".well-known").foldLeft(Path.root)(_ / _))

  private val probeShape: Detector =
    val reason = Reason("probe-shape")
    Detector.pure(DetectorName("probe-shape")): (request, _) =>
      Option.when(isProbe(request))(Verdict(Tier.Confirmed, reason, Some(Response.notFound)))

  private def isCostly(javadoc: Extractor.JavadocCache, sources: Extractor.SourcesCache)(costly: Costly): UIO[Boolean] =
    costly.jar match
      case Jar.Javadoc => javadoc.cache.contains(costly.gav).map(!_)
      case Jar.Sources => sources.cache.contains(costly.gav).map(!_)

  /** A `NewKeyPerClient` under another name: its own `GUARD_DISABLED_DETECTORS` entry and log reason. */
  private def renamed(detector: Detector, name: DetectorName, reason: Reason): Detector =
    Detector(name, (request, client) => detector.check(request, client).map(_.map(_.copy(reason = reason))))

  val layer: ZLayer[Extractor.JavadocCache & Extractor.SourcesCache & MavenCache, Config.Error, Guard] =
    ZLayer.scoped:
      for
        javadoc    <- ZIO.service[Extractor.JavadocCache]
        sources    <- ZIO.service[Extractor.SourcesCache]
        cache      <- ZIO.service[MavenCache]
        config     <- ZIO.config(GuardConfig.config())
        settings   <- ZIO.config(NewKeyPerClient.settings())
        perKey     <- NewKeyPerClient.make(settings, costly, isCostly(javadoc, sources), ClientKey.crawlerOrIp())
        // One budget for browse pages, `/llms`, `/api` and MCP tool calls.
        newKeys     = Detector(perKey.name, (request, client) => mcpAsApi(request).flatMap(perKey.check(_, client)))
        mdSettings <- ZIO.config(NewKeyPerClient.settings("GUARD_METADATA", metadataDefaults))
        isMiss     <- memoizedMiss(cache)
        perMd      <- NewKeyPerClient.make(mdSettings, metadata, isMiss, ClientKey.crawlerOrIp())
        // The same routes and MCP tools, for what they read before any jar.
        mdMisses    = renamed(Detector(perMd.name, (request, client) => mcpAsApi(request).flatMap(perMd.check(_, client))), metadataMissName, metadataMissReason)
        guard      <- Guard.make(
                        config,
                        Chunk(probeShape, newKeys, mdMisses, ClientHints.detector),
                        statsKey = request => browsedGav(request).map(_.toString).orElse(Some(request.path.encode)),
                      )
      yield guard
