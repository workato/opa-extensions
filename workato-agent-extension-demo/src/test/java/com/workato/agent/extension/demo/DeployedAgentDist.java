package com.workato.agent.extension.demo;

import com.workato.agent.extension.test.DeployedAgentLauncher;
import com.workato.agent.extension.test.DeployedAgentLauncher.RunningAgent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;

import java.io.Serializable;
import java.lang.invoke.SerializedLambda;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;

@DisabledIf(value = DeployedAgentDist.IS_RUNNING_ON_GITHUB_METHOD,
        disabledReason = DeployedAgentDist.DISABLED_ON_GITHUB_REASON)
public class DeployedAgentDist {

    public static final Path AGENT_DIST = Paths.get("/Users/krocodl/Apps/OPA-DynEnv-69141");

    public static final Duration GATEWAY_CONNECT_TIMEOUT = Duration.ofSeconds(60);

    // Compile-time constants — @DisabledIf.value / disabledReason only accept those. The
    // static block below verifies the class/method reference against reflection, so a rename
    // of either the class or the method fails class load instead of silently disabling nothing.
    public static final String IS_RUNNING_ON_GITHUB_METHOD =
            "com.workato.agent.extension.demo.DeployedAgentDist#isRunningOnGitHub";

    public static final String DISABLED_ON_GITHUB_REASON =
            "Needs a locally deployed+activated agent at AGENT_DIST; skipped on CI.";

    static {
        // Decode the method reference via SerializedLambda — no literal "isRunningOnGitHub" here;
        // IDE refactoring of the method rename updates the reference, and the compare below trips
        // if the constant above drifts out of sync.
        String expected = referenceToFullyQualifiedName(
                (SerializableBooleanSupplier) DeployedAgentDist::isRunningOnGitHub);
        if (!IS_RUNNING_ON_GITHUB_METHOD.equals(expected)) {
            throw new AssertionError("IS_RUNNING_ON_GITHUB_METHOD is '" + IS_RUNNING_ON_GITHUB_METHOD
                    + "' but the method reference resolves to '" + expected + "' — update the constant.");
        }
    }

    private static String referenceToFullyQualifiedName(SerializableBooleanSupplier ref) {
        try {
            Method writeReplace = ref.getClass().getDeclaredMethod("writeReplace");
            writeReplace.setAccessible(true);
            SerializedLambda sl = (SerializedLambda) writeReplace.invoke(ref);
            return sl.getImplClass().replace('/', '.') + "#" + sl.getImplMethodName();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Failed to decode SerializedLambda for method reference", e);
        }
    }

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

    @FunctionalInterface
    private interface SerializableBooleanSupplier extends Serializable {
        @SuppressWarnings("unused")
        boolean getAsBoolean();
    }
}
