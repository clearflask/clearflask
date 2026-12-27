// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.name.Names;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.NotificationMethods;
import com.smotana.clearflask.api.model.Onboarding;
import com.smotana.clearflask.api.model.UserUpdateAdmin;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.SearchEngine;
import com.smotana.clearflask.store.UserStore;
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
import com.smotana.clearflask.web.security.ProjectAccess;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.elasticsearch.client.RestHighLevelClient;
import org.jooq.DSLContext;
import org.junit.Before;
import org.junit.Test;

import javax.crypto.spec.SecretKeySpec;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** The moderator role of an account's portal user follows the account's access to the project. */
public class PortalModeratorTest extends AbstractTest {

    private static final String SECRET = "0123456789012345678901234567890123456789";
    private static final String EMAIL = "teammate@example.com";

    @Inject
    private UserStore store;
    @Inject
    private ProjectStore projectStore;

    private final String projectId = IdUtil.randomId();
    private final ProjectResource resource = new ProjectResource();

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
    public void setupResource() throws Exception {
        Field field = ProjectResource.class.getDeclaredField("userStore");
        field.setAccessible(true);
        field.set(resource, store);
        when(projectStore.getSearchEngineForProject(anyString())).thenReturn(SearchEngine.READWRITE_MYSQL);
    }

    @Test(timeout = 20_000L)
    public void restoredWhenSameAccountRegainsAccess() {
        AccountStore.Account account = account("account");
        UserModel user = store.accountCreateOrGet(projectId, account);
        assertTrue(isMod(user));

        resource.removePortalModerator(projectId, "account");
        assertFalse(isMod(user));
        // Merely being seen again must not bring it back
        store.accountCreateOrGet(projectId, account);
        assertFalse(isMod(user));

        resource.restorePortalModerator(projectId, account);
        assertTrue(isMod(user));

        resource.removePortalModerator(projectId, "account");
        assertFalse(isMod(user));
        resource.restorePortalModerator(projectId, account);
        assertTrue(isMod(user));
    }

    @Test(timeout = 20_000L)
    public void restoredWhenSignedUpAgainWithSameEmail() {
        UserModel user = store.accountCreateOrGet(projectId, account("deleted"));
        resource.removePortalModerator(projectId, "deleted");

        AccountStore.Account accountNew = account("new");
        resource.restorePortalModerator(projectId, accountNew);
        assertTrue(isMod(user));
        assertEquals(user.getUserId(), store.accountCreateOrGet(projectId, accountNew).getUserId());

        // The role now follows the new account
        resource.removePortalModerator(projectId, "new");
        assertFalse(isMod(user));
        resource.restorePortalModerator(projectId, accountNew);
        assertTrue(isMod(user));
    }

    @Test(timeout = 20_000L)
    public void notRestoredAfterAnotherIdentityWasLinked() {
        AccountStore.Account account = account("account");
        UserModel user = store.accountCreateOrGet(projectId, account);
        resource.removePortalModerator(projectId, "account");
        assertEquals(user.getUserId(), sso("other", EMAIL, null).get().getUserId());

        resource.restorePortalModerator(projectId, account);
        assertFalse(isMod(user));
        resource.restorePortalModerator(projectId, account("new"));
        assertFalse(isMod(user));
    }

    @Test(timeout = 20_000L)
    public void existingRegularUserIsOnlyPromotedOnceLinked() {
        UserModel user = createRegularUser();
        AccountStore.Account account = account("account");
        resource.restorePortalModerator(projectId, account);
        assertFalse(isMod(user));
        // Linking evicts whoever used the account before
        store.accountCreateOrGet(projectId, account);
        assertTrue(isMod(user));
        store.updateUser(projectId, user.getUserId(), UserUpdateAdmin.builder().isMod(false).build());
        store.accountCreateOrGet(projectId, account);
        resource.restorePortalModerator(projectId, account);
        assertFalse(isMod(user));
    }

    @Test(timeout = 20_000L)
    public void restoreWithoutPortalUserLeavesCreationForLater() {
        AccountStore.Account account = account("account");
        resource.restorePortalModerator(projectId, account);
        assertEquals(Optional.empty(), store.getUserByIdentifier(projectId, UserStore.IdentifierType.EMAIL, EMAIL));
        assertTrue(isMod(store.accountCreateOrGet(projectId, account)));
    }

    @Test(timeout = 20_000L)
    public void removedTeammateCannotReturnToPrivatePortal() throws Exception {
        AccountStore.Account account = account("account");
        ProjectStore.Project project = privateProject(EmailSignup.ModeEnum.LOGINONLY);
        for (boolean isMod : new boolean[]{true, false}) {
            when(project.isAdmin("account")).thenReturn(true);
            UserModel user = store.accountCreateOrGet(projectId, account);
            store.updateUser(projectId, user.getUserId(), UserUpdateAdmin.builder().isMod(isMod).build());
            String notificationToken = store.createToken(projectId, user.getUserId(), Duration.ofDays(7));
            // Tokens are issued in whole seconds
            Thread.sleep(1_000L);
            assertTrue(ProjectAccess.isAdmitted(project, reload(user)));

            when(project.isAdmin("account")).thenReturn(false);
            resource.removePortalModerator(projectId, "account");
            assertEquals(Optional.empty(), store.verifyToken(notificationToken));
            assertEquals(ProjectAccess.Admission.REFUSED, ProjectAccess.check(project, reload(user)));
            // The same as anyone else if sign ups are open
            assertTrue(ProjectAccess.isAdmitted(privateProject(EmailSignup.ModeEnum.SIGNUPANDLOGIN), reload(user)));

            when(project.isAdmin("account")).thenReturn(true);
            assertTrue(ProjectAccess.isAdmitted(project, reload(user)));
        }
    }

    @Test(timeout = 20_000L)
    public void removedTeammateKeepsAccessBySso() {
        AccountStore.Account account = account("account");
        when(account.getEmailVerified()).thenReturn(true);
        UserModel user = store.accountCreateOrGet(projectId, account);
        ProjectStore.Project project = privateProject(EmailSignup.ModeEnum.LOGINONLY);
        when(project.isAdmin("account")).thenReturn(true);
        when(projectStore.getProject(projectId, true)).thenReturn(Optional.of(project));
        assertEquals(user.getUserId(), sso("employee", EMAIL, true).get().getUserId());
        resource.removePortalModerator(projectId, "account");
        assertFalse(isMod(user));
        assertTrue(ProjectAccess.isAdmitted(privateProject(EmailSignup.ModeEnum.LOGINONLY), reload(user)));
    }

    private ProjectStore.Project privateProject(EmailSignup.ModeEnum mode) {
        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        when(project.getVersionedConfigAdmin().getConfig().getSsoSecretKey()).thenReturn(SECRET);
        Onboarding onboarding = project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding();
        when(onboarding.getVisibility()).thenReturn(Onboarding.VisibilityEnum.PRIVATE);
        NotificationMethods methods = mock(NotificationMethods.class);
        when(methods.getEmail()).thenReturn(EmailSignup.builder().mode(mode).verification(EmailSignup.VerificationEnum.NONE).build());
        when(onboarding.getNotificationMethods()).thenReturn(methods);
        return project;
    }

    private UserModel reload(UserModel user) {
        return store.getUser(projectId, user.getUserId()).get();
    }

    private boolean isMod(UserModel user) {
        return store.getUser(projectId, user.getUserId()).get().getIsMod() == Boolean.TRUE;
    }

    private AccountStore.Account account(String accountId) {
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getAccountId()).thenReturn(accountId);
        when(account.getEmail()).thenReturn(EMAIL);
        when(account.getName()).thenReturn("teammate");
        return account;
    }

    private UserModel createRegularUser() {
        return store.createUser(new UserModel(
                projectId, IdUtil.randomId(), null, null, "teammate", EMAIL,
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
