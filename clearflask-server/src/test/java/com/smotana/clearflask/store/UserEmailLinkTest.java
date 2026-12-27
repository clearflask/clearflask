// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.amazonaws.services.dynamodbv2.document.Item;
import com.amazonaws.services.dynamodbv2.document.spec.DeleteItemSpec;
import com.amazonaws.services.dynamodbv2.model.AmazonDynamoDBException;
import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.web.security.ProjectAccess;
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableSet;
import com.google.common.hash.BloomFilter;
import com.google.common.hash.Funnels;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.name.Names;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.api.model.NotificationMethods;
import com.smotana.clearflask.api.model.NotificationMethodsOauth;
import com.smotana.clearflask.api.model.Onboarding;
import com.smotana.clearflask.api.model.SsoSignup;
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
import com.smotana.clearflask.util.BloomFilters;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.util.OAuthUtil.OAuthResult;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.util.StringableSecretKey;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.util.WebhookService;
import io.jsonwebtoken.CompressionCodec;
import io.jsonwebtoken.CompressionCodecs;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.elasticsearch.client.RestHighLevelClient;
import org.jooq.DSLContext;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import javax.crypto.spec.SecretKeySpec;
import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Login tokens and which logins may take over an existing user that has the same email. */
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
    public void browserPushTokenMovesToNextUserOfTheBrowser() {
        UserModel previous = store.createUser(createUserModel(false, null).toBuilder().ssoGuid("guid").browserPushToken("push").build()).getUser();
        UserModel next = createUser(false);

        store.updateUser(projectId, next.getUserId(), UserUpdate.builder().browserPushToken("push").build());
        assertNull(reload(previous).getBrowserPushToken());
        assertEquals("push", reload(next).getBrowserPushToken());
        assertEquals(next.getUserId(), store.getUserByIdentifier(projectId, IdentifierType.BROWSER_PUSH, "push").get().getUserId());

        UserModel guest = store.createUser(createUserModel(false, null).toBuilder().browserPushToken("push").build()).getUser();
        assertNull(reload(next).getBrowserPushToken());
        assertEquals(guest.getUserId(), store.getUserByIdentifier(projectId, IdentifierType.BROWSER_PUSH, "push").get().getUserId());

        // The guest has no other way to sign in
        assertThrows(ApiException.class, () -> store.updateUser(projectId, next.getUserId(), UserUpdate.builder().browserPushToken("push").build()));
        assertEquals("push", reload(guest).getBrowserPushToken());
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
    public void issuedAndCompressedTokensAreAccepted() {
        UserModel user = createUser(false);
        assertEquals(user.getUserId(), store.verifyToken(store.createToken(projectId, user.getUserId(), Duration.ofDays(1))).get().getUserId());
        for (CompressionCodec codec : new CompressionCodec[]{CompressionCodecs.GZIP, CompressionCodecs.DEFLATE}) {
            assertEquals(user.getUserId(), store.ssoCreateOrGet(projectId, SECRET, ssoBuilder(Map.of("guid", "guid", "email", EMAIL))
                    .compressWith(codec).compact()).get().getUserId());
        }
    }

    @Test(timeout = 20_000L)
    public void oversizedTokensAreRefused() {
        createUser(false);
        // Signed with the right key, so it is only refused because of the size
        String padding = Strings.repeat("a", 100_000);
        for (CompressionCodec codec : new CompressionCodec[]{CompressionCodecs.GZIP, CompressionCodecs.DEFLATE}) {
            String inflatesTooMuch = ssoBuilder(Map.of("guid", "guid", "email", EMAIL, "padding", padding)).compressWith(codec).compact();
            assertTrue(inflatesTooMuch.length() < 1_000);
            assertEquals(Optional.empty(), store.ssoCreateOrGet(projectId, SECRET, inflatesTooMuch));
            assertEquals(Optional.empty(), store.verifyToken(inflatesTooMuch));
        }
        String tooLong = ssoBuilder(Map.of("guid", "guid", "email", EMAIL, "padding", padding)).compact();
        assertEquals(Optional.empty(), store.ssoCreateOrGet(projectId, SECRET, tooLong));
        assertEquals(Optional.empty(), store.verifyToken(tooLong));
    }

    @Test(timeout = 20_000L)
    public void malformedTokensAreRefused() {
        for (String token : new String[]{"a", "a.b.c", "e30.!.c", Base64.getUrlEncoder().encodeToString("{\"alg\":\"HS256\",\"zip\":\"GZIP\"}".getBytes(StandardCharsets.UTF_8)) + ".AAAA.AAAA"}) {
            assertEquals(Optional.empty(), store.verifyToken(token));
            assertEquals(Optional.empty(), store.ssoCreateOrGet(projectId, SECRET, token));
        }
    }

    @Test(timeout = 20_000L)
    public void expiredSsoTokenIsNotLogged() {
        String token = ssoBuilder(Map.of("guid", "guid", "email", EMAIL)).setExpiration(new Date(1)).compact();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        Logger logger = (Logger) LoggerFactory.getLogger(DynamoElasticUserStore.class);
        logger.addAppender(appender);
        try {
            assertEquals(Optional.empty(), store.ssoCreateOrGet(projectId, SECRET, token));
        } finally {
            logger.detachAppender(appender);
        }
        assertTrue(appender.list.stream().noneMatch(event -> event.getFormattedMessage().contains(token)));
        assertTrue(appender.list.stream().anyMatch(event -> event.getFormattedMessage().contains("past expiration")));
    }

    @Test(timeout = 20_000L)
    public void ssoLinkRevokesAccessOfUnprovenUser() {
        UserModel existing = createUserWithPassword(null);
        UserSession session = store.createSession(existing, Instant.now().plusSeconds(1000).getEpochSecond(), true);

        UserModel linked = sso("guid", EMAIL, null).get();
        assertEquals(existing.getUserId(), linked.getUserId());
        assertEquals("guid", linked.getSsoGuid());
        assertNull(linked.getPassword());
        assertNull(linked.getBrowserPushToken());
        assertNull(linked.getEmailVerified());
        assertEquals(Optional.empty(), store.getSession(session.getSessionId()));
        assertEquals(Optional.empty(), store.getUserByIdentifier(projectId, IdentifierType.BROWSER_PUSH, "push"));

        // Only happens once
        session = store.createSession(linked, Instant.now().plusSeconds(1000).getEpochSecond(), true);
        assertTrue(sso("guid", EMAIL, null).isPresent());
        assertTrue(store.getSession(session.getSessionId()).isPresent());
    }

    @Test(timeout = 20_000L)
    public void ssoLinkKeepsAccessOfProvenUser() {
        UserModel existing = createUserWithPassword(true);
        UserSession session = store.createSession(existing, Instant.now().plusSeconds(1000).getEpochSecond(), true);
        UserModel linked = sso("guid", EMAIL, true).get();
        assertEquals("hash", linked.getPassword());
        assertEquals("push", linked.getBrowserPushToken());
        assertTrue(store.getSession(session.getSessionId()).isPresent());
    }

    @Test(timeout = 20_000L)
    public void passwordIsOnlyReplacedIfSignInIsUnchanged() {
        UserModel user = createUserWithPassword(null);
        assertEquals("upgraded", store.rehashPassword(projectId, user.getUserId(), "hash", "upgraded").get().getPassword());
        assertEquals(Optional.empty(), store.rehashPassword(projectId, user.getUserId(), "hash", "late"));

        UserModel loaded = reload(user);
        // Whoever owns the mailbox takes over from whoever set the password
        store.confirmEmail(loaded, EMAIL);
        ApiException ex = assertThrows(ApiException.class, () -> store.updateUser(loaded, UserUpdate.builder().password("late").build(), false));
        assertEquals(Response.Status.CONFLICT, ex.getStatus());
        assertNull(reload(user).getPassword());

        assertEquals("name", store.updateUser(loaded, UserUpdate.builder().name("name").build(), false).getUser().getName());
        store.updateUser(reload(user), UserUpdate.builder().password("own").build(), false);
        assertEquals("own", reload(user).getPassword());
    }

    @Test(timeout = 20_000L)
    public void ssoLinkRevokesAccessIfEmailChangedAfterVerification() {
        UserModel existing = store.updateUser(projectId, createUserWithPassword(true).getUserId(),
                UserUpdate.builder().email("changed@example.com").build()).getUser();
        UserSession session = store.createSession(existing, Instant.now().plusSeconds(1000).getEpochSecond(), true);
        assertEquals(existing.getUserId(), store.createOrGet(projectId, "integration", Optional.of("changed@example.com"), Optional.empty(), false).getUserId());
        // Integrations only attribute content, nobody signs in
        assertTrue(store.getSession(session.getSessionId()).isPresent());
        accountLogin("account", "changed@example.com", null);
        assertEquals(Optional.empty(), store.getSession(session.getSessionId()));
    }

    @Test(timeout = 20_000L)
    public void accountLinkRevokesAccessAndGrantsModeratorOnce() {
        UserModel existing = createUserWithPassword(null);
        UserSession session = store.createSession(existing, Instant.now().plusSeconds(1000).getEpochSecond(), true);

        UserModel linked = accountLogin("account", EMAIL, true);
        assertEquals(existing.getUserId(), linked.getUserId());
        assertEquals("account", linked.getSsoGuid());
        assertEquals(true, linked.getIsMod());
        assertEquals(true, linked.getEmailVerified());
        assertNull(linked.getPassword());
        assertEquals(Optional.empty(), store.getSession(session.getSessionId()));

        store.updateUser(projectId, existing.getUserId(), UserUpdateAdmin.builder().isMod(false).build());
        assertNull(accountLogin("account", EMAIL, true).getIsMod());
    }

    @Test(timeout = 20_000L)
    public void moderatorChangeAppliesToExistingSessions() {
        UserModel user = createUser(false);
        UserSession session = store.createSession(user, Instant.now().plusSeconds(1000).getEpochSecond(), true);
        store.updateUser(projectId, user.getUserId(), UserUpdateAdmin.builder().isMod(true).build());
        assertEquals(true, store.getSession(session.getSessionId()).get().getIsMod());
        store.updateUser(projectId, user.getUserId(), UserUpdateAdmin.builder().isMod(false).build());
        assertNull(store.getSession(session.getSessionId()).get().getIsMod());
    }

    @Test(timeout = 20_000L)
    public void emailedLinkConfirmsEmailOnce() {
        UserModel existing = createUserWithPassword(null);
        UserSession session = store.createSession(existing, Instant.now().plusSeconds(1000).getEpochSecond(), true);

        // Other links say nothing about the mailbox
        assertNull(store.verifyToken(store.createToken(projectId, existing.getUserId(), Duration.ofDays(1))).get().getEmailVerified());
        assertTrue(store.getSession(session.getSessionId()).isPresent());

        String token = store.createEmailToken(existing, Duration.ofDays(1));
        UserModel confirmed = store.verifyToken(token).get();
        assertEquals(true, confirmed.getEmailVerified());
        assertNull(confirmed.getPassword());
        assertNull(confirmed.getBrowserPushToken());
        assertEquals(Optional.empty(), store.getSession(session.getSessionId()));

        session = store.createSession(confirmed, Instant.now().plusSeconds(1000).getEpochSecond(), true);
        // Links sent earlier may not have been requested by the owner of the mailbox
        assertEquals(Optional.empty(), store.verifyToken(token));
        assertTrue(store.getSession(session.getSessionId()).isPresent());
    }

    @Test(timeout = 20_000L)
    public void verifiedLinkRevokesIdentityOfUnprovenUser() {
        UserModel existing = oauth("graph.facebook.com", "attacker", EMAIL, false);
        UserModel linked = oauth("api.github.com", "owner", EMAIL, true);
        assertEquals(existing.getUserId(), linked.getUserId());

        assertIdentityRevoked("oauth:graph.facebook.com:attacker");
        assertThrows(ApiException.class, () -> oauth("graph.facebook.com", "attacker", EMAIL, false));
        // A second identity that proves the email is added without another eviction
        assertEquals(existing.getUserId(), oauth("gitlab.com", "owner", EMAIL, true).getUserId());
        assertEquals(existing.getUserId(), oauth("api.github.com", "owner", EMAIL, true).getUserId());
    }

    @Test(timeout = 20_000L)
    public void ssoIdentityOfUnprovenUserIsRevokedByAnotherLogin() {
        UserModel existing = sso("attacker", EMAIL, null).get();
        assertEquals(existing.getUserId(), oauth("api.github.com", "owner", EMAIL, true).getUserId());
        assertIdentityRevoked("attacker");
        assertEquals(Optional.empty(), sso("attacker", EMAIL, false));
    }

    @Test(timeout = 20_000L)
    public void moderatorIsNotReachableByEarlierIdentity() {
        UserModel existing = oauth("graph.facebook.com", "attacker", EMAIL, false);
        UserModel linked = accountLogin("account", EMAIL, null);
        assertEquals(existing.getUserId(), linked.getUserId());
        assertEquals(true, linked.getIsMod());
        assertIdentityRevoked("oauth:graph.facebook.com:attacker");
        assertThrows(ApiException.class, () -> oauth("graph.facebook.com", "attacker", EMAIL, false));
    }

    @Test(timeout = 20_000L)
    public void integrationLinkDoesNotHideEarlierIdentity() {
        UserModel existing = oauth("graph.facebook.com", "attacker", EMAIL, false);
        assertEquals(existing.getUserId(), store.createOrGet(projectId, "github-1", Optional.of(EMAIL), Optional.empty(), false).getUserId());
        assertEquals(existing.getUserId(), oauth("api.github.com", "owner", EMAIL, true).getUserId());
        assertIdentityRevoked("oauth:graph.facebook.com:attacker");
        assertEquals(Optional.empty(), store.getUserByIdentifier(projectId, IdentifierType.GUID, "github-1"));
    }

    @Test(timeout = 20_000L)
    public void emailOfKnownIntegrationUserIsNotLookedUp() {
        UserModel existing = store.importCreateOrGet(projectId, "github-1", () -> Optional.of(EMAIL), Optional::empty, true);
        assertEquals(existing.getUserId(), store.importCreateOrGet(projectId, "github-1", () -> {
            throw new AssertionError("Email looked up");
        }, Optional::empty, true).getUserId());
    }

    @Test(timeout = 20_000L)
    public void emailedLinkRevokesIdentityOfUnprovenUser() {
        UserModel existing = oauth("graph.facebook.com", "attacker", EMAIL, false);
        UserModel confirmed = store.verifyToken(store.createEmailToken(existing, Duration.ofDays(1))).get();
        assertEquals(existing.getUserId(), confirmed.getUserId());
        assertEquals(true, confirmed.getEmailVerified());
        // Email login is possible from now on
        assertNull(confirmed.getSsoGuid());
        assertIdentityRevoked("oauth:graph.facebook.com:attacker");
        assertEquals(existing.getUserId(), oauth("api.github.com", "owner", EMAIL, true).getUserId());
    }

    @Test(timeout = 20_000L)
    public void emailedLinkKeepsAccountIdOfTeammate() {
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.isAdmin("account")).thenReturn(true);
        when(projectStore.getProject(projectId, true)).thenReturn(Optional.of(project));
        UserModel existing = accountLogin("account", EMAIL, null);
        UserModel confirmed = store.verifyToken(store.createEmailToken(existing, Duration.ofDays(1))).get();
        assertEquals(true, confirmed.getEmailVerified());
        assertEquals("account", confirmed.getSsoGuid());
        assertEquals(existing.getUserId(), store.getUserByIdentifier(projectId, IdentifierType.GUID, "account").get().getUserId());
    }

    @Test(timeout = 20_000L)
    public void emailIsNotConfirmedIfChangedMeanwhile() {
        UserModel stale = createUserWithPassword(null);
        UserModel current = store.updateUser(projectId, stale.getUserId(), UserUpdate.builder().email("changed@example.com").build()).getUser();

        assertEquals(Optional.empty(), store.confirmEmail(stale, EMAIL));
        assertEquals(Optional.empty(), store.confirmEmail(current, EMAIL));
        assertFalse(store.getUser(projectId, stale.getUserId()).get().hasProvenEmail());
        assertTrue(store.confirmEmail(current, "changed@example.com").get().hasProvenEmail());
        // Confirmed by a parallel request
        assertTrue(store.confirmEmail(current, "changed@example.com").isPresent());
    }

    @Test(timeout = 20_000L)
    public void linkIsRefusedIfEmailChangedMeanwhile() {
        UserModel user = store.createUser(createUserModel(false, EMAIL).toBuilder().ssoGuid("previous").build()).getUser();
        // Called while linking, after the user was looked up by email
        AtomicBoolean isChanged = new AtomicBoolean();
        when(projectStore.getProject(projectId, true)).thenAnswer(call -> {
            if (isChanged.compareAndSet(false, true)) {
                store.updateUser(projectId, user.getUserId(), UserUpdate.builder().email("changed@example.com").build());
            }
            return Optional.empty();
        });
        assertThrows(ApiException.class, () -> oauth("api.github.com", "attacker", EMAIL, true));
        assertTrue(isChanged.get());
        UserModel current = store.getUser(projectId, user.getUserId()).get();
        assertEquals("changed@example.com", current.getEmail());
        assertFalse(current.hasProvenEmail());
        assertEquals("previous", current.getSsoGuid());
    }

    @Test(timeout = 20_000L)
    public void verifiedEmailUpdateCountsAsProven() {
        UserModel user = createUserWithPassword(null);
        assertTrue(store.updateUser(projectId, user.getUserId(), UserUpdate.builder().email("a@example.com").build(), true).getUser().hasProvenEmail());
        assertTrue(store.getUser(projectId, user.getUserId()).get().hasProvenEmail());
        assertFalse(store.updateUser(projectId, user.getUserId(), UserUpdate.builder().email("b@example.com").build()).getUser().hasProvenEmail());
        assertFalse(store.getUser(projectId, user.getUserId()).get().hasProvenEmail());
        assertTrue(store.updateUser(projectId, user.getUserId(), UserUpdate.builder().email("c@example.com").build(), true).getUser().hasProvenEmail());
        assertTrue(store.getUser(projectId, user.getUserId()).get().hasProvenEmail());
    }

    @Test(timeout = 20_000L)
    public void emailChangeIsRememberedWhetherOrNotProven() {
        UserModel user = createUserWithPassword(null);
        assertNull(user.getEmailChangedAt());
        for (boolean verified : new boolean[]{true, false}) {
            Instant before = Instant.now().minusSeconds(1);
            store.updateUser(projectId, user.getUserId(), UserUpdate.builder().email(verified + "@example.com").build(), verified);
            assertTrue(store.getUser(projectId, user.getUserId()).get().getEmailChangedAt().isAfter(before));
        }
    }

    @Test(timeout = 20_000L)
    public void sameIdFromDifferentSourcesIsDifferentUser() {
        UserModel ssoUser = sso("123", "sso@example.com", null).get();
        mockSources(true, 2);
        UserModel github = oauth("api.github.com", "123", "github@example.com", true);
        UserModel gitlab = oauth("gitlab.com", "123", "gitlab@example.com", true);
        assertEquals(3, ImmutableSet.of(ssoUser.getUserId(), github.getUserId(), gitlab.getUserId()).size());
        assertEquals(true, github.getEmailVerified());

        // Each keeps its own user, even if the email changes at the provider
        assertEquals(github.getUserId(), oauth("api.github.com", "123", "other@example.com", false).getUserId());
        assertEquals(gitlab.getUserId(), oauth("gitlab.com", "123", null, false).getUserId());
        assertEquals(ssoUser.getUserId(), sso("123", "sso@example.com", null).get().getUserId());
    }

    @Test(timeout = 20_000L)
    public void oauthUserStoredWithoutSourceKeepsAccount() {
        UserModel existing = store.createOrGet(projectId, "123", Optional.of(EMAIL), Optional.empty(), false);
        mockSources(true, 2);
        assertEquals(existing.getUserId(), oauth("api.github.com", "123", EMAIL, false).getUserId());
        assertNotEquals(existing.getUserId(), oauth("gitlab.com", "123", "stranger@example.com", true).getUserId());
        // Only one source, the email must have changed
        mockSources(false, 1);
        assertEquals(existing.getUserId(), oauth("api.github.com", "123", "changed@example.com", false).getUserId());
        assertEquals(existing.getUserId(), oauth("api.github.com", "123", null, false).getUserId());
    }

    @Test(timeout = 20_000L)
    public void withheldEmailDoesNotMatchUserOfAnotherSource() {
        UserModel ssoUser = sso("123", EMAIL, null).get();
        mockSources(true, 1);
        assertNotEquals(ssoUser.getUserId(), oauth("graph.facebook.com", "123", null, false).getUserId());
    }

    @Test(timeout = 20_000L)
    public void leftoverSsoKeyCountsAsSource() {
        UserModel ssoUser = sso("123", EMAIL, null).get();
        mockSources(false, 1, SECRET);
        assertNotEquals(ssoUser.getUserId(), oauth("api.github.com", "123", "stranger@example.com", true).getUserId());
    }

    @Test(timeout = 20_000L)
    public void provenEmailKeepsSsoIdentityOfModeratorOnlyIfSsoIsUsed() {
        for (boolean usesSso : new boolean[]{true, false}) {
            String email = "mod" + usesSso + "@example.com";
            mockSources(usesSso, 0, usesSso ? SECRET : null);
            UserModel moderator = sso("mod" + usesSso, email, null).get();
            store.updateUser(projectId, moderator.getUserId(), UserUpdateAdmin.builder().isMod(true).build());
            UserModel confirmed = store.confirmEmail(store.getUser(projectId, moderator.getUserId()).get(), email).get();
            assertEquals(usesSso ? "mod" + usesSso : null, confirmed.getSsoGuid());
            assertEquals(usesSso, store.getUserByIdentifier(projectId, IdentifierType.GUID, "mod" + usesSso).isPresent());
        }
    }

    @Test(timeout = 20_000L)
    public void linkingEvictsWhoeverUsedTheAccountBefore() throws Exception {
        for (String method : new String[]{"sso", "account", "claim"}) {
            String email = method + "@example.com";
            UserModel existing = store.createUser(createUserModel(false, method + "-before@example.com").toBuilder()
                    .password("attacker").browserPushToken("push-" + method).build()).getUser();
            existing = store.updateUser(projectId, existing.getUserId(), UserUpdate.builder().email(email).build()).getUser();
            String sessionId = store.createSession(existing, Instant.now().plusSeconds(3600).getEpochSecond(), true).getSessionId();
            String token = store.createToken(projectId, existing.getUserId(), Duration.ofDays(1));
            // Tokens are issued in whole seconds
            Thread.sleep(1_000L);

            UserModel linked;
            if ("sso".equals(method)) {
                // Issued long before linking
                linked = sso("guid-sso", email, null, Instant.now().minusSeconds(3600)).get();
                // Same page binding once more
                assertTrue(sso("guid-sso", email, null, Instant.now().minusSeconds(60)).isPresent());
                assertEquals(Optional.empty(), sso("guid-sso", email, null, Instant.now().minusSeconds(3600)));
            } else if ("account".equals(method)) {
                linked = accountLogin("guid-account", email, null);
            } else {
                linked = store.confirmEmail(existing, email).get();
            }

            assertEquals(existing.getUserId(), linked.getUserId());
            assertNull(linked.getPassword());
            assertNull(linked.getBrowserPushToken());
            assertNotNull(linked.getAuthTokenValidityStart());
            assertEquals(linked, store.getUser(projectId, existing.getUserId()).get());
            assertEquals(Optional.empty(), store.getSession(sessionId));
            assertEquals(Optional.empty(), store.verifyToken(token));
            assertEquals(Optional.empty(), store.getUserByIdentifier(projectId, IdentifierType.BROWSER_PUSH, "push-" + method));

            // Signing in again does not evict anyone
            String sessionIdNew = store.createSession(linked, Instant.now().plusSeconds(3600).getEpochSecond(), true).getSessionId();
            if ("sso".equals(method)) {
                sso("guid-sso", email, null);
            } else if ("account".equals(method)) {
                accountLogin("guid-account", email, null);
            } else {
                store.confirmEmail(linked, email);
            }
            assertTrue(store.getSession(sessionIdNew).isPresent());
        }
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

            assertEquals(existing.getUserId(), oauth("api.github.com", "guid" + suffix, email, true).getUserId());

            assertEquals(Optional.empty(), store.getSession(session.getSessionId()));
            assertEquals(Optional.empty(), store.getUserByIdentifier(projectId, IdentifierType.GUID, "previous" + suffix));
            assertEquals(Optional.empty(), sso("previous" + suffix, email, false));
            assertEquals(existing.getUserId(), oauth("api.github.com", "guid" + suffix, email, true).getUserId());
            // Can still be linked again by a login that proves the email
            assertEquals(existing.getUserId(), sso("previous" + suffix, email, true).get().getUserId());
            assertEquals(existing.getUserId(), oauth("api.github.com", "guid" + suffix, email, true).getUserId());
        }
    }

    @Test(timeout = 20_000L)
    public void linkingKeepsPreviousLoginOfUserWithProvenEmail() {
        UserModel existing = createUser("victim", EMAIL, "previous", true);
        assertEquals(existing.getUserId(), oauth("api.github.com", "guid", EMAIL, true).getUserId());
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
        assertNull(loggedIn.getEmailVerified());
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
        assertTrue(sso("guid", EMAIL, null).isPresent());
        assertEquals(Optional.of(session), store.getSession(session.getSessionId()));
    }

    @Test(timeout = 20_000L)
    public void ssoTokenThatLinkedRemainsUsable() {
        createUser(false);
        Instant issuedAt = Instant.now().minusSeconds(60);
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

    @Test(timeout = 20_000L)
    public void importedAuthorIsMarkedUntilRealSignIn() {
        UserModel author = importUser("gh-1", EMAIL, true);
        assertTrue(author.isImportedAuthorOnly());
        assertEquals(author.getUserId(), importUser("gh-1", EMAIL, true).getUserId());
        assertTrue(reload(author).isImportedAuthorOnly());
        // Another integration recognizing the same email is still not a sign in
        assertEquals(author.getUserId(), importUser("gl-1", EMAIL, false).getUserId());
        assertTrue(reload(author).isImportedAuthorOnly());

        assertEquals(author.getUserId(), sso("guid", EMAIL, null).get().getUserId());
        assertFalse(reload(author).isImportedAuthorOnly());
        // Nor does it take the membership away again
        importUser("gh-2", EMAIL, true);
        assertFalse(reload(author).isImportedAuthorOnly());
    }

    @Test(timeout = 20_000L)
    public void existingMemberMatchedByImportStaysMember() {
        UserModel member = createUser(false);
        assertEquals(member.getUserId(), importUser("gh-1", EMAIL, true).getUserId());
        // Would otherwise count as single sign-on and refuse their password
        assertNull(reload(member).getSsoGuid());
        assertFalse(reload(member).isImportedAuthorOnly());
        assertEquals(member.getUserId(), importUser("gh-1", null, true).getUserId());
        store.updateUser(projectId, member.getUserId(), UserUpdate.builder().password("hash").build());

        // Everything known about the user is removed or no longer in the way
        store.deleteUsers(projectId, ImmutableList.of(member.getUserId()));
        createUser("again", EMAIL, "gh-1", null);
    }

    @Test(timeout = 20_000L)
    public void loginByGuidAttachedWithoutLoginVouchesForUser() {
        for (String login : new String[]{EMAIL, "other@example.com"}) {
            String guid = "guid-" + login;
            UserModel member = createUser("member", login, null, null);
            store.createOrGet(projectId, guid, Optional.of(login), Optional.empty(), false);
            // The email changed since, still nobody proved to own it
            String changed = "changed-" + login;
            store.updateUser(projectId, member.getUserId(), UserUpdate.builder().email(changed).password("hash").build());
            UserSession session = createSession(member);
            assertEquals(member.getUserId(), sso(guid, changed, null).get().getUserId());
            assertEquals(guid, reload(member).getSsoGuid());
            assertNull(reload(member).getPassword());
            assertEquals(Optional.empty(), store.getSession(session.getSessionId()));
        }
    }

    @Test(timeout = 20_000L)
    public void guidAttachedWithoutLoginIsNoWayAroundLinkingRules() {
        UserModel member = createUser("member", EMAIL, null, null);
        for (String guid : new String[]{"unverified", "changed", "none", "verified"}) {
            assertEquals(member.getUserId(), store.createOrGet(projectId, guid, Optional.of(EMAIL), Optional.empty(), false).getUserId());
        }
        store.confirmEmail(member, EMAIL);
        assertEquals(Optional.empty(), sso("unverified", EMAIL, false));
        // The claim is about another email
        assertNotEquals(member.getUserId(), sso("changed", "other@example.com", true).get().getUserId());

        // Another identity in use does not make up for it
        assertEquals(member.getUserId(), sso("verified", EMAIL, true).get().getUserId());
        store.updateUser(projectId, member.getUserId(), UserUpdateAdmin.builder().isMod(true).build());
        assertEquals(Optional.empty(), sso("none", EMAIL, null));
        assertEquals(Optional.empty(), sso("unverified", EMAIL, false));
        // Once used it is enough
        assertEquals(member.getUserId(), sso("verified", EMAIL, false).get().getUserId());
        assertEquals("verified", reload(member).getSsoGuid());
    }

    @Test(timeout = 20_000L)
    public void invitationOfNewModeratorSurvivesPasswordSetAlong() {
        UserModel user = createUser(false);
        store.updateUser(projectId, user.getUserId(), UserUpdateAdmin.builder().isMod(true).password("hash").build());
        assertTrue(store.verifyToken(store.createToken(projectId, user.getUserId(), Duration.ofDays(1))).isPresent());
    }

    @Test(timeout = 20_000L)
    public void collidingGuidIsDifferentUser() {
        String guid = "alice@victim-corp.com";
        String colliding = "hhudsqiii6i2ms3gxhR'IjPY6Kyz9tkp@attacker.io";
        TableSchema<UserStore.IdentifierUser> identifierSchema = singleTable.parseTableSchema(UserStore.IdentifierUser.class);
        UserModel alice = sso(guid, guid, null).get();
        for (boolean isLegacy : new boolean[]{false, true}) {
            if (isLegacy) {
                identifierSchema.table().scan().forEach(item -> {
                    if (item.isPresent("identifierDigest")) {
                        identifierSchema.table().putItem(item.removeAttribute("identifierDigest"));
                    }
                });
            }
            assertEquals(Optional.empty(), store.getUserByIdentifier(projectId, IdentifierType.GUID, colliding));
            assertThrows(ApiException.class, () -> sso(colliding, colliding, null));
            assertEquals(alice.getUserId(), sso(guid, guid, null).get().getUserId());
        }
        // Signing in recorded the digest, now also if another guid is linked
        assertEquals(alice.getUserId(), oauth("api.github.com", "second", guid, true).getUserId());
        assertEquals(alice.getUserId(), sso(guid, guid, null).get().getUserId());
        assertEquals(Optional.empty(), store.getUserByIdentifier(projectId, IdentifierType.GUID, colliding));
    }

    @Test(timeout = 20_000L)
    public void furtherGuidStoredBeforeDigestStillIdentifies() {
        TableSchema<UserStore.IdentifierUser> identifierSchema = singleTable.parseTableSchema(UserStore.IdentifierUser.class);
        UserModel user = sso("first", EMAIL, true).get();
        oauth("api.github.com", "second", EMAIL, true);
        identifierSchema.table().scan().forEach(item -> {
            if (item.isPresent("identifierDigest")) {
                identifierSchema.table().putItem(item.removeAttribute("identifierDigest"));
            }
        });
        assertEquals(user.getUserId(), sso("first", EMAIL, null).get().getUserId());
        assertEquals(user.getUserId(), oauth("api.github.com", "second", EMAIL, true).getUserId());
    }

    @Test(timeout = 20_000L)
    public void parallelEmailChangesReserveOnlyOneEmail() throws Exception {
        for (String emailBefore : new String[]{null, ""}) {
            UserModel user = store.createUser(createUserModel(false, emailBefore)).getUser();
            ExecutorService executor = Executors.newFixedThreadPool(8);
            try {
                List<Future<?>> updates = new ArrayList<>();
                for (int i = 0; i < 16; i++) {
                    String email = "parallel" + i + "@example.com";
                    updates.add(executor.submit(() -> store.updateUser(projectId, user.getUserId(), UserUpdate.builder().email(email).build())));
                }
                for (Future<?> update : updates) {
                    try {
                        update.get();
                    } catch (ExecutionException ex) {
                        assertTrue(ex.getCause().toString(), ex.getCause() instanceof ApiException || ex.getCause() instanceof AmazonDynamoDBException);
                    }
                }
            } finally {
                executor.shutdown();
            }
            TableSchema<UserStore.IdentifierUser> identifierSchema = singleTable.parseTableSchema(UserStore.IdentifierUser.class);
            List<String> emails = new ArrayList<>();
            identifierSchema.table().scan().forEach(item -> {
                if (item.isPresent("identifierHash") && item.isPresent("userId") && user.getUserId().equals(item.getString("userId"))) {
                    emails.add(item.getString("identifierHash"));
                }
            });
            assertEquals(ImmutableList.of(reload(user).getEmail()), emails);
            store.deleteUsers(projectId, ImmutableList.of(user.getUserId()));
        }
    }

    @Test(timeout = 20_000L)
    public void leftoverEmailOfAnotherUserIsIgnoredAndReleased() {
        TableSchema<UserStore.IdentifierUser> identifierSchema = singleTable.parseTableSchema(UserStore.IdentifierUser.class);
        UserModel attacker = createUser("attacker", "attacker@example.com", null, true);
        identifierSchema.table().putItem(identifierSchema.toItem(new UserStore.IdentifierUser("e", EMAIL, projectId, attacker.getUserId(), null, null)));

        UserModel teammate = accountLogin("account", EMAIL, true);
        assertNotEquals(attacker.getUserId(), teammate.getUserId());
        assertNull(reload(attacker).getIsMod());
        assertEquals(attacker.getUserId(), store.getUserByIdentifier(projectId, IdentifierType.EMAIL, "attacker@example.com").get().getUserId());
    }

    @Test(timeout = 20_000L)
    public void updatesDoNotRecreateDeletedUser() throws Exception {
        UserModel user = createUser(false);
        TableSchema<UserModel> userSchema = singleTable.parseTableSchema(UserModel.class);
        // Consulted between reading and updating the user
        Field configField = DynamoElasticUserStore.class.getDeclaredField("config");
        configField.setAccessible(true);
        DynamoElasticUserStore.Config config = (DynamoElasticUserStore.Config) configField.get(store);
        DynamoElasticUserStore.Config racingConfig = mock(DynamoElasticUserStore.Config.class, delegatesTo(config));
        doAnswer(call -> {
            store.deleteUsers(projectId, ImmutableList.of(user.getUserId()));
            return config.voteBloomFilterExpectedInsertions();
        }).when(racingConfig).voteBloomFilterExpectedInsertions();
        configField.set(store, racingConfig);
        assertEquals(Response.Status.NOT_FOUND, assertThrows(ApiException.class, () ->
                store.userVoteUpdateBloom(projectId, user.getUserId(), "idea")).getStatus());
        assertEquals(Response.Status.NOT_FOUND, assertThrows(ApiException.class, () ->
                store.updateUserBalance(projectId, user.getUserId(), 5L, Optional.empty())).getStatus());
        store.setUserTracked(projectId, user.getUserId());
        assertNull(userSchema.table().getItem(userSchema.primaryKey(user)));
    }

    @Test(timeout = 20_000L)
    public void remainsOfDeletedUserAreIgnored() {
        UserModel user = createUser(false);
        TableSchema<UserModel> userSchema = singleTable.parseTableSchema(UserModel.class);
        userSchema.table().putItem(new Item().withPrimaryKey(userSchema.primaryKey(Map.of("projectId", projectId, "userId", "jira-1")))
                .withBinary("voteBloom", new byte[]{1}));
        assertEquals(Optional.empty(), store.getUser(projectId, "jira-1"));
        assertEquals(ImmutableSet.of(user.getUserId()), store.getUsers(projectId, ImmutableSet.of("jira-1", user.getUserId())).keySet());
        // The same id may be used again
        assertEquals("jira-1", store.createIntegrationUser(createUserModel(false, null).toBuilder().userId("jira-1").build()).getUserId());

        userSchema.table().putItem(new Item().withPrimaryKey(userSchema.primaryKey(Map.of("projectId", projectId, "userId", "jira-2")))
                .withBinary("voteBloom", new byte[]{1}));
        store.deleteUsers(projectId, ImmutableList.of("jira-2"));
        assertNull(userSchema.table().getItem(userSchema.primaryKey(Map.of("projectId", projectId, "userId", "jira-2"))));
    }

    @Test(timeout = 20_000L)
    public void unprovenAccessIsRevokedBeforePromotion() {
        mockSources(true, 0, SECRET);
        UserModel user = createUserWithPassword(null);
        UserSession session = createSession(user);
        UserModel revoked = store.revokeUnprovenAccess(user).get();
        assertNull(revoked.getPassword());
        assertNull(revoked.getBrowserPushToken());
        assertFalse(revoked.hasProvenEmail());
        assertEquals(Optional.empty(), store.getSession(session.getSessionId()));
        // The invitation
        assertTrue(store.verifyToken(store.createToken(projectId, user.getUserId(), Duration.ofDays(1))).isPresent());
        store.confirmEmail(revoked, EMAIL);
        assertEquals(Optional.empty(), store.revokeUnprovenAccess(reload(user)));

        // A provider that never tells whether the email is verified could not be linked again
        UserModel oauthUser = oauth("graph.microsoft.com", "member", "oauth@example.com", false);
        UserSession oauthSession = createSession(oauthUser);
        store.revokeUnprovenAccess(oauthUser);
        store.updateUser(projectId, oauthUser.getUserId(), UserUpdateAdmin.builder().isMod(true).build());
        assertEquals(Optional.empty(), store.getSession(oauthSession.getSessionId()));
        assertTrue(store.verifyToken(store.createToken(projectId, oauthUser.getUserId(), Duration.ofDays(1))).isPresent());
        assertEquals(oauthUser.getUserId(), oauth("graph.microsoft.com", "member", "oauth@example.com", false).getUserId());
        assertEquals(Optional.empty(), store.revokeUnprovenAccess(sso("guid", "sso@example.com", null).get()));
    }

    /** Whoever signed in through such a provider may have used an email of someone else */
    @Test(timeout = 20_000L)
    public void confirmingEmailEndsSignInThroughProviderThatDoesNotVerifyIt() {
        mockSources(false, 1);
        UserModel member = oauth("graph.microsoft.com", "member", EMAIL, false);
        store.confirmEmail(member, EMAIL);
        for (int i = 0; i < 2; i++) {
            ApiException ex = assertThrows(ApiException.class, () -> oauth("graph.microsoft.com", "member", EMAIL, false));
            assertEquals(Response.Status.CONFLICT, ex.getStatus());
            assertTrue(ex.getMessage(), ex.getMessage().contains("sign in using your email instead"));
        }
        // The user is kept and signs in by email from then on
        assertTrue(reload(member).hasProvenEmail());
        assertFalse(reload(member).hasSingleSignOn());

        // A provider that verifies the email links again
        assertEquals(member.getUserId(), oauth("api.github.com", "member", EMAIL, true).getUserId());
        assertEquals(member.getUserId(), oauth("api.github.com", "member", EMAIL, false).getUserId());
    }

    @Test(timeout = 20_000L)
    public void importMatchesModeratorOnlyIfAllowed() {
        UserModel moderator = createUser(true);
        UserModel author = importUser("gl-1", EMAIL, false);
        assertNotEquals(moderator.getUserId(), author.getUserId());
        assertNull(author.getEmail());
        assertNull(author.getIsMod());
        assertEquals(author.getUserId(), importUser("gl-1", EMAIL, false).getUserId());

        assertEquals(moderator.getUserId(), importUser("gh-1", EMAIL, true).getUserId());
    }

    @Test(timeout = 20_000L)
    public void importedAuthorsBeforeTrackingAreRecognized() {
        UserModel untracked = createUser(false).toBuilder().importedOnly(null).build();
        assertFalse(untracked.isImportedAuthorOnly());
        assertTrue(untracked.toBuilder().ssoGuid("gh-12").build().isImportedAuthorOnly());
        assertTrue(untracked.toBuilder().ssoGuid("gl-12").build().isImportedAuthorOnly());
        assertTrue(untracked.toBuilder().userId("slack-U0123ABC").build().isImportedAuthorOnly());
        assertTrue(untracked.toBuilder().userId("jira-712020:0a1b-2c3d").build().isImportedAuthorOnly());
        assertTrue(untracked.toBuilder().userId("jira-qm:0a1b-2c3d:4e5f_6a").build().isImportedAuthorOnly());
        assertFalse(untracked.toBuilder().userId("jira-expert-x1y2z").build().isImportedAuthorOnly());
        assertFalse(untracked.toBuilder().ssoGuid("gh-12").emailLastUpdated(Instant.now()).build().isImportedAuthorOnly());
        assertFalse(untracked.toBuilder().ssoGuid("customer-12").build().isImportedAuthorOnly());
        assertFalse(untracked.toBuilder().userId("slack-fan-x1y2z").build().isImportedAuthorOnly());
        assertFalse(untracked.toBuilder().ssoGuid("gh-12").password("hash").build().isImportedAuthorOnly());
        assertFalse(untracked.toBuilder().ssoGuid("gh-12").emailVerified(true).build().isImportedAuthorOnly());
        assertFalse(untracked.toBuilder().ssoGuid("gh-12").isMod(true).build().isImportedAuthorOnly());
        assertFalse(untracked.toBuilder().ssoGuid("gh-12").importedOnly(false).build().isImportedAuthorOnly());
    }

    @Test(timeout = 20_000L)
    public void tokenIssuedByLoginThatLinkedIsValid() {
        for (int i = 0; i < 5; i++) {
            String email = "teammate" + i + "@example.com";
            UserModel existing = createUser("name", email, null, null);
            UserModel linked = accountLogin("account" + i, email, null);
            assertEquals(existing.getUserId(), linked.getUserId());
            assertNotNull(linked.getAuthTokenValidityStart());
            assertTrue(store.verifyToken(store.createToken(projectId, linked.getUserId(), Duration.ofDays(1))).isPresent());
        }
    }

    @Test(timeout = 20_000L)
    public void linkingDoesNotShortenEarlierRevocation() {
        Instant revokedUntil = Instant.now().plusSeconds(100).truncatedTo(ChronoUnit.MILLIS);
        store.createUser(createUserModel(false, EMAIL).toBuilder().authTokenValidityStart(revokedUntil).build());
        assertEquals(revokedUntil, accountLogin("account", EMAIL, null).getAuthTokenValidityStart());
    }

    @Test(timeout = 20_000L)
    public void signingInRestoresGuidReplacedByImport() {
        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        Onboarding onboarding = project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding();
        when(onboarding.getVisibility()).thenReturn(Onboarding.VisibilityEnum.PRIVATE);
        NotificationMethods ssoOnly = mock(NotificationMethods.class);
        when(onboarding.getNotificationMethods()).thenReturn(ssoOnly);
        when(project.getModel().getAccessRestrictedAt()).thenReturn(Instant.now().plusSeconds(60));

        TableSchema<UserModel> userSchema = singleTable.parseTableSchema(UserModel.class);
        for (Boolean emailVerified : new Boolean[]{null, false, true}) {
            for (Boolean importedOnly : new Boolean[]{null, false}) {
                String suffix = "-" + emailVerified + "-" + importedOnly;
                String email = "member" + suffix + "@example.com";
                UserModel member = createUser("member", email, "guid" + suffix, emailVerified);
                userSchema.table().putItem(userSchema.toItem(member.toBuilder().ssoGuid("gh-1").importedOnly(importedOnly).build()));

                assertEquals(member.getUserId(), sso("guid" + suffix, email, null).get().getUserId());

                assertEquals("guid" + suffix, reload(member).getSsoGuid());
                assertEquals(false, reload(member).getImportedOnly());
                assertTrue(ProjectAccess.isAdmitted(project, reload(member)));
            }
        }
    }

    @Test(timeout = 20_000L)
    public void importDoesNotRestoreGuid() {
        UserModel author = importUser("gh-1", EMAIL, false);
        assertEquals(author.getUserId(), importUser("gh-1", EMAIL, false).getUserId());
        assertEquals("gh-1", reload(author).getSsoGuid());
        assertTrue(reload(author).isImportedAuthorOnly());
    }

    @Test
    public void sessionIsMarkedOnlyForHostCookies() {
        assertTrue(store.genUserSessionId(true).startsWith(UserStore.HOST_COOKIE_SESSION_ID_PREFIX));
        assertTrue(store.genUserSessionId(false).matches("[a-f0-9]{32}"));
    }

    private UserSession createSession(UserModel user) {
        return store.createSession(user, Instant.now().plusSeconds(3600).getEpochSecond(), true);
    }

    private String intercomIdentity(UserModel user) {
        return user.toUserMe(email -> "hash", mock(Sanitizer.class)).getIntercomIdentity();
    }

    private UserModel createUser(String name, String email, String guid, Boolean emailVerified) {
        return store.createUser(createUserModel(false, email).toBuilder()
                .name(name).ssoGuid(guid).emailVerified(emailVerified).build()).getUser();
    }

    private UserModel importUser(String guid, String email, boolean canLinkModerator) {
        return store.importCreateOrGet(projectId, guid, () -> Optional.ofNullable(email), () -> Optional.of("author"), canLinkModerator);
    }

    private UserModel reload(UserModel user) {
        return store.getUser(projectId, user.getUserId()).get();
    }

    private void assertIdentityRevoked(String guid) {
        assertEquals(Optional.empty(), store.getUserByIdentifier(projectId, IdentifierType.GUID, guid));
    }

    private void mockSources(boolean hasSso, int oauthCount) {
        mockSources(hasSso, oauthCount, null);
    }

    private void mockSources(boolean hasSso, int oauthCount, String ssoSecretKey) {
        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        NotificationMethods methods = mock(NotificationMethods.class);
        when(methods.getSso()).thenReturn(hasSso ? mock(SsoSignup.class) : null);
        when(methods.getOauth()).thenReturn(Collections.nCopies(oauthCount, mock(NotificationMethodsOauth.class)));
        when(project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods()).thenReturn(methods);
        when(project.getVersionedConfigAdmin().getConfig().getSsoSecretKey()).thenReturn(ssoSecretKey);
        when(projectStore.getProject(projectId, true)).thenReturn(Optional.of(project));
    }

    private UserModel oauth(String host, String id, String email, boolean emailVerified) {
        NotificationMethodsOauth provider = mock(NotificationMethodsOauth.class);
        when(provider.getUserProfileUrl()).thenReturn("https://" + host + "/user");
        return ((DynamoElasticUserStore) store).oauthCreateOrGet(projectId, provider,
                new OAuthResult(id, Optional.empty(), Optional.ofNullable(email), emailVerified));
    }

    private UserModel accountLogin(String accountId, String email, Boolean emailVerified) {
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getAccountId()).thenReturn(accountId);
        when(account.getEmail()).thenReturn(email);
        when(account.getName()).thenReturn("teammate");
        when(account.getEmailVerified()).thenReturn(emailVerified);
        return store.accountCreateOrGet(projectId, account);
    }

    @Test(timeout = 20_000L)
    public void integrationUserNeverTakesOverEmail() {
        UserModel existing = createUser(false);

        UserModel integrationUser = store.createIntegrationUser(existing.toBuilder()
                .userId("jira-1").name("Engineer").build());
        assertEquals("jira-1", integrationUser.getUserId());
        assertNull(integrationUser.getEmail());
        assertEquals(Optional.of(integrationUser), store.getUser(projectId, "jira-1"));
        assertEquals(existing.getUserId(), store.getUserByIdentifier(projectId, UserStore.IdentifierType.EMAIL, EMAIL).get().getUserId());

        // A concurrent event for the same user
        assertEquals(integrationUser, store.createIntegrationUser(existing.toBuilder()
                .userId("jira-1").name("Engineer").build()));

        UserModel withEmail = store.createIntegrationUser(existing.toBuilder()
                .userId("jira-2").email("other@example.com").build());
        assertEquals("other@example.com", withEmail.getEmail());
    }

    private UserModel createUser(boolean isMod) {
        return createUser(isMod, null, null, null);
    }

    @Test(timeout = 20_000L)
    public void overlongNameIsCut() {
        String userId = store.createOrGet(projectId, "guid", Optional.empty(), Optional.of("n".repeat(100_000)), false).getUserId();
        TableSchema<UserModel> schema = singleTable.parseTableSchema(UserModel.class);
        assertEquals(100, schema.table().getItem(schema.primaryKey(Map.of("projectId", projectId, "userId", userId))).getString("name").length());
    }

    private UserModel createUserWithPassword(Boolean emailVerified) {
        return createUser(false, emailVerified, "hash", "push");
    }

    private UserModel createUser(boolean isMod, Boolean emailVerified, String password, String browserPushToken) {
        return store.createUser(createUserModel(isMod, EMAIL).toBuilder()
                .emailVerified(emailVerified).password(password).browserPushToken(browserPushToken).build()).getUser();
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
        Map<String, Object> claims = new HashMap<>(Map.of("guid", guid, "name", "someone"));
        if (email != null) {
            claims.put("email", email);
        }
        if (emailVerified != null) {
            claims.put("email_verified", emailVerified);
        }
        return store.ssoCreateOrGet(projectId, SECRET, ssoBuilder(claims)
                .setIssuedAt(issuedAt == null ? null : Date.from(issuedAt)).compact());
    }

    private JwtBuilder ssoBuilder(Map<String, Object> claims) {
        return Jwts.builder()
                .setClaims(new HashMap<>(claims))
                .signWith(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"), SignatureAlgorithm.HS256);
    }

    @Test(timeout = 20_000L)
    public void emailInAnotherSpellingIsSameUser() {
        UserModel user = store.createUser(createUserModel(true, "Jane.Doe@Acme.com")).getUser();
        assertEquals("Jane.Doe@Acme.com", reload(user).getEmail());
        for (String spelling : new String[]{"Jane.Doe@Acme.com", "jane.doe@acme.com", "JANE.DOE@ACME.COM"}) {
            assertEquals(user.getUserId(), byEmail(spelling).get().getUserId());
            assertThrows(ApiException.class, () -> store.createUser(createUserModel(false, spelling)));
        }
        assertEquals(user.getUserId(), sso("guid", "JANE.doe@acme.com", true).get().getUserId());

        store.updateUser(projectId, user.getUserId(), UserUpdate.builder().email("Other@Acme.com").build());
        assertEquals(Optional.empty(), byEmail("Jane.Doe@Acme.com"));
        assertEquals(user.getUserId(), byEmail("other@acme.com").get().getUserId());
        store.deleteUsers(projectId, ImmutableList.of(user.getUserId()));
        store.createUser(createUserModel(false, "OTHER@acme.com"));
        store.createUser(createUserModel(false, "jane.doe@acme.com"));
    }

    @Test(timeout = 20_000L)
    public void emailStoredInExactSpellingStillIdentifiesItsUser() {
        UserModel upper = createWithExactIdentifier("Jane@acme.com");
        UserModel lower = store.createUser(createUserModel(false, "jane@acme.com")).getUser();
        assertEquals(upper.getUserId(), byEmail("Jane@acme.com").get().getUserId());
        assertEquals(lower.getUserId(), byEmail("jane@acme.com").get().getUserId());
        assertThrows(ApiException.class, () -> store.updateUser(projectId, lower.getUserId(), UserUpdate.builder().email("Jane@acme.com").build()));

        UserModel other = createWithExactIdentifier("Other@acme.com");
        assertThrows(ApiException.class, () -> store.createUser(createUserModel(false, "Other@acme.com")));
        assertThrows(ApiException.class, () -> store.updateUser(projectId, lower.getUserId(), UserUpdate.builder().email("Other@acme.com").build()));
        store.updateUser(projectId, other.getUserId(), UserUpdate.builder().email("new@acme.com").build());
        assertEquals(Optional.empty(), byEmail("Other@acme.com"));

        // Does not take the identifier of the one with a different spelling along
        store.deleteUsers(projectId, ImmutableList.of(upper.getUserId()));
        assertEquals(lower.getUserId(), byEmail("Jane@acme.com").get().getUserId());
    }

    @Test(timeout = 20_000L)
    public void changedSpellingKeepsWhatIsKnownAboutEmail() {
        for (UserModel user : new UserModel[]{
                store.createUser(createUserModel(false, "Jane@acme.com").toBuilder().emailVerified(true).build()).getUser(),
                createWithExactIdentifier("Exact@acme.com")}) {
            String email = user.getEmail().toLowerCase();
            UserModel updated = store.updateUser(projectId, user.getUserId(), UserUpdate.builder().email(email).build()).getUser();
            assertEquals(updated, reload(user));
            assertEquals(email, updated.getEmail());
            assertTrue(updated.hasProvenEmail());
            assertNull(updated.getAuthTokenValidityStart());
            assertEquals(user.getUserId(), byEmail(email).get().getUserId());
            assertEquals(user.getUserId(), byEmail(user.getEmail()).get().getUserId());
        }
    }

    private UserModel createWithExactIdentifier(String email) {
        UserModel user = store.createUser(createUserModel(false, email).toBuilder().emailVerified(true).build()).getUser();
        TableSchema<UserStore.IdentifierUser> schema = singleTable.parseTableSchema(UserStore.IdentifierUser.class);
        UserStore.IdentifierUser identifier = schema.fromItem(schema.table().getItem(schema.primaryKey(Map.of(
                "projectId", projectId, "type", "e", "identifierHash", email.toLowerCase()))));
        schema.table().deleteItem(schema.primaryKey(identifier));
        schema.table().putItem(schema.toItem(identifier.toBuilder().identifierHash(email).build()));
        return user;
    }

    private Optional<UserModel> byEmail(String email) {
        return store.getUserByIdentifier(projectId, IdentifierType.EMAIL, email);
    }

    @Test(timeout = 20_000L)
    public void tokenOfPreviousUserWithSameIdIsRefused() {
        UserModel deleted = createUser(false);
        String token = store.createToken(projectId, deleted.getUserId(), Duration.ofDays(1));
        String emailToken = store.createEmailToken(deleted, Duration.ofDays(1));
        store.deleteUsers(projectId, ImmutableList.of(deleted.getUserId()));

        UserModel user = createUserModel(false, "other@example.com").toBuilder().userId(deleted.getUserId()).build();
        store.createUser(user);
        assertEquals(Optional.empty(), store.verifyToken(emailToken));
        store.deleteUsers(projectId, ImmutableList.of(deleted.getUserId()));
        store.createUser(user.toBuilder().created(Instant.now().plusSeconds(2)).build());
        assertEquals(Optional.empty(), store.verifyToken(token));
        assertNotEquals(store.genUserId(Optional.of("name")).substring(0, 4), "name");
    }

    @Test(timeout = 20_000L)
    public void notificationsAreOnOnceEmailIsAdded() {
        UserModel user = store.createUser(createUserModel(false, null).toBuilder().emailNotify(false).build()).getUser();
        assertTrue(store.updateUser(projectId, user.getUserId(), UserUpdate.builder().email("a@example.com").build()).getUser().isEmailNotify());
        assertTrue(reload(user).isEmailNotify());
        store.updateUser(projectId, user.getUserId(), UserUpdate.builder().emailNotify(false).build());
        store.updateUser(projectId, user.getUserId(), UserUpdate.builder().email("b@example.com").build());
        assertFalse(reload(user).isEmailNotify());
    }

    @Test(timeout = 60_000L)
    public void parallelVotesAreAllRemembered() throws Exception {
        UserModel user = createUser(false);
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                String ideaId = "idea" + i;
                futures.add(executor.submit(() -> store.userVoteUpdateBloom(projectId, user.getUserId(), ideaId)));
            }
            for (Future<?> future : futures) {
                future.get();
            }
        } finally {
            executor.shutdownNow();
        }
        BloomFilter<CharSequence> bloom = BloomFilters.fromByteArray(reload(user).getVoteBloom(), Funnels.stringFunnel(StandardCharsets.UTF_8));
        for (int i = 0; i < 24; i++) {
            assertTrue(bloom.mightContain("idea" + i));
        }
        assertThrows(ApiException.class, () -> store.userVoteUpdateBloom(projectId, "missing", "idea"));

        store.updateUserBalance(projectId, user.getUserId(), 5, Optional.of("funded"));
        assertEquals(5, reload(user).getBalance());
        assertTrue(BloomFilters.fromByteArray(reload(user).getFundBloom(), Funnels.stringFunnel(StandardCharsets.UTF_8)).mightContain("funded"));
    }

    @Test(timeout = 20_000L)
    public void emailChangedAtSourceIsFollowed() {
        UserModel alice = sso("alice", "old@acme.com", null).get();
        String token = store.createToken(projectId, alice.getUserId(), Duration.ofDays(7));
        store.updateUser(projectId, alice.getUserId(), UserUpdate.builder().name("Alice").build());

        // The source says that it is not known to be hers
        assertEquals("old@acme.com", sso("alice", "new@acme.com", false).get().getEmail());
        // A page may keep sending the same token
        assertEquals("old@acme.com", sso("alice", "new@acme.com", null, Instant.now().minus(Duration.ofHours(1))).get().getEmail());

        Instant issuedAt = Instant.now().minusSeconds(60);
        assertEquals("new@acme.com", sso("alice", "new@acme.com", null, issuedAt).get().getEmail());
        assertTrue(sso("alice", "new@acme.com", null, issuedAt).isPresent());
        UserModel updated = reload(alice);
        assertEquals("new@acme.com", updated.getEmail());
        assertEquals("Alice", updated.getName());
        assertTrue(updated.getAuthTokenValidityStart().isAfter(Instant.now().minusSeconds(10)));
        assertEquals(alice.getUserId(), byEmail("new@acme.com").get().getUserId());
        assertNotNull(token);

        UserModel bob = sso("bob", "old@acme.com", null).get();
        assertNotEquals(alice.getUserId(), bob.getUserId());
        assertEquals(alice.getUserId(), sso("alice", "new@acme.com", null).get().getUserId());

        UserModel oauthUser = oauth("api.github.com", "1", "a@example.com", true);
        assertEquals("a@example.com", oauth("api.github.com", "1", "b@example.com", false).getEmail());
        assertEquals("b@example.com", oauth("api.github.com", "1", "b@example.com", true).getEmail());
        assertTrue(reload(oauthUser).hasProvenEmail());

        UserModel teammate = accountLogin("account", "teammate@example.com", true);
        accountLogin("account", "renamed@example.com", true);
        assertEquals("renamed@example.com", reload(teammate).getEmail());
    }

    @Test(timeout = 20_000L)
    public void nextHolderOfEmailAtSameSourceIsAnotherUser() {
        mockSources(true, 0, SECRET);
        ProjectStore.Project project = projectStore.getProject(projectId, true).get();
        when(project.isAdmin("account1")).thenReturn(true);
        for (Boolean emailVerified : new Boolean[]{null, true}) {
            String email = "old-" + emailVerified + "@acme.com";
            UserModel alice = sso("alice" + emailVerified, email, emailVerified).get();
            UserSession session = createSession(alice);
            store.updateUser(projectId, alice.getUserId(), UserUpdate.builder().emailNotify(false).build());

            UserModel bob = sso("bob" + emailVerified, email, emailVerified).get();
            assertNotEquals(alice.getUserId(), bob.getUserId());
            assertEquals(bob.getUserId(), byEmail(email).get().getUserId());
            assertNull(reload(alice).getEmail());
            assertTrue(store.getSession(session.getSessionId()).isPresent());

            UserModel aliceBack = sso("alice" + emailVerified, "new-" + emailVerified + "@acme.com", emailVerified, Instant.now().plusSeconds(1)).get();
            assertEquals(alice.getUserId(), aliceBack.getUserId());
            assertEquals("new-" + emailVerified + "@acme.com", aliceBack.getEmail());
            assertFalse(aliceBack.isEmailNotify());
        }

        UserModel first = oauth("api.github.com", "1", "oauth@acme.com", true);
        UserModel second = oauth("api.github.com", "2", "oauth@acme.com", true);
        assertNotEquals(first.getUserId(), second.getUserId());
        assertEquals(second.getUserId(), oauth("gitlab.com", "2", "oauth@acme.com", true).getUserId());

        UserModel teammate = accountLogin("account1", "account@acme.com", true);
        assertNotEquals(teammate.getUserId(), accountLogin("account2", "account@acme.com", true).getUserId());
    }

    @Test(timeout = 20_000L)
    public void notificationsAreOnOnceSourceTellsEmail() {
        UserModel user = sso("guid", null, null).get();
        assertFalse(user.isEmailNotify());
        assertTrue(sso("guid", "a@example.com", null).get().isEmailNotify());
        assertTrue(reload(user).isEmailNotify());
    }

    @Test(timeout = 20_000L)
    public void emailOfLookAlikeDomainIsAnotherEmail() {
        UserModel user = store.createUser(createUserModel(false, "ceo@w\u0131kimedia.org").toBuilder().emailVerified(true).build()).getUser();
        assertEquals(Optional.empty(), store.confirmEmail(user, "ceo@wikimedia.org"));
        UserModel updated = store.updateUser(projectId, user.getUserId(), UserUpdate.builder().email("ceo@wikimedia.org").build()).getUser();
        assertFalse(updated.hasProvenEmail());
        assertNotNull(updated.getAuthTokenValidityStart());
    }

    @Test(timeout = 20_000L)
    public void previousEmailIsRemovedIfNewOneIsOfAnotherUser() {
        UserModel other = createUser("other", "new@acme.com", null, true);
        UserModel alice = sso("alice", "old@acme.com", null).get();

        assertEquals(alice.getUserId(), sso("alice", "new@acme.com", null).get().getUserId());
        assertNull(reload(alice).getEmail());
        assertEquals(Optional.empty(), byEmail("old@acme.com"));
        assertEquals(other.getUserId(), byEmail("new@acme.com").get().getUserId());
        Instant authTokenValidityStart = reload(alice).getAuthTokenValidityStart();
        sso("alice", "new@acme.com", null);
        assertEquals(authTokenValidityStart, reload(alice).getAuthTokenValidityStart());
    }

    @Test(timeout = 20_000L)
    public void emailChangedByAdminIsKept() {
        UserModel alice = sso("alice", "old@acme.com", null).get();
        store.updateUser(projectId, alice.getUserId(), UserUpdateAdmin.builder().email("admin@acme.com").build());
        assertEquals("admin@acme.com", sso("alice", "old@acme.com", null, Instant.now().plusSeconds(1)).get().getEmail());
    }

    @Test(timeout = 20_000L)
    public void ssoKeyAloneIsNotEnoughForTeammate() {
        mockSources(true, 0, SECRET);
        ProjectStore.Project project = projectStore.getProject(projectId, true).get();
        when(project.isAdmin("owner")).thenReturn(true);
        UserModel owner = accountLogin("owner", "owner@example.com", true);

        assertEquals(Optional.empty(), sso("owner", null, null));
        assertEquals(Optional.empty(), sso("owner", "owner@example.com", false));
        assertEquals(Optional.empty(), sso("owner", "attacker@example.com", true));
        assertEquals(owner.getUserId(), sso("owner", "Owner@example.com", true).get().getUserId());
        // Accounts from before their email was verified
        assertEquals(owner.getUserId(), sso("owner", "owner@example.com", null).get().getUserId());
        // The account has changed its email
        String token = ssoBuilder(Map.of("guid", "owner", "email", "renamed@example.com")).compact();
        assertEquals(Optional.empty(), store.ssoCreateOrGet(projectId, SECRET, token));
        assertEquals(owner.getUserId(), store.ssoCreateOrGet(projectId, SECRET, token,
                (accountId, email) -> "owner".equals(accountId) && "renamed@example.com".equals(email)).get().getUserId());
        assertEquals("renamed@example.com", reload(owner).getEmail());
        // Can still be the first one to sign in
        when(project.isAdmin("teammate")).thenReturn(true);
        assertTrue(sso("teammate", "teammate@example.com", null).isPresent());
    }

    @Test(timeout = 20_000L)
    public void teammateSigningInThroughProviderStaysModerator() {
        mockSources(false, 1);
        ProjectStore.Project project = projectStore.getProject(projectId, true).get();
        when(project.isAdmin("owner")).thenReturn(true);
        UserModel owner = accountLogin("owner", EMAIL, true);

        UserModel linked = oauth("api.github.com", "1", EMAIL, true);
        assertEquals(owner.getUserId(), linked.getUserId());
        assertEquals(true, reload(owner).getIsMod());
        assertEquals(EMAIL, reload(owner).getEmail());
        assertEquals(owner.getUserId(), accountLogin("owner", EMAIL, true).getUserId());

        // Id from before they told the provider
        UserModel member = store.createUser(createUserModel(false, null).toBuilder().emailVerified(true).ssoGuid("2").email("member@example.com").build()).getUser();
        assertNotEquals(member.getUserId(), oauth("api.github.com", "3", "member@example.com", true).getUserId());
    }
}
