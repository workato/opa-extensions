# CLAUDE.md — workato-agent-extension-demo

Guidance for Claude agents working inside this module. Workspace-level
orientation (which modules exist, root toolchain, etc.) lives at the repo
root in `../CLAUDE.md`. Customer-facing documentation for this module's
sample extensions is in `README.md` next to this file.

## What this module is

Four sample extensions (`security`, `ntlm`, `timer`, `config`) plus the Workato
custom connectors that talk to them. Exists for two reasons:

1. **End-to-end exerciser.** Every pattern the API and the harness expose
   gets a worked example here, so regressions in either sibling module show
   up as broken demo tests on the next build.
2. **Reference for customer teams.** A new extension author should be able
   to clone one of the three subdirectories under
   `src/main/java/com/workato/agent/extension/demo/<name>/`, follow the six-step
   development workflow in `README.md`, and ship.

This module is published to GitHub Packages alongside
`workato-agent-extension-api` and `workato-agent-extension-test`, but its
intended delivery path is different: customers typically drop the shaded
fat jar into an agent `lib_ext/` directory rather than pulling it as a
Maven dependency. The `-sources` / `-javadoc` classifiers are published so
IDEs can attach them for navigation.

## Authoritative docs — read before coding

Before writing or modifying anything under this module:

1. Read [`../workato-agent-extension-api/README.md`](../workato-agent-extension-api/README.md)
   end-to-end when touching production code under `src/main/java/`.
2. Read [`../workato-agent-extension-test/README.md`](../workato-agent-extension-test/README.md)
   end-to-end when touching or adding tests under `src/test/java/`.
3. Follow the patterns and constraints documented there. Do not invent
   alternative API usage, do not mock the Extension API by hand — use the
   facilities provided by the `extension-test` module.

## Dependency scoping — do not revert

The `jar` task produces a **minimal fat jar**: only libraries actually used
by extension code are shaded in. Anything the agent provides at runtime
(`workato-agent-extension-api`, Spring, Jackson, Jakarta, SLF4J) is declared
`compileOnly` and stays out of
`build/libs/workato-agent-extension-demo-<version>.jar`. Shading
agent-provided types would cause classloader conflicts in the agent — see
[`../workato-agent-extension-api/README.md`](../workato-agent-extension-api/README.md)
→ "do not shade it into your JAR".

Scoping rules — follow them when adding a new dependency:

- **Shaded (`implementation`)** — any new third-party library that the agent
  does NOT already provide. Today: `commons-codec`, `commons-lang3`. Add a
  trailing comment pointing at the extension that uses the library.
- **Provided by the agent (`compileOnly`)** — anything from Spring, Jackson,
  Jakarta, SLF4J, Apache HttpClient, or further `com.workato.*` packages.
  Compile against it, do not shade. `project(':workato-agent-extension-api')`
  is declared `compileOnly` for the same reason: the agent provides the API
  module at runtime.
- **Test-only (`testImplementation`)** — anything only the test harness
  needs. `project(':workato-agent-extension-test')` lives here.

The `configurations { testImplementation.extendsFrom compileOnly }` block at
the top of `dependencies { }` forwards every `compileOnly` entry onto the
test classpath — Gradle does NOT do this automatically, and without this
line `AgentExtensionHarness` loses Spring at test runtime.

Verify after any dependency change: `./gradlew clean :workato-agent-extension-demo:jar
&& unzip -l build/libs/workato-agent-extension-demo-*.jar | grep -c
org/springframework` must print `0`. If a Spring/Jackson/SLF4J class is in
the jar you shaded something you shouldn't have.

### Versions come from the BOM — do NOT inline them

Every GAV you declare in this module's `dependencies { }` goes in without a
version suffix. Versions flow from the workspace BOM imported at the top of
the block:

```groovy
def bom = platform('com.workato.agent:workato-agent-bom:0.1.0')
compileOnly bom
implementation bom
testImplementation bom
```

The BOM source is `../libs/workato-onprem-bom-0.1.0.xml`; the workspace
regenerates a Gradle-consumable `.pom` at build/bom-repo/ on every build.
See [`../CLAUDE.md`](../CLAUDE.md) § Dependency version management for the
authoring workflow, the versionless-import-stripping transformation, and how
to bump a version.

The one deliberate exception is **Apache HttpClient 4.5.14** — the BOM pins
only HttpClient 5, and `NtlmExtension` still uses HttpClient 4, so this one
dependency keeps an inline version with a comment pointing at the reason.
Everything else must stay versionless.

## Workato custom connectors (Ruby)

Each extension has a companion Workato custom connector (a Ruby
`connector.rb` file) under `src/main/ruby/<name>/`. The test harness that
exercises each connector lives under `src/test/ruby/<name>/` as a
**self-contained Workato SDK project** (Gemfile + settings.yaml + specs +
VCR cassettes). The connectors are what Workato recipes talk to; the agent
extensions are what the connectors talk to.

Current connectors (deliverable → test project):

- `src/main/ruby/security/connector.rb` → `src/test/ruby/security/` → calls `SecurityExtension`
- `src/main/ruby/ntlm/connector.rb`     → `src/test/ruby/ntlm/`     → calls `NtlmExtension`
- `src/main/ruby/timer/connector.rb`    → `src/test/ruby/timer/`    → calls `TimerExtension`
- `src/main/ruby/config/connector.rb`   → `src/test/ruby/config/`   → calls `ConfigExtension`

### When adding or editing a connector

- Keep each connector in its own subdirectory under `src/main/ruby/<name>/`.
  The file **must be named `connector.rb`** — the Workato SDK does not accept
  any other name.
- The matching `src/test/ruby/<name>/` directory holds `settings.yaml`
  (connection fields the tests load) and `spec/connector_spec.rb`. The shared
  `Gemfile` (`workato-connector-sdk` + rspec + vcr + webmock) and
  `spec_helper.rb` live one level up at `src/test/ruby/`. VCR cassettes are
  checked in under `src/test/resources/tape_library/<name>/`.
- Specs reference the connector via an absolute path pinned at the top of
  `connector_spec.rb` as
  `CONNECTOR_PATH = File.expand_path('../../../../main/ruby/<name>/connector.rb', __dir__).freeze`
  — the relative hop crosses `test → main`, so adjust it carefully if you
  nest spec files deeper.
- Any HTTP the connector performs must be stubbed via VCR cassettes under
  `src/test/resources/tape_library/<name>/`. Tests must not touch the network —
  the harness is configured with `record: :none`.
- When you add an action that calls a new URL, add a new cassette YAML under
  `src/test/resources/tape_library/<name>/` (minimal format: see the existing files).
- **One JUnit test per spec file, no per-spec Gradle tasks.** Each
  `src/test/ruby/<name>/spec/connector_spec.rb` has a sibling
  `src/test/java/.../demo/<name>/<Name>ConnectorRspecTest.java` that calls
  `ConnectorRspecRunner.runAndAssertPasses()` — zero-arg; the runner derives
  the connector name from the test's package (last segment) and the module
  marker from the test class's code source. The convention that keeps this
  working is: one Java package per connector, matching the subdir name under
  `src/test/ruby/`.
  (the runner lives in `workato-agent-extension-test`, forks `bundle exec rspec`
  in the right working dir, inherits stdout/stderr). Any new `*_spec.rb` therefore
  needs: (a) its own `<Name>ConnectorRspecTest` class in the matching Java package,
  (b) nothing in `build.gradle` beyond making sure `rubyBundleInstall` still covers
  its gems. There is deliberately no `:<name>Rspec` Gradle task any more — the Java
  test *is* the Gradle hook, and the aggregator Gradle `test` task runs them all.
- **No `-Pspec=` filter in Gradle.** The old `-Pspec='…'` /
  `-Pspec=spec/connector_spec.rb:12` property was wired into the deleted
  `:<name>Rspec` Exec tasks. For narrowing to a single example now, either (a)
  use IntelliJ's RSpec integration to right-click one example, or (b) go into
  `src/test/ruby/<name>/` and run `bundle exec rspec -e '…'` or
  `bundle exec rspec spec/connector_spec.rb:12` directly.
- **Mandatory header comment on every spec.** The first non-shebang block of
  each `*_spec.rb` must spell out how to run it from Gradle (via the
  `<Name>ConnectorRspecTest` JUnit test) *and* from the IDE (both Ruby-plugin
  and Community/Gradle-delegate paths). Copy the template from
  `src/test/ruby/security/spec/connector_spec.rb` and swap the connector name.
  The comment is the single hand-off between a reader of the spec and someone
  trying to reproduce one failing example — do not skip it.

## Running tests

- **`./gradlew :workato-agent-extension-demo:test`** — Java JUnit tests only.
  Includes the four `*ConnectorRspecTest` classes, which each fork
  `bundle exec rspec` in `src/test/ruby/<name>/`, so the Ruby suites run as part
  of the Java test report. `test.dependsOn rubyBundleInstall` ensures gems are
  installed first.
- **`./gradlew :workato-agent-extension-demo:check`** — same as above plus any
  other verification tasks.
- **`./gradlew :workato-agent-extension-demo:rubyBundleInstall`** — install Ruby
  gems only (useful when iterating on `Gemfile`; runs automatically before
  `test`).
- **One Ruby suite from CLI:** `./gradlew :workato-agent-extension-demo:test
  --tests '*<Name>ConnectorRspecTest'` (e.g. `*ConfigConnectorRspecTest`).
- **One Ruby example / file-line from CLI:** no Gradle wiring — `cd
  src/test/ruby/<name>/ && bundle exec rspec -e '…'` (or `… spec/connector_spec.rb:12`).

### Writing Java tests

- Tests live under `src/test/java/com/workato/agent/extension/demo/`.
- JUnit 5 Jupiter. The Extension API mock harness is on the test classpath via
  `project(':workato-agent-extension-test')` → see
  [`../workato-agent-extension-test/README.md`](../workato-agent-extension-test/README.md)
  for the `AgentExtensionHarness` DSL. Do not hand-roll a mock of the API.
- Real HTTP in a test is fine when it's a tiny in-process server (see
  `NtlmExtensionTest` → `com.sun.net.httpserver.HttpServer` on `127.0.0.1:0`).

### Mandatory `*DeployedTest` for every extension

Every extension under `src/main/java/com/workato/agent/extension/demo/<name>/` **must**
have a companion `<Name>ExtensionDeployedTest.java` under
`src/test/java/com/workato/agent/extension/demo/<name>/` that runs the extension inside
the real agent via `DeployedAgentLauncher` (see
[`../workato-agent-extension-test/README.md`](../workato-agent-extension-test/README.md)
→ "Running against the real agent"). This is the only test type that
exercises classloader isolation, the real Jetty binding, and — in gateway
mode — the mTLS tunnel to Workato. `AgentExtensionHarness` cannot cover any
of these.

Conventions, copied verbatim from `SecurityExtensionDeployedTest` /
`NtlmExtensionDeployedTest` / `TimerExtensionDeployedTest`:

- `@Disabled("Manual-only — needs deployed+activated agent at AGENT_DIST; run one method per JVM.")`
  at the class level. These tests mutate process-global state inside the
  agent (singleton Spring context, Netty loops, …), so run **one `@Test`
  method per JVM invocation** from the IDE — never the whole class at once.
- A `private static final Path AGENT_DIST = Paths.get("...")` at the top,
  pointing at the local deployed+activated agent dist. The path is
  per-machine — leave it as a constant; the `@Disabled` keeps it out of CI.
- At minimum two methods:
    1. **Local-HTTP smoke test** — one or more happy-path calls via
       `openLocalAccess()` + `agent.httpPost(Controller::method, body)` /
       `agent.httpGet(Controller::method)`. Asserts the controller actually
       answers through the real agent dispatcher.
    2. **`connectsToWorkatoGateway`** — no `openLocalAccess()`, call
       `agent.awaitGatewayConnected(Duration.ofSeconds(60))`, assert the
       returned line contains `"Connected to gateway"`. Proves the dist's
       activation certs, trust store, and the extension's bean wiring do
       not block mTLS startup.
- If the extension emits outbound HTTP (webhook-style — see
  `TimerExtension` + `AgentWebhookV1`), start a tiny loopback
  `com.sun.net.httpserver.HttpServer` sink in the test to capture the
  delivered payload and headers, and assert on them.

### Writing Ruby tests

- Test framework: RSpec + VCR + WebMock (all declared in the shared
  `src/test/ruby/Gemfile`; `Gemfile.lock` and `spec_helper.rb` live next to
  it, each per-connector `spec/spec_helper.rb` is a one-line
  `require_relative` wrapper).
- Pattern per spec:
  ```ruby
  CONNECTOR_PATH = File.expand_path('../../../../main/ruby/<name>/connector.rb', __dir__).freeze

  let(:settings)  { Workato::Connector::Sdk::Settings.from_default_file }
  let(:connector) { Workato::Connector::Sdk::Connector.from_file(CONNECTOR_PATH, settings) }
  ```
  Then invoke:
    - `connector.actions.<name>.execute(settings, input_hash)`
    - `connector.methods.<name>(args...)`
    - `connector.test(settings)` for the connection test lambda.
- Wrap HTTP-touching tests in `VCR.use_cassette('name') do ... end`. The
  cassette file is `src/test/resources/tape_library/<connector>/<name>.yml`
  (the shared `spec_helper.rb` resolves the `<connector>` subdir from the
  CWD basename).
- No real network: `spec_helper.rb` sets `record: :none`, so an unmocked
  request fails loudly.
- To iterate locally without going through Gradle: `cd src/test/ruby/<name>
  && bundle install && bundle exec rspec`.

### How `bundle` is located by the Gradle tasks

The Ruby-version requirement (`ruby '~> 3.4.0'`) is enforced by the
`Gemfile`, not by any repo-level `.tool-versions` / `.ruby-version`. To make
that work across every common Ruby setup, the two Groovy helpers in
`build.gradle` — `bundleBin()` and `rubyEnv()` — walk the following
decision tree, in this order, every time a Ruby task runs:

| Preference                                      | When it fires                                                 | What happens                                                                                                                                                                                                                                                                  |
|-------------------------------------------------|---------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **1. `BUNDLE_BIN` env var**                     | The developer or CI set it and it points at an existing file. | Used verbatim. Intended for CI runners where Ruby is provisioned a non-standard way (e.g. `ruby/setup-ruby@v1` exposes a custom bundler path) and for one-off local overrides.                                                                                                |
| **2. asdf shim + injected `ASDF_RUBY_VERSION`** | `~/.asdf/installs/ruby/3.4.x/` exists for at least one `x`.   | `bundleBin()` returns `~/.asdf/shims/bundle`; `rubyEnv()` injects `ASDF_RUBY_VERSION=<highest installed 3.4.x>` into the Exec task. The asdf shim therefore resolves without needing a `.tool-versions` file in the repo.                                                     |
| **3. Plain `bundle` from PATH**                 | No asdf 3.4.x installed (or asdf is not installed at all).    | `bundleBin()` returns the literal string `'bundle'`; Gradle's Exec resolves it via its parent process PATH. Works for rbenv-shims, chruby, system Ruby, or anything else that puts `bundle` on PATH. `rubyEnv()` returns an empty map in this case — no environment mutation. |

No tie-breakers beyond that list. The function ordering is load-bearing:
option 2 is tried *only* when a matching install exists so a customer who
has asdf installed for other tools (Node, Python) but manages Ruby via
rbenv / chruby / system does not get pinned to the asdf shim they are
deliberately avoiding.

Downstream failure modes:

- **"command not found: bundle"** → you reached option 3 but there is no
  `bundle` on PATH. Install bundler (`gem install bundler` under whichever
  Ruby you use) or set `BUNDLE_BIN` to point at it.
- **"Your Ruby version is 3.3.x, but your Gemfile specified ~> 3.4.0"** →
  Bundler's enforcement firing correctly. Install Ruby 3.4+ in whichever
  version manager you use; no repo-level change needed.
- **"No version is set for command ruby" from the asdf shim** → you hit
  option 2 but the computed `ASDF_RUBY_VERSION` points at a version that
  does not actually resolve. Usually means the asdf-ruby plugin is
  partially installed. Run `asdf install ruby 3.4.5` (or whatever version
  is on disk under `~/.asdf/installs/ruby/`) to repair, or set
  `BUNDLE_BIN` to bypass asdf entirely.
