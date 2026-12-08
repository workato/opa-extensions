# TimerExtension

Periodic webhook emitter. A Workato recipe subscribes with
`{message, period_seconds}`; the extension schedules a task that pushes
`{message, generated_at, tick, subscription_id, period_seconds}` back to the
recipe every N seconds through `AgentWebhookV1.send(...)`.

Exists purely to showcase the webhook half of the Extension API — the
`AgentWebhookV1` interface that was added in 34.0, together with the SDK's
`webhook_subscribe` / `webhook_notification` / `webhook_unsubscribe` trigger
contract.

> ⚠ **Single-node only — subscribe/unsubscribe is demonstrative.**
> Subscription state is an in-memory `ConcurrentHashMap` per JVM, so in an
> OPA agent group only the member that handled `webhook_subscribe` knows
> the subscription exists; ticks, events and `webhook_unsubscribe` on any
> other member are dropped. The **outbound** half — `AgentWebhookV1.send(...)`
> with its retry/dedup machinery — does not have this limitation; any
> group member can deliver. See the Extension API module's README
> ("subscribe/unsubscribe pattern") for the authoritative statement of
> this limitation and the recommended out-of-band subscription store.

## Extension API features demonstrated

| Feature                                             | How                                                                                                                                                                                                                                                                                                       |
|-----------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **`AgentWebhookV1.send(url, body, headers)`**       | The whole point of the demo. One call per tick — delivery, retries, and backoff are the API's job.                                                                                                                                                                                                        |
| Automatic retries + exponential backoff             | Configured per-profile under `extensions.timer.webhook:` in YAML (see **Configuration** below). We do not implement retry ourselves.                                                                                                                                                                      |
| Dedup header `X-Workato-Event-Id`                   | Fresh UUID per emission so Workato triggers drop at-least-once retries. See the parent README's "Dedup header on webhook delivery" pattern.                                                                                                                                                                |
| Jackson records with `@JsonProperty("snake_case")`  | All JSON boundaries — inbound request bodies, outbound response bodies, and the outbound webhook payload (`TimerEvent`) — go through typed records with explicit per-field annotations.                                                                                                                   |
| `webhook_subscribe` / `/unsubscribe` HTTP contract  | The three endpoints under `/webhook/*` implement the SDK contract. Subscription identity is an extension-generated UUID.                                                                                                                                                                                  |
| `@Value("${min-period-seconds:5}")`                 | Soft floor on the period, overridable from YAML — tests set it to `1` so the scheduler can tick inside a bounded wait.                                                                                                                                                                                    |
| `InitializingBean` + `DisposableBean` lifecycle     | Scheduler built in `afterPropertiesSet()`; `destroy()` cancels futures, shuts the executor down, awaits termination. Parent README's "InitializingBean + daemon scheduler" pattern applies verbatim.                                                                                                      |
| `scheduleWithFixedDelay` over `scheduleAtFixedRate` | `AgentWebhookV1.send` is **synchronous and blocks for the whole retry chain** (seconds, not millis). Fixed-rate would queue up back-to-back ticks on the single-threaded executor during a slow one; fixed-delay keeps a full `period_seconds` gap between the end of one tick and the start of the next. |
| Swallow + log in the scheduler thread               | A `RuntimeException` on a scheduled tick is caught, logged `WARN`, and the thread stays alive to run the next tick. Contrast with `/fire_now` which propagates the exception to the HTTP response — manual triggers want visible failures.                                                                |

## HTTP endpoints

All under `/ext/{profile}/webhook/*`.

| Method | Path           | Request                                                                    | Response                                                                                       |
|--------|----------------|----------------------------------------------------------------------------|------------------------------------------------------------------------------------------------|
| `GET`  | `/health`      | —                                                                          | `200 OK`                                                                                       |
| `POST` | `/subscribe`   | `{workato_webhook_url, recipe_id, connection_id, message, period_seconds}` | `200 {"id":"<uuid>"}` — or `400 {"error":"period_seconds must be >= <min>"}`                   |
| `POST` | `/unsubscribe` | `{recipe_id (= our UUID), connection_id}`                                  | `204 No Content`                                                                               |
| `POST` | `/fire_now`    | `{subscription_id}`                                                        | `200 {"delivered": <bool>, "status_code": <int>}` or `404 {"error":"unknown subscription_id"}` |

Outbound tick payload — the body `AgentWebhookV1.send(...)` POSTs to
`workato_webhook_url`:

```json
{
  "message": "<as supplied at subscribe>",
  "generated_at": "2026-10-19T14:03:21.337Z",
  "tick": 1,
  "subscription_id": "<uuid>",
  "period_seconds": 10
}
```

## Configuration

Only `controller:` is required. Everything else is optional — the extension
runs out of the box with the YAML snippet below:

```yaml
extensions:
  timer:
    controller: com.workato.agent.extension.demo.timer.TimerExtension
```

Full configuration surface, every key shown with its default:

```yaml
extensions:
  timer:
    controller: com.workato.agent.extension.demo.timer.TimerExtension

    # Optional — soft floor on period_seconds a recipe may request.
    # Default: 5. Tests lower it to 1 so the scheduler can tick inside a
    # bounded wait.
    min-period-seconds: 5

    # Optional — per-profile override of the retry policy
    # AgentWebhookV1.send(...) uses. Omitting the whole `webhook:` block
    # leaves every key at its default (5 attempts, 1s → 2s → 4s → 8s backoff,
    # no jitter, 30 s per-attempt timeout, 1 MB response cap). Individual
    # keys inside the block are also optional — a typo on one key logs a
    # WARN and falls back to the default for *that key only*, the profile
    # still loads.
    webhook:
      retries: 5                   # default 5
      initial-delay-ms: 1000       # default 1000
      multiplier: 2.0              # default 2.0
      max-delay-ms: 30000          # default 30000
      jitter-factor: 0.0           # default 0.0, max 1.0
      timeout-ms: 30000            # default 30000
      response-cap-bytes: 1048576  # default 1 MB
```

- `min-period-seconds` — rejects `/subscribe` calls with a smaller
  `period_seconds`. Keeps a demo from DoS-ing the recipe.
- `webhook:` — read by the agent's `AgentWebhookV1` implementation, not
  by our code. See the Extension API module's README ("Configuration via
  YAML") for the full retry/backoff policy semantics.

## Workato connector

Companion Ruby connector: [`src/main/ruby/timer/connector.rb`](../../../../../../../ruby/timer/connector.rb).
Exposes the trigger `tick` (full `webhook_subscribe` / `_notification` /
`_unsubscribe` lambdas) and an `fire_now` action for one-shot delivery. The
connector caches `connection_id` inside the subscribe-output hash so
`webhook_unsubscribe` — which the SDK calls with only that hash, no
connection — can rebuild the unsubscribe body without a side-channel lookup.
