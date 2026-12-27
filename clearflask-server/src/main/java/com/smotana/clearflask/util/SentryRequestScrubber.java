package com.smotana.clearflask.util;

import com.google.common.collect.ImmutableSet;
import io.sentry.Hint;
import io.sentry.SentryBaseEvent;
import io.sentry.SentryEvent;
import io.sentry.SentryOptions;
import io.sentry.protocol.Request;
import io.sentry.protocol.SentryTransaction;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * The Sentry servlet integration attaches the request to every event, including headers that carry API keys and
 * tokens. Only details known to be harmless are kept.
 * <p>
 * Also referenced from logback.xml. Must not log, it runs as part of logging.
 */
public class SentryRequestScrubber implements SentryOptions.BeforeSendCallback, SentryOptions.BeforeSendTransactionCallback {

    private static final ImmutableSet<String> ALLOWED_HEADERS = ImmutableSet.of("user-agent", "content-type", "host");

    @Override
    public SentryEvent execute(SentryEvent event, Hint hint) {
        scrub(event);
        return event;
    }

    @Override
    public SentryTransaction execute(SentryTransaction transaction, Hint hint) {
        scrub(transaction);
        return transaction;
    }

    private void scrub(SentryBaseEvent event) {
        Request request = event.getRequest();
        if (request == null) {
            return;
        }
        Request scrubbed = new Request();
        scrubbed.setMethod(request.getMethod());
        if (request.getUrl() != null) {
            scrubbed.setUrl(request.getUrl().split("[?#]", 2)[0]);
        }
        if (request.getHeaders() != null) {
            Map<String, String> headers = new HashMap<>();
            request.getHeaders().forEach((name, value) -> {
                if (ALLOWED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                    headers.put(name, value);
                }
            });
            scrubbed.setHeaders(headers);
        }
        event.setRequest(scrubbed);
    }
}
