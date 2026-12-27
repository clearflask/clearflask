// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.collect.Maps;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Runs tasks on a pool with a fixed maximum size. Tasks belong to a key, e.g. a project, and each key is limited in how
 * many of its tasks may run and wait so that it cannot hold up the others.
 */
@Slf4j
public class KeyedFairExecutor {

    private final String name;
    private final int maxRunningPerKey;
    private final int maxPendingPerKey;
    private final int maxPending;
    private final ThreadPoolExecutor executor;
    /** Also guards {@link #pending} */
    private final Map<String, KeyTasks> tasksByKey = Maps.newHashMap();
    private int pending = 0;
    private boolean isShutdown = false;

    private static class KeyTasks {
        private final Deque<Runnable> waiting = new ArrayDeque<>();
        private int running = 0;

        private int size() {
            return running + waiting.size();
        }
    }

    /**
     * @param maxPendingPerKey Tasks of one key that may run and wait, further tasks are dropped
     * @param maxPending       Same for all keys together. Once reached, the key with the most tasks loses its newest one to
     *                         make room for keys with fewer tasks.
     */
    public KeyedFairExecutor(String name, int maxThreads, int maxRunningPerKey, int maxPendingPerKey, int maxPending) {
        this.name = name;
        this.maxRunningPerKey = maxRunningPerKey;
        this.maxPendingPerKey = maxPendingPerKey;
        this.maxPending = maxPending;
        // Pool only grows past its core size once the queue is full, so the core size is the limit
        this.executor = new ThreadPoolExecutor(
                maxThreads, maxThreads, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                new ThreadFactoryBuilder().setNameFormat(name + "-%d").build());
        this.executor.allowCoreThreadTimeOut(true);
    }

    /**
     * Does not throw, a dropped task should not fail the request that caused it.
     *
     * @return false if the task was dropped, true if it was accepted although it may still be dropped later
     */
    public boolean submit(String key, Runnable task) {
        Runnable keyTask = () -> {
            try {
                task.run();
            } catch (Throwable th) {
                log.warn("Failed to complete task in {}", name, th);
            } finally {
                finished(key);
            }
        };
        synchronized (tasksByKey) {
            KeyTasks tasks = tasksByKey.getOrDefault(key, new KeyTasks());
            if (isShutdown
                    || tasks.size() >= maxPendingPerKey
                    || (pending >= maxPending && !dropFromBusierKey(tasks.size()))) {
                logDropped(key);
                return false;
            }
            tasksByKey.put(key, tasks);
            pending++;
            tasks.waiting.add(keyTask);
            startWaiting(tasks);
        }
        return true;
    }

    private boolean dropFromBusierKey(int size) {
        Optional<Map.Entry<String, KeyTasks>> busiestOpt = tasksByKey.entrySet().stream()
                .filter(entry -> !entry.getValue().waiting.isEmpty())
                .max(Comparator.comparingInt(entry -> entry.getValue().size()))
                .filter(entry -> entry.getValue().size() > size);
        busiestOpt.ifPresent(busiest -> {
            busiest.getValue().waiting.removeLast();
            pending--;
            logDropped(busiest.getKey());
        });
        return busiestOpt.isPresent();
    }

    private void logDropped(String key) {
        if (LogUtil.rateLimitAllowLog("keyedfairexecutor-dropped-" + name)) {
            log.warn("Too many pending tasks in {}, dropping task for {}", name, key);
        }
    }

    private void finished(String key) {
        synchronized (tasksByKey) {
            KeyTasks tasks = tasksByKey.get(key);
            pending--;
            tasks.running--;
            startWaiting(tasks);
            if (tasks.running == 0 && tasks.waiting.isEmpty()) {
                tasksByKey.remove(key);
            }
            if (isShutdown && tasksByKey.isEmpty()) {
                executor.shutdown();
            }
        }
    }

    /** Tasks go to the back of the shared queue one by one, so that keys take turns. */
    private void startWaiting(KeyTasks tasks) {
        while (!tasks.waiting.isEmpty() && tasks.running < maxRunningPerKey) {
            try {
                executor.execute(tasks.waiting.peek());
            } catch (RejectedExecutionException ex) {
                return; // Shutting down
            }
            tasks.waiting.remove();
            tasks.running++;
        }
    }

    /** Accepts no further tasks, those already accepted are still run */
    public void shutdown() {
        synchronized (tasksByKey) {
            isShutdown = true;
            if (tasksByKey.isEmpty()) {
                executor.shutdown();
            }
        }
    }

    /** @return Number of tasks that will not run, or were interrupted */
    public int shutdownNow() {
        synchronized (tasksByKey) {
            isShutdown = true;
            executor.shutdownNow();
            return pending;
        }
    }

    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        return executor.awaitTermination(timeout, unit);
    }
}
