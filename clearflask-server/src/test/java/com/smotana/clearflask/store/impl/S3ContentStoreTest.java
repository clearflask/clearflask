// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.amazonaws.services.s3.AmazonS3;
import com.amazonaws.services.s3.model.AmazonS3Exception;
import com.amazonaws.services.s3.model.S3Object;
import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.testutil.AbstractTest;
import com.sun.net.httpserver.HttpServer;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.junit.After;
import org.junit.Test;

import javax.ws.rs.WebApplicationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@Slf4j
public class S3ContentStoreTest extends AbstractTest {

    @Inject
    private ContentStore store;

    private final List<String> upstreamRequests = new CopyOnWriteArrayList<>();
    private final AmazonS3 s3 = mock(AmazonS3.class);
    private HttpServer upstream;
    private volatile byte[] storedKey;
    private volatile byte[] keyStoredByOther;
    private volatile AmazonS3Exception storeFailure;

    @Override
    @SneakyThrows
    protected void configure() {
        super.configure();

        upstream = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        upstream.createContext("/", exchange -> {
            upstreamRequests.add(exchange.getRequestURI().getPath());
            byte[] body = new byte[]{1, 2, 3};
            exchange.getResponseHeaders().add("Content-Type", "image/jpeg");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();

        when(s3.getObject(anyString(), anyString())).thenAnswer(i -> {
            if (storeFailure != null) {
                throw storeFailure;
            }
            if (storedKey == null) {
                throw s3Exception(404);
            }
            S3Object object = new S3Object();
            object.setObjectContent(new ByteArrayInputStream(storedKey));
            return object;
        });
        when(s3.putObject(anyString(), anyString(), any(InputStream.class), any())).thenAnswer(i -> {
            storedKey = i.<InputStream>getArgument(2).readAllBytes();
            if (keyStoredByOther != null) {
                storedKey = keyStoredByOther;
            }
            return null;
        });
        bind(AmazonS3.class).toInstance(s3);
        when(s3.generatePresignedUrl(any(), any(), any(), any())).thenReturn(new URL("http://upstream/?X-Amz-Signature=server"));
        install(Modules.override(
                S3ContentStore.module()
        ).with(new AbstractModule() {
            @Override
            protected void configure() {
                install(ConfigSystem.overrideModule(S3ContentStore.Config.class, om -> {
                    om.override(om.id().scheme()).withValue("http");
                    om.override(om.id().hostname()).withValue("127.0.0.1:" + upstream.getAddress().getPort());
                    om.override(om.id().proxyEnabled()).withValue(true);
                }));
            }
        }));
    }

    @After
    @Override
    public void cleanup() throws Exception {
        upstream.stop(0);
        super.cleanup();
    }

    @Test(timeout = 10_000L)
    public void testProxy() throws Exception {
        assertEquals(200, proxy(sign("my-user"), "my-project", "my-user", "profilepic.jpeg"));
        assertEquals(ImmutableList.of("/img/ugc/my-project/my-user/profilepic.jpeg"), upstreamRequests);
    }

    @Test(timeout = 10_000L)
    public void testProxyRequiresOwnSignature() throws Exception {
        assertEquals(403, proxy("my-project", "my-user", "profilepic.jpeg"));
        assertEquals(403, proxy(sign("other-user"), "my-project", "my-user", "profilepic.jpeg"));
        assertEquals(ImmutableList.of(), upstreamRequests);
    }

    @Test(timeout = 10_000L)
    public void testUserIdWithColonAndEncodedLinks() throws Exception {
        String userId = "jira-712020:1b2c3d4e";
        for (String storedUserId : ImmutableList.of(userId, "jira-712020%3A1b2c3d4e", "jira-712020%253A1b2c3d4e")) {
            assertEquals(200, proxy(sign(storedUserId), "my-project", userId, "profilepic.jpeg"));
        }
        assertEquals(Optional.empty(), store.signUrl("my-project", url("%2E%2E")));
        assertEquals(Optional.empty(), store.signUrl("my-project", url("a%252Fb")));
    }

    @Test(timeout = 10_000L)
    public void testSigningKeyStoredByOtherServerWins() throws Exception {
        keyStoredByOther = otherKey();
        sign("my-user");
        assertArrayEquals(keyStoredByOther, ((S3ContentStore) store).signingKey);
        assertEquals(200, proxy(sign("my-user"), "my-project", "my-user", "profilepic.jpeg"));
    }

    @Test(timeout = 10_000L)
    public void testSigningKeyIsStoredOnceAvailable() throws Exception {
        storeFailure = s3Exception(503);
        String signed = sign("my-user");
        sign("my-user");
        verify(s3, times(1)).getObject(anyString(), anyString());
        assertNull(storedKey);

        storeFailure = null;
        ((S3ContentStore) store).signingKeyLoadedAt = Instant.now().minusSeconds(11);
        assertEquals(200, proxy(signed, "my-project", "my-user", "profilepic.jpeg"));
        assertArrayEquals(((S3ContentStore) store).signingKey, storedKey);

        // Not lost if the store is unavailable later
        storeFailure = s3Exception(503);
        ((S3ContentStore) store).signingKeyLoadedAt = Instant.EPOCH;
        assertEquals(200, proxy(signed, "my-project", "my-user", "profilepic.jpeg"));
        assertArrayEquals(((S3ContentStore) store).signingKey, storedKey);
    }

    @Test(timeout = 10_000L)
    public void testLinkSignedByOtherServer() throws Exception {
        sign("my-user");
        byte[] previousKey = storedKey;
        storedKey = otherKey();
        S3ContentStore s3Store = (S3ContentStore) store;
        String signedByOther = ContentLinks.signProxyUrl(storedKey, "http", "localhost", s3Store.parseContentUrl(url("my-user")).get(), Duration.ofHours(1));
        clearInvocations(s3);
        // Not loaded again for every invalid link
        assertEquals(403, proxy(signedByOther, "my-project", "my-user", "profilepic.jpeg"));
        verify(s3, never()).getObject(anyString(), anyString());
        assertArrayEquals(previousKey, s3Store.signingKey);

        s3Store.signingKeyLoadedAt = Instant.now().minusSeconds(11);
        assertEquals(200, proxy(signedByOther, "my-project", "my-user", "profilepic.jpeg"));
        assertEquals(200, proxy(sign("my-user"), "my-project", "my-user", "profilepic.jpeg"));
        verify(s3, times(1)).getObject(anyString(), anyString());
    }

    private static byte[] otherKey() {
        return ContentLinks.generateSigningKey();
    }

    private static AmazonS3Exception s3Exception(int statusCode) {
        AmazonS3Exception ex = new AmazonS3Exception("expected");
        ex.setStatusCode(statusCode);
        return ex;
    }

    private String url(String userId) {
        return "http://127.0.0.1:" + upstream.getAddress().getPort() + "/img/ugc/my-project/" + userId + "/profilepic.jpeg";
    }

    private String sign(String userId) {
        return store.signUrl("my-project", url(userId)).orElseThrow();
    }

    @Test(timeout = 10_000L)
    public void testProxyRejectsUnsafeSegments() throws Exception {
        for (String unsafe : new String[]{null, "", ".", "..", "?list-type=2", "a/b", "a?b", "a#b", "a%2Fb", "a\\b", "a\n"}) {
            assertEquals("project " + unsafe, 404, proxy(unsafe, "my-user", "a.jpeg"));
            assertEquals("user " + unsafe, 404, proxy("my-project", unsafe, "a.jpeg"));
            assertEquals("object " + unsafe, 404, proxy("my-project", "my-user", unsafe));
        }
        assertEquals(ImmutableList.of(), upstreamRequests);
    }

    @Test(timeout = 10_000L)
    public void testReadMissing() throws Exception {
        AmazonS3Exception missing = new AmazonS3Exception("missing");
        missing.setStatusCode(404);
        doThrow(missing).when(s3).getObject(anyString(), anyString());
        String prefix = "http://127.0.0.1:" + upstream.getAddress().getPort() + "/img/ugc/my-project/";
        assertEquals(Optional.empty(), store.read(store.parseContentUrl(prefix + "my-user/a.jpeg").get()));
        verify(s3).getObject(anyString(), eq("img/ugc/my-project/my-user/a.jpeg"));

        for (String path : new String[]{"my-user/" + "a".repeat(2000) + ".jpeg", "../a.jpeg"}) {
            assertEquals(path, Optional.empty(), store.parseContentUrl(prefix + path).flatMap(store::read));
        }
        verifyNoMoreInteractions(s3);
    }

    private int proxy(String projectId, String userId, String object) {
        return proxy("http://localhost?X-Amz-Date=20260101T000000Z&X-Amz-Expires=60&X-Amz-Signature=sig", projectId, userId, object);
    }

    private int proxy(String signedUrl, String projectId, String userId, String object) {
        Map<String, String> params = Splitter.on('&').withKeyValueSeparator('=').split(URI.create(signedUrl).getQuery());
        try {
            store.proxy(projectId, userId, object, null, null, params.get("X-Amz-Date"), null, params.get("X-Amz-Expires"), null, params.get("X-Amz-Signature"));
            throw new AssertionError("Expected a response to be thrown");
        } catch (WebApplicationException ex) {
            if (ex.getResponse().getStatus() == 200) {
                // Not held in memory as clients may be slow to read it
                assertTrue(ex.getResponse().getEntity() instanceof InputStream);
                try (InputStream content = (InputStream) ex.getResponse().getEntity()) {
                    assertArrayEquals(new byte[]{1, 2, 3}, content.readAllBytes());
                } catch (IOException ioException) {
                    throw new AssertionError(ioException);
                }
                assertEquals("3", ex.getResponse().getHeaderString("Content-Length"));
            }
            return ex.getResponse().getStatus();
        }
    }
}
