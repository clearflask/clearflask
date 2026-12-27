// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.security;

import com.google.gson.Gson;
import com.smotana.clearflask.security.EmailValidator.EmailValidResult;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class CheckMailOrgEmailValidatorTest {

    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final AtomicInteger requests = new AtomicInteger();
    private final CountDownLatch release = new CountDownLatch(1);
    private final CheckMailOrgEmailValidator validator = new CheckMailOrgEmailValidator();
    private HttpServer server;
    private volatile boolean stalled;

    @Before
    public void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            if (stalled) {
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] body = ("{\"valid\":true,\"block\":false,\"disposable\":" + exchange.getRequestURI().getQuery().contains("temp") + "}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();

        CheckMailOrgEmailValidator.Config config = mock(CheckMailOrgEmailValidator.Config.class);
        when(config.enabled()).thenReturn(true);
        when(config.apiKey()).thenReturn("test-only");
        when(config.rapidApiHost()).thenReturn("localhost");
        when(config.endpointPrefix()).thenReturn("http://localhost:" + server.getAddress().getPort() + "/?domain=");
        OutboundUrlGuard.Config guardConfig = mock(OutboundUrlGuard.Config.class);
        when(guardConfig.maxResponseBytes()).thenReturn(1000L);
        OutboundUrlGuard guard = new OutboundUrlGuard();
        inject(guard, "config", guardConfig);
        inject(validator, "config", config);
        inject(validator, "gson", new Gson());
        inject(validator, "outboundUrlGuard", guard);
        validator.serviceStart();
    }

    @After
    public void teardown() throws Exception {
        release.countDown();
        validator.serviceStop();
        server.stop(0);
        executor.shutdownNow();
    }

    @Test(timeout = 20_000L)
    public void domainIsCheckedOnce() {
        assertEquals(EmailValidResult.VALID, validator.checkValid("a@company.com"));
        assertEquals(EmailValidResult.VALID, validator.checkValid("b@Company.com"));
        assertEquals(EmailValidResult.DISPOSABLE, validator.checkValid("a@temp.com"));
        assertEquals(EmailValidResult.DISPOSABLE, validator.checkValid("b@temp.com"));
        assertEquals(2, requests.get());
    }

    @Test(timeout = 20_000L)
    public void stalledServiceHoldsFewThreadsForAShortTime() throws Exception {
        stalled = true;
        List<Future<EmailValidResult>> results = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String email = "a@company" + i + ".com";
            results.add(executor.submit(() -> validator.checkValid(email)));
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (results.stream().filter(Future::isDone).count() < 16 && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(16, results.stream().filter(Future::isDone).count());
        for (Future<EmailValidResult> result : results) {
            assertEquals(EmailValidResult.VALID, result.get(6, TimeUnit.SECONDS));
        }
        assertTrue("Requests " + requests.get(), requests.get() <= 8);

        // Not remembered as checked
        stalled = false;
        int before = requests.get();
        assertEquals(EmailValidResult.VALID, validator.checkValid("a@company0.com"));
        assertEquals(before + 1, requests.get());
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
