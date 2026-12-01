/*
 * Copyright (c) 2026 Workato Inc. All rights reserved.
 */
package com.workato.agent.extension.demo.config;

import com.workato.agent.extension.api.AgentExtensionContextV1;
import com.workato.agent.extension.api.AgentExtensionContextV1.AgentConfiguration;
import com.workato.agent.extension.api.AgentExtensionContextV1.ConnectionProperties;
import com.workato.agent.extension.api.AgentExtensionV1;
import jakarta.inject.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reference extension for the Extension API's configuration surface. Reads the same two values
 * via four different paths and returns all four reads side-by-side so a customer can see how
 * {@code getProfileConfiguration()} / {@code getConnectionProperties()} relate to the
 * {@code @Value("${…}")} resolution that Spring wires up on the controller.
 *
 * <h2>The two sources</h2>
 * <ul>
 *   <li><b>Profile</b> — the YAML section under {@code extensions.config} in the agent's
 *       {@code config.yml}. Static (administrator-authored), loaded once at agent startup.
 *       This extension reads one key from it: {@code greeting}.</li>
 *   <li><b>Connection</b> — the connection-scoped properties carried on the
 *       {@code X-Workato-Connection-Properties} HTTP header (base64-encoded JSON that
 *       Workato Cloud injects per request from the connector's connection fields). Per-request,
 *       caller-authored. This extension reads one key from it: {@code username}.</li>
 * </ul>
 *
 * <h2>The four read paths</h2>
 * The response spells out every path explicitly so customers can compare them in one place:
 * <ul>
 *   <li>{@code greetingFromProfileMap} — {@code agent.getContext().getProfileConfiguration().get("greeting")}.
 *       The YAML view as a {@link Map}; useful when you need the whole section (iterate, stream,
 *       dynamic keys).</li>
 *   <li>{@code greetingFromValue} — plain-field {@code @Value("${greeting}")}. Resolved once at
 *       bean creation from the profile-only {@code PropertySource}. The right default for anything
 *       that comes exclusively from YAML.</li>
 *   <li>{@code usernameFromConnectionMap} — {@code agent.getContext().getConnectionProperties().get("username")}.
 *       The flattened per-request map; also exposes {@link ConnectionProperties#contentHash()} as
 *       a stable cache key.</li>
 *   <li>{@code usernameFromValue} — {@code @Value("${username}")} on a handler-method parameter.
 *       Resolved per request; sees both profile and connection sources (profile wins on
 *       collision — see the API Javadoc). A plain field would NOT work here because fields are
 *       bound once at bean creation, before any request exists.</li>
 * </ul>
 *
 * <h2>Configuration</h2>
 * <pre>{@code
 * extensions:
 *   config:
 *     controller: com.workato.agent.extension.demo.config.ConfigExtension
 *     greeting: Hello
 * }</pre>
 * <p>
 * The {@code username} value comes in with each request through the connection header — see the
 * companion Ruby connector in {@code src/main/ruby/config/connector.rb}.
 */
@RestController
public class ConfigExtension {

    private static final Logger log = LoggerFactory.getLogger(ConfigExtension.class);

    @Inject
    private AgentExtensionV1 agent;

    // Resolved once at bean creation from the profile-only PropertySource. Fine for the static
    // greeting; wrong shape for a per-request field like username. Default value "unset" keeps
    // bean creation from failing if an operator forgets to configure the key.
    @Value("${greeting:unset}")
    private String greetingFromValue;

    /**
     * Returns the {@code greeting} and {@code username} values read through all four access paths
     * side-by-side, plus the connection's SHA-256 {@code contentHash()} and an echo of the
     * per-call {@code note} query parameter. Used as the worked example for the four paths —
     * profile map vs. plain-field {@code @Value}; connection map vs. handler-method-parameter
     * {@code @Value}. See the class Javadoc above for which path gets what.
     *
     * <p>Query parameters: {@code ?note=<optional-string>}. Response fields:
     * {@code profileName}, {@code greetingFromProfileMap}, {@code greetingFromValue},
     * {@code usernameFromConnectionMap}, {@code usernameFromValue}, {@code note},
     * {@code connectionContentHash}.
     */
    @GetMapping("/show")
    public Map<String, Object> show(
            // Handler-method parameter @Value — resolved per request, sees both profile and
            // connection sources. This is the only way to pull a connection-scoped value into a
            // plain String; a field-level @Value on a singleton would latch the first request's
            // value for the lifetime of the bean.
            @Value("${username:unset}") String usernameFromValue,
            // Per-action input, supplied by the recipe. Arrives as a query-string parameter
            // (the Ruby connector's `show` action passes `input['note']` via `.params(...)`).
            // Optional — when the recipe does not send one, we echo back an explicit marker so
            // the response shape stays stable.
            @RequestParam(value = "note", required = false) String note) {

        AgentExtensionContextV1 ctx = agent.getContext();
        AgentConfiguration profile = ctx.getProfileConfiguration();
        ConnectionProperties connection = ctx.getConnectionProperties();

        String profileName = ctx.getProfileName();
        log.debug("[{}] /show: profile keys={}, connection keys={}, hash={}, note={}",
                profileName, profile.keySet(), connection.keySet(), connection.contentHash(), note);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("profileName", profileName);

        // Two reads of the SAME greeting value — one through the map view, one through @Value.
        out.put("greetingFromProfileMap", profile.get("greeting"));
        out.put("greetingFromValue", greetingFromValue);

        // Two reads of the SAME username value — one through the map view, one through @Value.
        out.put("usernameFromConnectionMap", connection.get("username"));
        out.put("usernameFromValue", usernameFromValue);

        // Per-action input echoed back verbatim — demonstrates that recipes can pass per-call
        // parameters alongside the profile- and connection-scoped configuration.
        out.put("note", note == null ? "(none)" : note);

        // Stable SHA-256 of the connection payload — good cache key when the extension derives
        // state from the current connection (negotiated HTTP client, schema, …).
        out.put("connectionContentHash", connection.contentHash());

        return out;
    }

    /**
     * Validates the current connection's {@code username}. The companion Ruby connector's
     * {@code test:} lambda targets this endpoint, so a failed check surfaces as a readable
     * message on the Workato "Connect" button rather than an opaque backend error.
     *
     * <p>The length threshold (strictly greater than 10) lives on the server intentionally:
     * Workato Cloud forwards the connection fields verbatim in the
     * {@code X-Workato-Connection-Properties} header, and the agent owns the authoritative
     * validation. The connector does its own quick-feedback check (strictly greater than 5) so
     * a plainly-short value never reaches the agent, but the server-side threshold is the
     * one recipes are actually held to.
     *
     * <p><b>Why the Map, not {@code @Value}.</b> This endpoint deliberately reads
     * {@code username} through {@link ConnectionProperties#get(Object)} rather than through
     * {@code @Value("${username:}")} on a method parameter — mirroring the two access paths
     * that {@link #show} already demonstrates. Keeping the access symmetrical across the two
     * endpoints is the pedagogical point of this demo. For validation specifically the Map
     * form also makes the "missing key vs. explicitly empty" distinction obvious at the call
     * site, which an {@code @Value} default value hides.
     */
    @GetMapping("/check")
    public Map<String, Object> check() {
        ConnectionProperties connection = agent.getContext().getConnectionProperties();
        Object raw = connection.get("username");
        String username = raw == null ? "" : raw.toString();
        int length = username.length();
        if (length <= 10) {
            throw new IllegalArgumentException(
                    "Username must be longer than 10 characters (got " + length + ")");
        }
        return Map.of("ok", true, "usernameLength", length);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException e) {
        // Shape matches what the connector's after_error_response expects:
        //   payload = parse_json(body); error(payload['error'].presence || …)
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("error", e.getMessage()));
    }
}
