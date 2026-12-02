import SourceDocs.{Declaration, Kind, Member}
import org.jetbrains.kotlin.cli.FrontendConfigurationKeysKt
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.compiler.{EnvironmentConfigFiles, KotlinCoreEnvironment}
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.config.{CommonConfigurationKeysKt, CompilerConfiguration}
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.*

import scala.jdk.CollectionConverters.*

/**
 * Kotlin declarations for [[SourceDocs]], read with the Kotlin compiler's own parser
 * (`kotlin-compiler-embeddable`'s PSI, as ktfmt and ktlint use it).
 *
 * Parsing only: nothing is resolved, analysed or compiled, and the extension storage is
 * empty, so no compiler plugin loads. Types in signatures are as written in the source.
 * The parser environment is built once (~0.5 s, ~10 MB of heap, ~3,500 classes) and kept;
 * a file parses in about a millisecond. Parsing is serialized: PSI isn't documented as
 * safe to build concurrently, and `SourceDocsStore` parses one version at a time anyway.
 *
 * The environment API isn't a stable public API (2.4 started requiring the extension
 * storage), so keep the compiler version pinned and `SourceDocsSpec` covering this.
 */
object KotlinSource:

  private lazy val factory: KtPsiFactory =
    val configuration = CompilerConfiguration()
    CommonConfigurationKeysKt.setMessageCollector(configuration, MessageCollector.Companion.getNONE)
    // An empty extension storage: no compiler plugins are registered or loaded.
    FrontendConfigurationKeysKt.setExtensionsStorage(configuration, CompilerPluginRegistrar.ExtensionStorage())
    // Lives as long as the app: the environment is reused for every file.
    val environment = KotlinCoreEnvironment.createForProduction(Disposer.newDisposable().nn, configuration, EnvironmentConfigFiles.JVM_CONFIG_FILES)
    KtPsiFactory(environment.getProject, false)

  def parse(path: String, text: String): List[Declaration] =
    val file = factory.synchronized(factory.createFile(path.replace('/', '_'), text))
    val lines = LineIndex(text)
    val pkg   = file.getPackageFqName.asString
    file.getDeclarations.asScala.toList.flatMap(topLevel(path, pkg, lines, _))

  /** Every definition's location, for [[SourceLocations]]: private ones and members too. */
  def locate(path: String, text: String): List[SourceLocations.Location] =
    val file  = factory.synchronized(factory.createFile(path.replace('/', '_'), text))
    val lines = LineIndex(text)
    file.getDeclarations.asScala.toList.flatMap(location(file.getPackageFqName.asString, lines, _))

  private def location(owner: String, lines: LineIndex, declaration: KtDeclaration): List[SourceLocations.Location] =
    val range = declaration.getTextRange
    def here(n: String) =
      val nameOffset = declaration match
        case named: KtNamedDeclaration => Option(named.getNameIdentifier).fold(start(declaration))(_.getTextRange.getStartOffset)
        case other                     => start(other)
      SourceLocations.Location(
        if owner.isEmpty then n else s"$owner.$n",
        lines.lineOf(range.getStartOffset),
        lines.lineOf(nameOffset),
        lines.lineOf((range.getEndOffset - 1).max(range.getStartOffset)),
      )
    declaration match
      case c: KtClassOrObject =>
        name(c).toList.flatMap: n =>
          val loc = here(n)
          loc :: c.getDeclarations.asScala.toList.flatMap(location(loc.fqn, lines, _))
      case _: (KtNamedFunction | KtProperty | KtTypeAlias) => name(declaration).toList.map(here)
      case _ => Nil

  /** Line numbers (1-based) for offsets into a file's text. */
  private final class LineIndex(text: String):
    private val starts: Array[Int] = (0 +: text.indices.filter(text.charAt(_) == '\n').map(_ + 1)).toArray
    def lineOf(offset: Int): Int =
      val i = java.util.Arrays.binarySearch(starts, offset)
      if i >= 0 then i + 1 else -i - 1

  private def visible(declaration: KtModifierListOwner): Boolean =
    !declaration.hasModifier(KtTokens.PRIVATE_KEYWORD) && !declaration.hasModifier(KtTokens.INTERNAL_KEYWORD)

  /** KDoc's `@suppress` hides a declaration from the docs. */
  private def suppressed(declaration: KtDeclaration): Boolean =
    Option(declaration.getDocComment).exists(_.getText.nn.contains("@suppress"))

  private def doc(declaration: KtDeclaration): Option[String] =
    Option(declaration.getDocComment).flatMap(k => SourceDocs.renderKdoc(k.getText.nn))

  /** Where the declaration's own text starts: after its doc comment, which PSI keeps inside it. */
  private def start(declaration: KtDeclaration): Int =
    Option(declaration.getDocComment).fold(declaration.getTextRange.getStartOffset): kdoc =>
      val text = declaration.getContainingFile.getText.nn
      val end  = declaration.getTextRange.getEndOffset
      (kdoc.getTextRange.getEndOffset until end).find(i => !text.charAt(i).isWhitespace).getOrElse(end)

  /** The declaration as written, from after its doc comment up to `end` (its body). */
  private def header(declaration: KtDeclaration, end: Int): String =
    val text = declaration.getContainingFile.getText.nn
    SourceDocs.oneLine(text.substring(start(declaration), end.max(start(declaration))).nn.trim.stripSuffix("=").stripSuffix("{").trim)

  private def endOf(element: PsiElement | Null, otherwise: Int): Int =
    Option(element).fold(otherwise)(_.getTextRange.getStartOffset)

  private def signature(declaration: KtDeclaration): String =
    val end = declaration.getTextRange.getEndOffset
    declaration match
      case c: KtClassOrObject   => header(c, endOf(c.getBody, end))
      case f: KtNamedFunction   => header(f, endOf(f.getBodyExpression, end))
      case c: KtSecondaryConstructor => header(c, endOf(c.getBodyExpression, end))
      case p: KtProperty =>
        val bodies = List(p.getInitializer, p.getDelegate) ++ p.getAccessors.asScala
        header(p, bodies.flatMap(Option(_)).map(_.getTextRange.getStartOffset).minOption.getOrElse(end)).stripSuffix("by").trim
      case other => header(other, end)

  private def name(declaration: KtDeclaration): Option[String] =
    declaration match
      case o: KtObjectDeclaration if o.isCompanion && o.getName == null => Some("Companion")
      case other                                                        => Option(other.getName)

  private def kind(c: KtClassOrObject): Kind =
    c match
      case k: KtClass if k.isInterface  => Kind.Interface
      case k: KtClass if k.isEnum       => Kind.Enum
      case k: KtClass if k.isAnnotation => Kind.Annotation
      case _: KtObjectDeclaration       => Kind.Object
      case _                            => Kind.Class

  private def topLevel(path: String, pkg: String, lines: LineIndex, declaration: KtDeclaration): List[Declaration] =
    def fqn(n: String) = if pkg.isEmpty then n else s"$pkg.$n"
    declaration match
      case c: KtClassOrObject => classLike(path, pkg, lines, c)
      // Top-level functions, properties and type aliases are symbols of their package.
      case other =>
        member(lines, other).map(m => Declaration(fqn(m.name), m.kind, m.signature, path, m.line, m.doc, Nil))

  private def classLike(path: String, owner: String, lines: LineIndex, c: KtClassOrObject): List[Declaration] =
    name(c).filter(_ => visible(c) && !suppressed(c)).toList.flatMap: n =>
      val fqn      = if owner.isEmpty then n else s"$owner.$n"
      val children = c.getDeclarations.asScala.toList
      val members  = children.flatMap(member(lines, _))
      val nested   = children.flatMap:
        case _: KtEnumEntry     => Nil // a member (an enum constant), not a type of its own
        case k: KtClassOrObject => classLike(path, fqn, lines, k)
        case _                  => Nil
      Declaration(fqn, kind(c), signature(c), path, lines.lineOf(start(c)), doc(c), members.take(SourceDocs.maxMembers)) :: nested

  private def member(lines: LineIndex, declaration: KtDeclaration): List[Member] =
    def one(kind: Kind) =
      name(declaration).filter(_ => visible(declaration) && !suppressed(declaration)).toList
        .map(n => Member(kind, n, signature(declaration), lines.lineOf(start(declaration)), doc(declaration)))
    declaration match
      case _: KtEnumEntry            => one(Kind.EnumConstant)
      case _: KtNamedFunction        => one(Kind.Fun)
      case p: KtProperty             => one(if p.isVar then Kind.Var else Kind.Val)
      case _: KtTypeAlias            => one(Kind.Type)
      case _: KtSecondaryConstructor => one(Kind.Constructor)
      case _                         => Nil
