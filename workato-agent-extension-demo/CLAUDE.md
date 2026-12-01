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

## What this module is

Four sample extensions (`security`, `ntlm`, `timer`, `config`) under
`src/main/java/com/workato/agent/extension/demo/<name>/`, each with a
companion Workato custom connector (Ruby) under `src/main/ruby/<name>/`.
Exists both as an end-to-end exerciser (regressions in `-api` / `-test`
surface as broken demo tests) and as the reference customer teams clone.

## Read before coding

1. [`../workato-agent-extension-api/README.md`](../workato-agent-extension-api/README.md)
   end-to-end when touching `src/main/java/`.
2. [`../workato-agent-extension-test/README.md`](../workato-agent-extension-test/README.md)
   end-to-end when touching `src/test/java/`.
3. Do not invent alternative API usage; do not hand-roll a mock of the
   Extension API — use the facilities in the `-test` module.

## Dependency scoping — DO NOT revert

The `jar` task produces a **minimal fat jar** — only libraries actually
used by extension code are shaded in. Shading agent-provided types causes
classloader conflicts at runtime.

Scoping rules for every new dependency:

- **`implementation`** (shaded) — third-party lib the agent does NOT
  provide. Today only `commons-codec`, `commons-lang3`. Add a trailing
  comment pointing at the extension that needs it.
- **`compileOnly`** (provided) — anything from Spring, Jackson, Jakarta,
  SLF4J, Apache HttpClient, further `com.workato.*`. Compile against it,
  do not shade. `project(':workato-agent-extension-api')` is `compileOnly`
  for the same reason.
- **`testImplementation`** — test-only.
  `project(':workato-agent-extension-test')` lives here.

**`configurations { testImplementation.extendsFrom compileOnly }` at the
top of `dependencies { }` is load-bearing.** Gradle does NOT forward
`compileOnly` to the test classpath automatically; without this line
`AgentExtensionHarness` loses Spring at test runtime.

**Verify after any dependency change:**

```sh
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
