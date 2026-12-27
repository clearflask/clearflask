// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.spi.FilterReply;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class RepeatedWarnFilterTest {

    private final Logger logger = new LoggerContext().getLogger("logger");

    @Test
    public void onlyRepeatedWarningsAreDropped() {
        RepeatedWarnFilter filter = new RepeatedWarnFilter();
        filter.setMaxRepeats(2);
        filter.start();
        assertEquals(FilterReply.NEUTRAL, decide(filter, Level.WARN, "bad {}", 1));
        assertEquals(FilterReply.NEUTRAL, decide(filter, Level.WARN, "bad {}", 2));
        assertEquals(FilterReply.DENY, decide(filter, Level.WARN, "bad {}", 3));
        assertEquals(FilterReply.NEUTRAL, decide(filter, Level.WARN, "other {}", 1));
        for (int i = 0; i < 5; i++) {
            assertEquals(FilterReply.NEUTRAL, decide(filter, Level.ERROR, "bad {}", i));
        }
    }

    private FilterReply decide(RepeatedWarnFilter filter, Level level, String message, Object arg) {
        return filter.decide(new LoggingEvent("fqcn", logger, level, message, null, new Object[]{arg}));
    }
}
