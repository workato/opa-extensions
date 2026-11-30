# ConfigExtension

Reference extension for the Extension API's **configuration surface**. Reads
the same two values via four different paths and returns all four reads
side-by-side so a customer can see how `getProfileConfiguration()` /
`getConnectionProperties()` relate to the `@Value("${…}")` resolution that
Spring wires up on the controller.

The point is to show the **relationship between configuration sources** —
profile (static YAML) vs. connection (per-request header) — and the two
corresponding `@Value` access patterns (plain field vs. handler-method
parameter). Everything else in the repo demonstrates *behaviour* on top of
those sources; this extension demonstrates the sources themselves.

## The two sources

| Source         | Where it lives                                                                                                          | Who authors it                       | Lifetime               |
|----------------|-------------------------------------------------------------------------------------------------------------------------|--------------------------------------|------------------------|
| **Profile**    | `extensions.config` section of the agent's `config.yml`                                                                 | Agent operator (administrator-trust) | Static, loaded at boot |
| **Connection** | `X-Workato-Connection-Properties` HTTP header (base64-encoded JSON of the connection fields, injected by Workato Cloud) | Recipe author (caller-trust)         | Per request            |

This extension reads one key from each: `greeting` from the profile,
`username` from the connection.

## The four read paths

| Path                        | Code                                                               | Resolved when         | Sees                                             |
|-----------------------------|--------------------------------------------------------------------|-----------------------|--------------------------------------------------|
| `greetingFromProfileMap`    | `agent.getContext().getProfileConfiguration().get("greeting")`     | per request           | profile                                          |
| `greetingFromValue`         | `@Value("${greeting}") String greeting;` (plain field)             | once at bean creation | profile                                          |
| `usernameFromConnectionMap` | `agent.getContext().getConnectionProperties().get("username")`     | per request           | connection                                       |
| `usernameFromValue`         | `@Value("${username}") String username` (handler-method parameter) | per request           | profile + connection (profile wins on collision) |

Why the fourth path is a **method parameter**, not a field: fields are bound
once at bean creation, before any request arrives. A plain-field
`@Value("${username}")` would latch on the first request's value for the
lifetime of the singleton. Handler-method parameters are resolved per
request — the correct shape for anything connection-scoped. (The alternative
is a `Supplier<String>` field — see the Extension API Javadoc for the full
visibility matrix.)

## Extension API features demonstrated

| Feature                                                    | How                                                                                     |
|------------------------------------------------------------|-----------------------------------------------------------------------------------------|
| Autowiring `AgentExtensionV1`                              | `@Inject AgentExtensionV1 agent;`                                                       |
| `AgentExtensionContextV1.getProfileName()`                 | Returned as `profileName` in the response.                                              |
| `AgentExtensionContextV1.getProfileConfiguration()`        | Returned as `greetingFromProfileMap`.                                                   |
| `AgentExtensionContextV1.getConnectionProperties()`        | Returned as `usernameFromConnectionMap`.                                                |
| `ConnectionProperties.contentHash()`                       | Returned as `connectionContentHash` — stable SHA-256 of the current connection payload. |
| `@Value("${…}")` on a plain field (profile-only)           | `greetingFromValue`.                                                                    |
| `@Value("${…}")` on a handler-method parameter (both srcs) | `usernameFromValue`.                                                                    |
| YAML → config read via the context                         | `greeting` key loaded from `extensions.config` in the test fixture.                     |

## HTTP endpoints

Two endpoints, one per responsibility:

### `GET /ext/{profile}/show`

Returns both parameters, each via two different read paths, plus a per-action
`note` input echoed back verbatim. This is the main demo endpoint — the
thing a recipe actually calls.

| Query param | Required | Shape                                                                            |
|-------------|----------|----------------------------------------------------------------------------------|
| `note`      | no       | Arbitrary string. Echoed back under `note` in the response; absent → `"(none)"`. |

```json
{
  "profileName": "config",
  "greetingFromProfileMap": "Hello",
  "greetingFromValue": "Hello",
  "usernameFromConnectionMap": "Victor",
  "usernameFromValue": "Victor",
  "note": "hello from the recipe",
  "connectionContentHash": "<64-char lowercase hex SHA-256>"
}
```

Demonstrates three input scopes landing in the same response: profile
(`greeting`), connection (`username`), and per-action input (`note`).

### `GET /ext/{profile}/check`

Validates the current connection's `username`. This is the endpoint the
connector's `test:` lambda targets — a 200 means the Workato "Connect"
button turns green; a 400 is surfaced back to the UI as a readable message.

- `username.length() > 10` → `200 OK` with `{"ok": true, "usernameLength": <n>}`
- `username.length() <= 10` → `400 Bad Request` with `{"error": "Username must be longer than 10 characters (got <n>)"}`

**Access path.** `/check` reads `username` through
`agent.getContext().getConnectionProperties().get("username")` — the Map view
— to deliberately pair with `/show`, which reads the same key through
`@Value("${username:unset}")` on a handler-method parameter. So the extension
demonstrates both read paths for the same connection field, one per endpoint.

### Two-layer validation (why both client and server)

The connector and the extension check the same value against **different
thresholds** on purpose:

| Layer                            | Threshold     | Purpose                                                                                               |
|----------------------------------|---------------|-------------------------------------------------------------------------------------------------------|
| Client (`test:` in connector.rb) | `length > 5`  | Quick feedback: reject obviously-empty-ish values before an HTTP round trip.                          |
| Server (`/check` in extension)   | `length > 10` | Authoritative rule. Workato Cloud forwards connection fields verbatim; the agent owns the real check. |

The 6..10 "gap" is deliberate — it demonstrates the flow: a value that
passes the client's quick check still has to clear the server, and if the
server rejects it with HTTP 400 + `{"error": "..."}`, the connector's
`after_error_response` block extracts the `error` field and bubbles it up
to the UI so the recipe author sees the actual cause.

## Configuration

```yaml
extensions:
  config:
    controller: com.workato.agent.extension.demo.config.ConfigExtension
    greeting: Hello
```

- `greeting` (optional, defaults to `"unset"` on the plain-field `@Value`) —
  static profile text.

The `username` value is **not** configured in `config.yml`; it arrives per
request from the connection's fields (see the Ruby connector below).

## Workato connector

Companion Ruby connector: [`src/main/ruby/config/connector.rb`](../../../../../../../ruby/config/connector.rb).
Declares `profile` + `username` connection fields and exposes one action
(`show`) that hits `/show` and returns the agent's JSON verbatim. Workato
Cloud takes the `username` connection field, puts it into the
`X-Workato-Connection-Properties` header, and the agent's filter makes it
visible through both `getConnectionProperties()` and `@Value("${username}")`.

### Opt-in: `opa_extension: true` in the connection block

The `X-Workato-Connection-Properties` header is **not** sent automatically —
Workato Cloud only forwards a connection's fields to the on-prem agent when
the connector opts in by declaring `opa_extension: true` inside its
`connection:` block:

```ruby
connection: {
  opa_extension: true,   # ← required to receive the connection-properties header
  fields: [ ... ]
}
```

Without the flag the header is simply not sent, the agent sees an empty
`getConnectionProperties()` map, and any `@Value("${connection-field}")`
falls back to its default. This is a per-connector opt-in, not a per-request
one — set it once in the `connection:` hash and every request the connector
makes through the on-prem tunnel carries the header.

Every connector that talks to an agent extension that reads per-connection
fields **must** declare this flag; the three other connectors in this repo
(`security`, `ntlm`, `timer`) do not, because they carry per-request secrets
in bespoke headers (`X-Workato-NTLM-auth`, …) rather than through
`getConnectionProperties()`.
