# Extension API Module — Maintainer Notes

Public API that customer-developed agent extensions compile against. Types in
`com.workato.agent.extension.api`; Javadoc on each interface is the detailed
reference. This file captures only what cannot be derived from reading the
code.

> **For the full picture — API reference, migration from legacy types,
> `@Value` idioms, webhook retry/YAML configuration, troubleshooting —
> read [`README.md`](README.md) next to this file.** This document is
> deliberately terse: it lists only the invariants and rejected
> alternatives a maintainer needs when changing the API. If something
> looks under-explained here, the README expands on it.

## Keep companion artifacts in sync (BLOCKING)

Any change to a public type here — new interface, renamed method, added
parameter, changed contract, new deprecation — **must** land in the same PR
as updates to all of:

1. **`README.md` next to this file** — API Reference section, migration
   table if the mapping changes, troubleshooting if a new failure mode
   becomes customer-visible, versioning note on V2 / removal windows.
2. **`workato-agent-extension-test`** — the harness-side fakes:
    - `FakeAgentExtension.java` and siblings must implement the new / renamed
      method and honour the new contract (e.g., unmodifiable guarantees).
    - `AgentExtensionHarness.java` must register any new autowire-visible bean
      so customer tests see the same bean graph as production.
    - Pin the new behaviour with a test under `src/test/java/.../*Test.java`.
    - Mirror the change in that module's `README.md` + `CLAUDE.md`.
3. **For `AgentWebhookV1` behavioural changes only** — update
   `WebhookApiProductionParityTest` in
   `modules/agent-launcher/src/test/java/com/workato/agent/extension/` of
   the OPA repo. That test is the executable guarantee that
   `FakeAgentWebhookV1` and the production `AgentWebhookV1Impl` stay
   observably identical. A silent drift between them means extensions pass
   harness tests and fail production (or vice versa).

A PR that extends `AgentExtensionV1`, `AgentExtensionContextV1` (incl. nested
`AgentConfiguration` / `ConnectionProperties`), `AgentWebhookV1` (incl.
nested `WebhookResponse` / `RetryPolicy` / `WebhookDeliveryException` /
`WebhookResponseException`), `AgentToolsV1`, or `package-info.java` without
the matching test-side updates is incomplete.

## No agent dependencies

This module must NOT declare `project(":...")` on any other agent module.
External libraries are allowed only when the hosting Spring environment is
guaranteed to provide them at runtime.

Current state: zero mandatory runtime dependencies. **Jackson databind is
`compileOnly`** — used as the return type of `AgentToolsV1.objectMapper()`
and the parameter type of `WebhookResponse.as(Class<T>, ObjectMapper)`. The
API module itself never instantiates an `ObjectMapper`; the mapper is always
supplied by the agent (via `AgentToolsV1`) or by the caller.

Any **non-compileOnly** runtime dependency added here is a breaking change
for every existing extension JAR classloader.

## Load-bearing design decisions

### `webhook()` and `getTools()` are abstract, not `default`

V1 has not reached its customer-visible release. Forcing both known
implementations (`AgentExtensionV1Impl` in agent-core, `FakeAgentExtension`
in extension-test) to supply both methods keeps them in lockstep and
prevents customers from hand-rolling a half-built fake in a test.

### `getAllConfigurations()` was dropped before release (security)

An earlier draft exposed every loaded extension's YAML section. In
multi-tenant deployments with extensions from different third parties, one
compromised extension could exfiltrate every other extension's YAML —
including secrets. V1 therefore limits each context to its own profile.

**Partial mitigation, not full isolation.** Extensions still share a Spring
parent context with agent internals and can reach other beans by
autowiring (e.g., read `ServerConfig` directly). True cross-extension
isolation requires restricting the per-endpoint Spring context's bean
visibility; out of scope for V1 and must be in place before any
"all extensions" accessor is reconsidered. **Do not add such an accessor
without the isolation work landing first.**

### `@Value` visibility matrix

| Site                                   | Sees profile | Sees connection |
|----------------------------------------|--------------|-----------------|
| Plain-type field (`String`, `int`, …)  | yes          | no              |
| `Supplier<T>` field                    | yes          | yes             |
| Handler-method parameter (plain)       | yes          | yes             |
| Handler-method parameter `Supplier<T>` | yes          | yes             |

Plain fields are bound once at bean creation, before any request arrives.
Connection payload logically belongs to the request, so plain-field binding
has the wrong lifecycle. `Supplier<T>` is the opt-in late-binding signal;
method parameters are naturally per-call.

Plain field against a connection-only key → bean creation fails with an
unresolvable-placeholder error. Deliberate: silent `null` / literal
`${key}` would ship a half-configured extension to prod.

Both `AgentExtensionV1Impl` and `FakeAgentExtension` must honour this
matrix identically. Pinned by `PlainFieldValueVisibilityTest`,
`SupplierValueControllerTest`, `MethodParamValueControllerTest` in
extension-test.

### Collision rule: profile wins on `@Value`

Profile properties are administrator-trust (in `config.yml`, only the agent
operator edits). Connection properties are caller-trust (arrive with a
request). Admin-sanctioned config must not be overrideable by the caller.

Behaviour on collision: `@Value` resolves to the **profile** value; an
`ERROR` entry names the shadowed connection key; the connection map
(`getConnectionProperties().get(k)`) still reports the connection value
verbatim — only the Spring-resolved `@Value` surface prefers the profile.
Pinned by `ConnectionPropertiesTest.ProfileWinsOnCollision`.

### `contentHash()` canonical form

SHA-256 over `key=value\n` lines sorted lexicographically by key, with
values coerced through `String.valueOf(...)`. Lowercase hex, 64 chars.
Empty map hashes the empty canonical form — not `null`, not a sentinel.

Documented as part of the public contract. Production impl and
`FakeAgentExtension` must produce bit-identical hashes for the same input;
cache keys computed in tests would otherwise fail to match production.

### `WebhookResponse.as(Class<T>, ObjectMapper)` — caller supplies the mapper

Rejected alternatives:

- **Static `MAPPER` on `WebhookResponse`** — bakes a Jackson configuration
  into the public contract. `new ObjectMapper()` as implicit default is
  wrong for any extension with timestamps or unknown-field tolerance.
- **Deserializer SAM as record component** — expands the record signature
  publicly (surfaces in `equals` / `hashCode` / accessors).

Recommended source for callers is `agent.getTools().objectMapper()` — the
agent's shared instance with its configured modules. Any locally-configured
mapper also works.

### `AgentToolsV1` as a bag (not direct accessors on `AgentExtensionV1`)

Keeps the `AgentExtensionV1` surface stable as the agent decides to expose
more infrastructure. Future candidates: HTTP client, scheduler, metrics
registry — new additions land on `AgentToolsV1` without touching every
extension's autowire site.

Returned instances are **references** to shared objects. Thread-safe per
library docs; extensions must not reconfigure in place (`registerModule`,
feature toggles leak into every other extension and the agent itself). Call
`ObjectMapper.copy()` first if local customisation is needed.

The extension-test fake constructs a fresh `JsonMapper.builder().build()`
(the agent's configuration is not available in a test fixture). If tool
surface grows to something that genuinely needs agent config, extend both
production and fake in the same PR.

### Deliberate V1 omissions

Candidates for V1.1 if customer feedback warrants — do not add
pre-emptively:

- `WebhookResponse.as(TypeReference<T>, ObjectMapper)` for generic
  deserialization. Workaround: `ObjectMapper#readValue(response.body(), typeRef)`.
- `send(WebhookRequest)` builder overload — the four-way positional ladder
  covers known use cases.
- Non-JSON content types / non-POST methods.
- HMAC signing, idempotency keys, batching, async acks.
- SSRF protection / URL allowlist.
- Automatic correlation ID / W3C traceparent injection (extensions set
  these themselves via the `headers` overloads).

## Relationship to legacy types

Two deprecated types remain in `agent-core` under `com.workato.agent.config`:

- `ExtensionEndpoint` — `@Deprecated(forRemoval = true)` interface,
  non-functional (no bean implements it).
- `DefaultExtensionEndpoint` — the `workatoEndpoint` record customers
  currently autowire. Deprecated accessors emit a WARN on each call.

This module does NOT replace, re-export, or duplicate those types — they
stay in `agent-core` for backward compatibility with already-built customer
JARs. New extensions use `AgentExtensionV1` (same data, no WARN noise).

## Relationship to agent-core

- `agent-core` consumes this module as a published artifact
  (`api 'com.workato.agent:workato-agent-extension-api:<version>'`).
- Implementation lives in `com.workato.agent.extension` inside `agent-core`
  (`AgentExtensionV1Impl`, `EndpointBeanRegistrar`).
- No code outside `com.workato.agent.extension` in `agent-core` should
  reference types from this module directly — this module is for customer
  code and the single implementation seam.
