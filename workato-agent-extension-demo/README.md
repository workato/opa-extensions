# OPA Extension SDK — Sample Extensions

OPA extension SDK allows customers, external developers/partners to connect
to legacy on-prem systems using Java within the Workato Agent
infrastructure. This module ships four worked extensions, matching Workato
custom connectors, JUnit + RSpec test suites, and the full
development-and-debug workflow.

## Contents

**How extensions work**

- [Configuration](#configuration) — how the agent loads an extension from `config.yml`
- [Using extension endpoints](#using-extension-endpoints) — URL shape your Workato connector targets
- [Endpoint controller shape](#endpoint-controller-shape) — cheat sheet of Extension API building blocks + pointer to
  the API guide

**Building a new extension**

- [Development workflow](#development-workflow) — six steps end-to-end from Java extension to full Workato → OPA debug
    - [Step 1 — Write the Java extension class](#step-1--write-the-java-extension-class)
    - [Step 2 — Unit-test with
      `AgentExtensionHarness`](#step-2--unit-test-the-controller-with-agentextensionharness-no-opa)
    - [Step 3 — Write the Ruby connector](#step-3--write-the-ruby-connector)
    - [Step 4 — Spec the connector with the SDK](#step-4--spec-the-connector-with-the-workato-connector-sdk-no-opa)
    - [Step 5 — Integration-test with
      `DeployedAgentLauncher`](#step-5--integration-test-against-a-real-opa-deployedagentlauncher)
    - [Step 6 — Debug the full Workato → OPA chain](#step-6--debug-the-full-workato--opa-chain)
- [Implementation patterns](#implementation-patterns) — cheat sheet of idioms pulled out of the four reference
  extensions
- [Reusing `CLAUDE.md` in your own extension repo](#reusing-claudemd-in-your-own-extension-repo) — the companion
  `CLAUDE.md` doubles as a Claude-agent template for your project
- [Project setup: dependencies on the sibling modules](#project-setup-dependencies-on-the-sibling-modules)
- [Building extension](#building-extension)

**Testing**

- [Java extension tests](#java-extension-tests) — `AgentExtensionHarness` DSL recap + troubleshooting
- [Ruby custom-connector tests](#ruby-custom-connector-tests) — RSpec + VCR workflow
    - [Running a spec from IntelliJ IDEA](#running-a-spec-from-intellij-idea)
    - [Writing a new spec](#writing-a-new-spec)
    - [Working with VCR cassettes](#working-with-vcr-cassettes) — hand-editing, re-recording against a live agent

**Deployment**

- [Installing the extension to OPA](#installing-the-extension-to-opa)
- [Deploying the connector to Workato](#deploying-the-connector-to-workato)
    - [Option 1 — Paste into the Workato UI](#option-1--paste-into-the-workato-ui)
    - [Option 2 — Push from the CLI (`workato push`)](#option-2--push-from-the-cli-workato-push)
- [Using an extension in a recipe](#using-an-extension-in-a-recipe)

**Sample extensions in this module**

- [Available extensions](#available-extensions) — the four reference extensions and what each demonstrates

**Reference**

- [References](#references) — Workato docs the project draws from

## Configuration

Extension mechanism is enabled by adding the `extensions` section to the config file, `conf/config.yml`:

```yml
    server:
      classpath: C:\\Program Files\\Workato Agent\\lib_ext
    extensions:
      security:
        controllerClass: com.workato.agent.extension.demo.security.SecurityExtension
        secret: HA63A3043AMMMM
```

Individual endpoints are defined inside `extensions`, where every key serves as _endpoint name_. Every _endpoint name_
has to be valid identifier, has to be URL-friendly and cannot contain any special characters (like whitespace, etc.).

Classpath defines a set of folders/JAR files containing compiled extensions.

## Using extension endpoints

A Workato custom connector reaches your extension through the on-prem tunnel
at `http://localhost/ext/<endpointName>/<resource>`, where `<endpointName>`
is the key you declared under `extensions:` in `config.yml` and
`<resource>` is the route defined by your controller's `@GetMapping` /
`@PostMapping`. See the Ruby connectors under `src/main/ruby/<name>/` for
worked examples of the client side.

## Endpoint controller shape

Every extension is a Spring `@RestController` that autowires
`AgentExtensionV1` — the single entry point into the Extension API. Which
building block you reach for depends on what the extension needs to do:

| What you need                                              | Reach for                                                                       | At a glance                                                                                                                                                                                   |
|------------------------------------------------------------|---------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Read your extension's YAML section                         | `agent.getContext().getProfileConfiguration()`                                  | Unmodifiable map view of the `extensions.<name>:` block from `config.yml`. Snapshot captured at startup — does not refresh.                                                                   |
| Read per-request connection secrets                        | `agent.getContext().getConnectionProperties()`                                  | Unmodifiable map view of the connection payload (OAuth tokens, per-tenant URLs). Exposes `contentHash()` as a stable SHA-256 cache key.                                                       |
| Inject one YAML / connection key into a field or parameter | `@Value("${key}")` on a field, `Supplier<T>` field, or handler-method parameter | Plain fields see profile only; `Supplier<T>` fields and handler-method parameters see both profile and connection. Profile wins on key collision.                                             |
| Push an event back to a Workato recipe                     | `agent.webhook().send(url, body)` / `.wakeup(url)`                              | Synchronous POST with retries + exponential backoff. Defaults from the profile's `webhook:` YAML section; per-call override via `RetryPolicy` withers. Response is a `WebhookResponse.as(…)`. |
| Deserialize JSON with the agent's Jackson                  | `agent.getTools().objectMapper()`                                               | The agent's shared `ObjectMapper` — do not reconfigure (call `.copy()` first if you need a custom module registration).                                                                       |
| The extension's own identity                               | `agent.getContext().getProfileName()`                                           | The YAML key under `extensions:`, stable for the agent process lifetime.                                                                                                                      |

Full contracts — allowed package list for the controller, the full `@Value`
visibility matrix, `RetryPolicy` fields and retry formula, the
subscribe/unsubscribe webhook pattern, migration from legacy types — live in
[`../workato-agent-extension-api/README.md`](../workato-agent-extension-api/README.md).

For concrete examples of each pattern in use, open the per-extension READMEs
linked in the [Available extensions](#available-extensions) table below.

## Development workflow

End-to-end for a new extension. The six steps below mirror the layered test
pyramid that already covers every extension in
[Available extensions](#available-extensions); each has its own detailed
section further down with code, Gradle commands, and troubleshooting.

```
┌────────────────────────────────┐                         ┌──────────────────────────────────┐
│ 1. Java extension class        │  src/main/java/com/     │ 2. AgentExtensionHarness tests   │
│    (Spring @RestController)    │  workato/agent/extension/demo/      │    (Spring MockMvc, no agent,    │
│                                │     <name>/             │     no network)                  │
└───────────────┬────────────────┘                         └────────────────┬─────────────────┘
                │                                                           │
                ▼                                                           ▼
┌────────────────────────────────┐                         ┌──────────────────────────────────┐
│ 3. Ruby connector.rb           │  src/main/ruby/<name>/  │ 4. Workato Connector SDK specs   │
│    (secure_tunnel: true,       │  src/test/ruby/<name>/  │    (RSpec + VCR cassettes,       │
│     http://localhost/ext/…)    │                         │     no network)                  │
└───────────────┬────────────────┘                         └────────────────┬─────────────────┘
                │                                                           │
                └──────────────────────────┬────────────────────────────────┘
                                           ▼
                         ┌────────────────────────────────────────┐
                         │ 5. DeployedAgentLauncher integration   │
                         │    tests against a real on-disk OPA    │
                         │    (openLocalAccess + gateway)         │
                         └────────────────┬───────────────────────┘
                                          ▼
                         ┌────────────────────────────────────────┐
                         │ 6. Full-chain debug: real recipe in    │
                         │    Workato cloud → gateway tunnel →    │
                         │    local agent → IDE breakpoint        │
                         └────────────────────────────────────────┘
```

### Step 1 — Write the Java extension class

Put the controller under `src/main/java/com/workato/agent/extension/demo/<name>/` along
with a `README.md` next to it (what it does + which Extension API features it
demonstrates — mirror the shape of the existing per-extension READMEs linked
in **Available extensions**). It is a regular Spring `@RestController`;
follow [`../workato-agent-extension-api/README.md`](../workato-agent-extension-api/README.md)
for the exhaustive contract (allowed packages, injection points, lifecycle).
Any existing extension listed in **Available extensions** is a working
example.

Make the controller methods throw only unchecked exceptions — this keeps
their method references usable with the typed `DeployedAgentLauncher`
helpers in step 5 (`Ref1..Ref10` do not declare `throws`).

### Step 2 — Unit-test the controller with `AgentExtensionHarness` (no OPA)

**What `AgentExtensionHarness` is.** A Spring MVC + `MockMvc` test harness
that mirrors the agent's per-endpoint runtime **without starting the
agent**: same bean names (`"agentExtension"`, …), same `/ext/{profile}/*`
servlet prefix, same property-source semantics, same unmodifiable
`AgentConfiguration` / `ConnectionProperties` contracts (down to
bit-identical `contentHash()`), same `@Value` visibility matrix (plain
field = profile only; `Supplier<T>` or handler parameter = both profile
and connection), same profile-wins collision rule. A controller that
passes under the harness runs identically in production.

**Why / when to reach for it.** The default choice for extension tests:
fast (milliseconds), hermetic (no I/O, no sockets), CI-friendly. Covers
the ~95 % of scenarios that are pure Spring wiring:

- `@Autowired AgentExtensionV1` (and its nested `AgentExtensionContextV1`
  / `AgentWebhookV1` via the scripted `FakeAgentWebhookV1` /
  `AgentToolsV1.objectMapper()`);
- `@Value("${…}")` with the agent's dot-literal lookup semantics;
- request routing to `/ext/{profile-name}/*`, `@PathVariable`,
  `@RequestBody`, Spring MVC content negotiation;
- `@ControllerAdvice` and any service beans the controller depends on;
- outbound webhook calls captured via `agent.webhook()` — assert the
  call log and stub responses with `whenCalled(url).thenReturn(...)`.

Does **not** cover: Jetty-specific HTTP behaviour (chunked encoding,
timeout boundaries), classloader isolation from `lib_ext/`, the real
mTLS tunnel. Those are the cases step 5 (`DeployedAgentLauncher`) exists
for.

**How it is wired.** Add `<Name>Test` under
`src/test/java/com/workato/agent/extension/demo/<name>/`. Minimal shape:

```java

@RegisterExtension
static AgentExtensionHarness agent = AgentExtensionHarness.extension("my-profile")
        .yaml("extensions/my-profile.yml");   // controller class picked up from YAML

@Test
void opAnswers() throws Exception {
    agent.mockMvc().perform(agent.request(MyController::op)
            .contentType(APPLICATION_JSON).content("{\"x\":1}"));
}
```

A `@RegisterExtension static` field triggers JUnit 5 class-level
callbacks — one Spring context per class (fast). Inside `@Nested` classes
where static fields are not allowed, use a non-static field and the
harness switches to per-method lifecycle automatically.

`agent.request(Controller::method, pathVars…)` reads the method's
`@GetMapping` / `@PostMapping` / … at runtime and builds the full
MockMvc request — HTTP method and URL (`/ext/{profile}/…`) in one go,
no route-string duplication.

**Where to dig further.** The full builder surface — `.property(k, v)`,
`.yaml(resource)`, `.connection(...)` / `.connectionYaml(...)`,
`.bean(name, instance)`, `.configuration(Config.class)`,
`.parentContext(ctx)` for inheriting an existing Spring
`ApplicationContext`, controller method-reference resolution rules, and
the `FakeAgentWebhookV1` DSL for scripting webhook responses — is
documented in
[`../workato-agent-extension-test/README.md`](../workato-agent-extension-test/README.md)
and in the Javadoc on
`com.workato.agent.extension.test.AgentExtensionHarness` (shipped in the
`-javadoc` classifier of `workato-agent-extension-test` on GitHub
Packages; IDE will attach it automatically if it is on the test
classpath). The [Java extension tests](#java-extension-tests) section
later in this document is a quick practical overview with a
troubleshooting table.

### Step 3 — Write the Ruby connector

Put `connector.rb` under `src/main/ruby/<name>/connector.rb`. The filename is
mandatory (Workato SDK contract). The connector must:

- declare `secure_tunnel: true` — forces every HTTP call through an on-prem
  agent group instead of leaving Workato's cloud;
- address the agent as `http://localhost/ext/<profile>/<endpoint>` — literal
  `localhost` is the sentinel the tunnel resolves to the agent;
- send header `X-Workato-Connector: enforce` on every request — Workato
  rejects the call if no on-prem connection group is attached.

The `profile` connection field becomes the extension profile name under
`extensions:` in the agent's `config.yml` — it has to match exactly.

### Step 4 — Spec the connector with the Workato Connector SDK (no OPA)

Add `src/test/ruby/<name>/spec/connector_spec.rb`. The spec resolves the
connector via `CONNECTOR_PATH = File.expand_path('../../../../main/ruby/<name>/connector.rb', __dir__).freeze`
and asserts behaviour against VCR cassettes under `src/test/resources/tape_library/<name>/`. The
harness is pinned to `record: :none`, so an unmocked request fails loudly
rather than silently reaching the network. Full workflow (hand-editing
cassettes, re-recording against a live agent, cleanup before commit): see
[Ruby custom-connector tests](#ruby-custom-connector-tests) below.

**Run under the Java JUnit suite.** Each spec file has a companion
`<Name>ConnectorRspecTest.java` with a single `@Test` that calls
`ConnectorRspecRunner.runAndAssertPasses()` — so the Ruby suite rides
into the same `./gradlew test` invocation as the controller unit tests
(step 2) and the `*ExtensionDeployedTest` integration tests (step 5),
and shows up in the same JUnit report. The runner, the IntelliJ
integration (works in IDEA Community without a Ruby plugin), and the
terminal fallback for narrowing to a single example are documented in
[Ruby custom-connector tests](#ruby-custom-connector-tests) below.

### Step 5 — Integration-test against a real OPA (`DeployedAgentLauncher`)

**What a `DeployedTest` is.** Unlike the `AgentExtensionHarness` of step 2
(which is a hermetic `MockMvc` runtime with no agent), a `DeployedTest`
boots the real OPA agent **inside the test JVM**. The launcher loads the
dist's own `agent-core` + `extension-api` jars through an isolated
`URLClassLoader`, drops your extension class into them, writes a merged
`config.yml`, and starts the agent. The end result is indistinguishable
from `bin/run.sh` starting the agent — same Jetty server, same `lib_ext/`
loading rules, same gateway handshake — except the whole stack runs in the
same process as your test, so IDE breakpoints fire anywhere in the chain
(your controller, Spring dispatcher, `agent-core` internals).

**Why alongside `AgentExtensionHarness`?** The mock harness in step 2
covers the ~95 % of test scenarios that are pure Spring wiring
(`@Autowired`, `@Value`, routing, the webhook fake) — fast, hermetic,
CI-friendly. `DeployedAgentLauncher` fills the remaining ~5 % that the
mock cannot reach:

- **classloader isolation from `lib_ext/`** — surfaces shaded-jar collisions
  with agent-provided Spring / Jackson / etc. that the mock classpath hides;
- **real Jetty binding** — chunked encoding, `Expect: 100-continue`,
  streaming / async behaviour, HTTP timeouts;
- **real mTLS tunnel to Workato** — activation certs + trust store + egress
  to `sg*.workato.com` all exercised end-to-end;
- **real agent `ApplicationContext`** — beans only the live agent exposes,
  which an extension might depend on via autowiring.

Reach for a `DeployedTest` for an end-to-end smoke test of a new extension,
to reproduce a prod-only bug, or as the long-lived harness for debugging
a real recipe run (step 6). Day-to-day iteration stays on
`AgentExtensionHarness`.

**How it is wired.** Add `<Name>ExtensionDeployedTest` under
`src/test/java/com/workato/agent/extension/demo/<name>/`.

These tests depend on per-machine state (deployed agent path, activated
certs), so they are gated with
`@DisabledIf(value = DeployedAgentDist.IS_RUNNING_ON_GITHUB_METHOD,
disabledReason = DeployedAgentDist.DISABLED_ON_GITHUB_REASON)` — they run
locally against the dev's deployed agent but auto-skip on GitHub CI. Use
the shared `DeployedAgentDist.AGENT_DIST` constant instead of inlining a
per-test `Path`.

Run **one `@Test` method per JVM invocation** — the agent's `Launcher`
state machine does not permit a second `start()` in the same JVM, so
running the whole class in one run fails the second method.

**Two complementary modes**, both present in every `*ExtensionDeployedTest`:

- **`openLocalAccess()` + direct HTTP** — opens a local port on the agent
  and calls the controller via `agent.httpPost(Controller::method, body)` /
  `agent.requestFor(Controller::method).header(…).build()` + `agent.send(req)`.
  Verifies the full in-agent path (classloader isolation, Jetty binding,
  Spring dispatch) without needing the Workato cloud. In this mode the agent
  does **not** connect to the gateway (by design).
- **No `openLocalAccess()` + `awaitGatewayConnected(Duration)`** — the agent
  stays in full gateway mode and the test blocks until the
  `"Connected to gateway"` marker appears on stdout. Verifies activation
  certs + egress to `sg*.workato.com` + mTLS handshake. This is the mode
  used as the launchpad for step 6.

**Where to dig further.** The full builder surface — tweaking foreign
profiles, overriding `workato.properties` and the gateway trust-store,
adding launcher args, `httpGet` / `requestFor` arity ladder, bare-boot
shape, the mode table — is documented in
[`../workato-agent-extension-test/README.md`](../workato-agent-extension-test/README.md)
§ "Running against the real agent — `DeployedAgentLauncher`" and in the
Javadoc on `com.workato.agent.extension.test.DeployedAgentLauncher`
(shipped in the `-javadoc` classifier of `workato-agent-extension-test`
on GitHub Packages; IDE will attach it automatically if it is on the
test classpath).

### Step 6 — Debug the full Workato → OPA chain

Once your `connectsToWorkatoGateway` test consistently passes, use it as a
long-lived harness for debugging real recipe runs:

1. **Start `<Name>DeployedTest.connectsToWorkatoGateway` in the IDE's
   Debug runner.** The in-JVM agent completes the mTLS handshake and shows
   up as online in the Workato workspace's on-prem agent group — exactly as
   if it were started via `bin/run.sh`.
2. **Set the controller breakpoint to suspend _only the current thread_,
   not all threads.** In IntelliJ: right-click the red dot → Suspend →
   **Thread** (default is **All**). This is non-negotiable — if you suspend
   all threads, the agent's heartbeat scheduler freezes, the gateway side
   decides the agent is dead and tears the tunnel down, and the breakpoint
   just hangs. Thread-suspend keeps the heartbeat loop + Jetty acceptor
   running while your controller frame is paused.
3. **Publish the connector to Workato.** Either paste `src/main/ruby/<name>/connector.rb`
   into the Workato UI editor, or run `workato push` from
   `src/test/ruby/<name>/` with `--connector ../../../main/ruby/<name>/connector.rb`.
   See **Deploying the connector to Workato** below for both paths.
4. **In Workato, build a recipe that calls your action.** Create a
   Connection against the custom connector, set the `profile` field to the
   same name the DeployedTest launched (`"security"` / `"ntlm"` by default)
   and bind it to the on-prem agent group your activated cert belongs to.
   Any trigger will do — "Run on demand" is the shortest path.
5. **Trigger the recipe.** The request leaves the Workato cloud → traverses
   the mTLS tunnel → arrives at the in-JVM agent → hits
   `/ext/<profile>/<endpoint>` → fires your breakpoint. From that frame the
   IDE's call stack walks the full chain: `jetty → ExtensionDispatcher →
   DispatcherServlet → <your controller>`. Step through, mutate variables,
   evaluate expressions — the rest of the agent keeps serving the gateway
   on other threads.

This loop is the fastest way to reproduce production-only bugs
(classloader clashes with `lib_ext/`, Jetty buffering, header handling in
the tunnel) without any build/deploy churn — rebuild only your extension
class, re-run the test, iterate.

## Implementation patterns

Idioms pulled out of the four reference extensions that recur when
authoring a real one. Each is a short cheat-sheet entry — follow the
pointer to the source file for the full context.

### Health probe separate from the heavy action

Expose a cheap, side-effect-free `GET` that returns `{"ok": true}`, and
have the Ruby connector's `test:` lambda target it. Keeps the Workato
"Connect" button from exercising the signing / auth / upstream-HTTP paths
during a connection test. See `SecurityExtension.ping()` and
`TimerExtension.health()`.

### Do NOT use the YAML key `secret:` anywhere in your extension section

The agent's `SecretsPreprocessor` walks the YAML tree and intercepts
**any map that has `secret:` as a direct child**, treating the whole map
as a secret-provider specification: resolve the value of `secret:` as a
secret ID via `SecretsProviderHolder`, then replace the whole map with
the resolved value. So this:

```yaml
extensions:
  my-ext:
    controllerClass: com.example.MyExtension
    secret: HA63A3043AMMMM   # ← traps the whole `my-ext` map
```

is interpreted as «fetch the secret with ID `HA63A3043AMMMM` and replace
the `my-ext` map with it» — the sibling `controllerClass:` entry
disappears, the extension never loads. Even if a real provider is wired,
that is not what the author meant. In local-HTTP test mode no provider is
configured, so config parsing fails outright with
`ConfigParserException: Secret provider is not configured` and the
extension never registers.

Pick any other name (the demo uses `signing-secret:`). Only the literal
string `secret` as a direct map child is reserved —
`secrets:` (plural), `my-secret:`, `signing-secret:`, `api-secret:` are
all safe. See the comment in `SecurityExtension.computeDigest()`.

### Error-response shape for Workato connectors

Throw unchecked exceptions (`IllegalArgumentException` and custom
`BadRequestException` / `NotFoundException`) from your handler, catch them
with `@ExceptionHandler` methods, return
`ResponseEntity.status(...).body(Map.of("error", msg))`. The
`{"error": …}` shape is what the Ruby connector's `after_error_response`
parses out to surface a readable message in the recipe editor. See
`TimerExtension.handleBadRequest` / `handleNotFound` and
`ConfigExtension.badRequest`.

### `InitializingBean` + daemon scheduler + `DisposableBean` for background work

For periodic emission / polling / async queues, implement
`InitializingBean.afterPropertiesSet()` to create the
`ScheduledExecutorService` after properties are injected, and
`DisposableBean.destroy()` to `shutdownNow()` + `awaitTermination(2, SECONDS)`
on unload. Name the thread and mark it daemon so it does not block JVM
shutdown. See `TimerExtension.afterPropertiesSet()` / `destroy()`.

### DCL-lazy shared `HttpClient` + `DisposableBean`

For a shared heavy resource (HTTP client, DB pool, …), use the
double-checked-locking idiom with a `volatile` field so the first request
builds it and later requests reuse it; `DisposableBean.destroy()` closes
it on unload. See `NtlmExtension.client()` / `destroy()`.

### Jackson records with `@JsonProperty` for the Workato JSON contract

Workato SDK uses `snake_case` field names. Define request/response DTOs
as Java records and annotate every component with
`@JsonProperty("snake_case")`, keeping the Java field name in camelCase.
Avoids a custom `PropertyNamingStrategy` and keeps the mapping explicit
per field. See the record cluster at the bottom of `TimerExtension.java`.

### Dedup header on webhook delivery

`AgentWebhookV1.send(...)` is at-least-once (see the API README). Attach
`X-Workato-Event-Id: <random UUID>` on every delivery so Workato triggers
de-duplicate retries on their side — otherwise a retried delivery fires
the recipe twice. See `TimerExtension.emit()`.

### Double validation: connector quick check + server authoritative

The connector can do a cheap preflight check for faster feedback in the
recipe editor, but the authoritative validation lives on the server.
`ConfigExtension.check()` enforces `username.length() > 10`; the Ruby
connector's quick check uses `> 5`. Keep the two thresholds consistent
with explicit comments on both sides. See `ConfigExtension.check()`
Javadoc.

### Layered SSRF mitigation for URL-input extensions

When a request header or body feeds an outbound `HttpGet` / `HttpPost`
URL, layer validations in this order: (1) scheme allow-list (`http` /
`https` only); (2) require non-null host; (3) reject `userinfo` to avoid
racing with auth headers; (4) operator-supplied host allow-list (exact +
`*.suffix` wildcard, IDN-normalised). Document that an empty allow-list
is "allow all" for dev convenience and MUST be configured in production.
See `NtlmExtension.parseHttpUri()` / `hostAllowed()` + class Javadoc.

### Sensitive-header handling rules

When a controller accepts credentials in a header, write a short rules
block in the class Javadoc covering: never log the raw value (not even at
DEBUG), never persist / forward to other sinks, scrub `toString()` on any
carrier object, strip the header before emitting diagnostic payloads from
`@ExceptionHandler`. See `NtlmExtension` class Javadoc ("Maintenance
rules").

### Schedule-before-publish for concurrent lookup safety

When a scheduled job is paired with a map registration, call
`scheduler.scheduleWithFixedDelay(...)` and assign the returned `future`
to the registration object BEFORE `active.put(id, sub)`, so any
concurrent lookup of `active` is guaranteed to see a non-null `future` to
cancel. See the comment in `TimerExtension.subscribe()`.

### Test-side: in-process HTTP sink for webhook / upstream calls

For `*ExtensionDeployedTest`s that need a reachable upstream (webhook
target, NTLM upstream, …), spin up a tiny
`com.sun.net.httpserver.HttpServer` on `127.0.0.1:0` in the test, capture
each exchange on `AtomicInteger` counters + a payload buffer, and assert
on the captured values. See `TimerExtensionDeployedTest` and the
reusable `ntlm/LocalUpstreamServer.java` helper.

### Test-side: poll-with-timeout for asynchronous delivery

For tests that assert on scheduler ticks / async callbacks, use a
`pollFor(...)` helper with a budget instead of `Thread.sleep(...)` — the
test completes as soon as the condition is met and fails loudly with a
message at the end of the budget. See `awaitCallsAtLeast(...)` in
`TimerExtensionTest`.

## Reusing `CLAUDE.md` in your own extension repo

The companion [`CLAUDE.md`](CLAUDE.md) next to this file is designed to
double as a **copy-paste starting template** for Claude agents (or any
other AI assistant that reads a repo-level markdown brief) working on
your own extension codebase. Drop it into the root of your extension
repo once you clone one of the four subdirectories as a starting point,
and your agent inherits every invariant that keeps extensions aligned
with the Workato on-prem agent — reserved YAML keys, Jackson `@JsonProperty`
contract, error-response shape, resource-lifecycle rules, SSRF mitigation
layering, credential-header handling, `*ExtensionDeployedTest`
conventions, Ruby connector layout, `bundle` resolution tree.

Most sections apply verbatim. A short callout at the top of the file
("**This file doubles as a copy-paste template for Claude agents on your
own extension repo**") lists the handful of workspace-specific lines to
rewrite for your own layout, and each such line is marked inline with a
`TEMPLATE NOTE:` tag — so adopting the file is a mechanical find-and-replace
pass over those markers:

- swap the `../workato-agent-extension-{api,test}/README.md` sibling
  paths for the Maven coordinates / GitHub-hosted copies of the same
  READMEs;
- swap `project(':workato-agent-extension-{api,test}')` Gradle project
  references for `com.workato.agent:workato-agent-extension-{api,test}:<version>`
  Maven coordinates (GitHub Packages);
- delete the Apache HttpClient 4.5.14 inline-pin bullet if your extension
  does not use it (NTLM-specific);
- create your own `MyAgentDist`-style helper class (copy
  `DeployedAgentDist.java` wholesale, rename — the shape is preserved in
  the template);
- replace the "What this module is" one-liner with your own extension's
  description.

If you use Claude Code or a similar AI agent on your extension codebase,
dropping this file into your repo root is the fastest way to teach the
agent the invariants that keep extensions working with the agent runtime.
Without it, the agent has to re-derive them from the sibling module
READMEs every time, which is both slower and less reliable than a
curated local brief.

## Project setup: dependencies on the sibling modules

Both the compile and test classpaths resolve through Gradle project
dependencies — no JARs to copy, no versions to mix. The demo module consumes
its two sibling modules in the workspace:

| Module                         | Gradle scope         | Purpose                                                                                                                                                         |
|--------------------------------|----------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `workato-agent-extension-api`  | `compileOnly`        | Production API your extension compiles against. Declared `compileOnly` because the agent provides it at runtime — shading it would cause classloader conflicts. |
| `workato-agent-extension-test` | `testImplementation` | Mock/harness used by tests that run without a running agent.                                                                                                    |

The customer-facing guides for both are shipped alongside the compiled
classes inside their respective jars:

- [`../workato-agent-extension-api/README.md`](../workato-agent-extension-api/README.md) — API reference (allowed
  packages, injection points, lifecycle).
- [`../workato-agent-extension-test/README.md`](../workato-agent-extension-test/README.md) — test harness DSL, `MockMvc`
  patterns, `DeployedAgentLauncher` recipes.

## Building extension

Steps to build an extension:

1. Install [Java 21 SDK](https://adoptium.net/) (or later).
2. Run `./gradlew :workato-agent-extension-demo:jar`.
3. The output is `workato-agent-extension-demo/build/libs/workato-agent-extension-demo-<version>.jar`.

The `jar` task produces a **minimal fat jar** — it bundles only the Apache
libraries that extension code actually imports (today: `commons-codec` for
`Hex`, `commons-lang3` for `StringUtils`), plus our own classes under
`com/workato/agent/extension/demo/`. Everything else the agent provides at runtime —
`extension-api`, Spring, Jackson, Jakarta, SLF4J, Apache HttpClient — is
declared `compileOnly` in `build.gradle` and is **not** shaded. Packaging
what the agent already loads would cause classloader conflicts (see
`../workato-agent-extension-api/README.md` → "Add the API as a provided-scope
dependency") and bloat the deliverable; today the jar weighs under 1 MB.

When you add a new third-party dependency, decide its scope with one
question: *does the agent itself provide this at runtime?*

- **Yes** (any Spring / Jackson / Jakarta / SLF4J / Apache HttpClient
  module, further `com.workato.*` types) → `compileOnly`. Nothing extra
  for tests — the `configurations { testImplementation.extendsFrom
  compileOnly }` block near the top of `dependencies { }` already forwards
  every `compileOnly` entry onto the test classpath, so
  `AgentExtensionHarness` keeps working.
- **No** (anything else — any new Apache Commons module, any client library
  for the system this extension talks to) → `implementation`. It gets
  shaded into the fat jar. Add a one-line comment next to the entry
  pointing at the extension that uses it.

The build strips third-party JAR signatures (`META-INF/*.SF` / `*.DSA` /
`*.RSA`) so the merged archive loads without `SignatureException`.

Useful standalone Gradle tasks:

- `./gradlew :workato-agent-extension-demo:jar` — build the fat jar only.
- `./gradlew :workato-agent-extension-demo:test` — run the demo Java tests,
  including the four `*ConnectorRspecTest` classes that fork `bundle exec rspec`
  for each Ruby connector suite.
- `./gradlew :workato-agent-extension-demo:rubyBundleInstall` — install Ruby gems
  only (automatic prerequisite of `:test`).
- `./gradlew test` — run every module's tests (Java JUnit across api/test/demo —
  the demo's Ruby suites ride in as part of its JUnit layer).

## Installing the extension to OPA

1. Add a new directory called `lib_ext` under Workato agent install directory.
2. Copy the extension JAR file to `lib_ext` directory.
3. Update the `config/config.yml` to add the `lib_ext` file to class path.

```yml
    server:
      classpath: C:\\Program Files\\Workato Agent\\lib_ext
```

4. Update the `config/config.yml` to configure the new extension.

```yml
    extensions:
      security:
        controllerClass: com.workato.agent.extension.demo.security.SecurityExtension
        secret: HA63A3043AMMMM
```

## Java extension tests

Unit tests for the on-prem extensions live under
`src/test/java/com/workato/agent/extension/demo/`. They run against
`AgentExtensionHarness` from the sibling `workato-agent-extension-test`
module (declared as `testImplementation project(':workato-agent-extension-test')`)
— no running agent, no classloader isolation, no Jetty. The authoritative
reference for the harness itself is
[`../workato-agent-extension-test/README.md`](../workato-agent-extension-test/README.md).
The section below is a quick practical overview; anything that contradicts
that README, trust the README.

### Running

| Command                                                                                                                               | What runs                                                           |
|---------------------------------------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------|
| `./gradlew test`                                                                                                                      | Java JUnit **and** Ruby RSpec suites (per-test output for both).    |
| `./gradlew :test`                                                                                                                     | Java only.                                                          |
| `./gradlew :test --tests '*Ntlm*'`                                                                                                    | Only tests whose fully-qualified name matches the pattern.          |
| `./gradlew :test --tests 'com.workato.agent.extension.demo.security.SecurityExtensionTest.computesExpectedSha256OfSecretThenPayload'` | One specific test method.                                           |
| `./gradlew :test --rerun-tasks`                                                                                                       | Force re-run even if nothing changed (useful when a test is flaky). |

Per-test output (`PASSED`/`FAILED`/`SKIPPED`) is enabled via `testLogging` in
`build.gradle`.

### Writing a new test

Pattern — one `AgentExtensionHarness` per profile. Prefer a `static` field so
the harness starts once per class:

```java
import com.workato.agent.extension.test.AgentExtensionHarness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.test.web.servlet.MvcResult;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class MyExtensionTest {

    @RegisterExtension
    static AgentExtensionHarness agent = AgentExtensionHarness.extension("my-profile")
            .yaml("extensions/my-profile.yml")          // or .controller(MyExtension.class)
            .property("some-flag", "true");             // inline overrides win over YAML

    @Test
    void doesTheThing() throws Exception {
        MvcResult result = agent.mockMvc()
                .perform(post(agent.urlFor("/op"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"x\":1}"))
                .andReturn();

        assertEquals(200, result.getResponse().getStatus());
        // ... parse body and assert
    }
}
```

Rules of thumb:

- **Never hand-roll a mock of the Extension API.** Use
  `AgentExtensionHarness`. The harness provides the real
  `AgentExtensionV1`, honours `@Value("${...}")` and
  `getProfileConfiguration()` with the same semantics as the agent, and
  mounts the controller behind `/ext/{profile}/*` so request paths match
  production.
- **YAML fixtures** live under `src/test/resources/extensions/`. Prefer them
  when the configuration is non-trivial; fall back to `.property(k, v)` for
  one-value overrides inside a single test.
- **Real HTTP** in a test is fine when it's a tiny in-process server. See
  `NtlmExtensionTest` for the pattern: `com.sun.net.httpserver.HttpServer` on
  `127.0.0.1:0`, started in `@BeforeEach`, stopped in `@AfterEach`, with
  `AtomicInteger` counters on each handler to assert how many times a URL was
  hit (so you can verify, e.g., that malformed input skipped the HTTP call
  entirely).
- **Error paths** that throw before Spring MVC can wrap them (e.g.,
  `IllegalStateException` from a controller) surface as
  `mockMvc().perform(...)` throwing. Catch it with
  `assertThrows(Throwable.class, () -> …)` and walk the cause chain —
  `SecurityExtensionTest.missingSecretRaisesIllegalStateCarryingProfileName`
  shows the pattern.

### Troubleshooting

| Symptom                                                                | Likely cause                                                                                                                                                  |
|------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `404` on a path that clearly matches                                   | You hit the raw servlet path (`/op`) instead of the prefixed URL. Use `agent.urlFor("/op")`.                                                                  |
| `NoSuchBeanDefinitionException` for a service the controller autowires | The harness context does not scan — register the dependency with `.bean(name, instance)` or `.configuration(Config.class)`.                                   |
| Test method reference doesn't resolve a route                          | Fall back to the explicit `post(agent.urlFor("/path"))` form (see `README-extension-test.md` on the method-reference resolver).                               |
| Shared harness state bleeds between tests                              | A `@RegisterExtension static` harness is reused across all tests in the class. Make sure handlers / counters are per-instance (`@BeforeEach`) and not static. |

See `../workato-agent-extension-test/README.md` for the complete harness DSL,
parent-context inheritance, non-JUnit framework hooks, and the full
troubleshooting table.

## Ruby custom-connector tests

Each on-prem extension has a companion Workato custom connector (Ruby) under
`src/main/ruby/<name>/connector.rb` — the deliverable that gets published to
Workato. The test harness around each connector lives under
`src/test/ruby/<name>/` as a **self-contained Workato SDK project**, so each
connector can be exercised without a running agent and without a Workato
cloud account.

```
src/main/ruby/
├── security/connector.rb      ← one connector.rb per extension (filename is fixed by the SDK)
├── ntlm/connector.rb
└── timer/connector.rb

src/test/ruby/
├── Gemfile                    ← shared — pulls in workato-connector-sdk + rspec + vcr + webmock
├── Gemfile.lock               ← shared — one `bundle install` serves every suite
├── spec_helper.rb             ← shared — VCR + RSpec config
├── security/                  ← test harness for one connector
│   ├── .rspec
│   ├── settings.yaml          ← connection fields the specs load as settings
│   └── spec/
│       ├── spec_helper.rb     ← one-liner: `require_relative '../../spec_helper'`
│       └── connector_spec.rb  ← CONNECTOR_PATH points at ../../../../main/ruby/<name>/connector.rb
├── ntlm/                      ← same layout
└── timer/                     ← same layout

src/test/resources/tape_library/
├── security/                  ← VCR cassettes per connector (one YAML per HTTP interaction set)
├── ntlm/
└── timer/
```

Bundler walks up from any connector subdir to the shared `Gemfile`, so each
subdirectory still behaves like a standalone SDK project (`cd src/test/ruby/<name>
&& bundle exec rspec` works unchanged). The shared `spec_helper.rb` resolves
the per-connector cassette dir by matching the CWD basename to the subdir
under `src/test/resources/tape_library/`.

### Running

Each Ruby connector suite is driven by a JUnit test in the matching Java
package: `src/test/java/.../demo/<name>/<Name>ConnectorRspecTest.java`
calls the zero-arg `ConnectorRspecRunner.runAndAssertPasses()`, which
auto-detects the connector subdir from the test's package and the module
marker from its code source, then forks `bundle exec rspec` in
`src/test/ruby/<name>/` and streams stdout/stderr through to the Java test
runner's console. There is no per-connector Gradle Exec task — the JUnit
test *is* the Gradle hook.

| Command                                                                            | What runs                                                                                                                       |
|------------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------|
| `./gradlew test`                                                                   | Java JUnit (every module); the four `*ConnectorRspecTest` classes on the demo side fork `bundle exec rspec` for each connector. |
| `./gradlew :workato-agent-extension-demo:test --tests '*<Name>ConnectorRspecTest'` | One Ruby suite — e.g. `*ConfigConnectorRspecTest`, `*NtlmConnectorRspecTest`.                                                   |
| `cd src/test/ruby/<name> && bundle exec rspec [spec_path[:line]] [-e …]`           | Fastest local iteration — skips Gradle, full rspec CLI (needed for narrowing to a single example from the terminal).            |

Prerequisites: Ruby 3.4+ and `bundler`. The repo does NOT ship a
`.tool-versions` / `.ruby-version` file — the minimum version is enforced
by the Gemfile's `ruby '~> 3.4.0'` directive (Bundler fails fast if the
active Ruby is incompatible). Pick whichever version manager you prefer
(asdf, rbenv, chruby, system Ruby). Both the Gradle `rubyBundleInstall`
task and `ConnectorRspecRunner` locate `bundle` via `$BUNDLE_BIN` →
`~/.asdf/shims/bundle` → `bundle` on PATH, in that order. On CI runners
that provision Ruby differently (e.g., `ruby/setup-ruby`), set
`BUNDLE_BIN` if the default lookup picks the wrong interpreter.

### Running a spec from IntelliJ IDEA

**With the JetBrains Ruby plugin (Ultimate or RubyMine).** Point
*Preferences → Languages & Frameworks → Ruby SDK and Gems* at
`~/.asdf/installs/ruby/3.4.5/bin/ruby`, enable **Use bundler** under
*Ruby → RSpec*, and in the RSpec run-configuration template set
**Working directory** to the per-connector subdir (`src/test/ruby/<name>`) —
otherwise VCR will look for cassettes relative to the wrong CWD. Afterwards
the gutter triangles on `describe` / `it` run that example through
`bundle exec rspec` with the correct working dir.

**Without the Ruby plugin (IDEA Community).** Run the matching JUnit
test — e.g. right-click `ConfigConnectorRspecTest` → **Run**. The IDE
executes it like any other JUnit test; the runner forks `bundle exec
rspec` under the hood and the Ruby output lands in the standard test
console. To narrow to a single example from IDEA Community without the
Ruby plugin, drop out to the terminal: `cd src/test/ruby/<name>/ &&
bundle exec rspec -e '…'`.

Convention: each `connector_spec.rb` has a header comment with the exact
commands for both runners — copy-paste into the IDE run config.

### Writing a new spec

```ruby
CONNECTOR_PATH = File.expand_path('../../../../main/ruby/<name>/connector.rb', __dir__).freeze

RSpec.describe 'onprem <name> connector' do
  let(:settings) { Workato::Connector::Sdk::Settings.from_default_file }
  let(:connector) { Workato::Connector::Sdk::Connector.from_file(CONNECTOR_PATH, settings) }

  describe 'actions.<action_name>' do
    it 'does the thing' do
      VCR.use_cassette('<cassette_name>') do
        output = connector.actions.< action_name >.execute(settings, 'field' => 'value')
        expect(output['something']).to eq(...)
      end
    end
  end

  describe 'methods.<method_name>' do
    it 'returns the expected value' do
      expect(connector.methods.< method_name > (settings)).to eq(...)
    end
  end
end
```

Rules of thumb:

- Any HTTP the connector performs **must** be wrapped in `VCR.use_cassette`.
  `spec_helper.rb` is configured with `record: :none`, so an unmocked request
  fails loudly rather than silently reaching the network.
- Pure Ruby helpers (`methods.*` that don't do HTTP) can be asserted directly
  without a cassette.
- `settings.merge('key' => 'value')` to override one field for a single spec
  without editing `settings.yaml`.

### Working with VCR cassettes

Cassettes live in `src/test/resources/tape_library/<name>/`. Each file is a plain
YAML dump of one or more HTTP interactions. The default VCR matcher is
`[:method, :uri]` — request body and headers are **not** compared, so you can
change what the connector sends without invalidating a cassette, as long as
the method and URL stay the same.

#### Hand-editing (default workflow)

Because the agent is a Java process that the Ruby suite never contacts, our
cassettes are **synthetic** — authored by hand to describe what we expect the
agent to answer. Pick an existing file as a template and edit the response
body / status:

```yaml
---
http_interactions:
  - request:
      method: post
      uri: http://localhost/ext/<profile>/<path>
      body: { encoding: UTF-8, string: '' }   # ignored by default matcher
      headers: { }
    response:
      status: { code: 200, message: OK }
      headers:
        Content-Type: [ application/json ]
      body:
        encoding: UTF-8
        string: '{"signature":"..."}'
      http_version: '1.1'
    recorded_at: Thu, 15 Oct 2026 10:00:00 GMT
recorded_with: VCR 6.3.1
```

#### Re-recording against a live endpoint

The cassettes currently in the repo were authored by hand. If you want VCR to
capture a real response instead — because the agent-side contract changed, or
because you'd rather exercise the real stack once than hand-maintain the YAML
— the workflow below runs a stand-alone agent (not attached to the Workato
cloud gateway) and points VCR at it.

Record modes used below:

- `:none` (default here) — never record. Fail if no matching cassette.
- `:once` — record if cassette is missing, otherwise replay.
- `:new_episodes` — replay existing interactions, record anything new.
- `:all` — always record, overwriting.

##### 1. Install the agent

Follow the official install instructions for your platform —
[Linux (DEB)](https://docs.workato.com/en/on-prem/groups/add-agent/linux-deb),
[Linux (RPM)](https://docs.workato.com/on-prem/groups/add-agent/linux-rpm.html),
[macOS](https://docs.workato.com/en/on-prem/groups/add-agent/macos.html),
or [Windows](https://docs.workato.com/en/on-prem/groups/add-agent/windows).
We'll refer to the install root as `<AGENT_HOME>`.

##### 2. Install the extension JAR

Build and drop it into the agent's extension directory:

```sh
./gradlew jar
mkdir -p <AGENT_HOME>/lib_ext
cp build/libs/workato-agent-extension-demo-*.jar <AGENT_HOME>/lib_ext/
```

##### 3. Configure the agent profiles

Edit `<AGENT_HOME>/conf/config.yml` so the agent knows where the JAR is and
which extensions to mount. The profile names must match the Ruby
`settings.yaml` `profile:` field (`security` / `ntlm`).

```yml
server:
  classpath: <AGENT_HOME>/lib_ext
extensions:
  security:
    controllerClass: com.workato.agent.extension.demo.security.SecurityExtension
    secret: a-local-test-secret
  ntlm:
    controllerClass: com.workato.agent.extension.demo.ntlm.NtlmExtension
    # connect-timeout-ms / read-timeout-ms can be set here too
```

##### 4. Start the agent in stand-alone mode

The agent is launched via `<AGENT_HOME>/bin/run.sh`. The typical manual-run
invocation passes three flags that together redirect the dist at a chosen
gateway environment and point it at the extension `config.yml`:

```sh
bin/run.sh \
    --workato-properties conf/workato.properties \
    --cert 'conf/root_ca_preview.pem|conf/root_ca-v20240530-10y-preview.pem' \
    --conf ./conf/config.yml
```

- `--workato-properties` redirects the dist at an environment other than
  the one its jars default to.
- `--cert` overrides the jar-bundled trust-store with the loose PEMs that
  belong to the redirected environment.
- `--conf` names the `config.yml` the agent should merge extension profiles
  from. Passing it explicitly is the convention even when the file is at
  its default location (`conf/config.yml`), because it keeps the invocation
  self-contained — a reader of the script does not have to remember which
  flags default to which paths.

A typical dev run also appends the two telemetry-silencing flags so test
traffic does not reach the production log aggregator / OTel collector —
see "Quieting dev-run telemetry" below for the rationale:

```sh
bin/run.sh \
    --workato-properties conf/workato.properties \
    --cert 'conf/root_ca_preview.pem|conf/root_ca-v20240530-10y-preview.pem' \
    --conf ./conf/config.yml \
    --log-cloud-off \
    --otel-tracing=false
```

Any further flag families (local HTTP exposure, etc.) go on the same line
alongside these. Platform-packaged installs have their own start command
on top — on Linux/systemd installs it is `sudo systemctl start
workato-agent.service`; see
[Run an on-prem agent](https://docs.workato.com/on-prem/agents/run.html)
for the per-platform specifics.

The remainder of this section documents each launcher-flag family: gateway
/ trust-store redirection, dev-run telemetry, local HTTP exposure. All of
them can be added to the same `bin/run.sh` invocation, mix freely, and
also apply to `DeployedAgentLauncher`-driven tests.

###### Pointing an arbitrary agent at an arbitrary workspace / root-CA bundle

Two launcher flags let any deployed agent dist talk to any Workato
environment — useful for running one local install against preview, prod,
or a custom datacenter without re-installing:

- **`--workato-properties <path>`** — points the agent at an alternative
  `workato.properties` (gateway hosts, agent version, trust-CA names, …).
  Resolved relative to the agent's CWD; use an absolute path when starting
  from elsewhere.
- **`--cert '<pem>|<pem>|…'`** — pipe-separated list of root-CA PEM files
  the agent should trust for the outbound mTLS tunnel. Quote the value so
  the shell does not interpret the `|`. Multiple PEMs let you transition
  from an expiring root to its replacement without downtime.

Both files already exist inside **any agent dist that natively targets the
environment you want** — Workato ships them at the root of the classpath
inside `agent-launcher-*.jar` (that is what the agent reads by default).
So you do not author them: download the dist for the target environment
(preview, dev, prod, a custom datacenter), extract `workato.properties`
and every PEM listed in its `gateway.ca.file` (pipe-separated) out of the
source dist's `agent-launcher-*.jar`, and drop the extracted files
side-by-side into `conf/` of the dist you actually want to run.

The file has four load-bearing keys — the environment, its two gateway
load-balancer hostnames, and the PEM resources that sign them:

```properties
# agent-launcher-<version>.jar!/workato.properties — sample from a preview build
agent.version=34.1
agent.default.gateway=sg3.preview.workato.com|sg4.preview.workato.com
gateway.ca.file=root_ca_preview.pem|root_ca-v20240530-10y-preview.pem
```

The `agent.version` (shown here as `34.1`) reflects whichever OPA release
the source dist shipped — any current version is fine; nothing in the
extension API is version-specific below OPA 34, which first shipped
`extension-api-*.jar` in `lib/`.

Activation certs (`cert.key`, `cert.pem`) do **not** come from the source
dist — they are workspace-bound and are produced when you activate
`<AGENT_HOME>` against your Workato workspace per the official
[install instructions](https://docs.workato.com/on-prem/agents.html)
(platform-specific; e.g. the per-platform
[`add-agent/*` pages](https://docs.workato.com/on-prem/groups/add-agent/linux-rpm.html)).
Same as for any other install — nothing extension-specific. Only
`workato.properties` + `root_ca_*.pem` are environment-bound and portable
across dists.

The same two flags are what `DeployedAgentLauncher` auto-injects when it
boots an agent in-process from a test. See
[`../workato-agent-extension-test/README.md`](../workato-agent-extension-test/README.md)
→ "Dist layouts and run modes" for the in-process variant and the layouts
that trigger each behaviour.

###### Quieting dev-run telemetry

A deployed agent normally ships process logs to Workato's cloud log
aggregator and publishes OpenTelemetry spans to the production collector.
Neither is wanted while you develop or reproduce an issue against your own
install — your test traffic pollutes production observability and, for the
log stream, also costs quota. Two launcher flags turn both off:

- **`--log-cloud-off`** — logs stay in the local file / stdout appenders;
  no uplink to the cloud log stream.
- **`--otel-tracing=false`** — the OTel exporter is suppressed; nothing is
  published to the tracing backend. Both forms are accepted: the equals
  form `--otel-tracing=false` and the space form `--otel-tracing false`.

Equivalent via `conf/config.yml` (useful when you cannot or do not want to
touch the launch command — e.g., a systemd unit, a Dockerfile `CMD`, or a
local install you re-use across several debugging sessions):

```yaml
logging:
  cloud: false

otel:
  sdk:
    disabled: true
```

Either path has the same effect; both blocks sit at the root of
`config.yml` (not under `extensions:`). The CLI flags remain the right
choice when you want a one-off override for a single run without editing
the dist on disk.

`DeployedAgentLauncher` auto-injects both for every in-process test run for
the same reasons; pass them explicitly via `argument("--otel-tracing=true")`
if you need to turn either back on (e.g., validating that your extension
actually emits spans).

Quick sanity check — the agent should answer the mounted route:

```sh
curl -XPOST -H 'Content-Type: application/json' \
     -d '{"payload":"hello"}' \
     http://127.0.0.1:8080/ext/security/computeDigest
# → {"signature":"..."}
```

##### 5. Align the connector URL with the live agent

The connectors in this repo hard-code `http://localhost/...` (which is the
URL shape Workato's secure tunnel expects in production). For local
recording, those URLs must resolve to the port the agent listens on. Two
options:

- **Port 80:** start the agent with `--connector-listen=http://127.0.0.1:80`
  (needs root/`sudo` on macOS/Linux). Then the hard-coded URLs just work.
- **Any other port:** add a `base_url` field to the connector connection and
  reference it from each `post(...)` call, e.g.
  `post("#{connection['base_url']}/ext/#{connection['profile']}/computeDigest", ...)`
  with `base_url: http://127.0.0.1:8080` added to `settings.yaml` for the
  recording session. Revert the production URL back to `http://localhost/...`
  (or keep `base_url` with a `'http://localhost'` default) before shipping —
  the Workato runtime relies on literal `localhost` to route through the
  tunnel.

##### 6. Record

Delete the stale cassette, flip the record mode, run the one spec:

```sh
rm src/test/resources/tape_library/<name>/<cassette_name>.yml
```

```ruby
# src/test/ruby/<name>/spec/spec_helper.rb — temporarily
c.default_cassette_options = { record: :once } # was :none
```

```sh
cd src/test/ruby/<name>
bundle exec rspec spec/connector_spec.rb -e 'the one example'
```

VCR writes `src/test/resources/tape_library/<name>/<cassette_name>.yml` from whatever the agent
returned. Future runs replay it.

##### 7. Clean up before committing

- **Revert `record: :none`** in `spec_helper.rb`. Leaving `:once` or
  `:new_episodes` in the shared helper lets tests silently reach the network
  on CI.
- **Revert the connector URL** back to the production `http://localhost/...`
  form (or remove the test-only `base_url` from `settings.yaml`).
- **Review the cassette.** VCR captures all headers verbatim, including any
  session/trace tokens the agent happens to emit — scrub what you don't want
  checked in.
- **Run `./gradlew test`** to verify replay works with the new cassette.

If you don't have a live agent, hand-editing the YAML (preceding section)
is the supported workflow and what the cassettes in this repo were produced
with.

#### Updating one entry inside a cassette

For a small change (e.g., a different signature in the response) it's usually
faster to edit the YAML directly than to re-record. Just change the `body`
field — the next test run picks it up.

### Troubleshooting

| Symptom                                                                                                      | Likely cause                                                                                                                                                                                                               |
|--------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `WebMock::NetConnectNotAllowedError`                                                                         | Spec hits a URL not covered by any cassette. Wrap the call in `VCR.use_cassette`, or add a cassette whose request `method`+`uri` matches.                                                                                  |
| `VCR::Errors::UnhandledHTTPRequestError: An HTTP request has been made that VCR does not know how to handle` | Same as above — no cassette matches the request.                                                                                                                                                                           |
| `Could not find 'bundler' (X.Y.Z) required by your Gemfile.lock`                                             | Gradle is calling the wrong `bundle` (system Ruby vs. project Ruby). Set `BUNDLE_BIN` to the right executable, or run `cd src/test/ruby/<name> && bundle install` once to let your Ruby manager pick up the right version. |
| Tests pass locally but fail in CI                                                                            | Different Ruby version. The Gemfile's `ruby '~> 3.4.0'` directive is enforced by Bundler — make sure the CI runner's active Ruby satisfies it (e.g., `actions/setup-ruby@v1 with: ruby-version: 3.4`).                     |

## Deploying the connector to Workato

Each `src/main/ruby/<name>/connector.rb` must be published to a Workato
workspace before any recipe can use it. There are two supported paths — the
Workato UI (manual, no gem needed) and the SDK CLI (`workato push`, scriptable
and the only option for CI).

### Option 1 — Paste into the Workato UI

Fastest for a one-off or when iterating interactively. No gem required —
everything happens in the browser.

#### Create the connector (first-time only)

1. In your Workato workspace open **Tools → Connector SDK**.
2. Click the **New connector** button (top-right of the Connector SDK home).
3. Choose a starting point — the current options documented by Workato are
   **Get guided from a Workato template** or **Import OpenAPI specification**.
   Pick the template path (OpenAPI only applies to REST APIs with a public
   spec, which doesn't fit the agent proxy case). You'll replace the template
   code wholesale in the next step.
4. Enter a title (e.g. *On-prem security (SHA-256)*), description, and logo,
   then click **Go to editor**.

#### Paste the connector source

5. In the editor, open the **Source code** tab (the CodeMirror-based editor —
   you'll see the template Ruby there).
6. Select all of it and replace with the full contents of
   `src/main/ruby/<name>/connector.rb` from this repository.
7. Save the draft with **⌘-S** (macOS) / **Ctrl-S** (Windows/Linux).
   Save-as-draft does not yet make the version usable in recipes — it's a
   working copy only.

#### Smoke-test from the editor

8. Open the **Connection** panel (right-hand side of the editor), fill in the
   connection fields (for the security connector that's just `profile`; for
   NTLM it's `profile` + credentials) and click **Connect**. This runs the
   `test:` lambda against your agent. A green tick means the agent answered.
9. Open the **Test code** / **Debugger** tab, pick an action
   (`sha256_digest` / `get`), supply a sample input, and run it. The response
   from the live agent is shown in the panel.

#### Release

10. When the draft behaves as expected, click **Release latest version**
    (top-right). Only released versions are visible to recipes.
11. In the recipe editor, add a step → search for your connector by title →
    pick an action.

Subsequent updates: edit the Source code → **Save** → smoke-test → **Release
latest version**. The UI keeps a version history; previous releases stay
active until superseded, so you can roll back by re-releasing an older
version from the version list.

> UI label caveat: Workato tweaks the editor layout from time to time. If a
> button name below doesn't match what you see, the authoritative reference
> is [Using the Workato Connector SDK](https://docs.workato.com/developing-connectors/sdk/quickstart/quickstart.html)
> — the overall flow (new connector → paste → save → release → use in recipe)
> is stable even when labels drift.

### Option 2 — Push from the CLI (`workato push`)

Scriptable and the only option if you want publishing to happen as part of a
CI pipeline. Requires the same `workato-connector-sdk` gem the tests use
(declared in the shared `src/test/ruby/Gemfile`) and a workspace API token.

#### 2.1. Create an API client in Workato

In the workspace open **Workspace admin → API clients → + Create API client**.
Grant it the **Get details** permission on the Developer API (minimum required
by `workato push`); scope the client to your sandbox folder if you have one.
Copy the token immediately — you cannot retrieve it later.

#### 2.2. Push

The `Gemfile` + lockfile that pull in `workato-connector-sdk` live under
`src/test/ruby/<name>/` (same SDK project the specs use), while `connector.rb`
is under `src/main/ruby/<name>/`. Run `bundle exec` from the test directory
and point `--connector` at the deliverable:

```sh
cd src/test/ruby/<name>
WORKATO_API_TOKEN='…' bundle exec workato push \
    --connector ../../../main/ruby/<name>/connector.rb \
    --api-token "$WORKATO_API_TOKEN" \
    --environment https://app.workato.com \
    --notes "release from $(git rev-parse --short HEAD)"
```

- `--environment` must match your workspace's data center
  (`https://app.workato.com`, `https://app.eu.workato.com`,
  `https://app.au.workato.com`, …).
- `--notes` becomes the version description visible in the UI's version list.
- `--folder <ID>` optionally targets a specific workspace folder.
- `--title`, `--description` (path to README), `--logo` (path to PNG/JPG)
  override the title / description / logo of the published connector.

First push creates the connector; subsequent pushes add a new version — the
previously-released version stays active until you release the new one from
the UI (or via the Workato Platform API).

#### 2.3. Suggested Gradle wiring (optional)

If you want publishing in the same build, add Exec tasks mirroring the test
ones — they live in `src/test/ruby/<name>` (the Gemfile home) and point at
the connector under `src/main/`:

```groovy
task securityPush(type: Exec) {
    group = 'publishing'
    workingDir file('src/test/ruby/security')
    commandLine bundleBin(), 'exec', 'workato', 'push',
            '--connector', '../../../main/ruby/security/connector.rb',
            '--api-token', System.getenv('WORKATO_API_TOKEN'),
            '--environment', System.getenv('WORKATO_BASE_URL') ?: 'https://app.workato.com',
            '--notes', "release from ${project.version}"
}
```

Do **not** hook this into `check` — it has external side effects.

### Verifying after deployment

- In the recipe editor the custom connector appears under
  **+ App → <your connector title>**.
- Open a connection, set `profile` to a profile the agent actually has in
  `config.yml`, click **Connect**. The connection test lambda runs the same
  `post('…/computeDigest' | '…/request')` the specs exercise.
- If the test fails with HTTP 404, the extension isn't mounted on the agent
  (check the agent log or `agent.getContext().getProfileName()` returns null).
- If it fails with `Workato::Connector::Sdk::...`-shaped errors, the
  connector Ruby code is at fault; reproduce locally with
  `bundle exec rspec` first.

## Using an extension in a recipe

Each extension ships with a companion Workato custom connector under
`src/main/ruby/<name>/connector.rb`. The connector is what the recipe talks
to; the extension is what the connector talks to. For the per-connector
contract (actions, triggers, connection fields), open the matching
per-extension README linked in the **Available extensions** table below.

To publish and wire up a connector in a Workato workspace, see
**Deploying the connector to Workato** earlier in this document.

## Available extensions

Each extension is a standalone Java `@RestController` plus a companion Workato
custom connector. Per-extension documentation (what it does, what Extension
API features it demonstrates, HTTP endpoints, YAML keys it reads) lives next
to its Java class — follow the links.

| Extension                                                                         | What it demonstrates                                                                                                                                                                                                                                                                                 | HTTP surface                                                            |
|-----------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------|
| **[security](src/main/java/com/workato/agent/extension/demo/security/README.md)** | The minimum-viable extension — `@Inject AgentExtensionV1`, YAML read via `getProfileConfiguration()`, one `@PostMapping` endpoint.                                                                                                                                                                   | `POST /computeDigest`                                                   |
| **[ntlm](src/main/java/com/workato/agent/extension/demo/ntlm/README.md)**         | `@Value("${…}")` property injection with defaults, lazy-init of a shared `HttpClient` (DCL pattern), `@RequestHeader`-driven inputs, forwarding upstream status via `HttpServletResponse`.                                                                                                           | `POST /request`                                                         |
| **[timer](src/main/java/com/workato/agent/extension/demo/timer/README.md)**       | **`AgentWebhookV1.send(...)`** with per-profile retry policy, `webhook_subscribe` / `_unsubscribe` HTTP contract, Jackson records with `@JsonProperty`, background `ScheduledExecutorService` with `DisposableBean.destroy()` lifecycle.                                                             | `GET /webhook/health`, `POST /webhook/{subscribe,unsubscribe,fire_now}` |
| **[config](src/main/java/com/workato/agent/extension/demo/config/README.md)**     | Configuration surface — same two values read four ways: profile Map vs. `@Value` plain field; connection Map vs. `@Value` handler-method parameter. Includes `ConnectionProperties.contentHash()` and a separate `/check` endpoint the `test:` lambda targets for server-side connection validation. | `GET /show`, `GET /check`                                               |

Clone any of these four subdirectories under
`src/main/java/com/workato/agent/extension/demo/` as the starting point for
a new extension, then follow the six-step **Development workflow** at the
top of this document.

## References

Workato documentation used while building and testing this project. Prefer
the READMEs that ship with the sibling modules
([`../workato-agent-extension-api/README.md`](../workato-agent-extension-api/README.md),
[`../workato-agent-extension-test/README.md`](../workato-agent-extension-test/README.md))
for the Java-side API / mock-harness contracts; the links below cover the
surrounding Workato tooling.

### On-prem agent

- [On-prem agent overview](https://docs.workato.com/on-prem/agents.html)
- [Run an on-prem agent](https://docs.workato.com/on-prem/agents/run.html) — platform-specific start/stop commands.
- [Monitoring (`--mgmt-listen`)](https://docs.workato.com/on-prem/agents/monitoring.html)
- [Extensions overview](https://docs.workato.com/on-prem/agents/extension.html) — the production docs for the extension
  model.
- Install guides:
  [Linux DEB](https://docs.workato.com/en/on-prem/groups/add-agent/linux-deb),
  [Linux RPM](https://docs.workato.com/on-prem/groups/add-agent/linux-rpm.html),
  [macOS](https://docs.workato.com/en/on-prem/groups/add-agent/macos.html),
  [Windows](https://docs.workato.com/en/on-prem/groups/add-agent/windows).

### Workato Connector SDK (Ruby)

- [`workato-connector-sdk` on GitHub](https://github.com/workato/workato-connector-sdk) — gem source and README.
- [SDK CLI — Getting started](https://docs.workato.com/developing-connectors/sdk/cli/guides/getting-started.html) —
  install, `workato new`, `workato exec`, running tests.
- [SDK CLI — Commands reference](https://docs.workato.com/en/developing-connectors/sdk/cli/reference/cli-commands.html) —
  full flag reference for `workato push`, `workato edit`, `workato oauth2`.
- [SDK CLI — Project directory reference](https://docs.workato.com/developing-connectors/sdk/cli/reference/cli-project-directory-reference.html) —
  the layout Workato expects (`connector.rb`, `settings.yaml`, `spec/`, `tape_library/`).
- [SDK CLI — RSpec guide (
  `connector_spec`)](https://docs.workato.com/developing-connectors/sdk/cli/guides/rspec/connector_spec.html) — test
  patterns, `Connector.from_file`, VCR integration.
- [SDK CLI — RSpec reference](https://docs.workato.com/en/developing-connectors/sdk/cli/reference/rspec-commands.html).

### Workato Platform API

- [Custom connectors API](https://docs.workato.com/workato-api/custom_connectors.html) — if you prefer to publish via
  HTTP instead of `workato push`.
