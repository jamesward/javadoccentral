import zio.*
import zio.http.*
import zio.test.*

/** Every entry logged during a request carries Heroku's `X-Request-ID` as `request_id`. */
object RequestIdSpec extends ZIOSpecDefault:

  private val routes =
    Routes(Method.GET / "work" -> handler(ZIO.logInfo("working").as(Response.ok)))
      @@ Middleware.requestLogging() @@ Web.requestId

  /** The `request_id` of the handler's own entry and of the request-served line, for one request. */
  private def loggedIds(headers: Header*): ZIO[Scope, Nothing, Map[String, Option[String]]] =
    for
      _    <- routes.runZIO(Request.get(URL(Path.root / "work")).addHeaders(Headers(headers)))
      logs <- ZTestLogger.logOutput
    yield logs.map(entry => entry.message() -> entry.annotations.get("request_id")).toMap

  private val names = Set("working", "Http request served")

  def spec = suite("RequestId")(
    test("the handler's entry and the request-served line carry the header's value") {
      val id = "0f1c5e0a-8f6b-4a53-9a55-3c1d2b7e9f10"
      loggedIds(Header.Custom("X-Request-ID", id)).map: ids =>
        assertTrue(ids == names.map(_ -> Some(id)).toMap)
    },
    test("a request without the header gets no request_id") {
      loggedIds().map(ids => assertTrue(ids == names.map(_ -> None).toMap))
    },
    test("a value Heroku's router wouldn't pass on isn't logged") {
      loggedIds(Header.Custom("X-Request-ID", "short\" <id>")).map(ids => assertTrue(ids == names.map(_ -> None).toMap))
    },
  )
