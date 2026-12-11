import com.jamesward.zio_mavencentral.JarCache
import com.jamesward.zio_mavencentral.MavenCentral.*
import nl.vroste.rezilience.Bulkhead
import zio.*
import zio.http.Client
import zio.test.*

import java.io.{ByteArrayOutputStream, File}
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.{ZipEntry, ZipOutputStream}

/**
 * A jar is the publisher's: anyone can publish one to Maven Central. These check that what a
 * hostile jar controls (an entry's claimed size, how its doc comments are shaped) costs
 * bounded memory and time. On one dyno that exits on `OutOfMemoryError`, an unbounded read
 * was a restart on demand, and a slow parse held the one parse permit.
 */
object UntrustedJarSpec extends ZIOSpecDefault:

  private val gav = GroupArtifactVersion(GroupId("com.example"), ArtifactId("bomb"), Version("1.0.0"))

  /** 2 MB of one byte: deflates to a few KB. */
  private val inflated = 2 * 1024 * 1024

  /**
   * A jar whose `bomb.html` inflates to [[inflated]] bytes while its central directory claims
   * 10, beside an honest `ok.html`. `ZipFile` trusts the central directory for the size and
   * inflates until the deflate stream ends.
   */
  private def bombJar: Array[Byte] =
    val bytes = ByteArrayOutputStream()
    val out   = ZipOutputStream(bytes)
    out.putNextEntry(ZipEntry("ok.html"))
    out.write("<html>ok</html>".getBytes)
    out.closeEntry()
    out.putNextEntry(ZipEntry("bomb.html"))
    out.write(Array.fill[Byte](inflated)('a'.toByte))
    out.closeEntry()
    out.close()
    val jar = bytes.toByteArray
    // Each central directory header: signature PK\1\2, uncompressed size at offset 24, name length
    // at 28, name at 46.
    val buffer = ByteBuffer.wrap(jar).nn.order(ByteOrder.LITTLE_ENDIAN).nn
    (0 until jar.length - 46).foreach: i =>
      if buffer.getInt(i) == 0x02014b50 then
        val nameLength = buffer.getShort(i + 28).toInt
        if String(jar, i + 46, nameLength) == "bomb.html" then buffer.putInt(i + 24, 10)
    jar

  private val javadocCache: ZIO[Scope, Nothing, Extractor.JavadocCache] =
    val download: (GroupArtifactVersion, File) => ZIO[Client & MavenCentralRepo, JarCache.DownloadError, JarMeta] =
      (_, target) => ZIO.attemptBlockingIO(Files.write(target.toPath, bombJar)).orDie.as(JarMeta(None, None))
    for
      dir    <- ZIO.attemptBlockingIO(Files.createTempDirectory("untrusted-jar-spec").nn.toFile).orDie
      cache  <- JarCache.make(dir, download, label = "javadoc")
      misses <- Bulkhead.make(maxInFlightCalls = 2, maxQueueing = 2)
    yield Extractor.JavadocCache(cache, misses)

  private def tooBig(result: Either[Any, Any]): Boolean =
    result.left.exists:
      case _: JarCache.UpstreamCorruptError => true
      case _                                => false

  def spec = suite("Untrusted jars")(
    test("an entry that inflates past its claimed size is cut off, not read whole") {
      ZIO.scoped:
        for
          cache    <- javadocCache
          handle   <- cache.get(gav)
          claimed  <- handle.entrySize("bomb.html")
          read     <- Extractor.readEntryBytes(handle, "bomb.html", 64 * 1024).either
          ok       <- Extractor.readEntryText(handle, "ok.html", 64 * 1024)
          // The file-serving path reads entries claiming up to 1 MB whole.
          served   <- Extractor.javadocEntry(gav, "bomb.html").provideSome[Client & MavenCentralRepo](ZLayer.succeed(cache)).either
          okServed <- Extractor.javadocEntry(gav, "ok.html").provideSome[Client & MavenCentralRepo](ZLayer.succeed(cache))
        yield assertTrue(
          claimed.contains(10L),
          tooBig(read),
          ok == "<html>ok</html>",
          tooBig(served),
          okServed match
            case Extractor.Entry.InMemory(bytes) => bytes.size == 15
            case _                               => false
        )
      .provide(Client.default, MavenCentralRepo.live)
    },
    test("a Scaladoc link opener followed by a long run of spaces renders in linear time") {
      val comment = "/** See [[a" + " " * 30000 + " */"
      for
        (took, rendered) <- ZIO.succeed(SourceDocs.renderScaladoc(comment)).timed
      yield assertTrue(took < 2.seconds, rendered.isDefined)
    },
    test("a tag with thousands of continuation lines renders in linear time") {
      val comment = "/**\n * Text.\n * @param x first\n" + (" * more\n" * 30000) + " */"
      for
        (took, rendered) <- ZIO.succeed(SourceDocs.renderScaladoc(comment)).timed
      yield assertTrue(took < 2.seconds, rendered.exists(_.contains("`x` first\nmore")))
    },
    test("Scaladoc links still render") {
      val rendered = SourceDocs.renderScaladoc("/** Uses [[zio.ZIO]] and [[https://zio.dev the site]], [[Foo  label ]]. */")
      assertTrue(rendered.contains("Uses `zio.ZIO` and [the site](https://zio.dev), `label`."))
    },
    test("a field declaring many variables shares one rendered comment") {
      val doc   = "/** " + ("Long text. " * 1500) + "*/"
      val names = (1 to 3000).map(i => s"f$i").mkString(", ")
      val java  = s"package p;\npublic class C {\n  $doc\n  public int $names;\n}\n"
      for
        (took, parsed) <- ZIO.succeed(SourceDocs.parse("p/C.java", java)).timed
        members         = parsed.flatMap(_.members)
      yield assertTrue(
        took < 5.seconds,
        members.size == SourceDocs.maxMembers,
        members.flatMap(_.doc).distinct.size == 1,
        members.forall(_.doc.exists(d => d eq members.head.doc.get)),
      )
    },
  ) @@ TestAspect.withLiveClock
