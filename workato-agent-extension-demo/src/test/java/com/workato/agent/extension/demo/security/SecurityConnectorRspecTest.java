/*
 * Copyright (c) 2026 Workato Inc. All rights reserved.
 */
package com.workato.agent.extension.demo.security;

import com.workato.agent.extension.test.ConnectorRspecRunner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Forks the security connector's RSpec suite (src/test/ruby/security/) from the JUnit
 * runner. This is the only test type that exercises the Ruby connector — there is no
 * dedicated Gradle Exec task; {@code ./gradlew :workato-agent-extension-demo:test}
 * runs this class and {@link ConnectorRspecRunner} forks {@code bundle exec rspec}
 * under the hood. See {@link ConnectorRspecRunner} for prerequisites and resolution.
 */
class SecurityConnectorRspecTest {

    @Test
    @DisplayName("Security connector RSpec suite passes")
    void securityConnectorRspecSuitePasses() {
        ConnectorRspecRunner.runAndAssertPasses("security", "workato-agent-extension-demo");
    }
}
