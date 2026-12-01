package com.workato.agent.extension.demo.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.workato.agent.extension.demo.DeployedAgentDist;
import com.workato.agent.extension.test.DeployedAgentLauncher;
import com.workato.agent.extension.test.DeployedAgentLauncher.RunningAgent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs {@link ConfigExtension} inside the real on-prem agent via
 * {@link DeployedAgentLauncher}. Manual-only — see
 * {@code workato-agent-extension-test/README.md}, section
 * "Running against the real agent": each start() mutates process-global state
 * in the agent, so only one @Test method may run per JVM invocation.
 * Run one method at a time from the IDE.
 */
@DisabledIf(value = "com.workato.agent.extension.demo.DeployedAgentDist#isRunningOnGitHub",
        disabledReason = "Needs a locally deployed+activated agent at AGENT_DIST; skipped on CI.")
class ConfigExtensionDeployedTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static String connectionHeader(Map<String, Object> props) throws Exception {
        String json = MAPPER.writeValueAsString(props);
        return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void returnsBothValuesOverLocalHttp() throws Exception {
        try (RunningAgent agent = DeployedAgentLauncher.create("config", DeployedAgentDist.AGENT_DIST)
                .controllerClass(ConfigExtension.class)
                .property("greeting", "Hello")
                .openLocalAccess()
                .start()) {

            // Hand-craft the X-Workato-Connection-Properties header — in production Workato Cloud
            // injects it automatically from the connector's connection fields; from a direct
            // local-HTTP test we build the base64-encoded JSON ourselves.
            HttpRequest req = agent.requestFor(ConfigExtension::show)
                    .header("X-Workato-Connection-Properties",
                            connectionHeader(Map.of("username", "Victor")))
                    .GET()
                    .build();

            HttpResponse<String> res = agent.send(req);

            assertEquals(200, res.statusCode(), "body=" + res.body());
            Map<?, ?> body = MAPPER.readValue(res.body(), Map.class);
            assertEquals("config", body.get("profileName"));
            assertEquals("Hello", body.get("greetingFromProfileMap"));
            assertEquals("Hello", body.get("greetingFromValue"));
            assertEquals("Victor", body.get("usernameFromConnectionMap"));
            assertEquals("Victor", body.get("usernameFromValue"));
            assertTrue(((String) body.get("connectionContentHash")).matches("[0-9a-f]{64}"),
                    "unexpected hash: " + body.get("connectionContentHash"));
        }
    }

    @Test
    void connectsToWorkatoGateway() throws Exception {
        try (RunningAgent agent = DeployedAgentLauncher.create("config", DeployedAgentDist.AGENT_DIST)
                .controllerClass(ConfigExtension.class)
                .property("greeting", "Hello")
                // No .openLocalAccess(...) → full gateway mode.
                .start()) {

            agent.awaitGatewayConnectedAndKeepAlive(DeployedAgentDist.GATEWAY_CONNECT_TIMEOUT);
        }
    }
}
