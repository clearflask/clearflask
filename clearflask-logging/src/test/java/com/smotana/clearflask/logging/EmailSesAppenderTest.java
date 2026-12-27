// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.helpers.CyclicBuffer;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class EmailSesAppenderTest {

    private final LoggerContext context = new LoggerContext();
    private final Logger logger = context.getLogger("test");

    @Test
    public void errorsAreLimitedOnTheirOwn() throws Exception {
        RateLimitBasedEvaluator evaluator = new RateLimitBasedEvaluator();
        while (evaluator.evaluate(event(Level.WARN, "warning"))) ;
        assertFalse(evaluator.evaluate(event(Level.WARN, "warning")));
        for (int i = 0; i < 5; i++) {
            assertTrue(evaluator.evaluate(event(Level.ERROR, "error")));
        }
        assertFalse(evaluator.evaluate(event(Level.ERROR, "error")));
    }

    @Test
    public void mailIsBelowSizeLimit() {
        List<String> mails = new ArrayList<>();
        TestAppender appender = appender(mails, 0);
        CyclicBuffer<ILoggingEvent> events = new CyclicBuffer<>(256);
        for (int i = 0; i < 255; i++) {
            events.add(event(Level.WARN, "&".repeat(100_000)));
        }
        ILoggingEvent last = event(Level.ERROR, "most recent");
        events.add(last);
        appender.sendBuffer(events, last);
        assertEquals(1, mails.size());
        assertTrue(mails.get(0).length() < 8_000_000);
        assertTrue(mails.get(0).contains("most recent"));
        assertTrue(mails.get(0).contains("log events were omitted"));
    }

    @Test
    public void refusedMailIsReported() {
        List<String> mails = new ArrayList<>();
        TestAppender appender = appender(mails, 1);
        CyclicBuffer<ILoggingEvent> events = new CyclicBuffer<>(256);
        ILoggingEvent event = event(Level.WARN, "warning");
        events.add(event);
        events.add(event);
        appender.sendBuffer(events, event);
        assertEquals(1, mails.size());
        assertTrue(mails.get(0), mails.get(0).contains("2 log events could not be sent"));
    }

    private ILoggingEvent event(Level level, String message) {
        return new LoggingEvent("test", logger, level, message, null, null);
    }

    private TestAppender appender(List<String> mails, int failures) {
        HTMLLayout layout = new HTMLLayout();
        layout.setContext(context);
        layout.setPattern("%level%msg");
        layout.start();
        TestAppender appender = new TestAppender(mails, failures);
        appender.setContext(context);
        appender.setLayout(layout);
        appender.addTo("ops@example.com");
        appender.setFrom("no-reply@example.com");
        appender.setSubject("Logs");
        appender.start();
        return appender;
    }

    private static class TestAppender extends EmailSesAppender {
        private final List<String> mails;
        private int failures;

        private TestAppender(List<String> mails, int failures) {
            this.mails = mails;
            this.failures = failures;
        }

        @Override
        protected void sendRaw(byte[] mail) {
            if (failures-- > 0) {
                throw new IllegalStateException("Refused");
            }
            mails.add(new String(mail, StandardCharsets.UTF_8));
        }
    }
}
