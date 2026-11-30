/*
 * Copyright (c) 2026 Workato Inc. All rights reserved.
 */
package com.workato.agent.extension.demo.config;

import com.workato.agent.extension.test.ConnectorRspecRunner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Forks the config connector's RSpec suite (src/test/ruby/config/) from the JUnit
 * runner. This is the only test type that exercises the Ruby connector — there is no
 * dedicated Gradle Exec task; {@code ./gradlew :workato-agent-extension-demo:test}
 * runs this class and {@link ConnectorRspecRunner} forks {@code bundle exec rspec}
 * under the hood. See {@link ConnectorRspecRunner} for prerequisites and resolution.
 */
class ConfigConnectorRspecTest {

    @Test
    @DisplayName("Config connector RSpec suite passes")
    void configConnectorRspecSuitePasses() {
        ConnectorRspecRunner.runAndAssertPasses("config", "workato-agent-extension-demo");
    }
}
