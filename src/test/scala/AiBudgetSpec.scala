import zio.*
import zio.test.*

/** AI search costs money per call: [[SymbolSearch.AiBudget]] caps calls per client and in all. */
object AiBudgetSpec extends ZIOSpecDefault:

  def spec = suite("AiBudget")(
    test("limits each client, and all clients together, per window") {
      for
        budget  <- SymbolSearch.AiBudget.make(SymbolSearch.AiBudget.Settings(perClient = 2, total = 3, window = 1.hour))
        a       <- ZIO.foreach(1 to 3)(_ => budget.tryCall(Some("10.0.0.1")))
        b       <- budget.tryCall(Some("10.0.0.2"))
        full    <- budget.tryCall(Some("10.0.0.3"))
        unknown <- budget.tryCall(None)
        _       <- TestClock.adjust(61.minutes)
        later   <- budget.tryCall(Some("10.0.0.1"))
      yield assertTrue(a == IndexedSeq(true, true, false), b, !full, !unknown, later)
    },
  )
