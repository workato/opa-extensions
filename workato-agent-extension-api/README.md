# Agent Extensions API — Customer Guide

> If you are reading this to **write an extension** for the Workato On-Premise
> Agent, you are in the right place. If you are reading this to **modify the
> API itself**, see `CLAUDE.md` in this directory instead.

Official product docs: <https://docs.workato.com/en/on-prem/agents/extension>

## Contents

- [What is an agent extension?](#what-is-an-agent-extension)
- [Quick start](#quick-start) — four-step walkthrough: add dependency → write controller → declare in `config.yml` →
  deploy
- [Testing](#testing) — pointers to the in-memory harness, real-agent launcher, and Ruby connector loop
- [API Reference](#api-reference)
    - [`AgentExtensionV1`](#agentextensionv1--the-autowired-bean) — the autowired entry point
    - [`AgentExtensionContextV1`](#agentextensioncontextv1--your-endpoints-view-of-the-agent) — profile name,
      configuration, connection
    - [`AgentConfiguration`](#agentextensioncontextv1agentconfiguration--map-view-of-a-yaml-section) — map view of the
      YAML section
    - [`ConnectionProperties`](#agentextensioncontextv1connectionproperties--map-view-of-the-connection-payload) — map
      view of the connection payload + `contentHash()`
    - [`AgentWebhookV1`](#agentwebhookv1--outbound-http-transport) — outbound HTTP, retry policy, subscribe/unsubscribe
      pattern
    - [`AgentToolsV1`](#agenttoolsv1--agent-provided-utilities) — shared Jackson `ObjectMapper`
- [Property injection with `@Value`](#property-injection-with-value) — field vs. handler-param matrix, collision rule,
  idioms
- [Migrating from the legacy API](#migrating-from-the-legacy-api) — `DefaultExtensionEndpoint` / `ExtensionEndpoint`
  mapping
- [Troubleshooting](#troubleshooting)
- [Versioning](#versioning)

## What is an agent extension?

An extension is a Java JAR dropped into the agent's `lib_ext/` directory. It
contains a Spring `@RestController` that the agent mounts under
`/ext/{profile-name}/*`. Each extension gets its own isolated Spring context
inside the agent, so your code runs with its own beans and its own classloader
while still having read access to the agent's internal services through
autowiring.

The agent calls your controller when a Workato recipe sends a request to the
extension endpoint; your controller does whatever work it needs (talk to an
internal system, transform data, call a database) and returns a response.

## Quick start

### 1. Add the API as a provided-scope dependency

Gradle:

```gradle
dependencies {
    compileOnly("com.workato.agent:workato-agent-extension-api:<version>")  // use the matching agent version
}
```

The API is **compile-only / provided** — do not shade it into your JAR. The
agent provides it at runtime; shading would cause classloader conflicts.

### 2. Write the controller

```java
package com.example.my_extension;

import com.workato.agent.extension.api.AgentExtensionV1;
import com.workato.agent.extension.api.AgentExtensionContextV1.AgentConfiguration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/my-operation")
public class MyController {

    @Autowired
    private AgentExtensionV1 agent;

    @Value("${my-custom-property}")              // resolved from YAML; see §4
    private String myProperty;

    @PostMapping
    public Map<String, Object> handle(@RequestBody Map<String, Object> payload) {
        AgentConfiguration cfg = agent.getContext().getProfileConfiguration();
        // ... business logic ...
        return Map.of("profile", agent.getContext().getProfileName(),
                "received", payload);
    }
}
```

### 3. Declare the extension in `config.yml`

```yaml
extensions:
  my-extension:
    controller: com.example.my_extension.MyController
    my-custom-property: value-visible-via-@Value
    other-prop: 42
```

### 4. Deploy

Build your JAR, copy it into `WORKATO_AGENT_HOME/lib_ext/`, restart the agent.
Requests from Workato arrive at `POST /ext/my-extension/my-operation`.

> **Restart required to add, remove, or load code for extensions.** Dropping a
> new JAR into `lib_ext/` or adding a new entry under `extensions:` does not
> take effect until the agent is restarted; routes and classloaders are fixed
> for the process lifetime.
>
> **Reloading `config.yml` updates values only.** For an already-registered
> extension, edits to its YAML values are picked up on the next request via
> `@Value("${...}")`. The map returned by
> `AgentExtensionContextV1.getProfileConfiguration()` is a snapshot captured at
> startup and does **not** change — prefer `@Value` for keys that may be edited
> at runtime.

## Testing

Testing patterns for extensions — the in-memory `AgentExtensionHarness`
(fast, no agent required, covers Spring wiring + `@Value` + routing + the
webhook fake) and the real-agent `DeployedAgentLauncher` (classloader
isolation, Jetty binding, gateway mTLS, live IDE debugging through the
Workato → OPA → extension chain), plus the Workato Ruby connector test
loop (RSpec + VCR driven from a JUnit bridge) — are covered end-to-end in
[`../workato-agent-extension-demo/README.md`](../workato-agent-extension-demo/README.md),
with worked examples under
[`../workato-agent-extension-demo/`](../workato-agent-extension-demo/)
you can clone from. The API reference for the harness itself lives in
[`../workato-agent-extension-test/README.md`](../workato-agent-extension-test/README.md).

## API Reference

Every type lives in `com.workato.agent.extension.api`.

### `AgentExtensionV1` — the autowired bean

```java
public interface AgentExtensionV1 {
    AgentExtensionContextV1 getContext();

    AgentWebhookV1 webhook();

    AgentToolsV1 getTools();
}
```

Autowire this. One instance exists per extension endpoint; it is scoped to
your extension's isolated Spring context. The bean name is `"agentExtension"`,
but you should autowire by type, not by name.

- `getContext()` — your profile name and YAML configuration (see below).
- `webhook()` — outbound HTTP transport (see `AgentWebhookV1` below).
- `getTools()` — agent-provided utilities, currently a shared Jackson `ObjectMapper`
  (see `AgentToolsV1` below). Use this mapper instead of constructing your own, so
  your JSON handling matches the agent's.

### `AgentExtensionContextV1` — your endpoint's view of the agent

```java
public interface AgentExtensionContextV1 {
    String getProfileName();

    AgentConfiguration getProfileConfiguration();

    ConnectionProperties getConnectionProperties();
}
```

| Method                      | What you get                                                                                                                                                                                                                                                                                                                    |
|-----------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `getProfileName()`          | The YAML key your extension is declared under (`my-extension` in the example above). Stable for the lifetime of the agent.                                                                                                                                                                                                      |
| `getProfileConfiguration()` | Your extension's YAML section as a map, including the `controller` / `controllerClass` key alongside your custom properties. Snapshot — does not change across agent YAML reloads.                                                                                                                                              |
| `getConnectionProperties()` | Connection-scoped properties attached to the current endpoint (OAuth tokens, per-tenant URLs, credentials that must not live in a YAML file). Also map-shaped and unmodifiable; adds `contentHash()` — a stable SHA-256 fingerprint of the content, useful as a cache key when the extension derives state from the connection. |

Entries under `getConnectionProperties()` are reachable through `@Value` with
site-dependent visibility — see the dedicated [Property injection with
`@Value`](#property-injection-with-value) section below for the full matrix
and the collision rule.

> **Each extension sees only its own profile.** There is no API for discovering
> other extensions' configuration. (Note that this does not provide full
> isolation on its own: an extension controller still shares a Spring parent
> context with agent internals and can reach other beans by autowiring.)

### `AgentExtensionContextV1.AgentConfiguration` — map view of a YAML section

Nested on `AgentExtensionContextV1`, so one `AgentExtensionContextV1` import is enough — the
configuration type comes with it.

```java
public interface AgentExtensionContextV1 {
    // ...
    interface AgentConfiguration extends Map<String, Object> {
    }
}
```

Deliberately a bare `Map<String, Object>` extension. Use the standard JDK map
API: `cfg.get("key")`, `cfg.containsKey(...)`, iteration, streams. YAML nested
sections arrive as nested `Map` values; YAML lists arrive as `List` values.

Individual leaf values are also reachable via Spring `@Value("${key}")` on
your controller fields or handler-method parameters — often more ergonomic
than pulling the map. The full visibility matrix (field vs. handler
parameter, plain vs. `Supplier<T>`) is covered in
[Property injection with `@Value`](#property-injection-with-value) below.

> The instance you receive is an **unmodifiable view backed by a defensive copy**
> — any `put` / `remove` / `clear` / `putAll` throws
> `UnsupportedOperationException`, and the agent's internal state is unaffected.
> Treat it as read-only.

### `AgentExtensionContextV1.ConnectionProperties` — map view of the connection payload

Also nested on `AgentExtensionContextV1`; obtained via
`agent.getContext().getConnectionProperties()`.

```java
public interface AgentExtensionContextV1 {
    // ...
    interface ConnectionProperties extends Map<String, Object> {
        String contentHash();
    }
}
```

Same `Map<String, Object>` surface as `AgentConfiguration`, same unmodifiable
guarantees (`put` / `remove` / `clear` / `putAll` / `entrySet().iterator().remove()` /
`Entry.setValue(...)` all throw `UnsupportedOperationException`).

Entries are also reachable via `@Value("${key}")` — with site-specific
visibility rules (plain fields see profile only; `Supplier<T>` fields and
handler-method parameters see both profile and connection). The full matrix,
the profile-wins collision rule, and worked idioms live in
[Property injection with `@Value`](#property-injection-with-value) below.

The one addition over `AgentConfiguration` is `contentHash()`:

- **Algorithm.** SHA-256 over a canonical form of the entries, lowercase hex,
  64 characters long. The canonical form is `key=value\n` lines sorted
  lexicographically by key, with values coerced through `String.valueOf(...)`.
- **Stability.** Identical content produces identical hashes across JVM
  instances and process restarts — safe to persist or share across processes.
- **Typical use.** Cache key for state the extension derives from the current
  connection payload (`"state-" + profile + "-" + hash`), so the cache
  invalidates automatically when the connection payload changes.

An empty connection map still has a well-defined hash — it is the SHA-256 of
the empty canonical form, not `null` and not a sentinel.

#### Payload shape

The connection payload arrives as JSON. The agent flattens nested objects into
dot-joined paths before `getConnectionProperties()` sees them — each leaf
becomes a single flat map entry that `@Value("${path}")` can resolve directly:

| Incoming JSON                    | Flat key in the map | Value |
|----------------------------------|---------------------|-------|
| `{"token":"T"}`                  | `token`             | `"T"` |
| `{"auth":{"token":"T"}}`         | `auth.token`        | `"T"` |
| `{"db":{"creds":{"user":"u"}}}`  | `db.creds.user`     | `"u"` |
| `{"a.b.c":"L"}` *(literal dots)* | `a.b.c`             | `"L"` |

Literal dots in a JSON property name are preserved verbatim, so
`{"a.b":1}` and `{"a":{"b":1}}` collapse to the same flat key `a.b`. Lists and
scalars are leaves — they land under the current path as-is (a `List<?>`
survives as a `List<?>`). Intermediate parent keys are never added; only leaf
values appear in the map.

#### Absent and malformed payloads

- **Absent.** When the current request carries no connection payload,
  `getConnectionProperties()` returns an empty map (never `null`), and
  `contentHash()` returns the SHA-256 of the empty canonical form.
- **Malformed.** A payload that cannot be decoded (invalid base64, non-JSON
  body) is rejected by the agent with HTTP `400 Bad Request` before the
  extension handler runs — a malformed payload is a sender bug, and the agent
  refuses to run the handler with a silently-empty map that would produce the
  wrong result.

### `AgentWebhookV1` — outbound HTTP transport

Obtained via `agent.webhook()`. A thin wrapper over `POST` with automatic retry and
exponential backoff — the only outbound-HTTP primitive extensions need when they want to push an
event to a recipe webhook URL or wake a pull-mode trigger. All nested types
(`WebhookResponse`, `RetryPolicy`, `WebhookDeliveryException`, `WebhookResponseException`) live
on the interface itself, so a single import brings in the whole vocabulary:

```java
import com.workato.agent.extension.api.AgentWebhookV1;
import com.workato.agent.extension.api.AgentWebhookV1.WebhookResponse;
import com.workato.agent.extension.api.AgentWebhookV1.RetryPolicy;
```

**`send` ladder** — pick the shortest overload that carries exactly what you need:

| Overload                           | When to use                                                        |
|------------------------------------|--------------------------------------------------------------------|
| `send(url, body)`                  | Simplest — POST JSON, profile's effective retry policy, no headers |
| `send(url, body, headers)`         | Add correlation IDs, auth tokens, custom trace headers             |
| `send(url, body, policy)`          | Override retry policy per call (tighter timeout, more attempts)    |
| `send(url, body, policy, headers)` | Both policy and headers                                            |

**`wakeup` ladder** — same four shapes, minus the body parameter. Sends an empty POST
(`Content-Length: 0`, not `{}`) for pull-mode triggers that fetch records through a separate
endpoint:

```java
agent.webhook().

wakeup("https://recipe/trigger");
agent.

webhook().

wakeup("https://recipe/trigger",
       Map.of("X-Request-ID", List.of("req-1")));
```

**Response & deserialization.** Every call returns a `WebhookResponse`:

```java
WebhookResponse resp = agent.webhook().send(url, payload);
if(resp.

isSuccessful()){
Ack ack = resp.as(Ack.class, agent.getTools().objectMapper());  // JSON → POJO/record
}
```

`WebhookResponse.as(Class<T>, ObjectMapper)` takes the mapper from the caller — pass
`agent.getTools().objectMapper()` to use the agent's shared instance (recommended), or any
locally-configured mapper. The API module itself does not instantiate Jackson, so Jackson stays
a `compileOnly` dependency of `extension-api` and nothing is baked into the public contract.

Throws `WebhookResponseException` on `null` type / mapper / body, invalid JSON, or type
mismatch. For `List<Foo>` / `Map<String, Bar>` generics, call `.body()` and invoke
`ObjectMapper#readValue` with a `TypeReference` directly.

**Delivery semantics.**

- **At-least-once** — the agent may deliver the same request more than once if the recipe
  answered with a retryable status (`5xx` / `408` / `429` by default) or a network error.
- **Synchronous** — the calling thread blocks for the whole retry chain.
- **Only `application/json`** — the agent sets `Content-Type: application/json` for `send` and
  omits it for `wakeup`; any such header you pass in `headers` is ignored.
- **Exhausted → `WebhookDeliveryException`.** Non-retryable non-2xx is **returned** as a
  `WebhookResponse` for your code to decide — only exhaustion or a non-retryable network error
  raises an exception.

**Configuration via YAML.** The retry defaults for each profile come from an optional
`webhook:` section:

```yaml
extensions:
  my-extension:
    controller: com.example.MyController
    webhook:
      retries: 10              # default 5
      initial-delay-ms: 500    # default 1000
      multiplier: 2.0          # default 2.0
      max-delay-ms: 60000      # default 30000
      jitter-factor: 0.2       # default 0.0, max 1.0
      timeout-ms: 10000        # default 30000
      response-cap-bytes: 524288  # default 1048576 (1 MB)
```

Everything is optional — a profile without a `webhook:` section still gets sensible defaults
(5 attempts, 1s → 2s → 4s → 8s backoff, no jitter, 30s timeout, 1 MB response cap). Invalid
values (`retries: -1`, `multiplier: 0.5`) log a WARN and fall back to the default **for that
specific key** — a typo must not keep the extension from loading.

**Introspection — `getDefaultRetryPolicy()`.** The policy assembled from the YAML
`webhook:` section (falling back to `RetryPolicy.DEFAULTS` for missing keys) is reachable
programmatically; useful when you want to derive a per-call policy from the profile default
instead of starting from scratch:

```java
RetryPolicy profileDefault = agent.webhook().getDefaultRetryPolicy();
```

The returned instance is immutable and safe to cache.

**Per-call policy customisation — `RetryPolicy` withers.** `RetryPolicy` is a record with
eight wither-style helpers; each returns a new instance with one field changed. Chain them to
build a custom policy inline, or derive from `getDefaultRetryPolicy()` / `RetryPolicy.DEFAULTS`:

| Wither                                             | Field changed                                   |
|----------------------------------------------------|-------------------------------------------------|
| `withAttempts(int n)`                              | `maxAttempts`                                   |
| `withInitialDelay(Duration d)`                     | `initialDelay`                                  |
| `withMultiplier(double factor)`                    | backoff `multiplier` (must be finite, ≥ 1.0)    |
| `withMaxDelay(Duration cap)`                       | `maxDelay` (ceiling on backoff)                 |
| `withJitter(double factor)`                        | `jitterFactor` (must be in `[0.0, 1.0]`)        |
| `withTimeout(Duration t)`                          | per-attempt `requestTimeout` (must be positive) |
| `withRetryableStatusCode(IntPredicate p)`          | which HTTP statuses trigger a retry             |
| `withRetryableException(Predicate<IOException> p)` | which network exceptions trigger a retry        |

```java
RetryPolicy tight = agent.webhook().getDefaultRetryPolicy()
        .withAttempts(3)
        .withTimeout(Duration.ofSeconds(5))
        .withJitter(0.1);
agent.

webhook().

send(url, payload, tight);
```

The canonical constructor validates all fields (`maxAttempts >= 1`, non-negative durations,
finite `multiplier >= 1.0`, `jitterFactor` in `[0, 1]`, positive timeout, non-null predicates)
and throws `IllegalArgumentException` on nonsense values — the same checks apply to every
wither.

#### subscribe/unsubscribe pattern

The webhook API does not include lifecycle management for subscriptions. Build it on top of
your own `@RestController` plus the webhook transport. The contract below is the one the
Workato SDK's `webhook_subscribe` / `webhook_unsubscribe` lambdas use for a webhook-proxy
connector — any extension that wants to serve as such a connector follows it verbatim.

> ⚠ **The subscribe/unsubscribe pattern below is single-node only — treat it as legacy.**
> OPA agents commonly run as a group (several instances behind a load balancer). The
> `/subscribe` call that Workato routes to one agent registers the subscription in that
> agent's in-memory map; the other agents in the group know nothing about it. The next event
> picked up by a different agent is dropped on the floor; the SDK's `unsubscribe` is also
> routed to a single arbitrary node and leaves orphan entries on the others. Making this work
> under a group requires either a shared registry (database, Redis, …) or a group-aware
> subscribe fan-out — both out of scope for this API and currently unaddressed by the SDK.
>
> **The outbound API itself — {@link AgentWebhookV1#send send} and
> {@link AgentWebhookV1#wakeup wakeup} — has no such limitation.** It POSTs to a URL
> Workato controls; the agent is just an HTTP client. Any agent in the group that holds the
> URL can deliver, and nothing in the webhook transport cares about group membership. If your
> extension stores subscription state out-of-band (e.g., pulled from an external system on
> each event), the webhook API alone is enough and the pattern below is not needed.

**The contract (from the SDK side):**

| Direction                         | Endpoint                                  | Body                                                                         |
|-----------------------------------|-------------------------------------------|------------------------------------------------------------------------------|
| Workato → extension (subscribe)   | `POST /webhook/subscribe`                 | `{"workato_webhook_url": "...", "recipe_id": "...", "connection_id": "..."}` |
| Workato → extension (unsubscribe) | `POST /webhook/unsubscribe`               | `{"recipe_id": "...", "connection_id": "..."}`                               |
| extension → Workato (event)       | `POST {workato_webhook_url}` with payload | `X-Workato-Event-Id` header carries a dedup id                               |

> **The webhook URL is per-run; identity is whatever the extension chooses.** Workato mints a
> fresh `workato_webhook_url` every time a recipe (re)starts — so the URL is the *address* you
> POST to, not the *key* you look up by. The SDK's unsubscribe body is
> `{"recipe_id": …, "connection_id": …}` and no URL is passed. **The `recipe_id` field, however,
> is not necessarily the Workato recipe id — the SDK fills it in as**
> `webhook_subscribe_output['id'] || webhook_subscribe_output['recipe_id']`: if the extension
> returned `{"id": "<some-uuid>"}` from `/subscribe`, that same string arrives in `recipe_id` on
> `/unsubscribe`. That lets the extension pick its own identity — the recommended
> approach — instead of relying on `connection_id` or the real recipe id.
>
> Possible keys for the registry, from least to most flexible:
>
> | Key                                        | When to use                                                                 |
> |--------------------------------------------|-----------------------------------------------------------------------------|
> | `(connection_id, recipe_id)`               | Multiple recipes may share one connection — the usual case                  |
> | **Extension-generated UUID** (recommended) | Full control over identity; survives SDK quirks and extension-side rekeying |
>
> A `connection_id`-only key is not safe: nothing prevents several recipes from sharing one
> connection, so the second subscribe would overwrite the first.

```java

@RestController
@RequestMapping("/webhook")
public class WebhookSubscriptionController {

    @Autowired
    private AgentExtensionV1 agent;

    /** Keyed by an extension-generated UUID returned to the SDK as the subscribe response id. */
    private final Map<String, Subscription> active = new ConcurrentHashMap<>();

    /** SDK bodies — field names must match the Workato SDK JSON. */
    public record SubscribeRequest(
            @JsonProperty("workato_webhook_url") String workatoWebhookUrl,
            @JsonProperty("recipe_id") String recipeId,
            @JsonProperty("connection_id") String connectionId) {
    }

    public record UnsubscribeRequest(
            // Carries whatever the extension returned under `id` at subscribe time
            // (SDK fallback: `webhook_subscribe_output['id'] || webhook_subscribe_output['recipe_id']`).
            @JsonProperty("recipe_id") String subscriptionId,
            @JsonProperty("connection_id") String connectionId) {
    }

    /** Per-subscription state the extension owns. */
    private record Subscription(String webhookUrl, String workatoRecipeId, String connectionId,
            /* extension-defined routing state: topic, filter, auth, … */ Object state) {
    }

    @PostMapping("/subscribe")
    public Map<String, Object> subscribe(@RequestBody SubscribeRequest req) {
        String subscriptionId = UUID.randomUUID().toString();
        active.put(subscriptionId,
                new Subscription(req.workatoWebhookUrl(), req.recipeId(), req.connectionId(), /* state */ null));
        // The SDK echoes this `id` back as `recipe_id` on unsubscribe — see the SDK fallback above.
        return Map.of("id", subscriptionId);
    }

    @PostMapping("/unsubscribe")
    public void unsubscribe(@RequestBody UnsubscribeRequest req) {
        active.remove(req.subscriptionId());
    }

    // Called from the extension's own event source (polling loop, external bus listener, …).
    // The dedup header lets the Workato trigger drop duplicates on its side.
    private void dispatch(String subscriptionId, Object payload) {
        Subscription sub = active.get(subscriptionId);
        if (sub == null)
            return;
        WebhookResponse r = agent.webhook().send(sub.webhookUrl(), payload,
                Map.of("X-Workato-Event-Id", UUID.randomUUID().toString()));
        log.debug("Delivered to {} (sub {}, recipe {}), status {}",
                sub.webhookUrl(), subscriptionId, sub.workatoRecipeId(), r.statusCode());
    }
}
```

### `AgentToolsV1` — agent-provided utilities

Obtained via `agent.getTools()`. A bag of references to instances the agent already owns, so
extensions get production-identical behaviour without building (or shading) anything themselves.

```java
public interface AgentToolsV1 {
    ObjectMapper objectMapper();   // tools.jackson.databind.ObjectMapper (Jackson 3)
}
```

| Method           | What you get                                                                                                                                                                                                                                                                                           |
|------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `objectMapper()` | The agent's shared `tools.jackson.databind.ObjectMapper`. Thread-safe; cache or use directly. Do **not** mutate (`registerModule`, feature toggles) — call `ObjectMapper.copy()` first if a local customisation is needed, otherwise the change leaks into every other extension and the agent itself. |

The returned instance is a reference, not a copy. Jackson stays `compileOnly` in
`extension-api`; extensions must **not** shade `tools.jackson.*` into their JARs.

## Property injection with `@Value`

`@Value("${key}")` resolves against two data sources: your extension's YAML
section (the **profile**) and the connection payload attached to the current
request (the **connection**). The visibility rule depends on *where* the
`@Value` sits, not on the key — each injection site has one row in the matrix
below.

### `@Value` on a field

| Form                           | Sees profile | Sees connection | When it resolves           | What you get                                                                                                                   |
|--------------------------------|--------------|-----------------|----------------------------|--------------------------------------------------------------------------------------------------------------------------------|
| `@Value("${k}") String s`      | yes          | **no**          | once, at bean creation     | the resolved value, converted to the target type; bean creation fails if the key is connection-only or missing with no default |
| `@Value("${k:default}") int n` | yes          | **no**          | once, at bean creation     | the resolved value or the default, converted to the target type                                                                |
| `@Value("${k}") Supplier<T> s` | yes          | yes             | lazily, on every `s.get()` | a `Supplier<T>` whose `get()` returns the currently-resolved value                                                             |

The plain-field case is deliberately profile-only: a plain field is bound
once, before any request has arrived, and the connection payload logically
belongs to the request. Declaring the field as `Supplier<T>` is the opt-in
signal for "late binding, see both sources."

> **Startup diagnostic for the with-default form.** When a plain field uses the
> fallback form `@Value("${k:default}") String` and the key `k` is also absent
> from the profile YAML, the agent logs a `WARN` at startup pointing at
> `Supplier<T>` as the fix. The field itself still loads successfully with the
> default value (Spring's established optional-config idiom is preserved), but
> the warning catches the common mistake of declaring a connection-scoped key
> as a plain field — it would otherwise stay stuck on the default forever. The
> warning cites both plausible causes so the operator can decide which fix
> applies: (1) typo in the key name, or (2) the key is a connection property
> and needs `Supplier<T>` / a handler method parameter instead.

### `@Value` on a handler-method parameter

| Form                           | Sees profile | Sees connection | When it resolves           | What you get                                                                 |
|--------------------------------|--------------|-----------------|----------------------------|------------------------------------------------------------------------------|
| `@Value("${k}") String s`      | yes          | yes             | on every HTTP request      | the resolved value for this call, converted to the parameter type            |
| `@Value("${k:default}") int n` | yes          | yes             | on every HTTP request      | the resolved value or the default, converted to the parameter type           |
| `@Value("${k}") Supplier<T> s` | yes          | yes             | lazily, on every `s.get()` | a `Supplier<T>` (handy if you call `get()` several times inside the handler) |

Method parameters are per-call by nature, so both sources are always visible —
no distinction between plain and `Supplier` for visibility, only for timing.
Mix freely with `@RequestBody`, `@PathVariable`, `@RequestParam`.

### Collision rule

If the same key appears in both the profile section and the connection
payload, every `@Value` resolution that reaches both sources returns the
**profile** value and the agent logs an `ERROR`-level entry naming the
shadowed connection key. The connection map
(`getContext().getConnectionProperties()`) still reports the connection value
verbatim — only `@Value` resolution prefers the profile. Rename either side
to resolve the clash.

### Idioms

```yaml
extensions:
  my-extension:
    controller: com.example.my_extension.MyController
    api.endpoint: https://internal.example.com
    api.timeout-ms: 5000
```

```java
// Admin-config, stable for the agent's lifetime — plain field, profile source.
@Value("${api.endpoint}")
private String endpoint;

// Credential that can change between requests — Supplier field, both sources.
@Value("${api.token}")
private Supplier<String> apiToken;   // apiToken.get() — the current value

@PostMapping("/op")
public Map<String, Object> handle(
        @RequestBody Map<String, Object> payload,
        @Value("${api.endpoint}") String endpoint,                // profile
        @Value("${api.token}") String token,                      // connection, eager
        @Value("${api.secret}") Supplier<String> secret,          // connection, lazy
        @Value("${api.timeout-ms:3000}") int timeoutMs) {         // profile with default
    // ...
}
```

Dots in YAML keys are literal characters, not nesting separators — the lookup
is a direct map `get()`. A key `mail.pop3.username` is looked up as that exact
string; if you have a nested YAML section and want to inject individual
leaves, flatten the keys or inject the parent `Map` through
`getProfileConfiguration()`.

## Migrating from the legacy API

Older agent versions exposed two types in `com.workato.agent.config`. Both are
`@Deprecated(forRemoval = true)` and will be removed in a future major release;
every call to a deprecated method emits a `WARN` in the agent's log pointing at
this API.

### `DefaultExtensionEndpoint` (bean `"workatoEndpoint"`) — still works, now noisy

Record historically autowired as:

```java

@Autowired
DefaultExtensionEndpoint workatoEndpoint;
```

Replace with:

```java

@Autowired
AgentExtensionV1 agent;
```

Then migrate each call site:

| Legacy call                       | Replacement                                    |
|-----------------------------------|------------------------------------------------|
| `workatoEndpoint.name()`          | `agent.getContext().getProfileName()`          |
| `workatoEndpoint.configuration()` | `agent.getContext().getProfileConfiguration()` |

The returned `AgentConfiguration` is a `Map<String, Object>`, so if your old
code called `.get("key")` on the legacy `Configuration`, the new call is
identical. Typed accessors from the legacy `Configuration` (e.g., coerce to
`int`/`boolean`) are not currently on `AgentConfiguration` — do the coercion
yourself, or inject the leaf with `@Value`.

### `ExtensionEndpoint` interface — not supported

The deprecated `com.workato.agent.config.ExtensionEndpoint` interface has no
bean registered against it — `@Autowired ExtensionEndpoint` fails at startup
with `NoSuchBeanDefinitionException`. Use `@Autowired AgentExtensionV1`
instead.

### `@Value` continues to work

The `@Value("${property}")` path is unchanged — resolution still goes through
the agent's internal `EndpointPropertySource` and does **not** emit any WARN.
If your extension only reads config properties via `@Value`, you have nothing
to migrate right now. Still, moving to `AgentExtensionV1` is recommended
before the legacy types are removed.

## Troubleshooting

| Symptom                                                                | Likely cause                                                                                                                                                                             |
|------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `NoSuchBeanDefinitionException` on `@Autowired ExtensionEndpoint`      | You are using the deprecated interface. Switch to `AgentExtensionV1`. See migration section.                                                                                             |
| WARN `Extension [X] called deprecated DefaultExtensionEndpoint#name()` | A caller is still on the legacy record. Follow the migration table — the WARN mentions the exact replacement.                                                                            |
| `/ext/{name}/{path}` returns 404                                       | Either the extension name is not declared under `extensions:` in `config.yml`, or the controller class could not be loaded (check the agent log for `Endpoint [{name}] failed to load`). |
| Changes to a redeployed JAR don't take effect                          | Classloader is fixed for the agent's lifetime. Restart the agent after replacing a JAR.                                                                                                  |
| Request parameter `@PathVariable id` is not bound                      | Build your JAR with the `-parameters` compiler flag, or declare the name explicitly: `@PathVariable("id")`.                                                                              |

## Versioning

The API is named `AgentExtensionV1` / `AgentExtensionContextV1` (with its nested
`AgentConfiguration` and `ConnectionProperties`) / `AgentWebhookV1` (with its nested
`WebhookResponse`, `RetryPolicy`, `WebhookDeliveryException`, `WebhookResponseException`) /
`AgentToolsV1`.

- `AgentExtensionV1`, `AgentExtensionContextV1`, and `AgentToolsV1` are **consumer-only** —
  customer code calls their methods but does not implement them (the
  implementation is supplied by the agent). Methods may be added to these
  interfaces without breaking customer compile or runtime, as long as the
  customer does not provide their own implementation.
- `AgentConfiguration` and `ConnectionProperties` extend `Map<String, Object>`;
  additional typed accessors may be added here in future iterations, source-
  and binary-compatible with existing calls.
- Incompatible changes will introduce a parallel `V2` family and keep `V1`
  running until a documented removal window.

If you write a hand-rolled implementation of `AgentExtensionV1`,
`AgentExtensionContextV1`, or `AgentToolsV1` for testing, prefer the harness in
`extension-test` over implementing the interfaces directly — the harness is kept in sync as
the interfaces evolve.
