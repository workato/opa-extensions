# Agent Extensions Test Harness — Customer Guide

> If you are reading this to **test an extension** for Workato On-Premise Agent
> (the agent), you are in the right place. For the production API your extension
> compiles against, see
> [`../workato-agent-extension-api/README.md`](../workato-agent-extension-api/README.md).
> For the agent maintainers, see `CLAUDE.md` in this directory.

## Contents

- [What is it?](#what-is-it) — three tools: `AgentExtensionHarness` (fast mock), `DeployedAgentLauncher` (real agent in-process), `ConnectorRspecRunner` (Ruby suites from JUnit)

**`AgentExtensionHarness` — mock harness for day-to-day testing**

- [Quick start](#quick-start) — add dependency, YAML fixture, write first test
    - [Method references instead of route strings](#method-references-instead-of-route-strings)
    - [Controllers that depend on other beans](#controllers-that-depend-on-other-beans)
    - [Reusing an existing Spring context — `.parentContext(...)`](#reusing-an-existing-spring-context--parentcontext)
    - [Non-JUnit test frameworks](#non-junit-test-frameworks)
- [URL layout](#url-layout) — `/ext/{profile}` prefix, `urlFor(path)`
- [Configuration access](#configuration-access)
    - [Via `@Value("${key}")`](#via-valuekey) — field vs. handler-param matrix, collision rule, idioms
    - [Via `AgentExtensionV1`](#via-agentextensionv1) — context + profile + connection views
    - [Setting up connection properties](#setting-up-connection-properties)
- [Testing webhook calls — `FakeAgentWebhookV1`](#testing-webhook-calls--fakeagentwebhookv1) — stubs, capture log, retry fidelity
    - [Stubbing responses](#stubbing-responses)
    - [Observing captured calls](#observing-captured-calls)
    - [Retry fidelity](#retry-fidelity)
    - [Response deserialization](#response-deserialization)
- [What the harness exposes](#what-the-harness-exposes) — full accessor table

**`DeployedAgentLauncher` — real agent in-process (manual-only)**

- [Running against the real agent — `DeployedAgentLauncher`](#running-against-the-real-agent--deployedagentlauncher)
    - [Prerequisites](#prerequisites)
    - [Two mutually exclusive run modes](#two-mutually-exclusive-run-modes)
    - [Which dist layout do I need?](#which-dist-layout-do-i-need)
    - [Example — direct local HTTP access](#example--direct-local-http-access-in-process-smoke-test)
    - [Example — full gateway mode](#example--full-gateway-mode-workato-visibility)
    - [Overriding `workato.properties` and the gateway trust-store](#overriding-workatoproperties-and-the-gateway-trust-store)
    - [Loading an extension profile from YAML](#loading-an-extension-profile-from-yaml)
    - [Tweaking foreign profiles](#tweaking-foreign-profiles-that-live-in-the-base-configyml)
    - [Bare boot](#bare-boot--launch-the-dists-configyml-verbatim)
    - [Keeping the dist path out of version control](#keeping-the-dist-path-out-of-version-control)
    - [Full configuration surface](#full-configuration-surface) — builder + `RunningAgent` accessors + static helpers
    - [Isolation between tests](#isolation-between-tests) — one method per JVM
    - [Debugging](#debugging)

**`ConnectorRspecRunner` — Ruby RSpec suites from a JUnit test**

- [Running a Workato connector's RSpec suite — `ConnectorRspecRunner`](#running-a-workato-connectors-rspec-suite--connectorrspecrunner)

**Reference**

- [Troubleshooting](#troubleshooting)

## What is it?

Three complementary test-time tools for agent extensions:

- **`AgentExtensionHarness`** (the subject of most of this guide) — a
  Spring-MVC + `MockMvc` harness that lets you **integration-test your
  controller without the agent installed**. Fast, no I/O, pins the Spring
  wiring and the `/ext/{profile-name}/*` routing contract. 95% of the time
  this is what you want. The entire "Quick start" and "Configuration access"
  sections below are about `AgentExtensionHarness`.
- **`DeployedAgentLauncher`** — launches the **real agent in-process** against a
  deployed distribution on disk. Use this when you need to verify behaviour
  that the mock harness cannot cover — classloader isolation from `lib_ext/`,
  real Jetty binding, or an end-to-end mTLS tunnel to the Workato cloud. See
  the dedicated section "Running against the real agent — `DeployedAgentLauncher`"
  below.
- **`ConnectorRspecRunner`** — forks `bundle exec rspec` from a JUnit test, so
  the Workato custom connector's Ruby suite that lives alongside your Java
  extension can be triggered from the same IDE test runner. Equivalent to the
  per-connector `:<name>Rspec` Gradle tasks. See "Running a Workato
  connector's RSpec suite — `ConnectorRspecRunner`" below.

### What `AgentExtensionHarness` covers without starting the agent

- `@Autowired AgentExtensionV1` into your controller
- `@Value("${key}")` injection with the same direct-lookup semantics as the agent
  (dots in keys are literal, not nesting separators), resolving against both
  the profile section and the current connection payload
- Request routing to `/ext/{profile-name}/*`
- `@PathVariable`, `@RequestBody`, Spring MVC content negotiation
- Service beans and `@ControllerAdvice` your controller depends on (register
  them with `.bean(...)` / `.configuration(...)` — nothing is auto-scanned)
- Unmodifiable-view contract of `AgentExtensionContextV1.getProfileConfiguration()`
- `AgentExtensionContextV1.getConnectionProperties()` — map + SHA-256
  `contentHash()`; a dedicated `.connection(...)` / `.connectionYaml(...)`
  builder surface sets what the controller sees, and the profile-wins
  collision rule (with `ERROR`-level log on collision) is honoured identically
  to production

Out of scope for the harness: Jetty-specific HTTP behaviour (buffering,
chunking, timeouts), the agent process lifecycle, classloader isolation —
these are the cases `DeployedAgentLauncher` exists for.

## Quick start

### 1. Add the harness as a test dependency

```gradle
dependencies {
    compileOnly("com.workato.agent:workato-agent-extension-api:<version>")       // production API
    testImplementation("com.workato.agent:workato-agent-extension-test:<version>") // this module
}
```

The harness transitively pulls in Spring Web MVC, Spring Test, Jackson,
JUnit 5, and the servlet API — the full MockMvc toolchain.

### 2. Declare the extension in a YAML fixture

Place the fixture under `src/test/resources/extensions/` — same shape as the agent's
production `config.yml`:

```yaml
# src/test/resources/extensions/my-profile.yml
extensions:
  my-profile:
    controller: com.example.MyController
    api.endpoint: https://internal.example.com
    api.timeout-ms: 5000
```

The harness pulls everything under `extensions.my-profile.*` into the
extension's property view — identical to how the agent parses `config.yml` at
startup. The `controller:` key (or the alias `controllerClass:`) is also
honoured — if you do not call `.controller(...)` explicitly, the harness loads
the class named in YAML and registers it, matching the agent's own
config-parsing behaviour. Call `.controller(X.class)` only when you
want to override the YAML (e.g., a test-only subclass) or when the controller
needs a non-default constructor — see "Controllers that depend on other beans"
below.

### 3. Write the test

```java
import com.workato.agent.extension.test.AgentExtensionHarness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

class MyControllerTest {

    @RegisterExtension
    static AgentExtensionHarness agent = AgentExtensionHarness.extension("my-profile")
            .yaml("extensions/my-profile.yml");       // controller class is in the YAML

    @Test
    void endpointAnswers() throws Exception {
        var result = agent.mockMvc()
                .perform(agent.request(MyController::op))
                .andReturn();

        assertEquals(200, result.getResponse().getStatus());
        assertEquals("expected body", result.getResponse().getContentAsString());
    }
}
```

### Method references instead of route strings

`agent.request(Controller::method)` reads the method's `@GetMapping`,
`@PostMapping` (etc.) at runtime and builds the full MockMvc request —
HTTP method and URL (`/ext/{profile}/...`) in one go. No need to repeat
the path string already declared on the controller.

For methods with `@PathVariable`, pass the values positionally:

```java
// controller: @GetMapping("/items/{id}") Item get(@PathVariable String id, ...)
agent.mockMvc().perform(agent.request(MyController::get, 42));
// → GET /ext/my-profile/items/42
```

Non-path parameters (`@RequestBody`, `@RequestParam`, headers) are skipped
by the resolver — supply only path-variable values via `pathVars`. Body /
headers go through the returned builder in the usual way:

```java
agent.mockMvc().perform(agent.request(MyController::submit)
        .contentType(MediaType.APPLICATION_JSON)
        .content("""{"x":1}"""));
```

**Limits of the method-reference form.** Falls back to `agent.urlFor("/op")` /
`get(agent.urlFor("/op"))` in these cases:

- The controller has two methods with the same name — overloaded methods throw
  `IllegalStateException` because the `SerializedLambda` does not disambiguate
  the signature.
- The method takes two or more arguments total — only `Ref0` (zero args) and
  `Ref1` (one arg) overloads exist. Methods with multiple parameters compile
  only against `Ref1` and need a single-arg form; otherwise use the string form.
- The route has `@PathVariable` parameters without explicit `value=` / `name=`
  — then the harness falls back to the reflective parameter name, which
  requires the controller to be compiled with the `-parameters` javac flag.
  Without `-parameters` the parameter arrives as `arg0` and substitution
  silently no-ops. Prefer `@PathVariable("id")` to avoid depending on compile
  flags.

Path-variable values are URL-encoded (`URLEncoder.UTF_8`) before substitution,
so values containing `/` or `?` are percent-encoded.

The `@RegisterExtension static` field integrates with JUnit 5 — the harness
starts before the test class and stops after. If you use `@Nested` classes
(where static fields are not allowed), use a non-static field instead; the
harness detects that and starts/stops per test.

**Inline properties.** Prefer YAML — one source of truth for production and
tests. If you need to override a single value for a specific test or set
something not worth putting in the fixture, use `.property(k, v)`; inline
properties take precedence over YAML regardless of call order.

### Controllers that depend on other beans

If your controller autowires services, provide them with `.bean(name, instance)`
or `.configuration(Config.class)`:

```java

@RegisterExtension
static AgentExtensionHarness agent = AgentExtensionHarness.extension("my-profile")
        .controller(MyController.class)
        .bean("httpClient", stubHttpClient)             // singleton bean
        .configuration(MyTestConfig.class)              // @Bean methods
        .property("api.endpoint", "https://x");
```

`controller(Class)` lets Spring instantiate the controller and autowire its
dependencies (constructor-injection, field-`@Autowired`, and `@Value` all
work). If you prefer to assemble the controller yourself — e.g., Mockito
`@InjectMocks` or a constructor you want to call directly — pass the instance
instead:

```java
MyController ctrl = new MyController(mockHttpClient);
ctrl.someField = ...;
AgentExtensionHarness.extension("my-profile").controller(ctrl);
```

In that case Spring does *not* autowire the instance — only the
`"agentExtension"` bean is still exposed via the harness context so you can
assert against it or set it manually.

### Reusing an existing Spring context — `.parentContext(...)`

If your test already builds an `ApplicationContext` (via `@SpringBootTest`,
`@ContextConfiguration`, or by hand), you can hand it to the harness as the
parent of its per-endpoint context. Every bean in the parent — `@Component`s,
`@Service`s, test stubs — becomes autowire-visible to your controller,
with no need to re-register anything through `.bean(...)` /
`.configuration(...)`.

```java

@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = CustomerBeansConfig.class)
class MyControllerTest {

    @Autowired
    ApplicationContext parent;

    AgentExtensionHarness agent;

    @BeforeEach
    void setup() {
        agent = AgentExtensionHarness.extension("my-profile")
                .controller(MyController.class)
                .parentContext(parent)              // ← inherit every bean
                .yaml("extensions/my-profile.yml")
                .start();
    }

    @AfterEach
    void tearDown() {
        agent.stop();
    }
}
```

**Precedence.** Child beans (your controller, `"agentExtension"`, and
anything added via `.bean(...)` / `.configuration(...)`) shadow same-named
parent beans. Standard Spring child-context semantics.

### Non-JUnit test frameworks

Call `start()` / `stop()` explicitly from whatever lifecycle hook your
framework provides (TestNG `@BeforeClass`, Spock `setupSpec`, etc.):

```java
static AgentExtensionHarness agent;

@BeforeAll
static void setup() {
    agent = AgentExtensionHarness.extension("my-profile")
            .controller(MyController.class)
            .property("api.endpoint", "https://x")
            .start();
}

@AfterAll
static void tearDown() {
    agent.stop();
}
```

## URL layout

The harness mounts your controller as the agent does — behind the servlet mapping
`/ext/{profile-name}/*`. Build request URLs with `agent.urlFor(path)`, which
prepends the production prefix:

| Controller annotation        | `agent.urlFor("/op")`      | What Spring MVC matches |
|------------------------------|----------------------------|-------------------------|
| `@RequestMapping("/op")`     | `/ext/my-profile/op`       | `/op`                   |
| `@GetMapping("/items/{id}")` | `/ext/my-profile/items/42` | `/items/{id}`           |

The full request URI matches the shape production sees, so bugs around
absolute URLs the controller emits (e.g., `Location` headers that forget the
`/ext/{name}` prefix) are catchable.

## Configuration access

### Via `@Value("${key}")`

The harness enforces the same `@Value` matrix the production agent does.
Visibility depends on where the `@Value` sits — each injection site has one
row below.

#### `@Value` on a field

| Form                           | Sees profile (`.property` / `.yaml`) | Sees connection (`.connection` / `.connectionYaml`) | When it resolves           | What you get                                                                                                                   |
|--------------------------------|--------------------------------------|-----------------------------------------------------|----------------------------|--------------------------------------------------------------------------------------------------------------------------------|
| `@Value("${k}") String s`      | yes                                  | **no**                                              | once, at bean creation     | the resolved value, converted to the target type; bean creation fails if the key is connection-only or missing with no default |
| `@Value("${k:default}") int n` | yes                                  | **no**                                              | once, at bean creation     | the resolved value or the default, converted to the target type                                                                |
| `@Value("${k}") Supplier<T> s` | yes                                  | yes                                                 | lazily, on every `s.get()` | a `Supplier<T>` whose `get()` returns the currently-resolved value                                                             |

Pinned by `PlainFieldValueVisibilityTest` (both the positive-profile and
negative-connection paths) and `SupplierValueControllerTest` (Supplier field).

#### `@Value` on a handler-method parameter

| Form                           | Sees profile | Sees connection | When it resolves           | What you get                                                                  |
|--------------------------------|--------------|-----------------|----------------------------|-------------------------------------------------------------------------------|
| `@Value("${k}") String s`      | yes          | yes             | on every HTTP request      | the resolved value for this call, converted to the parameter type             |
| `@Value("${k:default}") int n` | yes          | yes             | on every HTTP request      | the resolved value or the default, converted to the parameter type            |
| `@Value("${k}") Supplier<T> s` | yes          | yes             | lazily, on every `s.get()` | a `Supplier<T>` (handy if `get()` is called several times inside the handler) |

Pinned by `MethodParamValueControllerTest` (plain) and
`SupplierValueControllerTest` (Supplier). Mix freely with `@RequestBody`,
`@PathVariable`, `@RequestParam` in one signature.

#### Collision rule

If the same key is registered on both sides, every `@Value` resolution that
reaches both sources returns the **profile** value and the harness logs an
`ERROR`-level entry naming the shadowed connection key. The connection map
still reports the connection value verbatim — only `@Value` resolution prefers
the profile. Pinned by
`ConnectionPropertiesTest.ProfileWinsOnCollision`.

#### Idioms

```java
// Admin-config, stable for the whole bean lifetime — plain field, profile source.
@Value("${api.endpoint}")
private String endpoint;

// Credential that can change between requests — Supplier field, both sources.
@Value("${api.token}")
private Supplier<String> apiTokenSupplier;

@PostMapping("/op")
public Response handle(
        @RequestBody Request body,
        @Value("${api.endpoint}") String endpoint,                // profile, eager
        @Value("${api.token}") String token,                      // connection, eager
        @Value("${api.secret}") Supplier<String> secret,          // connection, lazy
        @Value("${api.timeout-ms:3000}") int timeoutMs) {         // profile with default
    // ...
}
```

Dots in keys are literal, not nesting separators — exactly like production
`EndpointPropertySource`. A key `mail.pop3.username` is looked up as that
literal string.

### Via `AgentExtensionV1`

```java

@Autowired
AgentExtensionV1 agent;

Map<String, Object> cfg = agent.getContext().getProfileConfiguration();
Map<String, Object> conn = agent.getContext().getConnectionProperties();
String connFingerprint = agent.getContext().getConnectionProperties().contentHash();
String name = agent.getContext().getProfileName();
```

`getProfileConfiguration()` returns the same unmodifiable view the production
implementation returns: `put`/`remove`/`clear`/`putAll` throw
`UnsupportedOperationException`. If your controller accidentally mutates the
configuration, the test fails here rather than silently drifting from
production behaviour.

`getConnectionProperties()` carries the connection payload the harness was
seeded with via `.connection(...)` / `.connectionYaml(...)`. Same unmodifiable
guarantees as the profile view. The extra `contentHash()` accessor is a
stable SHA-256 hex fingerprint of the content — use it as a cache key for
state derived from the current connection payload, and test harness output
is bit-identical to what the agent would compute in production for the same
payload.

### Setting up connection properties

```java
AgentExtensionHarness agent = AgentExtensionHarness.extension("my-profile")
        .controller(MyController.class)
        // Profile side (also feeds @Value):
        .property("api.endpoint", "https://x")
        // Connection side (also feeds @Value):
        .connection("api.token", "secret-abc")
        .connection("base-url", "https://tenant.example.com");
```

For larger payloads use `.connection(Map)` or declare them in a YAML fixture:

```yaml
extensions:
  my-profile:
    controller: com.example.MyController
    api.endpoint: https://x
connections:
  my-profile:
    api.token: abc-123
    base-url: https://tenant.example.com
```

```java
AgentExtensionHarness.extension("my-profile")
        .yaml("extensions/my-profile.yml")            // profile section
        .connectionYaml("extensions/my-profile.yml"); // connection section (same file, different top-level key)
```

The harness also exposes `agent.connectionProperties()` as a shortcut for
`agent.getContext().getConnectionProperties()` — useful in asserts that read
back the configured hash or specific entries.

## Testing webhook calls — `FakeAgentWebhookV1`

If your extension calls `agent.webhook().send(...)` or `.wakeup(...)`, the harness ships a
`FakeAgentWebhookV1` that captures every attempt and lets you stub responses. Access it with
`harness.webhook()` — no cast needed.

**Default-constructed, or pre-built.** By default the harness creates its own
`FakeAgentWebhookV1` at `start()` time. If you need to pre-configure one
yourself (shared across multiple harness instances, seeded with stubs before
any test runs, driven from a non-JUnit framework hook), pass it into the
builder via `.webhook(FakeAgentWebhookV1 webhook)` — the harness will adopt
your instance instead of creating a new one.

> **Nested-type imports.** The examples below use `CallKind` and `SentCall` (both nested on
> `FakeAgentWebhookV1`) and `RetryPolicy` / `WebhookResponse` / `WebhookDeliveryException`
> (nested on `AgentWebhookV1`). Import them as e.g.
> `import com.workato.agent.extension.test.FakeAgentWebhookV1.CallKind;` or qualify them
> inline — IDE auto-import handles both.

```java

@RegisterExtension
static AgentExtensionHarness agent = AgentExtensionHarness.extension("my-profile")
        .controller(MyController.class);

@BeforeEach
void resetWebhookState() {
    // Class-level harness → same fake across tests; reset log + stubs before each case.
    agent.webhook().reset();
}

@Test
void controllerDeliversExpectedPayload() throws Exception {
    agent.webhook()
            .whenSent("https://recipe/webhook")
            .thenReturn(200, "{\"ack\":true}");

    agent.mockMvc().perform(agent.request(MyController::fire)
            .contentType(APPLICATION_JSON).content("{\"x\":1}"));

    var call = agent.webhook().lastCall();
    assertEquals(Map.of("x", 1), call.body());
    assertEquals(CallKind.SEND, call.kind());
}
```

### Stubbing responses

| Matcher                         | Matches…                                 |
|---------------------------------|------------------------------------------|
| `whenCalled(url)`               | Any `send` or `wakeup` to the exact URL  |
| `whenCalledMatching(predicate)` | Any kind, URL filtered by your predicate |
| `whenSent(url)`                 | Only `send` to the exact URL             |
| `whenWokenUp(url)`              | Only `wakeup` to the exact URL           |

Each matcher returns a builder with:

| Builder method                   | Behaviour                                                      |
|----------------------------------|----------------------------------------------------------------|
| `.thenReturn(status, body)`      | Same response on every attempt                                 |
| `.thenReturn(WebhookResponse)`   | Same `WebhookResponse` instance on every attempt               |
| `.thenFail(IOException cause)`   | Fail every attempt with the given exception                    |
| `.thenFailAll()`                 | Shorthand for a generic IO failure                             |
| `.thenReturnSequence(r1, r2, …)` | Nth attempt → `rn`; reuses the last entry if attempts > length |

Multiple matching stubs resolve **last-wins** — a broad `@BeforeEach` default plus a narrower
per-test override is the typical pattern.

### Observing captured calls

```java
List<SentCall> all = agent.webhook().allCalls();
List<SentCall> toUrl = agent.webhook().callsFor("https://recipe/webhook");
List<SentCall> wakeups = agent.webhook().callsOfKind(CallKind.WAKEUP);
SentCall last = agent.webhook().lastCall();   // throws if empty
```

`SentCall` records one HTTP attempt, so a `send` that retried 3 times produces 3 `SentCall`s
with the same `url`/`body`/`headers`/`policy` and increasing `attemptNumber`. Exactly one of
`response()` / `exception()` is non-null per attempt.

### Retry fidelity

The fake honours the full `RetryPolicy` — attempt count, retryable-status predicate, retryable-
exception predicate, exhaustion → `WebhookDeliveryException`. The one deliberate deviation from
production is that **all delays are zero** (unit tests must not sleep). The retry count and
order are preserved exactly as production produces them.

Tune the policy per-test by passing a `RetryPolicy` to the overload:

```java
agent.webhook().setDefaultRetryPolicy(RetryPolicy.DEFAULTS.withAttempts(3));
// or override per-call via send(url, body, policy)
```

### Response deserialization

`WebhookResponse.as(Class<T>, ObjectMapper)` takes the mapper from the caller — the API module
does not instantiate Jackson itself. On both fake and production, pass the agent's shared
mapper via `agent.getTools().objectMapper()`:

```java
Ack ack = agent.webhook().lastCall().response()
        .as(Ack.class, agent.getTools().objectMapper());
```

The harness's `FakeAgentExtension` supplies a vanilla `JsonMapper.builder().build()` through
`getTools()` — sufficient for most tests. If your production code configures the agent's
mapper with modules (`JavaTimeModule`, custom deserialisers) and you want tests to see the
same behaviour, inject your own `ObjectMapper` into the fake path explicitly (register the
mapper as a bean via `.bean(...)` and have the controller autowire it instead of going
through `agent.getTools()`).

Throws `WebhookResponseException` on `null` type / mapper / body, invalid JSON, or type
mismatch. For generic types (`List<Foo>`, `Map<String, Bar>`), call `.body()` and invoke
`ObjectMapper#readValue` with a `TypeReference` directly.

## What the harness exposes

| Method                                  | What it returns                                                                                                                                |
|-----------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------|
| `mockMvc()`                             | Spring's `MockMvc` for issuing requests                                                                                                        |
| `agentExtension()`                      | The `AgentExtensionV1` the controller sees — handy for direct assertions                                                                       |
| `webhook()`                             | The `FakeAgentWebhookV1` the controller sees through `agent.webhook()` — stub responses, assert against the captured call log                  |
| `connectionProperties()`                | Shortcut for `agentExtension().getContext().getConnectionProperties()` — the unmodifiable connection view (map + `contentHash()`)              |
| `webApplicationContext()`               | The underlying `AnnotationConfigWebApplicationContext` for advanced wiring                                                                     |
| `profileName()`                         | The configured profile name                                                                                                                    |
| `urlFor(path)`                          | The full request path including the `/ext/{profile}` prefix                                                                                    |
| `urlFor(Controller::method)`            | The full request path, resolved from the method's `@GetMapping` / `@PostMapping` / … (zero-arg controller methods)                             |
| `urlFor(Controller::method, pathVars)`  | Same, with `@PathVariable` placeholders substituted positionally (one-arg controller methods; see "Limits of the method-reference form" above) |
| `request(Controller::method)`           | A `MockHttpServletRequestBuilder` with HTTP method inferred from annotations; further `.contentType(...)` / `.content(...)` chained as usual   |
| `request(Controller::method, pathVars)` | Same, with path variables substituted                                                                                                          |

## Running against the real agent — `DeployedAgentLauncher`

> ⚠ **Not for CI — manual / repro use only.** Every `DeployedAgentLauncher`
> test needs a deployed and activated agent dist on disk (cert.pem /
> cert.key signed by Workato for a real workspace, matching gateway
> environment). That is per-machine state, not a reproducible CI artifact —
> keep these tests `@Disabled` by default and run individual methods manually
> from the IDE when verifying end-to-end behaviour or reproducing a
> mysterious issue that only shows up inside a real agent process. For
> anything your Spring MVC wiring can cover, use `AgentExtensionHarness`
> instead — it's fast, hermetic, and CI-safe.

`AgentExtensionHarness` is the right tool for 95% of extension tests — it is
fast, has no I/O, and pins the Spring MVC wiring that governs how your
controller behaves at runtime. `DeployedAgentLauncher` is a complementary tool for the
remaining 5%: cases where you need to verify behaviour that only the real
agent process exercises.

Pick `DeployedAgentLauncher` when you need to:

- Confirm the agent accepts your extension end-to-end — classloader isolation
  from `lib_ext/`, config parsing, dispatcher mounting, Jetty binding.
- See the extension answer **through the real Workato gateway tunnel** (full
  gateway mode).
- Debug your extension in-process while the full agent is running (IDE
  breakpoints fire anywhere in the chain — your controller, Spring
  dispatcher, the agent's internals).
- Reproduce a bug that only surfaces inside the real agent process (TLS
  edge cases, classloader interactions with `lib_ext/`, startup-order
  dependencies) that `AgentExtensionHarness` cannot reach.

Skip it when you can — `AgentExtensionHarness` tests run in milliseconds, this
one takes seconds, depends on an on-disk agent distribution, and cannot run
in CI.

### Prerequisites

- A deployed agent distribution at a known filesystem path. The distribution
  must be **activated** regardless of run mode — `conf/cert.pem` +
  `conf/cert.key` must be present and signed by Workato for your workspace.
  The agent initialises its SSL context eagerly at startup, so without the
  cert pair you get `"Agent SSL context is incomplete"` even in the
  direct-local-HTTP mode where you never actually talk to the gateway.
- Your controller classes available on the test JVM classpath (the launcher
  reads their on-disk code source via `Class#getProtectionDomain` and feeds
  the URL to the agent's isolated classloader).
- One `@Test` method per JVM invocation — see **Isolation between tests**
  below. Running the whole class in a single JVM will fail the second test.

### Two mutually exclusive run modes

The agent decides which beans to initialise based on the presence of
`--connector-listen`. These modes cannot both be active in the same process:

| Mode                          | How to activate                                    | Local HTTP available?                   | Workato sees agent?                           |
|-------------------------------|----------------------------------------------------|-----------------------------------------|-----------------------------------------------|
| **Full gateway** (production) | do not call `openLocalAccess(...)`                 | no — `RunningAgent.port()` throws       | yes — outbound mTLS WebSocket to the gateway  |
| **Direct local HTTP access**  | call `openLocalAccess()` or `openLocalAccess(int)` | yes — `RunningAgent.httpGet / httpPost` | no — `AgentEnabled` suppresses outbound beans |

`openLocalAccess(...)` opens direct HTTP access to the agent from the test
JVM — convenient for in-process smoke tests. The trade-off is explicit: it
injects `--connector-listen`, which makes `@Conditional(AgentEnabled.class)`
on every outbound-gateway bean evaluate to false, so the agent **will not
connect to the Workato cloud gateway** (Workato will not see it as online).
Pick one of the two modes based on what you are verifying.

### Which dist layout do I need?

The `path` you hand to `create(profile, path)` must point at a deployed
agent dist (a directory with `lib/` + `conf/`). Match your situation to one
of the two shapes:

| Your situation                                                                                                                                       | `path` points at                                              | Which jars run?                                                |
|------------------------------------------------------------------------------------------------------------------------------------------------------|---------------------------------------------------------------|----------------------------------------------------------------|
| **You received a dist** (download, tarball, Docker image contents) with its own `lib/` + `conf/`, and you want to verify your extension on it as-is. | the dist root                                                 | the dist's own jars                                            |
| **You received a dist** but want to retarget it at a different gateway environment (preview vs prod, dev-env, …) without rebuilding its jars.        | the dist root; drop a loose `workato.properties` into `conf/` | the dist's own jars (plus loose overrides for gateway / trust) |

Shape of each on-disk layout:

```
# Shape A — full dist (deployed agent)
/opt/workato-agent/
    lib/
        agent-launcher-*.jar
        agent-core-*.jar
        …
    conf/
        cert.key, cert.pem                 # REQUIRED (activation)
        config.yml

# Shape B — full dist with loose overrides (point an existing dist at a different gateway)
/opt/workato-agent/
    lib/
        …
    conf/
        cert.key, cert.pem                 # REQUIRED (activation)
        config.yml
        workato.properties                 # loose override — wins over the jar-bundled copy
        root_ca_*.pem                      # PEMs named in workato.properties
```

For both shapes, if `conf/workato.properties` is present the launcher
auto-injects `--workato-properties <abs path>` + `--cert /abs/*.pem|…`; see
**Overriding `workato.properties` and the gateway trust-store** below. If
`path/lib/` is missing, `create(...)` fails fast with `IllegalStateException`.

### Example — direct local HTTP access (in-process smoke test)

```java
import com.workato.agent.extension.test.DeployedAgentLauncher;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.net.http.HttpResponse;

class MyControllerIntegrationTest {

    private static final Path DIST = Paths.get("/opt/workato-agent");

    @Test
    void echoAnswersOverLocalHttp() throws Exception {
        try (DeployedAgentLauncher.RunningAgent agent = DeployedAgentLauncher.create("my-profile", DIST)
                .controllerClass(MyController.class)
                .property("greeting", "hello")
                .openLocalAccess()                   // open direct local HTTP; disables gateway connection
                .start()) {

            HttpResponse<String> res = agent.httpGet(MyController::echo);

            assertEquals(200, res.statusCode());
        }
    }
}
```

The runner picks a free TCP port, injects `--connector-listen
http://127.0.0.1:{port}` into the launcher args, and exposes the port via
`RunningAgent.port()` — which throws `IllegalStateException` whenever
`openLocalAccess(...)` was not called. `httpGet` / `httpPost` take a controller
method reference and build the URL — host, port, `/ext/{profile}/`,
controller class-level `@RequestMapping`, method-level `@GetMapping` /
`@PostMapping` — from what is already declared on the controller.

### Example — full gateway mode (Workato visibility)

```java
import java.time.Duration;

@Test
void workatoSeesTheAgentAsOnline() throws Exception {
    try (DeployedAgentLauncher.RunningAgent agent = DeployedAgentLauncher.create("my-profile", DIST)
            .controllerClass(MyController.class)
            .property("greeting", "hello")
            // No .openLocalAccess(...) — stay in full gateway mode.
            .start()) {

        String connectLine = agent.awaitGatewayConnected(Duration.ofSeconds(60));

        assertThat(connectLine).contains("Connected to gateway at");
        // At this point the agent appears online in the Workato cloud UI;
        // real recipes can trigger your controller through the gateway tunnel.
    }
}
```

`awaitGatewayConnected` tees `System.out` at `start()` time and scans the
captured buffer for the `"Connected to gateway"` INFO line the agent emits
once the mTLS handshake with the Workato gateway completes. Times out if
the handshake does not complete (bad cert, blocked egress, offline
gateway).

### Overriding `workato.properties` and the gateway trust-store

By default the agent reads `workato.properties` once at startup from the
jar classpath, giving it the environment target (`agent.default.gateway`),
the embedded trust-CA names (`gateway.ca.file`), the version
(`agent.version`), and friends. A loose `path/conf/workato.properties` is
**not** read automatically by `Config.init`, so without help it is silently
ignored.

The launcher closes that gap in two layered ways whenever a loose
`path/conf/workato.properties` is present:

1. It appends `--workato-properties <abs path>` to the launcher args.
   `Launcher.start` feeds that path into `Config.overrideFromFile`, so every
   key in the loose file overrides the jar-embedded one — including
   `agent.version`, `agent.default.gateway`, and so on.
2. It resolves each PEM listed in `gateway.ca.file` as a sibling of
   `cert.pem` inside `path/conf/`, and appends
   `--cert /abs/path1.pem|/abs/path2.pem`. These files are the caller's own
   on-disk PEMs — not touched on `stop()`.

The agent trusts a specific set of Workato gateway CA certificates
(`root_ca_prod.pem`, `root_ca_preview.pem`, …) that are **bundled as
resources inside the agent jars**, not placed under `conf/`. The resource
names are listed in `workato.properties` under `gateway.ca.file` and differ
between environments:

```properties
# A prod agent build (sg3.workato.com, sg4.workato.com)
agent.default.gateway=sg3.workato.com|sg4.workato.com
gateway.ca.file=root_ca_prod.pem|root_ca-v20240503-10y-prod.pem
# A preview agent build (sg3.preview.workato.com, sg4.preview.workato.com)
agent.default.gateway=sg3.preview.workato.com|sg4.preview.workato.com
gateway.ca.file=root_ca_preview.pem|root_ca-v20240530-10y-preview.pem
```

The jar-bundled trust-store is the wrong one when you want to **point a
self-consistent dist at a different gateway environment** (preview, dev-env,
…) without rebuilding its jars. Dropping `workato.properties` +
`root_ca_*.pem` files into `conf/` is enough — TLS handshakes against the
redirected gateway stop failing with `"unable to find valid certification
path to requested target"`.

#### Where do the loose `workato.properties` and `root_ca_*.pem` files come from?

Both files are not something you have to author by hand. They already exist
— just not in the dist you happen to be running:

- **Inside any agent dist that natively targets the environment you want.**
  Each OPA agent dist bundles its own `workato.properties` and
  `root_ca_*.pem` set as **classpath resources at the root of its jars**
  (that is the "jar-bundled default" referenced above). Download the dist
  that corresponds to the target environment (preview, dev, prod, a custom
  datacenter) once, extract the two kinds of files out of its jars, and
  drop them into the `conf/` of the dist you actually want to run. The
  extracted files travel with the host — no need to keep the second dist
  around.
- **From an already-configured `conf/` on a teammate's machine.** If
  someone on the team has already set up a `conf/workato.properties` +
  `conf/root_ca_*.pem` bundle targeting the same environment, copying that
  directory is equivalent to extracting from a fresh dist and much
  cheaper.

Both files live at the **root of the classpath inside
`agent-launcher-*.jar`** (not under a package, and not in the other agent
jars). Extract `workato.properties` and every PEM listed in its
`gateway.ca.file` (pipe-separated) from the source dist's launcher jar,
and drop them side-by-side into the target dist's `conf/`.

The file has four load-bearing keys — the environment, its two gateway
load-balancer hostnames, and the PEM resources that sign them:

```properties
# agent-launcher-<version>.jar!/workato.properties — sample from a preview build
agent.version=34.1
agent.default.gateway=sg3.preview.workato.com|sg4.preview.workato.com
gateway.ca.file=root_ca_preview.pem|root_ca-v20240530-10y-preview.pem
```

`agent.version` reflects whichever OPA release the source dist ships;
`34.1` is just the version this sample happened to be taken from.

The activation certs (`cert.key`, `cert.pem`) are orthogonal: they are
produced by activating the target dist against your Workato workspace
per Workato's on-prem agent
[install instructions](https://docs.workato.com/on-prem/agents.html)
(platform-specific — see the per-platform
[`add-agent/*` pages](https://docs.workato.com/on-prem/groups/add-agent/linux-rpm.html)).
Same procedure as for any other install — nothing extension-specific. The
source dist's activation certs are **not** reused — they are
workspace-bound. Only `workato.properties` + `root_ca_*.pem` are
environment-bound and portable across dists.

Expected layout for the loose-conf override:

```
path/                                  # the Path passed to create(...)
    conf/
        cert.key
        cert.pem
        config.yml                     # optional
        workato.properties             # gateway.ca.file=root_ca_preview.pem|…
        root_ca_preview.pem            # names match workato.properties
        root_ca-v2024…-preview.pem
```

If no loose `workato.properties` is present, the launcher does nothing —
the agent's own classloader picks up the trust-store from its own jars.
That is the correct behaviour for a self-consistent full dist (Shape A).

Pass `--cert /abs/path.pem` (or `--cert=/abs/path.pem`) through
`argument(...)` to opt out of the auto-injection and use your own trust
bundle instead.

### Loading an extension profile from YAML

Use `.yaml(classpathResource)` to load the baseline from the same YAML shape
production uses — the runner reads the `extensions.{profileName}` section
and merges it into the profile body:

```yaml
# src/test/resources/extensions/my-profile.yml
extensions:
  my-profile:
    controllerClass: com.example.MyController
    greeting: baseline-greeting
    api.endpoint: https://x
```

```java
DeployedAgentLauncher.create("my-profile", DIST)
        .yaml("extensions/my-profile.yml")              // baseline from YAML
        .property("greeting", "overridden-for-test")    // single-key override
        .openLocalAccess()
        .start();
```

All four profile-populating methods merge rather than replace: `yaml(...)`,
`property(k, v)`, `properties(Map)`, `controllerClass(Class)` can be called in
any order, and later calls win on overlapping keys.

### Tweaking foreign profiles that live in the base `config.yml`

The runner's primary profile is the one passed to `create(name, dist)`. If the
agent's `conf/config.yml` already declares other extension profiles, you can
tweak individual keys without rewriting them wholesale:

```java
DeployedAgentLauncher.create("my-profile", DIST)
        .controllerClass(MyController.class)
        .extensionProperty("other-profile", "api.endpoint", "https://test")
        .extensionProperties("other-profile", Map.of("timeout-ms", 1000))
        .openLocalAccess()
        .start();
```

`extensionProperty` / `extensionProperties` take the foreign profile name as
the first argument and merge into whatever the base `config.yml` already has
for it.

### Bare boot — launch the dist's `config.yml` verbatim

If `start()` is called without any configuration call on the default profile
(no `.controllerClass(...)`, `.property(...)`, `.properties(...)`, or
`.yaml(...)`), the runner leaves that profile out of the merged `config.yml`
entirely. The dist's own `conf/config.yml` is passed through unchanged, and
the agent loads whatever extensions are declared there — same semantics as
production.

```java
try (DeployedAgentLauncher.RunningAgent agent =
        DeployedAgentLauncher.create("bare", DIST).start()) {
    agent.awaitGatewayConnectedAndKeepAlive(Duration.ofSeconds(60));
}
```

This is the shape used for a smoke test that just verifies "the installed
dist comes online against the Workato gateway" without touching any
extension wiring. The profile name is still required by `create(...)` but
behaves as a label only — nothing is written for it.

### Keeping the dist path out of version control

The `dist` argument of `create(...)` is mandatory and typically points at a
machine-specific location. Hard-coding it in the test file commits that path.
Pragmatic patterns:

- **Dedicated per-machine test file**, `@Disabled` by default, path captured
  as a `private static final Path DIST = Paths.get("...")`. Uncomment /
  enable only when manually running.
- **Read from a gitignored file** (e.g., `~/.workato-agent-dist`) in a
  `@BeforeAll`, fallback-skip if absent.
- **Explicit path from an environment variable** your test reads directly —
  `Paths.get(System.getenv("MY_AGENT_DIST"))`.

The runner itself never consults `WORKATO_AGENT_HOME` or system properties —
`create(...)` requires an explicit `Path`.

### Full configuration surface

Builder methods on `DeployedAgentLauncher`:

| Method                           | Scope           | Purpose                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
|----------------------------------|-----------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `create(profileName, path)`      | —               | Entry point. `path` must point at a deployed agent root containing `lib/` (jars) and `conf/` (activation certs + base `config.yml`). Throws `IllegalStateException` at factory time if `path/lib/` is missing — there is no local-build fallback.                                                                                                                                                                                                                                                                                      |
| `controllerClass(Class)`         | default profile | Type-safe setter for the `controllerClass` key.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| `property(key, value)`           | default profile | Single-key add / override.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
| `properties(Map)`                | default profile | Bulk-merge entries.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| `yaml(classpathResource)`        | default profile | Load profile body from a classpath YAML fixture (`extensions.{profileName}:…` shape).                                                                                                                                                                                                                                                                                                                                                                                                                                                 |
| `extensionProperty(name, k, v)`  | foreign profile | Add / override a single key on a profile other than the primary one.                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| `extensionProperties(name, Map)` | foreign profile | Bulk variant of `extensionProperty`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| `extensionCodeSource(Class...)`  | classpath       | Explicitly add a class's code source URL to the agent's isolated classloader. Deduplicates with the one inferred automatically from `controllerClass`.                                                                                                                                                                                                                                                                                                                                                                                |
| `extensionCodeSource(Path...)`   | classpath       | Add classes directories / jar files as code source URLs.                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| `argument(String...)`            | launcher        | Raw CLI arguments forwarded to `Launcher.start`. Passing any of the following opts out of the matching auto-injection (both space and `=` forms are recognised): `--cert` (trust-store), `--workato-properties` (loose `conf/workato.properties` override), `--key` / `--pem` / `--key-id` (activation files), `--log-cloud-off` + `--otel-tracing=false` (operational defaults — keeps test runs from polluting production log / OTel backends; pass `--otel-tracing=true` or re-pass `--log-cloud-off` with any value to override). |
| `systemProperty(k, v)`           | JVM             | Sets a JVM-wide system property before the agent starts.                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| `openLocalAccess(int)`           | mode            | Open direct local HTTP access to the agent on an explicit port (adds `--connector-listen`). **Mutually exclusive with the Workato gateway connection** — the agent will not appear online in the Workato cloud.                                                                                                                                                                                                                                                                                                                       |
| `openLocalAccess()`              | mode            | Shortcut for `openLocalAccess(findFreePort())`. Same gateway trade-off applies.                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| `baseConfig(Path)`               | config          | Override which `config.yml` the runner merges the generated profile(s) into. Defaults to `{dist}/conf/config.yml` when present.                                                                                                                                                                                                                                                                                                                                                                                                       |
| `start()`                        | lifecycle       | Launches the agent in-process; returns `RunningAgent`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                |

Accessors on `RunningAgent` (`AutoCloseable`):

| Method                                            | Returns / effect                                                                                                                                                                                                 |
|---------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `port()`                                          | Bound TCP port opened by `openLocalAccess(...)`. Throws `IllegalStateException` when local access was not opened.                                                                                                |
| `profileName()`                                   | The default profile name.                                                                                                                                                                                        |
| `profile()`                                       | The final merged body of the default profile.                                                                                                                                                                    |
| `extensionProfile(name)`                          | The final merged body of any registered profile.                                                                                                                                                                 |
| `extensionProfiles()`                             | Snapshot of all registered profile bodies.                                                                                                                                                                       |
| `httpGet(Controller::method [, pathVars])`        | Issues GET at the URL derived from the controller method's `@GetMapping` + the profile mount point (connector mode only). Arity overloads cover controller signatures from zero through ten declared parameters. |
| `httpPost(Controller::method, body [, pathVars])` | Issues POST with a JSON-serialised body (connector mode only). Same ten-arity ladder as `httpGet` — enough for `@RequestBody` plus `@PathVariable` / `@RequestHeader` / `@RequestParam` / … combos.              |
| `urlFor(Controller::method [, pathVars])`         | The full URL (`http://127.0.0.1:{port}/ext/{profile}{route}`) a request to the given controller method would target. Same ten-arity ladder as `httpGet`.                                                         |
| `requestFor(Controller::method [, pathVars])`     | An `HttpRequest.Builder` with URL + HTTP method pre-filled from the annotation; caller adds `.header(...)` / `.POST(publisher)` / `.timeout(...)` and finishes with `.build()`. Pairs with `send(request)`.      |
| `send(HttpRequest)`                               | Sends the request through the same `HttpClient` the convenience methods use (5-second connect timeout, string body handler).                                                                                     |
| `awaitGatewayConnected(Duration)`                 | Blocks until `"Connected to gateway"` appears in the agent's log, or times out. Returns the full matching line.                                                                                                  |
| `awaitGatewayConnectedAndKeepAlive(Duration)`     | Waits for the gateway marker, prints a keep-alive banner, then blocks the calling thread indefinitely so the agent stays online. Interrupt the test runner in the IDE to shut down.                              |
| `classLoader()`                                   | The agent's isolated `URLClassLoader`.                                                                                                                                                                           |
| `stop()` / `close()`                              | Shuts the agent down, restores stdout, releases the classloader.                                                                                                                                                 |

Static helpers:

| Method                                                              | Purpose                                                             |
|---------------------------------------------------------------------|---------------------------------------------------------------------|
| `DeployedAgentLauncher.loadExtensionProfile(resource, profileName)` | Low-level: load one profile section from a YAML classpath resource. |
| `DeployedAgentLauncher.findFreePort()`                              | Allocate a free TCP port via `ServerSocket(0)`.                     |

### Isolation between tests

Each `start()` call mutates process-global state inside the agent — a
singleton Spring `Application` context, Netty event loops, scheduled
executors. The agent's `Launcher` state machine does not permit a second
`start()` in the same JVM; a second attempt either fails fast or hangs.

Run `DeployedAgentLauncher`-driven tests **one method at a time**. Three
patterns, in order of preference:

- **Separate Gradle invocations per method**, pointed at `--tests` with the
  specific method name:

  ```shell
  ./gradlew :my-ext:test --tests "com.example.MyExtIntegrationTest.oneCase"
  ./gradlew :my-ext:test --tests "com.example.MyExtIntegrationTest.anotherCase"
  ```

- **One JVM per test method** via Gradle's `forkEvery`:

  ```gradle
  // build.gradle for the extension's test module
  tasks.named('test') {
      // Run each @Test in its own JVM so DeployedAgentLauncher can start the
      // real agent repeatedly across methods.
      forkEvery = 1
  }
  ```

- **Keep the integration-test class `@Disabled` by default**, run individual
  methods manually from the IDE when debugging.

### Debugging

The agent runs in the test JVM, so starting the test from your IDE's debugger
is enough — breakpoints fire anywhere in the chain: your controller, the
Spring dispatcher, the agent's internal classes (all under
`com.workato.agent.*`). The controller class is loaded by the agent's
isolated `URLClassLoader`, so the `Class` instance that fires the breakpoint
is distinct from the one your test code holds, but source-line breakpoints
are unaffected.

## Running a Workato connector's RSpec suite — `ConnectorRspecRunner`

If your extension ships a Workato custom connector alongside the agent-side
Java (the standard pattern from `workato-agent-extension-demo/`), you drive
its RSpec suite through a regular JUnit test. One
`<Name>ConnectorRspecTest` per connector calls the runner, and that single
class is the only entry point for both CI (`./gradlew <module>:test`) and
the IDE's JUnit runner — there is no companion Gradle `:<name>Rspec` Exec
task.

```java
import com.workato.agent.extension.test.ConnectorRspecRunner;
import org.junit.jupiter.api.Test;

// Test class sits in package com.example.myconnector.
// Convention: one Java package per Ruby connector — matching the
// src/test/ruby/myconnector/ layout.
class MyConnectorRspecTest {
    @Test
    void rspecSuitePasses() {
        // Both parameters are auto-detected from this class:
        //   connectorSubdir = "myconnector"  (last package segment)
        //   moduleMarker    = "my-module"    (ancestor dir with build.gradle)
        ConnectorRspecRunner.runAndAssertPasses();
    }
}
```

The runner locates `bundle` the same way the module's `rubyBundleInstall`
Gradle task does — `$BUNDLE_BIN` override, then asdf shim (only when
`~/.asdf/installs/ruby/3.4.x/` has a matching install), otherwise plain
`bundle` on `PATH`. The connector's `src/test/ruby/<name>/` is located by
walking up from the JUnit working directory, biased by the detected
module marker so the IDE finds the right sub-module even when it pins
CWD to the workspace root.

The zero-arg overload (shown above) is the recommended form — both
parameters follow a project convention (one Java package per connector,
test class under the matching package) and derive themselves from the
caller. One-arg
`runAndAssertPasses(connectorSubdir)` and two-arg
`runAndAssertPasses(connectorSubdir, moduleMarker)` overloads exist for
the rare cases where auto-detection cannot work — caller in the default
package, dynamic classloader without a filesystem code source, or a jar
outside any Gradle module. Each failure case throws a clear
`IllegalStateException` naming the overload to switch to.

Stdout and stderr from the child are inherited, so a failing spec's
backtrace lands in the IDE test runner's console the same way `bundle
exec rspec` prints it in a terminal.

**Prerequisites.** Ruby 3.4+ with bundler on `PATH` (or an asdf 3.4.x
install) plus installed gems. Wire this into the consuming module's
`build.gradle` with `test.dependsOn rubyBundleInstall`, where
`rubyBundleInstall` is an Exec task that runs `bundle install` against the
shared `src/test/ruby/Gemfile`:

```groovy
task rubyBundleInstall(type: Exec) {
    workingDir file('src/test/ruby')
    commandLine 'bundle', 'install', '--quiet'
    // Add the same $BUNDLE_BIN / asdf fallbacks the runner uses if you
    // rely on them on CI.
}

test.dependsOn rubyBundleInstall
```

**Narrowing to one example.** The runner always invokes the whole suite.
For single-example iteration, drop to the terminal: `cd
<module>/src/test/ruby/<name>/` and run `bundle exec rspec -e '…'` or
`bundle exec rspec spec/connector_spec.rb:12` directly.

## Troubleshooting

| Symptom                                                                                                                        | Likely cause                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
|--------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `IllegalStateException: Harness has not been started — call start() or use @RegisterExtension`                                 | You called `mockMvc()` / `agentExtension()` before `start()`. Either register the harness with `@RegisterExtension` or call `.start()` in your own `@BeforeAll`.                                                                                                                                                                                                                                                                                                           |
| `IllegalStateException: controller(...) may be called only once per harness`                                                   | You chained `.controller(X.class)` and `.controller(y)` on the same harness. Pick one; the harness holds exactly one controller per instance.                                                                                                                                                                                                                                                                                                                              |
| `IllegalStateException: A controller must be available — call .controller(...), or load a YAML whose extensions.{p} section …` | Neither `.controller(...)` was called nor the YAML section carries a `controller:` / `controllerClass:` key.                                                                                                                                                                                                                                                                                                                                                               |
| `IllegalStateException: Controller class declared in YAML for extension '{p}' is not on the test classpath: {class}`           | YAML `controller:` names a class that cannot be loaded by the test classloader (typo or missing dependency).                                                                                                                                                                                                                                                                                                                                                               |
| `IllegalStateException: Overloaded method {name} on {Class} — the method-reference form does not disambiguate overloads …`     | Two methods share the same name on the controller. Use the string form `agent.urlFor("/op")`.                                                                                                                                                                                                                                                                                                                                                                              |
| `IllegalStateException: No HTTP method inferable from annotations on …`                                                        | The controller method has no `@GetMapping` / `@PostMapping` / … and no `@RequestMapping(method = ...)`. Add one, or use the string form.                                                                                                                                                                                                                                                                                                                                   |
| `@PathVariable id` arrives as `arg0` / substitution does not replace `{id}` in the URL                                         | Controller compiled without `-parameters`. Declare the name explicitly: `@PathVariable("id") String id`.                                                                                                                                                                                                                                                                                                                                                                   |
| `404` with `MockMvcMatchers.status().isNotFound()` on a correct-looking path                                                   | You asserted against the raw servlet path (`/op`) instead of the prefixed URL. Use `agent.urlFor("/op")` or `agent.request(Controller::method)`.                                                                                                                                                                                                                                                                                                                           |
| `NoSuchBeanDefinitionException` when the controller autowires a service                                                        | You did not register the service with `.bean(name, instance)`, `.configuration(cfg.class)`, or `.parentContext(ctx)`. The harness context does not scan — nothing is implicit.                                                                                                                                                                                                                                                                                             |
| **`DeployedAgentLauncher`** — `Agent SSL context is incomplete` on startup                                                     | The dist's `conf/cert.pem` / `conf/cert.key` are missing or unreadable. Full gateway mode requires an activated distribution; call `openLocalAccess()` if you only need direct local HTTP.                                                                                                                                                                                                                                                                                 |
| **`DeployedAgentLauncher`** — direct local HTTP works but Workato cloud does not see the agent                                 | By design. `--connector-listen` (set by `openLocalAccess(...)`) triggers `AgentEnabled.isEnabled() == false`, which suppresses the outbound gateway beans. Switch to full gateway mode (omit `openLocalAccess(...)`) and verify with `awaitGatewayConnected(Duration)`.                                                                                                                                                                                                    |
| **`DeployedAgentLauncher`** — `java.util.concurrent.TimeoutException` from `awaitGatewayConnected`                             | The agent is not completing the mTLS handshake within the budget. Check cert files are present and valid, egress to the gateway host is open, and the dist is actually activated for your workspace.                                                                                                                                                                                                                                                                       |
| **`DeployedAgentLauncher`** — `NoClassDefFoundError: com/workato/agent/extension/api/AgentExtensionV1`                         | The dist is older than the extension API your controller compiles against. Either use a newer dist, or avoid `AgentExtensionV1` in the test controller (configure via `@Value("${…}")` only).                                                                                                                                                                                                                                                                              |
| **`DeployedAgentLauncher`** — `GatewayCheck` fails with `"unable to find valid certification path to requested target"`        | The dist's `workato.properties / gateway.ca.file` targets a different environment than the external cert does (e.g., prod jars + preview cert). The loose-conf trust override expects every PEM listed in `gateway.ca.file` to actually be present under `path/conf/` — missing files are skipped silently and partial chains fail validation. Verify the layout, or pass `--cert /abs/path.pem` manually via `argument(...)` to override.                                 |
| **`DeployedAgentLauncher`** — `Agent version: X` in the log is not the version you expect from the dist's jar name             | The agent's `Config.init` only reads `workato.properties` from the jar classpath; the one in `conf/` is ignored by default. The launcher auto-injects `--workato-properties <abs path>` when it finds `path/conf/workato.properties`, which makes every entry (`agent.version`, `agent.default.gateway`, `gateway.ca.file`, …) override the jar's. Verify the loose file exists next to `cert.pem`; or pass `--workato-properties /abs/path` manually via `argument(...)`. |
| **`DeployedAgentLauncher`** — second `start()` in the same JVM fails or hangs                                                  | The agent's `Launcher` state machine does not allow a re-start. Run each `DeployedAgentLauncher`-driven test in its own JVM (one `@Test` method per Gradle invocation).                                                                                                                                                                                                                                                                                                    |
