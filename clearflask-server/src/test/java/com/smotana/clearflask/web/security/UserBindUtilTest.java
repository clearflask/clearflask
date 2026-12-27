// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.smotana.clearflask.api.model.NotificationMethods;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.web.resource.UserResource;
import org.junit.Test;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

public class UserBindUtilTest {

    private final UserStore userStore = mock(UserStore.class);
    private final ProjectStore projectStore = mock(ProjectStore.class);

    @Test
    public void authTokenOnlySignsInToItsOwnProject() throws Exception {
        UserModel user = mock(UserModel.class);
        when(user.getProjectId()).thenReturn("mine");
        when(user.getUserId()).thenReturn("user");
        when(userStore.verifyToken("token")).thenReturn(Optional.of(user));
        when(userStore.createSession(any(), anyLong())).thenReturn(new UserSession("session", "mine", "user", 1L, null));

        assertEquals(Optional.empty(), bind("other"));
        verify(userStore, never()).createSession(any(), anyLong());

        assertEquals(Optional.of(user), bind("mine"));
        verify(userStore).createSession(any(), anyLong());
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
        when(userStore.createSession(any(), anyLong())).thenReturn(new UserSession("new", "mine", "user", 1L, null));
        UserSession current = new UserSession("current", "mine", "user", Long.MAX_VALUE, null);
        ExtendedSecurityContext.ExtendedPrincipal principal = mock(ExtendedSecurityContext.ExtendedPrincipal.class);
        when(principal.getAuthenticatedUserSessionOpt()).thenReturn(Optional.of(current));

        // Not a token that confirms the email
        assertEquals(Optional.of(userBefore), bind("mine", Optional.of(principal)));
        when(user.hasProvenEmail()).thenReturn(true);
        when(userBefore.hasProvenEmail()).thenReturn(true);
        bind("mine", Optional.of(principal));
        verify(userStore, never()).createSession(any(), anyLong());

        when(userBefore.hasProvenEmail()).thenReturn(false);
        assertEquals(Optional.of(user), bind("mine", Optional.of(principal)));
        verify(userStore).createSession(any(), anyLong());
    }

    @Test
    public void browserPushSignsInOnlyWhileEnabled() throws Exception {
        UserModel user = mock(UserModel.class);
        when(userStore.getUserByIdentifier("mine", UserStore.IdentifierType.BROWSER_PUSH, "push")).thenReturn(Optional.of(user));
        when(userStore.createSession(any(), anyLong())).thenReturn(new UserSession("session", "mine", "user", 1L, null));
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
        return bind(projectId, Optional.empty());
    }

    private Optional<UserModel> bind(String projectId, Optional<ExtendedSecurityContext.ExtendedPrincipal> principalOpt) throws Exception {
        return bind(projectId, principalOpt, Optional.of("token"), Optional.empty());
    }

    private Optional<UserModel> bind(String projectId, Optional<ExtendedSecurityContext.ExtendedPrincipal> principalOpt, Optional<String> authTokenOpt, Optional<String> browserPushTokenOpt) throws Exception {
        UserBindUtil bind = new UserBindUtil();
        UserResource.Config config = mock(UserResource.Config.class);
        when(config.sessionExpiry()).thenReturn(Duration.ofDays(1));
        when(config.sessionRenewIfExpiringIn()).thenReturn(Duration.ofDays(1));
        inject(bind, "configUserResource", config);
        inject(bind, "userStore", userStore);
        inject(bind, "projectStore", projectStore);
        inject(bind, "authCookie", mock(AuthCookie.class));
        return bind.userBind(mock(HttpServletRequest.class), mock(HttpServletResponse.class), projectId,
                principalOpt, Optional.empty(), authTokenOpt, Optional.empty(), browserPushTokenOpt);
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
