// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.util.Modules;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.testutil.AbstractTest;
import com.sun.net.httpserver.HttpServer;
import lombok.extern.slf4j.Slf4j;
import org.junit.Before;
import org.junit.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

@Slf4j
public class RemoteLicenseStoreTest extends AbstractTest {

    private final String licenseValid = "valid-license";
    private final String licenseInvalid = "invalid-license";
    private final Function<String, Optional<Boolean>> validator = l -> Optional.of(licenseValid.equals(l));
    private final Function<String, Optional<Boolean>> validatorFailing = l -> Optional.empty();
    private final Function<String, Optional<Boolean>> validatorThrow = l -> {
        throw new RuntimeException("Failed: should not be hitting validator");
    };

    @Inject
    private DynamoRemoteLicenseStore store;

    @Override
    protected void configure() {
        super.configure();

        install(Modules.override(
                DynamoRemoteLicenseStore.module(),
                InMemoryDynamoDbProvider.module(),
                SingleTableProvider.module()
        ).with(new AbstractModule() {
        }));
    }

    @Before
    public void setup() throws Exception {
        super.setup();

        store.clearCache();
        store.clearLicense();
    }

    @Test(timeout = 10_000L)
    public void testSetGetClear() throws Exception {

        assertEquals(Optional.empty(), store.getLicense());

        String license = "my-license";
        store.setLicense(license);
        assertEquals(Optional.of(license), store.getLicense());

        store.clearLicense();
        assertEquals(Optional.empty(), store.getLicense());
    }

    @Test(timeout = 10_000L)
    public void testValidateLicenseRemotelyWithoutCacheNoLicense() throws Exception {
        assertEquals(Optional.empty(), store.validateLicenseRemotely(false, validator));
        assertEquals(Optional.empty(), store.validateLicenseRemotely(false, validatorFailing));
    }

    @Test(timeout = 10_000L)
    public void testValidateLicenseRemotelyWithoutCacheInvalidLicense() throws Exception {
        store.setLicense(licenseInvalid);
        assertEquals(Optional.of(false), store.validateLicenseRemotely(false, validator));
        assertEquals(Optional.of(false), store.validateLicenseRemotely(false, validatorFailing));
    }

    @Test(timeout = 10_000L)
    public void testValidateLicenseRemotelyWithoutCacheValidLicense() throws Exception {
        store.setLicense(licenseValid);
        assertEquals(Optional.of(true), store.validateLicenseRemotely(false, validator));
        assertEquals(Optional.of(false), store.validateLicenseRemotely(false, validatorFailing));
    }

    @Test(timeout = 10_000L)
    public void testValidateLicenseRemotelyInvalidIsCached() throws Exception {
        store.clearCache();
        store.setLicense(licenseInvalid);
        assertEquals(Optional.of(false), store.validateLicenseRemotely(true, validator));
        assertEquals(Optional.of(false), store.validateLicenseRemotely(true, validatorThrow));
    }

    @Test(timeout = 10_000L)
    public void testValidateLicenseRemotelyValidIsCached() throws Exception {
        store.clearCache();
        store.setLicense(licenseValid);
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validator));
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validatorThrow));
    }

    @Test(timeout = 10_000L)
    public void testValidateLicenseRemotelyGraceOnValidatorFailing() throws Exception {
        // First we populate the cache as valid
        store.setLicense(licenseValid);
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validator));

        // Clear short-term cache
        store.lastValidationCache.invalidateAll();

        // Expect success even though validator is failing due to grace period
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validatorFailing));
        // Expect to be cached
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validatorThrow));
    }

    @Test(timeout = 10_000L)
    public void testValidateLicenseRemotelyNoGraceOnInvalid() throws Exception {
        // First we populate the cache as valid
        store.setLicense(licenseValid);
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validator));

        // Clear short-term cache
        store.lastValidationCache.invalidateAll();

        // Expect success even though validator is failing due to grace period
        store.setLicense(licenseInvalid);
        assertEquals(Optional.of(false), store.validateLicenseRemotely(true, validator));
        // Expect to be cached
        assertEquals(Optional.of(false), store.validateLicenseRemotely(true, validatorThrow));
    }

    @Test(timeout = 10_000L)
    public void testRejectionIsRetriedSoon() throws Exception {
        store.setLicense(licenseValid);
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validator));
        assertEquals(Optional.of(false), store.validateLicenseRemotely(false, l -> Optional.of(false)));
        assertEquals(Optional.of(false), store.validateLicenseRemotely(true, validatorThrow));
        assertNull(store.lastValidationCache.getIfPresent(licenseValid));

        store.rejectedCheckCache.invalidateAll(); // Expires
        assertEquals(Optional.of(false), store.validateLicenseRemotely(true, validatorFailing));
        store.failedCheckCache.invalidateAll(); // Expires
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validator));
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validatorThrow));
    }

    @Test(timeout = 10_000L)
    public void testFailedCheckIsRetriedSoon() throws Exception {
        store.setLicense(licenseValid);
        assertEquals(Optional.of(false), store.validateLicenseRemotely(true, validatorFailing));
        // Cached only shortly
        assertEquals(Optional.of(false), store.validateLicenseRemotely(true, validatorThrow));
        assertNull(store.lastValidationCache.getIfPresent(licenseValid));

        store.failedCheckCache.invalidateAll(); // Expires
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validator));
    }

    @Test(timeout = 10_000L)
    public void testFailedUncachedCheckKeepsKnownResult() throws Exception {
        store.setLicense(licenseValid);
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validator));
        assertEquals(Optional.of(false), store.validateLicenseRemotely(false, validatorFailing));
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validatorThrow));

        store.lastValidationCache.invalidateAll();
        store.failedCheckCache.invalidateAll();
        assertEquals(Optional.of(false), store.validateLicenseRemotely(false, validatorFailing));
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validatorFailing));
    }

    @Test(timeout = 10_000L)
    public void testGraceSurvivesRestart() throws Exception {
        store.setLicense(licenseValid);
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validator));
        store.setLicense(licenseValid);
        store.clearCache(); // Same as a restart
        assertEquals(Optional.of(true), store.validateLicenseRemotely(true, validatorFailing));

        // Rejection ends the grace period
        store.clearCache();
        assertEquals(Optional.of(false), store.validateLicenseRemotely(true, l -> Optional.of(false)));
        store.clearCache();
        assertEquals(Optional.of(false), store.validateLicenseRemotely(true, validatorFailing));

        // Another license has no grace period
        assertEquals(Optional.of(true), store.validateLicenseRemotely(false, validator));
        store.setLicense(licenseInvalid);
        assertEquals(Optional.of(false), store.validateLicenseRemotely(true, validatorFailing));
    }

    @Test(timeout = 20_000L)
    public void testConcurrentChecksAreCoalesced() throws Exception {
        store.setLicense(licenseValid);
        AtomicInteger checks = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Future<Optional<Boolean>>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                results.add(executor.submit(() -> store.validateLicenseRemotely(true, l -> {
                    checks.incrementAndGet();
                    try {
                        release.await();
                    } catch (InterruptedException ex) {
                        throw new RuntimeException(ex);
                    }
                    return Optional.of(true);
                })));
            }
            Thread.sleep(500);
            release.countDown();
            for (Future<Optional<Boolean>> result : results) {
                assertEquals(Optional.of(true), result.get());
            }
        } finally {
            executor.shutdownNow();
        }
        assertEquals(1, checks.get());
    }

    @Test(timeout = 10_000L)
    public void testOtherPlansDoNotNeedLicenseServer() throws Exception {
        store.setLicense(licenseInvalid);
        assertEquals(Optional.of(false), store.validateLicenseRemotely(true, validator));
        store.lastValidationCache.invalidateAll();
        assertEquals(SubscriptionStatus.ACTIVE, store.getSelfhostEntitlementStatus("selfhost-free"));
        assertNull(store.lastValidationCache.getIfPresent(licenseInvalid));
        assertNull(store.failedCheckCache.getIfPresent(licenseInvalid));
    }

    @Test(timeout = 30_000L)
    public void testUnresponsiveLicenseServer() throws Exception {
        // Accepts connections, but never answers
        try (ServerSocket silent = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            assertEquals(Optional.empty(), store.validateExternally("http://127.0.0.1:" + silent.getLocalPort(), licenseValid));
        }

        // Answers one byte at a time, each within the socket timeout
        try (ServerSocket slow = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) {
            Thread thread = new Thread(() -> {
                try (Socket socket = slow.accept()) {
                    while (true) {
                        socket.getOutputStream().write('H');
                        socket.getOutputStream().flush();
                        Thread.sleep(500);
                    }
                } catch (Exception ex) {
                    // Closed by client
                }
            });
            thread.setDaemon(true);
            thread.start();
            assertEquals(Optional.empty(), store.validateExternally("http://127.0.0.1:" + slow.getLocalPort(), licenseValid));
        }
    }

    @Test(timeout = 10_000L)
    public void testLicenseIsEncoded() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        AtomicReference<String> query = new AtomicReference<>();
        server.createContext("/", exchange -> {
            query.set(exchange.getRequestURI().getRawQuery());
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            assertEquals(Optional.of(true), store.validateExternally(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/check", "a b&c=d"));
        } finally {
            server.stop(0);
        }
        assertEquals("license=a+b%26c%3Dd", query.get());
    }
}
