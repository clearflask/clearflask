// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.name.Names;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.api.model.UserUpdate;
import com.smotana.clearflask.store.ProjectStore.SearchEngine;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.elastic.ElasticUtil;
import com.smotana.clearflask.store.impl.DynamoElasticUserStore;
import com.smotana.clearflask.store.mysql.MysqlUtil;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.util.StringableSecretKey;
import com.smotana.clearflask.web.util.WebhookService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.elasticsearch.client.RestHighLevelClient;
import org.jooq.DSLContext;
import org.junit.Before;
import org.junit.Test;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Which logins may take over an existing user that has the same email. */
public class UserEmailLinkTest extends AbstractTest {

    private static final String SECRET = "0123456789012345678901234567890123456789";
    private static final String EMAIL = "victim@example.com";

    @Inject
    private UserStore store;
    @Inject
    private ProjectStore projectStore;

    private final String projectId = IdUtil.randomId();

    @Override
    protected void configure() {
        super.configure();
        bindMock(ProjectStore.class);
        bindMock(ContentStore.class);
        bindMock(WebhookService.class);
        bindMock(MysqlUtil.class);
        bindMock(ElasticUtil.class);
        bind(ServerSecret.class).annotatedWith(Names.named("cursor")).toInstance(mock(ServerSecret.class));
        bind(DSLContext.class).toInstance(mock(DSLContext.class, RETURNS_DEEP_STUBS));
        bind(RestHighLevelClient.class).toInstance(mock(RestHighLevelClient.class));
        install(Modules.override(
                InMemoryDynamoDbProvider.module(),
                SingleTableProvider.module(),
                DynamoElasticUserStore.module()
        ).with(new AbstractModule() {
            @Override
            protected void configure() {
                install(ConfigSystem.overrideModule(DynamoElasticUserStore.Config.class, om ->
                        om.override(om.id().tokenSignerPrivKey()).withValue(
                                new StringableSecretKey(Keys.secretKeyFor(SignatureAlgorithm.HS512)))));
            }
        }));
    }

    @Before
    public void setupMocks() {
        when(projectStore.getSearchEngineForProject(anyString())).thenReturn(SearchEngine.READWRITE_MYSQL);
    }

    @Test(timeout = 20_000L)
    public void ssoLinksToRegularUserUnlessUnverified() {
        UserModel existing = createUser(false);
        assertEquals(Optional.empty(), sso("attacker", EMAIL, false));
        assertEquals(Optional.empty(), sso("attacker", EMAIL, "false"));
        assertEquals(existing.getUserId(), sso("guid", EMAIL, null).get().getUserId());
        // Once linked the guid is enough
        assertEquals(existing.getUserId(), sso("guid", EMAIL, false).get().getUserId());
    }

    @Test(timeout = 20_000L)
    public void ssoLinksToModeratorOnlyWhenVerified() {
        UserModel existing = createUser(true);
        assertEquals(Optional.empty(), sso("guid", EMAIL, null));
        assertEquals(existing.getUserId(), sso("guid", EMAIL, true).get().getUserId());
    }

    @Test(timeout = 20_000L)
    public void ssoStillCreatesNewUsers() {
        UserModel existing = createUser(true);
        assertNotEquals(existing.getUserId(), sso("guid", "new@example.com", null).get().getUserId());
    }

    @Test(timeout = 20_000L)
    public void claimingEmailEvictsWhoeverUsedTheAccountBefore() {
        UserModel existing = createUser(false);
        store.updateUser(projectId, existing.getUserId(), UserUpdate.builder().password("attacker").email("renamed@example.com").build());
        store.updateUser(projectId, existing.getUserId(), UserUpdate.builder().email(EMAIL).build());
        String sessionId = store.createSession(existing, Instant.now().plusSeconds(3600).getEpochSecond(), true).getSessionId();

        UserModel claimed = store.claimVerifiedEmail(projectId, existing.getUserId(), EMAIL);

        assertEquals(Boolean.TRUE, claimed.getEmailVerified());
        assertNull(claimed.getPassword());
        assertNull(claimed.getEmailLastUpdated());
        assertNotNull(claimed.getAuthTokenValidityStart());
        assertEquals(EMAIL, claimed.getEmail());
        assertEquals(claimed, store.getUser(projectId, existing.getUserId()).get());
        assertEquals(Optional.empty(), store.getSession(sessionId));
        assertThrows(RuntimeException.class, () -> store.claimVerifiedEmail(projectId, existing.getUserId(), "other@example.com"));
    }

    @Test(timeout = 20_000L)
    public void linkingEvictsWhoeverUsedTheAccountBefore() {
        for (String method : new String[]{"sso", "account", "claim"}) {
            String email = method + "@example.com";
            UserModel existing = store.createUser(createUserModel(false, method + "-before@example.com").toBuilder()
                    .password("attacker").browserPushToken("push-" + method).build()).getUser();
            store.updateUser(projectId, existing.getUserId(), UserUpdate.builder().email(email).build());
            String sessionId = store.createSession(existing, Instant.now().plusSeconds(3600).getEpochSecond(), true).getSessionId();
            String token = store.createToken(projectId, existing.getUserId(), Duration.ofDays(1));
            String recoveryToken = store.createToken(projectId, existing.getUserId(), Duration.ofDays(1), false);
            assertTrue(store.verifyToken(recoveryToken).isPresent());

            UserModel linked;
            if ("sso".equals(method)) {
                // Issued long before linking
                linked = sso("guid-sso", email, null, Instant.now().minusSeconds(3600)).get();
                // Same page binding once more
                assertTrue(sso("guid-sso", email, null, Instant.now().minusSeconds(60)).isPresent());
                assertEquals(Optional.empty(), sso("guid-sso", email, null, Instant.now().minusSeconds(3600)));
            } else if ("account".equals(method)) {
                linked = store.createOrGet(projectId, "guid-account", Optional.of(email), Optional.empty(), true);
            } else {
                linked = store.claimVerifiedEmail(projectId, existing.getUserId(), email);
            }

            assertEquals(existing.getUserId(), linked.getUserId());
            assertNull(linked.getPassword());
            assertNull(linked.getBrowserPushToken());
            assertEquals(linked, store.getUser(projectId, existing.getUserId()).get());
            assertEquals(Optional.empty(), store.getSession(sessionId));
            assertEquals(Optional.empty(), store.verifyToken(token));
            assertEquals(Optional.empty(), store.verifyToken(recoveryToken));
            assertEquals(Optional.empty(), store.getUserByIdentifier(projectId, UserStore.IdentifierType.BROWSER_PUSH, "push-" + method));

            // Signing in again does not evict anyone
            String sessionIdNew = store.createSession(linked, Instant.now().plusSeconds(3600).getEpochSecond(), true).getSessionId();
            if (linked.getSsoGuid() != null) {
                store.createOrGet(projectId, linked.getSsoGuid(), Optional.of(email), Optional.empty(), false);
            }
            assertTrue(store.getSession(sessionIdNew).isPresent());
        }
    }

    @Test(timeout = 20_000L)
    public void previousEmailCanStillRecoverAfterSeveralChanges() {
        UserModel existing = createUser(false);
        store.updateUser(projectId, existing.getUserId(), UserUpdate.builder().email("one@example.com").build());
        String recoveryToken = store.createToken(projectId, existing.getUserId(), Duration.ofDays(1), false);
        store.updateUser(projectId, existing.getUserId(), UserUpdate.builder().email("two@example.com").build());
        assertTrue(store.verifyToken(recoveryToken).isPresent());
    }

    @Test
    public void sessionIsMarkedOnlyForHostCookies() {
        assertTrue(store.genUserSessionId(true).startsWith(UserStore.HOST_COOKIE_SESSION_ID_PREFIX));
        assertTrue(store.genUserSessionId(false).matches("[a-f0-9]{32}"));
    }

    private UserModel createUser(boolean isMod) {
        return store.createUser(createUserModel(isMod, EMAIL)).getUser();
    }

    private UserModel createUserModel(boolean isMod, String email) {
        return new UserModel(
                projectId, IdUtil.randomId(), null, isMod ? true : null, "victim", email,
                null, null, null, null, true, 0, null, null, null, Instant.now(),
                null, null, null, null, null, null, null, ImmutableSet.of());
    }

    private Optional<UserModel> sso(String guid, String email, Object emailVerified) {
        return sso(guid, email, emailVerified, null);
    }

    private Optional<UserModel> sso(String guid, String email, Object emailVerified, Instant issuedAt) {
        Map<String, Object> claims = new HashMap<>(Map.of("guid", guid, "email", email, "name", "someone"));
        if (emailVerified != null) {
            claims.put("email_verified", emailVerified);
        }
        return store.ssoCreateOrGet(projectId, SECRET, Jwts.builder()
                .setClaims(claims)
                .setIssuedAt(issuedAt == null ? null : Date.from(issuedAt))
                .signWith(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"), SignatureAlgorithm.HS256)
                .compact());
    }
}
