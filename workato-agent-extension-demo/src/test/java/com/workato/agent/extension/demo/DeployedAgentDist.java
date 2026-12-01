package com.workato.agent.extension.demo;

import com.workato.agent.extension.test.DeployedAgentLauncher;
import com.workato.agent.extension.test.DeployedAgentLauncher.RunningAgent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;

@DisabledIf(value = "isRunningOnGitHub",
        disabledReason = "Needs a locally deployed+activated agent at AGENT_DIST; skipped on CI.")
public class DeployedAgentDist {

    public static final Path AGENT_DIST = Paths.get("/Users/krocodl/Apps/OPA-DynEnv-69141");

    public static final Duration GATEWAY_CONNECT_TIMEOUT = Duration.ofSeconds(60);

    public static boolean isRunningOnGitHub() {
        return "true".equals(System.getenv("GITHUB_ACTIONS"));
    }

    /**
     * Boots the agent sitting at {@link #AGENT_DIST} as-is — no extension declared, no
     * properties injected, no local-access port opened. Relies entirely on the dist's own
     * {@code conf/config.yml}, so whichever extensions are already configured there get
     * loaded exactly as production would load them. Waits for the gateway-connected marker,
     * then blocks so a developer can trigger real recipes against the live agent.
     */
    @Test
    void launchesPreinstalledAgentAndKeepsItConnected() throws Exception {
        try (RunningAgent agent = DeployedAgentLauncher.create("preinstalled", AGENT_DIST).start()) {
            agent.awaitGatewayConnectedAndKeepAlive(GATEWAY_CONNECT_TIMEOUT);
        }
    }
}
