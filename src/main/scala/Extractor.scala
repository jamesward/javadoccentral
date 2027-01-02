import com.jamesward.zio_mavencentral.MavenCentral
import com.jamesward.zio_mavencentral.MavenCentral.*
import com.jamesward.zio_mavencentral.JarCache
import dev.kreuzberg.htmltomarkdown.HtmlToMarkdown
import nl.vroste.rezilience.Bulkhead
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import scala.jdk.CollectionConverters.*
import zio.cache.Cache
import zio.http.Client
import zio.prelude.data.Optional.AllValuesAreNullable
import zio.{Chunk, Duration, IO, LogAnnotation, UIO, ZEnvironment, ZIO, duration2DurationOps, durationInt}
import zio.schema.{Schema, derived}
import zio.schema.annotation.description
import zio.stream.ZStream

import MavenCentral.MavenCentralRepo

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.LongAdder

/**
 * Javadoc/sources reading on top of `zio-mavencentral`'s [[JarCache]].
 *
 * The actual download/cache/random-access machinery lives in the library;
 * this file is the *content* layer — symbol-search index parsing, javadoc
 * vs. scaladoc vs. kotlindoc format detection, HTML → markdown for the
 * MCP path, etc. None of it cares about on-disk extraction anymore;
 * callers receive a `JarCache.JarHandle` and read entries directly.
 */
object Extractor:

  /** Too many jar fetches are in progress, or this one is still running:
   *  javadocs.dev is busy, not Maven Central (see [[boundedGet]]). Retryable. */
  case class JarBusy(gav: GroupArtifactVersion, reason: String)

  type JarError = JarCache.GetError | JarBusy

  case class JavadocFileNotFound(groupArtifactVersion: GroupArtifactVersion, path: String)

  case class JavadocContentError(groupArtifactVersion: GroupArtifactVersion, path: String)

  /** A jar that holds nothing but its manifest, so no entry can be read from it. Current
   *  Kotlin Multiplatform releases (kotlinx-coroutines, okio, splitties) publish such a
   *  javadoc jar, because Maven Central requires one, and host their API docs elsewhere. */
  case class EmptyJar(groupArtifactVersion: GroupArtifactVersion)

  /** Re-exported here for backward compatibility; lives in the library. */
  type LatestNotFound = MavenCentral.LatestNotFound
  val LatestNotFound = MavenCentral.LatestNotFound
  type LatestUnavailable = MavenCentral.LatestUnavailable
  val LatestUnavailable = MavenCentral.LatestUnavailable

  /** Why the latest version of an artifact couldn't be resolved. */
  type LatestError = GroupIdOrArtifactIdNotFoundError | LatestNotFound | LatestUnavailable

  @description("One documented entry (class, object, method, package, or resource) from a library's Javadoc/Scaladoc jar.")
  case class Content(
    @description("Path/link of this entry within the javadoc jar. Pass it as `link` to get_javadoc_symbol to read the rendered page.")
    link: String,
    @description("True if the entry links to an external site rather than a page inside this jar.")
    external: Boolean,
    @description("Fully-qualified name of the documented symbol.")
    fqn: String,
    @description("The symbol's declared type/signature when the doc format provides one; may be empty.")
    `type`: String,
    @description("The kind of symbol, e.g. \"class\", \"object\", \"def\"; may be empty.")
    kind: String,
    @description("Extra doc-format-specific metadata; may be empty.")
    extra: String,
  ) derives Schema

  @description("One file in a library's sources jar.")
  case class SourceFile(
    @description("Path of the file within the sources jar. Pass it as `link` to get_source_file to read it.")
    link: String,
    @description("Uncompressed size in bytes, if the jar records it. Files over about 20000 bytes may exceed your " +
      "tool-output limit: read them with get_source_file's `grep` or `startLine`/`endLine`.")
    sizeBytes: Option[Long],
  ) derives Schema

  /** Caches `GroupArtifact -> latest Version` lookups so a single resolution
   *  is shared by concurrent callers and reused across requests for an hour. */
  case class LatestCache(cache: Cache[GroupArtifact, LatestError, Version])

  /**
   * Wrapper around `JarCache` for javadoc jars. Exists so the ZIO
   * environment can distinguish javadoc vs. sources caches by type
   * (otherwise both would be `JarCache` and `ZIO.service[JarCache]`
   * would be ambiguous).
   */
  /** Remembers, in Postgres, versions repo1 says have no jar of this classifier (see [[MavenCache.isMissingJar]]). */
  final case class MissingJars(cache: MavenCache, classifier: String)

  final class JavadocCache(val cache: JarCache, val misses: Bulkhead, val missWait: Duration = Extractor.missWait, val missing: Option[MissingJars] = None):
    /** Requests answered [[JarBusy]], for the `cache stats` log line. */
    val busy: LongAdder = LongAdder()
    def get(gav: GroupArtifactVersion): ZIO[Client & MavenCentralRepo, JarError, JarCache.JarHandle] =
      boundedGet(cache, misses, missWait, busy, missing, gav)

  final class SourcesCache(val cache: JarCache, val misses: Bulkhead, val missWait: Duration = Extractor.missWait, val missing: Option[MissingJars] = None):
    /** Requests answered [[JarBusy]], for the `cache stats` log line. */
    val busy: LongAdder = LongAdder()
    def get(gav: GroupArtifactVersion): ZIO[Client & MavenCentralRepo, JarError, JarCache.JarHandle] =
      boundedGet(cache, misses, missWait, busy, missing, gav)

  /**
   * How long a request waits for a cache-miss fetch before it answers a
   * retryable 503. Well under Heroku's 30 s router timeout, leaving time to
   * read the entry and render the page once the jar is there.
   */
  val missWait: Duration = 20.seconds

  /**
   * Cache hits go straight through. Misses (download + open) run in a
   * rezilience [[Bulkhead]]: a crawler walking every version of an artifact
   * otherwise starts hundreds of downloads at once, each leaving an open
   * `ZipFile` in heap, and the dyno runs out of memory. When the bulkhead
   * and its queue are full the request fails with [[JarBusy]], which the
   * routes turn into a 503 with `Retry-After` that says javadocs.dev is busy
   * (not that Maven Central is down: incident #271 was a crawler burst that
   * filled the bulkhead, and the old wording sent operators looking upstream).
   * Each busy answer is logged and counted. The `contains` check races with
   * concurrent fetches, which is harmless: `JarCache.get` still dedupes.
   *
   * The fetch runs on a daemon fiber and the request waits at most
   * `missWait` for it. Before, a miss that took longer than Heroku's 30 s
   * router timeout (a ~20 MB `vaadin-platform-javadoc` jar behind a full
   * bulkhead, incident javadocs-29916434) was an H12, and the fetch was tied
   * to the request that started it, so a retry could start over. Now the
   * request gets a fast 503 + `Retry-After` ([[JarBusy]]) while the fetch
   * finishes, and the retry is a cache hit.
   */
  private def boundedGet(cache: JarCache, misses: Bulkhead, missWait: Duration, busy: LongAdder, missing: Option[MissingJars], gav: GroupArtifactVersion): ZIO[Client & MavenCentralRepo, JarError, JarCache.JarHandle] =
    cache.contains(gav).flatMap:
      case true  => cache.get(gav)
      case false =>
        // A version repo1 recently said has no such jar is answered without asking again.
        knownMissing(missing, gav).flatMap:
          case true  => ZIO.fail(NotFoundError(gav.groupId, gav.artifactId, gav.version))
          case false =>
            awaitMiss(cache, misses, missWait, gav)
              .tapError(logBusy(busy))
              .tapError:
                case _: NotFoundError => recordMissing(missing, gav)
                case _                => ZIO.unit

  private def knownMissing(missing: Option[MissingJars], gav: GroupArtifactVersion): UIO[Boolean] =
    missing.fold(ZIO.succeed(false))(m => MavenCache.isMissingJar(m.classifier, gav).provideEnvironment(ZEnvironment(m.cache)))

  private def recordMissing(missing: Option[MissingJars], gav: GroupArtifactVersion): UIO[Unit] =
    ZIO.foreachDiscard(missing)(m => MavenCache.recordMissingJar(m.classifier, gav).provideEnvironment(ZEnvironment(m.cache)))

  private def awaitMiss(cache: JarCache, misses: Bulkhead, missWait: Duration, gav: GroupArtifactVersion): ZIO[Client & MavenCentralRepo, JarError, JarCache.JarHandle] =
    AppLogging.logDefect("Jar fetch failed", LogAnnotation("gav", gav.toString))(misses(cache.get(gav)))
      .mapError(_.fold(JarBusy(gav, "too many jar fetches in progress"), identity))
      .forkDaemon
      .flatMap: fetch =>
        // Interrupting `join` (timeout or a dropped request) leaves the daemon running.
        fetch.join.timeoutFail(JarBusy(gav, s"jar fetch still in progress after ${missWait.render}"))(missWait)

  /** One line per busy answer; the guard's annotations add `client_ip`. */
  private def logBusy(busy: LongAdder)(error: JarError): ZIO[Any, Nothing, Unit] =
    error match
      case JarBusy(gav, reason) =>
        ZIO.succeed(busy.increment()) *>
          ZIO.logAnnotate(LogAnnotation("gav", gav.toString), LogAnnotation("reason", reason))(ZIO.logInfo("Jar fetch busy"))
      case _ => ZIO.unit

  /** Re-exported library helper. Kept as a method here so existing call
   *  sites (`Extractor.latest`) compile unchanged. */
  def latest(groupArtifact: GroupArtifact, includePreReleases: Boolean = false): ZIO[MavenCentralRepo, LatestError, Version] =
    MavenCentral.latestOrFail(groupArtifact, includePreReleases)

  /** Strip an `#anchor` fragment so it doesn't disturb jar-entry lookup. */
  private def normalizePath(path: String): String =
    path.takeWhile(_ != '#')

  /** Whether the jar holds no files besides `META-INF/` (see [[EmptyJar]]). */
  def isEmptyJar(handle: JarCache.JarHandle): UIO[Boolean] =
    handle.filterEntryNames(name => !name.startsWith("META-INF/") && !name.endsWith("/")).map(_.isEmpty)

  /** Read a single jar entry as a UTF-8 string, mapping a missing entry
   *  to [[JavadocFileNotFound]], or to [[EmptyJar]] when the jar has no entries at all
   *  (so the error can say that no `link` will work, rather than "pass a valid link"). */
  private def readEntryString(
    handle: JarCache.JarHandle,
    gav: GroupArtifactVersion,
    path: String,
  ): IO[JavadocFileNotFound | EmptyJar | JarCache.UpstreamCorruptError, String] =
    readEntryText(handle, normalizePath(path), maxEntryBytes).catchAll:
      case tooBig: JarCache.UpstreamCorruptError => ZIO.fail(tooBig)
      case _: JarCache.JarEntryNotFound =>
        isEmptyJar(handle).flatMap: empty =>
          if empty then ZIO.fail(EmptyJar(gav)) else ZIO.fail(JavadocFileNotFound(gav, path))

  /**
   * The most bytes of one jar entry read into memory: a page to convert, a source file. A
   * jar is the publisher's, and so is the size its central directory gives an entry:
   * `ZipFile` inflates past that size, and zio-mavencentral's `readEntry` appends the rest,
   * so a 100 KB entry claiming 100 bytes read as 100 MB. On one dyno that exits on
   * `OutOfMemoryError`, an unbounded read was a restart on demand. [[readEntryBytes]]
   * counts the bytes it inflates and stops past the limit.
   */
  val maxEntryBytes: Int = 16 * 1024 * 1024

  /** Symbol listings (`searchData.js`, `pages.json`, `element-list`) of big libraries are bigger than a page. */
  val maxIndexBytes: Int = 32 * 1024 * 1024

  private def tooBig(handle: JarCache.JarHandle, path: String, max: Int): JarCache.UpstreamCorruptError =
    JarCache.UpstreamCorruptError(handle.gav, handle.sizeBytes, s"its entry '$path' is over ${max / 1024} KB uncompressed")

  /**
   * One entry's bytes, at most `max` of them: an entry that claims more fails at once, and one
   * that inflates to more (whatever it claims) fails when its `max + 1`-th byte is read, so at
   * most about `max` bytes are ever in memory. Too big is [[JarCache.UpstreamCorruptError]]:
   * the jar can't be served as published, like a jar that isn't a zip.
   */
  def readEntryBytes(handle: JarCache.JarHandle, path: String, max: Int): IO[JarCache.JarEntryNotFound | JarCache.UpstreamCorruptError, Chunk[Byte]] =
    handle.entrySize(path).flatMap:
      case Some(size) if size > max => ZIO.fail(tooBig(handle, path, max))
      case _ =>
        handle.entryStream(path, streamChunk).take(max.toLong + 1).runCollect
          .filterOrFail(_.size <= max)(tooBig(handle, path, max))

  /** [[readEntryBytes]] as UTF-8 text. */
  def readEntryText(handle: JarCache.JarHandle, path: String, max: Int): IO[JarCache.JarEntryNotFound | JarCache.UpstreamCorruptError, String] =
    readEntryBytes(handle, path, max).map(bytes => String(bytes.toArray, java.nio.charset.StandardCharsets.UTF_8))

  def parseScaladoc(contents: String): Either[String, Set[Content]] =
    import zio.json.*

    case class ScaladocEntry(l: String, e: Boolean, i: String, n: String, t: String, d: String, k: String, x: String) derives JsonDecoder
    contents.fromJson[Set[ScaladocEntry]].map(_.map(e => Content(e.l, e.e, s"${e.d}.${e.n}", e.t, e.k, e.x)))

  def parseKotlindoc(contents: String): Either[String, Set[Content]] =
    import zio.json.*

    case class KotlindocEntry(name: String, description: String, location: String) derives JsonDecoder
    contents.fromJson[Set[KotlindocEntry]].map(_.map(e => Content(e.location, false, e.description, e.name.trim, "", "")))

  /** Last-resort symbol set: every `.html` entry name in the jar. */
  def bruteForce(handle: JarCache.JarHandle): ZIO[Any, Nothing, Set[Content]] =
    handle.filterEntryNames(_.endsWith(".html")).map { names =>
      names.map { name =>
        val fileName = name.substring(name.lastIndexOf('/') + 1)
        Content(name, false, fileName.stripSuffix(".html"), "", "", "")
      }
    }

  case class JavadocFormatFailure()

  // todo: handle older versions of scaladoc
  def javadocScalaFormat(gav: GroupArtifactVersion, handle: JarCache.JarHandle):
      ZIO[Any, JavadocFormatFailure, Set[Content]] =
    readEntryText(handle, "scripts/searchData.js", maxIndexBytes)
      .mapError(_ => JavadocFormatFailure())
      .flatMap: raw =>
        val contents = raw.stripPrefix("pages = ").stripSuffix(";")
        ZIO.fromEither(parseScaladoc(contents)).orElseFail(JavadocFormatFailure())

  // todo: handle older versions of dokka
  def javadocKotlinFormat(gav: GroupArtifactVersion, handle: JarCache.JarHandle):
      ZIO[Any, JavadocFormatFailure, Set[Content]] =
    readEntryText(handle, "scripts/pages.json", maxIndexBytes)
      .mapError(_ => JavadocFormatFailure())
      .flatMap: contents =>
        ZIO.fromEither(parseKotlindoc(contents)).orElseFail(JavadocFormatFailure())

  private val dokkaLocation = "$dokka.location:"
  private val pointingToDeclaration = "/PointingToDeclaration/"
  /** Dokka writes a unit separator between a location's DRI and its page path. */
  private val dokkaPathSeparator = '\u001f'

  /** `text` split at the first `/` (the rest is empty if there is none). No `split`: see
   *  [[filterContents]] on AllValuesAreNullable. */
  private def splitSlash(text: String): (String, String) =
    val i = text.indexOf('/')
    if i < 0 then (text, "") else (text.substring(0, i), text.substring(i + 1))

  /** A location's DRI (up to and including its `PointingToDeclaration` target) and page
   *  path, or `None` for any other target (a parameter, a generic parameter). */
  private def dokkaDriAndPath(location: String): Option[(String, String)] =
    val sep = location.indexOf(dokkaPathSeparator)
    if sep >= 0 then
      val dri = location.substring(0, sep)
      Option.when(dri.endsWith(pointingToDeclaration))((dri.stripSuffix(pointingToDeclaration), location.substring(sep + 1)))
    else
      val at = location.indexOf(pointingToDeclaration)
      Option.when(at >= 0)((location.substring(0, at), location.substring(at + pointingToDeclaration.length)))

  /**
   * The symbols in a dokka `package-list` (the GFM / Jekyll markdown formats, e.g. okio-jvm
   * 3.0.0–3.16.0). Each `$dokka.location:` line maps a declaration's DRI to its page:
   * `<package>/<Class.Nested>/<callable>/<params>/PointingToDeclaration/` `\u001f` `<path>`,
   * with the path relative to the jar root. Classes (no callable) and top-level declarations
   * (no class) become symbols, as in the Java format; members, packages and parameter
   * targets are skipped. Overloads share a page, so they collapse into one symbol.
   */
  def parseDokkaPackageList(contents: String): Set[Content] =
    contents.linesIterator.filter(_.startsWith(dokkaLocation)).flatMap: line =>
      dokkaDriAndPath(line.substring(dokkaLocation.length)).flatMap: (dri, path) =>
        val (pkg, afterPkg)     = splitSlash(dri)
        val (classes, afterCls) = splitSlash(afterPkg)
        val (callable, _)       = splitSlash(afterCls)
        val name =
          if !classes.isEmpty && callable.isEmpty then Some(classes)
          else if classes.isEmpty && !callable.isEmpty then Some(callable)
          else None
        name.map(n => Content(path, false, if pkg.isEmpty then n else s"$pkg.$n", "", "", ""))
    .toSet

  /** Dokka's markdown output: a `package-list` per module directory (`okio/package-list`),
   *  or at the root for a single-module build. A plain javadoc `package-list` has no
   *  `$dokka.location:` lines, so it yields nothing here and falls through to [[Format.Javadoc]]. */
  def javadocDokkaFormat(gav: GroupArtifactVersion, handle: JarCache.JarHandle):
      ZIO[Any, JavadocFormatFailure, Set[Content]] =
    handle.filterEntryNames(name => name == "package-list" || name.endsWith("/package-list"))
      .flatMap(lists => ZIO.foreach(lists.toList)(name => readEntryText(handle, name, maxIndexBytes).orElseSucceed("")))
      .map(_.toSet.flatMap(parseDokkaPackageList))
      .filterOrFail(_.nonEmpty)(JavadocFormatFailure())

  // could be better based on index-all.html
  //
  // Modern javadocs (Java 9+) ship an `element-list` (module-aware). Older,
  // frames-based javadocs (Java 8 and earlier — e.g. jackson-databind, still
  // built with an old doclet) instead ship a `package-list` with the exact
  // same one-package-per-line format (minus `module:` prefixes). Read whichever
  // exists so old javadocs get real FQNs instead of falling through to
  // `bruteForce` (which only knows the simple class name).
  def javadocJavaFormat(gav: GroupArtifactVersion, handle: JarCache.JarHandle):
      ZIO[Any, JavadocFormatFailure, Set[Content]] =
    readEntryText(handle, "element-list", maxIndexBytes)
      .orElse(readEntryText(handle, "package-list", maxIndexBytes))
      .mapError(_ => JavadocFormatFailure())
      .flatMap: raw =>
        val lines = raw.linesIterator.toVector
        // Modular javadocs prefix package lists with "module:<modName>".
        val moduleDirs = lines.collect:
          case line if line.startsWith("module:") => line.stripPrefix("module:")
        val packages = lines.filterNot(_.startsWith("module:")).filter(_.nonEmpty)

        handle.entryNames.map: allEntries =>
          // The `.html` pages by directory, grouped once: a publisher picks both the number of
          // entries and of `element-list` lines, so scanning every entry per package was
          // packages × entries work (2.5e9 comparisons for 50k of each) on every listing.
          val pagesByDir: Map[String, Iterable[String]] =
            allEntries.iterator
              .filter(name => name.endsWith(".html") && !name.contains("class-use"))
              .toSeq
              .groupBy(name => name.substring(0, name.lastIndexOf('/') + 1))
          def entriesUnderPkg(prefix: String, pkg: String): Set[Content] =
            // Jar entries directly in `<prefix><pkg-as-path>/` that are .html and aren't
            // package-* / class-use noise.
            val pkgPath = if prefix.isEmpty then pkg.replace('.', '/') + "/"
                          else prefix + "/" + pkg.replace('.', '/') + "/"
            pagesByDir.getOrElse(pkgPath, Nil).iterator.collect {
              case name if !name.substring(pkgPath.length).startsWith("package-") =>
                val fqn = name.stripSuffix(".html").replace('/', '.').stripPrefix(prefix.replace('/', '.'))
                  .stripPrefix(".")
                Content(name, false, fqn, "", "", "")
            }.toSet

          packages.flatMap: pkg =>
            val fromRoot = entriesUnderPkg("", pkg)
            if fromRoot.nonEmpty then fromRoot
            else moduleDirs.flatMap(mod => entriesUnderPkg(mod, pkg)).toSet
          .toSet

  /** A doc jar's symbol-listing format. */
  enum Format derives CanEqual:
    case Scaladoc, Kotlindoc, Dokka, Javadoc

  /**
   * Reading a doc jar's symbols (`javadocContents`), as a [[StateMachine]]: each format is
   * tried in turn, and a jar in none of them falls back to listing its `.html` pages.
   * {{{
   * Jar ──▶ Detecting(Scaladoc, Kotlindoc, Dokka, Javadoc) ──▶ Parsed
   *   ├──▶ Detecting(remaining formats)
   *   └──▶ Listing ──every .html page──▶ Parsed
   * }}}
   * A format that doesn't match is an error edge to the next one, so the machine can't fail.
   */
  object Detection:
    /** A doc jar to read: the machine's input. */
    case class Jar(gav: GroupArtifactVersion, handle: JarCache.JarHandle)
    /** The formats not tried yet, in order: never empty (the last miss goes to [[Listing]]). */
    private case class Detecting(gav: GroupArtifactVersion, handle: JarCache.JarHandle, formats: ::[Format])
    /** No format matched: list the jar's pages instead. */
    private case class Listing(handle: JarCache.JarHandle)
    case class Parsed private[Detection] (contents: Set[Content])

    /** Every format still to try: the only way to make a `Detecting`. */
    private def start(jar: Jar): Detecting =
      Detecting(jar.gav, jar.handle, ::(Format.Scaladoc, List(Format.Kotlindoc, Format.Dokka, Format.Javadoc)))

    private def detect(detecting: Detecting): ZIO[Any, Nothing, Detecting | Listing | Parsed] =
      parse(detecting.formats.head, detecting.gav, detecting.handle).map(Parsed(_)).catchAll: _ =>
        ZIO.succeed:
          detecting.formats.tail match
            case next :: rest => detecting.copy(formats = ::(next, rest))
            case Nil          => Listing(detecting.handle)

    private def list(listing: Listing): ZIO[Any, Nothing, Parsed] =
      bruteForce(listing.handle).map(Parsed(_))

    private def parse(format: Format, gav: GroupArtifactVersion, handle: JarCache.JarHandle): ZIO[Any, JavadocFormatFailure, Set[Content]] =
      format match
        case Format.Scaladoc  => javadocScalaFormat(gav, handle)
        case Format.Kotlindoc => javadocKotlinFormat(gav, handle)
        case Format.Dokka     => javadocDokkaFormat(gav, handle)
        case Format.Javadoc   => javadocJavaFormat(gav, handle)

    val machine: StateMachine[Any, Nothing, Jar, Parsed] =
      StateMachine.step(detect).loop[Detecting, Listing | Parsed]
        .contramap(start)
        .on[Listing, Parsed](StateMachine.step(list))
        .named("javadoc-format")

  def javadocContents(groupArtifactVersion: GroupArtifactVersion):
      ZIO[JavadocCache & Client & MavenCentralRepo, JarError, Set[Content]] =
    javadocJar(groupArtifactVersion).flatMap(readSymbols(groupArtifactVersion, _))

  private def readSymbols(groupArtifactVersion: GroupArtifactVersion, handle: JarCache.JarHandle): ZIO[Any, Nothing, Set[Content]] =
    Detection.machine.run(Detection.Jar(groupArtifactVersion, handle)).mapBoth(_.error, _.contents)

  /**
   * Narrows a symbol listing to entries whose fully-qualified name contains every
   * whitespace-separated term of `nameFilter` (case-insensitive). A large library
   * lists hundreds of classes (jackson-databind: ~700), which is most of an agent's
   * context budget when it only wants one type; no filter (or a blank one) keeps all.
   */
  private val term = "\\S+".r

  def filterContents(contents: Set[Content], nameFilter: Option[String]): Set[Content] =
    val terms = filterTerms(nameFilter)
    if terms.isEmpty then contents
    else contents.filter(content => matchesAll(content.fqn, terms))

  private def filterTerms(nameFilter: Option[String]): List[String] = nameFilter match
    // An iterator of matches, not `split(...).toList`: this file imports zio-prelude's
    // AllValuesAreNullable, under which an Array silently converts to a one-element
    // Optional, so `array.toList` became List(array) and nothing ever matched.
    case Some(text) => term.findAllIn(text.toLowerCase).toList
    case None       => Nil

  private def matchesAll(fqn: String, terms: List[String]): Boolean =
    val lower = fqn.toLowerCase.nn
    terms.forall(term => lower.contains(term))

  private def matchesAny(fqn: String, terms: List[String]): Boolean =
    val lower = fqn.toLowerCase.nn
    terms.exists(term => lower.contains(term))

  @description("A library's documented symbols, possibly shortened to stay small: see `complete` and `note`.")
  case class SymbolListing(
    @description("The listed symbols, sorted by fully-qualified name. When the listing is shortened, these are " +
      "only the types, or one entry per package (kind \"package\") whose `type` names its types or counts them.")
    symbols: List[Content],
    @description("True when every matching symbol is listed in full. False when the listing was shortened: " +
      "`note` says what was left out and how to get it.")
    complete: Boolean,
    @description("What was left out and how to get it (a narrower `filter`, `full: true`, or get_symbol_source), " +
      "and why a `filter` matched nothing or what it matched instead; absent when the listing is complete and " +
      "the filter matched as given.")
    note: Option[String],
  ) derives Schema

  /** Unless `full`, a listing stays under about this many characters, like a `get_symbol_source`
   *  answer ([[SymbolSource.maxChars]]): agents' tool output limits are around 30,000. */
  val maxListingChars: Int = 20000

  // Kinds of members (Scaladoc, Dokka, and the sources fallback's `SourceDocs.Kind`); any other kind,
  // including the empty kind of a javadoc jar's class list, is a type.
  private val memberKinds: Set[String] =
    Set("def", "fun", "val", "var", "given", "method", "constructor", "field", "enumconstant", "static")

  private def isMember(content: Content): Boolean = memberKinds.contains(content.kind)

  private val contentJson = zio.schema.codec.JsonCodec.jsonEncoder(summon[Schema[Content]])

  private def chars(contents: List[Content]): Int =
    contents.foldLeft(2)((n, c) => n + contentJson.encodeJson(c, None).length + 1)

  // Name segments as an iterator of matches, not `split(...).toList`: see `filterContents` on
  // AllValuesAreNullable.
  private val segment = "[^.]+".r

  /** The package of a type: its leading lower-case segments (`kyo.HttpClient.Config` is in `kyo`). */
  def packageOf(fqn: String): String =
    val segments = segment.findAllIn(fqn).toList
    val pkg      = segments.takeWhile(s => s.headOption.exists(_.isLower))
    (if pkg.size == segments.size then segments.dropRight(1) else pkg).mkString(".")

  private def packageEntry(pkg: String, detail: String) = Content("", false, pkg, detail, "package", "")

  /**
   * The symbols `filter` matches, as a listing that stays under [[maxListingChars]] unless `full`.
   * A big library (zio-http lists 5,280 symbols, about 1.1 MB; kyo-http 768, 163 KB) overflowed
   * agents' tool output, and an agent that got a file to page through instead gave up on the server.
   * So a listing too big to send whole gets shorter in steps, keeping what helps find a symbol to
   * filter for: every symbol without its signature (so a filtered listing keeps its members), then
   * the types (members dropped), then each package with its types' names (as many as fit, top-level
   * types first), then each package with a count of its types.
   *
   * A filter's terms must all match, but agents often pass several names they want ("ox.race ox.par
   * ox.timeout") and got an empty listing with no hint why. So when no symbol matches every one of
   * several terms, the listing is of the symbols matching any of them, and `note` says so; when a
   * filter matches nothing at all, `note` says that instead of returning a bare empty listing.
   */
  def listing(contents: Set[Content], filter: Option[String], full: Boolean, maxChars: Int = maxListingChars): SymbolListing =
    val terms      = filterTerms(filter)
    val allMatches = filterContents(contents, filter)
    val anyMatches =
      if allMatches.isEmpty && terms.size > 1 then contents.filter(c => matchesAny(c.fqn, terms)) else Set.empty[Content]
    val quoted = terms.map(t => s"\"$t\"").mkString(", ")
    val filterNote: Option[String] =
      if terms.isEmpty || allMatches.nonEmpty then None
      else if anyMatches.nonEmpty then Some(
        s"No symbol's name contains all of $quoted (a filter's terms must all match), so these are the symbols " +
          "matching any of them. To list one name's symbols, pass it alone as the `filter`.")
      else Some(
        s"No symbol's fully-qualified name contains ${if terms.size == 1 then quoted else s"any of $quoted"}. " +
          "Try a shorter part of a class or member name, or omit `filter` to list every symbol.")
    val shortenedListing = shorten(if anyMatches.nonEmpty then anyMatches else allMatches, filter, full, maxChars)
    filterNote.fold(shortenedListing): n =>
      shortenedListing.copy(note = Some(shortenedListing.note.fold(n)(m => s"$n $m")))

  private def shorten(contents: Set[Content], filter: Option[String], full: Boolean, maxChars: Int): SymbolListing =
    val matching = contents.toList.sortBy(_.fqn)
    val types    = matching.filterNot(isMember)
    val members  = matching.size - types.size
    def fits(cs: List[Content]) = chars(cs) <= maxChars
    val size     = f"about ${chars(matching)}%,d characters"
    val example  = types.find(_.kind != "package").flatMap(t => segment.findAllIn(t.fqn).toList.lastOption).getOrElse("a type name")
    val narrower = if filter.exists(_.trim.nonEmpty) then "a narrower `filter` (add a term)" else "a `filter`"
    val how      =
      s"Pass $narrower naming what you are looking for (e.g. \"$example\") to list it with its members, read a " +
        "definition with get_symbol_source, or pass `full: true` to get everything."
    val shortened = s"Shortened to stay small: ${matching.size} symbols match ($size)."
    lazy val byPackage =
      types.filter(_.kind != "package").groupBy(t => packageOf(t.fqn)).toList.sortBy(_._1)
    // A package's type names, once each (a class and its companion object share one), top-level types
    // first (`Body` before `Body.Builder`).
    def names(pkg: String, ts: List[Content]) =
      ts.map(_.fqn.stripPrefix(pkg).stripPrefix(".")).distinct.sortBy(n => (n.count(_ == '.'), n))
    lazy val named = byPackage.map((pkg, ts) => packageEntry(pkg, names(pkg, ts).mkString(", ")))
    // When they don't all fit, each package gets an equal share of the room for its names.
    lazy val share = (maxChars - chars(byPackage.map((pkg, _) => packageEntry(pkg, "")))) / byPackage.size.max(1)
    // Each package keeps the names that fit its share; None when some package can't keep any.
    lazy val namedCut: Option[List[Content]] =
      val cut = byPackage.map: (pkg, ts) =>
        val all  = names(pkg, ts)
        val kept = all.foldLeft(Vector.empty[String])((k, n) => if (k :+ n).mkString(", ").length <= share - 30 then k :+ n else k)
        (pkg, all, kept)
      Option.when(cut.forall(_._3.nonEmpty)):
        cut.map: (pkg, all, kept) =>
          packageEntry(pkg, if kept.size == all.size then kept.mkString(", ") else s"${kept.mkString(", ")}, … and ${all.size - kept.size} more")
    lazy val counted = byPackage.map((pkg, ts) => packageEntry(pkg, if ts.size == 1 then "1 type" else s"${ts.size} types"))
    lazy val unsigned = matching.map(_.copy(`type` = "", extra = ""))
    if full || fits(matching) then SymbolListing(matching, complete = true, note = None)
    else if fits(unsigned) then
      SymbolListing(unsigned, complete = false, note = Some(
        s"$shortened Listed: every one of them, with its link, but without its signature. Read a definition's " +
          "signature and source with get_symbol_source, or pass `full: true` to get the signatures."))
    else if fits(types) then
      SymbolListing(types, complete = false, note = Some(
        s"$shortened Listed: the ${types.size} types, with their links and signatures; their $members members " +
          s"(defs, vals, methods, fields) are left out. $how"))
    else if fits(named) then
      SymbolListing(named, complete = false, note = Some(
        s"$shortened Listed: one entry per package (${named.size}), whose `type` names the package's types; " +
          s"links, signatures and members are left out. $how"))
    else if namedCut.exists(fits) then
      val cut = namedCut.getOrElse(Nil)
      SymbolListing(cut, complete = false, note = Some(
        s"$shortened Listed: one entry per package (${cut.size}), whose `type` names some of the package's " +
          s"${types.size} types (top-level types first); links, signatures and members are left out. $how"))
    else
      val shown = counted.foldLeft(Vector.empty[Content])((kept, p) => if fits((kept :+ p).toList) then kept :+ p else kept)
      val cut   = if shown.size < counted.size then s" (the first ${shown.size} of ${counted.size})" else ""
      SymbolListing(shown.toList, complete = false, note = Some(
        s"$shortened Listed: the packages$cut, each with how many types it has; type names, links and members " +
          s"are left out. Pass a `filter` with a package or type name to list its types, or `full: true` to get everything."))

  /** `startLine` / `endLine` that select no line of a file with `totalLines` lines. */
  case class LineRangeError(path: String, totalLines: Int, startLine: Option[Int], endLine: Option[Int]) derives CanEqual

  /** A `grep` pattern over [[maxGrepChars]], or one that didn't finish matching within [[grepBudget]]. */
  case class GrepError(path: String, pattern: String, tooLong: Boolean) derives CanEqual

  given CanEqual[LineRangeError | GrepError, LineRangeError | GrepError] = CanEqual.derived

  /** The longest `grep` pattern taken. */
  val maxGrepChars: Int = 500

  /**
   * How long `grep` may spend matching one file. `java.util.regex` backtracks, so a pattern
   * such as `(.*.){10}#` runs for minutes on one ordinary line, and a regex can't be
   * interrupted: before this limit a few such `get_source_file` calls took every core of the
   * dyno, with no jar of the attacker's needed. Well under Heroku's 30 s router timeout.
   */
  val grepBudget: Duration = 2.seconds

  private final class GrepTimeout extends RuntimeException(null, null, false, false)

  /** `text` for a matcher, failing with [[GrepTimeout]] once `deadline` (`System.nanoTime`) passes. */
  private final class Deadline(text: CharSequence, deadline: Long) extends CharSequence:
    private var reads = 0
    def length: Int = text.length
    def charAt(index: Int): Char =
      reads += 1
      if (reads & 0xfff) == 0 && System.nanoTime() - deadline > 0 then throw GrepTimeout()
      text.charAt(index)
    def subSequence(start: Int, end: Int): CharSequence = Deadline(text.subSequence(start, end).nn, deadline)
    override def toString: String = text.toString

  /**
   * Narrows a source file to a 1-based, inclusive line range and/or the lines
   * matching `grep` (a case-insensitive regex, or literal text if it isn't a
   * valid regex), numbering each line (`42: text`) so a match can be followed by
   * a range read. A 30 KB file is over many agents' tool-output limit, which
   * otherwise left them grepping a saved overflow file. Without a range or grep
   * the text is returned unchanged.
   */
  def selectLines(path: String, text: String, startLine: Option[Int], endLine: Option[Int], grep: Option[String]): Either[LineRangeError | GrepError, String] =
    // `!_.isEmpty`, not `_.nonEmpty`: under AllValuesAreNullable a String's
    // `nonEmpty` resolves through `Optional` (non-null, so always true).
    val pattern = grep.filter(!_.isEmpty)
    if startLine.isEmpty && endLine.isEmpty && pattern.isEmpty then Right(text)
    else if pattern.exists(_.length > maxGrepChars) then Left(GrepError(path, pattern.getOrElse(""), tooLong = true))
    else
      // `linesIterator`, not `split`: see `filterContents` on AllValuesAreNullable.
      val lines = text.linesIterator.toVector
      val total = lines.size
      val start = startLine.getOrElse(1)
      val end   = endLine.fold(total)(_.min(total))
      if start < 1 || start > end then Left(LineRangeError(path, total, startLine, endLine))
      else
        val numbered = lines.slice(start - 1, end).zipWithIndex.map((line, i) => (start + i, line))
        val deadline = System.nanoTime() + grepBudget.toNanos
        val selected =
          try Right(pattern.map(lineMatcher(_, deadline)).fold(numbered)(matches => numbered.filter((_, line) => matches(line))))
          catch case _: GrepTimeout => Left(GrepError(path, pattern.getOrElse(""), tooLong = false))
        selected.map: selected =>
          val range    = if start == 1 && end == total then "" else s" (lines $start-$end)"
          val header = pattern match
            case None    => s"Lines $start-$end of $total in $path:"
            case Some(p) if selected.isEmpty => s"No lines match `$p` in $path$range ($total lines)."
            case Some(p) =>
              val matches = if selected.size == 1 then "line matches" else "lines match"
              s"${selected.size} $matches `$p` in $path$range ($total lines):"
          (header +: selected.map((n, line) => s"$n: $line")).mkString("\n")

  /** Compiled once per call, matching against a [[Deadline]]. */
  private def lineMatcher(pattern: String, deadline: Long): String => Boolean =
    try
      val regex = java.util.regex.Pattern.compile(pattern, java.util.regex.Pattern.CASE_INSENSITIVE).nn
      line => regex.matcher(Deadline(line, deadline)).nn.find()
    catch
      case _: java.util.regex.PatternSyntaxException =>
        val lower = pattern.toLowerCase.nn
        line => line.toLowerCase.nn.contains(lower)

  def sourceContents(groupArtifactVersion: GroupArtifactVersion):
      ZIO[SourcesCache & Client & MavenCentralRepo, JarError, Set[SourceFile]] =
    // Mimic the previous Files.walk-of-regular-files semantics: ZipFile
    // entries that look like directories (trailing '/') are excluded.
    sourcesJar(groupArtifactVersion)
      .flatMap(_.filterEntrySizes(name => !name.endsWith("/")))
      .map(_.map(SourceFile(_, _)).toSet)

  /** How the links that survive in a page converted to markdown are written. */
  enum LinkBase:
    /** Relative to the page, as in the original HTML: right when the markdown is served at the page's own URL. */
    case Page
    /** Resolved to jar entry paths, so an agent can pass one straight back as a `link`. */
    case Jar

  // Navigation bars, skip links, scripts and table-tab widgets that javadoc wraps around
  // the documentation (old frames-era class names and modern ones). For an agent they are
  // pure noise: "JavaScript is disabled", Prev/Next/Frames links, "All Methods | Static…".
  private val javadocChrome = List(
    "script", "noscript", "header", "nav", "footer",
    ".topNav", ".subNav", ".bottomNav", ".skipNav", ".fixedNav", ".legalCopy", ".tableTab", ".tabEnd",
    ".top-nav", ".sub-nav", ".bottom-nav", ".skip-nav", ".flex-header", ".legal-copy", ".table-tab",
  ).mkString(", ")

  private val scheme = "^[A-Za-z][A-Za-z0-9+.-]*:".r
  private val pathSegment = "[^/]+".r

  /** Collapses `.` / `..` segments; `None` if the path climbs above the jar root. */
  private def normalizeSegments(path: String): Option[String] =
    pathSegment.findAllIn(path).foldLeft(Option(List.empty[String])):
      case (None, _)               => None
      case (Some(acc), ".")        => Some(acc)
      case (Some(Nil), "..")       => None
      case (Some(_ :: rest), "..") => Some(rest)
      case (Some(acc), segment)    => Some(segment :: acc)
    .map(_.reverse.mkString("/"))

  /**
   * Resolves `href`, as written in the page at jar path `pagePath`, to the jar entry it
   * points at (keeping any `#anchor`). `None` for links that are useless to a reader of the
   * markdown: external sites (e.g. the JDK docs behind every `String`), `javascript:`,
   * anchors within the page itself, and anything outside the jar.
   */
  def resolveLink(pagePath: String, href: String): Option[String] =
    val (target, anchor) = href.span(_ != '#')
    if target.isEmpty || target.startsWith("/") || scheme.findFirstIn(target).isDefined then None
    else
      val page = normalizePath(pagePath)
      val dir  = page.substring(0, page.lastIndexOf('/') + 1)
      normalizeSegments(dir + target).filter(_ != page).map(_ + anchor)

  /** Drops link titles ("class or interface in java.lang") and unwraps links [[resolveLink]]
   *  rejects, leaving their text; with [[LinkBase.Jar]] the rest are rewritten to jar paths. */
  private def simplifyLinks(root: Element, pagePath: String, linkBase: LinkBase): Unit =
    root.select("a").asScala.foreach: link =>
      resolveLink(pagePath, link.attr("href")) match
        case None => link.unwrap()
        case Some(target) =>
          link.removeAttr("title")
          linkBase match
            case LinkBase.Jar  => link.attr("href", target)
            case LinkBase.Page => ()

  def javaDocTextSymbolContents(contents: String, pagePath: String, linkBase: LinkBase): Option[String] =
    val document = Jsoup.parse(contents)
    document.select(javadocChrome).remove()
    simplifyLinks(document.body(), pagePath, linkBase)
    Option(HtmlToMarkdown.convert(document.outerHtml()).content())

  def scalaDocTextSymbolContents(contents: String, pagePath: String, linkBase: LinkBase): Option[String] =
    val document = Jsoup.parse(contents)
    val contentRoot = Option(document.selectFirst("#content > div"))
      .getOrElse(document.body())
    simplifyLinks(contentRoot, pagePath, linkBase)
    Option(HtmlToMarkdown.convert(contentRoot.outerHtml()).content())

  private val markdownLink = "\\]\\(([^)\\s]+)\\)".r

  /** A dokka markdown page, with its relative links rewritten to jar paths for
   *  [[LinkBase.Jar]] (so an agent can pass one back as a `link`); external and
   *  in-page links are left as they are. */
  def markdownSymbolContents(contents: String, pagePath: String, linkBase: LinkBase): String =
    linkBase match
      case LinkBase.Page => contents
      case LinkBase.Jar =>
        markdownLink.replaceAllIn(contents, m =>
          val target = resolveLink(pagePath, m.group(1).nn).getOrElse(m.group(1).nn)
          scala.util.matching.Regex.quoteReplacement(s"]($target)").nn
        )

  def javadocSymbolContents(groupArtifactVersion: GroupArtifactVersion, path: String, linkBase: LinkBase):
      ZIO[JavadocCache & Client & MavenCentralRepo, JarError | JavadocFileNotFound | JavadocContentError | EmptyJar, String] =
    for
      handle   <- javadocJar(groupArtifactVersion)
      contents <- readEntryString(handle, groupArtifactVersion, path)
      result   <- ZIO.fromOption(pageText(contents, path, linkBase)).orElseFail(JavadocContentError(groupArtifactVersion, path))
    yield result

  /** A page as markdown, by the generator that wrote it. */
  private def pageText(contents: String, path: String, linkBase: LinkBase): Option[String] =
    if contents.contains("Generated by javadoc") then javaDocTextSymbolContents(contents, path, linkBase)
    else if contents.contains("<div id=\"content\" class=\"body-medium\"") then scalaDocTextSymbolContents(contents, path, linkBase)
    else if normalizePath(path).endsWith(".md") then Some(markdownSymbolContents(contents, path, linkBase))
    else Some(contents)

  /** Entries up to this size are read whole; bigger ones are streamed (see [[javadocEntry]]). */
  val streamAbove: Long = 1024 * 1024

  private val streamChunk = 64 * 1024

  /** A jar entry's bytes, ready to serve. */
  enum Entry:
    /** A small entry, read whole. */
    case InMemory(bytes: Chunk[Byte])
    /** A big entry, read 64 KB at a time as netty sends it. Its bytes fail with
     *  [[CorruptEntry]] when the entry's compressed data turns out bad after the response
     *  has started, which ends the connection. */
    case Streamed(size: Long, bytes: ZStream[Any, CorruptEntry, Byte])

  /** An entry's compressed data didn't inflate partway through serving it (the publisher's
   *  bytes): the response is cut off, which only ending the connection can say. */
  final case class CorruptEntry(gav: GroupArtifactVersion, path: String, reason: String)
      extends java.io.IOException(s"$gav $path: $reason")

  /** A single jar entry for the HTTP file-serving path in `Web.scala`. A
   *  missing entry fails here, before any response is sent.
   *
   *  A page load fetches dozens of small files, and reading those whole is
   *  faster than streaming (`FileServingSpec` measures both). A big entry
   *  (a 20 MB `member-search-index.js`) is streamed instead, so a slow or
   *  paused download holds ~64 KB, not the whole file. The stream holds the
   *  jar's reference only while it runs. */
  def javadocEntry(groupArtifactVersion: GroupArtifactVersion, path: String):
      ZIO[JavadocCache & Client & MavenCentralRepo, JarError | JavadocFileNotFound, Entry] =
    val entry    = normalizePath(path)
    val notFound = (_: JarCache.JarEntryNotFound) => JavadocFileNotFound(groupArtifactVersion, path)
    for
      handle <- javadocJar(groupArtifactVersion)
      size   <- handle.entrySize(entry).mapError(notFound)
      read   <- size match
                  case Some(size) if size > streamAbove =>
                    // Compressed data that's bad from the start (a crafted jar) fails here, before
                    // the response, like any corrupt jar. Bad data further in can only cut the
                    // response off: logged at WARN (it's the publisher's), not a defect. At most
                    // `size` bytes: the response's Content-Length, whatever the entry inflates to.
                    val notFoundOrCorrupt: JarCache.JarEntryNotFound | JarCache.UpstreamCorruptError => JavadocFileNotFound | JarCache.UpstreamCorruptError =
                      case e: JarCache.JarEntryNotFound     => notFound(e)
                      case e: JarCache.UpstreamCorruptError => e
                    val bytes = handle.entryStream(entry, streamChunk).take(size).catchAll:
                      case e: JarCache.UpstreamCorruptError =>
                        ZStream.fromZIO(ZIO.logWarning(s"Cut off a javadoc file whose data is corrupt: $groupArtifactVersion $entry: ${e.reason}"))
                          *> ZStream.fail(CorruptEntry(groupArtifactVersion, entry, e.reason))
                      case e: JarCache.JarEntryNotFound =>
                        ZStream.die(IllegalStateException(s"$e after entrySize found it"))
                    handle.entryStream(entry, streamChunk).take(1).runDrain.mapError(notFoundOrCorrupt)
                      .as(Entry.Streamed(size, bytes))
                  case _ =>
                    readEntryBytes(handle, entry, streamAbove.toInt).mapError:
                      case e: JarCache.JarEntryNotFound      => notFound(e)
                      case e: JarCache.UpstreamCorruptError => e
                    .map(Entry.InMemory(_))
    yield read

  /** Direct access to a javadoc jar's handle. Used when callers need
   *  multiple entries / metadata. */
  def javadocJar(groupArtifactVersion: GroupArtifactVersion):
      ZIO[JavadocCache & Client & MavenCentralRepo, JarError, JarCache.JarHandle] =
    ZIO.serviceWithZIO[JavadocCache](_.get(groupArtifactVersion))

  /**
   * The page an `index.html` stands in for, when it has no content of its own:
   * frames-era javadoc (Java 8 and earlier) makes it a frameset whose `classFrame` holds
   * the overview, and modern javadoc of a single package or module makes it a
   * `Refresh` redirect. Converting either verbatim gives an agent only a "Frame Alert"
   * or a bare link.
   */
  def indexTarget(indexHtml: String): Option[String] =
    val document = Jsoup.parse(indexHtml)
    val framed = Option(document.selectFirst("frame[name=classFrame]")).map(_.attr("src"))
    val redirected = Option(document.selectFirst("meta[http-equiv~=(?i)refresh]"))
      .map(_.attr("content").dropWhile(_ != ';').drop(1).trim.replaceFirst("(?i)^url=", ""))
    framed.orElse(redirected).flatMap(target => resolveLink("index.html", target))

  /** MCP convenience: the javadoc jar's index page as markdown, following
   *  [[indexTarget]] to the real overview when `index.html` is only a shell. */
  def index(groupArtifactVersion: GroupArtifactVersion):
      ZIO[JavadocCache & Client & MavenCentralRepo, JarError | JavadocFileNotFound | JavadocContentError | EmptyJar, String] =
    for
      handle <- javadocJar(groupArtifactVersion)
      page   <- indexPage(handle, groupArtifactVersion)
      text   <- javadocSymbolContents(groupArtifactVersion, page, LinkBase.Jar)
    yield text

  /** The jar path of the overview page: `index.html` or the page it stands in for, or
   *  dokka markdown's `index.md` when there is no `index.html`. */
  private def indexPage(handle: JarCache.JarHandle, gav: GroupArtifactVersion): IO[JavadocFileNotFound | EmptyJar | JarCache.UpstreamCorruptError, String] =
    readEntryString(handle, gav, "index.html").map(html => indexTarget(html).getOrElse("index.html"))
      .catchSome:
        case notFound: JavadocFileNotFound =>
          handle.hasEntry("index.md").flatMap(hasMd => if hasMd then ZIO.succeed("index.md") else ZIO.fail(notFound))

  def sourceFileContents(groupArtifactVersion: GroupArtifactVersion, path: String):
      ZIO[SourcesCache & Client & MavenCentralRepo, JarError | JavadocFileNotFound | EmptyJar, String] =
    sourcesJar(groupArtifactVersion).flatMap(readEntryString(_, groupArtifactVersion, path))

  /** Direct access to a sources jar's handle. */
  def sourcesJar(groupArtifactVersion: GroupArtifactVersion):
      ZIO[SourcesCache & Client & MavenCentralRepo, JarError, JarCache.JarHandle] =
    ZIO.serviceWithZIO[SourcesCache](_.get(groupArtifactVersion))
