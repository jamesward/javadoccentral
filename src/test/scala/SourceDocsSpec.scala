import SourceDocs.{Declaration, Kind, Member}
import com.jamesward.zio_mavencentral.MavenCentral.{ArtifactId, GroupArtifactVersion, GroupId, Version}
import zio.test.*

/** The source parsers on fixed inputs: no network, no database. */
object SourceDocsSpec extends ZIOSpecDefault:

  private val javaSource =
    """package com.example.api;
      |
      |import java.util.List;
      |
      |/**
      | * Parses <b>widgets</b> from text. Use {@code Widgets.parse("a")} or see {@link Widget#name() the name}.
      | *
      | * @param <T> the widget type
      | * @since 1.2
      | */
      |@Deprecated
      |public final class Widgets<T extends Widget> extends Base implements Comparable<Widgets<T>> {
      |
      |  /** The default separator. */
      |  public static final String SEPARATOR = ",";
      |
      |  private int hidden;
      |
      |  /** Makes an empty one. */
      |  public Widgets() {}
      |
      |  /**
      |   * Parses one widget.
      |   *
      |   * @param text the text to read
      |   * @return the widget, never null
      |   * @throws IllegalArgumentException if {@code text} is blank
      |   */
      |  public static Widget parse(String text) throws IllegalArgumentException { return null; }
      |
      |  protected void reset() {}
      |
      |  void packagePrivate() {}
      |
      |  private void secret() {}
      |
      |  /** A nested option. */
      |  public enum Mode {
      |    /** Strict parsing. */ STRICT,
      |    LENIENT;
      |  }
      |
      |  private static class Hidden {}
      |}
      |
      |interface Internal {
      |  void notPublic();
      |}
      |""".stripMargin

  private val javaInterface =
    """package com.example.api;
      |
      |/** Something with a name. */
      |public interface Named {
      |  /** The name. */
      |  String name();
      |
      |  private String helper() { return ""; }
      |
      |  /** Builder for names. */
      |  class Builder {}
      |}
      |""".stripMargin

  private val scala3Source =
    """package com.example
      |package json
      |
      |import scala.util.Try
      |
      |/**
      | * A JSON value. See [[Json.Null]] and [[https://json.org the spec]].
      | *
      | * {{{
      | * Json.parse("1")
      | * }}}
      | *
      | * @tparam A unused
      | * @param raw the raw text,
      | *   which may span lines
      | */
      |sealed abstract class Json[A](raw: String) extends Product:
      |  /** The value's '''type''' name. */
      |  def typeName: String
      |
      |  /** Renders it. */
      |  final def render(indent: Int = 2): String = raw
      |
      |  private def secret: Int = 1
      |
      |  val size: Int = raw.length
      |
      |/** Constructors. */
      |object Json:
      |  /** The null value. */
      |  case object Null extends Json[Unit]("null"):
      |    def typeName = "null"
      |
      |  given ordering: Ordering[Json[?]] = Ordering.by(_.size)
      |
      |  extension (j: Json[?])
      |    /** Whether it's null. */
      |    def isNull: Boolean = j == Null
      |
      |/** A colour. */
      |enum Colour:
      |  /** Red. */
      |  case Red
      |  case Green, Blue
      |
      |/** Parses JSON text. */
      |def parse(text: String): Try[Json[?]] = ???
      |
      |private[json] def internal(): Unit = ()
      |""".stripMargin

  private val scala2Source =
    """package com.example.legacy
      |
      |/** A Scala 2 trait. */
      |trait Legacy {
      |  /** Does it, procedure-style. */
      |  def run(): Unit
      |  protected def help(x: Int) = x
      |}
      |
      |package object legacy {
      |  /** An alias. */
      |  type Id[A] = A
      |}
      |""".stripMargin

  private val kotlinSource =
    """@file:JvmName("Widgets")
      |package com.example.kt
      |
      |import kotlin.coroutines.CoroutineContext
      |
      |/**
      | * A widget. See [Gadget] and [the site](https://example.com).
      | *
      | * @param T the payload type
      | * @property name the widget's name
      | * @constructor makes one
      | */
      |public data class Widget<T : Any>(val name: String, private val secret: Int = 0) : Comparable<Widget<T>> {
      |    /** Renders it. */
      |    fun render(indent: Int = 2): String = name
      |
      |    private fun hidden() = Unit
      |    internal val internalOnly = 1
      |
      |    /** The count. */
      |    var count: Int = 0
      |        private set
      |
      |    val lazyName: String by lazy { name }
      |
      |    /** Secondary. */
      |    constructor(other: Widget<T>) : this(other.name)
      |
      |    override fun compareTo(other: Widget<T>): Int = 0
      |
      |    companion object {
      |        /** Makes the default. */
      |        fun default(): Widget<String> = Widget("x")
      |    }
      |}
      |
      |/** Something with a name. */
      |sealed interface Named {
      |    val name: String
      |    /** Nested. */
      |    class Impl(override val name: String) : Named
      |}
      |
      |/** The modes. */
      |enum class Mode { /** Strict. */ STRICT, LENIENT }
      |
      |/** A registry. */
      |object Registry
      |
      |/**
      | * Launches it.
      | *
      | * @receiver the scope
      | * @return the job
      | */
      |fun Named.launch(context: CoroutineContext, block: suspend () -> Unit): Long = 0L
      |
      |/** The answer. */
      |const val ANSWER: Int = 42
      |
      |/** Pairs of things. */
      |typealias Pairs<A> = List<Pair<A, A>>
      |
      |internal class Hidden
      |private fun alsoHidden() = Unit
      |
      |/** @suppress */
      |class Suppressed
      |""".stripMargin

  private val kotlinExpect =
    """package com.example.kt
      |
      |/** The platform clock, documented once. */
      |expect class Clock() {
      |    /** Now. */
      |    fun now(): Long
      |}
      |""".stripMargin

  private val kotlinActual =
    """package com.example.kt
      |
      |actual class Clock actual constructor() {
      |    actual fun now(): Long = System.currentTimeMillis()
      |}
      |""".stripMargin

  private def find(decls: List[Declaration], fqn: String): Option[Declaration] = decls.find(_.fqn == fqn)
  private def member(decl: Option[Declaration], name: String): Option[Member] = decl.flatMap(_.members.find(_.name == name))

  def spec = suite("SourceDocs")(
    test("Java: public types with signatures, docs and public/protected members"):
      val decls   = SourceDocs.parse("src/main/java/com/example/api/Widgets.java", javaSource)
      val widgets = find(decls, "com.example.api.Widgets")
      val parse   = member(widgets, "parse")
      val names   = widgets.toList.flatMap(_.members.map(_.name))
      assertTrue(
        decls.map(_.fqn).toSet == Set("com.example.api.Widgets", "com.example.api.Widgets.Mode"),
        widgets.exists(_.kind == Kind.Class),
        widgets.exists(_.line == 11), // the annotation starts the declaration
        widgets.exists(_.path == "src/main/java/com/example/api/Widgets.java"),
        widgets.exists(_.signature == "@Deprecated public final class Widgets<T extends Widget> extends Base implements Comparable<Widgets<T>>"),
        widgets.flatMap(_.doc).exists(d => d.contains("**widgets**") && d.contains("`Widgets.parse(\"a\")`") && d.contains("`the name`")),
        widgets.flatMap(_.doc).exists(_.contains("**Since**\n- 1.2")),
        names.toSet == Set("SEPARATOR", "Widgets", "parse", "reset"),
        member(widgets, "SEPARATOR").exists(_.signature == "public static final String SEPARATOR"),
        parse.exists(_.signature == "public static Widget parse(String text) throws IllegalArgumentException"),
        parse.exists(_.kind == Kind.Method),
        parse.flatMap(_.doc).exists(d => d.startsWith("Parses one widget.") && d.contains("**Parameters**\n- `text` the text to read") &&
          d.contains("**Returns**\n- the widget, never null") && d.contains("- `IllegalArgumentException` if `text` is blank")),
        member(find(decls, "com.example.api.Widgets.Mode"), "STRICT").flatMap(_.doc).contains("Strict parsing."),
        member(find(decls, "com.example.api.Widgets.Mode"), "LENIENT").exists(_.kind == Kind.EnumConstant),
      )
    ,
    test("Java: interface members are public unless private"):
      val decls = SourceDocs.parse("Named.java", javaInterface)
      val named = find(decls, "com.example.api.Named")
      assertTrue(
        named.exists(_.kind == Kind.Interface),
        named.toList.flatMap(_.members.map(_.name)) == List("name"),
        find(decls, "com.example.api.Named.Builder").isDefined,
      )
    ,
    test("Scala 3: classes, objects, enums, top-level defs, givens and extensions, with Scaladoc"):
      val decls = SourceDocs.parse("com/example/json/Json.scala", scala3Source)
      val json  = find(decls, "com.example.json.Json")
      val obj   = decls.filter(_.fqn == "com.example.json.Json").find(_.kind == Kind.Object)
      val cls   = decls.filter(_.fqn == "com.example.json.Json").find(_.kind == Kind.Class)
      assertTrue(
        decls.map(_.fqn).toSet == Set("com.example.json.Json", "com.example.json.Json.Null", "com.example.json.Colour", "com.example.json.parse"),
        json.isDefined,
        cls.exists(_.signature == "sealed abstract class Json[A](raw: String) extends Product"),
        cls.exists(_.line == 17),
        cls.flatMap(_.doc).exists(d => d.contains("`Json.Null`") && d.contains("[the spec](https://json.org)") && d.contains("```scala\n")),
        cls.flatMap(_.doc).exists(_.contains("- `raw` the raw text,\nwhich may span lines")),
        cls.flatMap(_.doc).exists(_.contains("**Type parameters**\n- `A` unused")),
        cls.toList.flatMap(_.members.map(_.name)) == List("typeName", "render", "size"),
        member(cls, "render").exists(_.signature == "final def render(indent: Int = 2): String"),
        member(cls, "typeName").flatMap(_.doc).contains("The value's **type** name."),
        member(cls, "size").exists(m => m.kind == Kind.Val && m.signature == "val size: Int"),
        obj.toList.flatMap(_.members.map(_.name)).contains("ordering"),
        member(obj, "isNull").flatMap(_.doc).contains("Whether it's null."),
        member(obj, "ordering").exists(_.signature == "given ordering: Ordering[Json[?]]"),
        member(find(decls, "com.example.json.Colour"), "Red").flatMap(_.doc).contains("Red."),
        member(find(decls, "com.example.json.Colour"), "Green, Blue").isDefined,
        find(decls, "com.example.json.parse").exists(d => d.kind == Kind.Def && d.signature == "def parse(text: String): Try[Json[?]]" && d.doc.contains("Parses JSON text.")),
      )
    ,
    test("Scala 2: braces, procedure-ish members, package objects"):
      val decls  = SourceDocs.parse("Legacy.scala", scala2Source)
      val legacy = find(decls, "com.example.legacy.Legacy")
      assertTrue(
        legacy.exists(l => l.kind == Kind.Trait && l.signature == "trait Legacy" && l.doc.contains("A Scala 2 trait.")),
        legacy.toList.flatMap(_.members.map(_.name)) == List("run", "help"),
        member(find(decls, "com.example.legacy.legacy"), "Id").exists(m => m.kind == Kind.Type && m.doc.contains("An alias.")),
      )
    ,
    test("HTML pages: doc markdown renders, but its raw HTML is escaped and script links are dropped"):
      val html = SourceDocsPages.markdownHtml("Use **this**.\n\n<script>alert(1)</script>\n\nSee [x](javascript:alert(1)) and [ok](https://example.com).")
      val hostile = Declaration(
        "com.example.Evil", Kind.Class, "class Evil<img src=x onerror=alert(1)>", "Evil.java", 1,
        Some("<iframe src=\"https://evil.example\"></iframe>"),
        List(Member(Kind.Method, "<b>m</b>", "void m()", 2, None)),
      )
      val page = SourceDocsPages.declaration(GroupArtifactVersion(GroupId("com.example"), ArtifactId("evil"), Version("1.0")), hostile).encode.toString
      assertTrue(
        html.contains("<strong>this</strong>"),
        !html.contains("<script"),
        html.contains("&lt;script&gt;"),
        !html.contains("href=\"javascript:"),
        html.contains("<a rel=\"nofollow\" href=\"\">x</a>"),
        html.contains("<a rel=\"nofollow\" href=\"https://example.com\">ok</a>"),
        !page.contains("<img"),
        !page.contains("<iframe"),
        !page.contains("<b>m</b>"),
        page.contains("class Evil&lt;img src=x onerror=alert(1)&gt;"),
      )
    ,
    test("Kotlin: classes, objects, enums, top-level functions and type aliases, with KDoc"):
      val decls  = SourceDocs.parse("commonMain/com/example/kt/Widget.kt", kotlinSource)
      val widget = find(decls, "com.example.kt.Widget")
      val names  = widget.toList.flatMap(_.members.map(_.name))
      assertTrue(
        decls.map(_.fqn).toSet == Set(
          "com.example.kt.Widget", "com.example.kt.Widget.Companion", "com.example.kt.Named", "com.example.kt.Named.Impl",
          "com.example.kt.Mode", "com.example.kt.Registry", "com.example.kt.launch", "com.example.kt.ANSWER", "com.example.kt.Pairs",
        ),
        widget.exists(w => w.kind == Kind.Class && w.line == 13),
        widget.exists(_.signature == "public data class Widget<T : Any>(val name: String, private val secret: Int = 0) : Comparable<Widget<T>>"),
        widget.flatMap(_.doc).exists(d => d.startsWith("A widget. See `Gadget` and [the site](https://example.com).") &&
          d.contains("**Properties**\n- `name` the widget's name") && d.contains("**Constructor**\n- makes one")),
        names == List("render", "count", "lazyName", "Widget", "compareTo"),
        member(widget, "render").exists(m => m.kind == Kind.Fun && m.signature == "fun render(indent: Int = 2): String" && m.doc.contains("Renders it.")),
        member(widget, "count").exists(m => m.kind == Kind.Var && m.signature == "var count: Int"),
        member(widget, "lazyName").exists(_.signature == "val lazyName: String"),
        member(widget, "Widget").exists(m => m.kind == Kind.Constructor && m.signature == "constructor(other: Widget<T>) : this(other.name)"),
        member(find(decls, "com.example.kt.Widget.Companion"), "default").flatMap(_.doc).contains("Makes the default."),
        find(decls, "com.example.kt.Named").exists(n => n.kind == Kind.Interface && n.signature == "sealed interface Named"),
        find(decls, "com.example.kt.Mode").exists(m => m.kind == Kind.Enum && m.members.map(_.name) == List("STRICT", "LENIENT")),
        member(find(decls, "com.example.kt.Mode"), "STRICT").flatMap(_.doc).contains("Strict."),
        find(decls, "com.example.kt.Registry").exists(_.kind == Kind.Object),
        find(decls, "com.example.kt.launch").exists(l => l.kind == Kind.Fun &&
          l.signature == "fun Named.launch(context: CoroutineContext, block: suspend () -> Unit): Long" &&
          l.doc.exists(d => d.contains("**Receiver**\n- the scope") && d.contains("**Returns**\n- the job"))),
        find(decls, "com.example.kt.ANSWER").exists(a => a.kind == Kind.Val && a.signature == "const val ANSWER: Int"),
        find(decls, "com.example.kt.Pairs").exists(p => p.kind == Kind.Type && p.signature == "typealias Pairs<A> = List<Pair<A, A>>"),
      )
    ,
    test("Kotlin multiplatform: the documented expect wins over its undocumented actual"):
      val decls = SourceDocs.parseAll(List("jvmMain/com/example/kt/Clock.kt" -> kotlinActual, "commonMain/com/example/kt/Clock.kt" -> kotlinExpect))
      val clock = find(decls, "com.example.kt.Clock")
      assertTrue(
        decls.count(_.fqn == "com.example.kt.Clock") == 1,
        clock.exists(_.path == "commonMain/com/example/kt/Clock.kt"),
        clock.flatMap(_.doc).contains("The platform clock, documented once."),
        member(clock, "now").flatMap(_.doc).contains("Now."),
      )
    ,
    test("signatures: comments are stripped, string literals kept"):
      val kotlin = SourceDocs.parse("Init.kt",
        """package splitties.init
          |
          |/** Starts it. */
          |@Keep // Needed because there's no default R8/proguard rules for App Startup Initializers.
          |@Suppress("unused") // False positive.
          |class AppCtxInitializer(val url: String = "http://example.com/*x*/") : Initializer<AppCtxInitializer> {
          |    /* block */ fun create(context: Context /* the context */): AppCtxInitializer = this
          |}
          |""".stripMargin)
      val java = SourceDocs.parse("Widget.java",
        """package com.example;
          |
          |@Deprecated // old
          |public class Widget {
          |  public void go(/* nothing */) {}
          |}
          |""".stripMargin)
      val scala = SourceDocs.parse("Widget.scala",
        """package com.example
          |
          |@deprecated("old", "1.0") // really old
          |class Widget(/* outer /* nested */ still */ x: Int = 1)
          |""".stripMargin)
      assertTrue(
        SourceDocs.oneLine("@Keep // a\n@Suppress(\"a//b\") /* c /* nested */ d */ class X('/')") == "@Keep @Suppress(\"a//b\") class X('/')",
        kotlin.headOption.map(_.signature).contains(
          "@Keep @Suppress(\"unused\") class AppCtxInitializer(val url: String = \"http://example.com/*x*/\") : Initializer<AppCtxInitializer>"),
        kotlin.headOption.flatMap(_.members.headOption).map(_.signature).contains("fun create(context: Context ): AppCtxInitializer"),
        java.headOption.map(_.signature).contains("@Deprecated public class Widget"),
        java.headOption.flatMap(_.members.headOption).map(_.signature).contains("public void go()"),
        scala.headOption.map(_.signature).contains("@deprecated(\"old\", \"1.0\") class Widget( x: Int = 1)"),
      )
    ,
    test("pages fit a phone: a viewport, and break hints after the separators of long names"):
      val page = UI.page("kotlinx.coroutines.launch", UI.breakable("org.jetbrains:kotlinx/core")).encode.toString
      assertTrue(
        page.contains("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"/>"),
        page.contains("<h1>kotlinx.<wbr/>coroutines.<wbr/>launch</h1>"),
        page.contains("org.<wbr/>jetbrains:<wbr/>kotlinx/<wbr/>core"),
        UI.breakable("").encode.toString.isEmpty,
        UI.breakable("<b>.x").encode.toString == "&lt;b&gt;.<wbr/>x",
      )
    ,
    test("files that aren't Java, Scala or Kotlin, or don't parse, give nothing"):
      assertTrue(
        SourceDocs.parse("module-info.java", "module foo {}").isEmpty,
        SourceDocs.parse("build.gradle.kts", "plugins { }").isEmpty,
        SourceDocs.parse("Broken.java", "public class {{{").isEmpty,
        SourceDocs.parse("Broken.scala", "class ((((").isEmpty,
      )
  )
