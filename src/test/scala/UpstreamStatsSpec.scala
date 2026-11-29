import zio.*
import zio.http.*
import zio.test.*

object UpstreamStatsSpec extends ZIOSpecDefault:

  def spec = suite("UpstreamStats")(
    test("counts requests per host and outcome, with the bytes of successes, then resets") {
      for
        port   <- Server.install(Routes(
                    Method.GET / "ok"      -> Handler.fromResponse(Response.text("x" * 4096)),
                    Method.GET / "missing" -> Handler.status(Status.NotFound),
                    Method.GET / "same"    -> Handler.status(Status.NotModified),
                    Method.GET / "down"    -> Handler.status(Status.ServiceUnavailable),
                  ))
        _      <- UpstreamStats.snapshotAndReset
        client <- ZIO.serviceWith[Client](_ @@ UpstreamStats.aspect)
        base    = s"http://localhost:$port"
        _      <- ZIO.foreachDiscard(List("ok", "ok", "missing", "same", "down")): p =>
                    client.batched(Request.get(URL.decode(s"$base/$p").toOption.get))
        _      <- client.batched(Request.get(URL.decode("http://localhost:1/nothing").toOption.get)).ignore
        first  <- UpstreamStats.snapshotAndReset
        second <- UpstreamStats.snapshotAndReset
      yield assertTrue(
          first.contains("localhost:2xx=2,304=1,404=1,5xx=1,kb=8"),
          first.contains("err=1"),
          second.isEmpty,
        )
    },
  ).provide(Server.defaultWith(_.onAnyOpenPort), Client.default) @@ TestAspect.withLiveClock @@ TestAspect.sequential
