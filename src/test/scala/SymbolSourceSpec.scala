import SourceLocations.Location
import com.jamesward.zio_mavencentral.MavenCentral
import com.jamesward.zio_mavencentral.MavenCentral.{*, given}
import zio.*
import zio.test.*
import zio.test.TestAspect.*

/**
 * `get_symbol_source`: definitions located in sources ([[SourceLocations]], no network),
 * then looked up by name in real sources jars, stored in Postgres ([[SymbolSource]]):
 *
 *  - webjars-locator-lite 1.1.3: Java;
 *  - zio-cache_3 0.2.4: Scala (2-style braces), a class and its companion object;
 *  - okio-jvm 3.9.0: Kotlin multiplatform, `expect` in `commonMain`, `actual` in `jvmMain`.
 */
object SymbolSourceSpec extends ZIOSpecDefault:

  private val webjars = gav("org.webjars", "webjars-locator-lite", "1.1.3")
  private val zioCache = gav("dev.zio", "zio-cache_3", "0.2.4")
  private val okio = gav("com.squareup.okio", "okio-jvm", "3.9.0")

  private def query(g: GroupArtifactVersion, symbol: String, full: Boolean = false): MCP.SymbolSourceQuery =
    MCP.SymbolSourceQuery(g.groupId, g.artifactId, Some(g.version), symbol, Option.when(full)(true))

  private def sourceOf(g: GroupArtifactVersion, symbol: String, full: Boolean = false) =
    MCP.symbolSource(query(g, symbol, full))

  private def failureOf(g: GroupArtifactVersion, symbol: String) =
    MCP.symbolSource(query(g, symbol)).flip

  private val javaSource =
    """package p;
      |
      |/** Doc. */
      |@Deprecated
      |public class A {
      |  /** f doc */
      |  private int f, g;
      |
      |  /**
      |   * m doc
      |   */
      |  @Override
      |  public String toString() {
      |    return "a";
      |  }
      |
      |  enum E { X, Y }
      |
      |  A() {}
      |}
      |""".stripMargin

  private val scalaSource =
    """package p
      |package q
      |
      |/** Doc */
      |@deprecated("x", "1")
      |final class C(a: Int):
      |  /** m */
      |  private def m(x: Int): Int =
      |    val local = 1
      |    x + local
      |
      |  val (u, v) = (1, 2)
      |
      |object C:
      |  given Ordering[C] = ???
      |  extension (c: C) def twice: Int = 2
      |
      |enum Color:
      |  case Red, Green
      |  case Blue
      |
      |def top: Int = 1
      |""".stripMargin

  private val kotlinSource =
    """package k
      |
      |/** Doc */
      |@Suppress("x")
      |class K(val a: Int) {
      |  /** f */
      |  private fun f(): Int {
      |    fun local() = 1
      |    return local()
      |  }
      |  val p: Int get() = 1
      |  companion object {
      |    const val C = 1
      |  }
      |}
      |
      |fun top() = 1
      |typealias T = K
      |""".stripMargin

  def spec = suite("SymbolSource")(
    suite("locations (no network)")(
      test("Java: types and members, private ones too, from the doc comment to the end"):
        val found = SourceLocations.locate("p/A.java", javaSource)
        assertTrue(
          found == List(
            Location("p.A", 3, 5, 20),
            Location("p.A.f", 6, 7, 7),
            Location("p.A.g", 6, 7, 7),
            Location("p.A.toString", 9, 13, 15),
            Location("p.A.E", 17, 17, 17),
            Location("p.A.E.X", 17, 17, 17),
            Location("p.A.E.Y", 17, 17, 17),
            Location("p.A.A", 19, 19, 19),
          )
        ),

      test("Scala: nested packages, companions, patterns, extensions and enum cases; no locals or anonymous givens"):
        val found = SourceLocations.locate("p/q/C.scala", scalaSource)
        assertTrue(
          found == List(
            Location("p.q.C", 4, 6, 12),
            Location("p.q.C.m", 7, 8, 10),
            Location("p.q.C.u", 12, 12, 12),
            Location("p.q.C.v", 12, 12, 12),
            Location("p.q.C", 14, 14, 16),
            Location("p.q.C.twice", 16, 16, 16),
            Location("p.q.Color", 18, 18, 20),
            Location("p.q.Color.Red", 19, 19, 19),
            Location("p.q.Color.Green", 19, 19, 19),
            Location("p.q.Color.Blue", 20, 20, 20),
            Location("p.q.top", 22, 22, 22),
          )
        ),

      test("Kotlin: classes, members, companions and top-level declarations; no locals"):
        val found = SourceLocations.locate("k/K.kt", kotlinSource)
        assertTrue(
          found == List(
            Location("k.K", 3, 5, 15),
            Location("k.K.f", 6, 7, 10),
            Location("k.K.p", 11, 11, 11),
            Location("k.K.Companion", 12, 12, 14),
            Location("k.K.Companion.C", 13, 13, 13),
            Location("k.top", 17, 17, 17),
            Location("k.T", 18, 18, 18),
          )
        ),

      test("files that aren't Java, Scala or Kotlin, or don't parse, give nothing"):
        assertTrue(
          SourceLocations.locate("a/B.groovy", "class B {}").isEmpty,
          SourceLocations.locate("a/B.java", "class {{{").isEmpty,
        ),

      test("symbols are normalized as agents write them"):
        assertTrue(
          SymbolSource.normalize(" zio.http.SSLConfig#fromResource(String) ") == "zio.http.SSLConfig.fromResource",
          SymbolSource.normalize("a.Outer$Inner") == "a.Outer.Inner",
          SymbolSource.normalize("zio.cache.Cache$") == "zio.cache.Cache",
          SymbolSource.normalize("java.util.List<String>") == "java.util.List",
          SymbolSource.normalize("`type`") == "type",
        ),
    ),

    suite("lookup (Maven Central + Postgres)")(
      test("Java: a method with its Javadoc and annotations, and where it is"):
        for text <- sourceOf(webjars, "org.webjars.WebJarVersionLocator#path(String, String)")
        yield assertTrue(
          text.contains("1 definition in the sources of org.webjars:webjars-locator-lite:1.1.3"),
          text.contains("## org.webjars.WebJarVersionLocator.path: `org/webjars/WebJarVersionLocator.java` lines 97-"),
          text.contains("97:     /**"),
          text.contains("123:     @Nullable"),
          text.contains("124:     public String path(final String webJarName, final String filePath) {"),
          !text.contains("public String version("),
        )
      @@ MavenCentralRetry.aspect,

      test("Scala: an abstract member, and a class with its companion object"):
        for
          get   <- sourceOf(zioCache, "zio.cache.Cache.get")
          cache <- sourceOf(zioCache, "zio.cache.Cache")
        yield assertTrue(
          get.contains("1 definition"),
          get.contains("69:   def get(key: Key)(implicit trace: Trace): IO[Error, Value]"),
          cache.contains("2 definitions"),
          cache.contains("46: abstract class Cache[-Key, +Error, +Value] {"),
          cache.contains("98: object Cache {"),
        )
      @@ MavenCentralRetry.aspect,

      test("a name without its package, in another case, still matches"):
        for text <- sourceOf(zioCache, "cache#GET")
        yield assertTrue(text.contains("69:   def get(key: Key)"))
      @@ MavenCentralRetry.aspect,

      test("Kotlin multiplatform: the expect and the actual"):
        for text <- sourceOf(okio, "okio.ByteString.utf8")
        yield assertTrue(
          text.contains("`commonMain/okio/ByteString.kt`"),
          text.contains("`jvmMain/okio/ByteString.kt`"),
          text.contains("actual open fun utf8(): String = commonUtf8()"),
        )
      @@ MavenCentralRetry.aspect,

      test("a big definition is an outline unless `full`"):
        for
          short <- sourceOf(okio, "okio.Buffer")
          full  <- sourceOf(okio, "okio.Buffer", full = true)
        yield assertTrue(
          short.length <= SymbolSource.maxChars,
          short.contains("[… lines"),
          short.contains("## okio.Buffer: `jvmMain/okio/Buffer.kt`"),
          !short.contains("Not shown"),
          full.length > 30000,
          !full.contains("[… lines"),
        )
      @@ MavenCentralRetry.aspect,

      test("an unknown symbol names the closest definitions"):
        for message <- failureOf(zioCache, "zio.cache.Cache.gett")
        yield assertTrue(
          message.contains("define no `zio.cache.Cache.gett`"),
          message.contains("zio.cache.Cache.get"),
          message.contains("symbol_to_artifact"),
        )
      @@ MavenCentralRetry.aspect,

      test("a version without a sources jar says so"):
        for message <- failureOf(gav("dev.zio", "zio-cache_3", "0.0.0-nope"), "zio.cache.Cache")
        yield assertTrue(message.contains("No sources jar on Maven Central for dev.zio:zio-cache_3:0.0.0-nope"))
      @@ MavenCentralRetry.aspect,

      test("the version defaults to the latest release"):
        for
          latest <- Extractor.latest(GroupArtifact(zioCache.groupId, zioCache.artifactId))
          text   <- MCP.symbolSource(query(zioCache, "zio.cache.Cache.get").copy(version = None))
        yield assertTrue(text.contains(s"dev.zio:zio-cache_3:$latest"))
      @@ MavenCentralRetry.aspect,

      test("a blank version (MCP Inspector sends \"\") means the latest release"):
        for
          latest <- Extractor.latest(GroupArtifact(zioCache.groupId, zioCache.artifactId))
          text   <- MCP.symbolSource(query(zioCache, "zio.cache.Cache.get").copy(version = Some(Version(""))))
        yield assertTrue(text.contains(s"dev.zio:zio-cache_3:$latest"))
      @@ MavenCentralRetry.aspect,

      test("a version is located once: later lookups come from Postgres"):
        val g = gav("dev.zio", "zio-cache_3", "0.2.3")
        for
          _      <- ZIO.foreachPar(List("zio.cache.Cache", "zio.cache.Cache.get", "zio.cache.Lookup"))(sourceOf(g, _))
          _      <- sourceOf(g, "zio.cache.ScopedCache")
          counts <- ZTestLogger.logOutput.map(_.count(entry =>
                      entry.message() == "Sources located" && entry.annotations.get("gav").contains(g.toString)))
        yield assertTrue(counts == 1)
      @@ MavenCentralRetry.aspect,
    ).provide(
      LoggingClient.layer,
      MavenCentral.MavenCentralRepo.live,
      App.sourcesCacheLayer,
      PostgresContainer.freshDatabase,
      MavenCache.layer,
      SourceDocsStore.layer,
    ) @@ withLiveClock @@ timeout(5.minutes),
  )
