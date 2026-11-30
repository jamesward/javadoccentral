import SourceDocs.{Declaration, Kind, Summary}
import com.jamesward.zio_mavencentral.MavenCentral
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer
import zio.http.template.*

/**
 * The browse pages for docs read from a sources jar ([[SourceDocs]]): the version's
 * declarations, and one page per declaration at `/{g}/{a}/{v}/source-docs/{id}`.
 *
 * Doc comments come from untrusted jars. They are stored as markdown and rendered with
 * raw HTML escaped and link URLs sanitized (only http, https, mailto and relative), so a
 * comment can't inject markup or a `javascript:` link. Everything else goes through the
 * template DSL, which escapes text.
 */
object SourceDocsPages:

  private val parser   = Parser.builder().nn.build().nn
  private val renderer = HtmlRenderer.builder().nn.escapeHtml(true).nn.sanitizeUrls(true).nn.build().nn

  /** Markdown as HTML that can't carry markup or script of its own. */
  def markdownHtml(markdown: String): String =
    renderer.render(parser.parse(markdown)).nn

  private def docHtml(markdown: String): Html =
    div(classAttr := "doc", Dom.raw(markdownHtml(markdown)))

  private def kindName(kind: Kind): String =
    kind match
      case Kind.EnumConstant => "enum constant"
      case other             => other.toString.toLowerCase.nn

  private def base(gav: MavenCentral.GroupArtifactVersion): String =
    s"/${gav.groupId}/${gav.artifactId}/${gav.version}"

  private def coordinates(gav: MavenCentral.GroupArtifactVersion): String =
    s"${gav.groupId}:${gav.artifactId}:${gav.version}"

  private def packageOf(fqn: String): String =
    val dot = fqn.lastIndexOf('.')
    if dot < 0 then "(root package)" else fqn.substring(0, dot)

  private val note = "This version publishes no usable javadoc jar, so these docs are read from its sources jar."

  /** The version's declarations, by package. */
  def index(gav: MavenCentral.GroupArtifactVersion, versions: Seq[MavenCentral.Version], declarations: ::[Summary]): Html =
    val byPackage = declarations.groupBy(s => packageOf(s.fqn)).toList.sortBy(_._1)
    div(
      UI.needVersion(gav.groupId, gav.artifactId, if versions.isEmpty then Seq(gav.version) else versions),
      p(s"$note ${declarations.size} declarations in ${byPackage.size} packages."),
      byPackage.map: (pkg, inPackage) =>
        div(
          h2(UI.breakable(pkg)),
          ul(
            inPackage.sortBy(_.fqn).map: summary =>
              li(
                a(hrefAttr := s"${base(gav)}/${SourceDocs.link(summary.id)}", UI.breakable(summary.fqn.stripPrefix(s"$pkg."))),
                s" (${kindName(summary.kind)})",
              )
          ),
        )
    )

  /** One declaration: its signature, doc comment and public members. */
  def declaration(gav: MavenCentral.GroupArtifactVersion, d: Declaration): Html =
    div(
      p(a(hrefAttr := base(gav), UI.breakable(coordinates(gav))), s" · $note"),
      h2(s"${kindName(d.kind)} ", UI.breakable(d.fqn)),
      pre(code(d.signature)),
      d.doc.fold(Html.fromSeq(Nil))(docHtml),
      p(s"Source: ${d.path}, line ${d.line}"),
      if d.members.isEmpty then Html.fromSeq(Nil)
      else
        div(
          h2("Members"),
          ul(d.members.zipWithIndex.map((m, i) => li(a(hrefAttr := s"#member-$i", m.name), s" (${kindName(m.kind)})"))),
          d.members.zipWithIndex.map: (m, i) =>
            div(
              h3(idAttr := s"member-$i", m.name),
              pre(code(m.signature)),
              m.doc.fold(Html.fromSeq(Nil))(docHtml),
            )
        ),
    )
