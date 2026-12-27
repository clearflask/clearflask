// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.github;

import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.kohsuke.github.GHException;
import org.kohsuke.github.GHUserInstallationRepositories;
import org.kohsuke.github.GitHub;
import org.kohsuke.github.HttpException;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class GitHubClientProviderImplTest {

    private final AtomicInteger requests = new AtomicInteger();
    private HttpServer server;
    private GitHub client;
    private volatile int status;
    private volatile Map<String, String> headers;

    @Before
    public void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            headers.forEach(exchange.getResponseHeaders()::add);
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        client = GitHubClientProviderImpl.newClientBuilder()
                .withEndpoint("http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort())
                .withOAuthToken("token")
                .build();
    }

    @After
    public void teardown() {
        server.stop(0);
    }

    @Test(timeout = 10_000L)
    public void rateLimitFailsRightAway() {
        assertRateLimited(403, Map.of(
                "X-RateLimit-Limit", "5000",
                "X-RateLimit-Remaining", "0",
                "X-RateLimit-Reset", String.valueOf(Instant.now().plusSeconds(3600L).getEpochSecond())));
        assertRateLimited(403, Map.of("Retry-After", "60"));
        assertRateLimited(429, Map.of());
    }

    @Test(timeout = 10_000L)
    public void lostPermissionIsNotRateLimit() {
        HttpException ex = request(403, Map.of());
        assertEquals(403, ex.getResponseCode());
        assertFalse(GitHubClientProviderImpl.isRateLimited(ex));
    }

    @Test(timeout = 10_000L)
    public void rateLimitIsNotMistakenForInvalidCredentials() throws Exception {
        AtomicInteger loads = new AtomicInteger();
        GitHubClientProviderImpl provider = new GitHubClientProviderImpl();
        provider.installationCache = CacheBuilder.newBuilder().build(CacheLoader.from(installationId -> {
            loads.incrementAndGet();
            return new GitHubClientProvider.GitHubInstallation(client, () -> true);
        }));

        status = 403;
        headers = Map.of("Retry-After", "60");
        IOException ex = assertThrows(IOException.class, () -> provider.getInstallationClient(1L));
        assertTrue(GitHubClientProviderImpl.isRateLimited(ex));
        assertEquals(1, loads.get());

        status = 401;
        headers = Map.of();
        ex = assertThrows(IOException.class, () -> provider.getInstallationClient(1L));
        assertFalse(GitHubClientProviderImpl.isRateLimited(ex));
        assertEquals(2, loads.get());
    }

    @Test(timeout = 10_000L)
    public void rateLimitIsRecognizedInPagedListing() {
        status = 403;
        headers = Map.of("Retry-After", "60");
        GHException ex = assertThrows(GHException.class, () -> GHUserInstallationRepositories.list(client, 1L).iterator().hasNext());
        assertTrue(GitHubClientProviderImpl.isRateLimited(ex));
    }

    private void assertRateLimited(int status, Map<String, String> headers) {
        assertTrue(GitHubClientProviderImpl.isRateLimited(request(status, headers)));
    }

    private HttpException request(int status, Map<String, String> headers) {
        this.status = status;
        this.headers = headers;
        requests.set(0);
        HttpException ex = assertThrows(HttpException.class, () -> client.getRepositoryById(1L));
        assertEquals(1, requests.get());
        return ex;
    }
}
