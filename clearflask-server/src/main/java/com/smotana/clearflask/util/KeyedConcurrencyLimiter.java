// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Limits how many operations may run at the same time for each key, e.g. for each project. */
public class KeyedConcurrencyLimiter {

    /** Weak values keep a semaphore for as long as somebody holds one of its permits */
    private final LoadingCache<String, Semaphore> semaphores;
    private final Duration maxWait;

    public KeyedConcurrencyLimiter(int maxConcurrent, Duration maxWait) {
        this.maxWait = maxWait;
        this.semaphores = CacheBuilder.newBuilder()
                .weakValues()
                .build(new CacheLoader<>() {
                    @Override
                    public Semaphore load(String key) {
                        return new Semaphore(maxConcurrent);
                    }
                });
    }

    /** Returns empty if there is no free permit within the maximum wait. */
    public Optional<Permit> acquire(String key) {
        Semaphore semaphore = semaphores.getUnchecked(key);
        try {
            return semaphore.tryAcquire(maxWait.toMillis(), TimeUnit.MILLISECONDS)
                    ? Optional.of(semaphore::release)
                    : Optional.empty();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        }
    }

    public interface Permit extends AutoCloseable {
        @Override
        void close();
    }
}
