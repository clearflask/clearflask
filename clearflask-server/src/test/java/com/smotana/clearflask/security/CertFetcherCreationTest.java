// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.security;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Uninterruptibles;
import com.smotana.clearflask.api.model.CertGetOrCreateResponse;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.CertStore;
import com.smotana.clearflask.store.CertStore.CertModel;
import com.smotana.clearflask.store.CertStore.KeypairModel;
import com.smotana.clearflask.store.CertStore.KeypairModel.KeypairType;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class CertFetcherCreationTest {

    private final CertFetcherImpl.Config config = mock(CertFetcherImpl.Config.class);
    private final CertStore certStore = mock(CertStore.class);
    private final ProjectStore projectStore = mock(ProjectStore.class);
    private final Project project = mock(Project.class);
    private final AtomicInteger attempts = new AtomicInteger();
    private final List<String> created = new CopyOnWriteArrayList<>();
    private final ExecutorService requests = Executors.newCachedThreadPool();
    private volatile CountDownLatch blocked = new CountDownLatch(0);
    private volatile boolean fail = false;
    private KeypairModel keypair;
    private CertFetcherImpl fetcher;

    @Before
    public void setup() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keypair = new KeypairModel("id", KeypairType.CERT, generator.generateKeyPair());

        when(config.enabled()).thenReturn(true);
        when(config.staticCert()).thenReturn("");
        when(config.customDomainExpectedCnameTarget()).thenReturn("");
        when(config.renewWithExpiryRangeMin()).thenReturn(Duration.ofDays(30));
        when(config.renewWithExpiryRangeMax()).thenReturn(Duration.ofDays(60));
        when(config.creationWaitTimeout()).thenReturn(Duration.ofSeconds(5));
        when(config.creationMaxWaiting()).thenReturn(3);
        when(config.failureBackoffMin()).thenReturn(Duration.ofMinutes(1));
        when(config.failureBackoffMax()).thenReturn(Duration.ofHours(1));
        Application.Config configApp = mock(Application.Config.class);
        when(configApp.domain()).thenReturn("clearflask.test");
        when(certStore.getCert(anyString(), anyBoolean())).thenReturn(Optional.empty());
        when(certStore.getKeypair(any(), anyString())).thenReturn(Optional.of(keypair));
        when(projectStore.getProjectBySlug(anyString(), anyBoolean())).thenReturn(Optional.of(project));
        when(project.getVersion()).thenReturn("v1");

        fetcher = new CertFetcherImpl() {
            @Override
            CertAndKeypair createCert(String domain) throws Exception {
                attempts.incrementAndGet();
                created.add(domain);
                if (!domain.startsWith("*.") && !domain.startsWith("fast")) {
                    blocked.await();
                }
                if (fail) {
                    throw new Exception("Challenge failed");
                }
                return new CertAndKeypair(cert(domain, Duration.ofDays(90)), keypair);
            }
        };
        inject("config", config);
        inject("configApp", configApp);
        inject("certStore", certStore);
        inject("env", Environment.PRODUCTION_AWS);
        inject("projectStore", projectStore);
        fetcher.serviceStart();
    }

    @After
    public void cleanup() throws Exception {
        requests.shutdownNow();
        fetcher.serviceStop();
    }

    @Test(timeout = 20_000L)
    public void selfHostRequestsCertPerHost() throws Exception {
        when(config.customDomainExpectedCnameTarget()).thenReturn("sni.clearflask.com");
        inject("env", Environment.PRODUCTION_SELF_HOST);
        blocked = new CountDownLatch(0);
        when(projectStore.getProjectBySlug(anyString(), anyBoolean())).thenReturn(Optional.empty());
        // Projects are found by their full hostname, which may be a custom domain under the installation's own
        for (String host : new String[]{"feedback.clearflask.test", "roadmap.example.com", "feedback.eu.clearflask.test", "feedback.any.clearflask.test"}) {
            when(projectStore.getProjectBySlug(eq(host), anyBoolean())).thenReturn(Optional.of(project));
        }
        when(project.getHostnameFromDomain()).thenReturn(Optional.of("feedback.eu.clearflask.test"));
        List<String> expected = List.of("clearflask.test", "feedback.clearflask.test", "roadmap.example.com", "feedback.eu.clearflask.test");
        for (String domain : expected) {
            assertTrue(domain, fetcher.getOrCreateCertAndKeypair(domain).isPresent());
        }
        for (String domain : new String[]{"missing.clearflask.test", "feedback.any.clearflask.test", "missing.eu.clearflask.test"}) {
            assertFalse(domain, fetcher.getOrCreateCertAndKeypair(domain).isPresent());
        }
        assertEquals(expected, created);

        // Installations with their own wildcard keep using it
        when(certStore.getCert(eq("*.clearflask.test"), anyBoolean())).thenReturn(Optional.of(cert("*.clearflask.test", Duration.ofDays(90))));
        assertTrue(fetcher.getOrCreateCertAndKeypair("missing.clearflask.test").isPresent());
        assertEquals(expected, created);
        // It covers a single label only
        assertTrue(fetcher.getOrCreateCertAndKeypair("feedback.eu.clearflask.test").isPresent());
        assertEquals("feedback.eu.clearflask.test", created.get(created.size() - 1));
    }

    @Test(timeout = 20_000L)
    public void concurrentRequestsShareOneAttemptAndWaitersAreCapped() throws Exception {
        blocked = new CountDownLatch(1);
        List<Future<Optional<CertGetOrCreateResponse>>> waiting = List.of(
                requests.submit(() -> fetcher.getOrCreateCertAndKeypair("slow.test")),
                requests.submit(() -> fetcher.getOrCreateCertAndKeypair("slow.test")),
                requests.submit(() -> fetcher.getOrCreateCertAndKeypair("slow.test")));
        Uninterruptibles.sleepUninterruptibly(500, TimeUnit.MILLISECONDS);

        assertThrows(ApiException.class, () -> fetcher.getOrCreateCertAndKeypair("slow.test"));

        blocked.countDown();
        for (Future<Optional<CertGetOrCreateResponse>> request : waiting) {
            assertTrue(request.get().isPresent());
        }
        assertEquals(1, attempts.get());
    }

    @Test(timeout = 20_000L)
    public void slowDomainDoesNotHoldUpOthers() throws Exception {
        blocked = new CountDownLatch(1);
        when(config.creationWaitTimeout()).thenReturn(Duration.ofMillis(200));
        for (int i = 0; i < 3; i++) {
            String domain = "slow" + i + ".test";
            assertThrows(ApiException.class, () -> fetcher.getOrCreateCertAndKeypair(domain));
        }
        when(config.creationWaitTimeout()).thenReturn(Duration.ofSeconds(5));
        assertTrue(fetcher.getOrCreateCertAndKeypair("fast.test").isPresent());

        // Occupy the last thread and part of the queue as well
        when(config.creationWaitTimeout()).thenReturn(Duration.ofMillis(10));
        for (int i = 3; i < 10; i++) {
            String domain = "slow" + i + ".test";
            assertThrows(ApiException.class, () -> fetcher.getOrCreateCertAndKeypair(domain));
        }
        when(config.creationWaitTimeout()).thenReturn(Duration.ofSeconds(5));
        assertTrue(fetcher.getOrCreateCertAndKeypair("project.clearflask.test").isPresent());
    }

    @Test(timeout = 20_000L)
    public void failureIsNotRetriedUntilConfigChanges() {
        fail = true;
        assertFalse(fetcher.getOrCreateCertAndKeypair("broken.test").isPresent());
        assertFalse(fetcher.getOrCreateCertAndKeypair("broken.test").isPresent());
        assertEquals(1, attempts.get());

        when(project.getVersion()).thenReturn("v2");
        fail = false;
        assertTrue(fetcher.getOrCreateCertAndKeypair("broken.test").isPresent());
        assertEquals(2, attempts.get());
    }

    @Test(timeout = 20_000L)
    public void sameHostSharesOneCert() {
        for (String domain : List.of("broken.test", "broken.test.", "Broken.Test", "broken.test..")) {
            fail = true;
            assertFalse(domain, fetcher.getOrCreateCertAndKeypair(domain).isPresent());
        }
        assertEquals(List.of("broken.test"), created);
    }

    @Test(timeout = 20_000L)
    public void ownDomainOnlyUsesWildcard() {
        for (String domain : List.of("clearflask.test", "clearflask.test.", "foo.clearflask.test", "foo.clearflask.test.", "Foo.clearflask.test")) {
            assertTrue(domain, fetcher.getOrCreateCertAndKeypair(domain).isPresent());
        }
        assertEquals(Set.of("*.clearflask.test"), Set.copyOf(created));

        created.clear();
        for (String domain : List.of("foo.x.clearflask.test", "foo.x.clearflask.test.", "foo.x.clearflask.test..", ".foo.clearflask.test", "foo", "foo.", ".", "")) {
            assertFalse(domain, fetcher.getOrCreateCertAndKeypair(domain).isPresent());
        }
        assertEquals(List.of(), created);
    }

    @Test(timeout = 20_000L)
    public void backoffExpires() {
        when(config.failureBackoffMin()).thenReturn(Duration.ofMillis(100));
        fail = true;
        assertFalse(fetcher.getOrCreateCertAndKeypair("broken.test").isPresent());
        Uninterruptibles.sleepUninterruptibly(200, TimeUnit.MILLISECONDS);
        fail = false;
        assertTrue(fetcher.getOrCreateCertAndKeypair("broken.test").isPresent());
    }

    @Test(timeout = 20_000L)
    public void servesExistingCertWhileRenewingOnce() {
        blocked = new CountDownLatch(1);
        when(certStore.getCert(anyString(), anyBoolean())).thenReturn(Optional.of(cert("renew.test", Duration.ofDays(1))));
        for (int i = 0; i < 5; i++) {
            assertTrue(fetcher.getOrCreateCertAndKeypair("renew.test").isPresent());
        }
        Uninterruptibles.sleepUninterruptibly(200, TimeUnit.MILLISECONDS);
        assertEquals(1, attempts.get());
        blocked.countDown();
    }

    private static CertModel cert(String domain, Duration validFor) {
        Instant expiresAt = Instant.now().plus(validFor);
        return new CertModel(domain, "cert", "chain", ImmutableList.of(domain),
                Instant.now(), expiresAt, expiresAt.getEpochSecond(), null);
    }

    private void inject(String name, Object value) throws Exception {
        Field field = CertFetcherImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(fetcher, value);
    }
}
