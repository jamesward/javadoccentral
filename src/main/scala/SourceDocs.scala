import com.github.javaparser.{JavaParser, ParserConfiguration}
import com.github.javaparser.ast.{Modifier, Node}
import com.github.javaparser.ast.body.*
import com.github.javaparser.ast.nodeTypes.NodeWithJavadoc
import com.github.javaparser.javadoc.{Javadoc, JavadocBlockTag}
import com.github.javaparser.javadoc.description.{JavadocDescription, JavadocInlineTag, JavadocSnippet}
import dev.kreuzberg.htmltomarkdown.HtmlToMarkdown
import zio.json.*

import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

/**
 * API docs read straight from a library's source, for versions that publish no javadoc
 * jar or an empty one: each public type with its doc comment and its public members.
 *
 * Only parsers run (JavaParser for `.java`, scalameta for `.scala`, the Kotlin compiler's
 * PSI parser for `.kt`, see [[KotlinSource]]): nothing is compiled, resolved, or executed,
 * so a malicious sources jar can at most cost parse time, which the limits below bound.
 * The output is plain data, stored by
 * [[SourceDocsStore]] so a version is parsed once; bump [[parserVersion]] when the output
 * changes, so stored results are parsed again.
 */
object SourceDocs:

  // 2: Kotlin (versions stored with 0 declarations by version 1 are read again).
  // 3: comments stripped from signatures.
  val parserVersion: Int = 3

  // JavaParser's Java enums, compared under strictEquality.
  private given keywordEq: CanEqual[Modifier.Keyword, Modifier.Keyword] = CanEqual.derived
  private given blockTagEq: CanEqual[JavadocBlockTag.Type, JavadocBlockTag.Type] = CanEqual.derived
  private given inlineTagEq: CanEqual[JavadocInlineTag.Type, JavadocInlineTag.Type] = CanEqual.derived

  /** Files bigger than this are skipped (generated tables, not API). */
  val maxFileBytes: Long = 512 * 1024
  /** At most this many declarations per version, and members per declaration. */
  val maxDeclarations: Int = 20000
  val maxMembers: Int = 2000
  /** Longer doc comments and signatures are cut. */
  private val maxDocChars = 20000
  /**
   * Doc comments are cut to this many characters before they're rendered: the comment is the
   * publisher's, and rendering does more than linear work on some input (a `[[` link
   * followed by thousands of spaces; a `@tag` with thousands of continuation lines), all
   * under the one parse permit. [[maxDocChars]] only cut the output.
   */
  private val maxRawDocChars = 2 * maxDocChars
  private val maxSignatureChars = 1000

  enum Kind derives CanEqual, JsonCodec:
    case Class, Interface, Enum, Record, Annotation, Trait, Object, Type, Def, Fun, Val, Var, Given, Constructor, Method, Field, EnumConstant

  /** A member of a declaration: a method, field, constructor, enum constant, `def`, `val`... */
  case class Member(kind: Kind, name: String, signature: String, line: Int, doc: Option[String]) derives JsonCodec

  /** A documented top-level or nested declaration, found at `path`:`line` of the sources jar. */
  case class Declaration(fqn: String, kind: Kind, signature: String, path: String, line: Int, doc: Option[String], members: List[Member]) derives JsonCodec

  enum Language derives CanEqual:
    case Java, Scala, Kotlin

  def language(path: String): Option[Language] =
    if path.endsWith("module-info.java") || path.endsWith("package-info.java") then None
    else if path.endsWith(".java") then Some(Language.Java)
    else if path.endsWith(".scala") then Some(Language.Scala)
    else if path.endsWith(".kt") then Some(Language.Kotlin)
    else None

  /** A file's declarations; nothing if it isn't Java, Scala or Kotlin, or doesn't parse. A
   *  pathologically nested file can overflow the parser's stack: that file is skipped too. */
  def parse(path: String, text: String): List[Declaration] =
    try
      language(path) match
        case Some(Language.Java)   => parseJava(path, text)
        case Some(Language.Scala)  => parseScala(path, text)
        case Some(Language.Kotlin) => KotlinSource.parse(path, text)
        case None                  => Nil
    catch
      case _: StackOverflowError => Nil
      case scala.util.control.NonFatal(_) => Nil

  /** A declaration's key within its version: the fqn, with `$` for a Scala object, which can
   *  share its companion class's fqn (as Scaladoc names their pages). */
  def id(declaration: Declaration): String =
    if declaration.kind == Kind.Object then declaration.fqn + "$" else declaration.fqn

  /** The `link` an agent passes back to read a declaration's page. */
  val linkPrefix = "source-docs/"
  def link(id: String): String = linkPrefix + id
  def idOf(link: String): Option[String] =
    Option.when(link.startsWith(linkPrefix))(link.stripPrefix(linkPrefix)).filter(!_.isEmpty)

  /**
   * All of a version's declarations, one per [[id]], at most [[maxDeclarations]]. A
   * cross-built or multiplatform jar can hold a declaration several times (`jvm/` and `js/`;
   * Kotlin's `expect` in `commonMain` and its `actual`s): the first documented copy wins,
   * usually the `expect`, since `actual`s rarely repeat the docs.
   */
  def parseAll(files: Iterable[(String, String)]): List[Declaration] =
    distinct(files.iterator.flatMap(parse).toList)

  /** The files' declarations, in order, before [[distinct]]: for parsing a jar a batch of files at a time. */
  def parseFiles(files: Iterable[(String, String)]): List[Declaration] =
    files.iterator.flatMap(parse).toList

  /** [[parseAll]]'s choice among every file's declarations (see there). */
  def distinct(all: List[Declaration]): List[Declaration] =
    val documented = all.filter(_.doc.isDefined).groupBy(id).view.mapValues(_.head).toMap
    all.distinctBy(id).map(d => documented.getOrElse(id(d), d)).take(maxDeclarations)

  // ---- markdown ----

  private def fence(path: String): String =
    if path.endsWith(".scala") then "scala" else if path.endsWith(".kt") then "kotlin" else "java"

  private def kindName(kind: Kind): String =
    kind match
      case Kind.EnumConstant => "enum constant"
      case other             => other.toString.toLowerCase.nn

  /** One declaration's page, for `get_javadoc_symbol`. */
  def renderDeclaration(coordinates: String, d: Declaration): String =
    val lang = fence(d.path)
    val header =
      s"# ${kindName(d.kind)} ${d.fqn}\n\n" +
        s"From the sources of $coordinates, which publishes no usable javadoc jar: `${d.path}` line ${d.line} " +
        "(read it with get_source_file).\n\n" +
        s"```$lang\n${d.signature}\n```\n" +
        d.doc.fold("")(doc => s"\n$doc\n")
    val members =
      if d.members.isEmpty then ""
      else "\n## Members\n" + d.members.map: m =>
        s"\n### ${m.name}\n\n```$lang\n${m.signature}\n```\n" + m.doc.fold("")(doc => s"\n$doc\n")
      .mkString
    header + members

  /** What [[renderIndex]] needs of a declaration. */
  case class Summary(id: String, fqn: String, kind: Kind, signature: String)

  /** At most this many declarations are listed on the index; more lists packages only. */
  private val indexListLimit = 300

  private def packageOf(fqn: String): String =
    val dot = fqn.lastIndexOf('.')
    if dot < 0 then "(root)" else fqn.substring(0, dot)

  /** The version's overview, for `get_javadoc_index`. */
  def renderIndex(coordinates: String, summaries: List[Summary]): String =
    val byPackage = summaries.groupBy(s => packageOf(s.fqn)).toList.sortBy(_._1)
    val intro =
      s"# $coordinates\n\nThis version publishes no usable javadoc jar, so these docs are read from its " +
        s"sources jar: ${summaries.size} declarations in ${byPackage.size} packages. Pass a `link` to " +
        "get_javadoc_symbol to read one.\n"
    if summaries.size <= indexListLimit then
      intro + byPackage.map: (pkg, in) =>
        s"\n## $pkg\n\n" + in.sortBy(_.fqn).map(s => s"- [${s.fqn}](${link(s.id)}) (${kindName(s.kind)})").mkString("\n") + "\n"
      .mkString
    else
      intro + "\nToo many to list here: use list_javadoc_symbols with a `filter` (e.g. a package or class name).\n\n" +
        "## Packages\n\n" + byPackage.map((pkg, in) => s"- $pkg (${in.size})").mkString("\n") + "\n"

  // ---- shared ----

  private val whitespace = "\\s+".r

  /** A signature on one line, without comments. Shared with [[KotlinSource]]. */
  def oneLine(text: String): String =
    val flat = whitespace.replaceAllIn(stripComments(text).trim, " ")
    if flat.length <= maxSignatureChars then flat else flat.take(maxSignatureChars) + " …"

  /**
   * `text` without its `//` and `/* */` comments, which signatures sliced from the source
   * can hold (between annotations, say); once on one line, a `//` would read as hiding the
   * rest. String literals (`"…"`, `'…'`, `"""…"""`) are kept as they are, so a default of
   * `"http://x"` survives, and block comments nest, as in Scala and Kotlin.
   */
  def stripComments(text: String): String =
    val out = StringBuilder()
    def skipLine(i: Int): Int =
      val end = text.indexOf('\n', i)
      if end < 0 then text.length else end
    def skipBlock(i: Int, depth: Int): Int =
      if i >= text.length then i
      else if text.startsWith("*/", i) then (if depth == 1 then i + 2 else skipBlock(i + 2, depth - 1))
      else if text.startsWith("/*", i) then skipBlock(i + 2, depth + 1)
      else skipBlock(i + 1, depth)
    def skipString(i: Int, quote: Char): Int =
      if i >= text.length then i
      else if text.charAt(i) == '\\' then skipString(i + 2, quote)
      else if text.charAt(i) == quote then i + 1
      else skipString(i + 1, quote)
    @scala.annotation.tailrec
    def loop(i: Int): Unit =
      if i < text.length then
        if text.startsWith("//", i) then
          out.append(' '); loop(skipLine(i))
        else if text.startsWith("/*", i) then
          out.append(' '); loop(skipBlock(i + 2, 1))
        else if text.startsWith("\"\"\"", i) then
          val close = text.indexOf("\"\"\"", i + 3)
          val end   = if close < 0 then text.length else close + 3
          out.append(text.substring(i, end)); loop(end)
        else if text.charAt(i) == '"' || text.charAt(i) == '\'' then
          val end = skipString(i + 1, text.charAt(i)).min(text.length)
          out.append(text.substring(i, end)); loop(end)
        else
          out.append(text.charAt(i)); loop(i + 1)
    loop(0)
    out.toString

  private def capDoc(doc: String): Option[String] =
    val trimmed = doc.trim
    if trimmed.isEmpty then None
    else Some(if trimmed.length <= maxDocChars then trimmed else trimmed.take(maxDocChars) + "\n\n…")

  private def htmlToMarkdown(html: String): String =
    if !html.contains('<') && !html.contains('&') then html
    else Option(HtmlToMarkdown.convert(html).content()).getOrElse(html)

  private def escapeHtml(text: String): String =
    text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

  /** `Foo#bar(int) the label` → `the label`; `Foo#bar(int)` → `Foo.bar(int)`. */
  private def linkText(content: String): String =
    val trimmed = content.trim
    val space   = trimmed.indexOf(' ')
    if space > 0 then trimmed.substring(space + 1).trim
    else trimmed.stripPrefix("#").replace('#', '.')

  private def section(title: String, items: Seq[String]): String =
    if items.isEmpty then "" else s"\n\n**$title**\n" + items.map(i => s"- $i").mkString("\n")

  // ---- Java (JavaParser) ----

  def javaParser: JavaParser =
    // A parser per call: JavaParser instances aren't thread-safe. No symbol solver is
    // configured, so nothing outside the file is looked up.
    JavaParser(ParserConfiguration().setLanguageLevel(ParserConfiguration.LanguageLevel.BLEEDING_EDGE))

  def parseJava(path: String, text: String): List[Declaration] =
    javaParser.parse(text).getResult.toScala.toList.flatMap: unit =>
      val pkg = unit.getPackageDeclaration.toScala.map(_.getNameAsString).getOrElse("")
      unit.getTypes.asScala.toList.flatMap(javaType(path, pkg, _, topLevel = true, inInterface = false))

  private def line(node: Node): Int =
    node.getBegin.toScala.map(_.line).getOrElse(0)

  /** Public, or protected (inherited by subclasses); implicitly public in an interface or annotation. */
  private def javaVisible(modifiers: Iterable[Modifier], inInterface: Boolean, topLevel: Boolean): Boolean =
    val keywords = modifiers.map(_.getKeyword)
    keywords.exists(_ == Modifier.Keyword.PUBLIC) ||
      (!topLevel && keywords.exists(_ == Modifier.Keyword.PROTECTED)) ||
      (inInterface && !keywords.exists(_ == Modifier.Keyword.PRIVATE))

  private def javaType(path: String, owner: String, td: TypeDeclaration[?], topLevel: Boolean, inInterface: Boolean): List[Declaration] =
    if !javaVisible(td.getModifiers.asScala, inInterface, topLevel) then Nil
    else
      val fqn = if owner.isEmpty then td.getNameAsString else s"$owner.${td.getNameAsString}"
      val kind = td match
        case c: ClassOrInterfaceDeclaration if c.isInterface => Kind.Interface
        case _: EnumDeclaration       => Kind.Enum
        case _: RecordDeclaration     => Kind.Record
        case _: AnnotationDeclaration => Kind.Annotation
        case _                        => Kind.Class
      val memberOfInterface = kind == Kind.Interface || kind == Kind.Annotation
      val bodies = td.getMembers.asScala.toList
      val members = javaEnumConstants(td) ++ bodies.flatMap(javaMember(_, memberOfInterface))
      val nested  = bodies.collect { case t: TypeDeclaration[?] => t }
        .flatMap(javaType(path, fqn, _, topLevel = false, inInterface = memberOfInterface))
      Declaration(fqn, kind, javaTypeSignature(td), path, line(td), javaDoc(td), members.take(maxMembers)) :: nested

  private def javaEnumConstants(td: TypeDeclaration[?]): List[Member] =
    td match
      case e: EnumDeclaration =>
        e.getEntries.asScala.toList.map(c => Member(Kind.EnumConstant, c.getNameAsString, c.getNameAsString, line(c), javaDoc(c)))
      case _ => Nil

  /** The type's header as written (annotations, modifiers, type parameters, extends /
   *  implements / permits), without its body or doc comment. */
  private def javaTypeSignature(td: TypeDeclaration[?]): String =
    val header = td.clone().nn
    header.removeComment()
    header.getMembers.clear()
    header match
      case e: EnumDeclaration => e.getEntries.clear()
      case _                  => ()
    val text  = header.toString
    val brace = text.lastIndexOf('{')
    oneLine(if brace > 0 then text.substring(0, brace) else text)

  private def javaMember(body: BodyDeclaration[?], inInterface: Boolean): List[Member] =
    body match
      case m: MethodDeclaration if javaVisible(m.getModifiers.asScala, inInterface, topLevel = false) =>
        List(Member(Kind.Method, m.getNameAsString, oneLine(m.getDeclarationAsString(true, true, true)), line(m), javaDoc(m)))
      case c: ConstructorDeclaration if javaVisible(c.getModifiers.asScala, inInterface, topLevel = false) =>
        List(Member(Kind.Constructor, c.getNameAsString, oneLine(c.getDeclarationAsString(true, true, true)), line(c), javaDoc(c)))
      case f: FieldDeclaration if javaVisible(f.getModifiers.asScala, inInterface, topLevel = false) =>
        val modifiers = f.getModifiers.asScala.map(_.getKeyword.asString).mkString(" ")
        // `int a, b, c;` shares one comment: render it once, not once per variable (a
        // 20,000-character comment on 2,000 variables was 40 MB of copies).
        val doc = javaDoc(f)
        f.getVariables.asScala.iterator.take(maxMembers).toList.map: v =>
          Member(Kind.Field, v.getNameAsString, oneLine(s"$modifiers ${v.getTypeAsString} ${v.getNameAsString}"), line(f), doc)
      case a: AnnotationMemberDeclaration =>
        List(Member(Kind.Method, a.getNameAsString, oneLine(s"${a.getTypeAsString} ${a.getNameAsString}()"), line(a), javaDoc(a)))
      case _ => Nil

  private def javaDoc(node: NodeWithJavadoc[?]): Option[String] =
    node.getJavadocComment.toScala.flatMap: comment =>
      val content = comment.getContent.nn
      val javadoc =
        if content.length <= maxRawDocChars then comment.parse()
        else com.github.javaparser.StaticJavaParser.parseJavadoc(content.take(maxRawDocChars), comment.isMarkdownComment)
      renderJavadoc(javadoc.nn)

  private def renderJavadoc(javadoc: Javadoc): Option[String] =
    val tags   = javadoc.getBlockTags.asScala.toList
    def named(t: JavadocBlockTag.Type) =
      tags.filter(_.getType == t).map(tag => s"`${tag.getName.toScala.getOrElse("")}` ${describe(tag.getContent)}".trim)
    def plain(t: JavadocBlockTag.Type) =
      tags.filter(_.getType == t).map(tag => describe(tag.getContent)).filter(!_.isEmpty)
    capDoc(
      describe(javadoc.getDescription) +
        section("Parameters", named(JavadocBlockTag.Type.PARAM)) +
        section("Returns", plain(JavadocBlockTag.Type.RETURN)) +
        section("Throws", named(JavadocBlockTag.Type.THROWS) ++ named(JavadocBlockTag.Type.EXCEPTION)) +
        section("Deprecated", plain(JavadocBlockTag.Type.DEPRECATED)) +
        section("Since", plain(JavadocBlockTag.Type.SINCE)) +
        section("See", plain(JavadocBlockTag.Type.SEE))
    )

  /** A javadoc description (HTML with inline tags) as markdown. */
  private def describe(description: JavadocDescription): String =
    val html = description.getElements.asScala.map:
      case snippet: JavadocSnippet => snippet.toText
      case tag: JavadocInlineTag =>
        tag.getType match
          case JavadocInlineTag.Type.CODE | JavadocInlineTag.Type.LITERAL =>
            s"<code>${escapeHtml(tag.getContent.trim)}</code>"
          case JavadocInlineTag.Type.LINK | JavadocInlineTag.Type.LINKPLAIN | JavadocInlineTag.Type.VALUE =>
            s"<code>${escapeHtml(linkText(tag.getContent))}</code>"
          case _ => escapeHtml(tag.getContent.trim)
      case other => other.toText
    .mkString
    htmlToMarkdown(html).trim

  // ---- Scala (scalameta) ----

  /** Scala 3 first (it also reads most Scala 2), then Scala 2.13 and 2.12 syntax. */
  private val scalaDialects = List(scala.meta.dialects.Scala3, scala.meta.dialects.Scala213Source3, scala.meta.dialects.Scala212)

  def parseScala(path: String, text: String): List[Declaration] =
    parseScalaSource(path, text).toList.flatMap: source =>
      val docs = ScalaDocComments(source)
      source.stats.flatMap(scalaStat(path, "", docs, _))

  /** The file's syntax tree, in the first dialect that parses it. Shared with [[SourceLocations]]. */
  def parseScalaSource(path: String, text: String): Option[scala.meta.Source] =
    val input = scala.meta.Input.VirtualFile(path, text)
    scalaDialects.iterator
      .map(dialect => scala.meta.parsers.Parse.parseSource(input, dialect))
      .collectFirst { case scala.meta.parsers.Parsed.Success(source) => source }

  /** Doc comments by the start offset of the definition they precede. */
  private final class ScalaDocComments(source: scala.meta.Source):
    private val byStart: Map[Int, String] =
      val tokens = source.tokens.toVector
      tokens.indices.foldLeft((Map.empty[Int, String], Option.empty[String])):
        case ((found, pending), i) =>
          tokens(i) match
            case c: scala.meta.tokens.Token.Comment if c.text.startsWith("/**") => (found, Some(c.text))
            case t if t.text.isBlank                                           => (found, pending)
            case t => (pending.fold(found)(doc => found.updated(t.start, doc)), None)
      ._1

    def at(tree: scala.meta.Tree): Option[String] =
      byStart.get(tree.pos.start).flatMap(renderScaladoc)

  private def scalaVisible(mods: List[scala.meta.Mod]): Boolean =
    !mods.exists:
      case _: scala.meta.Mod.Private => true
      case _                         => false

  private def scalaStat(path: String, owner: String, docs: ScalaDocComments, stat: scala.meta.Stat): List[Declaration] =
    import scala.meta.*
    def fqn(name: String) = if owner.isEmpty then name else s"$owner.$name"
    stat match
      case p: Pkg =>
        p.body.stats.flatMap(scalaStat(path, fqn(p.ref.syntax), docs, _))
      case o: Pkg.Object =>
        scalaTemplate(path, fqn(o.name.value), Kind.Object, o, o.templ, docs)
      case c: Defn.Class if scalaVisible(c.mods)  => scalaTemplate(path, fqn(c.name.value), Kind.Class, c, c.templ, docs)
      case t: Defn.Trait if scalaVisible(t.mods)  => scalaTemplate(path, fqn(t.name.value), Kind.Trait, t, t.templ, docs)
      case o: Defn.Object if scalaVisible(o.mods) => scalaTemplate(path, fqn(o.name.value), Kind.Object, o, o.templ, docs)
      case e: Defn.Enum if scalaVisible(e.mods)   => scalaTemplate(path, fqn(e.name.value), Kind.Enum, e, e.templ, docs)
      // Top-level definitions (Scala 3) are symbols of their package.
      case other =>
        scalaMember(docs, other).map(m => Declaration(fqn(m.name), m.kind, m.signature, path, m.line, m.doc, Nil))

  private def scalaTemplate(path: String, fqn: String, kind: Kind, defn: scala.meta.Tree, templ: scala.meta.Template, docs: ScalaDocComments): List[Declaration] =
    val stats   = templ.body.stats
    val members = stats.flatMap(scalaMember(docs, _))
    val nested  = stats.flatMap:
      case member @ (_: scala.meta.Defn.Class | _: scala.meta.Defn.Trait | _: scala.meta.Defn.Object | _: scala.meta.Defn.Enum) =>
        scalaStat(path, fqn, docs, member)
      case _ => Nil
    Declaration(fqn, kind, scalaTemplateSignature(defn, templ), path, defn.pos.startLine + 1, docs.at(defn), members.take(maxMembers)) :: nested

  /** The definition as written up to its body: `final class Foo[A](a: A) extends Bar`. */
  private def scalaTemplateSignature(defn: scala.meta.Tree, templ: scala.meta.Template): String =
    val text  = defn.pos.input.text
    val body  = templ.body.pos
    val end   = if body.end > body.start then body.start else defn.pos.end
    oneLine(text.substring(defn.pos.start, end).nn.stripSuffix(":").stripSuffix("{"))

  /** Text from the definition's start to `end` (its body), without a trailing `=`. */
  private def scalaHeader(tree: scala.meta.Tree, end: Int): String =
    oneLine(tree.pos.input.text.substring(tree.pos.start, end).nn.trim.stripSuffix("="))

  private def scalaMember(docs: ScalaDocComments, stat: scala.meta.Stat): List[SourceDocs.Member] =
    import scala.meta.*
    def member(kind: Kind, name: String, signature: String) =
      List(SourceDocs.Member(kind, name, signature, stat.pos.startLine + 1, docs.at(stat)))
    stat match
      case d: Defn.Def if scalaVisible(d.mods)  => member(Kind.Def, d.name.value, scalaHeader(d, d.body.pos.start))
      case d: Decl.Def if scalaVisible(d.mods)  => member(Kind.Def, d.name.value, oneLine(d.syntax))
      case v: Defn.Val if scalaVisible(v.mods)  => member(Kind.Val, v.pats.map(_.syntax).mkString(", "), scalaHeader(v, v.rhs.pos.start))
      case v: Decl.Val if scalaVisible(v.mods)  => member(Kind.Val, v.pats.map(_.syntax).mkString(", "), oneLine(v.syntax))
      case v: Defn.Var if scalaVisible(v.mods)  => member(Kind.Var, v.pats.map(_.syntax).mkString(", "), oneLine(v.syntax.takeWhile(_ != '=')))
      case t: Defn.Type if scalaVisible(t.mods) => member(Kind.Type, t.name.value, oneLine(t.syntax))
      case t: Decl.Type if scalaVisible(t.mods) => member(Kind.Type, t.name.value, oneLine(t.syntax))
      case g: Defn.Given if scalaVisible(g.mods) =>
        member(Kind.Given, g.name.syntax, scalaHeader(g, g.templ.body.pos.start).stripSuffix("with"))
      case g: Defn.GivenAlias if scalaVisible(g.mods) => member(Kind.Given, g.name.syntax, scalaHeader(g, g.body.pos.start))
      case c: Defn.EnumCase           => member(Kind.EnumConstant, c.name.value, oneLine(c.syntax))
      case c: Defn.RepeatedEnumCase   => member(Kind.EnumConstant, c.cases.map(_.value).mkString(", "), oneLine(c.syntax))
      case e: Defn.ExtensionGroup     => e.body match
        case b: Term.Block => b.stats.flatMap(scalaMember(docs, _))
        case s: Stat       => scalaMember(docs, s)
      case _ => Nil

  // ---- Scaladoc ----

  // A link's target can't hold `[`, and its label must start with a non-space: otherwise
  // `\s+` and the label overlap, and a `[[a` followed by n spaces and no `]]` backtracked
  // n² steps (8,000 spaces: 0.56 s), under the one parse permit. Bounded lengths keep a run
  // of `[[` linear too.
  private val wikiLink   = "\\[\\[([^\\]\\s\\[]{1,500})(?:\\s{1,100}([^\\]\\s][^\\]]{0,500}))?\\]\\]".r
  private val tagLine    = "^@(\\w+)\\s*(.*)$".r
  private val docPrefix  = "^\\s*\\*\\s?".r

  /** A `/** ... */` comment as markdown: wiki syntax, `[[links]]` and `@tags`. */
  /** A `/** ... */` comment's text and its `@tag`s, each tag with its continuation lines. */
  private def docTags(comment: String): (String, Vector[(String, String)]) =
    val body  = comment.take(maxRawDocChars).stripPrefix("/**").stripSuffix("*/")
    val lines = body.linesIterator.map(l => docPrefix.replaceFirstIn(l, "")).toList
    // A tag's lines are collected and joined once: appending each continuation line to the
    // tag's text so far copied it every line (quadratic in a long tag).
    val (text, tags) = lines.foldLeft((Vector.empty[String], Vector.empty[(String, Vector[String])])):
      case ((text, tags), l) =>
        l.trim match
          case tagLine(tag, rest)              => (text, tags :+ (tag -> Vector(rest)))
          case more if tags.nonEmpty           => (text, tags.init :+ (tags.last._1 -> (tags.last._2 :+ more)))
          case _                               => (text :+ l, tags)
    (text.mkString("\n"), tags.map((tag, parts) => tag -> parts.filter(!_.isEmpty).mkString("\n").trim))

  /** `@param name text` as "`name` text". */
  private def namedTag(value: String): String =
    val space = value.indexOf(' ')
    if space < 0 then s"`$value`" else s"`${value.substring(0, space)}` ${value.substring(space + 1)}"

  private val kdocLink = "\\[([^\\]\\[]+)\\](?!\\()".r

  /**
   * A KDoc comment as markdown. KDoc already is markdown; only its `[Symbol]` links (which
   * point at declarations, not URLs) become code, and its `@tags` sections, as for Scaladoc.
   */
  def renderKdoc(comment: String): Option[String] =
    val (text, tags) = docTags(comment)
    def markup(s: String) = kdocLink.replaceAllIn(s, m => scala.util.matching.Regex.quoteReplacement(s"`${m.group(1)}`").nn).trim
    def all(tag: String)   = tags.collect { case (t, v) if t == tag => markup(v) }
    def named(tag: String) = all(tag).map(namedTag)
    capDoc(
      markup(text) +
        section("Receiver", all("receiver")) +
        section("Parameters", named("param")) +
        section("Properties", named("property")) +
        section("Constructor", all("constructor")) +
        section("Returns", all("return")) +
        section("Throws", named("throws") ++ named("exception")) +
        section("Samples", all("sample").map(s => s"`$s`")) +
        section("Since", all("since")) +
        section("See", all("see"))
    )

  def renderScaladoc(comment: String): Option[String] =
    val (text, tags) = docTags(comment)
    def all(tag: String)   = tags.collect { case (t, v) if t == tag => scaladocMarkup(v) }
    def named(tag: String) = all(tag).map(namedTag)
    capDoc(
      scaladocMarkup(text) +
        section("Type parameters", named("tparam")) +
        section("Parameters", named("param")) +
        section("Returns", all("return")) +
        section("Throws", named("throws")) +
        section("Note", all("note")) +
        section("Example", all("example")) +
        section("Deprecated", all("deprecated")) +
        section("Since", all("since")) +
        section("See", all("see"))
    )

  private def scaladocMarkup(text: String): String =
    val code = text.replace("{{{", "\n```scala\n").replace("}}}", "\n```\n")
    val links = wikiLink.replaceAllIn(code, m =>
      val target = m.group(1).nn
      val label  = Option(m.group(2)).map(_.trim)
      val md =
        if target.startsWith("http://") || target.startsWith("https://") then s"[${label.getOrElse(target)}]($target)"
        else s"`${label.getOrElse(target)}`"
      scala.util.matching.Regex.quoteReplacement(md).nn
    )
    links.replace("'''", "**").replace("''", "*").trim
