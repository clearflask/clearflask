// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.boolex.EvaluationException;
import ch.qos.logback.core.boolex.EventEvaluatorBase;
import com.google.common.util.concurrent.LoggingRateLimiters;
import com.google.common.util.concurrent.RateLimiter;

public class RateLimitBasedEvaluator extends EventEvaluatorBase<ILoggingEvent> {
    private volatile RateLimiter rateLimiter;
    private long oncePerSeconds;
    /** Anyone may be able to cause errors: five at once, then one per minute. */
    private final RateLimiter errorRateLimiter = LoggingRateLimiters.create(1d / 60, 240, 240);

    public RateLimitBasedEvaluator() {
        setOncePerSeconds(600); // 10 minutes default
    }

    public void setOncePerSeconds(long oncePerSeconds) {
        this.rateLimiter = LoggingRateLimiters.create(1d / oncePerSeconds, oncePerSeconds, oncePerSeconds);
        this.oncePerSeconds = oncePerSeconds;
    }

    public long getOncePerSeconds() {
        return oncePerSeconds;
    }

    @Override
    public boolean evaluate(ILoggingEvent event) throws NullPointerException, EvaluationException {
        // Events that are held back are sent along with the next mail
        if (event.getLevel().levelInt >= Level.ERROR_INT && errorRateLimiter.tryAcquire()) {
            return true;
        }
        return rateLimiter.tryAcquire();
    }
}
