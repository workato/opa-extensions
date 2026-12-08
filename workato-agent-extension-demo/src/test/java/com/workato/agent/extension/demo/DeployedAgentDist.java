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
 * deployed-dist path, the skip-gate predicate, and the two compile-time constants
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
 *   <li>{@link #SKIP_DEPLOYED_METHOD} / {@link #SKIP_DEPLOYED_REASON} —
 *       passed to {@code @DisabledIf(value = …, disabledReason = …)} on each test class.</li>
 *   <li>{@link #shouldSkipDeployedTest()} — the method the string constant above points at.</li>
 * </ul>
 * See {@code CLAUDE.md § Mandatory *ExtensionDeployedTest for every extension} for the full
 * convention. Customers adopting this helper into their own repo copy the file wholesale
 * and rename — the serialized-lambda self-check in the static initializer below catches any
 * method rename at class load.
 *
 * <p><b>Skip policy.</b> The class itself carries {@code @DisabledIf(...)} so even its own
 * lone {@link #launchesPreinstalledAgentAndKeepsItConnected()} test is auto-skipped on
 * GitHub Actions and during {@code ./gradlew test} runs. Run individually from the IDE when
 * a locally deployed+activated agent is available.
 */
@DisabledIf(value = DeployedAgentDist.SKIP_DEPLOYED_METHOD,
        disabledReason = DeployedAgentDist.SKIP_DEPLOYED_REASON)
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
     * reference ({@code DeployedAgentDist::shouldSkipDeployedTest}) via {@link SerializedLambda}
     * and throws {@link AssertionError} at class load if the two drift — so a refactoring
     * rename of {@link #shouldSkipDeployedTest()} fails loudly instead of silently skipping
     * nothing.
     */
    public static final String SKIP_DEPLOYED_METHOD =
            "com.workato.agent.extension.demo.DeployedAgentDist#shouldSkipDeployedTest";

    /**
     * Human-readable reason shown in JUnit's skip report when
     * {@link #shouldSkipDeployedTest()} returns {@code true}. Appears next to the test name
     * in IDE test tabs and in the Gradle test report.
     */
    public static final String SKIP_DEPLOYED_REASON =
            "Needs a locally deployed+activated agent; run manually from the IDE, not via ./gradlew test.";

    static {
        // Decode the method reference via SerializedLambda — no literal "shouldSkipDeployedTest" here;
        // IDE refactoring of the method rename updates the reference, and the compare below trips
        // if the constant above drifts out of sync.
        String expected = referenceToFullyQualifiedName(
                (SerializableBooleanSupplier) DeployedAgentDist::shouldSkipDeployedTest);
        if (!SKIP_DEPLOYED_METHOD.equals(expected)) {
            throw new AssertionError("SKIP_DEPLOYED_METHOD is '" + SKIP_DEPLOYED_METHOD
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
     * The predicate behind {@link #SKIP_DEPLOYED_METHOD}. Returns {@code true} when tests
     * should be skipped — either on GitHub Actions ({@code GITHUB_ACTIONS=true}) or during a
     * Gradle mass test run ({@code workato.skip.deployed=true}, set by the {@code test} task
     * in {@code build.gradle}). JUnit's {@code @DisabledIf} invokes this method reflectively;
     * code should not call it directly.
     *
     * <p>To run deployed tests locally, execute them <b>individually from the IDE</b> (the
     * JUnit runner does not set the system property). Do not use {@code ./gradlew test} — the
     * test task always sets the property and the tests will be reported as skipped.
     */
    public static boolean shouldSkipDeployedTest() {
        return "true".equals(System.getenv("GITHUB_ACTIONS"))
                || "true".equals(System.getProperty("workato.skip.deployed"));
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
