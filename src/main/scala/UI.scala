import com.jamesward.zio_mavencentral.MavenCentral
import zio.http.template.*
import zio.http.template.Html.fromDomElement

// todo: switch to template2: https://ziohttp.com/reference/template
object UI:

  val pageFooter = footer(
    classAttr := "site-footer",
    div(
      classAttr := "site-footer-links",
      svg(
        xmlnsAttr := "http://www.w3.org/2000/svg",
        styleAttr := "height: 1em; width: auto;",
        Dom.attr("viewBox", "0 0 16 16"),
        Dom.raw("""<path fill="currentColor" d="M8 0C3.58 0 0 3.58 0 8c0 3.54 2.29 6.53 5.47 7.59.4.07.55-.17.55-.38 0-.19-.01-.82-.01-1.49-2.01.37-2.53-.49-2.69-.94-.09-.23-.48-.94-.82-1.13-.28-.15-.68-.52-.01-.53.63-.01 1.08.58 1.23.82.72 1.21 1.87.87 2.33.66.07-.52.28-.87.51-1.07-1.78-.2-3.64-.89-3.64-3.95 0-.87.31-1.59.82-2.15-.08-.2-.36-1.02.08-2.12 0 0 .67-.21 2.2.82.64-.18 1.32-.27 2-.27.68 0 1.36.09 2 .27 1.53-1.04 2.2-.82 2.2-.82.44 1.1.16 1.92.08 2.12.51.56.82 1.27.82 2.15 0 3.07-1.87 3.75-3.65 3.95.29.25.54.73.54 1.48 0 1.07-.01 1.93-.01 2.2 0 .21.15.46.55.38A8.013 8.013 0 0016 8c0-4.42-3.58-8-8-8z"></path>"""),
      ),
      a(
        href := "https://github.com/jamesward/javadoccentral",
        //              styleAttr := "color: #000000; display: flex; align-items: center;",
        styleAttr := "color: #000000;",
        "github.com/jamesward/javadoccentral"
      ),
      svg(
        xmlnsAttr := "http://www.w3.org/2000/svg",
        styleAttr := "height: 1em; width: auto;",
        Dom.attr("viewBox", "0 0 24 24"),
        Dom.raw("""<path d="M15.688 2.343a2.588 2.588 0 00-3.61 0l-9.626 9.44a.863.863 0 01-1.203 0 .823.823 0 010-1.18l9.626-9.44a4.313 4.313 0 016.016 0 4.116 4.116 0 011.204 3.54 4.3 4.3 0 013.609 1.18l.05.05a4.115 4.115 0 010 5.9l-8.706 8.537a.274.274 0 000 .393l1.788 1.754a.823.823 0 010 1.18.863.863 0 01-1.203 0l-1.788-1.753a1.92 1.92 0 010-2.754l8.706-8.538a2.47 2.47 0 000-3.54l-.05-.049a2.588 2.588 0 00-3.607-.003l-7.172 7.034-.002.002-.098.097a.863.863 0 01-1.204 0 .823.823 0 010-1.18l7.273-7.133a2.47 2.47 0 00-.003-3.537z"></path><path d="M14.485 4.703a.823.823 0 000-1.18.863.863 0 00-1.204 0l-7.119 6.982a4.115 4.115 0 000 5.9 4.314 4.314 0 006.016 0l7.12-6.982a.823.823 0 000-1.18.863.863 0 00-1.204 0l-7.119 6.982a2.588 2.588 0 01-3.61 0 2.47 2.47 0 010-3.54l7.12-6.982z"></path>""")
        // <svg fill="currentColor" fill-rule="evenodd" height="1em" style="flex:none;line-height:1" viewBox="0 0 24 24" width="1em" xmlns="http://www.w3.org/2000/svg"><title>ModelContextProtocol</title></svg>
      ),
      span(" MCP server (Streamable HTTP): "),
      code("https://www.javadocs.dev/mcp"),
      span(" · "),
      a(href := "/privacy", styleAttr := "color: #000000;", "Privacy"),
    )
  )

  // Discovery links for agents and browsers. `rel`, relative `href`, optional
  // `type`. Rendered as <link> elements in every page <head> below, and reused
  // to build the HTTP `Link` response header (`linkHeaderValue`) that the
  // homepage sends — the header is what agent-readiness scanners look for.
  private val discoveryLinks: Seq[(String, String, Option[String])] = Seq(
    ("alternate", "/llms.txt", Some("text/markdown")),
    ("service-desc", "/openapi.json", Some("application/vnd.oai.openapi+json")),
    ("mcp-server-card", "/.well-known/mcp/server-card.json", None),
    ("agent-skills", "/.well-known/agent-skills/index.json", None),
    ("sitemap", "/sitemap.xml", None),
    ("privacy-policy", "/privacy", None), // RFC 6903
  )

  private val discoveryLinkTags: Seq[Html] =
    discoveryLinks.map:
      case (rel, href, Some(t)) => (link(relAttr := rel, hrefAttr := href, typeAttr := t): Html)
      case (rel, href, None)    => (link(relAttr := rel, hrefAttr := href): Html)

  val linkHeaderValue: String =
    discoveryLinks
      .map:
        case (rel, href, Some(t)) => s"""<$href>; rel="$rel"; type="$t""""
        case (rel, href, None)    => s"""<$href>; rel="$rel""""
      .mkString(", ")

  /**
   * Phone first: one column with a small gutter, long names and signatures wrap rather
   * than widen the page, form fields stack, and inputs use 16px text (iOS zooms into
   * smaller ones on focus). From 48rem up: wider gutters, fields on one line, and the
   * footer fixed to the bottom (on a phone it would cover a third of the screen).
   */
  private val pageStyle: String =
    """
      | body {
      |   font-family: monospace;
      |   font-size: 16px;
      |   line-height: 1.5;
      |   background-color: #edede0;
      |   margin: 0;
      | }
      | .content {
      |   max-width: 72rem;
      |   margin: 0 auto;
      |   padding: 1rem 1rem 2rem;
      | }
      | h1 { font-size: 1.6rem; line-height: 1.25; }
      | h1, h2, h3, li, p, a { overflow-wrap: anywhere; }
      | ul { padding-left: 1.25rem; }
      | code {
      |   background-color: #dcdcd0;
      |   padding: 1px 5px;
      |   border-radius: 4px;
      |   overflow-wrap: anywhere;
      | }
      | pre {
      |   background-color: #dcdcd0;
      |   padding: 0.75rem 1rem;
      |   border-radius: 6px;
      |   white-space: pre-wrap;
      |   overflow-wrap: anywhere;
      | }
      | pre code {
      |   background-color: transparent;
      |   padding: 0;
      |   border-radius: 0;
      | }
      | form {
      |   display: flex;
      |   flex-direction: column;
      |   align-items: stretch;
      |   gap: 0.5rem;
      |   margin: 0.5rem 0;
      | }
      | form label { display: block; }
      | form label input, form label select { display: block; width: 100%; margin-top: 0.25rem; }
      | input, select, button { font-size: 16px; padding: 0.35rem 0.5rem; box-sizing: border-box; max-width: 100%; }
      | input[type=submit] { align-self: flex-start; padding: 0.35rem 1rem; }
      | .code-block { margin: 0.5em 0; }
      | .code-block pre { margin: 0; white-space: pre; overflow-x: auto; overflow-wrap: normal; }
      | .copy-button {
      |   display: block;
      |   margin: 0 0 0.25rem auto;
      |   font-family: monospace;
      |   font-size: 0.85em;
      |   background-color: #adada0;
      |   color: #000;
      |   border: none;
      |   border-radius: 4px;
      |   padding: 4px 10px;
      |   cursor: pointer;
      | }
      | .site-footer {
      |   background-color: #adada0;
      |   padding: 1rem;
      | }
      | .site-footer-links {
      |   display: flex;
      |   flex-wrap: wrap;
      |   align-items: center;
      |   gap: 0.5rem;
      | }
      | @media (min-width: 48rem) {
      |   body { padding-bottom: 80px; }
      |   .content { padding: 2rem 3rem; }
      |   h1 { font-size: 2rem; }
      |   form { flex-direction: row; flex-wrap: wrap; align-items: center; }
      |   form label input, form label select { display: inline-block; width: auto; margin: 0 0 0 0.25rem; }
      |   input[name=q] { width: 20em; }
      |   .code-block { position: relative; }
      |   .code-block pre { padding-right: 70px; }
      |   .copy-button { position: absolute; top: 8px; right: 8px; margin: 0; }
      |   .site-footer { position: fixed; bottom: 0; left: 0; right: 0; padding: 20px; }
      | }
      |""".stripMargin

  /** `text` with a line-break hint after each `.`, `:` and `/`, so a long qualified name
   *  (`kotlinx.coroutines.launch`) wraps at its separators on a phone rather than mid-word.
   *  `<wbr>` adds nothing to copied text. */
  def breakable(text: String): Html =
    val parts = "[^.:/]*[.:/]?".r.findAllIn(text).filter(!_.isEmpty).toList
    Html.fromSeq(parts.flatMap(part => if "./:".contains(part.last) then List[Dom](Dom.text(part), wbr()) else List[Dom](Dom.text(part))))

  def page(heading: String, element: Html): Html =
    html(
      head(
        (Seq[Html](
          // Without it browsers guess Latin-1, and a "·" shows as "Â·".
          meta(charsetAttr := "utf-8"),
          // Without it phones lay the page out 980px wide and shrink it to fit.
          meta(nameAttr := "viewport", contentAttr := "width=device-width, initial-scale=1"),
          title(heading),
          link(relAttr := "icon", hrefAttr := "/favicon.ico", sizesAttr := "any"),
          link(relAttr := "icon", hrefAttr := "/favicon.png", typeAttr := "image/png"),
          link(relAttr := "apple-touch-icon", hrefAttr := "/favicon.png", typeAttr := "image/png"),
          style(pageStyle),
        ) ++ discoveryLinkTags)*
      ),
      body(
        div(
          classAttr := "content",
          h1(breakable(heading)),
          element,
        ),
        pageFooter,
      ),
    )

  val index: Html =
    div(
      form(actionAttr := "/", methodAttr := "get",
        label("Search: ",
          input(nameAttr := "q"),
        ),
        " ",
        input(valueAttr := "Search", typeAttr := "submit"),
      ),
      p(styleAttr := "margin: 1.5em 0 0.5em 0; color: #666;", "Or browse by Maven Central coordinates:"),
      form(actionAttr := "/", methodAttr := "get",
        label("GroupId (e.g. ", a(href := "/org.springframework", "org.springframework"), "): ",
          input(nameAttr := "groupId", requiredAttr := true)
        ),
        " ",
        input(valueAttr := "Go!", typeAttr := "submit"),
      ),
    )

  def invalidGroupId(groupId: MavenCentral.GroupId): Html =
    form(actionAttr := "/", methodAttr := "get",
      label(
        "GroupId:",
        input(
          nameAttr := "groupId",
          valueAttr := groupId.toString,
          onFocusAttr := "this.setCustomValidity('GroupID is invalid'); this.reportValidity();",
          onInputAttr := "this.setCustomValidity(''); this.reportValidity()",
          autofocusAttr := "autofocus",
          requiredAttr := true,
        )
      ),
      " ",
      input(valueAttr := "Go!", typeAttr := "submit"),
    )

  def invalidGroupArtifact(groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId, groupIdValid: Boolean): Html =
    val groupIdInput =
      if groupIdValid then
        input(
          nameAttr := "groupId",
          valueAttr := groupId.toString,
          autofocusAttr := "autofocus",
          requiredAttr := true,
        )
      else
        input(
          nameAttr := "groupId",
          valueAttr := groupId.toString,
          onFocusAttr := "this.setCustomValidity('GroupID is invalid'); this.reportValidity();",
          onInputAttr := "this.setCustomValidity(''); this.reportValidity()",
          autofocusAttr := "autofocus",
          requiredAttr := true,
        )
    val artifactIdInput =
      if groupIdValid then
        input(
          idAttr := "artifactId",
          valueAttr := artifactId.toString,
          onFocusAttr := "this.setCustomValidity('ArtifactID is invalid'); this.reportValidity();",
          onInputAttr := "this.setCustomValidity(''); this.reportValidity()",
        )
      else
        input(
          valueAttr := artifactId.toString,
        )
    val autoReport =
      if groupIdValid then
        script("document.getElementById('artifactId').setCustomValidity('ArtifactID is invalid'); document.getElementById('artifactId').reportValidity();")
      else
        script("document.querySelector('input[name=groupId]').setCustomValidity('GroupID is invalid'); document.querySelector('input[name=groupId]').reportValidity();")
    form(actionAttr := "/", methodAttr := "get",
      label("GroupId:", groupIdInput),
      " ",
      label("ArtifactId:", artifactIdInput),
      " ",
      input(valueAttr := "Go!", typeAttr := "submit"),
      autoReport,
    )

  def needArtifactId(groupId: MavenCentral.GroupId, artifactIds: Seq[MavenCentral.ArtifactId], invalidArtifactId: Option[MavenCentral.ArtifactId] = None): Html =
    form(actionAttr := s"/$groupId", methodAttr := "get",
      invalidArtifactId.fold(div())(id => p(s"ArtifactId '${id}' not found.")),
      label(
        a(
          href := "/",
          "GroupId"
        ),
        ":",
        input(nameAttr := "groupId", valueAttr := groupId.toString, disabledAttr := "disabled")
      ),
      " ",
      label(
        "ArtifactId:",
        select(
          nameAttr := "artifactId",
          artifactIds.map: artifactId =>
            option(artifactId.toString)
        )
      ),
      " ",
      input(valueAttr := "Go!", typeAttr := "submit"),
    )

  def needVersion(groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId, versions: Seq[MavenCentral.Version]): Html =
    form(actionAttr := s"/$groupId/$artifactId", methodAttr := "get",
      label(
        a(hrefAttr := "/", "GroupId"),
        ":",
        input(nameAttr := "groupId", valueAttr := groupId.toString, disabledAttr := "disabled")
      ),
      " ",
      label(
        a(hrefAttr := s"/$groupId", "ArtifactId"),
        ":",
        input(nameAttr := "artifactId", valueAttr := artifactId.toString, disabledAttr := "disabled")
      ),
      " ",
      label(
        "Version:",
        select(nameAttr := "version",
          versions.map: version =>
            option(version.toString)
        )
      ),
      " ",
      input(valueAttr := "Go!", typeAttr := "submit")
    )

  def noJavadoc(groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId, versions: Seq[MavenCentral.Version], version: MavenCentral.Version): Html =
    div(
      p(s"Version $version of that artifact does not exist or does not have a JavaDoc jar."),
      needVersion(groupId, artifactId, versions),
    )

  def javadocFileList(groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId, version: MavenCentral.Version, versions: Seq[MavenCentral.Version], files: Seq[String]): Html =
    div(
      needVersion(groupId, artifactId, if versions.isEmpty then Seq(version) else versions),
      h3("javadoc does not contain an index.html file, but here are the files it does contain:"),
      ul(
        files.map: file =>
          li(a(href := s"/$groupId/$artifactId/$version/$file", file))
      )
    )

  def emptyJavadoc(groupId: MavenCentral.GroupId, artifactId: MavenCentral.ArtifactId, version: MavenCentral.Version, versions: Seq[MavenCentral.Version]): Html =
    val query = Web.gavQuery(MavenCentral.GroupArtifactVersion(groupId, artifactId, version))
    div(
      needVersion(groupId, artifactId, if versions.isEmpty then Seq(version) else versions),
      h3(s"The javadoc jar for $groupId:$artifactId $version is empty."),
      p(
        "It holds only a manifest, so there are no API docs to show. Many Kotlin Multiplatform libraries ",
        "publish an empty javadoc jar (Maven Central requires one) and host their docs elsewhere.",
      ),
      p(
        "The library's source, with its KDoc comments, is in its sources jar: list its files with the ",
        a(href := s"/api/list-source-files?$query", "REST API"),
        " or read them with the ",
        a(href := "/mcp", "MCP server"),
        ".",
      ),
    )

  // The one fact that stays constant no matter how each agent's config format
  // drifts: the Streamable HTTP endpoint. Referenced throughout the setup page.
  private val mcpEndpoint = "https://www.javadocs.dev/mcp"

  // On a phone the Copy button sits above the code (it would cover the text); from 48rem
  // up it floats in the block's corner. Config snippets scroll rather than wrap.
  private def codeBlock(content: String): Html =
    div(
      classAttr := "code-block",
      button(
        typeAttr := "button",
        classAttr := "copy-button",
        Dom.attr("onclick", "copyCode(this)"),
        "Copy",
      ),
      pre(code(content)),
    )

  private def agentSection(name: String, where: Html, config: String): Html =
    div(
      styleAttr := "margin: 1.5em 0;",
      h3(name),
      p(where),
      codeBlock(config),
    )

  // Rendered when a human opens /mcp in a browser (Accept: text/html). MCP
  // clients issue their GET with `Accept: text/event-stream` and still get the
  // spec-permitted 405, so this page never interferes with the protocol.
  // Served at /privacy. Each statement is what the code and the Heroku setup do;
  // keep it in step with them (AGENTS.md, "Privacy policy").
  val privacyPolicy: Html =
    div(
      p(em("Last updated: December 29, 2026")),
      p(
        "javadocs.dev shows the documentation and source code of libraries published to Maven Central, ",
        "on web pages, a REST API and an MCP server. It is run by James Ward. It has no accounts, sets no ",
        "cookies, and has no analytics or advertising.",
      ),
      h2("What is logged"),
      p("Each request is logged with:"),
      ul(
        li("the time, and your IP address (including the ", code("X-Forwarded-For"), " header)"),
        li("the method and URL, including search terms and any API parameters in it"),
        li("the ", code("User-Agent"), " and ", code("Accept"), " headers"),
        li("the response status, size and duration"),
        li("a request ID (the ", code("X-Request-ID"), " header, which Heroku generates unless your client sends one)"),
        li("for MCP requests, the tool called with its arguments, and the client name and version your MCP client sends"),
      ),
      p(
        "These logs are used to run the service: to find and fix problems, and to protect it from abuse, ",
        "such as limiting how many new libraries one IP address can fetch in a few minutes. They are not ",
        "sold or published.",
      ),
      h2("Where data goes"),
      ul(
        li(
          "javadocs.dev runs on ", a(href := "https://www.heroku.com/", "Heroku"), " (Salesforce). Its logs ",
          "pass through Heroku's log service, which keeps the most recent 1,500 lines, and are sent to a ",
          "monitoring app on Heroku, run by the same operator, that keeps no logs (only counts, in memory). ",
          "When investigating a problem, the operator may read recent logs, including with AI coding agents.",
        ),
        li(
          "When a class or package search finds nothing in the site's index, the search text is sent to ",
          a(href := "https://devcenter.heroku.com/articles/heroku-inference", "Heroku Managed Inference"),
          " (an Anthropic Claude model) to suggest libraries. Your IP address is not sent.",
        ),
        li(
          "Libraries are fetched from Maven Central by the server, so Maven Central doesn't see your IP address.",
        ),
        li(
          "The database holds only data read from Maven Central (a search index and caches), nothing about visitors.",
        ),
      ),
      p("Rate limits are counted in memory and forgotten when the server restarts."),
      h2("Documentation from libraries"),
      p(
        "Javadoc and Scaladoc pages are served as their publishers built them. Some include their own ",
        "scripts or links to other sites, which have their own privacy policies.",
      ),
      h2("Questions and changes"),
      p(
        "Ask questions or request changes in an issue at ",
        a(href := "https://github.com/jamesward/javadoccentral/issues", "github.com/jamesward/javadoccentral"),
        ". Changes to this policy are made in that repository, so its history shows every version.",
      ),
    )

  val mcpSetup: Html =
    div(
      p(
        "This is the ", strong("javadocs.dev"), " MCP server. It gives AI coding agents ",
        "tools to resolve Maven Central versions, list and read Javadoc/Scaladoc, and read ",
        "library source - for any Java, Kotlin, or Scala artifact, with no local build or ",
        "checkout required.",
      ),
      p(
        styleAttr := "font-size: 1.1em; margin-top: 1em;",
        "Endpoint (Streamable HTTP): ",
        code(mcpEndpoint),
      ),

      agentSection(
        "Claude Code",
        span("Run in your project (add ", code("--scope user"), " to enable it in every project):"),
        s"claude mcp add --transport http javadocs $mcpEndpoint",
      ),

      agentSection(
        "Cursor",
        span("Add to ", code("~/.cursor/mcp.json"), " (global) or ", code(".cursor/mcp.json"), " (per-project):"),
        s"""{
           |  "mcpServers": {
           |    "javadocs": {
           |      "url": "$mcpEndpoint"
           |    }
           |  }
           |}""".stripMargin,
      ),

      agentSection(
        "Kiro / Kiro CLI",
        span("Add to ", code(".kiro/settings/mcp.json"), " (workspace) or ", code("~/.kiro/settings/mcp.json"), " (global):"),
        s"""{
           |  "mcpServers": {
           |    "javadocs": {
           |      "url": "$mcpEndpoint"
           |    }
           |  }
           |}""".stripMargin,
      ),

      agentSection(
        "VS Code (GitHub Copilot)",
        span("Add to ", code(".vscode/mcp.json"), " in your workspace (or run ", code("MCP: Add Server"), " from the Command Palette):"),
        s"""{
           |  "servers": {
           |    "javadocs": {
           |      "type": "http",
           |      "url": "$mcpEndpoint"
           |    }
           |  }
           |}""".stripMargin,
      ),

      agentSection(
        "Windsurf",
        span("Add to ", code("~/.codeium/windsurf/mcp_config.json"), ":"),
        s"""{
           |  "mcpServers": {
           |    "javadocs": {
           |      "serverUrl": "$mcpEndpoint"
           |    }
           |  }
           |}""".stripMargin,
      ),

      agentSection(
        "Cline / Roo Code",
        span("Edit the MCP settings JSON (", code("cline_mcp_settings.json"), ") or use the MCP Servers UI:"),
        s"""{
           |  "mcpServers": {
           |    "javadocs": {
           |      "type": "streamableHttp",
           |      "url": "$mcpEndpoint"
           |    }
           |  }
           |}""".stripMargin,
      ),

      agentSection(
        "Gemini CLI",
        span("Add to ", code("~/.gemini/settings.json"), " (use ", code("httpUrl"), " for Streamable HTTP):"),
        s"""{
           |  "mcpServers": {
           |    "javadocs": {
           |      "httpUrl": "$mcpEndpoint"
           |    }
           |  }
           |}""".stripMargin,
      ),

      agentSection(
        "Claude Desktop, Zed, and other stdio-only clients",
        span("For clients that only speak stdio, bridge to the remote server with ", a(href := "https://github.com/geelen/mcp-remote", "mcp-remote"), " (requires Node.js):"),
        s"""{
           |  "mcpServers": {
           |    "javadocs": {
           |      "command": "npx",
           |      "args": ["-y", "mcp-remote", "$mcpEndpoint"]
           |    }
           |  }
           |}""".stripMargin,
      ),

      div(
        styleAttr := "margin-top: 2em; padding-top: 1em; border-top: 1px solid #adada0;",
        p(
          "Prefer not to use MCP? The same operations are available as a read-only ",
          a(href := "/openapi.json", "REST API"), " (", a(href := "/api/doc", "SwaggerUI"),
          "), and every page returns Markdown with an ", code("Accept: text/markdown"), " header. ",
          "There's also an ", a(href := "/SKILL.md", "Agent Skill"), " describing how to drive this service.",
        ),
      ),

      // Clipboard helper for the Copy buttons above. Reads the sibling <code>
      // text and writes it to the clipboard, with brief "Copied!" feedback.
      script(
        "function copyCode(btn){" +
          "var el=btn.parentElement.querySelector('code');" +
          "navigator.clipboard.writeText(el.innerText).then(function(){" +
          "var o=btn.textContent;btn.textContent='Copied!';" +
          "setTimeout(function(){btn.textContent=o;},1500);" +
          "});}"
      ),
    )

  def symbolSearchResults(query: String, groupArtifacts: Set[MavenCentral.GroupArtifact]): Html =
    div(
      h3("Search results for: ", code(query)),
      if groupArtifacts.isEmpty then
        div(p("No results found - but maybe the library just hasn't been indexed yet?"))
      else
        ul(
          groupArtifacts.toSeq.map:
            groupArtifact =>
              li(a(href := groupArtifact.toPath.toString, s"${groupArtifact.groupId}:${groupArtifact.artifactId}"))
        )
    )
