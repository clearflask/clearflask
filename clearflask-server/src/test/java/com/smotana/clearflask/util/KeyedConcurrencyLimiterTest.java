// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import org.junit.Test;

import java.time.Duration;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class KeyedConcurrencyLimiterTest {

    @Test(timeout = 10_000L)
    public void limitsEachKeySeparately() {
        KeyedConcurrencyLimiter limiter = new KeyedConcurrencyLimiter(2, Duration.ofMillis(10));
        KeyedConcurrencyLimiter.Permit first = limiter.acquire("a").orElseThrow();
        KeyedConcurrencyLimiter.Permit second = limiter.acquire("a").orElseThrow();
        System.gc();
        assertFalse(limiter.acquire("a").isPresent());
        assertTrue(limiter.acquire("b").isPresent());

        first.close();
        assertTrue(limiter.acquire("a").isPresent());
        second.close();
    }
}
