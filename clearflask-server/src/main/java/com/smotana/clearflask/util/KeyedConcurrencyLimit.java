// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.collect.Sets;

import java.util.Set;

/**
 * Limits how many long operations occupy request threads, at most one per key.
 */
public class KeyedConcurrencyLimit {

    private final Set<String> activeKeys = Sets.newHashSet();

    public synchronized boolean isAvailable(String key, int maxTotal) {
        return activeKeys.size() < maxTotal && !activeKeys.contains(key);
    }

    /**
     * If successful, must be followed by {@link #release}
     */
    public synchronized boolean tryAcquire(String key, int maxTotal) {
        return isAvailable(key, maxTotal) && activeKeys.add(key);
    }

    public synchronized void release(String key) {
        activeKeys.remove(key);
    }
}
