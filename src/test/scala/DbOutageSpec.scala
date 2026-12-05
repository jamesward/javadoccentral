import com.jamesward.zio_mavencentral.MavenCentral
import com.jamesward.zio_mavencentral.MavenCentral.*
import zio.*
import zio.test.*

import javax.sql.DataSource

/**
 * While Postgres is read-only (a Heroku plan change) or unreachable (its role rotated,
 * down), `Db.Health` stops sending what can't succeed, so requests don't wait for a
 * connection, re-parse sources they can't save, or log the same failure each time.
 * The failures are real: a read-only transaction's 25006, and a closed port.
 */
object DbOutageSpec extends ZIOSpecDefault:

  private def jdbc(ds: DataSource)(sql: String*): Task[Unit] =
    ZIO.attemptBlocking:
      val conn = ds.getConnection.nn
      try
        conn.setAutoCommit(false)
        val statement = conn.createStatement().nn
        sql.foreach(statement.execute(_))
        conn.commit()
      finally conn.close()

  private val readOnlyInsert = Seq("set transaction read only", "insert into outage_probe values (1)")
  private val insert         = Seq("insert into outage_probe values (2)")
  private val select         = Seq("select count(*) from outage_probe")

  private def messages(logs: Chunk[ZTestLogger.LogEntry], message: String): Int = logs.count(_.message() == message)

  /** A pool pointed at a port nothing listens on. */
  private val unreachable: ZLayer[Any, Throwable, DataSource] =
    Db.dataSourceLayer(Db.Jdbc("jdbc:postgresql://127.0.0.1:1/none?sslmode=disable&connectTimeout=1", "nobody", "none"), "unreachable", 1)

  def spec = suite("Database outages")(
    test("read-only: writes are skipped for the cooldown, reads go on, logged once; a write that works is 'back'") {
      for
        ds          <- ZIO.service[DataSource]
        _           <- jdbc(ds)("create table outage_probe (x int)")
        health      <- Db.Health.make("test", cooldown = 1.second)
        refused     <- health(Db.Access.Write)(jdbc(ds)(readOnlyInsert*)).exit
        skipped     <- health(Db.Access.Write)(jdbc(ds)(insert*)).exit
        writable    <- health.writable
        read        <- health(Db.Access.Read)(jdbc(ds)(select*)).exit
        // After the cooldown a write is tried again; still refused, not logged again.
        _           <- ZIO.sleep(1100.millis)
        again       <- health(Db.Access.Write)(jdbc(ds)(readOnlyInsert*)).exit
        _           <- ZIO.sleep(1100.millis)
        recovered   <- health(Db.Access.Write)(jdbc(ds)(insert*)).exit
        writableNow <- health.writable
        logs        <- ZTestLogger.logOutput
      yield assertTrue(
        refused.isFailure,
        skipped.causeOption.exists(Db.skipped),
        !writable,
        read.isSuccess,
        again.causeOption.exists(c => c.failureOption.exists(t => Db.problem(t).contains(Db.Problem.ReadOnly))),
        recovered.isSuccess,
        writableNow,
        messages(logs, "Database read-only") == 1,
        messages(logs, "Database back") == 1,
      )
    }.provide(PostgresContainer.freshDatabase),
    test("unreachable: after one wait for a connection, queries fail at once") {
      for
        ds              <- ZIO.service[DataSource]
        health          <- Db.Health.make("test")
        (firstTook, first) <- health(Db.Access.Read)(jdbc(ds)(select*)).exit.timed
        (nextTook, next)   <- health(Db.Access.Read)(jdbc(ds)(select*)).exit.timed
        logs            <- ZTestLogger.logOutput
      yield assertTrue(
        first.causeOption.exists(c => c.failureOption.exists(t => Db.problem(t).contains(Db.Problem.Unreachable))),
        firstTook >= 1.second,
        next.causeOption.exists(Db.skipped),
        nextTook < 200.millis,
        messages(logs, "Database unreachable") == 1,
      )
    }.provide(unreachable),
    test("unreachable: a version's sources aren't parsed when they can't be stored; it answers JarBusy without fetching") {
      val target = gav("com.microsoft.graph", "microsoft-graph", "6.14.0")
      for
        result <- SourceDocsStore.parsed(target).either
        // The store learned the database is unreachable from the read: the next one doesn't wait.
        (took, again) <- SourceDocsStore.parsed(target).either.timed
        logs   <- ZTestLogger.logOutput
      yield assertTrue(
        result match
          case Left(Extractor.JarBusy(g, _)) => g == target
          case _                              => false
        ,
        again.isLeft,
        took < 1.second,
        !logs.exists(_.message() == "Http client request"),
        messages(logs, "Source docs read failed") == 1,
      )
    }.provide(
      LoggingClient.layer,
      MavenCentral.MavenCentralRepo.live,
      App.sourcesCacheLayer,
      unreachable,
      MavenCache.layer,
      SourceDocsStore.layer,
    ),
  ) @@ TestAspect.withLiveClock @@ TestAspect.sequential @@ TestAspect.timeout(2.minutes)
