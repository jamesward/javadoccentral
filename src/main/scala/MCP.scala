import SymbolSearch.SearchError
import com.jamesward.ziohttp.mcp.*
import com.jamesward.zio_mavencentral.MavenCentral.*
import com.jamesward.zio_mavencentral.JarCache
import zio.*
import zio.schema.{Schema, derived}
import zio.schema.annotation.{description, fieldNameAliases}
import com.jamesward.ziohttp.mcp.OptBool.*

object MCP:

  // Opaque-type + coordinate record schemas come from zio-mavencentral:
  // GroupId/ArtifactId/Version via MavenCentralSchemas, GroupArtifact/
  // GroupArtifactVersion (record, with field descriptions) via their companions.
  // Content (its own non-obvious fields) is a described record from Extractor.scala.
  import com.jamesward.zio_mavencentral.MavenCentralSchemas.given

  // Field descriptions shared by every tool input. They say where a value comes
  // from, so an agent knows which tool to call first.
  private final val groupIdDoc =
    "The Maven groupId, e.g. \"dev.zio\". If you don't know it, find it with search_artifacts (by library name) " +
      "or symbol_to_artifact (by class name)."
  private final val artifactIdDoc =
    "The Maven artifactId, e.g. \"zio_3\". Scala artifactIds usually carry a Scala-version suffix such as _3 or " +
      "_2.13. If you don't know it, find it with search_artifacts or symbol_to_artifact."
  private final val versionPrefixDoc =
    "Optional. Only consider versions in this line: the newest version starting with it, e.g. \"3.9.\" or " +
    "\"3.9\" for the newest Scala 3.9 patch (\"3.9\" doesn't match 3.90), or \"2.\" for the newest 2.x " +
    "when you can't move to a new major. Omit it for the latest version overall."
  private final val versionDoc =
    "The artifact version, e.g. \"2.1.9\". Use get_latest_version to get the latest release."

  @description("A search query.")
  case class Symbol(
    @description("The text to search for — e.g. a class/type name, a package, or part of a groupId/artifactId.")
    query: String,
  ) derives Schema

  @description("A Maven Central artifact (groupId and artifactId) whose latest version to resolve.")
  case class LatestVersionQuery(
    @description(groupIdDoc) @fieldNameAliases("group_id")
    groupId: GroupId,
    @description(artifactIdDoc) @fieldNameAliases("artifact_id")
    artifactId: ArtifactId,
    @description("Optional, default false. When true, also consider pre-releases (milestones, RCs, betas, " +
      "alphas, snapshots), e.g. to find a new API that only exists in a milestone. When false, returns the " +
      "latest release (or the newest pre-release if the artifact has no release at all).")
    @fieldNameAliases("include_pre_releases")
    includePreReleases: Option[Boolean] = None,
    @description(versionPrefixDoc)
    @fieldNameAliases("version_prefix")
    versionPrefix: Option[String] = None,
  ) derives Schema:
    def groupArtifact: GroupArtifact = GroupArtifact(groupId, artifactId)

  // Same fields as zio-mavencentral's GroupArtifactVersion, with this server's
  // descriptions and snake_case aliases.
  @description("A fully-qualified Maven Central artifact coordinate: groupId, artifactId, and version.")
  case class ArtifactVersionQuery(
    @description(groupIdDoc) @fieldNameAliases("group_id")
    groupId: GroupId,
    @description(artifactIdDoc) @fieldNameAliases("artifact_id")
    artifactId: ArtifactId,
    @description(versionDoc)
    version: Version,
  ) derives Schema:
    def gav: GroupArtifactVersion = GroupArtifactVersion(groupId, artifactId, version)

  @description("A Maven Central artifact version whose documented symbols to list, optionally narrowed by name.")
  case class JavadocSymbolsQuery(
    @description(groupIdDoc) @fieldNameAliases("group_id")
    groupId: GroupId,
    @description(artifactIdDoc) @fieldNameAliases("artifact_id")
    artifactId: ArtifactId,
    @description(versionDoc)
    version: Version,
    @description("Optional. Only return symbols whose fully-qualified name contains this text (case-insensitive; " +
      "several space-separated terms must all match), e.g. \"PolymorphicTypeValidator\" or \"judge Builder\". " +
      "When no symbol matches all of several terms, the symbols matching any of them are listed and `note` says " +
      "so. Omit to list every symbol.")
    filter: Option[String] = None,
    @description("Optional, default false. When true, list every matching symbol in full. When false, a listing " +
      "too big to keep short comes without signatures, then as its types only (members left out), then as its " +
      "packages with their types' names; `note` says what was left out.")
    full: Option[Boolean] = None,
  ) derives Schema:
    def gav: GroupArtifactVersion = GroupArtifactVersion(groupId, artifactId, version)

  @description("A pointer to one documented page or source file inside an artifact's jar.")
  case class JavadocSymbol(
    @description(groupIdDoc) @fieldNameAliases("group_id")
    groupId: GroupId,
    @description(artifactIdDoc) @fieldNameAliases("artifact_id")
    artifactId: ArtifactId,
    @description(versionDoc)
    version: Version,
    @description("The relative path/link within the jar, as returned by list_javadoc_symbols or list_source_files.")
    link: String,
  ) derives Schema

  @description("One source file inside an artifact's sources jar, optionally narrowed to a line range or to matching lines.")
  case class SourceFileQuery(
    @description(groupIdDoc) @fieldNameAliases("group_id")
    groupId: GroupId,
    @description(artifactIdDoc) @fieldNameAliases("artifact_id")
    artifactId: ArtifactId,
    @description(versionDoc)
    version: Version,
    @description("The path of the file within the sources jar, as returned by list_source_files.")
    link: String,
    @description("Optional. First line to return (1-based, inclusive). Omit to start at line 1.")
    @fieldNameAliases("start_line")
    startLine: Option[Int] = None,
    @description("Optional. Last line to return (1-based, inclusive). Omit to read to the end of the file.")
    @fieldNameAliases("end_line")
    endLine: Option[Int] = None,
    @description("Optional. Only return lines matching this case-insensitive regex (matched as plain text if it " +
      "is not a valid regex), e.g. \"def apply\" or \"class .*Codec\". At most 500 characters, and matching " +
      "stops after 2 seconds. Combine with startLine/endLine to search part of the file.")
    grep: Option[String] = None,
  ) derives Schema:
    def gav: GroupArtifactVersion = GroupArtifactVersion(groupId, artifactId, version)

  @description("A definition to read the source of: a type, a nested type or a member, by fully-qualified name.")
  case class SymbolSourceQuery(
    @description(groupIdDoc) @fieldNameAliases("group_id")
    groupId: GroupId,
    @description(artifactIdDoc) @fieldNameAliases("artifact_id")
    artifactId: ArtifactId,
    @description("Optional. The artifact version, e.g. \"3.11.6\". Omit to use the latest release.")
    version: Option[Version] = None,
    @description("The fully-qualified name of a class, trait, object, interface, enum, nested type " +
      "(\"zio.http.SSLConfig.Provider\") or member (\"zio.http.SSLConfig.fromResource\", which returns every " +
      "overload). `Outer$Inner` and `Type#member` also work; a name without its package matches any package.")
    symbol: String,
    @description("Optional, default false. When true, return every definition in full. When false, a large " +
      "definition comes as an outline (its members' signatures, with their line ranges) to keep the answer short.")
    full: Option[Boolean] = None,
  ) derives Schema

  // Every tool error is turned into an agent-facing message by ErrorMessages
  // (shared with the REST API), so the MCP surface only ever fails with a String.
  given McpError[String] with
    def message(e: String): String = e

  /**
   * Agent-facing error messages, shared by the MCP tools and the REST API. The
   * domain errors' `toString` (`GroupIdOrArtifactIdNotFoundError(com.example,nope)`)
   * says what failed but not why or what to do, so agents retried blindly. Each
   * message names the coordinates, the likely cause, and the tool to try next.
   */
  object ErrorMessages:
    enum Jar(val name: String, val listTool: String, val alternativeListTool: String):
      case Javadoc extends Jar("javadoc", "list_javadoc_symbols", "list_source_files")
      case Sources extends Jar("sources", "list_source_files", "list_javadoc_symbols")

    private def coordinates(gav: GroupArtifactVersion): String =
      s"${gav.groupId}:${gav.artifactId}:${gav.version}"

    def latest(e: Extractor.LatestError): String = e match
      case e: GroupIdOrArtifactIdNotFoundError =>
        s"Maven Central has no artifact ${e.groupId}:${e.artifactId}. Check the spelling, or use " +
          "search_artifacts to find the exact groupId:artifactId (Scala artifactIds usually carry a " +
          "suffix such as _3 or _2.13)."
      case e: Extractor.LatestNotFound =>
        s"${e.groupArtifact.groupId}:${e.groupArtifact.artifactId} exists on Maven Central, but no " +
          "version could be resolved from its metadata. Use search_artifacts to check whether it moved " +
          "to another groupId."
      case e: Extractor.LatestUnavailable =>
        s"Maven Central could not be reached to resolve the latest version of " +
          s"${e.groupArtifact.groupId}:${e.groupArtifact.artifactId} (${e.reason}). This is a temporary " +
          "upstream problem, not a problem with the request: retry the same call shortly."

    def latestInLine(e: Extractor.LatestError | MavenCache.NoVersionWithPrefix): String = e match
      case e: MavenCache.NoVersionWithPrefix =>
        s"${e.ga.groupId}:${e.ga.artifactId} has no version starting with \"${e.prefix}\"" +
          e.newest.fold(".")(v => s" (its latest is $v).") +
          " Check the prefix, or omit versionPrefix for the latest version overall."
      case e: Extractor.LatestError => latest(e)

    def jar(kind: Jar)(e: Extractor.JarError): String = e match
      case e: NotFoundError =>
        s"No ${kind.name} jar on Maven Central for ${e.groupId}:${e.artifactId}:${e.version}. Either " +
          "that version does not exist (use get_latest_version to get one that does) or the artifact " +
          s"does not publish a ${kind.name} jar (try ${kind.alternativeListTool} instead)."
      case e: JarCache.UpstreamCorruptError =>
        s"The ${kind.name} jar for ${coordinates(e.gav)} downloaded from Maven Central could not be " +
          s"read (${e.reason}). Retry later, or use another version."
      case e: JarCache.UpstreamUnavailableError =>
        s"Maven Central could not be reached to fetch the ${kind.name} jar for ${coordinates(e.gav)} " +
          s"(${e.reason}). This is a temporary upstream problem, not a problem with the request: retry " +
          "the same call shortly."
      case e: Extractor.JarBusy =>
        s"javadocs.dev is busy fetching other jars and couldn't get the ${kind.name} jar for " +
          s"${coordinates(e.gav)} yet (${e.reason}). This is temporary and not a problem with the " +
          "request: retry the same call in about 30 seconds."

    def entry(kind: Jar)(e: Extractor.JarError | Extractor.JavadocFileNotFound | Extractor.JavadocContentError | Extractor.EmptyJar): String =
      e match
        case e: Extractor.EmptyJar =>
          s"The ${kind.name} jar for ${coordinates(e.groupArtifactVersion)} is empty: it holds only a " +
            "manifest, so it has no pages to read. Many Kotlin Multiplatform libraries publish an empty " +
            s"${kind.name} jar and host their docs elsewhere. Use ${kind.alternativeListTool} instead" +
            (kind match
              case Jar.Javadoc => " (the source carries the KDoc/Javadoc comments), then get_source_file."
              case Jar.Sources => ".")
        case e: Extractor.JavadocFileNotFound =>
          s"The ${kind.name} jar for ${coordinates(e.groupArtifactVersion)} has no entry '${e.path}'. " +
            s"Pass a `link` exactly as returned by ${kind.listTool} for this same version."
        case e: Extractor.JavadocContentError =>
          s"The page '${e.path}' in the ${kind.name} jar for ${coordinates(e.groupArtifactVersion)} " +
            "could not be converted to text."
        case e: (NotFoundError | JarCache.UpstreamCorruptError | JarCache.UpstreamUnavailableError | Extractor.JarBusy) => jar(kind)(e)

    def lines(gav: GroupArtifactVersion)(e: Extractor.LineRangeError | Extractor.GrepError): String = e match
      case e: Extractor.LineRangeError => lineRange(gav)(e)
      case Extractor.GrepError(path, pattern, true) =>
        s"The `grep` pattern is ${pattern.length} characters; at most ${Extractor.maxGrepChars} are taken. Pass a shorter " +
          s"pattern to search '$path'."
      case Extractor.GrepError(path, _, false) =>
        s"The `grep` pattern took over ${Extractor.grepBudget.toSeconds} s to match '$path' in the sources jar for " +
          s"${coordinates(gav)}, so it was stopped. Nested repetition such as `(.*a)*` backtracks without end: pass " +
          "plain text or a simpler regex."

    private def lineRange(gav: GroupArtifactVersion)(e: Extractor.LineRangeError): String =
      val requested = List(e.startLine.map(n => s"startLine=$n"), e.endLine.map(n => s"endLine=$n")).flatten.mkString(" ")
      s"'${e.path}' in the sources jar for ${coordinates(gav)} has ${e.totalLines} lines, so $requested " +
        s"selects none. Pass 1 <= startLine <= endLine (endLine past ${e.totalLines} reads to the end), " +
        "or omit both to read the whole file."

    def search(e: SearchError): String = e.message

    def symbolSource(e: SymbolSource.Lookup.Error): String = e match
      case e: SymbolSource.Unavailable =>
        s"The source index for ${coordinates(e.gav)} is unavailable (${e.reason}). This is temporary: retry " +
          "the same call shortly, or read the file with list_source_files and get_source_file."
      case e: Extractor.JavadocFileNotFound => entry(Jar.Sources)(e)
      case e: (NotFoundError | JarCache.UpstreamCorruptError | JarCache.UpstreamUnavailableError | Extractor.JarBusy) =>
        jar(Jar.Sources)(e)

    def symbolMissing(outcome: SymbolSource.Lookup.NotFound | SymbolSource.Lookup.NoSources): String = outcome match
      case SymbolSource.Lookup.NoSources(gav, SymbolSource.Lookup.Absence.NoJar) =>
        s"No sources jar on Maven Central for ${coordinates(gav)}. Either that version does not exist (use " +
          "get_latest_version to get one that does) or the artifact does not publish a sources jar (try " +
          "list_javadoc_symbols and get_javadoc_symbol for its docs)."
      case SymbolSource.Lookup.NoSources(gav, SymbolSource.Lookup.Absence.NoCode) =>
        s"The sources jar for ${coordinates(gav)} holds no Java, Scala or Kotlin source. Use list_source_files " +
          "to see what it holds."
      case SymbolSource.Lookup.NotFound(_, symbol, _) if symbol.isEmpty =>
        "Pass `symbol`: a fully-qualified name such as \"zio.http.SSLConfig\" or \"zio.http.SSLConfig.fromResource\"."
      case SymbolSource.Lookup.NotFound(gav, symbol, suggestions) =>
        val closest =
          if suggestions.isEmpty then ""
          else s" The closest names it defines: ${suggestions.mkString(", ")}. Pass one of them as `symbol`."
        s"The sources of ${coordinates(gav)} define no `$symbol`.$closest If the symbol belongs to another " +
          "artifact, find it with symbol_to_artifact; to browse this one, use list_source_files."

    // The driver's message (it can hold the SQL) is logged, not returned.
    def artifactSearch(e: Throwable): String =
      "The artifact search index is unavailable right now. Retry later."

  // The info-level "tool call" log now comes from zio-http-mcp's own
  // `MCP tools/call` log (tool name + arguments as structured fields), so we no
  // longer emit one here — just app-side error/defect logging, with the params
  // for debugging context.
  private def logMcp[R, E, A](toolName: String, params: String)(effect: ZIO[R, E, A]): ZIO[R, E, A] =
    effect
      .tapError(e => ZIO.logAnnotate(
        LogAnnotation("tool", toolName),
        LogAnnotation("params", params),
        LogAnnotation("error", e.toString),
      )(ZIO.logWarning("MCP tool error")))
      // A defect is logged once, by zio-http-mcp ("MCP tool defect", with the
      // tool name); its "MCP tools/call" line on the same fiber has the arguments.

  // Tool/operation descriptions — the single source of truth shared by both the
  // MCP tools below and the REST Endpoints in Api.scala.
  object Descriptions:
    val getLatest: String =
      "Resolves the latest published version of a Maven Central artifact (any " +
      "groupId:artifactId — Java, Kotlin, or Scala library). " +
      "Call this first when you only know the artifact but not the version: " +
      "the version it returns feeds into every other tool here that takes a " +
      "concrete version. By default it returns the latest release, sorted by " +
      "Maven version order and skipping pre-releases; set " +
      "`includePreReleases` to true to get the newest version of any kind " +
      "(milestone, RC, beta...), e.g. when a class or method you are looking " +
      "for is missing from the latest release. Set `versionPrefix` (e.g. \"3.9.\") " +
      "for the newest version within a line, such as a patch release of an " +
      "older minor or the newest version of the current major. Works against the live Maven Central catalog — no " +
      "local install, build tool, or repository checkout required."

    val getIndex: String =
      "Fetches the rendered Javadoc/Scaladoc index page for a specific " +
      "Maven Central artifact version, converted to plain text/markdown. " +
      "Useful for orienting yourself in an unfamiliar library: it lists the " +
      "top-level packages, modules, and (for Scaladoc) often a curated " +
      "overview. Use this before drilling into specific symbols. When the " +
      "version publishes no usable javadoc jar, the index lists the Java and " +
      "Scala and Kotlin declarations read from its sources jar instead. " +
      "Works against the live Maven Central catalog — you do not need to " +
      "download the javadoc jar."

    val listJavadocSymbols: String =
      "Enumerates the public API a library documents — classes, " +
      "interfaces, traits, objects, enums, and annotations — for a Maven " +
      "Central artifact version. Each entry includes the fully-qualified " +
      "class name (`fqn`) and a `link` that can be passed to " +
      "get_javadoc_symbol to read the rendered API documentation. " +
      "Use this to answer 'which classes/types does library X have?' or " +
      "'find classes related to <topic>' — it is the fastest way to list " +
      "the API by name without reading code. Prefer this over " +
      "list_source_files whenever you only need class/type names. Pass " +
      "`filter` (e.g. a class name) to get only the matching entries: large " +
      "libraries list thousands of symbols. A listing that would be too big " +
      "is shortened (`complete` is false and `note` says what was left out): " +
      "first without signatures, then to the types only, without their " +
      "members, then to its packages with the names of their types. Then call again with a " +
      "`filter` naming the type you want to see it with its members and " +
      "links, or pass `full: true` for everything. When a version publishes " +
      "no javadoc jar or an empty one, the Java, Scala and Kotlin types are read from " +
      "its sources jar instead (their `link`s start with `source-docs/`), so " +
      "this still works. A `filter` that matches nothing comes with a `note` " +
      "saying so; try another filter. Only if this returns NotFoundError or " +
      "an empty list without a `filter` (e.g. a Kotlin-only library without " +
      "javadoc), fall back to " +
      "list_source_files. Works against the live Maven " +
      "Central catalog with no local install, build, or checkout required."

    val getJavadocSymbol: String =
      "Reads one Javadoc/Scaladoc page from a Maven Central artifact, " +
      "already converted to plain text/markdown so you don't have to parse " +
      "HTML. Pass the `link` value returned by list_javadoc_symbols. " +
      "Navigation and links to external sites are stripped; the links that " +
      "remain point at other pages of the same jar and can be passed back " +
      "as `link` to follow them. A `source-docs/` link gives the type's " +
      "signature, doc comment and public members as read from the sources " +
      "jar, with the source path and line to pass to get_source_file. " +
      "Use this when you need to know what a class, method, or field does " +
      "and what its parameters mean for any library on Maven Central — " +
      "without downloading or unzipping the javadoc jar yourself."

    val listSourceFiles: String =
      "Lists the raw source files (`.java`, `.kt`, and `.scala`) in a Maven " +
      "Central artifact version's `-sources.jar`. Each entry's `link` can be " +
      "passed to get_source_file to read the actual source code, and its " +
      "`sizeBytes` tells you whether to read the whole file or only part of " +
      "it (with get_source_file's `grep` or line range). Use " +
      "this only when you need the implementation — for example, to trace " +
      "behavior or see how something is wired. To read one class or method " +
      "whose name you know, use get_symbol_source instead: it needs no file " +
      "path. To discover which classes " +
      "exist, or to find classes by topic or name, use " +
      "list_javadoc_symbols instead; do not use this tool just to " +
      "enumerate classes. Works against the live Maven Central catalog " +
      "with no local install, build, or checkout required."

    val getSourceFile: String =
      "Reads one source file from a Maven Central library's sources jar " +
      "(the `-sources.jar` artifact). Pass the `link` value returned by " +
      "list_source_files. " +
      "Use this whenever you need the exact source text of a JVM library " +
      "— tracing behavior into a dependency, confirming a public API's " +
      "implementation, finding a definition, or comparing two library " +
      "versions. To read one definition by its name, get_symbol_source finds " +
      "the file and lines for you. Strongly preferred over locating the jar in a local " +
      "build cache and unzipping it: it works for any Maven Central " +
      "artifact, no local checkout or build needed. Large files (list_source_files " +
      "gives each file's `sizeBytes`; over about 20000 bytes) can exceed your " +
      "tool-output limit: pass `grep` to find the lines " +
      "you need (each result line is numbered), then `startLine`/`endLine` " +
      "to read the surrounding code. Without them the whole file is returned."

    val getSymbolSource: String =
      "Reads the source of one definition in a JVM library on Maven Central, by its fully-qualified " +
      "name: a class, trait, object, interface or enum, a nested type, or a member such as a method " +
      "(every overload) or field. Use this when you need a dependency's implementation (a method body, a " +
      "class, a companion object) and know the symbol but not the file it's in: you don't need " +
      "list_source_files or a `link`. Returns each definition's file path (pass it as `link` to " +
      "get_source_file to read around it), its line range, and its numbered lines, from its doc comment " +
      "and annotations to its end. A large definition comes as an outline of its members' signatures " +
      "with their line ranges (ask for a member, or pass `full`). Works for Java, Scala and Kotlin, " +
      "including private definitions. `version` defaults to the latest release. If the symbol isn't " +
      "defined there, the error names the closest definitions; if you don't know the artifact, find it " +
      "with symbol_to_artifact first. Strongly preferred over finding the sources jar in a local build " +
      "cache and unzipping it: it works against the live Maven Central catalog, with no local install, " +
      "build, or checkout required."

    val searchArtifacts: String =
      "Finds Maven coordinates from part of a library name: searches the " +
      "javadocs.dev index of Maven Central artifacts for groupId:artifactId " +
      "values containing every word of the query (case-insensitive). " +
      "Use this when you know part of a library name (e.g. \"jackson\", " +
      "\"zio-http\", \"netty-codec\") and need the exact " +
      "groupId:artifactId coordinates to feed into the other tools. " +
      "Query with name fragments only — versions are not part of the " +
      "match. The same artifactId can be published under several groupIds " +
      "(e.g. jackson-databind: com.fasterxml.jackson.core for 2.x, " +
      "tools.jackson.core for 3.x), so check each candidate with " +
      "get_latest_version. The index only holds artifacts javadocs.dev has " +
      "already read, so an empty result doesn't mean the artifact doesn't " +
      "exist: if you know the exact coordinates, check them with " +
      "get_latest_version. To find the library that contains a class, use " +
      "symbol_to_artifact instead."

    val symbolToArtifact: String =
      "Finds which Maven artifact contains a given Java/Kotlin/Scala class: " +
      "resolves a class name, nested type (e.g. Outer.Builder), " +
      "fully-qualified type, or package name to the Maven Central artifacts " +
      "(groupId, artifactId) that publish it. Matching ignores case and " +
      "returns every artifact with a symbol whose name contains the query " +
      "(queries under 3 characters must match a name exactly). If none " +
      "does, a simple name is matched by close spelling, so a typo still " +
      "finds the class. A query that is part of a groupId:artifactId " +
      "returns those artifacts instead. The index covers artifacts " +
      "javadocs.dev has already read; when it has no match, the result " +
      "comes from an AI guess checked against the live Maven Central " +
      "catalog, and those artifacts are indexed for next time. Several " +
      "artifacts can contain the same simple name (e.g. a Java and a Scala " +
      "library): check each result rather than assuming the first. " +
      "Use this when you have a symbol from a stack trace, an import " +
      "line, or an error message and you need to know which library to " +
      "look in. From there, read a definition's source with get_symbol_source " +
      "(it takes the fully-qualified name), or its docs with list_javadoc_symbols " +
      "and get_javadoc_symbol."

  val getLatestTool = McpTool("get_latest_version")
    .description(Descriptions.getLatest)
    .annotations(title = Some("Get latest version"), readOnly = True, destructive = False, idempotent = True, openWorld = True)
    .handle: (input: LatestVersionQuery) =>
      logMcp("get_latest_version", input.toString):
        MavenCache.latestInLine(input.groupArtifact, input.includePreReleases.getOrElse(false), input.versionPrefix.getOrElse(""))
      .mapError(ErrorMessages.latestInLine)

  val getIndexTool = McpTool("get_javadoc_index")
    .description(Descriptions.getIndex)
    .annotations(title = Some("Get javadoc index page"), readOnly = True, destructive = False, idempotent = True, openWorld = True)
    .handle: (input: ArtifactVersionQuery) =>
      logMcp("get_javadoc_index", input.gav.toString):
        ZIO.scoped:
          SymbolSearch.indexJavadocContents(input.gav) *> ApiDocs.index(input.gav)
      .mapError(ErrorMessages.entry(ErrorMessages.Jar.Javadoc))

  val listJavadocSymbolsTool = McpTool("list_javadoc_symbols")
    .description(Descriptions.listJavadocSymbols)
    .annotations(title = Some("List documented API symbols"), readOnly = True, destructive = False, idempotent = True, openWorld = True)
    .handle: (input: JavadocSymbolsQuery) =>
      logMcp("list_javadoc_symbols", input.toString):
        ZIO.scoped:
          SymbolSearch.indexJavadocContents(input.gav) *>
            ApiDocs.contents(input.gav).map(Extractor.listing(_, input.filter, input.full.getOrElse(false)))
      .mapError(ErrorMessages.jar(ErrorMessages.Jar.Javadoc))

  val getJavadocSymbolTool = McpTool("get_javadoc_symbol")
    .description(Descriptions.getJavadocSymbol)
    .annotations(title = Some("Read javadoc page"), readOnly = True, destructive = False, idempotent = True, openWorld = True)
    .handle: (input: JavadocSymbol) =>
      val groupArtifactVersion = GroupArtifactVersion(input.groupId, input.artifactId, input.version)
      logMcp("get_javadoc_symbol", input.toString):
        ZIO.scoped:
          ApiDocs.page(groupArtifactVersion, input.link)
      .mapError(ErrorMessages.entry(ErrorMessages.Jar.Javadoc))

  val listSourceFilesTool = McpTool("list_source_files")
    .description(Descriptions.listSourceFiles)
    .annotations(title = Some("List source files"), readOnly = True, destructive = False, idempotent = True, openWorld = True)
    .handle: (input: ArtifactVersionQuery) =>
      logMcp("list_source_files", input.gav.toString):
        ZIO.scoped:
          Extractor.sourceContents(input.gav)
      .mapError(ErrorMessages.jar(ErrorMessages.Jar.Sources))

  val getSourceFileTool = McpTool("get_source_file")
    .description(Descriptions.getSourceFile)
    .annotations(title = Some("Read source file"), readOnly = True, destructive = False, idempotent = True, openWorld = True)
    .handle: (input: SourceFileQuery) =>
      logMcp("get_source_file", input.toString):
        sourceFile(input)

  /** The source file, narrowed as `query` asks; shared with the REST API. */
  def sourceFile(query: SourceFileQuery): ZIO[Extractor.SourcesCache & zio.http.Client & MavenCentralRepo, String, String] =
    ZIO.scoped(Extractor.sourceFileContents(query.gav, query.link))
      .mapError(ErrorMessages.entry(ErrorMessages.Jar.Sources))
      .flatMap: text =>
        // Matching may take `Extractor.grepBudget`: off the ZIO compute threads.
        ZIO.succeedBlocking(Extractor.selectLines(query.link, text, query.startLine, query.endLine, query.grep))
          .flatMap(ZIO.fromEither(_))
          .mapError(ErrorMessages.lines(query.gav))

  val getSymbolSourceTool = McpTool("get_symbol_source")
    .description(Descriptions.getSymbolSource)
    .annotations(title = Some("Read a definition's source"), readOnly = True, destructive = False, idempotent = True, openWorld = True)
    .handle: (input: SymbolSourceQuery) =>
      logMcp("get_symbol_source", input.toString):
        symbolSource(input)

  /** The definition's source, as text for an agent; shared with the REST API. */
  def symbolSource(query: SymbolSourceQuery): ZIO[SymbolSource.Env & MavenCache, String, String] =
    for
      // Clients such as MCP Inspector send "" for an optional field left blank.
      version <- ZIO.fromOption(query.version.filterNot(_.toString.isBlank)).orElse(
                   MavenCache.latest(GroupArtifact(query.groupId, query.artifactId)).mapError(ErrorMessages.latest)
                 )
      gav      = GroupArtifactVersion(query.groupId, query.artifactId, version)
      outcome <- SymbolSource.Lookup.run(gav, query.symbol).mapError(ErrorMessages.symbolSource)
      text    <- outcome match
                   case found: SymbolSource.Lookup.Found =>
                     ZIO.succeed(SymbolSource.render(s"${gav.groupId}:${gav.artifactId}:${gav.version}", found, query.full.getOrElse(false)))
                   case other: (SymbolSource.Lookup.NotFound | SymbolSource.Lookup.NoSources) =>
                     ZIO.fail(ErrorMessages.symbolMissing(other))
    yield text

  val searchArtifactsTool = McpTool("search_artifacts")
    .description(Descriptions.searchArtifacts)
    .annotations(title = Some("Search artifacts by name"), readOnly = True, destructive = False, idempotent = True, openWorld = True)
    .handle: (input: Symbol) =>
      logMcp("search_artifacts", input.query):
        SymbolSearch.searchGroupArtifacts(input.query)
      .mapError(ErrorMessages.artifactSearch)

  val symbolToArtifactTool = McpTool("symbol_to_artifact")
    .description(Descriptions.symbolToArtifact)
    .annotations(title = Some("Find artifact for a class"), readOnly = True, destructive = False, idempotent = False, openWorld = True)
    .handle: (input: Symbol) =>
      logMcp("symbol_to_artifact", input.query):
        // todo: rate limit
        SymbolSearch.search(input.query)
      .mapError(ErrorMessages.search)

  // Handshake identity (initialize / server/discover `serverInfo`), shared with
  // the MCP Server Card at /.well-known/mcp/server-card.json.
  object Identity:
    val title: String = "JavaDoc Central"
    val description: String =
      "Browse and read Javadoc/Scaladoc and source for any Maven Central artifact (Java, Kotlin, Scala): " +
        "resolve versions, list and read rendered API docs, and read library source — all against the live " +
        "Maven Central catalog, no local build or checkout required."
    val websiteUrl: String = "https://www.javadocs.dev"
    val icon: Icon = Icon("https://www.javadocs.dev/favicon.png", Some("image/png"), List("192x192"))

  val serverInfo: Implementation = Implementation(
    name = "javadocs.dev",
    version = "0.0.2",
    title = Some(Identity.title),
    icons = List(Identity.icon),
    websiteUrl = Some(Identity.websiteUrl),
    description = Some(Identity.description),
  )

  val instructions: String =
    "Use these tools to read the API docs and source of any Java, Kotlin or Scala library on Maven Central, " +
      "instead of unzipping jars from a local build cache. " +
      "1. Find coordinates: search_artifacts takes part of a library name, symbol_to_artifact a class or package name. " +
      "2. Get a version: get_latest_version (releases only unless includePreReleases is true). " +
      "3. Read docs: list_javadoc_symbols (pass `filter` with a type name for big libraries), then get_javadoc_symbol " +
      "with a returned `link`; get_javadoc_index gives an overview. " +
      "4. Read source: get_symbol_source takes a fully-qualified name (no file path needed); otherwise " +
      "list_source_files, then get_source_file, using `grep` or startLine/endLine for large files. " +
      "Pass `link` values exactly as a list tool returned them, for the same version. " +
      "Error messages say what to try next; one that says Maven Central or javadocs.dev is unavailable or busy is " +
      "temporary, so retry the same call."

  val mcpServer = McpServer(serverInfo.name, serverInfo.version)
    .serverInfo(ServerInfoSource(_ => ZIO.succeed(serverInfo)))
    .instructions(instructions)
    .tool(getLatestTool)
    .tool(getIndexTool)
    .tool(listJavadocSymbolsTool)
    .tool(getJavadocSymbolTool)
    .tool(getSourceFileTool)
    .tool(listSourceFilesTool)
    .tool(getSymbolSourceTool)
    .tool(searchArtifactsTool)
    .tool(symbolToArtifactTool)
