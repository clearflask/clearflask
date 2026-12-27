// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.amazonaws.services.s3.AmazonS3;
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
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.*;

@Slf4j
public class S3ContentStoreTest extends AbstractTest {

    @Inject
    private ContentStore store;

    private final List<String> upstreamRequests = new CopyOnWriteArrayList<>();
    private HttpServer upstream;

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

        bindMock(AmazonS3.class);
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
        assertEquals(200, proxy("my-project", "my-user", "profilepic.jpeg"));
        assertEquals(ImmutableList.of("/img/ugc/my-project/my-user/profilepic.jpeg"), upstreamRequests);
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

    private int proxy(String projectId, String userId, String object) {
        try {
            store.proxy(projectId, userId, object, null, "AWS4-HMAC-SHA256", "20260101T000000Z", "host", "60", "cred", "sig");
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
