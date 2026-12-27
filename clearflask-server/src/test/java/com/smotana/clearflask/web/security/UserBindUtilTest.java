// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.NotificationMethods;
import com.smotana.clearflask.api.model.Onboarding;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.web.resource.UserResource;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import org.junit.Test;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class UserBindUtilTest {

    private final UserStore userStore = mock(UserStore.class);
    private final ProjectStore projectStore = mock(ProjectStore.class);
    private final AuthCookie authCookie = mock(AuthCookie.class);
    private boolean secure = true;

    @Test
    public void authTokenOnlySignsInToItsOwnProject() throws Exception {
        UserModel user = mock(UserModel.class);
        when(user.getProjectId()).thenReturn("mine");
        when(user.getUserId()).thenReturn("user");
        when(userStore.verifyToken("token")).thenReturn(Optional.of(user));
        when(userStore.createSession(any(), anyLong(), anyBoolean())).thenReturn(new UserSession("session", "mine", "user", 1L, null));

        assertEquals(Optional.empty(), bind("other"));
        verify(userStore, never()).createSession(any(), anyLong(), anyBoolean());

        assertEquals(Optional.of(user), bind("mine"));
        verify(userStore).createSession(any(), anyLong(), anyBoolean());
    }

    @Test
    public void sessionOfAnotherProjectIsIgnored() throws Exception {
        UserSession session = session("hsession", "mine");
        UserModel user = mock(UserModel.class);
        when(userStore.getUser("mine", "user")).thenReturn(Optional.of(user));

        assertEquals(Optional.empty(), bind("other", Optional.of(session), Optional.empty()));
        verify(userStore, never()).revokeSessions(any(), any(), any());

        assertEquals(Optional.of(user), bind("mine", Optional.of(session), Optional.empty()));
        verify(userStore, never()).createSession(any(), anyLong(), anyBoolean());
    }

    @Test
    public void sessionFromBeforeHostCookiesIsReplaced() throws Exception {
        UserSession session = session("session", "mine");
        UserModel user = mock(UserModel.class);
        when(userStore.getUser("mine", "user")).thenReturn(Optional.of(user));
        when(userStore.createSession(eq(user), anyLong(), anyBoolean())).thenReturn(session("hsession", "mine"));

        assertEquals(Optional.of(user), bind("mine", Optional.of(session), Optional.empty()));

        verify(authCookie).setAuthCookie(any(), any(), eq("cf_usr_auth_mine"), eq("hsession"), anyLong());
        verify(userStore).refreshSession(eq(session), eq(session.getTtlInEpochSec()));
        verify(userStore).createSession(eq(user), anyLong(), eq(true));
    }

    @Test
    public void replacedSessionOutlivesALostResponseButNotForever() throws Exception {
        UserSession session = new UserSession("session", "mine", "user", Instant.now().plus(Duration.ofDays(200)).getEpochSecond(), null);
        UserModel user = mock(UserModel.class);
        when(userStore.getUser("mine", "user")).thenReturn(Optional.of(user));
        when(userStore.createSession(eq(user), anyLong(), anyBoolean())).thenReturn(session("hsession", "mine"));

        bind("mine", Optional.of(session), Optional.empty());

        long expected = Instant.now().plus(Duration.ofDays(30)).getEpochSecond();
        verify(userStore).refreshSession(eq(session), longThat(ttl -> Math.abs(ttl - expected) < 60));
    }

    @Test
    public void sessionStaysPlainWithoutHostCookies() throws Exception {
        secure = false;
        UserModel user = mock(UserModel.class);
        when(user.getProjectId()).thenReturn("mine");
        when(userStore.getUser("mine", "user")).thenReturn(Optional.of(user));
        when(userStore.verifyToken("token")).thenReturn(Optional.of(user));
        when(userStore.createSession(any(), anyLong(), anyBoolean())).thenReturn(session("session", "mine"));

        bind("mine", Optional.of(session("session", "mine")), Optional.empty());
        verify(userStore, never()).createSession(any(), anyLong(), anyBoolean());
        bind("mine");
        verify(userStore).createSession(any(), anyLong(), eq(false));
    }

    @Test
    public void refusedUserCannotSignInWithTokenToPrivateProject() throws Exception {
        UserModel user = UserModel.builder().projectId("mine").userId("user").created(Instant.now())
                .subscribedCategoryIds(ImmutableSet.of()).build();
        when(userStore.verifyToken("token")).thenReturn(Optional.of(user));
        Project project = ProjectAccessTest.project(Onboarding.VisibilityEnum.PRIVATE, ProjectAccessTest.methods(null, false, null), null);
        when(projectStore.getProject("mine", true)).thenReturn(Optional.of(project));

        assertEquals(Optional.empty(), bind("mine"));
        verify(userStore, never()).createSession(any(), anyLong(), anyBoolean());
    }

    private static UserSession session(String sessionId, String projectId) {
        return new UserSession(sessionId, projectId, "user", Instant.now().plus(Duration.ofDays(1)).getEpochSecond(), null);
    }

    @Test
    public void newSessionIsCreatedIfAuthTokenRevokedTheCurrentOne() throws Exception {
        UserModel user = mock(UserModel.class);
        when(user.getProjectId()).thenReturn("mine");
        when(user.getUserId()).thenReturn("user");
        when(userStore.verifyToken("token")).thenReturn(Optional.of(user));
        UserModel userBefore = mock(UserModel.class);
        when(userBefore.getUserId()).thenReturn("user");
        when(userStore.getUser("mine", "user")).thenReturn(Optional.of(userBefore));
        when(userStore.createSession(any(), anyLong(), anyBoolean())).thenReturn(new UserSession("new", "mine", "user", 1L, null));
        UserSession current = session("hcurrent", "mine");

        // Not a token that confirms the email
        assertEquals(Optional.of(userBefore), bind("mine", Optional.of(current), Optional.of("token")));
        when(user.hasProvenEmail()).thenReturn(true);
        when(userBefore.hasProvenEmail()).thenReturn(true);
        bind("mine", Optional.of(current), Optional.of("token"));
        verify(userStore, never()).createSession(any(), anyLong(), anyBoolean());

        when(userBefore.hasProvenEmail()).thenReturn(false);
        assertEquals(Optional.of(user), bind("mine", Optional.of(current), Optional.of("token")));
        verify(userStore).createSession(any(), anyLong(), anyBoolean());
    }

    @Test
    public void browserPushSignsInOnlyWhileEnabled() throws Exception {
        UserModel user = mock(UserModel.class);
        when(user.getBrowserPushToken()).thenReturn("push");
        when(userStore.getUserByIdentifier("mine", UserStore.IdentifierType.BROWSER_PUSH, "push")).thenReturn(Optional.of(user));
        when(userStore.createSession(any(), anyLong(), anyBoolean())).thenReturn(new UserSession("session", "mine", "user", 1L, null));
        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        when(projectStore.getProject("mine", true)).thenReturn(Optional.of(project));
        NotificationMethods methods = mock(NotificationMethods.class);
        when(project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods()).thenReturn(methods);

        when(methods.getBrowserPush()).thenReturn(false);
        assertEquals(Optional.empty(), bind("mine", Optional.empty(), Optional.empty(), Optional.of("push")));
        when(methods.getBrowserPush()).thenReturn(true);
        assertEquals(Optional.of(user), bind("mine", Optional.empty(), Optional.empty(), Optional.of("push")));
    }

    private Optional<UserModel> bind(String projectId) throws Exception {
        return bind(projectId, Optional.empty(), Optional.of("token"));
    }

    private Optional<UserModel> bind(String projectId, Optional<UserSession> sessionOpt, Optional<String> authTokenOpt) throws Exception {
        return bind(projectId, sessionOpt, authTokenOpt, Optional.empty());
    }

    private Optional<UserModel> bind(String projectId, Optional<UserSession> sessionOpt, Optional<String> authTokenOpt, Optional<String> browserPushTokenOpt) throws Exception {
        when(authCookie.wireName(any())).thenAnswer(call -> (secure ? "__Host-" : "") + call.getArgument(0));
        doCallRealMethod().when(authCookie).isHostCookie(any());
        UserBindUtil bind = new UserBindUtil();
        UserResource.Config config = mock(UserResource.Config.class);
        when(config.sessionExpiry()).thenReturn(Duration.ofDays(1));
        when(config.sessionRenewIfExpiringIn()).thenReturn(Duration.ofHours(1));
        inject(bind, "configUserResource", config);
        inject(bind, "userStore", userStore);
        inject(bind, "projectStore", projectStore);
        inject(bind, "authCookie", authCookie);
        return bind.userBind(mock(HttpServletRequest.class), mock(HttpServletResponse.class), projectId,
                sessionOpt.map(session -> new ExtendedPrincipal("user", "127.0.0.1", Optional.empty(), Optional.empty(),
                        Optional.of(session), Optional.empty(), Optional.empty())),
                Optional.empty(), authTokenOpt, Optional.empty(), browserPushTokenOpt);
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
