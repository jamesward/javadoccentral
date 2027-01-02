import com.augustnagro.magnum.{SqlExceptionEvent, SqlLogger, SqlSuccessEvent}
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import zio.*

import java.net.{URI, URLDecoder}
import java.nio.charset.StandardCharsets.UTF_8
import javax.sql.DataSource
import scala.util.Try

/** Postgres connection setup, shared by the app (`App`) and the release-phase migrator (`FlywayMigrate`). */
object Db:

  case class Jdbc(url: String, user: String, password: String) derives CanEqual

  // magnum needs a `SqlLogger` for every query. This one never touches the
  // events' untyped `params` (bind values), only the SQL text and the cause.
  // Query timing is logged by the callers (`SymbolSearch`), through ZIO.
  given SqlLogger = new SqlLogger:
    def log(event: SqlSuccessEvent): Unit = ()
    def exceptionMsg(event: SqlExceptionEvent): String =
      s"error executing query:\n${event.sql}\n${event.cause}"

  /**
   * Heroku's `DATABASE_URL` is libpq-style (`postgres://user:pass@host:port/db`).
   * Heroku Postgres requires TLS, so `sslmode=require` is added unless the URL
   * sets an `sslmode` (local plaintext dev uses `?sslmode=disable`).
   */
  def parse(raw: String): Either[String, Jdbc] =
    for
      uri    <- Try(URI(raw)).toEither.left.map(t => s"not a URI: ${t.getMessage}")
      _      <- Option(uri.getScheme).filter(s => s == "postgres" || s == "postgresql").toRight("scheme must be postgres://")
      userPw <- Option(uri.getRawUserInfo).toRight("no user:password")
      creds  <- userPw.split(":", 2) match
                  case Array(u, p) => Right((URLDecoder.decode(u, UTF_8), URLDecoder.decode(p, UTF_8)))
                  case _           => Left("no user:password")
      host   <- Option(uri.getHost).filter(_.nonEmpty).toRight("no host")
      db     <- Option(uri.getPath).map(_.stripPrefix("/")).filter(_.nonEmpty).toRight("no database name")
    yield
      val port = if uri.getPort > 0 then uri.getPort else 5432
      val query = Option(uri.getRawQuery).filter(_.nonEmpty) match
        case Some(q) if q.contains("sslmode=") => q
        case Some(q)                           => s"$q&sslmode=require"
        case None                              => "sslmode=require"
      Jdbc(s"jdbc:postgresql://$host:$port/$db?$query", creds._1, creds._2)

  val jdbcFromEnv: ZIO[Any, Throwable, Jdbc] =
    ZIO.systemWith(_.env("DATABASE_URL")).someOrFail(RuntimeException("DATABASE_URL env var not set")).flatMap: url =>
      ZIO.fromEither(parse(url)).mapError(e => RuntimeException(s"DATABASE_URL: $e"))

  /**
   * A small HikariCP pool. `initializationFailTimeout = -1` lets the app start
   * while Postgres is unreachable: the symbol index is an optional feature, so
   * browsing javadocs must not depend on it. Queries fail (and are logged)
   * until the database is back.
   *
   * `connectionTimeout` (how long a query waits for a free connection) is far
   * below Heroku's 30 s router timeout: Hikari's default is also 30 s, so a busy
   * or unreachable database turned sitemap and search requests into H12s
   * instead of the handlers' own fast error responses.
   */
  val connectionTimeout: Duration = 5.seconds

  /**
   * How long one statement may run (Postgres' `statement_timeout`, set on every connection).
   * The pool has 5 connections, so 5 slow queries (a symbol search whose words are too short
   * for the trigram index scans the whole `symbol` table) made every other query wait
   * [[connectionTimeout]] and fail, and [[Health]] then skipped the store for 30 s. Below
   * Heroku's 30 s router timeout. Bulk writes on daemon fibers (a version's source docs, ~26 MB
   * of jsonb; an artifact's symbols) raise it for their transaction with
   * `set local statement_timeout = '120s'`. A cancelled statement is logged at WARN
   * (SQLSTATE 57014, [[timedOut]]).
   */
  val statementTimeout: Duration = 20.seconds

  def dataSourceLayer(jdbc: Jdbc, poolName: String, maxPoolSize: Int): ZLayer[Any, Throwable, DataSource] =
    ZLayer.scoped:
      ZIO.fromAutoCloseable:
        ZIO.attemptBlocking:
          val config = HikariConfig()
          config.setJdbcUrl(jdbc.url)
          config.setUsername(jdbc.user)
          config.setPassword(jdbc.password)
          config.setPoolName(poolName)
          config.setMaximumPoolSize(maxPoolSize)
          config.setInitializationFailTimeout(-1)
          config.setConnectionTimeout(connectionTimeout.toMillis)
          config.addDataSourceProperty("options", s"-c statement_timeout=${statementTimeout.toMillis}")
          HikariDataSource(config)
    .map(env => ZEnvironment[DataSource](env.get))

  val fromEnv: ZLayer[Any, Throwable, DataSource] =
    ZLayer.fromZIO(jdbcFromEnv).flatMap(env => dataSourceLayer(env.get, "javadocs", 5))

  /**
   * `value` as JSON for Postgres' `jsonb`, which can't hold NUL even escaped: NUL characters
   * are dropped from every string and key. Not by editing the JSON text: a source comment
   * that says `'\u0000'` is encoded `'\\u0000'`, and removing `\u0000` from that left an
   * invalid `\'` escape, so the whole version failed to save (Dec 2026).
   */
  def jsonWithoutNul[A: zio.json.JsonEncoder](value: A): Either[String, String] =
    import zio.json.*
    import zio.json.ast.Json
    def clean(json: Json): Json = json match
      case Json.Str(s)       => Json.Str(s.replace("\u0000", ""))
      case Json.Arr(items)   => Json.Arr(items.map(clean))
      case Json.Obj(fields)  => Json.Obj(fields.map((k, v) => k.replace("\u0000", "") -> clean(v)))
      case other             => other
    value.toJsonAST.map(clean(_).toJson)

  /** Whether a query reads or writes: a read-only database still answers reads. */
  enum Access derives CanEqual:
    case Read, Write

  /** A query that wasn't sent: Postgres was unreachable or read-only a moment ago. */
  final case class Skipped(reason: String) extends RuntimeException(reason, null, false, false)

  /** Whether a failure is a [[Skipped]] query, which callers don't log again. */
  def skipped(cause: Cause[Throwable]): Boolean =
    cause.failureOption.exists(_.isInstanceOf[Skipped])

  /** The throwables a cause failed or died with. */
  private def throwables(cause: Cause[Any]): List[Throwable] =
    (cause.failures ++ cause.defects).collect { case t: Throwable => t }

  /** Whether `cause` comes from the database but says nothing about it being unreachable or
   *  read-only: a bad query, data Postgres refused, a decoding error. Code to fix, not to wait out. */
  def isQueryBug(cause: Cause[Any]): Boolean =
    throwables(cause).exists(t => isSql(t) && problem(t).isEmpty && !timedOut(t))

  /** Whether `cause` is code to fix: a query bug, or a defect that isn't the database being unavailable. */
  def isBug(cause: Cause[Any]): Boolean =
    isQueryBug(cause) || (cause.isDie && !unavailable(cause))

  /** Whether `cause` is the database being unreachable, read-only or too slow, which passes. */
  private def unavailable(cause: Cause[Any]): Boolean =
    throwables(cause).exists(t => problem(t).isDefined || timedOut(t))

  /** Whether `t` is a statement cancelled by [[statementTimeout]] (SQLSTATE 57014): a slow
   *  query or a busy database, which passes, not a bug. */
  def timedOut(t: Throwable): Boolean =
    Iterator.iterate(Option(t))(_.flatMap(e => Option(e.getCause))).take(10).flatten.exists:
      case sql: java.sql.SQLException => Option(sql.getSQLState).contains("57014")
      case _                          => false

  private def isSql(t: Throwable | Null): Boolean =
    Iterator.iterate(t)(e => if e == null then null else e.getCause).take(10).exists(_.isInstanceOf[java.sql.SQLException])

  /**
   * Logs a failed query, by what it means: nothing for a [[Skipped]] one (its store logged
   * the state change); WARN while the database is unreachable or read-only, which passes; and
   * ERROR for anything else, so that heroku-ops (which counts ERROR lines) reports it.
   */
  def logQueryFailure(message: => String, cause: Cause[Throwable]): UIO[Unit] =
    if skipped(cause) then ZIO.unit
    else if unavailable(cause) then ZIO.logWarningCause(message, cause)
    else ZIO.logErrorCause(message, cause)

  /** What a failure says about the database. */
  enum Problem derives CanEqual:
    /** No connection: down, restarting, credentials rotated, or the pool timed out. */
    case Unreachable
    /** Connected, but writes are refused (a Heroku plan change or maintenance). */
    case ReadOnly

  /** A failure's [[Problem]], from the SQLSTATEs in its chain; `None` for an ordinary query error. */
  def problem(t: Throwable): Option[Problem] =
    def states(e: Throwable | Null, depth: Int): List[Throwable] =
      Option(e).filter(_ => depth <= 10).toList.flatMap: t =>
        val next = t match
          case sql: java.sql.SQLException => Option(sql.getNextException).toList
          case _                          => Nil
        t :: next ++ states(t.getCause, depth + 1)
    states(t, 0).collectFirst(Function.unlift(classify))

  private def classify(t: Throwable): Option[Problem] = t match
    case _: java.sql.SQLTransientConnectionException => Some(Problem.Unreachable)
    // The pool was closed under a background query: the app is shutting down (a restart).
    case sql: java.sql.SQLException if Option(sql.getMessage).exists(m => m.startsWith("HikariDataSource") && m.contains("has been closed")) =>
      Some(Problem.Unreachable)
    case sql: java.sql.SQLException =>
      Option(sql.getSQLState).flatMap: state =>
        // 25006 read_only_sql_transaction; 42501 insufficient_privilege (writes revoked).
        if state == "25006" || state == "42501" then Some(Problem.ReadOnly)
        // 08 connection exceptions, 28 authorization (a rotated or disabled role),
        // 57P operator intervention (shutdown, cannot connect now), 53300 too many connections.
        else if state.startsWith("08") || state.startsWith("28") || state.startsWith("57P") || state == "53300" then Some(Problem.Unreachable)
        else None
    case _ => None

  /**
   * What one store learned about Postgres from its last failures, so that while the
   * database is unreachable or read-only each request doesn't wait `connectionTimeout`
   * for a connection, retry a write that will fail, or log the same stack trace.
   *
   * After a failure that says [[Problem.Unreachable]], queries fail at once with
   * [[Skipped]] for `cooldown` (30 s); after [[Problem.ReadOnly]], writes do, and reads go
   * on. The first query after the cooldown tries again. Changes are logged once:
   * `Database unreachable` / `Database read-only` (WARN), `Database back` (INFO).
   */
  final class Health private (store: String, cooldown: Duration, state: Ref[Health.State]):
    import Health.State

    /** Whether a write would be sent now (callers skip work only worth doing if it's saved). */
    def writable: UIO[Boolean] =
      Clock.instant.flatMap(now => state.get.map(blocked(Access.Write, _, now).isEmpty))

    def apply[A](access: Access)(query: Task[A]): Task[A] =
      Clock.instant.flatMap: now =>
        state.get.flatMap: current =>
          blocked(access, current, now) match
            case Some(reason) => ZIO.fail(Skipped(s"$store: $reason"))
            case None         => query.tapBoth(failed(access, _), _ => succeeded(access))

    private def blocked(access: Access, current: State, now: java.time.Instant): Option[String] = current match
      case State.Unreachable(until) if now.isBefore(until)                         => Some("the database was unreachable a moment ago")
      case State.ReadOnly(until) if access == Access.Write && now.isBefore(until) => Some("the database was read-only a moment ago")
      case _                                                                       => None

    private def failed(access: Access, t: Throwable): UIO[Unit] =
      ZIO.foreachDiscard(problem(t)): found =>
        Clock.instant.flatMap: now =>
          val until = now.plus(cooldown).nn
          val next  = if found == Problem.Unreachable then State.Unreachable(until) else State.ReadOnly(until)
          state.getAndSet(next).flatMap: before =>
            val logIt = before.problem != Some(found)
            ZIO.logAnnotate(LogAnnotation("store", store), LogAnnotation("access", access.toString), LogAnnotation("cooldownS", cooldown.toSeconds.toString)):
              ZIO.logWarning(if found == Problem.Unreachable then "Database unreachable" else "Database read-only")
            .when(logIt).unit

    // A read only shows the database is reachable; only a write shows it is writable again.
    private def succeeded(access: Access): UIO[Unit] =
      state.modify:
        case State.Up                                       => (false, State.Up)
        case s @ State.ReadOnly(_) if access == Access.Read => (false, s)
        case _                                              => (true, State.Up)
      .flatMap(back => ZIO.logAnnotate(LogAnnotation("store", store))(ZIO.logInfo("Database back")).when(back).unit)

  object Health:
    /** How long queries are skipped after a failure that says the database can't answer them. */
    val cooldown: Duration = 30.seconds

    enum State:
      case Up
      case Unreachable(until: java.time.Instant)
      case ReadOnly(until: java.time.Instant)

      def problem: Option[Problem] = this match
        case Up             => None
        case Unreachable(_) => Some(Problem.Unreachable)
        case ReadOnly(_)    => Some(Problem.ReadOnly)

    def make(store: String, cooldown: Duration = cooldown): UIO[Health] = Ref.make[State](State.Up).map(Health(store, cooldown, _))
