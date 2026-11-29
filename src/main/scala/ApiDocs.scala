import SourceDocs.Summary
import com.jamesward.zio_mavencentral.MavenCentral
import com.jamesward.zio_mavencentral.MavenCentral.{GroupArtifactVersion, MavenCentralRepo}
import zio.*
import zio.http.Client

/**
 * Where a version's API docs come from, as a [[StateMachine]]: its javadoc jar when that
 * lists symbols, else its sources jar read by [[SourceDocs]] (stored by [[SourceDocsStore]]).
 * {{{
 * Request ──▶ FromJavadoc                       (the javadoc jar lists symbols)
 *    └──▶ Unusable(no jar | empty jar) ──▶ FromSources    (Java / Scala declarations)
 *                                     └──▶ Undocumented   (no sources jar, or none in it)
 * }}}
 * Maven Central being unreachable or busy fails the run (`Extractor.JarError`); a missing
 * jar doesn't, it's a state.
 */
object ApiDocs:

  type Env = Extractor.JavadocCache & SourceDocsStore.Env

  /** Why the javadoc jar can't be used. */
  enum Absence derives CanEqual:
    /** No javadoc jar is published (or the version doesn't exist). */
    case NoJar(error: MavenCentral.NotFoundError)
    /** The javadoc jar lists no symbols (e.g. it holds only a manifest). */
    case Empty

  /** A version whose docs to find: the machine's input. */
  case class Request(gav: GroupArtifactVersion)
  private case class Unusable(gav: GroupArtifactVersion, absence: Absence)

  case class FromJavadoc private[ApiDocs] (gav: GroupArtifactVersion, contents: ::[Extractor.Content])
  case class FromSources private[ApiDocs] (gav: GroupArtifactVersion, declarations: ::[Summary])
  case class Undocumented private[ApiDocs] (gav: GroupArtifactVersion, absence: Absence)

  type Outcome = FromJavadoc | FromSources | Undocumented

  private def javadoc(request: Request): ZIO[Env, Extractor.JarError, FromJavadoc | Unusable] =
    val gav = request.gav
    Extractor.javadocContents(gav).map(_.toList).foldZIO(
      {
        case notFound: MavenCentral.NotFoundError => ZIO.succeed(Unusable(gav, Absence.NoJar(notFound)))
        case other                                => ZIO.fail(other)
      },
      {
        case first :: rest => ZIO.succeed(FromJavadoc(gav, ::(first, rest)))
        case Nil           => ZIO.succeed(Unusable(gav, Absence.Empty))
      },
    )

  private def sources(unusable: Unusable): ZIO[Env, Extractor.JarError, FromSources | Undocumented] =
    SourceDocsStore.parsed(unusable.gav).map:
      case Some(first :: rest) => FromSources(unusable.gav, ::(first, rest))
      case _                   => Undocumented(unusable.gav, unusable.absence)

  val machine: StateMachine[Env, Extractor.JarError, Request, Outcome] =
    StateMachine.step(javadoc)
      .on[Unusable, FromJavadoc](StateMachine.step(sources))
      .named("api-docs")

  def run(gav: GroupArtifactVersion): ZIO[Env, Extractor.JarError, Outcome] =
    machine.run(Request(gav)).mapError(_.error)

  private def coordinates(gav: GroupArtifactVersion): String =
    s"${gav.groupId}:${gav.artifactId}:${gav.version}"

  private def content(summary: Summary): Extractor.Content =
    Extractor.Content(SourceDocs.link(summary.id), false, summary.fqn, summary.signature, summary.kind.toString.toLowerCase.nn, "")

  /** The version's documented symbols, from its javadoc jar or else its sources. Fails as
   *  `javadocContents` does when there's neither (a missing jar), and is empty for an empty
   *  javadoc jar with no Java, Scala or Kotlin sources. */
  def contents(gav: GroupArtifactVersion): ZIO[Env, Extractor.JarError, Set[Extractor.Content]] =
    run(gav).flatMap:
      case FromJavadoc(_, contents)                 => ZIO.succeed(contents.toSet)
      case FromSources(_, declarations)             => ZIO.succeed(declarations.map(content).toSet)
      case Undocumented(_, Absence.NoJar(notFound)) => ZIO.fail(notFound)
      case Undocumented(_, Absence.Empty)           => ZIO.succeed(Set.empty)

  type PageError = Extractor.JarError | Extractor.JavadocFileNotFound | Extractor.JavadocContentError | Extractor.EmptyJar

  /** A page by `link`: from the javadoc jar, or, for a `source-docs/…` link of a version
   *  without a usable javadoc jar, the declaration read from its sources. */
  def page(gav: GroupArtifactVersion, link: String): ZIO[Env, PageError, String] =
    Extractor.javadocSymbolContents(gav, link, Extractor.LinkBase.Jar).catchSome:
      case missing @ (_: MavenCentral.NotFoundError | _: Extractor.EmptyJar | _: Extractor.JavadocFileNotFound)
          if SourceDocs.idOf(link).isDefined =>
        declaration(gav, link).flatMap:
          case Some(found) => ZIO.succeed(SourceDocs.renderDeclaration(coordinates(gav), found))
          case None        => ZIO.fail(missing)

  /**
   * The declaration a `source-docs/…` link names, when the version's docs are read from its
   * sources. `None` when they aren't (the javadoc jar is usable, or there are no docs), so
   * the link is an ordinary jar path. Only a listed id is looked up: an unknown one is a
   * missing page, not a re-parse.
   */
  def declaration(gav: GroupArtifactVersion, link: String): ZIO[Env, Extractor.JarError | Extractor.JavadocFileNotFound, Option[SourceDocs.Declaration]] =
    ZIO.foreach(SourceDocs.idOf(link)): id =>
      run(gav).flatMap:
        case FromSources(_, declarations) if declarations.exists(_.id == id) =>
          SourceDocsStore.declaration(gav, id).someOrFail(Extractor.JavadocFileNotFound(gav, link)).asSome
        case FromSources(_, _) => ZIO.fail(Extractor.JavadocFileNotFound(gav, link))
        case _                 => ZIO.none
    .map(_.flatten)

  /** The overview: the javadoc jar's index page, or one listing the declarations read
   *  from the sources when there's no usable javadoc jar. */
  def index(gav: GroupArtifactVersion): ZIO[Env, PageError, String] =
    Extractor.index(gav).catchSome:
      case missing @ (_: MavenCentral.NotFoundError | _: Extractor.EmptyJar) =>
        run(gav).flatMap:
          case FromSources(_, declarations) => ZIO.succeed(SourceDocs.renderIndex(coordinates(gav), declarations))
          case _                            => ZIO.fail(missing)
