// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.security.limiter.rate;

import com.google.common.util.concurrent.ControllableSleepingStopwatch;
import com.google.common.util.concurrent.GuavaRateLimiters;
import com.google.inject.Inject;
import com.smotana.clearflask.testutil.AbstractTest;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LocalRateLimiterTest extends AbstractTest {

    @Inject
    private RateLimiter rateLimiter;

    private final ControllableSleepingStopwatch stopwatch = new ControllableSleepingStopwatch();

    @Override
    protected void configure() {
        super.configure();
        install(LocalRateLimiter.module());
        install(GuavaRateLimiters.testModule(stopwatch));
    }

    @Test(timeout = 10_000L)
    public void prechargeIsNotTheRate() {
        assertTrue(acquire(100));
        // The request that goes over is allowed at the expense of the next ones
        assertTrue(acquire(1));
        assertFalse(acquire(1));
        stopwatch.addMicros(11_000_000L);
        int acquired = 0;
        while (acquired < 100 && acquire(1)) {
            acquired++;
        }
        assertEquals(11, acquired);
    }

    private boolean acquire(int permits) {
        return rateLimiter.tryAcquire("target", permits, 100d, 1d, 3600d);
    }
}
