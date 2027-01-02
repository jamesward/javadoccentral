import Db.given
import SourceLocations.Location
import com.augustnagro.magnum.*
import com.augustnagro.magnum.pg.PgCodec.given
import com.augustnagro.magnum.ziomagnum.*
import com.jamesward.zio_mavencentral.JarCache
import com.jamesward.zio_mavencentral.MavenCentral.GroupArtifactVersion
import zio.*
import zio.json.*

import javax.sql.DataSource

/**
 * A definition's source by its fully-qualified name, for `get_symbol_source`: an agent knows
 * `zio.http.SSLConfig.fromResource`, not the file it's in, nor where in the file it is.
 *
 * Every definition of a version's sources jar is located once ([[SourceLocations]]) and
 * stored in Postgres (`V4__symbol_source.sql`), with the same one-parse-at-a-time gate and
 * shared daemon as [[SourceDocsStore]]: a request that waits longer than
 * `Extractor.missWait` gets `JarBusy` (a 503 "retry"). The text itself is read from the
 * sources jar, which `Extractor.SourcesCache` keeps on disk. Unlike source docs, this needs
 * Postgres: without it lookups fail with [[Unavailable]] (logged) instead of parsing the
 * whole jar on every request.
 */
object SymbolSource:

  /** Postgres couldn't be read or written. */
  case class Unavailable(gav: GroupArtifactVersion, reason: String)

  /** A stored definition: [[SourceLocations.Location]] with its file's path. */
  case class Definition(fqn: String, path: String, startLine: Int, nameLine: Int, endLine: Int) derives DbCodec

  type Env = SourceDocsStore.Env

  /** Versions not read for this long are pruned. */
  val unusedFor: Duration = SourceDocsStore.unusedFor

  /** At most this many definitions match one symbol (overloads, a class and its companion). */
  private val maxMatches = 50
  private val maxSuggestions = 10

  /**
   * A symbol as agents write it, as stored: `Outer$Inner`, `Type#member` and `member(args)`
   * (javadoc style) become `Outer.Inner` and `Type.member`; type arguments and backticks go.
   */
  def normalize(symbol: String): String =
    symbol.trim.takeWhile(c => c != '(' && c != '[' && c != '<').replace('`', ' ').replace('#', '.').replace('$', '.')
      .split('.').map(_.trim).filter(!_.isEmpty).mkString(".")

  // ---- the lookup ----

  /**
   * Finding a symbol's definitions in a version's sources, as a [[StateMachine]]:
   * {{{
   * Request ──▶ Indexed ──▶ Matched ──▶ Found       (each definition, with its file)
   *    │           └──▶ NotFound                      (with the closest names)
   *    └──▶ NoSources(no jar | no Java, Scala or Kotlin in it)
   * }}}
   * Matching takes the first of: the exact fqn, the fqn in any case, then fqns ending with
   * `.<symbol>` (a name without its package). Maven Central being unreachable or busy, or
   * Postgres being unavailable, fails the run.
   */
  object Lookup:

    enum Absence derives CanEqual:
      /** No sources jar is published (or the version doesn't exist). */
      case NoJar
      /** The sources jar holds no Java, Scala or Kotlin. */
      case NoCode

    /** A symbol to find, as the agent wrote it: the machine's input. */
    case class Request(gav: GroupArtifactVersion, symbol: String)
    private case class Indexed(gav: GroupArtifactVersion, symbol: String)
    private case class Matched(gav: GroupArtifactVersion, symbol: String, definitions: ::[Definition])

    /** A matched definition with its file's lines and all of the file's definitions. */
    case class Read private[Lookup] (definition: Definition, lines: Vector[String], inFile: List[Definition])

    case class Found private[Lookup] (gav: GroupArtifactVersion, symbol: String, definitions: ::[Read])
    case class NotFound private[Lookup] (gav: GroupArtifactVersion, symbol: String, suggestions: List[String])
    case class NoSources private[Lookup] (gav: GroupArtifactVersion, absence: Absence)

    type Outcome = Found | NotFound | NoSources
    type Error   = Extractor.JarError | Extractor.JavadocFileNotFound | Unavailable

    private def index(request: Request): ZIO[Env, Extractor.JarError | Unavailable, Indexed | NoSources] =
      val gav = request.gav
      // Coordinates Postgres can't hold have no jar either.
      if !SourceDocsStore.storable(gav) then ZIO.succeed(NoSources(gav, Absence.NoJar))
      else
        located(gav).map:
          case None    => NoSources(gav, Absence.NoJar)
          case Some(0) => NoSources(gav, Absence.NoCode)
          case Some(_) => Indexed(gav, normalize(request.symbol))

    private def find(indexed: Indexed): ZIO[SourceDocsStore, Unavailable, Matched | NotFound] =
      if indexed.symbol.isEmpty then ZIO.succeed(NotFound(indexed.gav, indexed.symbol, Nil))
      else
        matches(indexed.gav, indexed.symbol).flatMap:
          case first :: rest => ZIO.succeed(Matched(indexed.gav, indexed.symbol, ::(first, rest)))
          case Nil           => suggestions(indexed.gav, indexed.symbol).map(NotFound(indexed.gav, indexed.symbol, _))

    private def read(matched: Matched): ZIO[Env, Error, Found] =
      for
        handle <- Extractor.sourcesJar(matched.gav)
        files  <- ZIO.foreach(matched.definitions.map(_.path).distinct): path =>
                    Extractor.readEntryText(handle, path, Extractor.maxEntryBytes)
                      .catchAll {
                        case tooBig: JarCache.UpstreamCorruptError => ZIO.fail(tooBig)
                        case _: JarCache.JarEntryNotFound          => ZIO.fail(Extractor.JavadocFileNotFound(matched.gav, path))
                      }
                      .zipWith(inFile(matched.gav, path))((text, defs) => path -> (text.linesIterator.toVector, defs))
        byPath = files.toMap
      yield
        def readOne(d: Definition) = Read(d, byPath(d.path)._1, byPath(d.path)._2)
        Found(matched.gav, matched.symbol, ::(readOne(matched.definitions.head), matched.definitions.tail.map(readOne)))

    val machine: StateMachine[Env, Error, Request, Outcome] =
      StateMachine.step(index)
        .on[Indexed, NoSources](
          StateMachine.step(find).on[Matched, NotFound](StateMachine.step(read))
        )
        .named("symbol-source")

    def run(gav: GroupArtifactVersion, symbol: String): ZIO[Env, Error, Outcome] =
      machine.run(Request(gav, symbol)).mapError(_.error)

  // ---- rendering ----

  /** Unless `full`, an answer stays under about this many characters (agents' tool output
   *  limits are around 30,000), and a bigger definition is shown as an outline. */
  val maxChars: Int = 20000

  private def numbered(lines: Vector[(Int, String)]): String =
    lines.map((n, line) => s"$n: $line").mkString("\n")

  private def wholeLines(read: Lookup.Read): Vector[(Int, String)] =
    (read.definition.startLine to read.definition.endLine).toVector.flatMap(n => read.lines.lift(n - 1).map(n -> _))

  private def encloses(outer: Definition, inner: Definition): Boolean =
    outer.startLine <= inner.startLine && inner.endLine <= outer.endLine &&
      (outer.startLine != inner.startLine || outer.endLine != inner.endLine)

  /**
   * The definition with each of its direct members' bodies (and doc comments) left out: a
   * member spanning several lines shows only its signature line, marked with its range.
   */
  def outline(read: Lookup.Read): Vector[(Int, String)] =
    val d      = read.definition
    val inner  = read.inFile.filter(encloses(d, _))
    val direct = inner.filter(c => !inner.exists(encloses(_, c))).filter(c => c.endLine > c.nameLine || c.startLine < c.nameLine)
    wholeLines(read).flatMap: (n, line) =>
      direct.find(c => c.startLine <= n && n <= c.endLine) match
        case Some(c) if n == c.nameLine => Vector(n -> s"$line  [… lines ${c.startLine}-${c.endLine}]")
        case Some(_)                    => Vector.empty
        case None                       => Vector(n -> line)

  private def location(d: Definition): String =
    s"`${d.path}` lines ${d.startLine}-${d.endLine}"

  /** The found definitions as text for an agent, within [[maxChars]] unless `full`. */
  def render(coordinates: String, found: Lookup.Found, full: Boolean): String =
    val count  = found.definitions.size
    val header =
      s"# ${found.symbol}\n\n${if count == 1 then "1 definition" else s"$count definitions"} in the sources of " +
        s"$coordinates. To read around one, pass its path as `link` to get_source_file with `startLine`/`endLine`.\n"
    val wholes = found.definitions.map(read => numbered(wholeLines(read)))
    val budget = maxChars - header.length
    // When they don't all fit, each definition gets an equal share before it is outlined,
    // so a second definition (often the implementation) isn't crowded out by the first.
    val share  = if wholes.map(_.length + 100).sum <= budget then budget else budget / count
    val (sections, _) = found.definitions.zip(wholes).foldLeft((Vector.empty[String], budget)):
      case ((done, left), (read, whole)) =>
        val d     = read.definition
        val title = s"\n## ${d.fqn}: ${location(d)}\n\n"
        lazy val short = numbered(outline(read))
        val body =
          if full || (whole.length <= left && whole.length <= share) then whole + "\n"
          else if short.length <= left then
            s"Outline: the definition is ${d.endLine - d.startLine + 1} lines, so members' bodies are left out " +
              "(pass `full: true` for all of it, or ask for a member's fqn).\n" + short + "\n"
          else if done.isEmpty then
            val shown = outline(read).foldLeft(Vector.empty[(Int, String)]): (kept, line) =>
              if numbered(kept :+ line).length <= left then kept :+ line else kept
            val rest = outline(read).drop(shown.size).headOption.fold("")((n, _) =>
              s"… cut at line ${n - 1}: read on with get_source_file (`startLine` $n), or pass `full: true`.\n")
            "Outline (members' bodies left out):\n" + numbered(shown) + "\n" + rest
          else
            s"Not shown, to keep this answer short: pass `full: true`, or read it with get_source_file " +
              s"(`link` `${d.path}`, `startLine` ${d.startLine}, `endLine` ${d.endLine}).\n"
        (done :+ (title + body), left - title.length - body.length)
    header + sections.mkString

  // ---- Postgres ----

  private def parts(gav: GroupArtifactVersion): (String, String, String) =
    (gav.groupId.toString, gav.artifactId.toString, gav.version.toString)

  /** Queries that only read; the rest ("write", "touch") write. */
  private val reads = Set("read", "lookup", "suggest")

  /** Runs a query through the store's [[Db.Health]]. A failure is logged
   *  ([[Db.logQueryFailure]]) and becomes [[Unavailable]]. */
  private def db[A](gav: GroupArtifactVersion, what: String)(f: DataSource ?=> Task[A]): ZIO[SourceDocsStore, Unavailable, A] =
    val access = if reads.contains(what) then Db.Access.Read else Db.Access.Write
    ZIO.serviceWithZIO[SourceDocsStore](store => store.health(access)(f(using store.dataSource)))
      .tapErrorCause: cause =>
        ZIO.logAnnotate(LogAnnotation("gav", gav.toString))(Db.logQueryFailure(s"Symbol source $what failed", cause))
      .mapError(e => Unavailable(gav, Option(e.getMessage).getOrElse(e.getClass.getSimpleName.nn)))

  /** How many definitions the current locator stored for the version, if it did. */
  private def stored(gav: GroupArtifactVersion): ZIO[SourceDocsStore, Unavailable, Option[Int]] =
    val (g, a, v) = parts(gav)
    db(gav, "read"):
      sql"""select definitions from symbol_sources where group_id = $g and artifact_id = $a and version = $v
            and parser_version = ${SourceLocations.version}""".zQuery[Int].map(_.headOption)
    .tap(found => touch(gav).when(found.isDefined))

  /** The version's stored definition count, locating them first if needed; `None` when it
   *  has no sources jar. */
  private def located(gav: GroupArtifactVersion): ZIO[Env, Extractor.JarError | Unavailable, Option[Int]] =
    stored(gav).flatMap:
      case Some(count) => ZIO.some(count)
      case None        =>
        // Locating what can't be saved would parse the whole jar again on every request.
        ZIO.serviceWithZIO[SourceDocsStore](_.health.writable).flatMap: writable =>
          if writable then locateShared(gav)
          else ZIO.fail(Unavailable(gav, "the database is read-only or unreachable"))

  private def locateShared(gav: GroupArtifactVersion): ZIO[Env, Extractor.JarError | Unavailable, Option[Int]] =
    for
      store   <- ZIO.service[SourceDocsStore]
      promise <- Promise.make[Extractor.JarError | Unavailable, Option[Int]]
      running <- store.locating.putIfAbsent(gav, promise)
      _       <- AppLogging.logDefect("Sources locate failed", LogAnnotation("gav", gav.toString))(SourceDocsStore.whenSources(gav)(locateAndSave(gav)))
                   .intoPromise(promise)
                   .ensuring(store.locating.remove(gav))
                   .forkDaemon
                   .when(running.isEmpty)
      count   <- SourceDocsStore.awaitParse(gav, running.getOrElse(promise))
    yield count

  private def locateAndSave(gav: GroupArtifactVersion): ZIO[Env, Extractor.JarError | Unavailable, Option[Int]] =
    // Another fiber may have saved it while this one waited for the permit.
    stored(gav).flatMap:
      case Some(count) => ZIO.some(count)
      case None =>
        SourceDocsStore.readSources(gav, SourceLocations.maxDefinitions)(SourceLocations.locateAll).timed.flatMap:
          case (_, None) => ZIO.none
          case (took, Some(read)) =>
            val definitions = read.items.take(SourceLocations.maxDefinitions).toList
            for
              _ <- ZIO.logAnnotate(
                     LogAnnotation("gav", gav.toString),
                     LogAnnotation("files", read.files.toString),
                     LogAnnotation("definitions", definitions.size.toString),
                     LogAnnotation("complete", read.complete.toString),
                     LogAnnotation("durationMs", took.toMillis.toString),
                   )(ZIO.logInfo("Sources located"))
              _ <- save(gav, definitions)
            yield Some(definitions.size)

  /** What `jsonb_to_recordset` reads to insert a version's definitions in one statement. */
  private case class JsonRow(
    fqn: String,
    path: String,
    @jsonField("start_line") startLine: Int,
    @jsonField("name_line") nameLine: Int,
    @jsonField("end_line") endLine: Int,
  ) derives JsonEncoder

  /** Replaces the version's definitions, in one transaction. */
  private def save(gav: GroupArtifactVersion, definitions: List[(String, Location)]): ZIO[SourceDocsStore, Unavailable, Unit] =
    val (g, a, v) = parts(gav)
    val rows = definitions.map((path, l) => JsonRow(l.fqn, path, l.startLine, l.nameLine, l.endLine))
    db(gav, "write"):
      transaction("save symbol sources"):
        for
          // A bulk write: past `Db.statementTimeout` (see there).
          _    <- sql"set local statement_timeout = '120s'".zUpdate
          json <- ZIO.fromEither(Db.jsonWithoutNul(rows)).mapError(IllegalArgumentException(_))
          _ <- sql"delete from symbol_sources where group_id = $g and artifact_id = $a and version = $v".zUpdate
          _ <- sql"""insert into symbol_sources (group_id, artifact_id, version, parser_version, definitions)
                     values ($g, $a, $v, ${SourceLocations.version}, ${definitions.size})""".zUpdate
          _ <- sql"""insert into symbol_source (group_id, artifact_id, version, fqn, path, start_line, name_line, end_line)
                     select $g, $a, $v, r.fqn, r.path, r.start_line, r.name_line, r.end_line
                     from jsonb_to_recordset($json::jsonb)
                       as r(fqn text, path text, start_line int, name_line int, end_line int)""".zUpdate
        yield ()

  private case class Ranked(fqn: String, path: String, startLine: Int, nameLine: Int, endLine: Int, rank: Int) derives DbCodec

  /** The definitions named `symbol`: exactly, else in any case, else as a suffix after a `.`. */
  private def matches(gav: GroupArtifactVersion, symbol: String): ZIO[SourceDocsStore, Unavailable, List[Definition]] =
    val (g, a, v) = parts(gav)
    val lower     = symbol.toLowerCase.nn
    val suffix    = "%." + SymbolIndex.escapeLike(lower)
    db(gav, "lookup"):
      sql"""select fqn, path, start_line, name_line, end_line,
              case when fqn = $symbol then 0 when lower(fqn) = $lower then 1 else 2 end as rank
            from symbol_source
            where group_id = $g and artifact_id = $a and version = $v and (lower(fqn) = $lower or lower(fqn) like $suffix)
            order by rank, path, start_line
            limit $maxMatches""".zQuery[Ranked]
    .map: rows =>
      val best = rows.map(_.rank).minOption
      rows.toList.filter(r => best.contains(r.rank)).map(r => Definition(r.fqn, r.path, r.startLine, r.nameLine, r.endLine))

  /** The version's names closest to `symbol`, as a whole or by its last segment (`pg_trgm`). */
  private def suggestions(gav: GroupArtifactVersion, symbol: String): ZIO[SourceDocsStore, Unavailable, List[String]] =
    val (g, a, v) = parts(gav)
    val lower     = symbol.toLowerCase.nn
    val last      = lower.substring(lower.lastIndexOf('.') + 1).nn
    db(gav, "suggest"):
      sql"""select fqn from symbol_source
            where group_id = $g and artifact_id = $a and version = $v
            group by fqn
            order by greatest(similarity(lower(fqn), $lower), similarity(lower(substring(fqn from '[^.]*$$')), $last)) desc, fqn
            limit $maxSuggestions""".zQuery[String].map(_.toList)

  /** All of the definitions in one file of the version, for outlines. */
  private def inFile(gav: GroupArtifactVersion, path: String): ZIO[SourceDocsStore, Unavailable, List[Definition]] =
    val (g, a, v) = parts(gav)
    db(gav, "read"):
      sql"""select fqn, path, start_line, name_line, end_line from symbol_source
            where group_id = $g and artifact_id = $a and version = $v and path = $path""".zQuery[Definition].map(_.toList)

  /** Marks a version read, at most once a day. Best effort: a failure is only logged. */
  private def touch(gav: GroupArtifactVersion): ZIO[SourceDocsStore, Nothing, Unit] =
    val (g, a, v) = parts(gav)
    db(gav, "touch"):
      sql"""update symbol_sources set accessed_at = now()
            where group_id = $g and artifact_id = $a and version = $v and accessed_at < now() - interval '1 day'""".zUpdate.unit
    .ignore

  /** Deletes versions not read in [[unusedFor]] (their definitions cascade). */
  val prune: ZIO[SourceDocsStore, Nothing, Unit] =
    val days = unusedFor.toDays.toInt
    ZIO.serviceWithZIO[SourceDocsStore](store =>
      store.health(Db.Access.Write)(sql"delete from symbol_sources where accessed_at < now() - make_interval(days => $days)".zUpdate(using store.dataSource))
    ).catchAllCause(cause => Db.logQueryFailure("Symbol sources prune failed", cause).as(0))
      .flatMap(versions => ZIO.logAnnotate(LogAnnotation("versions", versions.toString))(ZIO.logInfo("Symbol sources pruned")))
