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

/**
 * Shared test helper for every {@code *ExtensionDeployedTest} in this module. Holds the
 * deployed-dist path, the CI-gate predicate, and the two compile-time constants
 * {@code @DisabledIf} needs — one source of truth so a rename of the gate method or a move
 * of the dist on disk touches exactly one place.
 *
 * <p><b>Shape required by the per-extension tests</b> — the companion
 * {@code *ExtensionDeployedTest} classes reference every public field/method here, so the
 * four surface pieces below are load-bearing:
 * <ul>
 *   <li>{@link #AGENT_DIST} — deployed+activated agent root (per-machine path).</li>
 *   <li>{@link #GATEWAY_CONNECT_TIMEOUT} — budget for
 *       {@code awaitGatewayConnected(...)}.</li>
 *   <li>{@link #IS_RUNNING_ON_GITHUB_METHOD} / {@link #DISABLED_ON_GITHUB_REASON} —
 *       passed to {@code @DisabledIf(value = …, disabledReason = …)} on each test class.</li>
 *   <li>{@link #isRunningOnGitHub()} — the method the string constant above points at.</li>
 * </ul>
 * See {@code CLAUDE.md § Mandatory *ExtensionDeployedTest for every extension} for the full
 * convention. Customers adopting this helper into their own repo copy the file wholesale
 * and rename — the serialized-lambda self-check in the static initializer below catches any
 * method rename at class load.
 *
 * <p><b>CI gating.</b> The class itself carries {@code @DisabledIf(...)} so even its own
 * lone {@link #launchesPreinstalledAgentAndKeepsItConnected()} test is auto-skipped on
 * GitHub Actions. Developers running locally against their deployed dist see the tests
 * run; CI sees them skipped with the reason string above.
 */
@DisabledIf(value = DeployedAgentDist.IS_RUNNING_ON_GITHUB_METHOD,
        disabledReason = DeployedAgentDist.DISABLED_ON_GITHUB_REASON)
public class DeployedAgentDist {

    /**
     * Filesystem path to the deployed + activated OPA agent distribution the
     * {@code *ExtensionDeployedTest} suites launch. Per-machine — change this when moving
     * the dist, or override by shadowing this constant in a subclass if several dists
     * coexist on one machine.
     */
    public static final Path AGENT_DIST = Paths.get("/Users/krocodl/Apps/OPA-DynEnv-69141");

    /**
     * How long {@code RunningAgent.awaitGatewayConnected(...)} /
     * {@code awaitGatewayConnectedAndKeepAlive(...)} should wait for the agent's
     * {@code "Connected to gateway"} marker before failing the test. Tune up if your
     * network / mTLS handshake is slow; down if you want tests to fail-fast.
     */
    public static final Duration GATEWAY_CONNECT_TIMEOUT = Duration.ofSeconds(60);

    /**
     * Fully-qualified {@code Class#method} reference the {@code @DisabledIf(value = ...)}
     * annotation on every {@code *ExtensionDeployedTest} points at. Compile-time constant
     * because annotation attribute values must be constant expressions — a static-method
     * reference is not usable directly.
     *
     * <p>The static initializer below rebuilds the same string from an actual method
     * reference ({@code DeployedAgentDist::isRunningOnGitHub}) via {@link SerializedLambda}
     * and throws {@link AssertionError} at class load if the two drift — so a refactoring
     * rename of {@link #isRunningOnGitHub()} fails loudly instead of silently disabling
     * nothing on CI.
     */
    public static final String IS_RUNNING_ON_GITHUB_METHOD =
            "com.workato.agent.extension.demo.DeployedAgentDist#isRunningOnGitHub";

    /**
     * Human-readable reason shown in JUnit's skip report when
     * {@link #isRunningOnGitHub()} returns {@code true}. Appears next to the test name in
     * IDE test tabs and in the Gradle test report.
     */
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

    /**
     * The predicate behind {@link #IS_RUNNING_ON_GITHUB_METHOD}. Returns {@code true} when
     * the {@code GITHUB_ACTIONS} environment variable is the literal string {@code "true"}
     * — set by every GitHub Actions runner. JUnit's {@code @DisabledIf} invokes this
     * method reflectively; code should not call it directly.
     */
    public static boolean isRunningOnGitHub() {
        return "true".equals(System.getenv("GITHUB_ACTIONS"));
    }

    /**
     * Boots the agent sitting at {@link #AGENT_DIST} as-is — no extension declared, no
     * properties injected, no local-access port opened. Relies entirely on the dist's own
     * {@code conf/config.yml}, so whichever extensions are already configured there get
     * loaded exactly as production would load them. Waits for the gateway-connected marker,
     * then blocks so a developer can trigger real recipes against the live agent.
     *
     * <p>Unlike the per-extension {@code *ExtensionDeployedTest} suites (which inject the
     * extension's controller class and merge a profile into the dist's config), this is
     * the "bare-boot" smoke test — proves the activated dist comes online against the
     * Workato gateway without any extension wiring from this module.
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
