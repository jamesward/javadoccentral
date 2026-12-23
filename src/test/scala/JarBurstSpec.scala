import com.jamesward.zio_mavencentral.JarCache
import com.jamesward.zio_mavencentral.MavenCentral
import com.jamesward.zio_mavencentral.MavenCentral.*
import zio.*
import zio.http.Client
import zio.test.*

import java.io.{File, FileOutputStream}
import java.nio.file.Files
import java.util.zip.{ZipEntry, ZipOutputStream}

/**
 * Production's jar-fetch limits (`App.jarFetchBulkhead`) under a burst of
 * misses: a new dyno's cache is empty, so right after a deploy nearly every
 * request is one (Dec 23 2026: 165 503s in a minute with 16 waiting fetches).
 */
object JarBurstSpec extends ZIOSpecDefault:

  private def writeJar(target: File): Unit =
    val out = ZipOutputStream(FileOutputStream(target))
    try
      out.putNextEntry(ZipEntry("index.html"))
      out.write("<html></html>".getBytes)
      out.closeEntry()
    finally out.close()

  private def jar(n: Int): GroupArtifactVersion =
    GroupArtifactVersion(GroupId("com.example"), ArtifactId(s"lib-$n"), Version("1.0.0"))

  /** How many downloads are running, the most that ever were, and how many finished. */
  private case class Downloads(running: Int = 0, peak: Int = 0, done: Int = 0):
    def started: Downloads  = copy(running = running + 1, peak = peak.max(running + 1))
    def finished: Downloads = copy(running = running - 1, done = done + 1)

  /** A cache with production's limits whose downloads each run `work`. */
  private def cacheWith(downloads: Ref[Downloads], work: UIO[Unit], missWait: Duration): ZIO[Scope, Nothing, Extractor.JavadocCache] =
    val download: (GroupArtifactVersion, File) => ZIO[Client & MavenCentralRepo, JarCache.DownloadError, JarMeta] =
      (_, target) =>
        (downloads.update(_.started) *> work *> ZIO.attemptBlockingIO(writeJar(target)).orDie)
          .ensuring(downloads.update(_.finished))
          .as(JarMeta(None, None))
    for
      dir    <- ZIO.attemptBlockingIO(Files.createTempDirectory("jar-burst-spec").nn.toFile).orDie
      cache  <- JarCache.make(dir, download, label = "test")
      misses <- App.jarFetchBulkhead
    yield Extractor.JavadocCache(cache, misses, missWait)

  private def isBusy(result: Either[Extractor.JarError, JarCache.JarHandle]): Boolean =
    result match
      case Left(_: Extractor.JarBusy) => true
      case _                          => false

  def spec = suite("JarBurst")(
    test("a cold cache serves a burst of distinct jars without a busy answer, 8 fetches at a time") {
      for
        downloads <- Ref.make(Downloads())
        cache     <- cacheWith(downloads, ZIO.sleep(100.millis), Extractor.missWait)
        results   <- ZIO.foreachPar(Chunk.range(0, 180))(n => cache.get(jar(n)).either)
        seen      <- downloads.get
      yield assertTrue(
        results.forall(_.isRight),
        cache.busy.sum() == 0L,
        seen.peak <= App.maxConcurrentJarFetches,
        seen.done == 180,
      )
    },
    test("a burst past the queue is refused, and the backlog drains 8 at a time after its requests give up") {
      for
        downloads <- Ref.make(Downloads())
        release   <- Promise.make[Nothing, Unit]
        cache     <- cacheWith(downloads, release.await, 2.seconds)
        // No download finishes until every request has been answered: all of them are busy.
        results   <- ZIO.foreachPar(Chunk.range(0, 400))(n => cache.get(jar(n)).either)
        stuck     <- downloads.get
        _         <- release.succeed(())
        // The fetches that got a place finish; the refused ones never start.
        drained   <- (cache.misses.metrics <*> downloads.get)
                       .repeat(Schedule.spaced(50.millis) *> Schedule.recurUntil[(nl.vroste.rezilience.Bulkhead.Metrics, Downloads)]((m, _) => m.inFlight == 0 && m.inQueue == 0))
                       .map(_._2)
        retry     <- cache.get(jar(1000)).either
      yield assertTrue(
        results.forall(isBusy),
        stuck.running == App.maxConcurrentJarFetches,
        drained.peak <= App.maxConcurrentJarFetches,
        drained.done < 400,
        drained.done >= App.maxQueuedJarFetches,
        retry.isRight,
      )
    },
  ).provide(Client.default, MavenCentral.MavenCentralRepo.live, Scope.default) @@ TestAspect.withLiveClock @@ TestAspect.timeout(1.minute)
