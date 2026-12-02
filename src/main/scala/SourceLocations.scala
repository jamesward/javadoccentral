import com.github.javaparser.ast.Node
import com.github.javaparser.ast.body.*

import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

/**
 * Where each definition of a source file is, for `get_symbol_source`: its fully-qualified
 * name and its lines, from its doc comment (and annotations) to its end.
 *
 * Unlike [[SourceDocs]] this keeps every definition, private ones too (an agent reading a
 * dependency wants the helper a public method calls), down to members: methods, fields,
 * constructors, enum constants, Scala `def`/`val`/`type`/`given`, Kotlin `fun`/properties.
 * Local definitions (inside a body) are left out. The same parsers run, parse-only, so the
 * same limits apply: see [[SourceDocs]]. Bump [[version]] when the output changes, so
 * stored locations are computed again.
 */
object SourceLocations:

  val version: Int = 1

  /** At most this many definitions per version. */
  val maxDefinitions: Int = 100000

  /**
   * A definition in a file, on 1-based lines: `startLine` is its doc comment's or first
   * annotation's line, `nameLine` the line that names it (its signature), `endLine` its last.
   */
  case class Location(fqn: String, startLine: Int, nameLine: Int, endLine: Int) derives CanEqual

  /** The file's definitions; nothing if it isn't Java, Scala or Kotlin, or doesn't parse. */
  def locate(path: String, text: String): List[Location] =
    try
      SourceDocs.language(path) match
        case Some(SourceDocs.Language.Java)   => locateJava(text)
        case Some(SourceDocs.Language.Scala)  => locateScala(path, text)
        case Some(SourceDocs.Language.Kotlin) => KotlinSource.locate(path, text)
        case None                             => Nil
    catch
      case _: StackOverflowError          => Nil
      case scala.util.control.NonFatal(_) => Nil

  /** Every file's definitions, with the file's path, at most [[maxDefinitions]]. */
  def locateAll(files: Iterable[(String, String)]): List[(String, Location)] =
    files.iterator.flatMap((path, text) => locate(path, text).map(path -> _)).take(maxDefinitions).toList

  private def qualified(owner: String, name: String): String =
    if owner.isEmpty then name else s"$owner.$name"

  // ---- Java ----

  private def locateJava(text: String): List[Location] =
    SourceDocs.javaParser.parse(text).getResult.toScala.toList.flatMap: unit =>
      val pkg = unit.getPackageDeclaration.toScala.map(_.getNameAsString).getOrElse("")
      unit.getTypes.asScala.toList.flatMap(javaType(pkg, _))

  private def javaLocation(fqn: String, node: Node, name: Node): Option[Location] =
    for
      begin <- node.getBegin.toScala
      end   <- node.getEnd.toScala
    yield
      val start = node.getComment.toScala.flatMap(_.getBegin.toScala).fold(begin.line)(_.line.min(begin.line))
      Location(fqn, start, name.getBegin.toScala.fold(begin.line)(_.line), end.line)

  private def javaType(owner: String, td: TypeDeclaration[?]): List[Location] =
    val fqn = qualified(owner, td.getNameAsString)
    val constants = td match
      case e: EnumDeclaration => e.getEntries.asScala.toList.flatMap(c => javaLocation(qualified(fqn, c.getNameAsString), c, c.getName))
      case _                  => Nil
    javaLocation(fqn, td, td.getName).toList ++ constants ++ td.getMembers.asScala.toList.flatMap(javaMember(fqn, _))

  private def javaMember(owner: String, body: BodyDeclaration[?]): List[Location] =
    body match
      case t: TypeDeclaration[?]          => javaType(owner, t)
      case m: MethodDeclaration           => javaLocation(qualified(owner, m.getNameAsString), m, m.getName).toList
      case c: ConstructorDeclaration      => javaLocation(qualified(owner, c.getNameAsString), c, c.getName).toList
      case a: AnnotationMemberDeclaration => javaLocation(qualified(owner, a.getNameAsString), a, a.getName).toList
      case f: FieldDeclaration            =>
        f.getVariables.asScala.toList.flatMap(v => javaLocation(qualified(owner, v.getNameAsString), f, v))
      case _ => Nil

  // ---- Scala ----

  private def locateScala(path: String, text: String): List[Location] =
    SourceDocs.parseScalaSource(path, text).toList.flatMap: source =>
      val docs = docStarts(source)
      source.stats.flatMap(scalaStat("", docs, _))

  /** The 0-based line of the `/** */` comment just before a tree, by the tree's start offset. */
  private def docStarts(source: scala.meta.Source): Map[Int, Int] =
    source.tokens.foldLeft((Map.empty[Int, Int], Option.empty[Int])):
      case ((found, _), c: scala.meta.tokens.Token.Comment) if c.text.startsWith("/**") => (found, Some(c.pos.startLine))
      case ((found, pending), t) if t.text.isBlank => (found, pending)
      case ((found, pending), t) => (pending.fold(found)(line => found.updated(t.start, line)), None)
    ._1

  private def scalaLocation(fqn: String, tree: scala.meta.Tree, name: scala.meta.Tree, docs: Map[Int, Int]): Location =
    val start = docs.get(tree.pos.start).fold(tree.pos.startLine)(_.min(tree.pos.startLine))
    Location(fqn, start + 1, name.pos.startLine + 1, tree.pos.endLine + 1)

  private def patternNames(pats: List[scala.meta.Pat]): List[scala.meta.Term.Name] =
    import scala.meta.XtensionCollectionLikeUI
    pats.flatMap(_.collect { case scala.meta.Pat.Var(name) => name })

  private def scalaStat(owner: String, docs: Map[Int, Int], stat: scala.meta.Stat): List[Location] =
    import scala.meta.*
    def one(name: Name)  = List(scalaLocation(qualified(owner, name.value), stat, name, docs))
    def template(name: Name, templ: Template) =
      val fqn = qualified(owner, name.value)
      scalaLocation(fqn, stat, name, docs) :: templ.body.stats.flatMap(scalaStat(fqn, docs, _))
    stat match
      case p: Pkg          => p.body.stats.flatMap(scalaStat(qualified(owner, p.ref.syntax), docs, _))
      case o: Pkg.Object   => template(o.name, o.templ)
      case c: Defn.Class   => template(c.name, c.templ)
      case t: Defn.Trait   => template(t.name, t.templ)
      case o: Defn.Object  => template(o.name, o.templ)
      case e: Defn.Enum    => template(e.name, e.templ)
      case d: Defn.Def     => one(d.name)
      case d: Decl.Def     => one(d.name)
      case m: Defn.Macro   => one(m.name)
      case t: Defn.Type    => one(t.name)
      case t: Decl.Type    => one(t.name)
      case c: Defn.EnumCase => one(c.name)
      case c: Defn.RepeatedEnumCase => c.cases.map(n => scalaLocation(qualified(owner, n.value), stat, n, docs))
      case g: Defn.Given if !g.name.value.isEmpty      => one(g.name)
      case g: Defn.GivenAlias if !g.name.value.isEmpty => one(g.name)
      case v: Defn.Val => patternNames(v.pats).map(n => scalaLocation(qualified(owner, n.value), stat, n, docs))
      case v: Defn.Var => patternNames(v.pats).map(n => scalaLocation(qualified(owner, n.value), stat, n, docs))
      case v: Decl.Val => patternNames(v.pats).map(n => scalaLocation(qualified(owner, n.value), stat, n, docs))
      case v: Decl.Var => patternNames(v.pats).map(n => scalaLocation(qualified(owner, n.value), stat, n, docs))
      case e: Defn.ExtensionGroup => e.body match
        case b: Term.Block => b.stats.flatMap(scalaStat(owner, docs, _))
        case s: Stat       => scalaStat(owner, docs, s)
      case _ => Nil
