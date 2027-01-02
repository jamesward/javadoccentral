import com.jamesward.zio_http_guard.guard.{ClientId, Guard}
import com.jamesward.zio_mavencentral.JarCache
import com.jamesward.zio_mavencentral.{GavCacheMiddleware, MavenCentral}
import com.jamesward.zio_mavencentral.MavenCentral.MavenCentralRepo
import zio.*
import zio.durationInt
import zio.http.*
import zio.http.Header.Accept
import zio.http.codec.PathCodec
import zio.schema.*
import zio.schema.annotation.fieldName
import zio.schema.codec.JsonCodec as SchemaJsonCodec

import scala.annotation.unused

import SymbolSearch.HerokuInference

object Web:
  given CanEqual[Path, Path] = CanEqual.derived
  given CanEqual[Method, Method] = CanEqual.derived
  given CanEqual[MediaType, MediaType] = CanEqual.derived

  private def acceptsMarkdown(request: Request): Boolean =
    request.header(Accept).exists: accept =>
      val types = accept.mimeTypes.map(_.mediaType)
      types.exists(_ == MediaType.text.markdown) && !types.exists(mt => mt == MediaType.text.html || mt == MediaType.any)

  // A human opening a URL in a browser sends `Accept: text/html`. MCP clients
  // that GET /mcp to open the (unsupported) server→client SSE stream send
  // `Accept: text/event-stream`, and CLI tools like curl send `*/*`; neither
  // lists `text/html`. So the presence of `text/html` cleanly distinguishes a
  // browser from an MCP client — more reliable than User-Agent sniffing.
  private def prefersHtml(request: Request): Boolean =
    request.header(Accept).exists(_.mimeTypes.exists(_.mediaType == MediaType.text.html))

  // A text Content-Type without `charset` makes browsers decode UTF-8 as
  // windows-1252, so an em dash shows up as "â€”". Name the charset.
  private def utf8ContentType(mediaType: MediaType): Headers =
    Headers(Header.ContentType(mediaType, charset = Some(java.nio.charset.StandardCharsets.UTF_8.nn)))

  private def utf8Response(content: String, mediaType: MediaType): Response =
    Response(headers = utf8ContentType(mediaType), body = Body.fromString(content))

  private def markdownResponse(content: String): Response =
    utf8Response(content, MediaType.text.markdown)

  private def plainTextResponse(content: String): Response =
    utf8Response(content, MediaType.text.plain)

  // Browse redirects belong to browse handlers rather than a global aspect;
  // REST endpoints use the same query parameter names without redirecting.
  private def trailingSlashRedirect(request: Request): Option[Response] =
    Option.when(request.url.path.hasTrailingSlash && request.url.path != Path.root):
      Response.redirect(request.url.dropTrailingSlash)

  private def appendQueryParamRedirect(request: Request, name: String): Option[Response] =
    request.url.queryParam(name).map: value =>
      Response.redirect(request.url.path(request.path / value).setQueryParams(), true)
    .orElse(trailingSlashRedirect(request))

  def withGroupId(groupId: MavenCentral.GroupId, request: Request): Handler[MavenCache & MavenCentralRepo, Nothing, (MavenCentral.GroupId, Request), Response] =
    appendQueryParamRedirect(request, "artifactId").map(_.toHandler).getOrElse {
    Handler.fromZIO:
      MavenCache.artifacts(groupId)
    .flatMap: artifacts =>
      if acceptsMarkdown(request) then
        val md = s"# $groupId\n\n## Artifacts\n\n" +
          artifacts.map(a => s"- [$a](https://www.javadocs.dev/$groupId/$a)").mkString("\n")
        markdownResponse(md).toHandler
      else
        Response.html(UI.page("javadocs.dev", UI.needArtifactId(groupId, artifacts))).toHandler
    .catchAll:
      case _: MavenCache.Unavailable =>
        upstreamUnavailable.toHandler
      case _: MavenCentral.GroupIdNotFoundError =>
      if acceptsMarkdown(request) then
        markdownResponse(s"# $groupId\n\nGroupId not found.").toHandler
      else
        Response.html(UI.page("javadocs.dev", UI.invalidGroupId(groupId)), Status.NotFound).toHandler
    }

  /**
   * The artifact page (`/{groupId}/{artifactId}`), as a [[StateMachine]]:
   * {{{
   * Lookup ──▶ Versions
   *   ├──▶ NotAnArtifact ──▶ SplitGroup          (`/com/jamesward` → `/com.jamesward`)
   *   │      └──▶ UnknownArtifact(NoSuchArtifact)
   *   └──(error: invalid coordinates)──▶ UnknownArtifact(InvalidCoordinates)
   * UnknownArtifact ──▶ GroupArtifacts | InvalidGroup
   * }}}
   * Every failure is an error edge, so the machine can't fail.
   */
  object ArtifactPage:
    /** The requested coordinates: the machine's input. */
    case class Lookup(groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId)
    /** No such artifact: the groupId may continue into the artifactId segment. */
    private case class NotAnArtifact(groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId)
    /** List the group's artifacts instead, saying why. */
    private case class UnknownArtifact(groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId, why: Unknown)

    /**
     * Why the requested artifact wasn't shown. A reason rather than the artifactId to report
     * (`Option[ArtifactId]`), which could name an artifact that wasn't requested.
     */
    enum Unknown derives CanEqual:
      /** The coordinates couldn't be looked up: the page names no missing artifact. */
      case InvalidCoordinates
      /** The group exists but this artifact doesn't: the page says so. */
      case NoSuchArtifact

    case class Versions private[ArtifactPage] (groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId, versions: Seq[MavenCentral.Version])
    case class SplitGroup private[ArtifactPage] (groupId: MavenCentral.GroupId)
    case class GroupArtifacts private[ArtifactPage] (groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId, artifactIds: Seq[MavenCentral.ArtifactId], why: Unknown):
      /** The artifactId the page reports missing, if any. */
      def notFound: Option[MavenCentral.ArtifactId] = Option.when(why == Unknown.NoSuchArtifact)(artifactId)
    case class InvalidGroup private[ArtifactPage] (groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId)
    /** Maven Central couldn't be reached and nothing is cached. */
    case class Unavailable private[ArtifactPage] (groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId)

    type Page = Versions | SplitGroup | GroupArtifacts | InvalidGroup | Unavailable

    private def lookup(lookup: Lookup): ZIO[MavenCache & MavenCentralRepo, Nothing, Versions | NotAnArtifact | Unavailable] =
      val Lookup(groupId, artifactId) = lookup
      // No versions: the path's metadata is a group's (plugin prefixes), not an artifact's.
      MavenCache.versions(MavenCentral.GroupArtifact(groupId, artifactId)).map: versions =>
        if versions.nonEmpty then Versions(groupId, artifactId, versions) else NotAnArtifact(groupId, artifactId)
      .catchAll:
        case _: MavenCentral.GroupIdOrArtifactIdNotFoundError => ZIO.succeed(NotAnArtifact(groupId, artifactId))
        case _: MavenCache.Unavailable                        => ZIO.succeed(Unavailable(groupId, artifactId))

    private def splitGroup(notAnArtifact: NotAnArtifact): ZIO[MavenCache & MavenCentralRepo, Nothing, SplitGroup | UnknownArtifact | Unavailable] =
      val NotAnArtifact(groupId, artifactId) = notAnArtifact
      val combinedGroupId = MavenCentral.GroupId(groupId.toString + "." + artifactId.toString)
      MavenCache.artifacts(combinedGroupId).as(SplitGroup(combinedGroupId))
        .catchAll:
          case _: MavenCentral.GroupIdNotFoundError => ZIO.succeed(UnknownArtifact(groupId, artifactId, Unknown.NoSuchArtifact))
          case _: MavenCache.Unavailable            => ZIO.succeed(Unavailable(groupId, artifactId))

    private def groupArtifacts(unknown: UnknownArtifact): ZIO[MavenCache & MavenCentralRepo, Nothing, GroupArtifacts | InvalidGroup | Unavailable] =
      // A new artifact may be missing from a cached listing: refresh it if so.
      MavenCache.artifactsIncluding(unknown.groupId, unknown.artifactId).map(artifactIds => GroupArtifacts(unknown.groupId, unknown.artifactId, artifactIds, unknown.why))
        .catchAll:
          case _: MavenCentral.GroupIdNotFoundError => ZIO.succeed(InvalidGroup(unknown.groupId, unknown.artifactId))
          case _: MavenCache.Unavailable            => ZIO.succeed(Unavailable(unknown.groupId, unknown.artifactId))

    val machine: StateMachine[MavenCache & MavenCentralRepo, Nothing, Lookup, Page] =
      StateMachine.step(lookup)
        .on[NotAnArtifact, Versions | Unavailable](StateMachine.step(splitGroup))
        .on[UnknownArtifact, Versions | SplitGroup | Unavailable](StateMachine.step(groupArtifacts))
        .named("artifact-page")

    def run(groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId): ZIO[MavenCache & MavenCentralRepo, Nothing, Page] =
      machine.run(Lookup(groupId, artifactId)).mapError(_.error)

    def render(request: Request)(page: Page): Response =
      page match
        case Versions(groupId, artifactId, versions) =>
          if acceptsMarkdown(request) then
            markdownResponse:
              s"# $groupId:$artifactId\n\n## Versions\n\n" +
                versions.map(v => s"- [$v](https://www.javadocs.dev/$groupId/$artifactId/$v)").mkString("\n")
          else
            Response.html(UI.page("javadocs.dev", UI.needVersion(groupId, artifactId, versions)))
        case SplitGroup(groupId) =>
          Response.redirect(URL(Path.root / groupId.toString))
        case groupArtifacts: GroupArtifacts =>
          val page = UI.needArtifactId(groupArtifacts.groupId, groupArtifacts.artifactIds, groupArtifacts.notFound)
          Response.html(UI.page("javadocs.dev", page), Status.NotFound)
        case InvalidGroup(groupId, artifactId) =>
          Response.html(UI.page("javadocs.dev", UI.invalidGroupArtifact(groupId, artifactId, groupIdValid = false)), Status.NotFound)
        case Unavailable(_, _) =>
          upstreamUnavailable

  def withArtifactId(groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId, request: Request): Handler[MavenCache & MavenCentralRepo, Nothing, (MavenCentral.GroupId, MavenCentral.ArtifactId, Request), Response] =
    appendQueryParamRedirect(request, "version").map(_.toHandler).getOrElse:
      Handler.fromZIO(ArtifactPage.run(groupId, artifactId).map(ArtifactPage.render(request)))

  given zio.json.JsonEncoder[Extractor.Content] = zio.json.DeriveJsonEncoder.gen[Extractor.Content]

  /**
   * The HTML page for a version (`/{groupId}/{artifactId}/{version}`), as a [[StateMachine]]:
   * {{{
   * Open ──▶ IndexPage                        (redirect to its index.html)
   *   ├──▶ NoIndex ──▶ FileList               (its pages, with the artifact's versions)
   *   ├──▶ NoPages (an empty jar) ──▶ SourceDocsIndex | EmptyJavadoc
   *   ├──(error: upstream unavailable)──▶ Unavailable
   *   ├──(error: too many jar fetches)──▶ Busy
   *   └──(error: no such version or jar)──▶ NoJavadoc ──▶ SourceDocsIndex
   *                                           └──▶ NoSources ──▶ MissingVersion | NoSuchArtifact
   * }}}
   * `SourceDocsIndex` lists the declarations read from the sources jar (`SourceDocsStore`).
   * Every failure is an error edge, so the machine can't fail.
   */
  object VersionPage:
    /** The requested version: the machine's input. */
    case class Open(gav: MavenCentral.GroupArtifactVersion)
    /** The jar has no `index.html`, so the page lists its HTML (or dokka GFM markdown) pages. */
    private case class NoIndex(gav: MavenCentral.GroupArtifactVersion, files: ::[String])
    /** The jar has no pages at all: usually a manifest-only jar (see `Extractor.EmptyJar`). */
    private case class NoPages(gav: MavenCentral.GroupArtifactVersion)
    /** The version or its javadoc jar doesn't exist. */
    private case class NoJavadoc(gav: MavenCentral.GroupArtifactVersion)
    /** No javadoc jar, and no Java, Scala or Kotlin sources to read instead. */
    private case class NoSources(gav: MavenCentral.GroupArtifactVersion)

    case class IndexPage private[VersionPage] (gav: MavenCentral.GroupArtifactVersion)
    case class FileList private[VersionPage] (gav: MavenCentral.GroupArtifactVersion, versions: Seq[MavenCentral.Version], files: ::[String])
    /** The javadoc jar exists but documents nothing: the page points at the sources instead. */
    case class EmptyJavadoc private[VersionPage] (gav: MavenCentral.GroupArtifactVersion, versions: Seq[MavenCentral.Version])
    /** No usable javadoc jar, but declarations read from the sources jar. */
    case class SourceDocsIndex private[VersionPage] (gav: MavenCentral.GroupArtifactVersion, versions: Seq[MavenCentral.Version], declarations: ::[SourceDocs.Summary])
    case class Unavailable private[VersionPage] (gav: MavenCentral.GroupArtifactVersion)
    /** javadocs.dev is fetching too many other jars to fetch this one now. */
    case class Busy private[VersionPage] (gav: MavenCentral.GroupArtifactVersion)
    case class MissingVersion private[VersionPage] (gav: MavenCentral.GroupArtifactVersion, versions: Seq[MavenCentral.Version])
    /** Not even the artifact's versions can be listed: its artifact page explains. */
    case class NoSuchArtifact private[VersionPage] (gav: MavenCentral.GroupArtifactVersion)

    type Page = IndexPage | FileList | EmptyJavadoc | SourceDocsIndex | Unavailable | Busy | MissingVersion | NoSuchArtifact

    type Env = MavenCache & Extractor.JavadocCache & SourceDocsStore.Env

    private def open(open: Open): ZIO[MavenCache & Client & MavenCentralRepo & Extractor.JavadocCache, Nothing, IndexPage | NoIndex | NoPages | Unavailable | Busy | NoJavadoc] =
      val gav = open.gav
      Extractor.javadocJar(gav).flatMap: handle =>
        handle.hasEntry("index.html").flatMap: hasIndex =>
          if hasIndex then ZIO.succeed(IndexPage(gav))
          else handle.filterEntryNames(isPage).map(files => pages(gav, files.toList.sorted))
      .catchAll:
        case _: JarCache.UpstreamUnavailableError                          => ZIO.succeed(Unavailable(gav))
        case _: Extractor.JarBusy                                          => ZIO.succeed(Busy(gav))
        case _: MavenCentral.NotFoundError | _: JarCache.UpstreamCorruptError => ZIO.succeed(NoJavadoc(gav))

    private def isPage(name: String): Boolean =
      name.endsWith(".html") || name.endsWith(".md")

    private def pages(gav: MavenCentral.GroupArtifactVersion, files: List[String]): NoIndex | NoPages =
      files match
        case first :: rest => NoIndex(gav, ::(first, rest))
        case Nil           => NoPages(gav)

    private def listFiles(noIndex: NoIndex): ZIO[MavenCache & MavenCentralRepo, Nothing, FileList] =
      val gav = noIndex.gav
      MavenCache.versions(gav.noVersion).orElseSucceed(Seq.empty)
        .map(FileList(gav, _, noIndex.files))

    private def versions(gav: MavenCentral.GroupArtifactVersion): ZIO[MavenCache & MavenCentralRepo, Nothing, Seq[MavenCentral.Version]] =
      MavenCache.versions(gav.noVersion).orElseSucceed(Seq.empty)

    /** The declarations read from the sources jar, if any; busy / unreachable as states. */
    private def fromSources[A](gav: MavenCentral.GroupArtifactVersion, otherwise: => ZIO[Env, Nothing, A]): ZIO[Env, Nothing, SourceDocsIndex | Busy | Unavailable | A] =
      SourceDocsStore.parsed(gav).foldZIO(
        {
          case _: Extractor.JarBusy                 => ZIO.succeed(Busy(gav))
          case _: JarCache.UpstreamUnavailableError => ZIO.succeed(Unavailable(gav))
          case _                                    => otherwise
        },
        {
          case Some(first :: rest) => versions(gav).map(SourceDocsIndex(gav, _, ::(first, rest)))
          case _                   => otherwise
        },
      )

    private def noPages(noPages: NoPages): ZIO[Env, Nothing, SourceDocsIndex | EmptyJavadoc | Busy | Unavailable] =
      val gav = noPages.gav
      fromSources(gav, versions(gav).map(EmptyJavadoc(gav, _)))

    private def noJavadoc(noJavadoc: NoJavadoc): ZIO[Env, Nothing, SourceDocsIndex | NoSources | Busy | Unavailable] =
      fromSources(noJavadoc.gav, ZIO.succeed(NoSources(noJavadoc.gav)))

    private def noSources(noSources: NoSources): ZIO[MavenCache & MavenCentralRepo, Nothing, MissingVersion | NoSuchArtifact | Unavailable] =
      val gav = noSources.gav
      // The version may be newer than the cached list: refresh it if so.
      MavenCache.versionsIncluding(gav.noVersion, gav.version).map(versions => MissingVersion(gav, versions))
        .catchAll:
          case _: MavenCentral.GroupIdOrArtifactIdNotFoundError => ZIO.succeed(NoSuchArtifact(gav))
          case _: MavenCache.Unavailable                        => ZIO.succeed(Unavailable(gav))

    val machine: StateMachine[Env, Nothing, Open, Page] =
      StateMachine.step(open)
        .on[NoIndex, IndexPage | NoPages | Unavailable | Busy | NoJavadoc](StateMachine.step(listFiles))
        .on[NoPages, FileList | IndexPage | Unavailable | Busy | NoJavadoc](StateMachine.step(noPages))
        .on[NoJavadoc, FileList | EmptyJavadoc | SourceDocsIndex | IndexPage | Unavailable | Busy](StateMachine.step(noJavadoc))
        .on[NoSources, FileList | EmptyJavadoc | SourceDocsIndex | IndexPage | Unavailable | Busy](StateMachine.step(noSources))
        .named("version-page")

    def run(gav: MavenCentral.GroupArtifactVersion): ZIO[Env, Nothing, Page] =
      machine.run(Open(gav)).mapError(_.error)

    def render(page: Page): Response =
      page match
        case IndexPage(gav) =>
          Response.redirect(URL(gav.toPath / "index.html"))
        case FileList(gav, versions, files) =>
          Response.html(UI.page("javadocs.dev", UI.javadocFileList(gav.groupId, gav.artifactId, gav.version, versions, files)))
        case EmptyJavadoc(gav, versions) =>
          Response.html(UI.page("javadocs.dev", UI.emptyJavadoc(gav.groupId, gav.artifactId, gav.version, versions)))
        case SourceDocsIndex(gav, versions, declarations) =>
          Response.html(UI.page(s"${gav.groupId}:${gav.artifactId} ${gav.version}", SourceDocsPages.index(gav, versions, declarations)))
        case Unavailable(_) =>
          upstreamUnavailable
        case Busy(_) =>
          busy
        case MissingVersion(gav, versions) =>
          Response.html(UI.page("javadocs.dev", UI.noJavadoc(gav.groupId, gav.artifactId, versions, gav.version)), Status.NotFound) // todo: message
        case NoSuchArtifact(gav) =>
          Response.redirect(URL(gav.groupId / gav.artifactId)) // todo: message

  /**
   * Where a page under `latest` (`/{groupId}/{artifactId}/latest/{path}`) redirects, as a
   * [[StateMachine]], so a project can link to a class without updating the version at every
   * release (#292):
   * {{{
   * Open ──▶ Resolved ──▶ ToPage       (the same path in the newest version)
   *   │         ├──▶ ToVersion          (that version has no such page: its index instead)
   *   │         ├──(error: upstream unavailable)──▶ Unavailable
   *   │         └──(error: too many jar fetches)──▶ Busy
   *   ├──▶ NoSuchArtifact               (its artifact page explains)
   *   └──(error: latest unavailable)──▶ Unavailable
   * }}}
   * The page is looked up in the newest version's javadoc jar, which the redirected request
   * reads anyway. A page read from the sources (`source-docs/…`) isn't a jar entry, so it
   * redirects as is. Every failure is an error edge, so the machine can't fail.
   */
  object LatestPage:
    /** The requested page and query: the machine's input. */
    case class Open(ga: MavenCentral.GroupArtifact, path: Path, query: QueryParams)
    /** The newest version is known: does it have the page? */
    private case class Resolved(gav: MavenCentral.GroupArtifactVersion, path: Path, query: QueryParams)

    case class ToPage private[LatestPage] (gav: MavenCentral.GroupArtifactVersion, path: Path, query: QueryParams)
    case class ToVersion private[LatestPage] (gav: MavenCentral.GroupArtifactVersion)
    case class NoSuchArtifact private[LatestPage] (ga: MavenCentral.GroupArtifact)
    case class Unavailable private[LatestPage] (ga: MavenCentral.GroupArtifact)
    /** javadocs.dev is fetching too many other jars to fetch this one now. */
    case class Busy private[LatestPage] (gav: MavenCentral.GroupArtifactVersion)

    type Target = ToPage | ToVersion | NoSuchArtifact | Unavailable | Busy

    type Env = Extractor.LatestCache & Extractor.JavadocCache & Client & MavenCentralRepo

    private def resolve(open: Open): ZIO[Extractor.LatestCache, Nothing, Resolved | NoSuchArtifact | Unavailable] =
      ZIO.serviceWithZIO[Extractor.LatestCache](_.cache.get(open.ga))
        .map(latest => Resolved(MavenCentral.GroupArtifactVersion(open.ga.groupId, open.ga.artifactId, latest), open.path, open.query))
        .catchAll:
          case _: Extractor.LatestUnavailable                                                   => ZIO.succeed(Unavailable(open.ga))
          case _: (MavenCentral.GroupIdOrArtifactIdNotFoundError | Extractor.LatestNotFound) => ZIO.succeed(NoSuchArtifact(open.ga))

    private def find(resolved: Resolved): ZIO[Extractor.JavadocCache & Client & MavenCentralRepo, Nothing, ToPage | ToVersion | Unavailable | Busy] =
      val Resolved(gav, path, query) = resolved
      if SourceDocs.idOf(path.toString).isDefined then ZIO.succeed(ToPage(gav, path, query))
      else
        Extractor.javadocJar(gav).flatMap(_.hasEntry(path.toString.takeWhile(_ != '#')))
          .map(found => if found then ToPage(gav, path, query) else ToVersion(gav))
          .catchAll:
            case _: JarCache.UpstreamUnavailableError                             => ZIO.succeed(Unavailable(gav.noVersion))
            case _: Extractor.JarBusy                                             => ZIO.succeed(Busy(gav))
            case _: MavenCentral.NotFoundError | _: JarCache.UpstreamCorruptError => ZIO.succeed(ToVersion(gav))

    val machine: StateMachine[Env, Nothing, Open, Target] =
      StateMachine.step(resolve)
        .on[Resolved, NoSuchArtifact | Unavailable](StateMachine.step(find))
        .named("latest-page")

    def run(ga: MavenCentral.GroupArtifact, path: Path, query: QueryParams): ZIO[Env, Nothing, Target] =
      machine.run(Open(ga, path, query)).mapError(_.error)

    def render(target: Target): Response =
      target match
        case ToPage(gav, path, query) => Response.redirect(URL(gav.toPath ++ path, queryParams = query))
        case ToVersion(gav)           => Response.redirect(URL(gav.toPath))
        case NoSuchArtifact(ga)       => Response.redirect(URL(ga.toPath))
        case Unavailable(_)           => upstreamUnavailable
        case Busy(_)                  => busy

  /** A version's symbol listing as markdown (`/llms/{g}/{a}/{v}`, and `/{g}/{a}/{v}` asked for
   *  markdown). With no symbols it says so and points at the sources, instead of an empty list. */
  def symbolsMarkdown(gav: MavenCentral.GroupArtifactVersion, contents: Set[Extractor.Content]): String =
    val heading = s"# ${gav.groupId}:${gav.artifactId} ${gav.version}\n\n## Symbols\n\n"
    if contents.isEmpty then
      heading +
        "The javadoc jar documents no symbols. Many Kotlin Multiplatform libraries publish an empty " +
        "javadoc jar and host their API docs elsewhere; the sources jar carries the KDoc comments. " +
        s"List its files with https://www.javadocs.dev/api/list-source-files?${gavQuery(gav)} " +
        "or the MCP tool `list_source_files`."
    else
      heading + contents.toSeq.sortBy(_.fqn).map: c =>
        s"- [${c.fqn}](${symbolUrl(gav, c.link)}) (${c.kind})"
      .mkString("\n")

  /** Where a symbol's docs are read: its page in the javadoc jar, or, for one read from
   *  the sources (no usable javadoc jar), the REST API. */
  private def symbolUrl(gav: MavenCentral.GroupArtifactVersion, link: String): String =
    if SourceDocs.idOf(link).isDefined then
      s"https://www.javadocs.dev/api/javadoc-symbol?${gavQuery(gav)}&" + QueryParams("link" -> link).encode.stripPrefix("?")
    else s"https://www.javadocs.dev${gav.toPath}/$link"

  /** `groupId=…&artifactId=…&version=…`, for REST API links. */
  def gavQuery(gav: MavenCentral.GroupArtifactVersion): String =
    QueryParams("groupId" -> gav.groupId.toString, "artifactId" -> gav.artifactId.toString, "version" -> gav.version.toString)
      .encode.stripPrefix("?")

  def withVersion(groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId, version: MavenCentral.Version, request: Request):
      Handler[MavenCache & Extractor.LatestCache & Client & MavenCentralRepo & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolIndex & SymbolSearch.SymbolSearchGuard, Nothing, (MavenCentral.GroupId, MavenCentral.ArtifactId, MavenCentral.Version, Path, Request), Response] =
    val groupArtifactVersion = MavenCentral.GroupArtifactVersion(groupId, artifactId, version)

    if acceptsMarkdown(request) then
      Handler.fromResponseZIO:
        ApiDocs.contents(groupArtifactVersion).map(contents => markdownResponse(symbolsMarkdown(groupArtifactVersion, contents)))
        .catchAll:
          case _: JarCache.UpstreamUnavailableError =>
            ZIO.succeed(upstreamUnavailable)
          case _: Extractor.JarBusy =>
            ZIO.succeed(busy)
          case _: MavenCentral.NotFoundError | _: JarCache.UpstreamCorruptError =>
            ZIO.succeed:
              Response.notFound(groupArtifactVersion.toPath.toString)
    else if request.header(Accept).exists(_.mimeTypes.exists(_.mediaType.matches(MediaType.application.json))) then
      if groupArtifactVersion.version == MavenCentral.Version.latest then
        // For `/{g}/{a}/latest` with `Accept: application/json`, return just the
        // resolved latest version as JSON (e.g. `{"version":"4.0.0"}`) rather
        // than redirecting / listing symbols.
        Handler.fromResponseZIO:
          ZIO.serviceWithZIO[Extractor.LatestCache](_.cache.get(groupArtifactVersion.noVersion)).map: latest =>
            import zio.json.*
            Response.json(Map("version" -> latest.toString).toJson)
          .catchAll:
            case _: Extractor.LatestUnavailable =>
              ZIO.succeed(upstreamUnavailable)
            case _: (MavenCentral.GroupIdOrArtifactIdNotFoundError | Extractor.LatestNotFound) =>
              ZIO.succeed:
                Response.notFound(groupArtifactVersion.noVersion.toPath.toString)
      else
        Handler.fromResponseZIO:
          ApiDocs.contents(groupArtifactVersion).map: contents =>
            import zio.json.*
            Response.json(contents.toJson)
          .catchAll:
            case _: JarCache.UpstreamUnavailableError =>
              ZIO.succeed(upstreamUnavailable)
            case _: Extractor.JarBusy =>
              ZIO.succeed(busy)
            case _: MavenCentral.NotFoundError | _: JarCache.UpstreamCorruptError =>
              ZIO.succeed:
                Response.notFound(groupArtifactVersion.toPath.toString)
    else
      Handler.fromZIO:
        if groupArtifactVersion.version == MavenCentral.Version.latest then
          ZIO.serviceWithZIO[Extractor.LatestCache](_.cache.get(groupArtifactVersion.noVersion)).map: latest =>
            Response.redirect(URL(groupArtifactVersion.noVersion / latest))
          .catchAll:
            case _: Extractor.LatestUnavailable =>
              ZIO.succeed(upstreamUnavailable)
            case _: (MavenCentral.GroupIdOrArtifactIdNotFoundError | Extractor.LatestNotFound) =>
              ZIO.succeed(Response.redirect(URL(groupArtifactVersion.noVersion.toPath)))
        else
          VersionPage.run(groupArtifactVersion).tap(indexBrowsed).map(VersionPage.render)

  /** Adds a browsed version to the symbol index, as loading a javadoc jar's `index.html` does:
   *  a page with no `index.html` (dokka markdown, or docs read from the sources jar) would
   *  otherwise never make its artifact findable by search. */
  private def indexBrowsed(page: VersionPage.Page): ZIO[Client & MavenCentralRepo & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolIndex & SymbolSearch.SymbolSearchGuard, Nothing, Unit] =
    page match
      case VersionPage.SourceDocsIndex(gav, _, _) => SymbolSearch.indexJavadocContents(gav)
      case VersionPage.FileList(gav, _, _)        => SymbolSearch.indexJavadocContents(gav)
      case _                                      => ZIO.unit

  /** Best-effort `Content-Type` for the bytes of a jar entry, based on the
   *  entry's filename suffix. `text/html` is the dominant case; others
   *  appear in edge paths (CSS/JS/images served alongside javadoc HTML). */
  private def contentTypeFor(filename: String): MediaType =
    val lower = filename.toLowerCase
    if      lower.endsWith(".html") || lower.endsWith(".htm") then MediaType.text.html
    else if lower.endsWith(".css")                            then MediaType.text.css
    else if lower.endsWith(".js")                             then MediaType.text.javascript
    else if lower.endsWith(".json")                           then MediaType.application.json
    else if lower.endsWith(".svg")                            then MediaType.image.`svg+xml`
    else if lower.endsWith(".png")                            then MediaType.image.png
    else if lower.endsWith(".gif")                            then MediaType.image.gif
    else if lower.endsWith(".jpg") || lower.endsWith(".jpeg") then MediaType.image.jpeg
    else if lower.endsWith(".txt")                            then MediaType.text.plain
    else if lower.endsWith(".md")                             then MediaType.text.markdown
    else                                                           MediaType.application.`octet-stream`

  /** 503 for a jar Maven Central could not be reached for (network error,
   *  timeout, or throttling from every mirror). Not cached, so a retry works. */
  /** 503 for a jar javadocs.dev is too busy to fetch right now ([[Extractor.JarBusy]]):
   *  overload here, not a Maven Central problem, so it says so. Not cached. */
  private val busy: Response =
    Response(
      status  = Status.ServiceUnavailable,
      headers = Headers(Header.RetryAfter.ByDuration(30.seconds), Header.CacheControl.NoStore),
      body    = Body.fromString("javadocs.dev is busy fetching other javadoc jars right now. Please retry shortly."),
    )

  private val upstreamUnavailable: Response =
    Response(
      status  = Status.ServiceUnavailable,
      headers = Headers(Header.RetryAfter.ByDuration(30.seconds), Header.CacheControl.NoStore),
      body    = Body.fromString("Maven Central could not be reached right now. Please retry shortly."),
    )

  def withFile(groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId, version: MavenCentral.Version, file: Path, request: Request):
      Handler[Client & MavenCentralRepo & SymbolIndex & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolSearch.SymbolSearchGuard, Nothing, (MavenCentral.GroupId, MavenCentral.ArtifactId, MavenCentral.Version, Path, Request), Response] =
    val groupArtifactVersion = MavenCentral.GroupArtifactVersion(groupId, artifactId, version)

    // todo: reduce duplication on error handling
    if acceptsMarkdown(request) && file.toString.endsWith(".html") then
      Handler.fromResponseZIO:
        Extractor.javadocSymbolContents(groupArtifactVersion, file.toString, Extractor.LinkBase.Page).map(markdownResponse)
        .catchAll:
          case _: JarCache.UpstreamUnavailableError =>
            ZIO.succeed(upstreamUnavailable)
          case _: Extractor.JarBusy =>
            ZIO.succeed(busy)
          case _: MavenCentral.NotFoundError | _: JarCache.UpstreamCorruptError =>
            ZIO.succeed:
              Response.redirect(URL(groupArtifactVersion.toPath))
          case _: Extractor.JavadocFileNotFound =>
            ZIO.succeed:
              Response.notFound((groupArtifactVersion.toPath ++ file).toString)
          case _: Extractor.JavadocContentError =>
            ZIO.succeed:
              Response.notFound((groupArtifactVersion.toPath ++ file).toString)
          // The version page explains the empty jar.
          case _: Extractor.EmptyJar =>
            ZIO.succeed:
              Response.redirect(URL(groupArtifactVersion.toPath))
    else
      val response =
        if SourceDocs.idOf(file.toString).isDefined then sourceDocResponse(groupArtifactVersion, file, request)
        else jarEntryResponse(groupArtifactVersion, file)
      Handler.fromFunctionZIO[(MavenCentral.GroupId, MavenCentral.ArtifactId, MavenCentral.Version, Path, Request)](_ => response)

  /** A jar entry, served as is. Small entries are served from memory and big ones streamed
   *  (see `Extractor.javadocEntry`). Either way the response has a Content-Length, and a
   *  missing entry is a 404 before anything is sent. */
  private def jarEntryResponse(groupArtifactVersion: MavenCentral.GroupArtifactVersion, file: Path):
      ZIO[Client & MavenCentralRepo & SymbolIndex & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolSearch.SymbolSearchGuard, Nothing, Response] =
    ZIO.when(file.toString == "index.html")(SymbolSearch.indexJavadocContents(groupArtifactVersion)) // update the cache
      *> Extractor.javadocEntry(groupArtifactVersion, file.toString).map: entry =>
        Response(
          body    = entry match
            case Extractor.Entry.InMemory(bytes)       => Body.fromChunk(bytes)
            case Extractor.Entry.Streamed(size, bytes) => Body.fromStream(bytes, size),
          headers = Headers(Header.ContentType(contentTypeFor(file.toString))),
        )
    .catchAll:
      case _: JarCache.UpstreamUnavailableError =>
        ZIO.succeed(upstreamUnavailable)
      case _: Extractor.JarBusy =>
        ZIO.succeed(busy)
      case _: MavenCentral.NotFoundError | _: JarCache.UpstreamCorruptError =>
        ZIO.succeed:
          Response.redirect(URL(groupArtifactVersion.toPath))
      case _: Extractor.JavadocFileNotFound =>
        ZIO.succeed:
          Response.notFound((groupArtifactVersion.toPath ++ file).toString)

  /** A declaration read from the sources (`/{g}/{a}/{v}/source-docs/{id}`), as HTML or, when
   *  asked for, markdown; the jar entry of that path when the version's javadoc is usable. */
  private def sourceDocResponse(groupArtifactVersion: MavenCentral.GroupArtifactVersion, file: Path, request: Request):
      ZIO[Client & MavenCentralRepo & SymbolIndex & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolSearch.SymbolSearchGuard, Nothing, Response] =
    ApiDocs.declaration(groupArtifactVersion, file.toString).foldZIO(
      {
        case _: JarCache.UpstreamUnavailableError => ZIO.succeed(upstreamUnavailable)
        case _: Extractor.JarBusy                 => ZIO.succeed(busy)
        case _                                    => ZIO.succeed(Response.notFound((groupArtifactVersion.toPath ++ file).toString))
      },
      {
        case Some(declaration) if acceptsMarkdown(request) =>
          ZIO.succeed(markdownResponse(SourceDocs.renderDeclaration(s"${groupArtifactVersion.groupId}:${groupArtifactVersion.artifactId}:${groupArtifactVersion.version}", declaration)))
        case Some(declaration) =>
          ZIO.succeed(Response.html(UI.page(declaration.fqn, SourceDocsPages.declaration(groupArtifactVersion, declaration))))
        case None => jarEntryResponse(groupArtifactVersion, file)
      },
    )

  /** Shields.io static-badge URL for a label/message/color triple. The
   *  label and message are URL-encoded so `.`, `+`, `-`, and other
   *  punctuation survive transport. */
  private def shieldsBadgeUrl(label: String, message: String, color: String): URL =
    val msg = java.net.URLEncoder.encode(message, "UTF-8").nn
    val lbl = java.net.URLEncoder.encode(label, "UTF-8").nn
    URL.decode(s"https://img.shields.io/static/v1?label=$lbl&message=$msg&color=$color")
      .toOption
      .getOrElse(throw new RuntimeException(s"failed to build shields.io URL for $label/$message"))

  /** Cache the *redirect* response (not the underlying SVG) for an hour at
   *  intermediaries. Browsers and CDNs that fetch this URL on every README
   *  view will reuse the cached 302 instead of re-resolving `latest`. The
   *  upstream `Extractor.LatestCache` already memoizes for 1 hour, so the
   *  client-side TTL matches the server-side TTL. */
  private val badgeCacheControl: Header.CacheControl =
    Header.CacheControl.Multiple(NonEmptyChunk(
      Header.CacheControl.Public,
      Header.CacheControl.MaxAge(1.hour.toSeconds.toInt),
    ))

  /** Shorter TTL for the failure case — if the artifact starts existing later,
   *  we want the badge to flip to the real version reasonably quickly. */
  private val badgeNotFoundCacheControl: Header.CacheControl =
    Header.CacheControl.Multiple(NonEmptyChunk(
      Header.CacheControl.Public,
      Header.CacheControl.MaxAge(5.minutes.toSeconds.toInt),
    ))

  /** GET /{groupId}/{artifactId}/badge.svg
   *
   *  Public badge endpoint for any Maven Central artifact. Resolves the
   *  latest version and 302-redirects to a shields.io static badge of the
   *  form `javadocs.dev | <version>`. Designed to be embedded in third-party
   *  README files alongside a link to `https://javadocs.dev/{g}/{a}/latest`.
   *
   *  An unknown artifact redirects to a red "not found" badge, and an
   *  unreachable Maven Central to an uncached grey "unavailable" one, so the
   *  README still renders and we don't leak 5xx through any upstream image
   *  cache. */
  def badge(gId: MavenCentral.GroupId, aId: MavenCentral.ArtifactId, @unused request: Request):
      Handler[Extractor.LatestCache, Nothing, (MavenCentral.GroupId, MavenCentral.ArtifactId, Request), Response] =
    val ga = MavenCentral.GroupArtifact(gId, aId)
    Handler.fromZIO:
      ZIO.serviceWithZIO[Extractor.LatestCache](_.cache.get(ga))
    .map: version =>
      Response.redirect(shieldsBadgeUrl("javadocs.dev", version.toString, "blue"))
        .addHeader(badgeCacheControl)
    .catchAll:
      case _: Extractor.LatestUnavailable =>
        // Temporary: don't let image caches keep it.
        Response.redirect(shieldsBadgeUrl("javadocs.dev", "unavailable", "lightgrey"))
          .addHeader(Header.CacheControl.NoStore)
          .toHandler
      case _: (MavenCentral.GroupIdOrArtifactIdNotFoundError | Extractor.LatestNotFound) =>
        Response.redirect(shieldsBadgeUrl("javadocs.dev", "not found", "red"))
          .addHeader(badgeNotFoundCacheControl)
          .toHandler

  private def groupIdExtractor(groupId: String): Either[String, MavenCentral.GroupId] =
    if groupId == "mcp" then
      Left("mcp")
    else
      MavenCentral.GroupId.unapply(groupId).toRight(groupId)

  private val groupId: PathCodec[MavenCentral.GroupId] =
    string("groupId").transformOrFailLeft(groupIdExtractor)(_.toString)

  private def artifactIdExtractor(artifactId: String) = MavenCentral.ArtifactId.unapply(artifactId).toRight(artifactId)
  private val artifactId: PathCodec[MavenCentral.ArtifactId] =
    string("artifactId").transformOrFailLeft(artifactIdExtractor)(_.toString)

  private def versionExtractor(version: String) = MavenCentral.Version.unapply(version).toRight(version)
  private val version: PathCodec[MavenCentral.Version] =
    string("version").transformOrFailLeft(versionExtractor)(_.toString)

  def withVersionAndFile(groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId, version: MavenCentral.Version, path: Path, request: Request):
      Handler[MavenCache & Extractor.LatestCache & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & Client & MavenCentralRepo & SymbolIndex & HerokuInference & SymbolSearch.SymbolSearchGuard, Nothing, (MavenCentral.GroupId, MavenCentral.ArtifactId, MavenCentral.Version, Path, Request), Response] =
    trailingSlashRedirect(request).map(_.toHandler).getOrElse:
      if path.isEmpty then
        withVersion(groupId, artifactId, version, request)
      else if version == MavenCentral.Version.latest then
        Handler.fromZIO(LatestPage.run(MavenCentral.GroupArtifact(groupId, artifactId), path, request.url.queryParams).map(LatestPage.render))
      else
        withFile(groupId, artifactId, version, path, request)


  // Browse-UI form GETs submit their value as a query param; redirect it into a
  // path segment. These used to live in a global middleware, but that clashed
  // with the REST /api query params, so each browse handler owns its redirect.
  private def indexQueryRedirect(request: Request): Option[Response] =
    request.url.queryParam("groupId").map: groupId =>
      Response.redirect(request.url.path(Path.root / groupId).setQueryParams(), true)
    .orElse:
      request.url.queryParam("q").map: q =>
        val param = URL.root.setQueryParams(q).toString.stripSuffix("=")
        Response(Status.MovedPermanently, Headers(Header.Location.name -> param))

  def index(request: Request): Handler[SymbolIndex & HerokuInference & Client & MavenCentralRepo & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolSearch.SymbolSearchGuard, Nothing, Request, Response] =
    indexQueryRedirect(request).map(_.toHandler).getOrElse {
    request.queryParameters.map.keys.filterNot(_ == "groupId").headOption.fold(Response.html(UI.page("javadocs.dev", UI.index)).addHeader("Link", UI.linkHeaderValue).toHandler):
      query =>
        // AI search has its own budget (`SymbolSearch.AiBudget`); failures are logged where they happen.
        Handler.fromZIO:
          SymbolSearch.search(query).tapError:
            e =>
              ZIO.logAnnotate(LogAnnotation("query", query), LogAnnotation("reason", e.message))(ZIO.logInfo("Symbol search answered no results"))
        .flatMap:
          results =>
            if acceptsMarkdown(request) then
              val md = s"# Search results for: $query\n\n" +
                (if results.isEmpty then "No results found - but maybe the library just hasn't been indexed yet?"
                else results.toSeq.map(ga => s"- [${ga.groupId}:${ga.artifactId}](https://www.javadocs.dev${ga.toPath})").mkString("\n"))
              markdownResponse(md).toHandler
            else
              Response.html(UI.page("javadocs.dev", UI.symbolSearchResults(query, results))).toHandler
        .catchAll:
          _ =>
            // todo: convey error
            if acceptsMarkdown(request) then
              markdownResponse(s"# Search results for: $query\n\nNo results found.").toHandler
            else
              Response.html(UI.page("javadocs.dev", UI.symbolSearchResults(query, Set.empty))).toHandler
    }

  val robots = Response.text:
    """# As a condition of accessing this website, you agree to abide by the
      |# following content signals:
      |# (a) If a content-signal = yes, you may collect content for that use.
      |# (b) If a content-signal = no, you may not collect content for that use.
      |# (c) If a signal is omitted, permission is neither granted nor restricted.
      |# Signals: search = build a search index; ai-input = use content as input
      |# to AI models at inference time (RAG / grounding); ai-train = train or
      |# fine-tune AI models. javadocs.dev serves public Maven Central
      |# documentation and is built for agent use, so all three are allowed.
      |User-agent: *
      |Content-Signal: search=yes, ai-input=yes, ai-train=yes
      |Allow: /
      |Sitemap: https://www.javadocs.dev/sitemap.xml
      |""".stripMargin

  // MCP Server Card (SEP-2127 / experimental-ext-server-card) served at
  // /.well-known/mcp/server-card.json so agents can discover the Streamable
  // HTTP MCP endpoint at /mcp via a single static GET, without a handshake.
  // Modeled as a schema-derived record (like the rest of the app) and encoded
  // with zio-schema-json; `@fieldName` maps the two non-identifier JSON keys
  // (`$schema`, and the reserved word `type`).
  final case class McpRemote(
    @fieldName("type") transport: String,
    url: String,
  ) derives Schema

  final case class McpServerCard(
    @fieldName("$schema") schema: String,
    name: String,
    version: String,
    title: String,
    description: String,
    websiteUrl: String,
    remotes: List[McpRemote],
  ) derives Schema

  private val mcpServerCardValue = McpServerCard(
    schema = "https://static.modelcontextprotocol.io/schemas/v1/server-card.schema.json",
    name = "dev.javadocs/javadoc-central",
    version = "1.0.0",
    title = MCP.Identity.title,
    description = MCP.Identity.description,
    websiteUrl = MCP.Identity.websiteUrl,
    remotes = List(McpRemote("streamable-http", "https://www.javadocs.dev/mcp")),
  )

  // Value-based JSON: zio-http's `Body.from` encodes the record with the
  // schema-derived JSON `BinaryCodec` (no intermediate string); `contentType`
  // sets `application/json`.
  val mcpServerCard: Response =
    Response(body = Body.from(mcpServerCardValue)(using SchemaJsonCodec.schemaBasedBinaryCodec))
      .contentType(MediaType.application.json)

  // ---- Agent Skill (agentskills.io) + Discovery index (Cloudflare RFC v0.2.0) ----

  // Shared so the index `description` matches the SKILL.md frontmatter (SHOULD per spec).
  private val skillDescription: String =
    "Get Javadoc/Scaladoc and source for Java, Kotlin, and Scala libraries on Maven Central " +
      "via javadocs.dev — resolve versions, list and read rendered API docs, and read library " +
      "source. Use when you need API documentation or source for a Maven Central dependency " +
      "(an import, a stack-trace class, or a build-file coordinate) without a local checkout."

  // Served at /SKILL.md. Based on jamesward/javadocs-power POWER.md, adapted for javadocs.dev.
  val skillMd: String =
    s"""|---
        |name: javadocs
        |description: $skillDescription
        |metadata:
        |  author: James Ward
        |  homepage: https://www.javadocs.dev
        |---
        |
        |# javadocs.dev
        |
        |Browse Javadoc/Scaladoc and source for any artifact on Maven Central (Java,
        |Kotlin, Scala) — no local build, checkout, or jar extraction required.
        |
        |There are three ways to use it:
        |
        |- **MCP server (preferred for agents):** Streamable HTTP at `https://www.javadocs.dev/mcp`.
        |  Its tools resolve the latest version, list Javadoc/source entries, and read
        |  rendered API docs or raw source straight from the live Maven Central catalog.
        |- **REST API:** read-only GET+query endpoints under `https://www.javadocs.dev/api/`
        |  mirror the MCP operations and return JSON. Discover them via OpenAPI at
        |  `https://www.javadocs.dev/openapi.json` or SwaggerUI at
        |  `https://www.javadocs.dev/api/doc`.
        |- **HTTP / URLs:** every page also returns Markdown when requested with the
        |  `Accept: text/markdown` header.
        |
        |## Onboarding
        |
        |### Step 1: Resolve dependencies
        |
        |Before looking anything up, determine the exact Maven Central coordinates
        |(groupId, artifactId, version) the project uses. Identify the build tool from
        |its build file and run its dependency listing — prefer the wrapper / launcher
        |script if one is present:
        |
        |- **Maven** (`pom.xml`, wrapper `mvnw`): `./mvnw dependency:list`
        |- **Gradle** (`build.gradle` or `build.gradle.kts`, wrapper `gradlew`): `./gradlew dependencies`
        |- **sbt** (`build.sbt`, launcher `sbt`): `./sbt dependencyTree`
        |
        |## Best practices
        |
        |### Use the project's resolved versions
        |
        |When querying javadocs.dev, pass the version resolved above. Only look up the
        |latest version if the dependency's version isn't known from the resolved set —
        |API docs and source differ between versions, so using the resolved version
        |avoids mismatches.
        |
        |### Prefer the MCP server
        |
        |If an MCP client is available, connect to `https://www.javadocs.dev/mcp` and use
        |its tools instead of scraping HTML; they return structured results.
        |
        |## URL patterns (fallback)
        |
        |- `/{groupId}` — list artifacts for a group
        |- `/{groupId}/{artifactId}` — list versions for an artifact
        |- `/{groupId}/{artifactId}/{version}` — list classes / symbols
        |- `/{groupId}/{artifactId}/{version}/{path}` — a specific symbol's Javadoc
        |- use `latest` as the version to resolve the newest release
        |
        |Append the Markdown header to any of these to get Markdown instead of HTML:
        |
        |```
        |curl -H "Accept: text/markdown" https://www.javadocs.dev/dev.zio/zio-schema_3/1.8.5/zio/schema/Schema.html
        |```
        |""".stripMargin

  // Serve the exact UTF-8 bytes we also hash, so the discovery digest can never
  // drift from the served artifact regardless of the default charset.
  private val skillMdBytes: Array[Byte] = skillMd.getBytes(java.nio.charset.StandardCharsets.UTF_8)

  val skillMarkdown: Response =
    Response(headers = utf8ContentType(MediaType.text.markdown), body = Body.fromArray(skillMdBytes))

  private val skillDigest: String =
    "sha256:" + java.security.MessageDigest.getInstance("SHA-256")
      .digest(skillMdBytes).map(b => f"${b & 0xff}%02x").mkString

  final case class AgentSkill(
    name: String,
    @fieldName("type") kind: String,
    description: String,
    url: String,
    digest: String,
  ) derives Schema

  final case class AgentSkillsIndex(
    @fieldName("$schema") schema: String,
    skills: List[AgentSkill],
  ) derives Schema

  private val agentSkillsIndexValue = AgentSkillsIndex(
    schema = "https://schemas.agentskills.io/discovery/0.2.0/schema.json",
    skills = List(
      AgentSkill(
        name = "javadocs",
        kind = "skill-md",
        description = skillDescription,
        url = "/SKILL.md",
        digest = skillDigest,
      )
    ),
  )

  // Served at /.well-known/agent-skills/index.json (Agent Skills Discovery, RFC v0.2.0).
  val agentSkillsIndex: Response =
    Response(body = Body.from(agentSkillsIndexValue)(using SchemaJsonCodec.schemaBasedBinaryCodec))
      .contentType(MediaType.application.json)

  // Domain-ownership verification token for Manufact.
  val manufactVerification: Response =
    Response.text("manufact-verification=193a56a6341d9ea90b7786287d001036552410d7")

  // ---- API Catalog: RFC 9727 well-known URI, body is an RFC 9264 linkset ----
  final case class CatalogLink(href: String, @fieldName("type") kind: String) derives Schema
  final case class CatalogContext(
    anchor: String,
    @fieldName("service-desc") serviceDesc: List[CatalogLink],
    @fieldName("service-doc") serviceDoc: List[CatalogLink],
  ) derives Schema
  final case class Linkset(linkset: List[CatalogContext]) derives Schema

  private val apiCatalogValue = Linkset(List(
    CatalogContext(
      anchor = "https://www.javadocs.dev/",
      serviceDesc = List(CatalogLink("https://www.javadocs.dev/openapi.json", "application/vnd.oai.openapi+json")),
      serviceDoc = List(CatalogLink("https://www.javadocs.dev/llms.txt", "text/markdown")),
    )
  ))

  val apiCatalog: Response =
    Response(body = Body.from(apiCatalogValue)(using SchemaJsonCodec.schemaBasedBinaryCodec))
      .contentType(MediaType("application", "linkset+json"))

  private val llmsHeader =
    """# javadocs.dev
      |
      |> Javadoc browser for Maven Central artifacts. All pages return markdown when requested with `Accept: text/markdown`.
      |
      |## Usage
      |
      |All javadoc pages support markdown responses via the `Accept: text/markdown` header.
      |
      |### URL patterns
      |
      |- `/{groupId}` — list artifacts for a group
      |- `/{groupId}/{artifactId}` — list versions for an artifact
      |- `/{groupId}/{artifactId}/{version}` — list symbols/classes in a versioned artifact
      |- `/{groupId}/{artifactId}/{version}/{path}` — view javadoc for a specific symbol
      |
      |Use `latest` as the version to resolve to the latest available version.
      |
      |### Example
      |
      |```
      |curl -H "Accept: text/markdown" https://www.javadocs.dev/dev.zio/zio-schema_3/1.8.3/zio/schema/Schema.html
      |```
      |
      |## Symbol search
      |
      |Search for symbols (classes, methods, etc.) across indexed artifacts. The query parameter key is the search term:
      |
      |```
      |curl -H "Accept: text/markdown" "https://www.javadocs.dev/?Schema"
      |```
      |
      |## MCP
      |
      |An MCP server (Streamable HTTP) is available at: `https://www.javadocs.dev/mcp`
      |
      |## REST API
      |
      |A read-only JSON REST API mirroring the MCP tools is available under
      |`https://www.javadocs.dev/api/`. It uses GET requests with query parameters.
      |The generated OpenAPI document is at `https://www.javadocs.dev/openapi.json`,
      |and interactive SwaggerUI documentation is at `https://www.javadocs.dev/api/doc`.
      |
      |## Skills
      |
      |An Agent Skill for driving this service is published at `https://www.javadocs.dev/SKILL.md`
      |and is discoverable via the Agent Skills index at
      |`https://www.javadocs.dev/.well-known/agent-skills/index.json`.
      |""".stripMargin

  // Like the sitemaps: the group ids, and one group's artifacts by the unique index, not the whole
  // `artifact` table per request (any `/llms/<random>` read all of it), and a 503 when the
  // index is unavailable, not a 500 carrying the driver's message.
  val llmsTxt: Handler[SymbolIndex, Nothing, Request, Response] =
    Handler.fromZIO:
      SymbolIndex.allGroupIds.foldZIO(
        indexUnavailable,
        groupIds =>
          val groups = groupIds.toSeq.sortBy(_.toString)
          val md = llmsHeader + "\n## Groups\n\n" +
            groups.map(g => s"- [$g](https://www.javadocs.dev/llms/$g)").mkString("\n") + "\n"
          ZIO.succeed(plainTextResponse(md))
      )

  def llmsGroup(gId: MavenCentral.GroupId, @unused request: Request): Handler[SymbolIndex, Nothing, (MavenCentral.GroupId, Request), Response] =
    Handler.fromZIO:
      SymbolIndex.groupArtifactsIn(gId).foldZIO(
        indexUnavailable,
        filtered =>
          ZIO.succeed:
            if filtered.isEmpty then
              Response(status = Status.NotFound, body = Body.fromString(s"Group $gId not found"))
            else
              val md = s"# $gId\n\n## Artifacts\n\n" +
                filtered.toSeq.sortBy(_.artifactId.toString).map: ga =>
                  s"- [${ga.artifactId}](https://www.javadocs.dev/llms/$gId/${ga.artifactId})"
                .mkString("\n") + "\n"
              plainTextResponse(md)
      )

  def llmsArtifact(gId: MavenCentral.GroupId, aId: MavenCentral.ArtifactId, @unused request: Request): Handler[MavenCache & MavenCentralRepo, Nothing, (MavenCentral.GroupId, MavenCentral.ArtifactId, Request), Response] =
    Handler.fromZIO:
      MavenCache.versions(MavenCentral.GroupArtifact(gId, aId))
    .flatMap: versions =>
      val md = s"# $gId:$aId\n\n## Versions\n\n" +
        versions.map(v => s"- [$v](https://www.javadocs.dev/llms/$gId/$aId/$v)").mkString("\n") + "\n"
      plainTextResponse(md).toHandler
    .catchAll: _ =>
      Response(status = Status.NotFound, body = Body.fromString(s"Artifact $gId:$aId not found")).toHandler

  def llmsVersion(gId: MavenCentral.GroupId, aId: MavenCentral.ArtifactId, ver: MavenCentral.Version, @unused request: Request): Handler[Client & MavenCentralRepo & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & SymbolIndex, Nothing, (MavenCentral.GroupId, MavenCentral.ArtifactId, MavenCentral.Version, Request), Response] =
    val groupArtifactVersion = MavenCentral.GroupArtifactVersion(gId, aId, ver)
    Handler.fromResponseZIO:
      ApiDocs.contents(groupArtifactVersion).map(contents => plainTextResponse(symbolsMarkdown(groupArtifactVersion, contents) + "\n"))
      .catchAll:
        case _: JarCache.UpstreamUnavailableError =>
          ZIO.succeed(upstreamUnavailable)
        case _: Extractor.JarBusy =>
          ZIO.succeed(busy)
        case _: MavenCentral.NotFoundError | _: JarCache.UpstreamCorruptError =>
          ZIO.succeed:
            Response.notFound(groupArtifactVersion.toPath.toString)

  // The sitemaps read the symbol index. If Postgres is busy or down, answer
  // fast with a retryable 503 rather than letting the request hit Heroku's
  // 30 s router timeout (H12).
  private def indexUnavailable(cause: Throwable): UIO[Response] =
    Db.logQueryFailure("Symbol index unavailable", Cause.fail(cause)).as:
      Response(
        status  = Status.ServiceUnavailable,
        headers = Headers(Header.RetryAfter.ByDuration(60.seconds), Header.CacheControl.NoStore),
        body    = Body.fromString("The symbol index is temporarily unavailable. Please retry shortly."),
      )

  private def xmlResponse(xml: scala.xml.Elem): Response =
    Response(
      status = Status.Ok,
      body = Body.fromString(xml.toString),
      headers = Headers(Header.ContentType(MediaType.text.xml))
    )

  val sitemapIndex: Handler[SymbolIndex, Nothing, Request, Response] =
    Handler.fromZIO:
      SymbolIndex.allGroupIds.foldZIO(
        indexUnavailable,
        groupIds =>
          val groups = groupIds.toSeq.sortBy(_.toString)
          ZIO.succeed:
            xmlResponse:
              <sitemapindex xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
                {
                  groups.map: g =>
                    <sitemap>
                      <loc>{"https://www.javadocs.dev/sitemap/" + g}</loc>
                    </sitemap>
                }
              </sitemapindex>
      )

  def sitemapGroup(gId: MavenCentral.GroupId, @unused request: Request): Handler[SymbolIndex, Nothing, (MavenCentral.GroupId, Request), Response] =
    Handler.fromZIO:
      SymbolIndex.groupArtifactsIn(gId).foldZIO(
        indexUnavailable,
        groupArtifacts =>
          ZIO.succeed:
            if groupArtifacts.isEmpty then
              Response(status = Status.NotFound, body = Body.fromString("Group not found"))
            else
              xmlResponse:
                <urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
                  <url>
                    <loc>{"https://www.javadocs.dev/" + gId}</loc>
                  </url>
                  {
                    groupArtifacts.toSeq.sortBy(_.artifactId.toString).flatMap: ga =>
                      Seq(
                        <url>
                          <loc>{"https://www.javadocs.dev" + ga.toPath}</loc>
                        </url>,
                        <url>
                          <loc>{"https://www.javadocs.dev" + ga / MavenCentral.Version.latest}</loc>
                        </url>
                      )
                  }
                </urlset>
      )


  val app: Routes[MavenCache & Extractor.LatestCache & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & Client & MavenCentralRepo & SymbolIndex & HerokuInference & SymbolSearch.SymbolSearchGuard, Response] =
    // `statelessRoutes` from zio-http-mcp only registers POST/GET/DELETE on /mcp.
    // Its `GET /mcp` unconditionally 405s (the stateless transport offers no
    // server→client SSE stream). We replace *only* that exact `GET /mcp` with a
    // handler that serves a human-friendly setup page when a browser opens the
    // URL (Accept: text/html), while still returning 405 to MCP clients (which
    // send Accept: text/event-stream) so protocol compatibility is preserved.
    // POST/DELETE and the PRM well-known routes are left untouched.
    // A HEAD request would otherwise throw inside the route tree (turning into a
    // 500 via `.sandbox`). Register HEAD /mcp explicitly so it mirrors GET's 405.
    val mcpGetRender = (Method.GET / "mcp").render
    val mcpBaseRoutes = MCP.mcpServer.statelessRoutes
    // The guard annotates every log line, including zio-http-mcp's `MCP
    // initialize` / `tools/call` lines, with `client_ip`.
    val mcpRoutes = Routes.fromIterable(
      mcpBaseRoutes.routes.filterNot(_.routePattern.render == mcpGetRender)
    ) ++ Routes(
      Method.GET / "mcp" -> Handler.fromFunction[Request]: request =>
        if prefersHtml(request) then
          Response.html(UI.page("Connect to the javadocs.dev MCP server", UI.mcpSetup))
        else
          Response.status(Status.MethodNotAllowed),
      Method.HEAD / "mcp" -> Handler.fromResponse(Response.status(Status.MethodNotAllowed)),
    )

    // All read endpoints respond to both GET and HEAD. Per RFC 9110, HEAD must
    // behave exactly like GET but with no response body. Using `GET #| HEAD`
    // registers the handler under both methods in the route tree; the
    // `headStripBody` middleware empties the body (while preserving the
    // Content-Length header) for HEAD responses.
    val getOrHead: Method = Method.GET #| Method.HEAD

    val appRoutes = Routes[MavenCache & Extractor.LatestCache & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & Client & MavenCentralRepo & SymbolIndex & HerokuInference & SymbolSearch.SymbolSearchGuard, Nothing](
      getOrHead / Root -> Handler.fromFunctionHandler[Request](index),
      getOrHead / "favicon.ico" -> Handler.fromResource("favicon.ico").orDie,
      getOrHead / "favicon.png" -> Handler.fromResource("favicon.png").orDie,
      getOrHead / "robots.txt" -> robots.toHandler,
      getOrHead / "privacy" -> Response.html(UI.page("Privacy policy", UI.privacyPolicy)).toHandler,
      getOrHead / "SKILL.md" -> skillMarkdown.toHandler,
      getOrHead / "llms.txt" -> llmsTxt,
      getOrHead / "llms" / groupId -> Handler.fromFunctionHandler[(MavenCentral.GroupId, Request)](llmsGroup),
      getOrHead / "llms" / groupId / artifactId -> Handler.fromFunctionHandler[(MavenCentral.GroupId, MavenCentral.ArtifactId, Request)](llmsArtifact),
      getOrHead / "llms" / groupId / artifactId / version -> Handler.fromFunctionHandler[(MavenCentral.GroupId, MavenCentral.ArtifactId, MavenCentral.Version, Request)](llmsVersion),
      getOrHead / "sitemap.xml" -> sitemapIndex,
      getOrHead / "sitemap" / groupId -> Handler.fromFunctionHandler[(MavenCentral.GroupId, Request)](sitemapGroup),
      getOrHead / ".well-known" / "agent-skills" / "index.json" -> agentSkillsIndex.toHandler,
      getOrHead / ".well-known" / "mcp" / "server-card.json" -> mcpServerCard.toHandler,
      getOrHead / ".well-known" / "api-catalog" -> apiCatalog.toHandler,
      getOrHead / ".well-known" / "manufact-verification.txt" -> manufactVerification.toHandler,
      getOrHead / ".well-known" / trailing -> Handler.notFound,
      getOrHead / groupId -> Handler.fromFunctionHandler[(MavenCentral.GroupId, Request)](withGroupId),
      getOrHead / groupId / artifactId -> Handler.fromFunctionHandler[(MavenCentral.GroupId, MavenCentral.ArtifactId, Request)](withArtifactId),
      // Must be registered before the version-trailing catch-all below;
      // otherwise `/g/a/badge.svg` would be interpreted as the version segment
      // of a (non-existent) artifact and 404.
      getOrHead / groupId / artifactId / "badge.svg" -> Handler.fromFunctionHandler[(MavenCentral.GroupId, MavenCentral.ArtifactId, Request)](badge),
      getOrHead / groupId / artifactId / version / trailing -> Handler.fromFunctionHandler[(MavenCentral.GroupId, MavenCentral.ArtifactId, MavenCentral.Version, Path, Request)](withVersionAndFile),
    )

    mcpRoutes ++ Api.routes ++ appRoutes

  // GAV-immutable HTTP cache aspects come from `zio-mavencentral`'s
  // `GavCacheMiddleware`. They short-circuit `If-None-Match`/`If-Modified-
  // Since` to 304 before routing and stamp successful responses with a
  // path-derived stable ETag, epoch `Last-Modified`, and a 365-day
  // `immutable` cache-control.
  private val immutableAssetCacheHeaders: HandlerAspect[Any, Unit] =
    GavCacheMiddleware.cacheHeaders()

  private val immutableAssetNotModified: HandlerAspect[Any, Unit] =
    GavCacheMiddleware.notModified()

  // HEAD support: per RFC 9110, HEAD must behave exactly like GET but with no
  // response body. We enable `Server.Config.generateHeadRoutes = true` (see
  // App.scala) so that zio-http's routing layer dispatches HEAD requests to
  // matching GET handlers. The GET handler still produces a response with a
  // full body, so this middleware strips the body for HEAD responses while
  // preserving the Content-Length the client would have seen for GET. The
  // netty encoder preserves an explicit Content-Length header when the request
  // method is HEAD (see NettyResponseEncoder / zio-http issue #3080).
  private val headStripBody: HandlerAspect[Any, Unit] =
    HandlerAspect.interceptHandlerStateful(
      Handler.fromFunction[Request]: request =>
        (request.method == Method.HEAD, (request, ()))
    )(
      Handler.fromFunction[(Boolean, Response)]:
        case (true, response) =>
          val withContentLength =
            if response.headers.contains(Header.ContentLength.name) then response
            else
              response.body.knownContentLength match
                case Some(len) => response.addHeader(Header.ContentLength(len))
                case None => response
          withContentLength.copy(body = Body.empty)
        case (false, response) => response
    )

  /**
   * Headers on every response, 304s and errors included.
   *
   * `Vary: Accept` on GAV paths: a page there is HTML or, for `Accept: text/markdown`, markdown,
   * under the same `public, immutable` year-long cache headers and path-derived ETag, so a
   * shared cache (or a 304 revalidation) could hand one to a client that asked for the other.
   *
   * `X-Content-Type-Options: nosniff`: jar entries are the publisher's bytes, served with a
   * type from their name; browsers mustn't guess another (an `application/octet-stream` entry
   * that looks like HTML would otherwise render as a page on this origin).
   */
  private def withResponseHeaders[R](routes: Routes[R, Response]): Routes[R, Response] =
    def add(request: Request)(response: Response): Response =
      val nosniff = response.addHeader("X-Content-Type-Options", "nosniff")
      if GavCacheMiddleware.isImmutableAssetPath(request) && !response.headers.contains(Header.Vary.name) then
        nosniff.addHeader(Header.Vary("Accept"))
      else nosniff
    routes.transform[R]: handler =>
      Handler.scoped[R]:
        Handler.fromFunctionZIO[Request](request => handler(request).mapBoth(add(request), add(request)))

  /**
   * Logs Heroku's `X-Request-ID` as `request_id` on every entry made during a
   * request, so the app's lines join with the router's. Heroku passes on a
   * client-supplied id only in this form; anything else isn't logged.
   */
  val requestId: Middleware[Any] =
    Middleware.logAnnotate: request =>
      request.headers.get("X-Request-ID").filter(_.matches("[A-Za-z0-9+/=-]{20,200}")).map(LogAnnotation("request_id", _)).toSet

  // Request lines are logged at INFO with the headers that identify a client
  // or tell a script from a browser. The guard (see `JavadocsGuard`) sits
  // outside everything but `requestId` (so its lines carry the id too), and every log line of a request, including "Downloading jar",
  // carries client_ip / guard_tier; it also logs a per-minute guard_stats.
  // `logDefects` is innermost, so that a defect's line carries them all and the request line says 500.
  val appWithMiddleware: Routes[Guard & MavenCache & Extractor.JavadocCache & Extractor.SourcesCache & SourceDocsStore & Extractor.LatestCache & Client & MavenCentralRepo & SymbolIndex & HerokuInference & SymbolSearch.SymbolSearchGuard, Response] =
    withResponseHeaders(app @@ AppLogging.logDefects @@ immutableAssetNotModified @@ immutableAssetCacheHeaders) @@ Middleware.requestLogging(loggedRequestHeaders = ClientId.identifyingHeaders) @@ headStripBody @@ Guard.fromEnvironment @@ requestId
