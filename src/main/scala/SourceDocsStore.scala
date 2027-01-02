import Db.given
import SourceDocs.{Declaration, Kind, Member, Summary}
import com.augustnagro.magnum.*
import com.augustnagro.magnum.pg.PgCodec.given
import com.augustnagro.magnum.ziomagnum.*
import com.jamesward.zio_mavencentral.MavenCentral
import com.jamesward.zio_mavencentral.MavenCentral.{GroupArtifactVersion, MavenCentralRepo}
import zio.*
import zio.concurrent.ConcurrentMap
import zio.http.Client
import zio.json.*

import java.util.concurrent.atomic.LongAdder
import javax.sql.DataSource

/**
 * Docs read from sources jars ([[SourceDocs]]), kept in Postgres (`V3__source_docs.sql`) so
 * each version is parsed once, with at most one parse running at a time (parsing a big jar
 * takes seconds and ~100MB of transient heap).
 *
 * [[parsed]] answers from Postgres, or parses the version on a daemon fiber that keeps
 * going if the request gives up: concurrent requests for one version share it, and one
 * that waits longer than `missWait` gets `JarBusy` (a 503 "retry"), like a slow jar fetch,
 * logged as `Sources parse busy` and counted in `busy`. While Postgres is read-only or
 * unreachable ([[Db.Health]]), a version that isn't stored isn't parsed: it answers `JarBusy`.
 *
 * The sources jar is fetched before the parse permit is taken (see [[whenSources]]), so a
 * version without one answers at once instead of queueing behind a long parse (#283).
 */
case class SourceDocsStore(
  dataSource: DataSource,
  inFlight: ConcurrentMap[GroupArtifactVersion, Promise[Extractor.JarError, Option[List[Summary]]]],
  /** Versions whose definitions [[SymbolSource]] is locating, and so storing. */
  locating: ConcurrentMap[GroupArtifactVersion, Promise[Extractor.JarError | SymbolSource.Unavailable, Option[Int]]],
  /** One parse at a time, of docs or of locations. */
  parsing: Semaphore,
  /** How long a request waits for a shared parse before it answers `JarBusy`. */
  missWait: Duration,
  /** What this store learned about Postgres; shared with [[SymbolSource]]. */
  health: Db.Health,
):
  /** Requests answered `JarBusy` while a parse ran, for the `cache stats` log line. */
  val busy: LongAdder = LongAdder()

object SourceDocsStore:

  /** Versions not read for this long are pruned. */
  val unusedFor: Duration = 30.days

  val layer: ZLayer[DataSource, Nothing, SourceDocsStore] =
    layerWith(Extractor.missWait)

  def layerWith(missWait: Duration): ZLayer[DataSource, Nothing, SourceDocsStore] =
    ZLayer.fromZIO:
      for
        dataSource <- ZIO.service[DataSource]
        inFlight   <- ConcurrentMap.empty[GroupArtifactVersion, Promise[Extractor.JarError, Option[List[Summary]]]]
        locating   <- ConcurrentMap.empty[GroupArtifactVersion, Promise[Extractor.JarError | SymbolSource.Unavailable, Option[Int]]]
        parsing    <- Semaphore.make(1)
        health     <- Db.Health.make("source-docs")
      yield SourceDocsStore(dataSource, inFlight, locating, parsing, missWait, health)

  type Env = SourceDocsStore & Extractor.SourcesCache & Client & MavenCentralRepo

  /**
   * The version's declarations, from Postgres or by parsing its sources jar; `None` when it
   * has no sources jar. An empty list: the sources hold no Java, Scala or Kotlin.
   */
  def parsed(gav: GroupArtifactVersion): ZIO[Env, Extractor.JarError, Option[List[Summary]]] =
    summaries(gav).flatMap:
      case Some(stored) => ZIO.some(stored)
      case None         => parseShared(gav)

  /** Parses only when the result can be saved: while Postgres is read-only or unreachable,
   *  parsing on every request (up to a minute each for microsoft-graph) would queue every
   *  sources-backed page behind the parse permit, so they answer `JarBusy` (503, retry). */
  private def parseShared(gav: GroupArtifactVersion): ZIO[Env, Extractor.JarError, Option[List[Summary]]] =
    ZIO.serviceWithZIO[SourceDocsStore](_.health.writable).flatMap: writable =>
      if writable || !storable(gav) then parseSharedNow(gav)
      else ZIO.fail(Extractor.JarBusy(gav, "its sources can't be stored right now (the database is read-only or unreachable)"))

  private def parseSharedNow(gav: GroupArtifactVersion): ZIO[Env, Extractor.JarError, Option[List[Summary]]] =
    for
      store   <- ZIO.service[SourceDocsStore]
      promise <- Promise.make[Extractor.JarError, Option[List[Summary]]]
      running <- store.inFlight.putIfAbsent(gav, promise)
      _       <- AppLogging.logDefect("Sources parse failed", LogAnnotation("gav", gav.toString))(whenSources(gav)(parseAndSave(gav)))
                   .intoPromise(promise)
                   .ensuring(store.inFlight.remove(gav))
                   .forkDaemon
                   .when(running.isEmpty)
      parsed  <- awaitParse(gav, running.getOrElse(promise))
    yield parsed

  /**
   * Runs `parse` under the one parse permit if the version has a sources jar, else `None`.
   * The jar is fetched first, outside the permit (its fetch is bounded by the sources
   * bulkhead), so a version without one doesn't wait behind a parse: a walk through
   * microsoft-graph's versions, ~65 s of parsing each, held up unrelated 404s (#283).
   * `parse` fetches the jar again, a cache hit, rather than holding a handle while it waits.
   */
  def whenSources[E, A](gav: GroupArtifactVersion)(parse: ZIO[Env, E, Option[A]]): ZIO[Env, E | Extractor.JarError, Option[A]] =
    ZIO.serviceWithZIO[Extractor.SourcesCache](_.get(gav)).foldZIO(
      {
        case _: MavenCentral.NotFoundError => ZIO.none
        case other                         => ZIO.fail(other)
      },
      _ => ZIO.serviceWithZIO[SourceDocsStore](_.parsing.withPermit(parse)),
    )

  /** Waits at most `missWait` for a shared parse; then `JarBusy`, logged (the guard's
   *  annotations add `client_ip`) and counted. The parse keeps going. */
  def awaitParse[E, A](gav: GroupArtifactVersion, parse: Promise[E, A]): ZIO[SourceDocsStore, E | Extractor.JarBusy, A] =
    ZIO.serviceWithZIO[SourceDocsStore]: store =>
      val reason = s"its sources are still being read after ${store.missWait.render}"
      parse.await.timeoutFail(Extractor.JarBusy(gav, reason))(store.missWait)
        .tapError:
          case _: Extractor.JarBusy =>
            ZIO.succeed(store.busy.increment()) *>
              ZIO.logAnnotate(LogAnnotation("gav", gav.toString), LogAnnotation("reason", reason))(ZIO.logInfo("Sources parse busy"))
          case _ => ZIO.unit

  private def parseAndSave(gav: GroupArtifactVersion): ZIO[Env, Extractor.JarError, Option[List[Summary]]] =
    // Another parse may have saved it while this one waited for the permit.
    summaries(gav).flatMap:
      case Some(stored) => ZIO.some(stored)
      case None =>
        readSources(gav, SourceDocs.maxDeclarations * 4)(SourceDocs.parseFiles).timed.flatMap:
          case (_, None) => ZIO.none
          case (took, Some(read)) =>
            val declarations = SourceDocs.distinct(read.items.toList)
            for
              _ <- ZIO.logAnnotate(
                     LogAnnotation("gav", gav.toString),
                     LogAnnotation("files", read.files.toString),
                     LogAnnotation("declarations", declarations.size.toString),
                     LogAnnotation("complete", read.complete.toString),
                     LogAnnotation("durationMs", took.toMillis.toString),
                   )(ZIO.logInfo("Sources parsed"))
              _ <- save(gav, declarations)
            yield Some(declarations.map(summary))

  /** Files are read and parsed in batches of at most this many bytes (by their entries' sizes) and files. */
  private val batchBytes: Long = 8L * 1024 * 1024
  private val batchFiles: Int  = 64

  /**
   * How long reading one version's sources may take. Parsing runs under the one permit, so a
   * jar built to parse slowly held up every sources-backed page for as long as it took,
   * and, as nothing was saved, again on the next request. Past this, the batches read so far
   * are kept and saved (`complete=false` in the log), so the version isn't read again.
   * microsoft-graph, the biggest seen, took ~65 s.
   */
  val parseBudget: Duration = 3.minutes

  /** What [[readSources]] got from a version's sources: whether it read every file. */
  case class Read[A](files: Int, items: Chunk[A], complete: Boolean)

  /**
   * Runs `parse` (blocking) over the Java, Scala and Kotlin files of the version's sources
   * jar, a batch at a time, until it has `limit` items or [[parseBudget]] has passed;
   * `None` if there is no sources jar. Only one batch's text is in memory at once: holding
   * every file of a jar of thousands of highly compressible 500 KB files (a few MB to
   * download) ran the dyno out of heap, and it restarted with nothing saved. Each file is
   * read through `Extractor.readEntryText`, so one bigger than `SourceDocs.maxFileBytes` is
   * skipped whatever size its entry claims.
   */
  def readSources[A](gav: GroupArtifactVersion, limit: Int)(parse: List[(String, String)] => List[A]): ZIO[Env, Extractor.JarError, Option[Read[A]]] =
    ZIO.serviceWithZIO[Extractor.SourcesCache](_.get(gav)).foldZIO(
      {
        case _: MavenCentral.NotFoundError => ZIO.none
        case other                         => ZIO.fail(other)
      },
      handle =>
        def readBatch(names: List[String]): UIO[List[(String, String)]] =
          ZIO.foreach(names)(name => Extractor.readEntryText(handle, name, SourceDocs.maxFileBytes.toInt).option.map(_.map(name -> _)))
            .map(_.flatten)
        def loop(batches: List[List[String]], deadline: Long, read: Read[A]): UIO[Read[A]] =
          batches match
            case Nil => ZIO.succeed(read)
            case batch :: rest =>
              Clock.nanoTime.flatMap: now =>
                if read.items.size >= limit || now - deadline > 0 then ZIO.succeed(read.copy(complete = false))
                else
                  readBatch(batch).flatMap: files =>
                    ZIO.succeedBlocking(parse(files)).flatMap: items =>
                      loop(rest, deadline, Read(read.files + files.size, read.items ++ items, complete = true))
        for
          sizes <- handle.filterEntrySizes(name => SourceDocs.language(name).isDefined)
          start <- Clock.nanoTime
          read  <- loop(batches(sizes), start + parseBudget.toNanos, Read(0, Chunk.empty, complete = true))
        yield Some(read),
    )

  /** The files worth reading, by name, grouped into batches of at most [[batchBytes]] and [[batchFiles]]. */
  private def batches(sizes: Map[String, Option[Long]]): List[List[String]] =
    val wanted = sizes.toList.collect { case (name, size) if size.forall(_ <= SourceDocs.maxFileBytes) => name -> size.getOrElse(SourceDocs.maxFileBytes) }
    val (done, current, _) = wanted.sortBy(_._1).foldLeft((List.empty[List[String]], List.empty[String], 0L)):
      case ((done, current, bytes), (name, size)) =>
        if current.nonEmpty && (bytes + size > batchBytes || current.size >= batchFiles) then (current.reverse :: done, List(name), size)
        else (done, name :: current, bytes + size)
    (if current.isEmpty then done else current.reverse :: done).reverse

  private def summary(d: Declaration): Summary =
    Summary(SourceDocs.id(d), d.fqn, d.kind, d.signature)

  // ---- Postgres ----

  /** Postgres text can't hold NUL, which malformed coordinates can carry: those skip
   *  the database (as in `MavenCache`), and are never parsed anyway (no such jar). */
  def storable(gav: GroupArtifactVersion): Boolean =
    !gav.toString.contains('\u0000')

  /** Runs a query through the store's [[Db.Health]]: `read` is a read, everything else writes. A
   *  failure is logged ([[Db.logQueryFailure]]) and answers `fallback`. */
  private def withDb[A](gav: GroupArtifactVersion, what: String, fallback: => A)(f: DataSource ?=> Task[A]): ZIO[SourceDocsStore, Nothing, A] =
    if !storable(gav) then ZIO.succeed(fallback)
    else
      val access = if what == "read" then Db.Access.Read else Db.Access.Write
      ZIO.serviceWithZIO[SourceDocsStore](store => store.health(access)(f(using store.dataSource)))
        .catchAllCause: cause =>
          ZIO.logAnnotate(LogAnnotation("gav", gav.toString))(Db.logQueryFailure(s"Source docs $what failed", cause)).as(fallback)

  private case class SummaryRow(id: String, fqn: String, kind: String, signature: String) derives DbCodec
  private case class DeclarationRow(fqn: String, kind: String, signature: String, path: String, line: Int, doc: Option[String], members: String) derives DbCodec

  /** What `jsonb_to_recordset` reads to insert a version's declarations in one statement. */
  private case class JsonRow(id: String, fqn: String, kind: String, signature: String, path: String, line: Int, doc: Option[String], members: List[Member]) derives JsonEncoder

  private def kindOf(name: String): Kind =
    Kind.values.find(_.toString == name).getOrElse(Kind.Class)

  /** The stored summaries, if the current parser stored them; `None` otherwise, or if
   *  Postgres is unavailable. */
  def summaries(gav: GroupArtifactVersion): ZIO[SourceDocsStore, Nothing, Option[List[Summary]]] =
    val (g, a, v) = (gav.groupId.toString, gav.artifactId.toString, gav.version.toString)
    val stored = withDb(gav, "read", false):
      sql"""select 1 from source_docs where group_id = $g and artifact_id = $a and version = $v
            and parser_version = ${SourceDocs.parserVersion}""".zQuery[Int].map(_.nonEmpty)
    val read = withDb(gav, "read", Option.empty[List[Summary]]):
      sql"""select id, fqn, kind, signature from source_doc
            where group_id = $g and artifact_id = $a and version = $v order by fqn""".zQuery[SummaryRow]
        .map(rows => Some(rows.toList.map(r => Summary(r.id, r.fqn, kindOf(r.kind), r.signature))))
    stored.flatMap(isStored => if isStored then touch(gav) *> read else ZIO.none)

  /** One stored declaration, by [[SourceDocs.id]]. */
  def declaration(gav: GroupArtifactVersion, id: String): ZIO[SourceDocsStore, Nothing, Option[Declaration]] =
    val (g, a, v) = (gav.groupId.toString, gav.artifactId.toString, gav.version.toString)
    withDb(gav, "read", Option.empty[DeclarationRow]):
      sql"""select fqn, kind, signature, path, line, doc, members::text from source_doc
            where group_id = $g and artifact_id = $a and version = $v and id = $id""".zQuery[DeclarationRow].map(_.headOption)
    .flatMap(ZIO.foreach(_)(row => members(gav, id, row).map(Declaration(row.fqn, kindOf(row.kind), row.signature, row.path, row.line, row.doc, _))))

  /** A row's members; a row this code can't decode (it wrote them) is logged and shown without members. */
  private def members(gav: GroupArtifactVersion, id: String, row: DeclarationRow): UIO[List[Member]] =
    ZIO.fromEither(row.members.fromJson[List[Member]]).catchAll: error =>
      ZIO.logAnnotate(LogAnnotation("gav", gav.toString), LogAnnotation("id", id), LogAnnotation("error", error)):
        ZIO.logError("Source docs members unreadable")
      .as(Nil)

  /** Replaces the version's declarations, in one transaction. */
  def save(gav: GroupArtifactVersion, declarations: List[Declaration]): ZIO[SourceDocsStore, Nothing, Unit] =
    val (g, a, v) = (gav.groupId.toString, gav.artifactId.toString, gav.version.toString)
    val rows = declarations.map(d => JsonRow(SourceDocs.id(d), d.fqn, d.kind.toString, d.signature, d.path, d.line, d.doc, d.members))
    withDb(gav, "write", ()):
      transaction("save source docs"):
        for
          // A bulk write: past `Db.statementTimeout` (see there).
          _    <- sql"set local statement_timeout = '120s'".zUpdate
          json <- ZIO.fromEither(Db.jsonWithoutNul(rows)).mapError(IllegalArgumentException(_))
          _ <- sql"delete from source_docs where group_id = $g and artifact_id = $a and version = $v".zUpdate
          _ <- sql"""insert into source_docs (group_id, artifact_id, version, parser_version, declarations)
                     values ($g, $a, $v, ${SourceDocs.parserVersion}, ${declarations.size})""".zUpdate
          _ <- sql"""insert into source_doc (group_id, artifact_id, version, id, fqn, kind, signature, path, line, doc, members)
                     select $g, $a, $v, r.id, r.fqn, r.kind, r.signature, r.path, r.line, r.doc, r.members
                     from jsonb_to_recordset($json::jsonb)
                       as r(id text, fqn text, kind text, signature text, path text, line int, doc text, members jsonb)""".zUpdate
        yield ()

  /** Marks a version read, at most once a day. */
  private def touch(gav: GroupArtifactVersion): ZIO[SourceDocsStore, Nothing, Unit] =
    val (g, a, v) = (gav.groupId.toString, gav.artifactId.toString, gav.version.toString)
    withDb(gav, "touch", ()):
      sql"""update source_docs set accessed_at = now()
            where group_id = $g and artifact_id = $a and version = $v and accessed_at < now() - interval '1 day'""".zUpdate.unit

  /** Deletes versions not read in [[unusedFor]] (their declarations cascade). */
  val prune: ZIO[SourceDocsStore, Nothing, Unit] =
    val days = unusedFor.toDays.toInt
    ZIO.serviceWithZIO[SourceDocsStore](store =>
      store.health(Db.Access.Write)(sql"delete from source_docs where accessed_at < now() - make_interval(days => $days)".zUpdate(using store.dataSource))
    ).catchAllCause(cause => Db.logQueryFailure("Source docs prune failed", cause).as(0))
      .flatMap(versions => ZIO.logAnnotate(LogAnnotation("versions", versions.toString))(ZIO.logInfo("Source docs pruned")))
