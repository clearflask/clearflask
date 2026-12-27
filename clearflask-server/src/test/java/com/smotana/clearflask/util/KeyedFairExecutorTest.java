// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.util.concurrent.Uninterruptibles;
import org.junit.After;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class KeyedFairExecutorTest {

    private final KeyedFairExecutor executor = new KeyedFairExecutor("test", 3, 2, 4, 6);
    private final CountDownLatch release = new CountDownLatch(1);

    @After
    public void cleanup() {
        release.countDown();
        executor.shutdownNow();
    }

    @Test(timeout = 10_000L)
    public void limitsEachKeyAndTotal() throws Exception {
        CountDownLatch done = new CountDownLatch(4);
        for (int i = 0; i < 4; i++) {
            assertTrue(executor.submit("busy", () -> {
                Uninterruptibles.awaitUninterruptibly(release);
                done.countDown();
            }));
        }
        assertFalse("Too many for this key", executor.submit("busy", done::countDown));

        // A failing task frees its place
        assertTrue(executor.submit("other", () -> {
            throw new IllegalStateException("Expected");
        }));
        CountDownLatch other = new CountDownLatch(1);
        assertTrue(executor.submit("other", other::countDown));
        other.await();

        release.countDown();
        done.await();
        CountDownLatch again = new CountDownLatch(1);
        while (!executor.submit("busy", again::countDown)) {
            Thread.sleep(10);
        }
        again.await();
    }

    @Test(timeout = 10_000L)
    public void shutdownRunsAcceptedTasks() throws Exception {
        CountDownLatch done = new CountDownLatch(4);
        for (int i = 0; i < 4; i++) {
            assertTrue(executor.submit("busy", () -> {
                Uninterruptibles.awaitUninterruptibly(release);
                done.countDown();
            }));
        }
        executor.shutdown();
        assertFalse(executor.submit("other", done::countDown));
        assertFalse(executor.awaitTermination(50, TimeUnit.MILLISECONDS));
        release.countDown();
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(0, done.getCount());
        assertEquals(0, executor.shutdownNow());
    }

    @Test(timeout = 10_000L)
    public void shutdownNowCountsUnfinishedTasks() {
        for (int i = 0; i < 4; i++) {
            executor.submit("busy", () -> Uninterruptibles.awaitUninterruptibly(release));
        }
        assertEquals(4, executor.shutdownNow());
    }

    @Test(timeout = 10_000L)
    public void limitsAllKeysTogether() {
        for (int i = 0; i < 6; i++) {
            assertTrue(executor.submit("key" + i, () -> Uninterruptibles.awaitUninterruptibly(release)));
        }
        assertFalse(executor.submit("another", () -> {
        }));
    }

    @Test(timeout = 10_000L)
    public void busyKeysMakeRoomForOthers() throws Exception {
        AtomicInteger busyRuns = new AtomicInteger();
        KeyedFairExecutor executor = new KeyedFairExecutor("test", 3, 1, 6, 8);
        try {
            for (int i = 0; i < 8; i++) {
                assertTrue(executor.submit("busy" + (i % 2), () -> {
                    Uninterruptibles.awaitUninterruptibly(release);
                    busyRuns.incrementAndGet();
                }));
            }
            assertFalse("Equally busy keys do not push out each other", executor.submit("busy0", () -> {
            }));

            // A free thread runs the first task right away
            CountDownLatch quiet = new CountDownLatch(1);
            assertTrue(executor.submit("quiet", quiet::countDown));
            quiet.await();

            CountDownLatch quietAgain = new CountDownLatch(2);
            for (int i = 0; i < 2; i++) {
                assertTrue(executor.submit("quiet", () -> {
                    Uninterruptibles.awaitUninterruptibly(release);
                    quietAgain.countDown();
                }));
            }
            release.countDown();
            quietAgain.await();
            while (busyRuns.get() < 5) {
                Thread.sleep(10);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @Test(timeout = 10_000L)
    public void dropsTasksAfterShutdown() throws Exception {
        executor.shutdownNow();
        assertTrue(executor.awaitTermination(1, TimeUnit.SECONDS));
        assertFalse(executor.submit("key", () -> {
        }));
    }
}
