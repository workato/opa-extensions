# Extension Test Harness — Maintainer Notes

Module-level invariants for Claude agents. Customer-facing usage guides
(builder DSL walkthroughs, deployed-dist recipes, troubleshooting tables)
live in `README.md` next to this file.

> **For the customer-facing walkthrough — `AgentExtensionHarness` DSL,
> `DeployedAgentLauncher` recipes, `ConnectorRspecRunner`, full
> troubleshooting — read [`README.md`](README.md).** This file keeps only
> the invariants and load-bearing "why" blocks a maintainer needs when
> changing the harness, the launcher, or the fakes. Full code signatures
> live in the Javadoc on each public class.

## Keep companion artifacts in sync (BLOCKING)

Any public API change on `AgentExtensionHarness`, `DeployedAgentLauncher`,
`ConnectorRspecRunner`, or `FakeAgentWebhookV1` — new builder method,
renamed accessor, new behaviour — must be reflected in the same PR in:

- `README.md` next to this file (builder tables, examples, troubleshooting);
- the Javadoc on the public class;
- for `FakeAgentWebhookV1` behavioural changes: `WebhookApiProductionParityTest`
  in `modules/agent-launcher/src/test/java/.../extension/` of the OPA repo
  (executable guarantee that the fake stays bit-for-bit identical to
  production's `AgentWebhookV1Impl`).

## Invariant: dependency closure

Compile-time deps are intentionally minimal — adding more makes the harness
heavier than the extension it tests:

| Dependency                                                 | Why                                                       |
|------------------------------------------------------------|-----------------------------------------------------------|
| `project(":workato-agent-extension-api")`                  | The sole agent-side dep: types customers compile against  |
| `org.springframework:spring-webmvc`                        | DispatcherServlet / HandlerMapping — the runtime          |
| `org.springframework:spring-test`                          | MockMvc                                                   |
| `jakarta.servlet:jakarta.servlet-api`                      | Spring MVC + MockMvc leak `jakarta.servlet.*` types       |
| `com.fasterxml.jackson.core:jackson-databind`              | Default JSON converter in Spring MVC                      |
| `com.fasterxml.jackson.dataformat:jackson-dataformat-yaml` | YAML fixture parsing (`.yaml(resource)`)                  |
| `org.junit.jupiter:junit-jupiter-api`                      | `BeforeAll`/`AfterAll`/`BeforeEach`/`AfterEach` callbacks |
| `org.slf4j:slf4j-api`                                      | Diagnostic logging; implementation provided by customer   |

**Must NOT add:** `agent-core`, `connector-api`, Jetty, Logback, or any
other agent-side jar. `DeployedAgentLauncher` loads the agent reflectively
from the on-disk dist via an isolated `URLClassLoader`; the agent's jars
never enter extension-test's compile classpath, which is what keeps the
invariant tight.

## Public API surface

Four public classes — everything else in the package is deliberately
package-private:

| Class                     | Role                                                                           |
|---------------------------|--------------------------------------------------------------------------------|
| `AgentExtensionHarness`   | In-memory `MockMvc` harness mirroring the agent's per-endpoint Spring context  |
| `DeployedAgentLauncher`   | In-process launcher for the real agent against an on-disk dist                 |
| `FakeAgentWebhookV1`      | Scripted fake for the webhook API — public so customers can construct it standalone (unit tests that build a controller by hand without the harness) |
| `ConnectorRspecRunner`    | Forks `bundle exec rspec` from a JUnit test                                    |

Package-private helpers (`FakeAgentExtension`, `EndpointPropertySource`,
`PropertyResolution`, `ControllerMethodResolver`, the two Profile-and-
Connection resolvers, `ArgumentResolverRegistrar`) back the four public
classes and must stay internal — customers that reach into them bypass
the fidelity invariants documented below.

Full method signatures are in the Javadoc on each public class; the
customer-facing tables in `README.md` cover the day-to-day surface.

## `AgentExtensionHarness` — load-bearing design decisions

### MockMvc, not an embedded Jetty

`MockMvc` runs Spring MVC without a real HTTP stack. Fast, no port
coordination, no socket cleanup. Does not catch Jetty-specific bugs
(buffering, chunking, timeout boundaries) — those are the agent's own
integration tests' territory inside `agent-launcher` (OPA repo); the
harness is for customer-side logic.

### Servlet-path emulation via `defaultRequest(...).servletPath(...)`

Production agent mounts each extension at servlet mapping `/ext/{name}/*`;
Spring MVC then matches `@RequestMapping` relative to the servlet path.
In MockMvc there is no servlet mapping — Spring would see
`/ext/my-profile/op` as the full handler path and fail to match
`@RequestMapping("/op")`.

Fix: pre-set `servletPath = "/ext/{name}"` on every MockMvc request via
`MockMvcBuilders.defaultRequest(get("/").servletPath(...))`. Spring MVC then
computes `pathInContext = requestURI - contextPath - servletPath = "/op"`,
which matches. Requests coming in through `agent.urlFor(...)` therefore
behave production-identically.

**`.urlFor()` must always be used.** A raw `/op` works too (because
`defaultRequest.servletPath` is a merge default), but it does not catch
absolute-URL bugs the way the prefixed path does.

### `EndpointPropertySource` — direct map lookup, not hierarchical

Copied semantically from `com.workato.agent.extension.EndpointPropertySource`
in `agent-core` (OPA repo). Dots in keys are literal — a property
`mail.pop3.username` is retrieved as that string; no traversal into nested
maps. Production contract; replicating it keeps `@Value` behaviour
identical.

Also preserves the production naming convention
`"{profileName}PropertySource"` — at least one customer pattern locates the
PropertySource by class and strips the suffix, so changing either the
class name or the suffix is a breaking change.

**Connection payload is deliberately NOT registered as a PropertySource
on the Environment** — plain-field `@Value` would otherwise reach it, which
violates the visibility matrix below. Connection reachability is layered
on through the autowire-candidate resolver and the handler-method argument
resolver. `EndpointPropertySource.forConnection(...)` is exposed as a
utility for future custom wiring but the harness itself does not call it.

### `AgentConfiguration` is unmodifiable in the harness too

`FakeAgentExtension.unmodifiableConfiguration(...)` wraps the properties
in `Collections.unmodifiableMap(new LinkedHashMap<>(src))` and exposes
the view via an `AbstractMap`-based `AgentConfiguration`. Identical to
the production `AgentExtensionV1Impl.UnmodifiableConfiguration`.

Not just a `LinkedHashMap` — because a controller that accidentally
mutates `cfg.put(...)` would see the test pass and production fail with
`UnsupportedOperationException`. Test contract must stay strictly as
tight as production's.

### `ConnectionProperties` fidelity: unmodifiable + bit-for-bit SHA-256

`FakeAgentExtension.unmodifiableConnection(...)` mirrors
`unmodifiableConfiguration(...)` with the same defensive-copy +
`Collections.unmodifiableMap` pattern, plugging the `Entry.setValue()`
attack vector that pure `LinkedHashMap` subclassing would miss.

`contentHash()` uses one shared static — `FakeAgentExtension.sha256Hex(...)`
— which also serves as the oracle for the contract test
(`ConnectionPropertiesTest.ContentHashSemantics.hashMatchesKnownVector`).
Canonical form is documented on the API interface itself; both the test
fake and the production impl **must compute the hash bit-for-bit** so a
cache key computed in a test run equals the one the agent would compute
at runtime for the same payload. If the canonical form ever changes
(e.g., value serialisation beyond `String.valueOf`), update both sides
AND the public Javadoc in the same change.

### `@Value` visibility matrix — enforced by three pieces of machinery

| `@Value` site                          | Sees profile | Sees connection |
|----------------------------------------|--------------|-----------------|
| Plain-type field (`String`, `int`, …)  | yes          | no              |
| `Supplier<T>` field                    | yes          | yes             |
| Handler-method parameter (plain)       | yes          | yes             |
| Handler-method parameter `Supplier<T>` | yes          | yes             |

Enforced by:

1. **Profile `PropertySource` on the `Environment`** — only the profile
   source lives on the `Environment`. Plain-field `@Value` goes through
   Spring's default placeholder resolution, so it is profile-only by
   construction. Plain field against a connection-only key fails bean
   creation at the `PropertySourcesPlaceholderConfigurer` registered by
   `MvcConfig` (pinned by
   `PlainFieldValueVisibilityTest.plainFieldReferringToConnectionOnlyKeyFailsBeanCreation`).
2. **`ProfileAndConnectionAutowireCandidateResolver`** — set on the bean
   factory by `HarnessBeanRegistrar.postProcessBeanFactory`. Intercepts
   `@Value` targets whose type is `Supplier<T>` and returns a resolving
   `Supplier` reading from both sources via `PropertyResolution`. Plain
   `@Value` falls through to the superclass unchanged. Pinned by
   `SupplierValueControllerTest`.
3. **`ProfileAndConnectionValueArgumentResolver` + `ArgumentResolverRegistrar`**
   — the resolver is a `HandlerMethodArgumentResolver` for `@Value` on
   handler-method parameters (plain or `Supplier`-shaped). The registrar
   is a `BeanPostProcessor` that, after `RequestMappingHandlerAdapter`
   finishes `afterPropertiesSet`, **prepends** the resolver to the
   adapter's resolver list so it wins over Spring's built-in
   `ExpressionValueMethodArgumentResolver`. `WebMvcConfigurer#addArgumentResolvers`
   is NOT usable here — it appends customs after defaults. Pinned by
   `MethodParamValueControllerTest`.

### Collision rule: profile wins

At `PropertyResolution.resolve(...)` call site — when the same key is
present in both maps, the resolver logs an `ERROR` naming the profile
and shadowed key, returns the profile value, and leaves the connection
map intact (callers can still read the raw connection value verbatim).
Pinned by `ConnectionPropertiesTest.ProfileWinsOnCollision`. No upfront
filter — detection happens on each resolution call, so the log fires at
the actual moment of injection.

### `AgentToolsV1.objectMapper()` — vanilla `JsonMapper` in the harness

`FakeAgentExtension` implements `AgentExtensionV1.getTools()` by returning
an `AgentToolsV1` whose `objectMapper()` is a freshly-constructed
`JsonMapper.builder().build()` — vanilla defaults, no custom modules.
Production's `AgentExtensionV1Impl` returns the agent's shared
Spring-managed `ObjectMapper`, so there is a fidelity gap: if a customer
test relies on Jackson modules the agent registers (e.g., `JavaTimeModule`
for `Instant` fields), the harness will silently produce different results.

Deliberately not mirroring production — the harness is dependency-light
by design and does not run a `ComponentScan`. Customers who need module
parity register their configured `ObjectMapper` as a bean via
`.bean("objectMapper", mapper)` or construct one in the test and pass it
explicitly to `WebhookResponse.as(type, mapper)`.

If tool surface grows beyond `objectMapper()` (future candidates:
scheduler, metrics registry, HTTP client), extend both production and
`FakeAgentExtension.FakeTools` in the same PR.

### Both JUnit 5 lifecycle variants

`AgentExtensionHarness` implements all four of `BeforeAllCallback`,
`AfterAllCallback`, `BeforeEachCallback`, `AfterEachCallback`:

- `@RegisterExtension` on a `static` field (top-level class) → class-level
  callbacks → one Spring context per test class. Faster.
- `@RegisterExtension` on a non-static field — required inside `@Nested`
  classes, where static fields are not allowed — → instance-level
  callbacks → one context per test method. Slower, but necessary.

`start()` and `stop()` are idempotent so overlapping invocations are
harmless.

### YAML fixtures mirror `config.yml`

`.yaml(classpathResource)` reads a resource whose structure matches the
agent's production `config.yml` (`extensions.{profileName}:…`). Customers
write one YAML and use it in both production and tests. Inline
`.property(k, v)` chained after `.yaml()` wins over YAML.

The `controller` / `controllerClass` key is passed through to the
configuration view verbatim (so `getProfileConfiguration()` matches
production), but it does **not** auto-register the controller class —
keeping registration explicit via `.controller(...)` avoids
reflection-magic failures on class-not-found.

### Controller class fallback from YAML `controller` / `controllerClass`

If the test did not call `.controller(...)` explicitly, `start()` reads
the YAML `controller:` key (falling back to `controllerClass:`), loads
the class via `Class.forName(name, true, contextClassLoader)`, and
registers it. Removes the duplication of declaring the controller class
in both YAML and `.controller(X.class)` — one source of truth, same
source production uses. Resolution order:

1. `.controller(Object)` instance — wins over everything.
2. `.controller(Class)` explicit — wins over YAML.
3. YAML `controller` / `controllerClass` key.
4. Otherwise `IllegalStateException` naming the profile.

Error paths pinned by `BuilderValidationTest`.

### Controller method-reference resolution

`urlFor(ref)` / `request(ref)` take a `Serializable` SAM method reference,
decode the generated `writeReplace()` → `SerializedLambda`, resolve the
implementation class and method name, read Spring web annotations
(`@GetMapping`, `@PostMapping`, …), combine class-level `@RequestMapping`
path with the method-level route, and substitute every `{name}`
placeholder with the next positional entry from `pathVars` whose
parameter carries `@PathVariable`.

Lives in `ControllerMethodResolver` (package-private). Two overloads
cover arities 0 and 1 (`Ref0`, `Ref1`); multi-parameter methods still
work through `Ref1` because the resolver counts only `@PathVariable`
parameters when substituting.

Rejected trade-offs:
- **No proxy-based approach** (Spring HATEOAS style) — would require
  ByteBuddy or cglib in the compile classpath. Unacceptable weight.
- **No higher-arity overloads on the harness itself** — 0 and 1 land
  ~95 % of real controllers; fall back to `agent.urlFor("/path")` for
  the rest. `Ref2`..`Ref10` DO exist as nested interfaces on the class
  so that `DeployedAgentLauncher.RunningAgent.httpPost` / `requestFor`
  (which DO need the full arity ladder for `@RequestBody` +
  `@PathVariable` + `@RequestHeader` combos) can consume them.
- **Overloaded controller methods rejected explicitly**
  (`IllegalStateException "Overloaded method ..."`). Resolving overloads
  from a `SerializedLambda` requires parsing the implementation signature;
  keeping the resolver simple is worth the trade.
- **URL path variables are URL-encoded** via `URLEncoder.UTF_8`. Values
  with slashes or question marks are percent-encoded, matching
  production Spring routing.

### Parent-context inheritance via `.parentContext(ApplicationContext)`

Mirrors production exactly: `Server.createRestDispatcher` in `agent-core`
calls `wac.setParent(applicationContext)` so each extension's isolated
child context sees the agent's main context's beans. The harness exposes
the same mechanism — `.parentContext(ctx)` sets the given context as the
parent of the harness's `AnnotationConfigWebApplicationContext` before
`refresh()`.

Primary use case: the customer's test already has an `ApplicationContext`
(`@SpringBootTest`, `@ContextConfiguration`, or a hand-built one). Beans
in that context become autowire-visible to the extension controller
without having to re-register each one via `.bean(...)` /
`.configuration(...)`. Child-shadows-parent is the standard Spring
semantics.

Rejected trade-offs:
- **No auto-discovery of surrounding `SpringExtension` context** —
  would require reaching into JUnit 5 `ExtensionContext.getStore(...)`
  with Spring Test's internal namespace key. Brittle and opaque.
- **No component scan option** — parent-context mechanism covers it more
  cleanly without risking pickup of unwanted beans.
- **Parent-context lifecycle is the caller's problem** — the harness
  does not start/stop/refresh the parent.

### Controller registration: both `Class` and `Object`

`controller(Class)` → `AnnotatedGenericBeanDefinition` (same shape the
agent's own `EndpointBeanRegistrar` uses), so Spring handles
`@Autowired` / `@Value` / constructor injection production-identically.

`controller(Object)` registers a pre-built singleton under the same
`"controller"` bean name but skips autowiring. For customers using
Mockito `@InjectMocks` or any construction pattern that resolves
dependencies before the harness.

Mutually exclusive: calling both throws `IllegalStateException`. One
controller per harness instance.

## `FakeAgentWebhookV1` — fidelity invariant

The fake implements `AgentWebhookV1` with:

- **Call log** — `allCalls()` / `callsFor(url)` / `callsOfKind(kind)` /
  `lastCall()` — tests assert on observed behaviour, not on mocked
  method calls.
- **Scripted responses** — `whenCalled` / `whenCalledMatching` /
  `whenSent` / `whenWokenUp` → `StubBuilder` with `thenReturn` /
  `thenFail` / `thenFailAll` / `thenReturnSequence`.
- **Full `RetryPolicy` fidelity** — honours `maxAttempts`,
  `retryableStatusCode`, `retryableException`; throws
  `WebhookDeliveryException` on exhaustion. **Only deviation**: all
  delays are zero (tests must not sleep).
- **Last-wins stub resolution** — shared `@BeforeEach` default, narrower
  `@Test` overrides.

**Fidelity invariant.** Any observable behaviour change on
`AgentWebhookV1Impl` (production, `agent-core` in OPA repo) — new retry
trigger, different exhaustion semantics, response truncation off-by-one,
headers contract — must be mirrored in `FakeAgentWebhookV1`.
`WebhookApiProductionParityTest` in
`modules/agent-launcher/src/test/java/.../extension/` of the OPA repo
is the executable guarantee: one parametrised test runs each scenario
against both impls and asserts identical observables. Silent drift is a
CI failure, not a subtle production bug.

## `DeployedAgentLauncher` — load-bearing design decisions

### In-process launch, not fork+exec

Agent runs in the current JVM via `Class.forName(com.workato.agent.Main)`
+ reflective `Launcher.start(args)`. Pros: IDE breakpoints fire
everywhere (extension + agent); no port/PID/SIGTERM/stdout-pipe
coordination; clean teardown via reflective `Launcher.shutdown()`.

Cost: `Launcher` keeps global static state (singleton `Application`
context, netty event loops, scheduled executors). Second `start()` in
the same JVM fails or hangs. **One `@Test` method per JVM** — either
run `--tests "*.oneName"` individually or configure Gradle to fork a
JVM per test.

### Isolated `URLClassLoader` with the platform parent

```java
new URLClassLoader(composite, ClassLoader.getPlatformClassLoader());
```

- **Why not the system classloader as parent?** The test-runner
  classpath already has Spring, Jackson, SLF4J, JUnit. If any of those
  are also under the agent's `lib/`, parent-first delegation gives
  surrounding classes back to the agent → `ClassCastException` across
  loaders. Platform parent guarantees only JDK classes are shared.
- **Why add the extension's code source into the same loader?** So the
  controller `Class<?>` the agent sees and the one the test sees are
  literally the same `Class<?>` instance.

### Factory `create(profileName, path)` — `path` is the only way in

`path` must point at a deployed agent root: jars from `path/lib/` +
`path/lib_ext/`, activation certs and base `config.yml` from
`path/conf/`. Absent `path/lib/` → `IllegalStateException` at factory
time. **No local-build fallback, no env-var lookup** — `path` only.

### Absolute cert-path injection via `--key` / `--pem` / `--key-id` / `--workato-properties`

The agent's `AgentSSLContext.load` looks for `Paths.get("conf/cert.*")`
— relative to CWD. Production `run.sh` works around this by
`cd $WORKATO_AGENT_HOME`; the test JVM running `DeployedAgentLauncher`
has no such benefit. Without explicit absolute paths the agent silently
starts without client certs and never connects to the gateway.

`injectAbsoluteCertPaths(confPath, effectiveArgs)` reads each file name
from `path/conf/` and appends the matching flag. Explicit flags passed
through `argument(...)` take precedence (both space and `=` forms
recognised).

### Loose `workato.properties` override

By default `Config.init` reads `workato.properties` once from the jar
classpath (gateway target, trust-CA names, agent version). A loose
`path/conf/workato.properties` is **not** picked up automatically.

`injectAbsoluteCertPaths` also injects `--workato-properties <abs path>`
when the loose file is present → `Launcher.start` passes it to
`Config.overrideFromFile`, which overrides every key from the loose
file over the jar-bundled one. This is what lets a self-consistent dist
run against a different gateway environment without rebuilding its jars.

### Operational-default flags — `--log-cloud-off` + `--otel-tracing=false`

`injectOperationalDefaults` unconditionally appends these two flags
unless the user already passed them via `argument(...)`. They turn off
the agent's cloud log uplink and OTel trace export respectively — test
runs would otherwise push noise into production observability backends
and burn log quota.

The user-override check uses `containsOption`, which recognises both
space and `=` forms, so an explicit `--otel-tracing=true` sticks.

### Loose trust-store override — `--cert /abs/f1|/abs/f2`

`injectExternalTrustCerts` reads `gateway.ca.file` from the loose
`path/conf/workato.properties`, resolves each PEM as a sibling of
`cert.pem`, and appends `--cert`.

No loose `workato.properties` present → no-op, agent resolves trust
store from its own jars (correct behaviour for a self-consistent full
dist).

### `System.out` tee + stdout log scanning

`awaitGatewayConnected(Duration)` scans the captured stdout buffer for
the `"Connected to gateway"` INFO line the agent emits once the mTLS
WebSocket handshake with the Workato gateway succeeds. No programmatic
signal exists on the agent side.

The tee is installed BEFORE `Class.forName("com.workato.agent.Main")`
runs the agent's logback init, so the ConsoleAppender captures our teed
stream as its target. `stop()` restores the original `System.out`. Any
other test code writing to `System.out` while the agent is running is
also tee'd — harmless, but worth knowing.

### Mutually exclusive run modes

- **Full gateway mode** (default): agent connects outbound mTLS to the
  Workato gateway. Local HTTP NOT exposed; `RunningAgent.port()` throws.
- **Direct local HTTP mode**: `openLocalAccess(...)` injects
  `--connector-listen http://127.0.0.1:{port}`, which flips
  `AgentEnabled.isEnabled()` to false → every
  `@Conditional(AgentEnabled.class)` outbound-gateway bean is suppressed.

Mutual exclusivity is a property of the production agent's bean wiring,
not a harness limitation.

### HTTP convenience helpers: method-ref resolver on the surrounding TCCL

`RunningAgent.httpGet(MyController::op)` / `httpPost` reuse the same
`ControllerMethodResolver` the harness uses, but the resolver is called
with the **surrounding** TCCL (not the agent's) so Spring's annotation
classes compared via `instanceof` are the ones the resolver was compiled
against. See the comment in `ControllerMethodResolver.loadClass`.

**Arity ladder.** `httpGet` / `httpPost` / `urlFor` / `requestFor` each
have `Ref0`..`Ref10` overloads so a controller method with any realistic
parameter mix still binds to the method-reference literal. The resolver
never invokes the SAM — only the serialized lambda metadata matters —
but Java insists on a functional-interface target with matching arity
for the method-reference to compile. `pathVars` carries one value per
declared `@PathVariable` only; non-path parameters are skipped. >10
params → fall back to the string URL form through `send(HttpRequest)`.

**Builder escape hatch.** `requestFor(MyController::op)` returns an
`HttpRequest.Builder` with URL + HTTP method pre-filled from the
annotation, plus `Accept: application/json` and 10-second `timeout`.
Callers decorate (`.header(...)` / `.POST(publisher)` / `.timeout(...)`)
and finish with `.build()` + `agent.send(request)`. One builder closes
custom headers, non-JSON bodies, overridden timeouts, mTLS,
`Expect: 100-continue`, etc. without multiplying overloads.

### Trade-offs — known limitations

- **Not CI-runnable.** Every test needs a deployed+activated agent dist
  on disk (real cert.pem/cert.key for a real workspace, matching gateway
  environment). Per-developer-machine state. All
  `DeployedAgentLauncher`-driven tests must be `@Disabled` by default
  and run manually. Anything that boils down to Spring MVC wiring
  belongs in an `AgentExtensionHarness` test instead.
- **One test per JVM** — see "In-process launch" above.
- **JVM-wide `systemProperty(k, v)` mutations** observable to anything
  else in the same JVM. Launcher does NOT restore on `stop()` —
  intentional, since the agent may read system properties long after
  `start()` returned.
- **`System.out` tee** mutates process-global state. Restored on
  `stop()`, but concurrent tests writing to stdout would interleave.
- **No cross-platform CWD normalization.** Launcher does not `cd` into
  the dist (unlike `run.sh`); relies on absolute paths for everything
  it injects. Any agent code that still reads `conf/foo` relative to
  CWD is a bug in the agent, not a limitation to patch around here.

## `ConnectorRspecRunner` — invariants

- **`bundle` resolution mirrors the `rubyBundleInstall` task.**
  `$BUNDLE_BIN` → asdf shim (only if `~/.asdf/installs/ruby/3.4.x/` has
  a match) → plain `bundle` on PATH. The consuming module's
  `build.gradle` must still define an `rubyBundleInstall` Exec task
  using the same resolution — the runner forks `bundle exec rspec`, but
  gem installation still has to happen before the first fork. Wire via
  `test.dependsOn rubyBundleInstall`. If the two diverge (shim path
  renames, a new fallback step, …), update both in the same change.
- **Prefer the zero-arg overload** — `connectorSubdir` auto-detects
  from the caller's package last segment; `moduleMarker` from the
  ancestor dir owning a sibling `build.gradle`, walking up from the
  caller's `CodeSource` URL. Resolves the same whether launched from
  Gradle or an IDE. Explicit overloads only for callers in the default
  package, loaded from a dynamic classloader, or sitting in a jar
  outside a Gradle module — each failure mode throws
  `IllegalStateException` naming the overload to switch to.
- **`moduleMarker` is an IDE-CWD hint only.** Walk-up from CWD tries
  `<ancestor>/src/test/ruby/<connector>/` first, then
  `<ancestor>/<moduleMarker>/src/test/ruby/<connector>/`. Second branch
  handles "IntelliJ Run → working directory = workspace root" for a
  sub-module's test.
- **No per-example filter in Gradle.** Runner forks whole-suite
  invocation; no equivalent of the deleted `-Pspec=…` plumbing. Devs
  needing to narrow to one example drop into `src/test/ruby/<name>/`
  and run rspec by hand. Do not add a filter pre-emptively — that path
  collects feature requests before the terminal escape hatch becomes
  insufficient.

## Harness-wide trade-offs

- **No `@ComponentScan`.** Tests register exactly what they need via
  `.controller(...)` / `.bean(...)` / `.configuration(...)`. Prevents
  accidental leakage of unrelated beans; forces explicit setup.
- **No `@ControllerAdvice` auto-registration.** Same reason —
  `.configuration(...)` or `.bean(...)` to opt in.
- **`MockServletContext`, not real Jetty.** `@EnableWebMvc` asserts a
  non-null `ServletContext` at refresh time; `MockServletContext`
  satisfies that without starting a server. Jetty-specific behaviour
  (keep-alive, `AsyncContext`, chunked transfer-encoding boundaries) is
  the agent's responsibility, not the extension's.
- **Hamcrest / json-path NOT included.** `MockMvc`'s matcher-style
  assertions require them, neither in the agent's version catalog.
  Customers wanting matcher-style add Hamcrest / json-path to their own
  test deps; the harness's own test suite uses AssertJ on `MvcResult`
  to demonstrate the dependency-light pattern.
