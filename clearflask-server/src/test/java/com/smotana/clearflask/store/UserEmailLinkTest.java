// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.name.Names;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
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
import java.time.Instant;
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
        assertEquals("gh-1", reload(member).getSsoGuid());
        assertFalse(reload(member).isImportedAuthorOnly());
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

    private UserModel importUser(String guid, String email, boolean canLinkModerator) {
        return store.importCreateOrGet(projectId, guid, () -> Optional.of(email), () -> Optional.of("author"), canLinkModerator);
    }

    private UserModel reload(UserModel user) {
        return store.getUser(projectId, user.getUserId()).get();
    }

    private UserModel createUser(boolean isMod) {
        return store.createUser(new UserModel(
                projectId, IdUtil.randomId(), null, isMod ? true : null, "victim", EMAIL,
                null, null, null, null, true, 0, null, null, null, Instant.now(),
                null, null, null, null, null, null, null, ImmutableSet.of())).getUser();
    }

    private Optional<UserModel> sso(String guid, String email, Object emailVerified) {
        Map<String, Object> claims = new HashMap<>(Map.of("guid", guid, "email", email, "name", "someone"));
        if (emailVerified != null) {
            claims.put("email_verified", emailVerified);
        }
        return store.ssoCreateOrGet(projectId, SECRET, Jwts.builder()
                .setClaims(claims)
                .signWith(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"), SignatureAlgorithm.HS256)
                .compact());
    }
}
