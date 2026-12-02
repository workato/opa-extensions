package com.workato.agent.extension.demo.timer;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.workato.agent.extension.api.AgentExtensionV1;
import com.workato.agent.extension.api.AgentWebhookV1.WebhookResponse;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reference extension demonstrating the webhook-emission side of {@link AgentWebhookV1}.
 * Implements the {@code webhook_subscribe} / {@code webhook_unsubscribe} HTTP contract the
 * Workato SDK uses for webhook-proxy connectors, plus a {@code /fire_now} endpoint for
 * manual delivery and a {@code /health} probe for the connector's {@code test:} lambda.
 *
 * <p><b>Subscription model.</b> A {@code POST /webhook/subscribe} starts a periodic
 * {@link #emit(Subscription)} loop that POSTs a {@link TimerEvent} to the recipe's
 * {@code workato_webhook_url} every {@code period_seconds}. The subscription is identified
 * by an extension-generated UUID returned to the SDK as {@code {"id": "<uuid>"}} — the
 * SDK echoes that same id back as {@code recipe_id} on unsubscribe (see the API README's
 * subscribe/unsubscribe pattern for the full contract).
 *
 * <p><b>Single-node only — legacy pattern.</b> The active-subscriptions map is in-memory
 * per JVM, so this extension only works as a single-agent deployment. OPA agent groups
 * would lose subscriptions registered on one node to deliveries picked up by another. See
 * the warning in the API README's {@code subscribe/unsubscribe pattern} section for the
 * background and the recommended out-of-band subscription store.
 *
 * <p><b>Resource lifecycle.</b> The background {@link ScheduledExecutorService} is created
 * once in {@link #afterPropertiesSet()} (after {@code @Value} injection) and shut down
 * cleanly in {@link #destroy()}. Scheduled deliveries run on a single daemon thread named
 * {@code "timer-ext"} so they never block JVM shutdown.
 *
 * <p><b>Delivery semantics.</b> Every {@code send(...)} goes through {@code agent.webhook()}
 * with the profile's effective {@link AgentWebhookV1.RetryPolicy}
 * (customisable via the profile's {@code webhook:} YAML section). The
 * {@link #HEADER_EVENT_ID} header carries a fresh UUID per emission so Workato triggers
 * can drop duplicate deliveries (the API's at-least-once contract may produce them).
 */
@RestController
@RequestMapping("/webhook")
public class TimerExtension implements InitializingBean, DisposableBean {

    /**
     * Downstream dedup key — Workato triggers use it to drop duplicate deliveries on their
     * side. A fresh UUID is generated per emission in {@link #emit(Subscription)}, so a
     * retried delivery (the API is at-least-once) carries the same ID as the first attempt.
     */
    static final String HEADER_EVENT_ID = "X-Workato-Event-Id";
    private static final Logger log = LoggerFactory.getLogger(TimerExtension.class);
    private final ConcurrentHashMap<String, Subscription> active = new ConcurrentHashMap<>();

    @Autowired
    private AgentExtensionV1 agent;

    @Value("${min-period-seconds:5}")
    private int minPeriodSeconds;

    private String profile;
    private ScheduledExecutorService scheduler;

    /**
     * Resolves the extension profile name and builds the single-threaded daemon
     * {@link ScheduledExecutorService} that drives every subscription's periodic
     * emission. Called once per bean instance by Spring after {@code @Value} /
     * {@code @Autowired} injection completes. The thread is named {@code "timer-ext"}
     * for log legibility and marked daemon so it does not block JVM shutdown.
     */
    @Override
    public void afterPropertiesSet() {
        this.profile = agent.getContext().getProfileName();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "timer-ext");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * Liveness probe. Returns a tiny JSON body so Workato connector test lambdas can assert on a
     * concrete success shape (`{"ok": true}`) rather than on the ambiguous empty-body / nil-parse
     * behaviour of the SDK. Side-effect-free; safe to hit repeatedly.
     */
    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("ok", true);
    }

    /**
     * Registers a new webhook subscription. Called by the connector's
     * {@code webhook_subscribe} lambda when a recipe starts. Validates inputs, generates a
     * fresh subscription UUID, schedules the periodic {@link #emit(Subscription)} loop at
     * {@code period_seconds} intervals, and registers the subscription in the
     * {@link #active} map.
     *
     * <p>Returns {@code {"id": "<uuid>"}} — the SDK echoes this string back as
     * {@code recipe_id} on the matching {@code /unsubscribe} call.
     *
     * @throws BadRequestException when {@code message} is blank, {@code workato_webhook_url}
     *                             is blank, or {@code period_seconds} is {@code null} or
     *                             less than the configured {@code min-period-seconds:}
     *                             (default 5). Caught by
     *                             {@link #handleBadRequest(BadRequestException)}.
     */
    @PostMapping("/subscribe")
    public SubscribeResponse subscribe(@RequestBody SubscribeRequest req) {
        if (StringUtils.isBlank(req.message())) {
            throw new BadRequestException("message must not be blank");
        }
        if (StringUtils.isBlank(req.workatoWebhookUrl())) {
            throw new BadRequestException("workato_webhook_url must not be blank");
        }
        if (req.periodSeconds() == null || req.periodSeconds() < minPeriodSeconds) {
            throw new BadRequestException("period_seconds must be >= " + minPeriodSeconds);
        }
        String id = UUID.randomUUID().toString();
        Subscription sub = new Subscription(id, req.workatoWebhookUrl(), req.message(), req.periodSeconds());
        // Schedule and set `sub.future` BEFORE publishing to `active`, so any
        // concurrent /unsubscribe that finds the subscription is guaranteed to
        // see a non-null future to cancel.
        sub.future = scheduler.scheduleWithFixedDelay(
                () -> deliver(sub),
                req.periodSeconds(), req.periodSeconds(), TimeUnit.SECONDS);
        active.put(id, sub);
        log.info("[{}] subscribed id={}, period={}s, url={}",
                profile, id, req.periodSeconds(), req.workatoWebhookUrl());
        return new SubscribeResponse(id);
    }

    /**
     * Cancels an existing subscription. Idempotent — unsubscribing an unknown
     * {@code subscription_id} is a no-op (no exception) because the connector's
     * {@code webhook_unsubscribe} lambda may fire multiple times for the same recipe.
     * Returns HTTP 204 with no body.
     */
    @PostMapping("/unsubscribe")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unsubscribe(@RequestBody UnsubscribeRequest req) {
        Subscription sub = active.remove(req.subscriptionId());
        if (sub != null) {
            sub.future.cancel(false);
        }
        log.info("[{}] unsubscribed id={}", profile, req.subscriptionId());
    }

    /**
     * Manual trigger — emits one webhook immediately for the given subscription without
     * waiting for the next scheduled tick. Useful for testing a webhook recipe without
     * waiting out the subscription's period. Unlike the scheduled path
     * ({@link #deliver(Subscription)}), exceptions are NOT swallowed — a failed delivery
     * surfaces to the caller so manual tests can see the problem.
     *
     * <p>Returns {@code {"delivered": <boolean>, "status_code": <int>}}.
     *
     * @throws NotFoundException when {@code subscription_id} does not match any active
     *                           subscription — surfaces as HTTP 404 via
     *                           {@link #handleNotFound(NotFoundException)}.
     */
    @PostMapping("/fire_now")
    public FireNowResponse fireNow(@RequestBody FireNowRequest req) {
        Subscription sub = active.get(req.subscriptionId());
        if (sub == null) {
            throw new NotFoundException("unknown subscription_id: " + req.subscriptionId());
        }
        WebhookResponse resp = emit(sub);
        return new FireNowResponse(resp.isSuccessful(), resp.statusCode());
    }

    /**
     * Scheduled-delivery wrapper. Calls {@link #emit(Subscription)} and <b>swallows any
     * {@link RuntimeException}</b> after logging at WARN — this is a load-bearing
     * scheduler-thread invariant: if we let the exception propagate,
     * {@link ScheduledExecutorService#scheduleWithFixedDelay} would silently cancel the
     * recurring task and the subscription would stop ticking without any visible signal.
     * Manual {@code /fire_now} ({@link #fireNow(FireNowRequest)}) deliberately bypasses
     * this wrapper so callers see the real failure.
     */
    private void deliver(Subscription sub) {
        try {
            emit(sub);
        } catch (RuntimeException e) {
            // Scheduler-thread invariant: swallow + log so the next tick still runs.
            // Manual `/fire_now` deliberately does NOT swallow — callers want visible failures.
            log.warn("[{}] scheduled delivery failed for sub={}: {}", profile, sub.id, e.toString());
        }
    }

    /**
     * Builds a {@link TimerEvent} with a fresh tick count + generation timestamp and POSTs
     * it to the subscription's {@code workato_webhook_url}. Attaches a fresh
     * {@value #HEADER_EVENT_ID} UUID per invocation so Workato triggers de-duplicate
     * retried deliveries (the at-least-once contract of {@link AgentWebhookV1#send}).
     * Returns the final {@link WebhookResponse} after the retry chain finishes.
     */
    private WebhookResponse emit(Subscription sub) {
        TimerEvent event = new TimerEvent(
                sub.message,
                Instant.now().toString(),
                sub.tick.incrementAndGet(),
                sub.id,
                sub.periodSeconds);
        return agent.webhook().send(sub.webhookUrl, event,
                Map.of(HEADER_EVENT_ID, List.of(UUID.randomUUID().toString())));
    }

    /**
     * Cleanup hook called by Spring when the extension unloads (agent shutdown or
     * extension re-register). Cancels every active subscription's {@code ScheduledFuture},
     * then {@link ScheduledExecutorService#shutdownNow() shuts down} the scheduler and
     * waits up to 2 seconds for its daemon thread to terminate. Re-interrupts the thread
     * on {@link InterruptedException} per JLS contract.
     */
    @Override
    public void destroy() {
        cancelAllSubscriptions();
        if (scheduler != null) {
            scheduler.shutdownNow();
            try {
                scheduler.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Cancels every active subscription without touching the scheduler lifecycle.
     * Used by tests to reset state between cases on a shared static harness.
     */
    void cancelAllSubscriptions() {
        active.values().forEach(s -> s.future.cancel(false));
        active.clear();
    }

    /**
     * Shapes {@link BadRequestException} into HTTP 400 +
     * {@code {"error": "<message>"}} — the shape the connector's
     * {@code after_error_response} lambda parses.
     */
    @ExceptionHandler(BadRequestException.class)
    public ResponseEntity<ErrorResponse> handleBadRequest(BadRequestException e) {
        return ResponseEntity.badRequest().body(new ErrorResponse(e.getMessage()));
    }

    /**
     * Shapes {@link NotFoundException} into HTTP 404 +
     * {@code {"error": "<message>"}}. Same shape contract as
     * {@link #handleBadRequest(BadRequestException)}.
     */
    @ExceptionHandler(NotFoundException.class)
    public ResponseEntity<ErrorResponse> handleNotFound(NotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ErrorResponse(e.getMessage()));
    }

    /**
     * Inbound body for {@code POST /webhook/subscribe}. Fields {@code workatoWebhookUrl},
     * {@code recipeId}, {@code connectionId} are populated by the Workato SDK's
     * {@code webhook_subscribe} lambda (first three are the SDK contract); {@code message}
     * and {@code periodSeconds} are the connector's per-action inputs. All fields serialise
     * as {@code snake_case} per the Workato JSON contract.
     */
    public record SubscribeRequest(
            @JsonProperty("workato_webhook_url") String workatoWebhookUrl,
            @JsonProperty("recipe_id") String recipeId,
            @JsonProperty("connection_id") String connectionId,
            @JsonProperty("message") String message,
            @JsonProperty("period_seconds") Integer periodSeconds) {
    }

    /**
     * Inbound body for {@code POST /webhook/unsubscribe}. {@code subscriptionId} carries
     * the UUID this extension returned from the matching {@code /subscribe} as
     * {@code {"id": …}} — the SDK echoes it back here as {@code recipe_id}, which is why
     * the JSON field name is {@code subscription_id} but the SDK fills it from the stored
     * subscribe-output id.
     */
    public record UnsubscribeRequest(
            @JsonProperty("subscription_id") String subscriptionId,
            @JsonProperty("connection_id") String connectionId) {
    }

    /**
     * Inbound body for {@code POST /webhook/fire_now} — carries just the subscription id
     * to trigger an immediate delivery outside the scheduled tick.
     */
    public record FireNowRequest(
            @JsonProperty("subscription_id") String subscriptionId) {
    }

    /**
     * Response body for {@code POST /webhook/subscribe}. {@code id} is an
     * extension-generated UUID string; the SDK stores it under
     * {@code webhook_subscribe_output['id']} and echoes it back as the subscription id on
     * the matching {@code /unsubscribe}.
     */
    public record SubscribeResponse(@JsonProperty("id") String id) {
    }

    /**
     * Response body for {@code POST /webhook/fire_now}. {@code delivered} is the
     * {@link WebhookResponse#isSuccessful()} verdict (2xx); {@code statusCode} is the final
     * HTTP status after the retry chain.
     */
    public record FireNowResponse(
            @JsonProperty("delivered") boolean delivered,
            @JsonProperty("status_code") int statusCode) {
    }

    /**
     * Shared 4xx response body — matches the {@code {"error": "<message>"}} shape the
     * connector's {@code after_error_response} lambda parses.
     */
    public record ErrorResponse(@JsonProperty("error") String error) {
    }

    /**
     * The event payload delivered to the recipe's {@code workato_webhook_url} every
     * scheduled tick. {@code tick} increments per subscription (starting at 1) so the
     * recipe can detect missed deliveries; {@code generatedAt} is ISO-8601 instant;
     * {@code subscriptionId} + {@code periodSeconds} echo the subscription this event came
     * from.
     */
    public record TimerEvent(
            @JsonProperty("message") String message,
            @JsonProperty("generated_at") String generatedAt,
            @JsonProperty("tick") long tick,
            @JsonProperty("subscription_id") String subscriptionId,
            @JsonProperty("period_seconds") int periodSeconds) {
    }

    private static final class Subscription {
        final String id;
        final String webhookUrl;
        final String message;
        final int periodSeconds;
        final AtomicLong tick = new AtomicLong(0);
        volatile ScheduledFuture<?> future;

        Subscription(String id, String webhookUrl, String message, int periodSeconds) {
            this.id = id;
            this.webhookUrl = webhookUrl;
            this.message = message;
            this.periodSeconds = periodSeconds;
        }
    }

    private static final class BadRequestException extends RuntimeException {
        BadRequestException(String message) {
            super(message);
        }
    }

    private static final class NotFoundException extends RuntimeException {
        NotFoundException(String message) {
            super(message);
        }
    }
}
