// SPDX-FileCopyrightText: 2026 Matus Faro
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.name.Names;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.UserAdmin;
import com.smotana.clearflask.api.model.UserCreateAdmin;
import com.smotana.clearflask.api.model.UserUpdateAdmin;
import com.smotana.clearflask.core.AuthorUpdater;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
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
import com.smotana.clearflask.util.PasswordUtil;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.util.StringableSecretKey;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.security.UserBindUtil;
import com.smotana.clearflask.web.util.WebhookService;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.elasticsearch.client.RestHighLevelClient;
import org.jooq.DSLContext;
import org.junit.Before;
import org.junit.Test;

import javax.ws.rs.core.SecurityContext;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Optional;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** On a portal closed to sign ups, an admin decides whether the author of imported content may sign in. */
public class ImportedAuthorAdmissionTest extends AbstractTest {

    private static final String EMAIL = "author@example.com";

    @Inject
    private UserStore store;
    @Inject
    private ProjectStore projectStore;

    private final String projectId = IdUtil.randomId();
    private final UserResource resource = new UserResource();
    private final UserBindUtil userBindUtil = new UserBindUtil();
    private final NotificationService notificationService = mock(NotificationService.class);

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
    public void setupMocks() throws Exception {
        when(projectStore.getSearchEngineForProject(anyString())).thenReturn(SearchEngine.READWRITE_MYSQL);
        Project project = mock(Project.class, RETURNS_DEEP_STUBS);
        when(projectStore.getProject(anyString(), anyBoolean())).thenReturn(Optional.of(project));
        when(project.getIntercomEmailToIdentityFun()).thenReturn(email -> null);
        EmailSignup loginOnly = mock(EmailSignup.class);
        when(loginOnly.getMode()).thenReturn(EmailSignup.ModeEnum.LOGINONLY);
        when(project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods().getEmail()).thenReturn(loginOnly);
        PasswordUtil passwordUtil = mock(PasswordUtil.class);
        when(passwordUtil.saltHashPassword(any(), any(), any())).thenReturn("hashed");

        inject(UserBindUtil.class, userBindUtil, "userStore", store);
        inject(UserBindUtil.class, userBindUtil, "projectStore", projectStore);
        inject(UserResource.class, resource, "userBindUtil", userBindUtil);
        SecurityContext securityContext = mock(SecurityContext.class);
        when(securityContext.isUserInRole(Role.PROJECT_ADMIN)).thenReturn(true);
        inject(AbstractResource.class, resource, "securityContext", securityContext);
        inject(UserResource.class, resource, "userStore", store);
        inject(UserResource.class, resource, "projectStore", projectStore);
        inject(UserResource.class, resource, "passwordUtil", passwordUtil);
        inject(UserResource.class, resource, "notificationService", notificationService);
        inject(UserResource.class, resource, "authorUpdater", mock(AuthorUpdater.class));
        resource.sanitizer = mock(Sanitizer.class);
    }

    @Test(timeout = 20_000L)
    public void addingImportedAuthorLetsThemIn() {
        UserModel author = importUser("gh-1");
        assertFalse(userBindUtil.canSignIn(author));

        UserAdmin added = resource.userCreateAdmin(projectId, UserCreateAdmin.builder().name("Jane").email(EMAIL).balance(5L).build());

        assertEquals(author.getUserId(), added.getUserId());
        assertEquals("Jane", reload(author).getName());
        assertEquals(5L, reload(author).getBalance());
        assertNull(reload(author).getIsMod());
        assertTrue(userBindUtil.canSignIn(reload(author)));
        verify(notificationService, never()).onModInvite(any(), any());

        // From now on a member as any other
        assertConflict(() -> resource.userCreateAdmin(projectId, UserCreateAdmin.builder().name("Jane").email(EMAIL).build()));
    }

    @Test(timeout = 20_000L)
    public void addingMemberLinkedBeforeTrackingLetsThemIn() {
        UserModel member = createUntracked(IdUtil.randomId(), "gh-12");
        assertFalse(userBindUtil.canSignIn(member));

        assertEquals(member.getUserId(), resource.userCreateAdmin(projectId, UserCreateAdmin.builder().email(EMAIL).build()).getUserId());

        assertTrue(userBindUtil.canSignIn(reload(member)));
        assertEquals("author", reload(member).getName());
        // A later event of the integration doesn't lock them out again
        assertEquals(member.getUserId(), importUser("gh-12").getUserId());
        assertTrue(userBindUtil.canSignIn(reload(member)));
    }

    @Test(timeout = 20_000L)
    public void addingImportedAuthorAsModeratorInvitesThem() {
        UserModel author = importUser("gh-1");
        assertTrue(resource.userCreateAdmin(projectId, UserCreateAdmin.builder().email(EMAIL).isMod(true).build()).getIsMod());
        verify(notificationService).onModInvite(any(), argThat(user -> user.getUserId().equals(author.getUserId())));

        // Access as a regular user remains
        resource.userUpdateAdmin(projectId, author.getUserId(), UserUpdateAdmin.builder().isMod(false).build());
        assertTrue(userBindUtil.canSignIn(reload(author)));
    }

    @Test(timeout = 20_000L)
    public void addingWithPasswordNeedsUserWithoutSingleSignOn() {
        UserModel slackUser = createUntracked("slack-U0123ABC", null);
        assertFalse(userBindUtil.canSignIn(slackUser));
        resource.userCreateAdmin(projectId, UserCreateAdmin.builder().email(EMAIL).password("pass").build());
        assertEquals("hashed", reload(slackUser).getPassword());
        assertTrue(userBindUtil.canSignIn(reload(slackUser)));

        // Nobody signs in with the guid of an import
        UserModel author = store.importCreateOrGet(projectId, "gh-1", () -> Optional.of("gh@example.com"), () -> Optional.of("author"), true);
        resource.userCreateAdmin(projectId, UserCreateAdmin.builder().email("gh@example.com").password("pass").build());
        assertEquals("hashed", reload(author).getPassword());
    }

    @Test(timeout = 20_000L)
    public void rejectedPasswordChangesNothing() {
        UserModel author = createUntracked("slack-U0123ABC", "guid");
        ApiException ex = assertThrows(ApiException.class, () ->
                resource.userCreateAdmin(projectId, UserCreateAdmin.builder().name("Jane").email(EMAIL).password("pass").build()));
        assertEquals(400, ex.getStatus().getStatusCode());
        assertEquals(author, reload(author));
    }

    @Test(timeout = 20_000L)
    public void onlySignInDetailsSetByAdminLetIn() {
        UserModel author = importUser("gh-1");
        resource.userUpdateAdmin(projectId, author.getUserId(), UserUpdateAdmin.builder().name("Jane").build());
        assertFalse(userBindUtil.canSignIn(reload(author)));
        resource.userUpdateAdmin(projectId, author.getUserId(), UserUpdateAdmin.builder().email("").build());
        assertFalse(userBindUtil.canSignIn(reload(author)));

        resource.userUpdateAdmin(projectId, author.getUserId(), UserUpdateAdmin.builder().email("jane@example.com").build());
        assertTrue(userBindUtil.canSignIn(reload(author)));
    }

    @Test(timeout = 20_000L)
    public void addingExistingMemberIsStillRejected() {
        store.createUser(untracked(IdUtil.randomId(), null));
        assertConflict(() -> resource.userCreateAdmin(projectId, UserCreateAdmin.builder().email(EMAIL).build()));
    }

    private void assertConflict(Runnable runnable) {
        assertEquals(409, assertThrows(ApiException.class, runnable::run).getStatus().getStatusCode());
    }

    private UserModel importUser(String guid) {
        return store.importCreateOrGet(projectId, guid, () -> Optional.of(EMAIL), () -> Optional.of("author"), true);
    }

    private UserModel createUntracked(String userId, String ssoGuid) {
        UserModel user = store.createUser(untracked(userId, ssoGuid)).getUser();
        assertNull(user.getImportedOnly());
        return user;
    }

    private UserModel untracked(String userId, String ssoGuid) {
        return new UserModel(
                projectId, userId, ssoGuid, null, "author", EMAIL,
                null, null, null, null, true, 0, null, null, null, Instant.now(),
                null, null, null, null, null, null, null, ImmutableSet.of());
    }

    private UserModel reload(UserModel user) {
        return store.getUser(projectId, user.getUserId()).get();
    }

    private static void inject(Class<?> clazz, Object target, String name, Object value) throws Exception {
        Field field = clazz.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
