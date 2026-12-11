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
    gavPath.flatMap(GavCacheMiddleware.gavFromPath)
      .filterNot(gav => gav.version == MavenCentral.Version.latest || gav.version.toString == "badge.svg")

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

  /** The MCP tools that fetch a jar, by the REST operation each mirrors (same parameters). */
  private val mcpTools: Map[String, String] = Map(
    "get_javadoc_index"    -> "javadoc-index",
    "list_javadoc_symbols" -> "list-javadoc-symbols",
    "get_javadoc_symbol"   -> "javadoc-symbol",
    "list_source_files"    -> "list-source-files",
    "get_source_file"      -> "source-file",
    "get_symbol_source"    -> "symbol-source",
  )

  private def gav(groupId: Option[String], artifactId: Option[String], version: Option[String]): Option[MavenCentral.GroupArtifactVersion] =
    for
      g <- groupId.flatMap(MavenCentral.GroupId.unapply)
      a <- artifactId.flatMap(MavenCentral.ArtifactId.unapply)
      v <- version.flatMap(MavenCentral.Version.unapply).filterNot(_ == MavenCentral.Version.latest)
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
   * An MCP `tools/call` of a tool that fetches a jar, as the `/api` request that mirrors it,
   * for [[apiJar]]; any other request as it is. The guard sees the request before the MCP
   * server reads it; the body is already in memory (zio-http aggregates request bodies), so
   * reading it here doesn't consume it.
   */
  def mcpAsApi(request: Request): UIO[Request] =
    val isCall = request.method == Method.POST && request.path.segments.toList == List("mcp") &&
      request.body.isComplete && request.body.knownContentLength.exists(_ <= maxMcpBody)
    if !isCall then ZIO.succeed(request)
    else
      request.body.asString.option.map: body =>
        body.flatMap(toolCall).fold(request): (operation, arguments) =>
          request.copy(url = URL(Path.root / "api" / operation, queryParams = QueryParams(arguments.view.mapValues(Chunk(_)).toMap)))

  /** The REST operation and arguments of a JSON-RPC `tools/call` of a jar-fetching tool. */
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
    yield operation -> arguments.fields.collect { case (name, Json.Str(value)) => name -> value }.toMap

  // `GavCacheMiddleware` answers a conditional request for a jar entry with a 304 before any
  // jar is fetched. Only those: `/{g}/{a}/{v}` (the version page) with `If-None-Match: x` used
  // to skip the budget and still fetch the jar.
  private def notModifiedEarly(request: Request): Boolean =
    GavCacheMiddleware.isImmutableAssetPath(request) &&
      (request.headers.contains(Header.IfNoneMatch.name) || request.headers.contains(Header.IfModifiedSince.name))

  def costly(request: Request): Option[Costly] =
    if notModifiedEarly(request) then None
    else browsedGav(request).map(Costly(_, Jar.Javadoc)).orElse(apiJar(request))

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

  val layer: ZLayer[Extractor.JavadocCache & Extractor.SourcesCache, Config.Error, Guard] =
    ZLayer.scoped:
      for
        javadoc  <- ZIO.service[Extractor.JavadocCache]
        sources  <- ZIO.service[Extractor.SourcesCache]
        config   <- ZIO.config(GuardConfig.config())
        settings <- ZIO.config(NewKeyPerClient.settings())
        perKey   <- NewKeyPerClient.make(settings, costly, isCostly(javadoc, sources), ClientKey.crawlerOrIp())
        // One budget for browse pages, `/llms`, `/api` and MCP tool calls.
        newKeys   = Detector(perKey.name, (request, client) => mcpAsApi(request).flatMap(perKey.check(_, client)))
        guard    <- Guard.make(
                      config,
                      Chunk(probeShape, newKeys, ClientHints.detector),
                      statsKey = request => browsedGav(request).map(_.toString).orElse(Some(request.path.encode)),
                    )
      yield guard
