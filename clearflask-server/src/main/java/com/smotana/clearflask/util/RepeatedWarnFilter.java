// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.filter.Filter;
import ch.qos.logback.core.spi.FilterReply;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import lombok.Setter;
import lombok.SneakyThrows;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Lets through only a few warnings with the same message in a given period. Alert emails keep the last few hundred
 * events, a warning repeated by anyone sending bad requests would push out all others.
 */
public class RepeatedWarnFilter extends Filter<ILoggingEvent> {

    @Setter
    private int maxRepeats = 10;
    @Setter
    private long periodSeconds = 600;

    private Cache<String, AtomicInteger> countByMessage;

    @Override
    public void start() {
        countByMessage = CacheBuilder.newBuilder()
                .expireAfterWrite(Duration.ofSeconds(periodSeconds))
                .maximumSize(10_000)
                .build();
        super.start();
    }

    @SneakyThrows
    @Override
    public FilterReply decide(ILoggingEvent event) {
        if (!isStarted() || !Level.WARN.equals(event.getLevel())) {
            return FilterReply.NEUTRAL;
        }
        // The message without its arguments
        int count = countByMessage.get(event.getLoggerName() + " " + event.getMessage(), AtomicInteger::new).incrementAndGet();
        return count > maxRepeats ? FilterReply.DENY : FilterReply.NEUTRAL;
    }
}
