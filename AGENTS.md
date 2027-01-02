# AGENTS.md

> **Maintenance:** When you learn something new about this project's code style or preferences during a session, update this file before finishing. This keeps the guidance accurate for future sessions.

## Project Overview

JavaDoc Central — a Scala web app that serves javadocs from Maven Central artifacts. Deployed on Heroku (one Standard-2X dyno, 1GB). Uses ZIO ecosystem throughout.

## Build Instructions

Follow the `zen-of-projects` Skill (from the `skills` MCP server, see "Skills");
this file records only project-specific facts and exceptions.

Run sbt with the project launcher `./sbta` (`sbta.bat` on Windows).

This is a **server** project (Heroku). Build plugins: sbt-native-packager
(`JavaAppPackaging`, `stage`), sbt-reload (`runReload`).

### Exceptions to zen-of-projects

- **Java 25, not 21** (CI uses Temurin 25 too; do not downgrade):
  `html-to-markdown` 3.x ships Java 25 bytecode, `build.sbt` requires Java 25+,
  and `.sbtopts` / `javaOptions` include JDK 25-only JVM flags
  (`--sun-misc-unsafe-memory-access=allow`).
- **Compatibility constraint:** keep the zio-schema / zio-json versions binary
  compatible with the pinned `zio-http-mcp` (see the comment in `build.sbt`).
- **Git source dependencies (fallback):** if publishing to Maven Central is
  blocked, `zio-mavencentral` and `zio-http-mcp` can be built from their GitHub
  repos at pinned commits: the commented-out `zioMavenCentralGit` /
  `zioHttpMcpGit` lines in `build.sbt` say how. sbt clones them on first load,
  so builds then need network access to GitHub and a bigger sbt heap
  (`.sbtopts` has `-J-Xmx2g`).
- **Container image tracks production:** the Postgres image in
  `src/test/scala/PostgresContainer.scala` (`postgres:18.4`) mirrors the
  Heroku Postgres add-on on the `javadocs` app. Don't bump it in the maintenance
  routine; change it only when production's version changes (check with
  `heroku pg:info`).

- Dev server (Test scope, Postgres via Testcontainers, `MockInference` fallback;
  needs Docker): `./sbta ~Test/runReload` (auto-reload) or `./sbta Test/run`.
  `Test / mainClass` is `AppTest`; `Compile / mainClass` is `App`. Set `PORT`
  to override the default 8080 (after `./sbta shutdown`, since the daemon
  captures the environment). To use sibling checkouts of `zio-http-mcp`,
  `zio-mavencentral` or `zio-http-guard`, list them (`../zio-http-mcp`, ...) in the
  gitignored `.local-deps` (sbt-local-deps).
- Prod-config server: `./sbta ~runReload` (needs `DATABASE_URL`, migrated with
  `./sbta "runMain FlywayMigrate"`, and
  `INFERENCE_URL` / `INFERENCE_KEY` / `INFERENCE_MODEL_ID`).
- Full validation (same as CI in `.github/workflows/test.yml`):

  ```bash
  ./sbta shutdown
  ./sbta "Test / compile; testFull; stage"
  ./sbta shutdown
  ```

  Tests hit the live Maven Central and need Docker (Postgres Testcontainers).
  A cloud session may only have Java 21: download a Temurin 25 JDK and set
  `JAVA_HOME`. If repo1 answers 429 while sbt resolves dependencies, list the GCS
  mirror in `~/.sbt/repositories` and pass `-Dsbt.override.build.repos=true`.
  In a cloud session the Docker CLI is installed but the daemon isn't running:
  start it with `dockerd &` (as root); Testcontainers then works.
  CI and Heroku builds (`CI` / `STACK` env) additionally enable `-opt`.

### MCP

- MCP server `sbta` (this build's `./sbta --mcp`, a stdio server configured in
  `.mcp.json` and `.kiro/settings/mcp.json`, approved in
  `.claude/settings.json`). It starts sbt when it isn't running and talks to
  sbt's own server, so there is no port to check. Its tools are deferred in
  Claude Code: load them with ToolSearch (search `sbta`).
- Use it for ALL sbt work: `compile`, `test` (`full` for all), `run`, `check`
  after editing Scala sources (`"scope":"module"` after an API change),
  `glob-search` / `inspect` / `symbol-location` for Scala/classpath symbol
  questions instead of text search or jar inspection, and `sbt-task` for any
  other command (separate commands with `;`; `list-tasks` to discover
  tasks/settings). JavaDoc/ScalaDoc lookups are proxied through the same server.
- If it's unavailable, say so clearly and fall back to `./sbta <command>`.
  Logs: `project/target/sbta/mcp.log` and `project/target/sbta/boot.log`.
- Finish a session with `./sbta shutdown` so no sbt daemon is left running.

### Skills

Skills come from the `skills` MCP server (`https://mcp.jamesward.com/`, configured in
`.mcp.json` and `.kiro/settings/mcp.json`). Read the relevant ones before working. Where
the agent doesn't list them as Skills, read them as resources, for example
`skill://jamesward/skills/zen-of-projects/SKILL.md` (in Claude Code, `ReadMcpResourceTool`,
loaded with ToolSearch):

- `zen-of-projects` — project conventions.
- `zen-of-maintenance` — the maintenance and incident routines and the
  `.factory/MAINTENANCE.md` bootstrap.
- For Scala 3 and ZIO code (writing or reviewing it), follow `zen-of-scala`
  (matches the Coding Style below).
- For design, domain modeling, effects and testing strategy, follow
  `zen-of-james` (illegal states unrepresentable, multiversal equality).

### Maintenance routine

`.factory/MAINTENANCE.md` is the zen-of-maintenance bootstrap. A scheduled Claude
Code routine runs it (the schedule is set outside the repo, in the routine);
heroku-ops also fires it for production incidents.

### Production logging

`AppLogging.json` (zio-logging `consoleJsonLogger` + the slf4j2 bridge) logs
one JSON object per line. Heroku `log-runtime-metrics` is on for `javadocs`
(heroku-ops reads its memory samples). Every entry made during
a request, the guard's and the request-served line included, carries Heroku's
`X-Request-ID` as `request_id` (`Web.requestId`, applied outside the guard;
`RequestIdSpec`). Requests without the header get none.
Work a request forks (`forkDaemon`, such as indexing) inherits the id.

Defects are ERROR with their cause, so that heroku-ops counts them (`FailureLoggingSpec`):

- A request's is logged once by `AppLogging.logDefects`, innermost in
  `Web.appWithMiddleware` so that the line has `request_id` and `client_ip`.
- A daemon's is logged by ZIO at DEBUG only, which production drops: wrap the forked
  effect in `AppLogging.logDefect` (or handle its whole cause). A request still waiting
  for that daemon logs the defect too. Don't raise ZIO's `unhandledErrorLogLevel`
  instead: it logs every fiber's typed failures (a jar that isn't found) as well.
- Trouble that passes by itself isn't ERROR: see `Db.logQueryFailure`, `Db.isBug` and
  `SymbolSearch.InferenceError` (throttling, 5xx and timeouts WARN, a refused key FATAL).

`cache stats` carries `upstream`: outgoing requests per host and outcome
(`2xx`, `304`, `404`, `4xx`, `5xx`, `err`) and `kb` of successful bodies since
the previous line (`UpstreamStats`, a `ZClientAspect` on `App.clientLayer`).
Use it to see how much traffic repo1 and the GCS mirror get.

## MCP tool descriptions

The descriptions on the `McpTool` definitions in `MCP.scala` are not just
labels — they are the primary signal a remote agent uses to choose between
this MCP server and alternatives like "shell out and unzip the local jar
cache." When editing them, keep the agent-steering posture:

- Lead with **what task the tool is for**, not just what it returns.
  ("Use this when you need to read the actual source of a JVM library.")
- Mention that the tool works against the **live Maven Central catalog**
  with **no local install / build / repository checkout** required —
  this is the property that should make an agent prefer it over local
  jar inspection.
- **Cross-reference** related tools (which to call first, which `link`
  values feed into which call, what the fallback is when one returns
  `NotFoundError`).
- **Disambiguate** javadoc-vs-source tools: when an agent wants rendered
  API docs, it should reach for `get_javadoc_*`; when it wants the raw
  Scala/Java/Kotlin source, it should reach for `*_source_*`.
- Keep them concise but explicit. Verbose-but-clear is better than
  terse-and-ambiguous when the cost of an agent picking the wrong path
  is "shells out for several tool calls and burns context."

## Privacy policy

`/privacy` (`UI.privacyPolicy`) states what the service logs and where data
goes: request log fields (the request ID too), Heroku Logplex (1,500 lines), the heroku-ops drain
(no store), Heroku Managed Inference for AI search, no cookies or analytics, a
database of Maven data only. When a change alters any of that (a new log field,
a cookie, a new third party, storing something about visitors), update the page
and its "Last updated" date in the same change. It is linked from the footer
and advertised as `rel="privacy-policy"` (RFC 6903) in `UI.discoveryLinks`.
There's no registered well-known URI for privacy policies.

## MCP handshake metadata and argument names

- `MCP.serverInfo` (title, description, `websiteUrl`, the 192px `/favicon.png`
  icon) is set with `.serverInfo(ServerInfoSource(...))`: zio-http-mcp's
  `McpServer(name, version)` has no other way to set the optional fields.
  `MCP.Identity` is shared with the server card (`Web.mcpServerCard`).
  `MCP.instructions` is the agent workflow in a few sentences; keep it short.
- Tool inputs stay camelCase (the REST API uses the same names) and also accept
  snake_case (`group_id`, `include_pre_releases`, `start_line`, ...) via
  zio-schema `@fieldNameAliases`, since Claude clients have been seen sending
  snake_case. Aliases aren't in the input schema. `get_javadoc_index` and
  `list_source_files` take `MCP.ArtifactVersionQuery` (not zio-mavencentral's
  `GroupArtifactVersion`) so they get the aliases and this server's field docs.
- A scalar output (`get_latest_version`'s `{"result": …}`) can't carry a
  description: `JsonSchemaGen` ignores annotations on primitives/transforms.

## MCP tool output schemas

A tool's return type becomes its MCP `outputSchema` + `structuredContent`,
derived from the return type's `zio-schema` `Schema` by `zio-http-mcp`'s
`McpOutput`:

- An **object-typed** schema (a case class, a `Map`) is advertised verbatim and
  returned as-is in `structuredContent`.
- Any **non-object** value — a `Set`/`List` (array) or a scalar like `Version` —
  is nested under a single `result` property. The MCP spec requires
  `outputSchema` to be `{"type":"object"}` and `structuredContent` to be a JSON
  object, so `search_artifacts` / `symbol_to_artifact` (`Set[GroupArtifact]`),
  `list_source_files` (`Set[SourceFile]`: `link` + `sizeBytes`) and
  `get_latest_version` (`Version`) all return `{"result": …}`.
  `list_javadoc_symbols` returns `Extractor.SymbolListing` (an object:
  `symbols`, `complete`, `note`); the REST endpoint still returns the plain
  `Set[Content]`.
- `JsonSchemaGen` auto-generates a `description` for collection schemas from the
  collection kind + element type (e.g. `Set[Foo]` → "a set of Foo") and emits a
  `description` from any `zio-schema` `@description` annotation on records/fields.
- Returning a bare `String` (or `ToolContent`) is the deliberate opt-out for
  unstructured/prose output (`get_javadoc_index`, `get_javadoc_symbol`,
  `get_source_file`, `get_symbol_source`): no `outputSchema`, plain text content.

This logic lives in `zio-http-mcp` (`McpOutput`, `JsonSchemaGen`), so shipping it
to production requires **publishing a new `zio-http-mcp` and bumping the version
pin in `build.sbt`** — production builds resolve the published artifact, not the
local `../zio-http-mcp` checkout (which is only used when `.local-deps` lists it).

## Lessons from agent evals

Evals of agents using this server (Spring AI agents on gpt-oss-120b, see the
`exquisite_evals` project) showed where the tools steered agents wrong:

- **`search_artifacts` with a version in the query** (`"jackson-databind 3.0.0"`)
  matched nothing, and agents retried variants dozens of times. Version-like
  tokens are now dropped when the full query matches nothing.
- **Lower-cased class names** (`"jevjudge"`) missed the case-sensitive symbol
  index and fell through to AI search. Symbol matching is now case-insensitive
  throughout (see "Symbol index (Postgres)").
- **`list_javadoc_symbols` on a big library** (jackson-databind lists hundreds of
  classes) blew agents' context budgets. It takes an optional `filter`. Agents
  still called it without one: unfiltered, kyo-http's listing was 163 KB and
  zio-http's 1.1 MB, Claude Code saved the result to a file to be paged
  through, and the agent gave up on the server and grepped sources jars it
  downloaded itself (the easyracer agent benchmark, scala-kyo pro arm). So
  unless `full: true`, `Extractor.listing` keeps a listing under
  `maxListingChars` (20,000, like `get_symbol_source`) by shortening it in
  steps: without signatures, then the types only, then each package with its
  types' names (as many as fit), then each package with a count. `complete` is
  false and `note` says what was left out and how to get it (a `filter`
  naming a type, get_symbol_source, `full: true`).
- **A `filter` of several names matched nothing**: an agent passed
  `"ox.race ox.par ox.timeout"` meaning any of them, but terms must all match,
  so it got `{"symbols":[],"complete":true}` with no hint and fell back to
  reading sources (easyracer agent benchmark, scala-ox pro arm). Now, when no
  symbol matches all of several terms, `Extractor.listing` lists the symbols
  matching any of them, and `note` says so; a filter matching nothing at all
  gets a `note` saying that. The REST endpoint (`filterContents`) still requires
  every term.
- **"Latest" was the last entry of `maven-metadata.xml`**, which is publish order,
  not version order, and included pre-releases (Netty resolved to 5.0.0.Alpha2).
  zio-mavencentral now sorts with Maven's `ComparableVersion` and `latest` skips
  pre-releases by default. The web UI (`/latest`, badges, `LatestCache`) always
  uses that default; `get_latest_version` / `/api/latest-version` accept
  `includePreReleases` so an agent can opt in.
- Descriptions now say what agents got wrong: pre-releases need opting in; the
  same artifactId can live under several groupIds (Jackson 2 vs 3); a class name
  can resolve to several artifacts (a Java and a Scala `JevJudge`).
- **Error results were case-class `toString`s** (`GroupIdOrArtifactIdNotFoundError(g,a)`),
  which say what failed but not what to do. `MCP.ErrorMessages` words every tool
  error (coordinates, likely cause, the tool to try next) and is shared with the
  REST API; tools map their errors to `String` with it. Keep raw errors in logs.
- **Converted javadoc pages were mostly chrome**: nav bars, "JavaScript is disabled",
  and a `docs.oracle.com` link with a title on every type. `Extractor` strips the
  chrome, unwraps external/self links, and with `LinkBase.Jar` (MCP/API) rewrites
  the rest to jar paths an agent can pass back as `link`; the browse markdown path
  (`Web.withFile`) uses `LinkBase.Page` so links stay valid at the page URL.
- **Big source files overflowed agents' tool output** (magnum's 30 KB
  `DbCodec.scala` went over a 30,000-character limit). `list_source_files` gives
  each file's `sizeBytes` (from the jar's central directory, via
  zio-mavencentral's `JarHandle.filterEntrySizes`), and `get_source_file` takes
  `grep` (case-insensitive regex, literal if invalid) and `startLine`/`endLine`,
  returning numbered lines (`Extractor.selectLines`).
- **`index.html` is often a shell**: a frameset (Java 8 and earlier) or a `Refresh`
  redirect (single-module modern javadoc). `Extractor.indexTarget` follows it.
- **Network failures were defects**: `JarCache.httpDownloader` died on any
  upstream error, so agents saw netty's raw `null: repo1.maven.org/…:443`. It
  now fails with `JarCache.UpstreamUnavailableError` (worded by
  `ErrorMessages` as "temporary, retry"; browse routes answer 503 +
  `Retry-After`), and zio-http-mcp answers real defects with a generic message
  while logging the cause.
- **Malformed coordinates were defects** (#270): Maven Central answers 400 (not
  404) for a NUL or invalid UTF-8 in a segment, or a segment over ~1,100
  characters, and zio-mavencentral turned that into an untyped error, so the
  API, MCP tools and browse routes answered 500 with an ERROR log. Since
  zio-mavencentral 0.18.0 a 400 / 414 is "not found", and `latestOrFail` types
  an unreachable upstream as `LatestUnavailable` (worded "retry" by
  `ErrorMessages.latest`; `/latest` and its JSON answer 503, the badge an
  uncached grey "unavailable"). `MalformedCoordinatesSpec` and
  `LatestUnavailableSpec` check that no surface answers 5xx or logs an ERROR.
  An MCP defect is logged once, by zio-http-mcp (`MCP.logMcp` only logs typed
  errors).
- **Overload looked like a Maven Central outage** (#271): when the jar-fetch
  bulkhead (8 in flight, at the time 16 queued per cache) was full, a crawler burst got
  "Maven Central could not be reached", with nothing in the app log. That is
  now `Extractor.JarBusy`: a 503 + `Retry-After` saying javadocs.dev is busy
  (`Web.busy`), a busy `ErrorMessages.jar` text, one INFO `Jar fetch busy`
  line per answer (with `gav`, `reason` and the guard's `client_ip`), and
  `javadocFetchBusy` / `sourcesFetchBusy` counts in `cache stats`
  (`JarBusySpec`). `UpstreamUnavailableError` means a real network/5xx failure.
- **Deploys answered a burst of 503s** (Dec 23 2026: 29 and 165, each about
  3 minutes after a release): jars are cached on the dyno's own disk, so a new dyno
  starts empty and its first requests are nearly all misses, more than 16 waiting
  fetches could hold. The queue is now 200 (`App.maxQueuedJarFetches`), still 8 at
  once, which is what bounds memory (`JarBurstSpec`).

## MCP client IP logging

zio-http-guard's `Guard` (applied outermost in `Web.appWithMiddleware`)
annotates every log line of a request with `client_ip`, including the lines
zio-http-mcp emits (`MCP initialize`, `server/discover`, `tools/call`, …), so
per-client protocol usage reports group by `client_ip`. (Before Nov 2026 the
MCP lines also carried a `clientIp` field from a now-removed wrapper.) The IP
is the `GUARD_TRUSTED_HOPS`-th value from the end of `X-Forwarded-For`
(default 1: the value the Heroku router appended; earlier values are
client-supplied and spoofable). With `GUARD_MODE=off` the guard, and so
`client_ip`, is skipped.

## MCP spec conformance

Check protocol conformance with MCPJam's CLI, against production or a local dev
server (`./sbta Test/bgRun`, then `bgStop`; it runs locally, so no tunnel is
needed):

```bash
npx -y @mcpjam/cli@latest --no-telemetry protocol conformance \
  --url http://localhost:8080/mcp --protocol-version 2026-07-28 \
  --fixtures-file fixtures.json   # {"toolCalls":[{"toolName":"get_latest_version","arguments":{...}}]}
```

Run it for `2026-07-28` and `2025-11-25`. Fixtures name safe tool calls, so the
output-schema check has results to validate. Known, accepted leftovers:

- "could not run" for completion, `Mcp-Name`, input-required and log probes
  (there are no prompts/resources, and no tool requests input or logs);
- the `logging` capability advisory: zio-http-mcp does emit per-request
  `notifications/message` when a request opts in, and the spec requires
  servers that emit them to declare `logging`;
- the missing `MCP-Protocol-Version` advisory (informational): tolerating it is
  allowed because the server still serves 2025-03-26 clients;
- `conformance run --suite apps` fails `ui-tools-present`: there are no MCP Apps.

Every tool sets an annotation `title` (MCPJam flags tools without one).
Required routing headers (`Mcp-Method`, `Mcp-Name`) are enforced by
zio-http-mcp, not here.

## REST API and OpenAPI

`Api.scala` exposes read-only `GET` + query-parameter endpoints under `/api`
that mirror the nine MCP tools. Define these with zio-http `Endpoint`, not
hand-written `Route` JSON responses: the Endpoint input/output codecs reuse the
same zio-schema `Schema`s as MCP, and `OpenAPIGen.fromEndpoints` generates
`/openapi.json`; SwaggerUI is served at `/api/doc`.

Keep each operation description in `MCP.Descriptions` and reuse it from both the
`McpTool.description` and Endpoint `Doc`, so the MCP and OpenAPI surfaces cannot
drift. The RFC 9727 API catalog at `/.well-known/api-catalog` is an RFC 9264
linkset whose `service-desc` points to `/openapi.json`.

Browse-form redirects (`?groupId`, `?artifactId`, `?version`, `?q`) and
trailing-slash normalization belong in the relevant browse handlers, **not in a
global middleware**. Global query redirect middleware can hijack the REST API,
which legitimately uses the same parameter names.

## `GET /mcp` browser landing page

`zio-http-mcp`'s `statelessRoutes` registers a `GET /mcp` that unconditionally
returns 405 (the stateless transport has no server→client SSE stream). Humans
who paste `/mcp` into a browser would just see that 405. Instead, in
`Web.scala`'s `app`, we **filter out that exact `GET /mcp`** (matched by
`route.routePattern.render == (Method.GET / "mcp").render`, which leaves the
`GET /mcp/{trailing}` catch-all and POST/DELETE/PRM routes untouched) and
register our own `GET /mcp`:

- **Browser** (`Accept` contains `text/html`) → an HTML setup page
  (`UI.mcpSetup`) with per-agent MCP config snippets.
- **MCP client** (`Accept: text/event-stream`) or **curl** (`*/*`, or no
  `Accept`) → still 405, preserving protocol compatibility.

`Web.prefersHtml` is the discriminator — `text/html` in `Accept` is more
reliable than User-Agent sniffing. Filtering the library route (rather than
letting `Routes.++` pick the last of two conflicting `GET /mcp` routes) avoids
the startup "Duplicate routes detected" warning. `HEAD /mcp` stays an explicit
405. When adding a new agent to `UI.mcpSetup`, remember MCP client config
formats drift; keep the endpoint + Streamable HTTP transport as the stable fact
and note that agent docs are authoritative.

## HTML pages on phones

`UI.page` is phone first: a viewport meta tag (without it phones lay pages out
980px wide and shrink them), one stylesheet (`UI.pageStyle`) with classes instead
of inline styles (media queries can't override inline styles), a content column
with a small gutter, wrapping `pre` blocks, stacked form fields with 16px inputs
(iOS zooms into smaller ones on focus), and from `48rem` up the desktop layout:
fields in a row, the footer fixed to the bottom, Copy buttons in the code block's
corner. `UI.breakable` puts `<wbr>` after `.`, `:` and `/` so long qualified names
wrap at their separators; tests matching such HTML strip `<wbr/>` first. Check
layout with Playwright's `devices['iPhone 13']`: `document.documentElement.scrollWidth`
should equal the 390px viewport (no horizontal scroll). Only our own pages: javadoc
HTML served from jars is the publisher's.

## Tech Stack

- Scala 3 (3.10.x) with `-language:strictEquality`, `-deprecation`, `-Werror`
- ZIO 2 for effects, concurrency, and application wiring
- zio-http for HTTP server and client
- `for`-comprehensions for effect composition (no zio-direct; see below)
- zio-cache for in-memory caching (prefer `ScopedCache` when cached values own external resources — see "Caching disk-backed values" below)
- Postgres (Heroku Postgres, `pg_trgm`) for the symbol search index, via
  magnum / zio-magnum on a HikariCP pool; schema managed by Flyway
- sbt build tool

## Coding Style

### Effect Composition

Compose effects with `for`-comprehensions (or `map` / `flatMap` / `*>` where one step
reads better), per the `zen-of-scala` skill. Don't use zio-direct (`defer` / `.run`):
it was removed from this code base in Nov 2026.

```scala
for
  blocker <- ZIO.serviceWith[FetchBlocker](_.blocker)
  tmpDir  <- ZIO.service[TmpDir]
  result  <- doWork(tmpDir, blocker)
yield result
```

Keep a `for` flat: extract a complex sub-step into its own method returning a `ZIO`.
An effectful branch is an effect per branch (`cond.flatMap(c => if c then a else b)`,
`effect.when(cond)`); a `.run` inside an `assertTrue` becomes a bound value first
(`SymbolIndexSpec`'s `finds` checks a list of lookups at once). Align the `<-` / `=`
of a `for`'s enumerators.

zio-direct is off the classpath entirely since `zio-mavencentral` 0.19.0 and
`zio-http-guard` 0.4.0 dropped it (they used to bring it, and with it quill-util,
scalafmt and `scalameta_2.13`). Keep it that way when bumping them.

### Scala 3 Syntax

- Use Scala 3 indentation-based syntax (no braces for control structures, class bodies, etc.)
- Use `given`/`using` for implicits
- Explicit `given CanEqual` instances are required due to `-language:strictEquality`
- Use `enum` for ADTs (except state machine states: see "State machines")
- Use `.nn` for Java interop null assertions

### ZIO Patterns

- Services are provided via `ZLayer` and accessed with `ZIO.service` / `ZIO.serviceWith` / `ZIO.serviceWithZIO`
- Case classes wrapping ZIO types (e.g., `case class JavadocCache(cache: Cache[...])`) are used as service types
- `ConcurrentMap` with `Promise` for coordinating concurrent operations (use `putIfAbsent` for atomic coordination, `.ensuring` for cleanup)
- `HandlerAspect.interceptHandlerStateful` for middleware that passes state from incoming to outgoing handlers — avoid `FiberRef` for request-scoped state
- `ZIO.scoped` for resource management with `Client` and `Scope`
- `.orDie` for unrecoverable errors, `.ignoreLogged` for best-effort cleanup
- `forkDaemon` for background tasks that should outlive the current scope

### `Scope` usage conventions

Getting `Scope` right matters for the `ScopedCache`-backed javadoc/sources
caches — their per-entry finalizers delete the extracted directory, so the
cache reference must live until the last reader is done.

- **Layer-level Scope.** Use `ZLayer.scoped` (not `ZLayer.fromZIO` plus
  `Scope.default`) for layers that construct scoped resources. The layer
  owns a private `Scope` that is closed when the layer is finalized; the
  `Scope` does not leak into unrelated code paths. Examples:
  `javadocCacheLayer`, `sourcesCacheLayer` in `App.scala`.
- **Request-handler Scope.** zio-http's `ServerInboundHandler.writeResponse`
  creates one `Scope` per request and closes it **after** the response
  body has been fully written to netty (`scope.use(handler *> writeBody)`).
  Any `Scope` requirement at the `Handler` boundary is satisfied by that
  per-request scope. `Server.serve` enforces `HasNoScope[R]` on the
  outermost `Routes` environment, so Handlers must not expose `Scope` in
  their declared `R`; use `Handler.scoped[R]` to absorb `Scope` into the
  request scope when the inner ZIO legitimately requires one.
- **File-streaming handlers must not use a local `ZIO.scoped`.**
  `Handler.fromFileZIO` wraps the returned `File` in `Body.fromFile`,
  which opens the `FileInputStream` lazily when netty pulls the body. A
  local `ZIO.scoped` around `getDir` would close before netty opens the
  file, prematurely releasing the `ScopedCache` owner-count reference; a
  concurrent eviction could then delete the extracted directory
  mid-stream. Instead, keep `Scope` on the inner ZIO and wrap the
  resulting `Handler` in `Handler.scoped[R]` (see `Web.withFile`).
- **In-memory response handlers may use `ZIO.scoped`.** When the response
  body is fully materialized before the handler returns
  (e.g. `Extractor.javadocContents` → `markdownResponse`), a local
  `ZIO.scoped` is fine — the bytes are already in memory by the time the
  scope closes.
- **`forkDaemon` must not inherit a caller's `Scope`.** `forkDaemon` only
  changes the fiber supervision; the ZIO environment (including any
  `Scope`) is inherited as-is. If the parent's `Scope` closes while the
  daemon is still running, the daemon's subsequent `acquireRelease` /
  `addFinalizerExit` calls run the release immediately (the `Exited`
  branch in `zio.Scope.ReleaseMap.addDiscard`), leaving the daemon
  holding a reference that has already been released. Forked daemons
  that need a `Scope` must own it:

  ```scala
  // Correct: the daemon owns its Scope.
  def indexJavadocContents(gav): ZIO[…, Nothing, Unit] =
    ZIO.scoped(Extractor.javadocContents(gav).flatMap(…)).forkDaemon.unit
  ```
- **Don't declare phantom `Scope`.** If a method's body doesn't actually
  use `Scope` (e.g. `Extractor.latest` which only calls
  `MavenCentral.latest`), don't put it in the return type. The
  requirement propagates through every caller and forces them to either
  provide `Scope.default` or wrap in `ZIO.scoped` for no reason.
- **Don't wrap non-scoped effects in `ZIO.scoped`.** Every `MavenCentral`
  public method returns `ZIO[Client, …]` (they `ZIO.scoped` internally
  when needed). Wrapping them in an outer `ZIO.scoped` is dead code.

### ZIO Idioms

- Prefer `.delay(duration)` over `ZIO.sleep(duration) *> effect`
- Prefer `ZIO.foreachDiscard(option)(...)` over `ZIO.whenCase(option) { case Some(x) => ... }` for running an effect on an `Option`
- Prefer `ZIO.whenCase` only when matching on non-Option types or multiple cases

### `AllValuesAreNullable` gotcha (Extractor.scala)

`Extractor.scala` imports `zio.prelude.data.Optional.AllValuesAreNullable`, an
implicit conversion from any value to `Optional`. With it in scope, collection
calls on an `Array` can silently resolve through `Optional` instead of
`ArrayOps`: `text.split("\\s+").toList` produced `List(theArray)` — it compiled
only because of an `.nn`, and `filterContents` then matched nothing. In that
file, avoid `split(...).toList`/`List.from(array)`; use an `Iterator` (e.g.
`"\\S+".r.findAllIn(text).toList`) and cover such helpers with a pure test
(`SearchQuerySpec`). The same
conversion makes `String.nonEmpty` always true (a non-null `Optional`); use
`!s.isEmpty`.

### State machines

A flow of two or more dependent effectful steps with branches or fallbacks is an
explicit state machine on `StateMachine`. **The primary design goal is to make
invalid states unrepresentable**: a state the flow can't be in, or a move it
can't make, must not compile. `StateMachine.scala`'s scaladoc is the full
reference (the goal and how each part serves it, the model, errors, resources,
constraints, prior art, future improvements). It is meant to become a library,
so keep it free of this app's types. In short:

- A machine is a value `StateMachine[R, E, In, Out]`: only its input and output
  appear in its type. Build it from `step(f)` (one transition, returning the
  union of the states it may lead to), `andThen` (output into input),
  `on[A, Rest](m)` (run `m` on the `A` branch, pass `Rest` through; `Rest` is
  spelled out, Scala can't subtract from a union), `loop[A, B]` (repeat while
  the output is an `A`), `contramap`/`map`, and `named`. Declare the machine's
  type: an unhandled state shows up in the output and fails to conform.
- Each machine lives in its own object. Public: the input type, the output
  types (with `private[Machine]` constructors) and `val machine`. Private:
  intermediate states, transitions, smart constructors and inner machines
  (`Resolution.tiers` is shared by `Resolution.machine` and `.symbols`). So
  callers can't start partway, run a step alone, or forge a result. Group
  states with a sealed trait, not an enum (enum cases can't have private
  constructors). Add new machines to `MachineStatesSpec` (compile-time checks).
- A state holds exactly its valid data: no `Option` or flag that only some paths
  fill in, no `Boolean` result (make it two states), non-empty collections
  (`::`) where empty is meaningless, and no "empty list means the next step"
  (make that step a state).
- Expected outcomes are states; recoverable failures are error edges (catch and
  return a state); anything else fails `run` with `StateMachine.Failed`, which
  keeps the failing state's type name and the named machines it ran in. Retry
  inside a transition with a `Schedule`.
- Each run owns a `Scope` shared by all its steps: don't wrap `run` in
  `ZIO.scoped`.
- No parallel combinators (decided Nov 2026; reasons in the scaladoc's
  "Parallelism"): parallelism stays in ZIO at the call site, e.g.
  `ZIO.foreachPar(items)(machine.run)`, which gives each item its own `Scope`.
  Background work (`forkDaemon`) stays outside machines. Don't `race`
  precedence-ordered fallbacks (it changes the answer, and AI search costs per
  call). AI search's per-suggestion validation and index loads are not a
  machine: one parallel filter, then a straight `latest → index` in a daemon.
- Draw the topology in the machine's scaladoc.
- Machines: `SymbolSearch.Indexing`, `.Resolution`, `.NameSearch`,
  `Extractor.Detection`, `Web.ArtifactPage`, `Web.VersionPage`, `Web.LatestPage`, `ApiDocs`,
  `SymbolSource.Lookup`. Single-step
  handlers (one fetch plus error mapping) stay plain ZIO.
- Test a machine through its public `machine`/`run` only. Produce hard-to-reach
  outcomes with real conditions (`IndexingSpec`: a held guard entry for `Busy`, a
  held row lock for `Superseded`), not by calling private steps.
- No error edge from index failures to AI search: each AI call costs money
  (revisit with a cheap model).
- Not an IndexedStateT-style monad (tried Nov 2026; linear, loses state on
  failure), not a `Start/Next/Done` dispatch table (Nov 2026; leaked
  intermediate state types into the machine's type), and not Mechanoid (for
  long-lived event-driven entities).
- `scala.compiletime.testing.typeChecks` for compile-time tests: zio-test's
  `typeCheck` trips `-Werror` ("Catching Throwable"). Use `???` for arguments
  (explicit nulls reject `null`, which makes a negative check pass vacuously).

### Error Handling

- Domain errors are modeled as case classes (not exceptions)
- Union types for error channels: `ZIO[R, ErrorA | ErrorB, A]`
- `.catchAll` with pattern matching on error types
- `.orDie` only for truly unexpected failures (e.g., network errors during jar download)

### Project Structure

- All main source files are in `src/main/scala/` (flat, no packages)
- Single `object` per file (e.g., `App`, `Extractor`, `SymbolSearch`, `BadActor`)
- `App.scala` contains routes, middleware, layer wiring, and `run`
- `Extractor.scala` contains Maven Central download/extraction logic
- Tests in `src/test/scala/`, using `ZIOSpecDefault`
- `AppTest.scala` is a runnable dev server (not a test suite) on a fresh
  Postgres database from `PostgresContainer.freshDatabase`

### Testing

- ZIO Test with `ZIOSpecDefault`
- Tests provide their own layers (no shared test fixtures)
- `PostgresContainer.freshDatabase` for tests needing the symbol index. One
  Testcontainers Postgres per test JVM; Flyway migrates a template database
  once and each spec (each test, with `provide`) gets its own clone, dropped
  afterwards. Container starts and `CREATE DATABASE` share a lock, since
  rootless Docker races when two ephemeral ports are published at once.
  Requires Docker (available on CI and locally). Forked test JVMs raise
  `-XX:MaxMetaspaceSize` to 512m (`Test / javaOptions` in `build.sbt`) because
  Testcontainers + docker-java load far more classes than the production 96m
  cap allows.
- `JarCache.get` wraps the shared cache entry in a new `JarHandle` on every
  call, so compare handles by `meta` (one instance per entry), not with `eq`.
- Tests that hit the live Maven Central get `@@ MavenCentralRetry.aspect` per
  test (up to 5 retries, 2 s exponential backoff, each retry logged at WARN);
  tests that don't touch the network don't, so they fail at once. Specs that
  call Maven Central provide `LoggingClient.layer` instead of `Client.default`:
  it logs every request at INFO with status, URL and the `server` / `cf-ray` /
  `cf-cache-status` / `age` headers. A failure is cached nowhere (`JarCache`,
  `LatestCache`), so a retry refetches. Every request for an uncached GAV costs
  `new-key` budget (30 per IP per 10 minutes), and every uncached group or
  artifact name `metadata-miss` budget (300), so `AppSpec`'s shared guard
  (`suiteGuard`, and the other specs' guards) allows 10,000 of each; otherwise
  retries during an outage would turn into 429s. The crawler-budget test builds its own default guard per attempt.
- `KotlinLibsSpec` covers Kotlin libraries on every surface (Extractor, REST, browse,
  `/llms`, MCP). Current Kotlin Multiplatform releases (kotlinx-coroutines, okio,
  splitties) publish no javadoc jar or an empty one (only a manifest), and neither
  their POMs nor their Gradle `.module` files point at docs anywhere else (only
  `documentation`/`sources` variants), so the KDoc in the sources jar is all there is,
  and `KotlinSource` reads it: every docs surface serves those declarations (each
  library in the spec has one `Expected` declaration checked end to end). Reading a
  raw entry of a manifest-only jar still fails with `Extractor.EmptyJar`, worded
  "is empty … use list_source_files", never "pass a valid link"; `VersionPage.EmptyJavadoc`
  and `Web.symbolsMarkdown`'s empty note remain for jars whose sources hold nothing
  readable. Sources jars are laid out by source set (`commonMain/`, `jvmMain/`).
- Dokka's markdown (GFM) javadoc (okio-jvm 3.0.0–3.16.0: `.md` pages, no `index.html`) is
  the `Format.Dokka` detection step: `Extractor.parseDokkaPackageList` reads each module's
  `package-list`, whose `$dokka.location:` lines are `<pkg>/<Classes>/<callable>/<params>/
  PointingToDeclaration/`, a `\u001f` (unit separator), then the page path. Classes and
  top-level declarations become symbols; members don't. `index` falls back to `index.md`,
  and `.md` pages read through `javadocSymbolContents` get their links rewritten to jar
  paths (`markdownSymbolContents`). Triple-quoted Scala strings don't process `\u`
  escapes, so the parser test substitutes the separator in.
- `MockInference.layer` as fallback when Heroku inference is unavailable
- `TestAspect.withLiveClock`, `TestAspect.withLiveRandom`, `TestAspect.withLiveSystem` as needed
- `TestAspect.sequential` for tests with shared state
- When tests are run, store the results in a file so you can reference the results without re-running the tests
- If something is broken and doesn't make sense, your first task is reproduce the issue in a test

### Heroku Constraints

- 1GB memory quota on the Standard-2X `web` dyno (includes JVM heap +
  off-heap RSS + page cache from disk files + swap). In Nov 2026 it sat at
  ~1,000MB: ~800MB RSS (only ~310MB of it heap + non-heap) and ~200MB page
  cache. The JVM caps in `build.sbt` (`MaxMetaspaceSize=96m`,
  `MaxDirectMemorySize=96m`) date from the old 512MB dyno, and only apply to
  a forked `sbt run`: the start script Heroku runs doesn't get `javaOptions`.
  Production (checked on a one-off dyno, Nov 23) runs with metaspace uncapped,
  `ReservedCodeCacheSize` 240MB, `MaxDirectMemorySize` = `-Xmx`, G1 with 8
  `ParallelGCThreads` (the dyno shows 8 CPUs) and no `G1PeriodicGCInterval`.
- RSS grows after every restart (Nov 13: 450MB at boot to ~900MB after 11 h,
  ~40MB/h) while the JVM's own heap + non-heap committed stays ~370MB, so the
  growth is native memory. Swap and R14 start once RSS passes ~870MB. Before the
  Nov 12 crawler fixes this took about 2 h and R14 ran most of the day.
- The buildpack sets `JAVA_OPTS=-XX:MaxRAM=1073741824 -Xmx671m` (the start
  script honors it) and `JAVA_TOOL_OPTIONS=-XX:+ExitOnOutOfMemoryError`.
  `MALLOC_ARENA_MAX=2` was set as a config var on Nov 13 (v249, issue #265);
  in the following week R14 happened once (Nov 19), so keep it.
  buildpack-scala defaults it too (jamesward/buildpack-scala#13).
- Heroku exposes config vars to the build, and sbt reads `JAVA_OPTS`, so the
  runtime `-Xmx400m` also capped the build's sbt heap: compiling zio-http-mcp and
  zio-mavencentral from source then ran out of memory. `.sbtopts` sets
  `-J-Xmx2g`, which takes precedence for sbt; the app's start script doesn't read it.
- Override JVM flags with the `JAVA_OPTS` config var (heroku/jvm appends it
  after its defaults; the last flag wins). Not `JAVA_TOOL_OPTIONS`: the JVM
  reads it before the command line, so `-Xmx671m` beats an `-Xmx` there.
- Since Nov 23 (v254, issue #265) `JAVA_OPTS=-Xmx400m -XX:G1PeriodicGCInterval=60000`:
  the heap used peaks at ~160MB, and a smaller heap also lowers the default
  direct-memory cap. It worked: over Nov 24–27 RSS stayed flat at 350–530MB
  with no swap and no R14, so #265 was closed. If heap is ever too small,
  `-XX:+ExitOnOutOfMemoryError` restarts the dyno.
- Memory history (7 days, 10-minute or hourly buckets; `heroku logs` only covers
  minutes) comes from the Heroku Metrics API with `heroku auth:token`:
  `https://api.metrics.heroku.com/metrics/<app-id>/dyno/memory?start_time=…Z&end_time=…Z&step=10m&process_type=web`
  (also `dyno/errors` for R14/R15 counts, `dyno/load`, `router/status`).
- Ephemeral filesystem — extracted jars on disk contribute to page cache memory pressure
- Single dyno (`web.1`) — all traffic hits one instance
- 30-second request timeout (H12 error)
- H27 ("Client Request Interrupted") on a big file is a client hanging up
  mid-download; the request log still says `Http request served` 200.
- `Web.withFile` reads jar entries up to 1 MB whole and streams bigger ones in
  64 KB chunks (`Extractor.javadocEntry`, `Content-Length` from
  `JarHandle.entrySize`). Streaming every file made a first page load of
  `dev.zio:zio_3:2.1.27` (32 files) ~40% slower; a paused 20 MB download read
  whole held 20 MB of direct memory, streamed ~220 KB. `FileServingSpec`
  measures both, checks caching headers / 304 / HEAD for every file a real
  page loads, and checks that aborted downloads release the jar entry, file
  descriptors and direct memory. A zero-length `Body.fromStream` never
  completes, so don't stream empty entries.
- A jar cache miss waits at most `Extractor.missWait` (20 s) and then answers a
  503 + `Retry-After`. The fetch runs on a daemon fiber, so it keeps going when
  the request gives up and the retry is a cache hit. Before this, slow ~20 MB
  `vaadin-platform-javadoc` misses showed up as H12s (incident javadocs-29916434).
  Tests whose results depend on Maven Central's live "latest" compare against
  `Extractor.latest`, not a pinned version (jQuery 4.1.0 broke `AppSpec`).
- `-XX:+ExitOnOutOfMemoryError` — OOM kills the process immediately
- When running the `heroku` command you must not specify an app name
- Release phase: the Procfile's `release: bin/flyway-migrate` applies Flyway
  migrations before a new release serves traffic; a failure aborts the release.
  The old release keeps running while it migrates, so a migration must work
  with the code already deployed (add, then use; never drop what live code reads).

### Symbol index (Postgres)

`SymbolIndex.scala` holds the queries, `SymbolSearch.scala` the orchestration,
`Db.scala` the pool, and `src/main/resources/db/migration` the schema.

- Schema: `artifact` (one row per groupId:artifactId, with `indexed_version`)
  and `symbol` (`artifact_id`, `fqn`, generated lower-case simple `name`).
  Only the newest indexed version's symbols are kept; an older version never
  overwrites a newer one (`SymbolIndex.supersedes`, Maven version order). A
  re-index replaces an artifact's symbols in one transaction.
- Add schema changes as a new `V<n>__name.sql`. Never edit an applied one;
  Flyway checksums them and the release would fail.
- `symbol_to_artifact` tries, in order: artifact-name match
  (`search_artifacts`), full name containing the query (trigram `ILIKE`),
  similar simple name (`pg_trgm` `%`, only artifacts within 0.1 of the best
  score, top 20; skipped for dotted queries, which go to AI search instead),
  then AI search. Don't stop at
  exact-name matches: an exact match is always a containing match, so an
  exact-first tier hides other artifacts (production regression: `jev`
  returned 2 artifacts instead of 9). Queries under 3 characters (the trigram
  minimum) only match exactly. Each tier logs `"Symbol search"` with `match`
  and `durationMs`.
- Indexing (`SymbolSearch.Indexing`), symbol search (`SymbolSearch.Resolution`)
  and artifact-name search (`SymbolSearch.NameSearch`) are `StateMachine`s (see
  "State machines" under Coding Style).
- Browsing adds artifacts to the index: loading a javadoc jar's `index.html`, or a version
  page with no `index.html` (`VersionPage.SourceDocsIndex` / `FileList`, via `Web.indexBrowsed`),
  runs `indexJavadocContents`, as do the MCP/REST javadoc tools. Search only finds indexed
  artifacts, and a name match on an unrelated artifact stops it before AI search ("kotlin
  coroutines" found only `cloud-kotlin-coroutines` until kotlinx-coroutines was browsed).
- `SymbolIndex.indexable` drops doc pages that aren't symbols (`index-all`,
  `.static-page`). LIKE wildcards in queries are escaped (`escapeLike`).
- GIN trigram indexes bloat ~4× under per-artifact rewrites; compact with
  `reindex index concurrently symbol_fqn_trgm_idx` (and `symbol_name_trgm_idx`)
  via `heroku pg:psql`.
- The pool starts even if Postgres is down (`initializationFailTimeout = -1`):
  browsing javadocs doesn't depend on the index, and search fails (logged)
  until the database is back.
- **Outages and read-only mode** (`Db.Health`, `DbOutageSpec`): each store
  (`maven-cache`, `source-docs` (shared with `SymbolSource`), `symbol-index`)
  learns from its failures' SQLSTATE. Unreachable (08/28/57P/53300, a Hikari
  timeout) skips all its queries for 30 s; read-only (25006/42501, e.g. during
  a Heroku plan change) skips writes and keeps reads. Skipped queries fail with
  `Db.Skipped`, which callers don't log; the state changes log once (`Database
  unreachable` / `Database read-only` / `Database back`). Work only worth doing
  if it's saved checks `writable` first: sources aren't parsed (`JarBusy`),
  definitions aren't located (`SymbolSource.Unavailable`), indexing is skipped.
  Failed queries go through `Db.logQueryFailure`: WARN while the database is
  unreachable or read-only, ERROR for anything else (a bad query, data Postgres
  refused), because heroku-ops counts a JSON line's `level` ERROR/FATAL and acts on
  them. Keep that split when adding a store: transient conditions WARN, bugs ERROR.
  JSON for `jsonb` goes through `Db.jsonWithoutNul` (drops NUL from the values):
  stripping `\u0000` from encoded JSON text broke a doc comment that names
  `'\u0000'` (kotlin-stdlib) into an invalid `\'` escape (`DbWritesSpec`).
  On the Dec 5 2026 essential-2 upgrade the rotated role was "not permitted to
  log in" for ~3 minutes after the dyno restarted: every query had waited 5 s.
- `Db.connectionTimeout` (5 s) is how long a query waits for one of the 5 pool
  connections. Keep it well under Heroku's 30 s router timeout: at Hikari's
  default (30 s) a busy or unreachable database turned `/sitemap/...` requests
  into H12s. DB-backed browse routes answer 503 + `Retry-After` when the index
  is unavailable, and the sitemaps query by group (`allGroupIds`,
  `groupArtifactsIn`), never the whole `artifact` table per request.


### Definitions by name (`get_symbol_source`, #282)

Agents knew a symbol (`zio.http.SSLConfig.fromResource`), not its file, so they
unzipped jars from the local Coursier cache instead of using `get_source_file`.
`get_symbol_source` (and `/api/symbol-source`) takes coordinates (`version`
defaults to the latest release) and an fqn, and returns each matching definition's
path, line range and numbered lines, from its doc comment to its end.

- `SourceLocations` locates every definition of a file, private ones and members
  too (not locals), with the same parse-only parsers as `SourceDocs` (Java,
  scalameta, `KotlinSource.locate`). Bump `SourceLocations.version` when output changes.
- Computed on demand, stored in Postgres (`V4__symbol_source.sql`: `symbol_sources`
  per version, `symbol_source` per definition), pruned after 30 days unread. Store
  on-demand computed data in Postgres, not in memory caches. Locating shares
  `SourceDocsStore`'s one-parse-at-a-time semaphore and daemon pattern (`JarBusy`
  after `missWait`). Postgres down fails with `SymbolSource.Unavailable` ("retry"):
  no whole-jar parse per request.
- Matching: exact fqn, then any case, then `%.<symbol>` (no package);
  `Outer$Inner`, `Type#member(args)` are normalized. No match: the error lists the
  closest fqns (`pg_trgm` `similarity`, whole name or last segment).
- `SymbolSource.Lookup` is the `StateMachine`. Answers stay under
  `SymbolSource.maxChars` (20,000) unless `full`: when definitions don't all fit,
  each gets an equal share, and a bigger one is an outline (members collapsed to
  their signature line with `[… lines a-b]`).
- TASTy positions were the alternative for Scala 3 (exact, but needs the main jar
  and tasty-query, and covers Scala 3 only); not used.

### Docs read from sources jars

When a version publishes no javadoc jar, or one that lists no symbols (log4j-api
3.0.0-beta2, quarkus-core 4.0.1, circe-core_3 0.15.0-M1, kotlinx-coroutines,
okio, splitties), its Java, Scala and Kotlin API is read from the sources jar instead:

- `SourceDocs` (pure): JavaParser for `.java`, scalameta for `.scala` (Scala 3, then
  2.13, then 2.12 dialects). **Parsers only**, no symbol solver, compiler or
  evaluation, so a hostile jar can only cost parse time; limits on file size,
  declarations and members bound that, and a `StackOverflowError` skips the file.
  It yields public/protected types (and Scala top-level definitions) with their
  signature, doc comment rendered as markdown, and public members. Bump
  `SourceDocs.parserVersion` when the output changes: stored rows from an older
  parser are parsed again (2 added Kotlin).
- Signatures go through `SourceDocs.oneLine`, which strips `//` and `/* */` comments
  (nested, string literals kept) before joining lines: sliced from the source, a
  signature can hold comments between annotations, and on one line a `//` reads as
  hiding the rest (splitties' `AppCtxInitializer`, parser version 3). Scala's
  `StringBuilder` has no `append(text, start, end)`: such a call compiles by
  auto-tupling and appends `(text,start,end)`; use `substring`.
- `KotlinSource`: `kotlin-compiler-embeddable`'s PSI parser (as ktfmt / ktlint use
  it), parse-only. The environment is built once and kept (~0.5 s, ~10 MB heap,
  ~3,500 classes; Nov 2026 spike: 148 MB RSS for a whole JVM parsing coroutines'
  163 files in 0.4 s), and `createFile` is serialized. Its extension storage is
  set empty, which Kotlin 2.4 requires and which also means no compiler plugin
  loads. Classes, interfaces, objects (an unnamed companion is `Companion`), enums,
  top-level functions/properties/type aliases; `private`/`internal` and KDoc
  `@suppress` are skipped. KDoc is markdown already: `renderKdoc` turns `[Symbol]`
  links into code and `@tags` into sections. A multiplatform jar repeats
  declarations (`expect` in `commonMain`, `actual`s per platform): `parseAll` keeps
  the first documented copy. The environment API isn't stable (2.4 broke the
  setup), so keep the compiler pinned. Dokka was measured as the alternative (much
  better rendering, but 20 s and 554 MB RSS for coroutines' `commonMain`, and it
  fetches external links by default): only viable in a separate worker process.
- `SourceDocsStore`: Postgres (`V3__source_docs.sql`: `source_docs` per version,
  `source_doc` per declaration, members as jsonb, inserted with one
  `jsonb_to_recordset`), so a version is parsed once (`SourceDocsFallbackSpec`
  counts "Sources parsed" logs). One parse at a time (a semaphore: a big jar takes
  seconds and ~100MB of transient heap), on a daemon shared by concurrent requests;
  a request waits `Extractor.missWait` and then gets `JarBusy` (503, retry), logged as
  `Sources parse busy` and counted as `sourcesParseBusy` in `cache stats`. The sources
  jar is fetched before the permit (`SourceDocsStore.whenSources`, also used by
  `SymbolSource`), so a version without one answers at once: when a client walked
  microsoft-graph's versions (~65 s of parsing each), unrelated not-found pages waited
  behind the parses and answered 503 (#283, `ParseBusySpec`). Reading the entries stays
  inside the permit, a batch at a time (`SourceDocsStore.readSources`: at most 8 MB / 64
  files of text in heap, each file capped at its real size), and a version's read stops
  after `parseBudget` (3 min) or enough declarations, saving what it has (`complete=false`
  in the log) so it isn't read again. Pruned
  daily after 30 days unread. A version with no Java, Scala or Kotlin is stored
  with 0 declarations, so it isn't re-read.
  Size (Dec 5 2026): `source_doc` was 1.4 GB of the 1.7 GB database, about 860 MB
  of it microsoft-graph (empty javadoc jar, 24 MB sources jar: 20,000 declarations,
  ~26 MB per version, 33 versions walked by a client, none read again). 4,000 of
  4,145 stored versions were read once. The plan allows 32 GB, so 30-day retention
  stays; if it ever needs cutting, prune versions read only at parse time sooner. Coordinates holding NUL skip
  the database, as in `MavenCache` (`MalformedCoordinatesSpec` caught the WARN).
- `ApiDocs` (a `StateMachine`): javadoc symbols if any, else the sources. MCP, REST,
  `/llms` and the symbol index call `ApiDocs.contents` / `.page` / `.index`, not
  `Extractor` directly. A declaration's `link` is `source-docs/<fqn>` (`$` suffix
  for a Scala object, which can share its companion's fqn); `page` only falls back
  for such links, and an unknown one is `JavadocFileNotFound`, not a re-parse.
  `/llms` links them to `/api/javadoc-symbol`.
- Browse pages (`SourceDocsPages`): `VersionPage` checks the sources before "empty"
  or "no javadoc" (`SourceDocsIndex`, declarations by package), and
  `/{g}/{a}/{v}/source-docs/{id}` renders a declaration (`Web.sourceDocResponse`; markdown
  for `Accept: text/markdown`; a version with a usable javadoc jar serves that path
  from the jar). Doc markdown becomes HTML through commonmark with `escapeHtml` and
  `sanitizeUrls`: the comments come from untrusted jars, so raw HTML is shown as
  text and `javascript:` links are emptied (`SourceDocsSpec` checks hostile input).
  Everything else goes through the template DSL, which escapes text.
- scalameta is `"org.scalameta" %% "scalameta"` (the Scala 3 build). The umbrella
  module, not `parsers` alone: `Input` and `.syntax` live there. Before the
  libraries dropped zio-direct this had to be the 2.13 build, because zio-direct's
  scalafmt brought `scalameta_2.13` and two builds of one library can't share a
  classpath.

### Maven Central access

Balances latency, freshness, and load on repo1 (Nov 2026 design):

- **Mirrors** (zio-mavencentral `MavenCentralRepo`, 0.18.0): repo1 is
  authoritative; Google's GCS copy (`maven-central.storage-download…`) is the
  fallback. It lags new artifacts by up to a day (seen: 17 h) and has no HTML
  listings. Metadata asks repo1 first; jars and POMs ask GCS first (one GET,
  `JarCache.mavenCentralDownloader`), and repo1 when GCS doesn't have them.
  **Only repo1's 404 is "not found"**: a GCS 404 while repo1 can't be asked is
  the temporary `NotFoundOnFallback`. Since 0.20.0 a repo1 404 for metadata or
  a listing is checked against GCS (file or bucket listing): Maven Central
  never removes what it published, so a GCS copy proves repo1 wrong, is served,
  and is logged at WARN (`Authoritative mirror said not found; a fallback has
  it`). On 2026-12-04 repo1 answered 404 for every metadata path and listing
  to GitHub Actions for ~15 minutes, failing CI. repo1 has a 20/s (burst 50) budget; over
  it, GCS answers what it can. Breakers trip on failure rate (50% over 30 s, ≥10
  calls), probe after 30 s, back off to 10 min; 5 s per-attempt timeout.
  `repo.maven.apache.org` is the same Cloudflare endpoint as repo1 (not used).
  A jar body that stalls for 30 s fails the download (upstream-unavailable),
  so a stuck transfer can't hold a fetch slot forever (#268's follow-up).
- **Postgres cache** (`MavenCache`, `V2__maven_cache.sql`): versions (1 h, or
  10 min when GCS served it; served stale and revalidated in the background with
  a 304, but a row older than 6 h, `metadataMaxStale`, is refreshed before
  answering: a rarely read row served stale gave the old latest after a release, #277), group listings (24 h), repo1's "not found" (1 h; 1 day for malformed
  coordinates), missing javadoc/sources jars (7 days for a published version).
  A version or artifact missing from a cached row refreshes it at once (at most
  every 5 / 10 min). Stale rows are served when Maven Central is down. Rows not
  read in 30 days are pruned daily. NUL can't be stored in `text`, so such keys
  skip the cache. `LatestCache` is a 1-minute memory tier over it.
- **What still needs repo1 alone**: group listings (GCS's bucket API is the slow
  fallback, 10 s cap; `dev.zio` takes ~25 s) and anything published in the last
  day.
- Tests: `MirrorSpec` (library, fake mirrors), `MavenCacheSpec` (fake mirrors +
  Postgres).

### Security probe filtering

All flood, crawler and probe handling goes through zio-http-guard's `Guard`,
configured in `JavadocsGuard` (detectors: `probe-shape`, `new-key`,
`metadata-miss`, `client-hints`) and tuned with `GUARD_*` config vars. Don't add separate
limiter middleware (the old `BadActorMiddleware` and per-User-Agent
`CrawlerLimiter` were removed: the latter 429'd Googlebot on cached pages).
`/llms/{g}/{a}/{v}` (the markdown symbol listing) fetches a jar too, so
`JavadocsGuard.browsedGav` counts it like `/{g}/{a}/{v}`: before, Meta's crawler
used it for half of all jar downloads without touching its budget.
The same budget covers the `/api` operations and MCP tools that read a jar
(`JavadocsGuard.apiJar`, and `mcpAsApi`, which reads a `tools/call` body as the
`/api` request it mirrors; zio-http aggregates request bodies, so reading it
doesn't consume it), and a sources jar counts against `SourcesCache`. Only
conditional requests that `GavCacheMiddleware` answers with an early 304 (jar
entries, 4+ segments) skip it: `/{g}/{a}/{v}` with `If-None-Match` used to.
Each declared crawler gets one `new-key` budget (uncached GAVs per window)
across all its IPs (`ClientKey.crawlerOrIp`); a per-IP budget let Meta's
crawler, rotating through dozens of IPs, download a jar every ~10 seconds and
push the dyno into swap. A rate-limit verdict doesn't flag the client, so a
limited crawler still gets cached pages.
`metadata-miss` (Dec 2026 adversarial review) is a second `NewKeyPerClient`, under
its own name and log reason, for what requests read before any jar: a group
listing or an artifact's versions (`JavadocsGuard.Metadata`). It covers `/{g}`,
`/{g}/{a}` (which, for a name that isn't an artifact, also reads the listings of
`g.a` and `g`), `/{g}/{a}/latest/...`, `/{g}/{a}/badge.svg`, `/llms/{g}/{a}`,
`/api/latest-version`, `/api/symbol-source` without a version, and the MCP tools
mirroring the last two (`get_latest_version`, `get_symbol_source`). It costs only
when `MavenCache` would wait on Maven Central (`MavenCache.versionsLookup` /
`listingLookup`: no row and no remembered "not found", a versions row past
`metadataMaxStale`, a listing that lacks the wanted artifact and is past
`unknownArtifactRefresh`), so cached names stay free. The lookup is one indexed
Postgres query or two; the guard remembers a "cached" answer in memory for
`JavadocsGuard.metadataCachedFor` (1 minute), so a hot name (a README badge, a build
tool's `latest-version`) costs the 5-connection pool one lookup a minute, not one per
request. Misses are never remembered, so random names can't grow the memo. Before it, a client asking for random names
spent repo1's one 20/s budget (each name 1–2 repo1 requests, "not found" cached
for an hour), so everyone else's metadata came from GCS (up to a day stale),
`dev.zio`'s listing failed on GCS's 10 s cap, and what only repo1 can confirm
answered 503. `MetadataMissSpec` checks every route against fake mirrors.
`mcpAsApi` maps snake_case tool arguments (`group_id`) to the `/api` names: before,
they skipped both budgets. A version named `latest` on `/api` and `/llms` costs jar
budget (only browse paths resolve `latest`; those fetched a jar of a version named
"latest" with no budget).

Budget config vars (defaults in `JavadocsGuard`; zio-http-guard's README has the rest):

| Variable | Default | What |
|---|---|---|
| `GUARD_NEW_KEYS_PER_CLIENT` / `GUARD_NEW_KEYS_WINDOW` | 30 / 10m | uncached jars (GAVs) per client |
| `GUARD_METADATA_NEW_KEYS_PER_CLIENT` / `GUARD_METADATA_NEW_KEYS_WINDOW` | 300 / 10m | uncached group listings and artifact versions per client |

Both are per IP, or per declared crawler across its IPs. The jar budget is about a
version page every 20 s for 10 minutes; a person reads far fewer. The metadata
budget is ten times that, because a name costs a few small repo1 requests instead of
a jar download: a person browsing, a build checking its dependencies'
latest versions (most are cached) or an agent looking up dozens of artifacts stays
well inside it, while one client at the limit gets at most ~2.5 repo1 requests a
second (300 × up to 5 for a non-artifact `/{g}/{a}`, over 600 s), an eighth of
repo1's budget. `GUARD_DISABLED_DETECTORS=metadata-miss` turns it off; `GUARD_MODE=observe`
logs what it would refuse (`reason=metadata-miss`).
The guard runs before browse routes can interpret arbitrary paths as Maven
coordinates. Keep generic probe classification in `zio-http-guard`'s
`Probe.suspectPath` (used by `probe-shape`), not as a growing list of
javadoccentral routes:

- Match stable path shapes/segments (hidden files such as `.env*` anywhere in
  the path, dynamic scripts, CMS/debug probes), rather than only exact paths.
- A probe gets a cheap 404 before the protected handler runs, and flags the
  client: its later requests get the guard's block response (a tiny `200`)
  for `GUARD_FLAG_FOR` (10m).
- Include negative matcher tests for valid Maven coordinates and nested javadoc
  resources. In particular, preserve root `/.well-known` endpoints and avoid
  treating group IDs such as `com.php` or classes such as `Environment.html`,
  `Dockerfile.html`, and `Actuator.html` as probes.
- Validate guard changes here with `../zio-http-guard` in `.local-deps`. Production still uses
  the published `zio-http-guard` version pinned in `build.sbt`, so deployment
  requires publishing the library and bumping that pin.

### Hostile input (Dec 2026 adversarial review)

A jar is its publisher's, and every request is anyone's. On one 1 GB dyno with
`-XX:+ExitOnOutOfMemoryError` and a 30 s router timeout, unbounded memory is a
restart on demand and unbounded CPU an outage, so:

- **Jar entries**: never `JarHandle.readEntry`/`readEntryString` (they trust the
  central directory's size, and `ZipFile` inflates past it: 100 KB claiming 100
  bytes read as 100 MB). Use `Extractor.readEntryBytes`/`readEntryText` with a
  limit (`maxEntryBytes` 16 MB, `maxIndexBytes` 32 MB, `SourceDocs.maxFileBytes`);
  too big is `JarCache.UpstreamCorruptError`. Streamed entries are cut at their
  `Content-Length`. `UntrustedJarSpec` builds such a jar.
- **Corrupt compressed data**: read entries with `JarHandle.entryStream` (or the
  `Extractor` readers), never the deprecated `streamEntry`, which dies on it. Bad
  data is `JarCache.UpstreamCorruptError`, served like any corrupt jar. A streamed
  entry reads its first chunk before the response, so data that's bad from the
  start is caught there; bad data further in fails the body with
  `Extractor.CorruptEntry`, logged at WARN, and zio-http closes the connection
  (its `Content-Length` can't be met). Before, each request for such a page was a
  defect logged at ERROR, which heroku-ops reports as an incident.
- **Regexes on caller input**: `get_source_file`'s `grep` matches through
  `Extractor.Deadline` (`grepBudget` 2 s, `maxGrepChars` 500, on a blocking
  thread): `(.*.){10}#` ran 40 s+ per line before. Regexes over publisher text
  must not backtrack: bound the input (`SourceDocs.maxRawDocChars`) and avoid
  overlapping quantifiers (the Scaladoc `[[link]]` regex was quadratic).
- **AI search** has its own budget (`SymbolSearch.AiBudget`: `AI_SEARCH_PER_CLIENT`
  20, `AI_SEARCH_TOTAL` 300 per `AI_SEARCH_WINDOW` 1h, by the guard's `client_ip`
  log annotation), takes queries up to 200 characters, quotes them in the prompt
  without backticks or control characters, and indexes at most 5 suggestions.
  Over budget is an `expected` `SearchError` (logged at INFO, not ERROR). An answer that
  isn't the expected JSON finds nothing and is WARN.
- **Postgres**: `statement_timeout` 20 s on every connection (`Db.statementTimeout`;
  bulk-write transactions `set local` 120 s); 57014 is WARN, not a query bug.
  Symbol-name parts under 3 characters are dropped from `containing` (no trigram:
  a full table scan).
- **Headers**: `Vary: Accept` on GAV paths (a page is HTML or markdown by `Accept`
  under year-long `immutable` headers) and `X-Content-Type-Options: nosniff` on
  everything (`Web.withResponseHeaders`, which also sees the early 304s).
- **Maven Central metadata**: uncached group and artifact names cost `metadata-miss`
  budget per client (see "Security probe filtering"), so one client can't spend
  repo1's shared 20/s on random names.
- Error bodies never carry a driver's or provider's message (`SearchError`,
  `artifactSearch`, `/llms`): log it, answer with what to do.
- Still open: publisher HTML/JS is served on the app's own origin (a CSP `sandbox`
  breaks frames-era javadoc and `localStorage`; the fix is a separate origin for
  jar content); the name tier of `symbol_to_artifact` stops at any artifact whose
  name contains the query, so a published `…:objectmapper-…` hides jackson-databind;
  zio-mavencentral's own `readEntry` should cap reads too; the native
  `html-to-markdown` converter gets publisher HTML of up to `maxRawDocChars`;
  `/{g}/{a}/latest/{path}` fetches the latest version's javadoc jar (`LatestPage.find`)
  without jar budget, since the guard can't know the version before resolving it (its
  metadata read is budgeted); background revalidation of cached rows (older than
  `metadataTtl` / `listingTtl`) reaches repo1 without budget, once per row per TTL;
  AI search's `MavenCentral.isArtifact` and `Extractor.latest` skip `MavenCache`
  (bounded by `AiBudget`).

### Caching disk-backed values

`JavadocCache` and `SourcesCache` wrap `zio.cache.ScopedCache`, not the plain
`Cache`. This matters because:

- `zio.cache.Cache` has **no eviction callback**. When an entry is removed
  (capacity overflow, TTL expiry, explicit invalidate), the in-memory map
  just drops the reference. If the cached value owns external state (like
  an extracted directory on disk), that state leaks.
- `zio.cache.ScopedCache` gives each entry its own `Scope`. Eviction closes
  the scope, which runs any finalizer registered inside the lookup. Per-
  entry reference counting inside `ScopedCache` ensures a concurrent reader
  is not cut off mid-read when eviction fires.

The pattern used here:

```scala
// Scoped lookup — returns ZIO[Scope, E, File] and registers a cleanup finalizer.
def javadoc(gav: GAV): ZIO[Client & TmpDir & Scope, NotFoundError, File] =
  for
    dir <- extractTo(tmpDir, gav)
    _   <- ZIO.addFinalizer(deleteDirBlocking(dir).ignoreLogged)
  yield dir

val cache = ScopedCache.makeWith(capacity, ScopedLookup(Extractor.javadoc)):
  case Exit.Success(_) => javadocCacheTtl
  case Exit.Failure(_) => Duration.Zero
```

Callers consume `getDir` inside `ZIO.scoped` so their owner reference is
released after use. `ScopedCache` also runs its own background TTL sweeper
(once per second) — no custom janitor is needed.

#### `Pending` dedup is not guaranteed — use `FetchBlocker`

`ScopedCache` tries to dedup concurrent lookups via its internal `Pending`
state, but that is **not pinned in the map**: `trackAccess` treats every
map entry the same, and if a `Pending` entry becomes the LRU under
capacity pressure it gets dropped (its `cleanMapValue` case is a no-op).
A subsequent `get` for the same key will then start a second concurrent
lookup — breaking the dedup contract.

For the javadoc/sources caches this matters because two concurrent
lookups that both call `MavenCentral.downloadAndExtractZip` into the
same `javadocDir` race inside `Files.copy(..., targetPath)` (no
`REPLACE_EXISTING`), surfacing as
`FileAlreadyExistsException` on files like `META-INF/MANIFEST.MF`.

The fix is `Extractor.FetchBlocker`: a pair of
`ConcurrentMap[GAV, Promise[NotFoundError, Unit]]` that sits in front of
the extraction. First fiber wins `putIfAbsent` and owns the extraction;
others await its `Promise`. Owner uses `.onExit` to complete the promise
and remove the map entry on success, failure, or interrupt. This pattern
is generally useful any time a cached value's construction has side
effects that can't safely run concurrently for the same key.
