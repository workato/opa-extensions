# CLAUDE.md — workato-agent-extension-demo

Module-level invariants for Claude agents. Workspace-level orientation
lives in `../CLAUDE.md`; customer-facing walkthroughs (dev workflow,
testing commands, deploy instructions, Workato publishing) live in the
sibling `README.md`.

> **For the full walkthrough — six-step development workflow, running
> tests, writing Ruby specs, VCR cassette authoring, publishing a
> connector to Workato — read [`README.md`](README.md).** This file keeps
> only the invariants a maintainer needs when changing `build.gradle`,
> adding an extension, or wiring a new connector. If something looks
> under-explained here, the README expands on it.

> **This file doubles as a copy-paste template for Claude agents on your
> own extension repo.** When you adopt one of the sample extensions as a
> starting point for a real extension in a separate repository, drop a
> copy of this `CLAUDE.md` next to your extension code. Most sections
> apply verbatim and keep your agents aligned with the invariants the
> Workato on-prem agent assumes. A small set of lines references this
> workspace's Gradle layout and must be rewritten for your module — all
> of them are called out inline with `TEMPLATE NOTE:` tags. In short:
>
> - **Universal sections** (keep verbatim): [Extension implementation
>   invariants](#extension-implementation-invariants--do-not-violate),
>   [Workato custom connectors (Ruby)](#workato-custom-connectors-ruby),
>   [Mandatory `*ExtensionDeployedTest`](#mandatory-extensiondeployedtest-for-every-extension),
>   [bundle resolution tree](#bundle-resolution--decision-tree-in-buildgradle).
> - **Adapt** (keep structure, swap paths / coordinates): [Read before
>   coding](#read-before-coding), [Dependency scoping](#dependency-scoping--do-not-revert).
> - **Drop or replace**: [What this module is](#what-this-module-is) (demo
>   catalogue), the Apache HttpClient 4.5.14 bullet (NTLM-specific),
>   `DeployedAgentDist` references (make your own equivalent class).

## What this module is

Four sample extensions under `src/main/java/com/workato/agent/extension/demo/<name>/`,
each with a companion Workato custom connector (Ruby) under
`src/main/ruby/<name>/`. Exists both as an end-to-end exerciser (regressions
in `-api` / `-test` surface as broken demo tests) and as the reference
customer teams clone.

Per-extension READMEs document the extension-specific surface (endpoints,
YAML keys, headers) — the parent [`README.md`](README.md) and this file
own everything cross-cutting:

- [`security`](src/main/java/com/workato/agent/extension/demo/security/README.md) —
  minimum-viable extension (one profile key, one `POST`, `/ping` health probe).
- [`ntlm`](src/main/java/com/workato/agent/extension/demo/ntlm/README.md) —
  `@Value` injection, DCL-lazy `HttpClient`, header-carried credentials,
  SSRF-mitigated outbound `GET`.
- [`timer`](src/main/java/com/workato/agent/extension/demo/timer/README.md) —
  `AgentWebhookV1.send(...)` with retry policy, subscribe/unsubscribe SDK
  contract, background scheduler with `DisposableBean` cleanup.
- [`config`](src/main/java/com/workato/agent/extension/demo/config/README.md) —
  profile vs. connection configuration surface, Map view vs. `@Value`,
  `ConnectionProperties.contentHash()`, server-side `/check` for the
  connector's `test:` lambda.

## Read before coding

1. `workato-agent-extension-api/README.md` end-to-end when touching Java
   extension code. _TEMPLATE NOTE: in this workspace the file is
   [`../workato-agent-extension-api/README.md`](../workato-agent-extension-api/README.md);
   in your own repo the API is a Maven dependency — read the `-sources` /
   `-javadoc` classifiers from GitHub Packages, or the online copy at
   <https://github.com/workato/opa-extensions/blob/main/workato-agent-extension-api/README.md>._
2. `workato-agent-extension-test/README.md` end-to-end when touching
   tests. _TEMPLATE NOTE: same path convention as above —
   [`../workato-agent-extension-test/README.md`](../workato-agent-extension-test/README.md)
   in this workspace, Maven artifact / GitHub copy in your repo._
3. Do not invent alternative API usage; do not hand-roll a mock of the
   Extension API — use the facilities in the `-test` module
   (`AgentExtensionHarness`, `DeployedAgentLauncher`, `FakeAgentWebhookV1`,
   `ConnectorRspecRunner`).

## Dependency scoping — DO NOT revert

The `jar` task produces a **minimal fat jar** — only libraries actually
used by extension code are shaded in. Shading agent-provided types causes
classloader conflicts at runtime.

Scoping rules for every new dependency:

- **`implementation`** (shaded) — third-party lib the agent does NOT
  provide. In this module: `commons-codec`, `commons-lang3`. Add a
  trailing comment pointing at the extension that needs it.
- **`compileOnly`** (provided) — anything from Spring, Jackson, Jakarta,
  SLF4J, Apache HttpClient, further `com.workato.*`. Compile against it,
  do not shade. The Extension API itself is `compileOnly` for the same
  reason — the agent provides it at runtime. _TEMPLATE NOTE: this
  workspace uses `project(':workato-agent-extension-api')`; in your own
  repo use the Maven coordinate
  `compileOnly 'com.workato.agent:workato-agent-extension-api:<version>'`
  from GitHub Packages._
- **`testImplementation`** — test-only. _TEMPLATE NOTE: in this workspace
  the test harness is `project(':workato-agent-extension-test')`; in
  your own repo use
  `testImplementation 'com.workato.agent:workato-agent-extension-test:<version>'`._

**`configurations { testImplementation.extendsFrom compileOnly }` at the
top of `dependencies { }` is load-bearing.** Gradle does NOT forward
`compileOnly` to the test classpath automatically; without this line
`AgentExtensionHarness` loses Spring at test runtime.

**Verify after any dependency change** that nothing agent-provided was
shaded into your fat jar:

```sh
# TEMPLATE NOTE: replace the Gradle module / jar names with yours.
./gradlew clean :workato-agent-extension-demo:jar \
  && unzip -l build/libs/workato-agent-extension-demo-*.jar \
     | grep -c org/springframework
# must print 0 — nonzero means you shaded something the agent provides
```

### Versions from the BOM, never inline

Declare GAV without versions — the BOM imported at the top of
`dependencies { }` supplies them. One deliberate exception: **Apache
HttpClient 4.5.14** keeps an inline `compileOnly` pin because the BOM
only covers HttpClient 5 and `NtlmExtension` still imports
`org.apache.http.*` (HttpClient 4). Drop the pin when `NtlmExtension`
migrates. See [`../CLAUDE.md`](../CLAUDE.md) § Dependency version
management for BOM authoring workflow.

## Extension implementation invariants — DO NOT violate

Rules that cause hard failures (broken config load, broken Ruby↔Java
contract, resource leaks, security vulnerabilities) if ignored. Apply
them to every new extension; the sibling README's "Implementation
patterns" section has the fuller worked examples and non-mandatory
idioms.

### Reserved YAML key — `secret:`

Never use `secret:` as a key anywhere inside your extension's YAML
section. The agent's `SecretsPreprocessor`
(`modules/agent-core/.../config/` in the OPA repo) walks the YAML tree
and intercepts **any map that has `secret:` as a direct child**,
treating the whole map as a secret-provider specification (resolve the
value of `secret:` as a secret ID, replace the whole map with the
resolved value). Example that silently drops `controllerClass:` and
fails config load in local-HTTP test mode with
`ConfigParserException: Secret provider is not configured`:

```yaml
extensions:
  my-ext:
    controllerClass: com.example.MyExtension
    secret: HA63A3043AMMMM   # ← traps the whole `my-ext` map
```

Use any other name (`signing-secret:`, `my-secret:`, `api-secret:`, …).
Plural `secrets:` is also safe — only the literal string `secret` as a
direct map child is reserved.

### Jackson DTOs — `@JsonProperty` on every record component

Workato SDK uses `snake_case` for JSON field names. All request/response
records that cross the Ruby↔Java boundary MUST carry
`@JsonProperty("snake_case_name")` on every component, with the Java
field name itself staying in camelCase. Do not rely on Jackson's
`PropertyNamingStrategy` — explicit per-field annotations keep the
mapping grep-able and prevent silent field drops when a component is
renamed. See the record cluster at the bottom of `TimerExtension.java`.

### Error response shape — `{"error": "<message>"}`

4xx responses MUST serialize to a JSON object with a single `error`
property carrying the human-readable message. The Ruby connectors'
`after_error_response` lambda parses exactly this shape to surface the
message in the Workato recipe editor; any other shape degrades to opaque
"HTTP 400". The template:

```java
@ExceptionHandler(IllegalArgumentException.class)
ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException e) {
    return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
}
```

See `TimerExtension.handleBadRequest` / `handleNotFound` and
`ConfigExtension.badRequest` for working examples.

### Resource lifecycle — `DisposableBean` always; `InitializingBean` OR DCL-lazy for init

If the extension creates executors, threads, HTTP clients, DB pools, or
any resource with a `close()` / `shutdown()` method, MUST implement
**cleanup**:

- `DisposableBean.destroy()` — `close()` / `shutdownNow()` /
  `awaitTermination(2, TimeUnit.SECONDS)` the resource. Non-negotiable:
  leaked threads and sockets accumulate across extension reloads in the
  agent JVM and surface as hard-to-diagnose production issues.

For **initialization**, pick ONE of the two patterns depending on when
the resource is needed:

- **Eager — `InitializingBean.afterPropertiesSet()`** when every request
  will use the resource and construction is cheap. Builds once after
  `@Value` / `@Autowired` injection completes (constructor is too early
  — `@Value` fields are still null). See `TimerExtension` for the
  scheduler-based case.
- **Lazy — double-checked-locked (DCL) with `volatile` field** when
  construction is expensive, the resource is only needed on the request
  path, and the first request is tolerant of a small warm-up latency.
  See `NtlmExtension.client()` for the HTTP-client template.

Both patterns pair with `DisposableBean.destroy()` for cleanup — the
difference is only in WHEN the resource is created.

### SSRF mitigation — mandatory for URL-input extensions

If the extension takes a URL from the request body, headers, or query
string and feeds it to an outbound HTTP client, MUST layer:

1. **Scheme allow-list** — accept only `http` / `https`.
2. **Host required** — reject hostless URIs.
3. **Reject `userinfo`** — would race with authentication headers.
4. **Operator-supplied host allow-list** — exact host or `*.suffix`
   wildcard, IDN-normalised via `IDN.toUnicode(...)`.

Document the operator's responsibility to configure the allow-list in
production. Empty allow-list default = "allow all" is acceptable for
dev convenience, but shipping it to an environment reachable from
untrusted recipes IS the SSRF vulnerability. See
`NtlmExtension.parseHttpUri()` / `hostAllowed()` + its class Javadoc for
the full template including the CodeQL-dismissal rationale.

### Credential handling — mandatory rules for header-carrying extensions

If the extension receives credentials in a header (cf. NTLM's
`X-Workato-NTLM-auth`), the class Javadoc MUST spell out:

- never log the raw header value — not at DEBUG, not inside exception
  messages, not through request-logging filters;
- never persist, forward, or copy the value to any sink other than the
  credentials-consuming library call;
- scrub `toString()` on any carrier object that holds the parsed
  credentials;
- strip the header from any diagnostic payload emitted by
  `@ExceptionHandler`.

The rules block belongs ON THE CLASS Javadoc, not elsewhere — anyone
reading the file sees the rules before editing. See `NtlmExtension`
class Javadoc ("Maintenance rules") for the template.

## Workato custom connectors (Ruby)

Each extension `<name>` ships `src/main/ruby/<name>/connector.rb`. The
filename is **mandatory** — the Workato SDK rejects any other name.
Companion test harness lives under `src/test/ruby/<name>/` as a
self-contained Workato SDK project (per-connector `settings.yaml` +
`spec/connector_spec.rb`; shared `Gemfile` + top-level `spec_helper.rb`
one level up at `src/test/ruby/`). VCR cassettes under
`src/test/resources/tape_library/<name>/`.

Invariants when adding or editing:

- Spec resolves the connector via
  `CONNECTOR_PATH = File.expand_path('../../../../main/ruby/<name>/connector.rb', __dir__).freeze`.
  The relative hop crosses `test → main` — adjust if you nest spec files
  deeper.
- Every HTTP-touching example wrapped in `VCR.use_cassette('name') do … end`.
  Shared `spec_helper.rb` sets `record: :none`, so an unmocked request
  fails loudly — tests must not touch the network.
- **One JUnit test per spec file:**
  `src/test/java/.../demo/<name>/<Name>ConnectorRspecTest.java` with a
  single `@Test` that calls the **zero-arg** `ConnectorRspecRunner.runAndAssertPasses()`.
  The runner auto-detects the connector subdir from the test's package
  (one Java package per connector — matches the `src/test/ruby/<name>/`
  subdir) and the module marker from the test class's code source. No
  per-connector Gradle Exec task; the Java test IS the Gradle hook.
- **Mandatory header comment on every spec.** First non-shebang block of
  `*_spec.rb` spells out how to run from Gradle AND from the IDE (both
  Ruby-plugin and Community/Gradle-delegate paths). Copy the template
  from `src/test/ruby/security/spec/connector_spec.rb`.

## Mandatory `*ExtensionDeployedTest` for every extension

Every extension under `src/main/java/.../demo/<name>/` MUST have a
companion `<Name>ExtensionDeployedTest.java` under
`src/test/java/.../demo/<name>/` that runs the extension inside the real
agent via `DeployedAgentLauncher`. This is the only test type that
exercises classloader isolation, real Jetty binding, and — in gateway
mode — the mTLS tunnel. `AgentExtensionHarness` cannot cover any of these.

Conventions (copy verbatim from `ConfigExtensionDeployedTest` /
`SecurityExtensionDeployedTest` / `NtlmExtensionDeployedTest` /
`TimerExtensionDeployedTest`):

- **Shared dist-path helper class** — one class per test module (not per
  test) holds the deployed-dist path, the CI-gate predicate, and shared
  constants. In this module it is `DeployedAgentDist` in
  `com.workato.agent.extension.demo`. _TEMPLATE NOTE: in your own repo
  create an equivalent (any name, any package reachable from your tests
  — e.g. `MyAgentDist`) with the same four public surface pieces: a
  `public static final Path AGENT_DIST` constant, a
  `public static final Duration GATEWAY_CONNECT_TIMEOUT` constant, a
  `public static boolean isRunningOnGitHub()` method (checking the
  `GITHUB_ACTIONS` env var), and the two
  `public static final String IS_RUNNING_ON_GITHUB_METHOD` /
  `DISABLED_ON_GITHUB_REASON` constants that `@DisabledIf` references.
  Copy `DeployedAgentDist.java` wholesale and rename — the serialized-
  lambda self-check at the bottom catches method renames at class load._
- **CI-aware gating:**
  `@DisabledIf(value = DeployedAgentDist.IS_RUNNING_ON_GITHUB_METHOD,
  disabledReason = DeployedAgentDist.DISABLED_ON_GITHUB_REASON)` at class
  level. Tests run locally against the dev's deployed agent, auto-skip on
  GitHub CI. The gate method `DeployedAgentDist.isRunningOnGitHub()`
  checks the `GITHUB_ACTIONS` env var.
- **Shared constants:** `DeployedAgentDist.AGENT_DIST` (path to the
  deployed+activated dist) and `DeployedAgentDist.GATEWAY_CONNECT_TIMEOUT`.
  Do NOT inline `private static final Path AGENT_DIST = ...` per test —
  one source of truth.
- **One `@Test` method per JVM invocation.** The agent's `Launcher` state
  machine does not permit a second `start()` in the same JVM; running
  the whole class in one JVM fails the second method.
- **Two methods minimum:**
    1. **Local-HTTP smoke** — `openLocalAccess()` + `agent.httpGet/httpPost(Controller::method, …)`.
       Proves the controller answers through the real agent dispatcher.
    2. **`connectsToWorkatoGateway`** — no `openLocalAccess()`, call
       `agent.awaitGatewayConnectedAndKeepAlive(DeployedAgentDist.GATEWAY_CONNECT_TIMEOUT)`.
       Proves activation certs + trust store + bean wiring do not block
       mTLS startup.
- **Webhook-emitting extensions:** start a tiny loopback
  `com.sun.net.httpserver.HttpServer` sink in the test to capture
  delivered payloads and headers (see `TimerExtensionDeployedTest`).

## `bundle` resolution — decision tree in `build.gradle`

The Ruby version requirement (`ruby '~> 3.4.0'`) is enforced only by the
`Gemfile` — no repo-level `.tool-versions` / `.ruby-version`. The Groovy
helpers `bundleBin()` and `rubyEnv()` in `build.gradle` walk this tree
on every Ruby task, in order:

| # | When it fires                                         | Result                                                                                                                       |
|---|-------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------|
| 1 | `BUNDLE_BIN` env var points at an existing file       | Used verbatim. Primary escape hatch for CI runners that provision Ruby a non-standard way, and for one-off local overrides.  |
| 2 | `~/.asdf/installs/ruby/3.4.x/` exists                 | `bundleBin()` → `~/.asdf/shims/bundle`; `rubyEnv()` injects `ASDF_RUBY_VERSION=<highest 3.4.x>`. Avoids needing a repo-level `.tool-versions`. |
| 3 | neither of the above                                  | `bundleBin()` returns literal `'bundle'`, resolved via parent-process `PATH`. Works for rbenv / chruby / system Ruby.        |

**Order is load-bearing:** option 2 is tried only when asdf 3.4.x is
actually installed, so a dev who uses asdf for Node/Python but manages
Ruby elsewhere is not pinned to the asdf shim they are avoiding.

Common failure modes — if you see one, bypass with `BUNDLE_BIN`:

- `command not found: bundle` → option 3 but no `bundle` on PATH.
- `Your Ruby version is 3.3.x, but your Gemfile specified ~> 3.4.0` →
  Bundler enforcement; install Ruby 3.4+ in your version manager.
- `No version is set for command ruby` from the asdf shim → option 2 hit
  a partially-installed asdf-ruby plugin. Run `asdf install ruby 3.4.x`.
