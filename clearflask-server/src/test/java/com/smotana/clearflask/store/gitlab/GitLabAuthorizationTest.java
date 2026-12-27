// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.gitlab;

import com.google.gson.Gson;
import com.google.inject.Inject;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.security.limiter.rate.RateLimiter;
import com.smotana.clearflask.store.GitLabStore.GitLabAuthorization;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.sun.net.httpserver.HttpServer;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import org.apache.http.HttpVersion;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.message.BasicStatusLine;
import org.junit.Before;
import org.junit.Test;
import org.mockito.stubbing.Answer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class GitLabAuthorizationTest extends AbstractTest {

    private static final String INSTANCE_URL = "https://gitlab.com";
    private static final String REFRESHED = "{\"access_token\":\"fresh\",\"refresh_token\":\"refresh2\",\"expires_in\":7200}";

    @Inject
    private SingleTable singleTable;

    private final GitLabStoreImpl store = new GitLabStoreImpl();
    private final OutboundUrlGuard outboundUrlGuard = mock(OutboundUrlGuard.class);
    private final OutboundUrlGuard.Deadline deadline = mock(OutboundUrlGuard.Deadline.class);
    private TableSchema<GitLabAuthorization> authorizationSchema;

    @Override
    protected void configure() {
        super.configure();

        install(InMemoryDynamoDbProvider.module());
        install(SingleTableProvider.module());
    }

    @Before
    @Override
    public void setup() throws Exception {
        super.setup();

        GitLabStoreImpl.Config config = mock(GitLabStoreImpl.Config.class);
        when(config.oauthInstanceUrl()).thenReturn(INSTANCE_URL);
        when(config.clientId()).thenReturn("client");
        when(config.clientSecret()).thenReturn("secret");
        when(config.authExpiry()).thenReturn(Duration.parse(GitLabStoreImpl.Config.class.getMethod("authExpiry").getAnnotation(DefaultValue.class).value()));
        when(outboundUrlGuard.newClientBuilder()).thenAnswer(call -> HttpClients.custom());
        when(outboundUrlGuard.startDeadline()).thenReturn(deadline);
        authorizationSchema = singleTable.parseTableSchema(GitLabAuthorization.class);
        inject("config", config);
        inject("gson", new Gson());
        inject("outboundUrlGuard", outboundUrlGuard);
        inject("gitLabAuthorizationSchema", authorizationSchema);
    }

    @Test(timeout = 30_000L)
    public void refreshRenewsAllProjectsOfTheGrant() throws Exception {
        authorize(1L, "access", "refresh");
        authorize(2L, "access", "refresh");
        authorize(3L, "other", "refresh3");
        authorize(4L, "access", "refresh");
        respond(200, REFRESHED, () -> authorize(4L, "authorized again", "refresh4"));

        assertEquals("fresh", get(1L).get().getAccessToken());
        for (long projectId : new long[]{1L, 2L}) {
            assertEquals("refresh2", stored(projectId).getRefreshToken());
            assertTrue(stored(projectId).getTtlInEpochSec() > Instant.now().plus(Duration.ofDays(89)).getEpochSecond());
        }
        assertEquals("refresh3", stored(3L).getRefreshToken());
        assertEquals("fresh", get(2L).get().getAccessToken());
        verify(deadline, times(1)).execute(any(), any());
        assertEquals("authorized again", stored(4L).getAccessToken());
    }

    @Test(timeout = 30_000L)
    public void refreshTokenIsUsedOnceByConcurrentTasks() throws Exception {
        authorize(1L, "access", "refresh");
        authorize(2L, "access", "refresh");
        respond(200, REFRESHED, () -> Thread.sleep(300));
        CompletableFuture<?>[] tasks = new CompletableFuture<?>[4];
        for (int i = 0; i < tasks.length; i++) {
            long projectId = 1L + i % 2;
            tasks[i] = CompletableFuture.runAsync(() -> {
                try {
                    assertEquals("fresh", get(projectId).get().getAccessToken());
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
        }
        CompletableFuture.allOf(tasks).get(20, TimeUnit.SECONDS);
        verify(deadline, times(1)).execute(any(), any());
    }

    @Test(timeout = 30_000L)
    public void tokensStoredMeanwhileAreKept() throws Exception {
        for (int status : new int[]{200, 400}) {
            authorize(1L, "access", "refresh");
            respond(status, status == 200 ? REFRESHED : "{\"error\":\"invalid_grant\"}",
                    () -> put(1L, "elsewhere", "refresh5", Instant.now().plusSeconds(3600L).getEpochSecond()));
            assertTrue(get(1L).isPresent());
            assertEquals("elsewhere", stored(1L).getAccessToken());
            assertEquals("refresh5", stored(1L).getRefreshToken());
        }
    }

    @Test(timeout = 30_000L)
    public void onlyRejectedRefreshTokenIsDropped() throws Exception {
        authorize(1L, "access", "refresh");
        authorize(2L, "access", "refresh");
        respond(401, "{\"error\":\"invalid_client\"}", () -> {
        });
        assertEquals(Optional.empty(), get(1L));
        respond(503, "unavailable", () -> {
        });
        assertEquals(Optional.empty(), get(1L));
        assertEquals("refresh", stored(1L).getRefreshToken());

        respond(400, "{\"error\":\"invalid_grant\"}", () -> {
        });
        assertEquals(Optional.empty(), get(1L));
        assertNull(stored(2L).getRefreshToken());
        // As stored without one earlier
        authorize(3L, "access3", "");
        clearInvocations(deadline);
        assertEquals(Optional.empty(), get(3L));
        assertEquals(Optional.empty(), get(2L));
        verifyNoInteractions(deadline);
    }

    @Test(timeout = 30_000L)
    public void clientSendsOAuthToken() throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"id\":1}".getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            GitLabClientProviderImpl provider = new GitLabClientProviderImpl();
            Field field = GitLabClientProviderImpl.class.getDeclaredField("rateLimiter");
            field.setAccessible(true);
            field.set(provider, mock(RateLimiter.class));
            provider.getClient("project", "http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort(), "token")
                    .getApi().getUserApi().getCurrentUser();
            assertEquals("Bearer token", authorization.get());
        } finally {
            server.stop(0);
        }
    }

    private interface Action {
        void run() throws Exception;
    }

    private void respond(int status, String body, Action meanwhile) throws Exception {
        CloseableHttpResponse response = mock(CloseableHttpResponse.class);
        when(response.getStatusLine()).thenReturn(new BasicStatusLine(HttpVersion.HTTP_1_1, status, null));
        when(outboundUrlGuard.readBodyBounded(response)).thenReturn(body);
        doAnswer((Answer<CloseableHttpResponse>) call -> {
            meanwhile.run();
            return response;
        }).when(deadline).execute(any(), any());
    }

    /** With an expired access token */
    private void authorize(long gitlabProjectId, String accessToken, String refreshToken) {
        put(gitlabProjectId, accessToken, refreshToken, Instant.now().getEpochSecond() - 1);
    }

    private void put(long gitlabProjectId, String accessToken, String refreshToken, long expiresAt) {
        authorizationSchema.table().putItem(authorizationSchema.toItem(new GitLabAuthorization("account", INSTANCE_URL, gitlabProjectId,
                accessToken, refreshToken, expiresAt, Instant.now().plusSeconds(3600L).getEpochSecond())));
    }

    private GitLabAuthorization stored(long gitlabProjectId) {
        return authorizationSchema.fromItem(authorizationSchema.table().getItem(authorizationSchema.primaryKey(Map.of(
                "accountId", "account", "gitlabInstanceUrl", INSTANCE_URL, "projectId", gitlabProjectId))));
    }

    @SuppressWarnings("unchecked")
    private Optional<GitLabAuthorization> get(long gitlabProjectId) throws Exception {
        Method method = GitLabStoreImpl.class.getDeclaredMethod("getAccountAuthorizationForProject", String.class, String.class, long.class);
        method.setAccessible(true);
        return (Optional<GitLabAuthorization>) method.invoke(store, "account", INSTANCE_URL, gitlabProjectId);
    }

    private void inject(String name, Object value) throws Exception {
        Field field = GitLabStoreImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(store, value);
    }
}
