import com.jamesward.zio_mavencentral.MavenCentral.gav
import zio.*
import zio.test.*

import java.sql.{SQLException, SQLTransientConnectionException}

/**
 * Writes Postgres must accept, and how a failed query is logged: a bug is ERROR (heroku-ops
 * counts ERROR lines and acts on them), an unavailable database WARN.
 */
object DbWritesSpec extends ZIOSpecDefault:

  given CanEqual[LogLevel, LogLevel] = CanEqual.derived

  // A Kotlin doc comment that names the NUL character (the text `'\u0000'`, as in
  // kotlin-stdlib's `Char.isISOControl`), and one that holds a real NUL.
  private val namesNul = "meaning the Char is in the range `'\\u0000'..'\\u001F'`"
  private val holdsNul = "before\u0000after"

  private val declaration = SourceDocs.Declaration(
    fqn       = "kotlin.text.CharsKt",
    kind      = SourceDocs.Kind.Object,
    signature = "object CharsKt",
    path      = "kotlin/text/Chars.kt",
    line      = 1,
    doc       = Some(namesNul),
    members   = List(SourceDocs.Member(SourceDocs.Kind.Method, "isISOControl", "fun Char.isISOControl(): Boolean", 2, Some(holdsNul))),
  )

  private def levels(logs: Chunk[ZTestLogger.LogEntry], message: String): List[LogLevel] =
    logs.filter(_.message() == message).map(_.logLevel).toList

  def spec = suite("Database writes")(
    test("a doc comment naming '\\u0000' is saved as written; a real NUL is dropped") {
      val target = gav("org.jetbrains.kotlin", "kotlin-stdlib", "0.0.0-nul")
      for
        _    <- SourceDocsStore.save(target, List(declaration))
        read <- SourceDocsStore.declaration(target, SourceDocs.id(declaration))
        logs <- ZTestLogger.logOutput
      yield assertTrue(
        read.flatMap(_.doc).contains(namesNul),
        read.toList.flatMap(_.members).flatMap(_.doc) == List("beforeafter"),
        levels(logs, "Source docs write failed").isEmpty,
      )
    }.provide(PostgresContainer.freshDatabase, SourceDocsStore.layer),
    test("a query bug is logged at ERROR; an unreachable, read-only or closed database at WARN; a skipped query not at all") {
      val bug         = SQLException("invalid input syntax for type json", "22P02")
      val unreachable = SQLTransientConnectionException("Connection is not available")
      val readOnly    = SQLException("cannot execute INSERT in a read-only transaction", "25006")
      // What a background query gets when the app shuts down under it.
      val closed      = SQLException("HikariDataSource HikariDataSource (javadocs) has been closed.")
      for
        _    <- Db.logQueryFailure("bug", Cause.fail(bug))
        _    <- Db.logQueryFailure("encoding", Cause.fail(IllegalArgumentException("bad json")))
        _    <- Db.logQueryFailure("unreachable", Cause.fail(RuntimeException("wrapped", unreachable)))
        _    <- Db.logQueryFailure("read-only", Cause.fail(readOnly))
        _    <- Db.logQueryFailure("closed", Cause.fail(closed))
        _    <- Db.logQueryFailure("skipped", Cause.fail(Db.Skipped("test")))
        logs <- ZTestLogger.logOutput
      yield assertTrue(
        levels(logs, "bug") == List(LogLevel.Error),
        levels(logs, "encoding") == List(LogLevel.Error),
        levels(logs, "unreachable") == List(LogLevel.Warning),
        levels(logs, "read-only") == List(LogLevel.Warning),
        levels(logs, "closed") == List(LogLevel.Warning),
        levels(logs, "skipped").isEmpty,
        Db.isQueryBug(Cause.fail(bug)),
        !Db.isQueryBug(Cause.fail(unreachable)),
        !Db.isQueryBug(Cause.fail(IllegalArgumentException("not from the database"))),
      )
    },
  ) @@ TestAspect.timeout(2.minutes)
