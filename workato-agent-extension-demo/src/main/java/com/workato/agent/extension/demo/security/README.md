# SecurityExtension

Simplest extension in the repo. One synchronous endpoint that takes a UTF-8
string from a Workato recipe, prefixes it with a secret the agent reads from
`config.yml`, and returns the SHA-256 digest.

The point is to show the **smallest possible shape** of an OPA extension — a
plain Spring `@RestController` that pulls one key out of its YAML profile and
answers one `POST`. Everything else in the project is built on this skeleton.

## Extension API features demonstrated

| Feature                                                 | How                                                                                                                             |
|---------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------|
| Autowiring `AgentExtensionV1`                           | `@Inject AgentExtensionV1 agent;` — jakarta.inject form, equivalent to Spring `@Autowired`.                                     |
| `AgentExtensionContextV1.getProfileName()`              | Used as a prefix in every log line so multi-profile agents are debuggable.                                                      |
| `AgentExtensionContextV1.getProfileConfiguration()`     | Reads the `signing-secret` key out of the profile's YAML map at request time (Map view of the section, not `@Value`).           |
| `@RestController` + `@PostMapping` + `@RequestBody Map` | Vanilla Spring MVC — no custom body deserialisation.                                                                            |
| Failing fast on missing config                          | `IllegalStateException` carrying the profile name — surfaces to the caller as HTTP 500 but with a message a human can act on.   |

## HTTP endpoints

### `GET /ext/{profile}/ping`

Cheap, side-effect-free health probe returning `{"ok": true}`. Target of the
connector's `test:` lambda so the "Connect" button does not exercise the
signing path.

### `POST /ext/{profile}/computeDigest`

```
Content-Type: application/json

{"payload": "<string>"}
```

Response:

```
200 OK
Content-Type: application/json

{"signature": "<64-char lowercase hex of SHA-256(secret || payload)>"}
```

## Configuration

```yaml
extensions:
  security:
    controller: com.workato.agent.extension.demo.security.SecurityExtension
    signing-secret: <any string>
```

- `signing-secret` (required, non-empty) — prepended to the payload before
  hashing. The key is `signing-secret:` rather than `secret:` because the
  literal `secret:` is a reserved agent-side key — see the parent README's
  "Do NOT use the YAML key `secret:`" section for the rationale.

## Workato connector

Companion Ruby connector: [`src/main/ruby/security/connector.rb`](../../../../../../../ruby/security/connector.rb).
It exposes one action (`sha256_digest`) that forwards `{payload}` to this
endpoint and surfaces the returned signature.
