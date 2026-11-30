/*
 * Copyright (c) 2026 Workato Inc. All rights reserved.
 */
package com.workato.agent.extension.demo.timer;

import com.workato.agent.extension.test.ConnectorRspecRunner;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Forks the timer connector's RSpec suite (src/test/ruby/timer/) from the JUnit
 * runner. This is the only test type that exercises the Ruby connector — there is no
 * dedicated Gradle Exec task; {@code ./gradlew :workato-agent-extension-demo:test}
 * runs this class and {@link ConnectorRspecRunner} forks {@code bundle exec rspec}
 * under the hood. See {@link ConnectorRspecRunner} for prerequisites and resolution.
 */
class TimerConnectorRspecTest {

    @Test
    @DisplayName("Timer connector RSpec suite passes")
    void timerConnectorRspecSuitePasses() {
        ConnectorRspecRunner.runAndAssertPasses("timer", "workato-agent-extension-demo");
    }
}
