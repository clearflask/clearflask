// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.amazonaws.auth.internal.SignerConstants;
import com.google.common.collect.ImmutableList;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.ContentStore.ContentType;
import com.smotana.clearflask.store.ContentStore.ContentUrl;
import com.smotana.clearflask.testutil.AbstractTest;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.NameValuePair;
import org.apache.http.client.utils.URLEncodedUtils;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.ws.rs.WebApplicationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

@Slf4j
public class LocalDiskContentStoreTest extends AbstractTest {

    private static final String PROJECT_ID = "my-project";
    private static final String USER_ID = "my-user";
    private static final String FILE_NAME = "profilepic.jpeg";
    private static final String PROXY_URL = "https://localhost:8080/api/v1/project/my-project/content/proxy/userId/my-user/file/profilepic.jpeg";

    @Rule
    public TemporaryFolder baseDir = new TemporaryFolder();

    @Inject
    private ContentStore store;

    private Duration signedUrlExpiry = Duration.ofDays(1);

    @Override
    protected void configure() {
        super.configure();

        install(Modules.override(
                LocalDiskContentStore.module()
        ).with(new AbstractModule() {
            @Override
            protected void configure() {
                install(ConfigSystem.overrideModule(LocalDiskContentStore.Config.class, om -> {
                    om.override(om.id().baseDir()).withValue(baseDir.getRoot().getAbsolutePath());
                    om.override(om.id().signedUrlExpiry()).withValue(signedUrlExpiry);
                }));
            }
        }));
    }

    @Test(timeout = 10_000L)
    public void testSigned() throws Exception {
        String signedUrl = store.signUrl(upload());
        assertTrue(signedUrl, signedUrl.startsWith(PROXY_URL + "?"));
        assertEquals(200, get(signedUrl));

        assertEquals("Unsigned", 403, get(PROXY_URL));
        assertEquals("Tampered signature", 403, get(signedUrl.substring(0, signedUrl.length() - 4) + "zzzz"));
        assertEquals("Extended expiry", 403, get(signedUrl.replace("X-Amz-Expires=", "X-Amz-Expires=9")));
        assertEquals("Changed date", 403, get(signedUrl.replace("X-Amz-Date=2", "X-Amz-Date=3")));
        assertEquals("Different file", 403, get(signedUrl.replace(FILE_NAME, "other.jpeg")));
        assertEquals("Different user", 403, get(signedUrl.replace(USER_ID, "other-user")));
        assertEquals("Different project", 403, get(signedUrl.replace(PROJECT_ID, "other-project")));
        assertEquals("Parent directory", 400, get(signedUrl.replace(USER_ID, "%2E%2E")));
    }

    @Test(timeout = 10_000L)
    public void testStoredUrlsAreSignedAgain() throws Exception {
        ContentUrl contentUrl = upload();
        for (String storedUrl : new String[]{
                contentUrl.getUrl(),
                contentUrl.getUrl().replace("https://", "http://"),
                PROXY_URL,
                PROXY_URL.replace("https://localhost:8080/", "http://previous.example.com/"),
                PROXY_URL + "?X-Amz-Date=20200101T000000Z&X-Amz-Expires=60&X-Amz-Signature=old"}) {
            Optional<String> signedUrlOpt = store.signUrl(PROJECT_ID, storedUrl);
            assertTrue(storedUrl, signedUrlOpt.isPresent());
            assertEquals(storedUrl, 200, get(signedUrlOpt.get()));
        }
        assertEquals(Optional.empty(), store.signUrl("other-project", contentUrl.getUrl()));
        assertEquals(Optional.empty(), store.signUrl(PROJECT_ID, "https://example.com/avatar.jpeg"));

        store.deleteAsUser(PROJECT_ID, USER_ID, store.signUrl(contentUrl));
        assertEquals(404, get(store.signUrl(contentUrl)));
    }

    @Test(timeout = 10_000L)
    public void testLinkToPreviousDomainDoesNotLeadThere() throws Exception {
        assertEquals("https://content.clearflask.selfhost/img/ugc/my-project/my-user/profilepic.jpeg",
                store.parseContentUrl(PROXY_URL.replace("localhost:8080", "previous.example.com")).get().getUrl());
        assertEquals(PROXY_URL, store.parseContentUrl(PROXY_URL).get().getUrl());
        assertEquals(Optional.empty(), store.parseContentUrl("https://example.com/img/ugc/my-project/my-user/profilepic.jpeg"));
    }

    @Test(timeout = 10_000L)
    public void testUserIdWithColon() throws Exception {
        String userId = "jira-712020:1b2c3d4e";
        ContentUrl contentUrl = store.upload(PROJECT_ID, userId, ContentType.JPEG, new ByteArrayInputStream(new byte[]{1, 2, 3}), 3, FILE_NAME);
        String signedUrl = store.signUrl(contentUrl);
        assertEquals(200, get(signedUrl));
        assertEquals(200, get(store.signUrl(PROJECT_ID, signedUrl).get()));

        store.deleteProfilePics(PROJECT_ID, ImmutableList.of("a/b", userId));
        assertEquals(404, get(signedUrl));
    }

    @Test(timeout = 10_000L)
    public void testExpiredAndKeyPersisted() throws Exception {
        String signedUrl = store.signUrl(upload());
        assertEquals(200, get(signedUrl));
        assertEquals(32, Files.size(baseDir.getRoot().toPath().resolve(".url-signing-key")));

        cleanup();
        signedUrlExpiry = Duration.ofHours(-2);
        setup();

        assertEquals("Valid after restart", 200, get(signedUrl));
        assertEquals("Expired", 403, get(store.signUrl(PROJECT_ID, signedUrl).get()));
    }

    @Test(timeout = 10_000L)
    public void testRead() throws Exception {
        try (InputStream content = store.read(upload()).get()) {
            assertArrayEquals(new byte[]{1, 2, 3}, content.readAllBytes());
        }
        String prefix = "https://content.clearflask.selfhost/img/ugc/" + PROJECT_ID + "/";
        for (String path : new String[]{
                USER_ID + "/missing.jpeg", USER_ID + "/" + "a".repeat(300) + ".jpeg", "a".repeat(300) + "/a.jpeg",
                "../a.jpeg", USER_ID + "/a\0.jpeg", USER_ID + "/a%2Fb.jpeg"}) {
            assertEquals(path, Optional.empty(), store.parseContentUrl(prefix + path).flatMap(store::read));
        }
    }

    private ContentUrl upload() {
        return store.upload(PROJECT_ID, USER_ID, ContentType.JPEG, new ByteArrayInputStream(new byte[]{1, 2, 3}), 3, FILE_NAME);
    }

    private int get(String url) {
        URI uri = URI.create(url);
        String[] path = uri.getPath().split("/");
        Map<String, String> params = URLEncodedUtils.parse(uri, StandardCharsets.UTF_8).stream()
                .collect(Collectors.toMap(NameValuePair::getName, NameValuePair::getValue));
        try {
            store.proxy(path[4], path[8], path[10], null, null,
                    params.get(SignerConstants.X_AMZ_DATE), null,
                    params.get(SignerConstants.X_AMZ_EXPIRES), null,
                    params.get(SignerConstants.X_AMZ_SIGNATURE));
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
