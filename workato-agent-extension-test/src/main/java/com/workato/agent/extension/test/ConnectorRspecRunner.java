/*
 * Copyright (c) 2026 Workato Inc. All rights reserved.
 */
package com.workato.agent.extension.test;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Runs a Workato custom-connector RSpec suite from a JUnit test by forking
 * {@code bundle exec rspec} against {@code src/test/ruby/{connector}/}.
 *
 * <p>Point of existence: the whole Ruby-test suite for a connector runs as a
 * regular JUnit test. One {@code {Name}ConnectorRspecTest} per connector, each
 * calling {@link #runAndAssertPasses(String, String)}, replaces what used to
 * be per-connector Gradle Exec tasks (`:{name}Rspec`). The Java test is the
 * only entry point — both {@code ./gradlew {module}:test} and the IDE's JUnit
 * runner trigger the Ruby suite through it.
 *
 * <h2>Prerequisites</h2>
 * <ul>
 *     <li>Ruby 3.4+ reachable either via {@code ~/.asdf/installs/ruby/3.4.x/} (preferred —
 *         the shim path mirrors the Gradle wiring) or via a plain {@code bundle} on
 *         {@code PATH}.</li>
 *     <li>Gems installed. Run {@code ./gradlew :{module}:rubyBundleInstall} once (or
 *         {@code bundle install} inside {@code src/test/ruby/}) before the first run.</li>
 * </ul>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * class MyConnectorRspecTest {
 *     @Test
 *     void rspecSuitePasses() {
 *         ConnectorRspecRunner.runAndAssertPasses("my-connector", "my-extension-module");
 *     }
 * }
 * }</pre>
 *
 * <h2>Resolution matrix</h2>
 * <p>{@code bundle} is located via the same decision tree {@code build.gradle} uses:
 * <ol>
 *     <li>{@code $BUNDLE_BIN} if set and executable — explicit override / CI escape hatch.</li>
 *     <li>{@code ~/.asdf/shims/bundle} — only when a matching 3.4.x install exists under
 *         {@code ~/.asdf/installs/ruby/}; otherwise the shim fails with "no version set".
 *         The highest installed 3.4.x is pushed into the child process as
 *         {@code ASDF_RUBY_VERSION} so the shim resolves without a repo-level
 *         {@code .tool-versions} file.</li>
 *     <li>Plain {@code bundle} — resolved against {@code PATH} by the OS loader
 *         (rbenv, chruby, system Ruby, …).</li>
 * </ol>
 *
 * <p>The {@code src/test/ruby/{connector}/} directory is located by walking up from the
 * JUnit working directory. Both Gradle (CWD = module root) and typical IDE run-configs
 * (CWD = module or workspace root) land somewhere above the target. The optional
 * {@code moduleMarker} lets the walk also try {@code {ancestor}/{moduleMarker}/src/test/ruby/…},
 * which handles IDE configs that pin CWD to the workspace root even for sub-module tests.
 *
 * <h2>CI wiring</h2>
 * {@code ./gradlew {module}:test} runs the matching {@code {Name}ConnectorRspecTest}
 * like any other JUnit test, so no Ruby-specific Gradle task is required. The one
 * prerequisite is that gems must be installed before {@code bundle exec rspec} forks
 * — wire this with {@code test.dependsOn rubyBundleInstall} in the consuming
 * module's {@code build.gradle} (where {@code rubyBundleInstall} is an
 * {@code Exec}-type task that runs {@code bundle install} against the shared
 * {@code src/test/ruby/Gemfile}).
 */
public final class ConnectorRspecRunner {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(10);

    private ConnectorRspecRunner() {
    }

    /**
     * Zero-argument shortcut — both parameters are auto-detected from the calling
     * test class:
     * <ul>
     *     <li>{@code connectorSubdir} = the last segment of the caller's package name.
     *         For {@code com.workato.agent.extension.demo.config.ConfigConnectorRspecTest}
     *         this is {@code "config"}. Convention is enforced indirectly — if the
     *         detected name does not match any {@code src/test/ruby/<name>/} dir,
     *         {@link #run} fails at directory-resolution time with a clear message.</li>
     *     <li>{@code moduleMarker} = the directory name of the ancestor directory
     *         that owns a {@code build.gradle} / {@code build.gradle.kts}, walking up
     *         from the caller's code-source URL.</li>
     * </ul>
     *
     * <p>The caller is the first stack frame outside {@code ConnectorRspecRunner}
     * (the {@code @Test} method invoking this call). If either detection fails,
     * {@link IllegalStateException} is thrown with a message pointing at the
     * {@link #runAndAssertPasses(String)} or {@link #runAndAssertPasses(String, String)}
     * overload to use instead.
     */
    public static void runAndAssertPasses() {
        Class<?> caller = findCallerClass();
        runAndAssertPasses(detectConnectorSubdir(caller), detectModuleMarker(caller), DEFAULT_TIMEOUT);
    }

    /**
     * Shortcut for {@link #runAndAssertPasses(String, String)} that auto-detects
     * {@code moduleMarker} by walking up from the calling test class's code-source
     * URL until a sibling {@code build.gradle} / {@code build.gradle.kts} is found —
     * that directory is the Gradle module, and its name is the marker.
     *
     * <p>The caller is the first stack frame outside {@code ConnectorRspecRunner}.
     * Normally that is the {@code @Test} method invoking this call; if the detection
     * fails (class loaded from a jar with no filesystem code source, caller not
     * sitting inside a Gradle module, …), an {@link IllegalStateException} is
     * thrown with a message that tells the author to fall back to the explicit
     * {@link #runAndAssertPasses(String, String)} overload.
     */
    public static void runAndAssertPasses(String connectorSubdir) {
        runAndAssertPasses(connectorSubdir, detectModuleMarker(findCallerClass()), DEFAULT_TIMEOUT);
    }

    /**
     * Runs {@code bundle exec rspec} and fails the JUnit test with
     * {@link org.junit.jupiter.api.Assertions#assertEquals(int, int, String) assertEquals(0, exit, …)}
     * if the suite does not pass. Default timeout is 10 minutes.
     *
     * @param connectorSubdir the subdirectory under {@code src/test/ruby/} to {@code cd} into
     *                        — the subdirectory name (e.g. {@code "config"}, {@code "security"})
     * @param moduleMarker    the Gradle module's directory name (e.g.
     *                        {@code "workato-agent-extension-demo"}); used as a secondary hint
     *                        when walking up from CWD. Pass {@code null} to walk without the
     *                        module hint (works when CWD is already the module root), or use
     *                        {@link #runAndAssertPasses(String)} to let the runner detect it
     *                        from the caller's code source.
     */
    public static void runAndAssertPasses(String connectorSubdir, String moduleMarker) {
        runAndAssertPasses(connectorSubdir, moduleMarker, DEFAULT_TIMEOUT);
    }

    /**
     * {@link #runAndAssertPasses(String, String)} with an explicit timeout.
     *
     * @throws AssertionError if the process does not finish within {@code timeout}
     */
    public static void runAndAssertPasses(String connectorSubdir, String moduleMarker, Duration timeout) {
        int exit = run(connectorSubdir, moduleMarker, timeout);
        assertEquals(0, exit,
                "rspec exit code (0 = all passed). Check the inherited stdout above for failing"
                        + " examples. To iterate on one example: cd "
                        + (moduleMarker == null ? "" : moduleMarker + "/")
                        + "src/test/ruby/" + connectorSubdir + "/ && bundle exec rspec -e '…'");
    }

    /**
     * Forks {@code bundle exec rspec} and returns the exit code. Does not assert. Useful
     * when the caller wants to inspect the outcome manually (collect stats across multiple
     * suites, feed into a custom report, …).
     */
    public static int run(String connectorSubdir, String moduleMarker, Duration timeout) {
        if (connectorSubdir == null || connectorSubdir.isBlank()) {
            throw new IllegalArgumentException("connectorSubdir must not be blank");
        }
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be a positive duration");
        }
        Path rubyDir = resolveRubyDir(connectorSubdir, moduleMarker);
        String bundle = resolveBundleBin();
        Optional<String> asdfRuby = detectAsdfRuby34();

        ProcessBuilder pb = new ProcessBuilder(bundle, "exec", "rspec")
                .directory(rubyDir.toFile())
                .redirectErrorStream(true)
                .inheritIO();
        asdfRuby.ifPresent(v -> pb.environment().put("ASDF_RUBY_VERSION", v));

        Process process;
        try {
            process = pb.start();
        } catch (IOException e) {
            throw new IllegalStateException("Failed to launch `" + bundle + " exec rspec` in " + rubyDir
                    + ". Is " + bundle + " on PATH? See the runner's prerequisites section.", e);
        }
        boolean finished;
        try {
            finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for rspec", e);
        }
        if (!finished) {
            process.destroyForcibly();
            throw new AssertionError("`bundle exec rspec` did not finish within " + timeout
                    + " in " + rubyDir);
        }
        return process.exitValue();
    }

    private static Path resolveRubyDir(String connectorSubdir, String moduleMarker) {
        Path relative = Path.of("src", "test", "ruby", connectorSubdir);
        Path cwd = Path.of("").toAbsolutePath();
        for (Path dir = cwd; dir != null; dir = dir.getParent()) {
            Path direct = dir.resolve(relative);
            if (Files.isDirectory(direct)) {
                return direct;
            }
            if (moduleMarker != null && !moduleMarker.isBlank()) {
                Path viaModule = dir.resolve(moduleMarker).resolve(relative);
                if (Files.isDirectory(viaModule)) {
                    return viaModule;
                }
            }
        }
        throw new IllegalStateException("Could not locate " + relative + " walking up from " + cwd
                + (moduleMarker == null ? "" : " (also tried under ./" + moduleMarker + "/)")
                + ". Set the JUnit run configuration's working directory to the module root"
                + (moduleMarker == null ? "" : " (" + moduleMarker + ")") + " or the workspace root.");
    }

    private static String resolveBundleBin() {
        String override = System.getenv("BUNDLE_BIN");
        if (override != null && !override.isBlank() && Files.isExecutable(Path.of(override))) {
            return override;
        }
        if (detectAsdfRuby34().isPresent()) {
            Path shim = Path.of(System.getProperty("user.home"), ".asdf", "shims", "bundle");
            if (Files.isExecutable(shim)) {
                return shim.toString();
            }
        }
        return "bundle";
    }

    private static Optional<String> detectAsdfRuby34() {
        Path installsRoot = Path.of(System.getProperty("user.home"), ".asdf", "installs", "ruby");
        if (!Files.isDirectory(installsRoot)) {
            return Optional.empty();
        }
        try (Stream<Path> stream = Files.list(installsRoot)) {
            return stream
                    .map(p -> p.getFileName().toString())
                    .filter(name -> name.matches("3\\.4\\.\\d+"))
                    .max(ConnectorRspecRunner::compareSemver);
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static int compareSemver(String a, String b) {
        List<String> ap = List.of(a.split("\\."));
        List<String> bp = List.of(b.split("\\."));
        for (int i = 0; i < Math.min(ap.size(), bp.size()); i++) {
            int cmp = Integer.compare(Integer.parseInt(ap.get(i)), Integer.parseInt(bp.get(i)));
            if (cmp != 0) {
                return cmp;
            }
        }
        return Integer.compare(ap.size(), bp.size());
    }

    /**
     * Walks the thread stack and returns the first class that is not
     * {@code ConnectorRspecRunner} — normally the {@code @Test} method's declaring
     * class.
     */
    private static Class<?> findCallerClass() {
        return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                .walk(frames -> frames
                        .map(StackWalker.StackFrame::getDeclaringClass)
                        .filter(c -> c != ConnectorRspecRunner.class)
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException(
                                "Cannot detect caller class for auto-detection — "
                                        + "pass connectorSubdir / moduleMarker explicitly.")));
    }

    /**
     * Returns the last segment of {@code caller}'s package name — the convention
     * is that a {@code ConfigConnectorRspecTest} in package
     * {@code com.workato.agent.extension.demo.config} drives the suite under
     * {@code src/test/ruby/config/}.
     */
    private static String detectConnectorSubdir(Class<?> caller) {
        String pkg = caller.getPackageName();
        if (pkg.isEmpty()) {
            throw new IllegalStateException("Caller " + caller.getName()
                    + " is in the default package — cannot auto-detect connectorSubdir."
                    + " Pass it explicitly to runAndAssertPasses(subdir).");
        }
        int lastDot = pkg.lastIndexOf('.');
        return lastDot < 0 ? pkg : pkg.substring(lastDot + 1);
    }

    /**
     * Resolves {@code caller}'s on-disk code source and climbs ancestor
     * directories until a {@code build.gradle} / {@code build.gradle.kts} is
     * found. The matching directory's name is the Gradle module marker.
     */
    private static String detectModuleMarker(Class<?> caller) {
        CodeSource cs = caller.getProtectionDomain() == null
                ? null
                : caller.getProtectionDomain().getCodeSource();
        URL location = cs == null ? null : cs.getLocation();
        if (location == null) {
            throw new IllegalStateException("Caller " + caller.getName()
                    + " has no code-source URL — likely loaded from a dynamic classloader. "
                    + "Pass moduleMarker explicitly to runAndAssertPasses(subdir, marker).");
        }
        Path classSourcePath;
        try {
            classSourcePath = Path.of(location.toURI()).toAbsolutePath();
        } catch (URISyntaxException e) {
            throw new IllegalStateException("Caller code-source URL is not a valid file URI: "
                    + location + ". Pass moduleMarker explicitly.", e);
        }
        for (Path dir = classSourcePath; dir != null; dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("build.gradle"))
                    || Files.isRegularFile(dir.resolve("build.gradle.kts"))) {
                return dir.getFileName().toString();
            }
        }
        throw new IllegalStateException(
                "Could not locate a Gradle module root (no build.gradle / build.gradle.kts found"
                        + " walking up from " + classSourcePath + "). Pass moduleMarker"
                        + " explicitly to runAndAssertPasses(subdir, marker).");
    }
}
