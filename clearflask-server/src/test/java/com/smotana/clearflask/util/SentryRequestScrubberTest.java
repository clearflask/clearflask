package com.smotana.clearflask.util;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.google.common.collect.ImmutableMap;
import io.sentry.Hint;
import io.sentry.SentryEvent;
import io.sentry.SentryOptions;
import io.sentry.protocol.Request;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class SentryRequestScrubberTest {

    @Test
    public void keepsOnlyHarmlessRequestDetails() {
        Request request = new Request();
        request.setMethod("POST");
        request.setUrl("https://example.com/api/v1/ping?token=secret");
        request.setQueryString("token=secret");
        request.setCookies("session=secret");
        request.setData("secret");
        request.setHeaders(ImmutableMap.of(
                "User-Agent", "test",
                "x-cf-token", "secret",
                "x-cf-connect-token", "secret",
                "X-Gitlab-Token", "secret"));
        SentryEvent event = new SentryEvent();
        event.setRequest(request);

        Request scrubbed = new SentryRequestScrubber().execute(event, new Hint()).getRequest();

        assertEquals("POST", scrubbed.getMethod());
        assertEquals("https://example.com/api/v1/ping", scrubbed.getUrl());
        assertEquals(ImmutableMap.of("User-Agent", "test"), scrubbed.getHeaders());
        assertNull(scrubbed.getQueryString());
        assertNull(scrubbed.getCookies());
        assertNull(scrubbed.getData());
    }

    @Test
    public void eventsOutsideOfRequestsAreUntouched() {
        SentryEvent event = new SentryEvent();
        assertSame(event, new SentryRequestScrubber().execute(event, new Hint()));
        assertNull(event.getRequest());
    }

    /** Same option setter as SentryAppender, without starting a client. */
    public static class OptionsAppender extends AppenderBase<ILoggingEvent> {
        static SentryOptions options;

        public void setOptions(SentryOptions options) {
            OptionsAppender.options = options;
        }

        @Override
        protected void append(ILoggingEvent event) {
        }
    }

    /** The appender starts its own client before the application does; a typo there would silently disable scrubbing. */
    @Test
    public void logbackAppenderUsesScrubber() throws Exception {
        String logback;
        try (InputStream in = getClass().getResourceAsStream("/logback.xml")) {
            logback = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String options = logback.substring(logback.indexOf("<options>"), logback.indexOf("</options>") + "</options>".length());
        String config = "<configuration><appender name='TEST' class='" + OptionsAppender.class.getName() + "'>" + options
                + "</appender><root level='INFO'><appender-ref ref='TEST'/></root></configuration>";
        JoranConfigurator configurator = new JoranConfigurator();
        configurator.setContext(new LoggerContext());
        configurator.doConfigure(new ByteArrayInputStream(config.getBytes(StandardCharsets.UTF_8)));

        assertTrue(OptionsAppender.options.getBeforeSend() instanceof SentryRequestScrubber);
        assertTrue(OptionsAppender.options.getBeforeSendTransaction() instanceof SentryRequestScrubber);
    }
}
