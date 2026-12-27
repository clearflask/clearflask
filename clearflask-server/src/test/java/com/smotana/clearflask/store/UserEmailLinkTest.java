// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.amazonaws.services.dynamodbv2.document.spec.DeleteItemSpec;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.name.Names;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.api.model.UserUpdate;
import com.smotana.clearflask.api.model.UserUpdateAdmin;
import com.smotana.clearflask.store.ProjectStore.SearchEngine;
import com.smotana.clearflask.store.UserStore.IdentifierType;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.elastic.ElasticUtil;
import com.smotana.clearflask.store.impl.DynamoElasticUserStore;
import com.smotana.clearflask.store.mysql.MysqlUtil;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.util.StringableSecretKey;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.util.WebhookService;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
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
    @Inject
    private SingleTable singleTable;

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
    public void linkingResetsAccessOfUserWithUnprovenEmail() {
        UserModel existing = createUser(false);
        store.updateUser(projectId, existing.getUserId(), UserUpdate.builder().browserPushToken("push").password("hash").build());
        String token = store.createToken(projectId, existing.getUserId(), Duration.ofDays(1));
        UserSession session = createSession(existing);

        UserModel linked = sso("guid", EMAIL, null).get();

        assertEquals(existing.getUserId(), linked.getUserId());
        assertEquals("guid", linked.getSsoGuid());
        assertEquals(Boolean.TRUE, linked.getEmailVerified());
        assertNull(linked.getPassword());
        assertNull(linked.getBrowserPushToken());
        assertEquals(linked, store.getUser(projectId, existing.getUserId()).get());
        assertEquals(Optional.empty(), store.getSession(session.getSessionId()));
        assertEquals(Optional.empty(), store.getUserByIdentifier(projectId, IdentifierType.BROWSER_PUSH, "push"));
        assertEquals(Optional.of(linked), store.getUserByIdentifier(projectId, IdentifierType.EMAIL, EMAIL));
    }

    @Test(timeout = 20_000L)
    public void linkingKeepsAccessOfUserWithProvenEmail() {
        UserModel existing = createUser("victim", EMAIL, null, true);
        UserSession session = createSession(existing);
        assertEquals(existing.getUserId(), sso("guid", EMAIL, null).get().getUserId());
        assertEquals(Optional.of(session), store.getSession(session.getSessionId()));
    }

    @Test(timeout = 20_000L)
    public void linkingByIntegrationKeepsAccessButVouchesForNothing() {
        UserModel existing = createUser(false);
        UserSession session = createSession(existing);
        UserModel linked = store.createOrGet(projectId, "github-1", Optional.of(EMAIL), Optional.empty(), false);
        assertEquals(existing.getUserId(), linked.getUserId());
        assertNull(intercomIdentity(linked));
        assertEquals(Optional.of(session), store.getSession(session.getSessionId()));
    }

    @Test(timeout = 20_000L)
    public void linkingRemovesPreviousLoginOfUserWithUnprovenEmail() {
        for (Boolean emailVerified : new Boolean[]{false, null}) {
            String suffix = "-" + emailVerified;
            String email = "victim" + suffix + "@example.com";
            UserModel existing = createUser("victim", email, "previous" + suffix, emailVerified);
            UserSession session = createSession(existing);
            // Integrations must not hide the guid that has to be removed
            assertEquals(existing, store.createOrGet(projectId, "github" + suffix, Optional.of(email), Optional.empty(), false));

            assertEquals(existing.getUserId(), sso("guid" + suffix, email, null).get().getUserId());

            assertEquals(Optional.empty(), store.getSession(session.getSessionId()));
            assertEquals(Optional.empty(), store.getUserByIdentifier(projectId, IdentifierType.GUID, "previous" + suffix));
            assertEquals(Optional.empty(), sso("previous" + suffix, email, false));
            assertEquals(existing.getUserId(), sso("guid" + suffix, email, null).get().getUserId());
            // Can still be linked again by a login that proves the email
            assertEquals(existing.getUserId(), sso("previous" + suffix, email, true).get().getUserId());
            assertEquals(existing.getUserId(), sso("guid" + suffix, email, null).get().getUserId());
        }
    }

    @Test(timeout = 20_000L)
    public void linkingKeepsPreviousLoginOfUserWithProvenEmail() {
        UserModel existing = createUser("victim", EMAIL, "previous", true);
        sso("guid", EMAIL, null);
        assertEquals(existing.getUserId(), sso("previous", EMAIL, false).get().getUserId());
    }

    @Test(timeout = 20_000L)
    public void linkingKeepsAccountOfProject() {
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.isAdmin("account")).thenReturn(true);
        when(projectStore.getProject(projectId, true)).thenReturn(Optional.of(project));
        UserModel existing = createUser("teammate", EMAIL, "account", null);
        sso("guid", EMAIL, true);
        assertEquals(existing.getUserId(), store.getUserByIdentifier(projectId, IdentifierType.GUID, "account").get().getUserId());
    }

    @Test(timeout = 20_000L)
    public void firstLoginResetsAccessWhenLinkedWithoutLogin() {
        UserModel existing = createUser(false);
        store.updateUser(projectId, existing.getUserId(), UserUpdate.builder().browserPushToken("push").password("hash").build());
        UserSession session = createSession(existing);
        store.createOrGet(projectId, "guid", Optional.of(EMAIL), Optional.empty(), false);
        // Neither of these prove the email
        sso("guid", EMAIL, false);
        sso("guid", "other@example.com", true);
        assertEquals(Optional.of(session), store.getSession(session.getSessionId()));

        UserModel loggedIn = sso("guid", EMAIL, null).get();

        assertEquals(existing.getUserId(), loggedIn.getUserId());
        assertEquals(Boolean.TRUE, loggedIn.getEmailVerified());
        assertNull(loggedIn.getPassword());
        assertEquals(loggedIn, store.getUser(projectId, existing.getUserId()).get());
        assertEquals(Optional.empty(), store.getSession(session.getSessionId()));
        assertEquals(Optional.empty(), store.getUserByIdentifier(projectId, IdentifierType.BROWSER_PUSH, "push"));

        // Only the first time
        UserSession ownSession = createSession(loggedIn);
        sso("guid", EMAIL, null);
        assertEquals(Optional.of(ownSession), store.getSession(ownSession.getSessionId()));
    }

    @Test(timeout = 20_000L)
    public void loginKeepsAccessOfUserFromBeforeEmailWasTracked() {
        UserModel legacy = createUser("legacy", EMAIL, "guid", null);
        UserSession session = createSession(legacy);
        assertEquals(Boolean.TRUE, sso("guid", EMAIL, null).get().getEmailVerified());
        assertEquals(Optional.of(session), store.getSession(session.getSessionId()));
    }

    @Test(timeout = 20_000L)
    public void ssoTokenThatLinkedRemainsUsable() {
        createUser(false);
        Date issuedAt = new Date(Instant.now().minusSeconds(60).toEpochMilli());
        assertTrue(sso("guid", EMAIL, null, issuedAt).isPresent());
        assertTrue(sso("guid", EMAIL, null, issuedAt).isPresent());
    }

    @Test(timeout = 20_000L)
    public void intercomIdentityOnlyForVerifiedEmail() {
        assertEquals("hash", intercomIdentity(sso("vouched", "a@example.com", null).get()));
        assertEquals("hash", intercomIdentity(sso("verified", "b@example.com", true).get()));
        assertNull(intercomIdentity(sso("unverified", "c@example.com", false).get()));
        // Verified later
        assertEquals("hash", intercomIdentity(sso("unverified", "c@example.com", true).get()));
        // Never downgraded by a later login
        assertEquals("hash", intercomIdentity(sso("unverified", "c@example.com", false).get()));

        // User created before the flag was tracked for logins
        UserModel legacy = createUser("legacy", "d@example.com", "legacy", null);
        assertEquals("hash", intercomIdentity(legacy));
        assertEquals("hash", intercomIdentity(sso("legacy", "other@example.com", false).get()));
        store.updateUser(projectId, legacy.getUserId(), UserUpdateAdmin.builder().email("e@example.com").build());
        assertNull(intercomIdentity(store.getUser(projectId, legacy.getUserId()).get()));

        createUser("legacy2", "f@example.com", "legacy2", null);
        assertNull(intercomIdentity(sso("legacy2", "f@example.com", false).get()));
    }

    @Test(timeout = 20_000L)
    public void emailChangeClearsVerified() {
        UserModel user = createUser("user", EMAIL, null, true);
        assertEquals(Boolean.TRUE, store.updateUser(projectId, user.getUserId(), UserUpdate.builder().name("new").email(EMAIL).build()).getUser().getEmailVerified());

        UserModel changed = store.updateUser(projectId, user.getUserId(), UserUpdate.builder().email("ceo@example.com").build()).getUser();
        assertNull(changed.getEmailVerified());
        assertNull(intercomIdentity(changed));
        assertNull(store.getUser(projectId, user.getUserId()).get().getEmailVerified());

        store.updateUser(projectId, user.getUserId(), UserUpdate.builder().email("mine@example.com").build(), true);
        assertEquals(Boolean.TRUE, store.getUser(projectId, user.getUserId()).get().getEmailVerified());

        store.updateUser(projectId, user.getUserId(), UserUpdateAdmin.builder().email("admin@example.com").build());
        assertNull(store.getUser(projectId, user.getUserId()).get().getEmailVerified());
    }

    @Test(timeout = 20_000L)
    public void deletesManyUsersWithSeveralIdentifiers() {
        ImmutableList.Builder<String> userIds = ImmutableList.builder();
        ImmutableList.Builder<UserSession> sessions = ImmutableList.builder();
        for (int i = 0; i < 30; i++) {
            UserModel user = createUser("user" + i, "user" + i + "@example.com", "guid" + i, null);
            userIds.add(user.getUserId());
            sessions.add(createSession(user));
        }
        store.deleteUsers(projectId, userIds.build());
        userIds.build().forEach(userId -> assertEquals(Optional.empty(), store.getUser(projectId, userId)));
        sessions.build().forEach(session -> assertEquals(Optional.empty(), store.getSession(session.getSessionId())));
        // Same person can sign up again
        createUser("again", "user29@example.com", "guid29", null);
    }

    @Test(timeout = 20_000L)
    public void leftoverIdentifierIsRemoved() {
        UserModel user = createUser(false);
        TableSchema<UserModel> userSchema = singleTable.parseTableSchema(UserModel.class);
        userSchema.table().deleteItem(new DeleteItemSpec().withPrimaryKey(userSchema.primaryKey(user)));

        assertEquals(Optional.empty(), store.getUserByIdentifier(projectId, IdentifierType.EMAIL, EMAIL));
        createUser(false);
    }

    private UserSession createSession(UserModel user) {
        return store.createSession(user, Instant.now().plusSeconds(3600).getEpochSecond());
    }

    private String intercomIdentity(UserModel user) {
        return user.toUserMe(email -> "hash", mock(Sanitizer.class)).getIntercomIdentity();
    }

    private UserModel createUser(String name, String email, String guid, Boolean emailVerified) {
        return store.createUser(new UserModel(
                projectId, IdUtil.randomId(), guid, null, name, email,
                emailVerified, null, null, null, true, 0, null, null, null, Instant.now(),
                null, null, null, null, null, null, null, ImmutableSet.of())).getUser();
    }

    private UserModel createUser(boolean isMod) {
        return store.createUser(new UserModel(
                projectId, IdUtil.randomId(), null, isMod ? true : null, "victim", EMAIL,
                null, null, null, null, true, 0, null, null, null, Instant.now(),
                null, null, null, null, null, null, null, ImmutableSet.of())).getUser();
    }

    private Optional<UserModel> sso(String guid, String email, Object emailVerified) {
        return sso(guid, email, emailVerified, null);
    }

    private Optional<UserModel> sso(String guid, String email, Object emailVerified, Date issuedAt) {
        Map<String, Object> claims = new HashMap<>(Map.of("guid", guid, "email", email, "name", "someone"));
        if (emailVerified != null) {
            claims.put("email_verified", emailVerified);
        }
        return store.ssoCreateOrGet(projectId, SECRET, Jwts.builder()
                .setClaims(claims)
                .setIssuedAt(issuedAt)
                .signWith(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"), SignatureAlgorithm.HS256)
                .compact());
    }
}
