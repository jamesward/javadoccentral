import com.jamesward.zio_mavencentral.MavenCentral.Version
import zio.test.*
import zio.*

/**
 * Pure (no database, no network) tests for the query handling behind
 * `search_artifacts`, `symbol_to_artifact` and `list_javadoc_symbols`.
 * The cases come from agent evals where these tools returned nothing and the
 * agent retried the same kind of query dozens of times. The database-backed
 * behavior is in SymbolIndexSpec.
 */
object SearchQuerySpec extends ZIOSpecDefault:

  private def content(fqn: String) = Extractor.Content(fqn.replace('.', '/') + ".html", false, fqn, "", "", "")

  override def spec = suite("search query handling")(

    test("version-like tokens"):
      assertTrue(
        List("3", "3.0", "3.0.0", "2.1.0-m1", "v1.2", "2.18.8").forall(SymbolSearch.isVersionToken),
        List("jackson", "databind", "spring-ai", "zio_3", "openai").forall(!SymbolSearch.isVersionToken(_)),
      )
    ,
    test("containing patterns: parts in order, LIKE wildcards escaped"):
      assertTrue(
        SymbolIndex.containsPattern("JevJudge").contains("%JevJudge%"),
        SymbolIndex.containsPattern(" Foo  Bar ").contains("%Foo%Bar%"),
        SymbolIndex.containsPattern("100%_done\\").contains("%100\\%\\_done\\\\%"),
        SymbolIndex.containsPattern("   ").isEmpty,
      )
    ,
    test("only symbol-like names are indexed"):
      assertTrue(
        List("com.example.Foo", "Foo", "zio.ZIO$", "com.example.Outer.Builder", "zio.ZIO.<*>").forall(SymbolIndex.indexable),
        List("", "index-all", "allclasses-frame", ".zio-mavencentral", "a/b", "a b").forall(!SymbolIndex.indexable(_)),
      )
    ,
    test("a version supersedes the indexed one only when it is newer or the same"):
      assertTrue(
        SymbolIndex.supersedes(Version("1.0"), None),
        SymbolIndex.supersedes(Version("2.0"), Some(Version("1.10"))),
        SymbolIndex.supersedes(Version("1.10"), Some(Version("1.9"))),
        SymbolIndex.supersedes(Version("1.0"), Some(Version("1.0"))),
        !SymbolIndex.supersedes(Version("1.9"), Some(Version("1.10"))),
      )
    ,
    test("DATABASE_URL is converted to JDBC, requiring TLS unless the URL says otherwise"):
      assertTrue(
        Db.parse("postgres://u:p%40ss@host.example:5433/db") == Right(Db.Jdbc("jdbc:postgresql://host.example:5433/db?sslmode=require", "u", "p@ss")),
        Db.parse("postgresql://u:p@localhost/db?sslmode=disable") == Right(Db.Jdbc("jdbc:postgresql://localhost:5432/db?sslmode=disable", "u", "p")),
        Db.parse("redis://u:p@host/db").isLeft,
        Db.parse("postgres://host/db").isLeft,
      )
    ,
    test("filterContents narrows by fqn, case-insensitively, requiring every term"):
      val all = Set(
        content("tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator"),
        content("tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator.Builder"),
        content("tools.jackson.databind.jsontype.PolymorphicTypeValidator"),
        content("tools.jackson.databind.ObjectMapper"),
      )
      assertTrue(
        Extractor.filterContents(all, Some("polymorphictypevalidator")).size == 3,
        Extractor.filterContents(all, Some("Basic builder")).map(_.fqn) == Set("tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator.Builder"),
        Extractor.filterContents(all, None).map(_.fqn) == all.map(_.fqn),
        Extractor.filterContents(all, Some("  ")).map(_.fqn) == all.map(_.fqn),
        Extractor.filterContents(all, Some("NoSuchType")).isEmpty,
      )
    ,
    test("listing: whole when small or `full`, else shorter in steps, saying what was left out"):
      def sym(fqn: String, kind: String, signature: String = "") =
        Extractor.Content(fqn.replace('.', '/') + ".html", false, fqn, signature, kind, "")
      val sig    = "x" * 200
      // 30 types in 3 packages, each with 20 members whose signatures are long
      val types  = for p <- List("a.one", "a.two", "b"); t <- 1 to 10 yield sym(s"$p.T$t", if t % 2 == 0 then "trait" else "class", "T")
      val all    = (types ++ types.flatMap(t => (1 to 20).map(m => sym(s"${t.fqn}.m$m", "def", sig)))).toSet
      val budget = 20000
      val whole     = Extractor.listing(all, None, full = true, budget)
      val small     = Extractor.listing(all, Some("a.one.T1.m1"), full = false, budget)
      val unsigned  = Extractor.listing(all, Some("a.one"), full = false, 30000)
      val typesOnly = Extractor.listing(all, None, full = false, budget)
      val packages  = Extractor.listing(all, None, full = false, 2000)
      val cut       = Extractor.listing(all, None, full = false, 350)
      val counts    = Extractor.listing(all, None, full = false, 300)
      assertTrue(
        whole.complete, whole.note.isEmpty, whole.symbols.size == all.size, whole.symbols.map(_.fqn) == whole.symbols.map(_.fqn).sorted,
        // a filter that leaves little is listed whole, with signatures
        small.complete, small.symbols.map(_.fqn) == List("a.one.T1.m1", "a.one.T1.m10", "a.one.T1.m11", "a.one.T1.m12",
          "a.one.T1.m13", "a.one.T1.m14", "a.one.T1.m15", "a.one.T1.m16", "a.one.T1.m17", "a.one.T1.m18", "a.one.T1.m19"),
        small.symbols.forall(_.`type` == sig),
        // too big with signatures: every symbol, members too, without signatures
        !unsigned.complete, unsigned.symbols.size == 10 + 200, unsigned.symbols.forall(_.`type`.isEmpty),
        unsigned.note.exists(_.contains("without its signature")),
        // too big even without signatures: the types only
        !typesOnly.complete, typesOnly.symbols.size == 30, typesOnly.symbols.forall(_.kind != "def"),
        typesOnly.note.exists(n => n.contains("600 members") && n.contains("`filter`") && n.contains("`full: true`")),
        // then a package per entry, naming its types, top-level first, once each
        !packages.complete, packages.symbols.map(_.fqn) == List("a.one", "a.two", "b"), packages.symbols.forall(_.kind == "package"),
        packages.symbols.head.`type`.startsWith("T1, T10, T2"),
        // then as many of each package's type names as fit
        !cut.complete, cut.symbols.size == 3, cut.symbols.forall(_.`type`.contains("more")),
        // then a count of each package's types
        !counts.complete, counts.symbols.map(_.`type`).forall(_ == "10 types"),
        counts.note.exists(_.contains("how many types")),
      )
    ,
    test("listing: a filter whose terms don't all match lists any term's matches, and an empty one says so"):
      val all = Set(content("ox.raceSuccess"), content("ox.raceEither"), content("ox.timeout"), content("ox.par"), content("ox.supervised"))
      val any     = Extractor.listing(all, Some("ox.race ox.par ox.timeout"), full = false)
      val both    = Extractor.listing(all, Some("ox race"), full = false)
      val none    = Extractor.listing(all, Some("NoSuchType"), full = false)
      val noneOf  = Extractor.listing(all, Some("foo bar"), full = false)
      val unknown = Extractor.listing(all, None, full = false)
      assertTrue(
        any.symbols.map(_.fqn) == List("ox.par", "ox.raceEither", "ox.raceSuccess", "ox.timeout"), any.complete,
        any.note.exists(n => n.contains("all of \"ox.race\", \"ox.par\", \"ox.timeout\"") && n.contains("any of them")),
        // terms that all match somewhere keep requiring every term, without a note
        both.symbols.map(_.fqn) == List("ox.raceEither", "ox.raceSuccess"), both.note.isEmpty,
        none.symbols.isEmpty, none.note.exists(_.contains("contains \"nosuchtype\"")),
        noneOf.symbols.isEmpty, noneOf.note.exists(_.contains("any of \"foo\", \"bar\"")),
        unknown.note.isEmpty,
      )
    ,
    test("a type's package is its leading lower-case segments"):
      assertTrue(
        Extractor.packageOf("kyo.HttpClient") == "kyo",
        Extractor.packageOf("kyo.HttpClient.Config") == "kyo",
        Extractor.packageOf("zio.http.codec.HttpCodec") == "zio.http.codec",
        Extractor.packageOf("tools.jackson.databind") == "tools.jackson",
        Extractor.packageOf("Top") == "",
      )
    ,
    test("selectLines narrows a source file to numbered lines by range and/or grep"):
      val text = "package a\n\nclass Foo:\n  def apply(x: Int) = x\n  def bar = 1\n"
      def select(start: Option[Int] = None, end: Option[Int] = None, grep: Option[String] = None) =
        Extractor.selectLines("a/Foo.scala", text, start, end, grep)
      assertTrue(
        select() == Right(text),
        select(grep = Some("")) == Right(text),
        select(Some(3), Some(4)) == Right("Lines 3-4 of 5 in a/Foo.scala:\n3: class Foo:\n4:   def apply(x: Int) = x"),
        select(start = Some(4), end = Some(99)) == Right("Lines 4-5 of 5 in a/Foo.scala:\n4:   def apply(x: Int) = x\n5:   def bar = 1"),
        select(grep = Some("DEF \\w+")) == Right("2 lines match `DEF \\w+` in a/Foo.scala (5 lines):\n4:   def apply(x: Int) = x\n5:   def bar = 1"),
        // Not a valid regex, so matched literally.
        select(grep = Some("apply(")) == Right("1 line matches `apply(` in a/Foo.scala (5 lines):\n4:   def apply(x: Int) = x"),
        select(Some(1), Some(3), Some("def")) == Right("No lines match `def` in a/Foo.scala (lines 1-3) (5 lines)."),
        select(start = Some(6)) == Left(Extractor.LineRangeError("a/Foo.scala", 5, Some(6), None)),
        select(Some(4), Some(2)).isLeft,
        select(start = Some(0)).isLeft,
      )
    ,
    test("selectLines stops a grep that backtracks without end, and refuses an overlong one"):
      // `(.*.){10}#` on an ordinary line ran for over 40 s, on a thread nothing could interrupt.
      val text = (1 to 50).map(i => s"  public static final String CONSTANT_$i = \"some value of a constant\";").mkString("\n")
      for
        (took, slow) <- ZIO.succeed(Extractor.selectLines("a/Foo.java", text, None, None, Some("(.*.){10}#"))).timed
        long          = Extractor.selectLines("a/Foo.java", text, None, None, Some("a" * (Extractor.maxGrepChars + 1)))
      yield assertTrue(
        slow == Left(Extractor.GrepError("a/Foo.java", "(.*.){10}#", tooLong = false)),
        took < Extractor.grepBudget + 2.seconds,
        long == Left(Extractor.GrepError("a/Foo.java", "a" * (Extractor.maxGrepChars + 1), tooLong = true)),
      )
    @@ TestAspect.withLiveClock
  )
