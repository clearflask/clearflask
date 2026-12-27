// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.smotana.clearflask.store.TokenVerifyStore;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

public class UserBindUtilTest {

    private final UserStore userStore = mock(UserStore.class);
    private final TokenVerifyStore tokenVerifyStore = mock(TokenVerifyStore.class);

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
    public void emailChangeRecoverySignsInOnce() throws Exception {
        UserModel user = mock(UserModel.class);
        when(user.getProjectId()).thenReturn("mine");
        when(user.getUserId()).thenReturn("john-doe-1");
        when(userStore.getUser("mine", "john-doe-1")).thenReturn(Optional.of(user));
        when(userStore.createSession(any(), anyLong())).thenReturn(new UserSession("session", "mine", "john-doe-1", 1L, null));
        when(tokenVerifyStore.createTokenWithExpiry(any(Duration.class), anyString()))
                .thenReturn(new TokenVerifyStore.Token("target", "se-cr_et", 1L));
        when(tokenVerifyStore.useToken("se-cr_et", "userEmailChangeRecovery/mine/john-doe-1")).thenReturn(true, false);
        String authToken = EmailChangeRecovery.createAuthToken(tokenVerifyStore, "mine", "john-doe-1", Duration.ofDays(7));

        assertEquals(Optional.empty(), bind("other", authToken));
        assertEquals(Optional.of(user), bind("mine", authToken));
        assertEquals(Optional.empty(), bind("mine", authToken));
        assertEquals(Optional.empty(), bind("mine", "emailchange.garbage"));
        verify(userStore, never()).verifyToken(any());
    }

    @Test
    public void emailChangeRecoveryIsRefusedOnceLinkedToProvider() throws Exception {
        UserModel user = mock(UserModel.class);
        when(user.getProjectId()).thenReturn("mine");
        when(user.getUserId()).thenReturn("user");
        when(user.getSsoGuid()).thenReturn("guid");
        when(userStore.getUser("mine", "user")).thenReturn(Optional.of(user));
        when(tokenVerifyStore.useToken("token", "userEmailChangeRecovery/mine/user")).thenReturn(true);

        assertEquals(Optional.empty(), bind("mine", "emailchange.user.token"));
        verify(userStore, never()).createSession(any(), anyLong());
    }

    private Optional<UserModel> bind(String projectId) throws Exception {
        return bind(projectId, "token");
    }

    private Optional<UserModel> bind(String projectId, String authToken) throws Exception {
        UserBindUtil bind = new UserBindUtil();
        UserResource.Config config = mock(UserResource.Config.class);
        when(config.sessionExpiry()).thenReturn(Duration.ofDays(1));
        inject(bind, "configUserResource", config);
        inject(bind, "userStore", userStore);
        inject(bind, "authCookie", mock(AuthCookie.class));
        inject(bind, "tokenVerifyStore", tokenVerifyStore);
        return bind.userBind(mock(HttpServletRequest.class), mock(HttpServletResponse.class), projectId,
                Optional.empty(), Optional.empty(), Optional.of(authToken), Optional.empty(), Optional.empty());
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
