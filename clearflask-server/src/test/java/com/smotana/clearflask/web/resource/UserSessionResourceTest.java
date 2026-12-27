// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.Onboarding.VisibilityEnum;
import com.smotana.clearflask.api.model.UserLogin;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.TokenVerifyStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.util.PasswordUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.AuthCookie;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.security.UserBindUtil;
import org.junit.Test;

import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.SecurityContext;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class UserSessionResourceTest {

    private static final String EMAIL = "user@company.com";

    private final UserStore userStore = mock(UserStore.class);
    private final ProjectStore projectStore = mock(ProjectStore.class);
    private final AuthCookie authCookie = mock(AuthCookie.class);
    private final UserModel user = UserModel.builder().projectId("project").userId("user").email(EMAIL).password("hash")
            .created(Instant.EPOCH).subscribedCategoryIds(ImmutableSet.of()).build();

    @Test
    public void unverifiedUserOfRestrictedProjectNeedsToLoginWithCode() throws Exception {
        UserResource resource = userResource("company.com");
        when(userStore.confirmEmail(user, EMAIL)).thenReturn(Optional.of(user.toBuilder().emailVerified(true).build()));

        assertUnauthorized(resource, UserLogin.builder().email(EMAIL).password("password").build());
        verify(userStore, never()).confirmEmail(any(), any());

        assertEquals(Boolean.TRUE, resource.userLogin("project", UserLogin.builder().email(EMAIL).token("123456").build()).getEmailVerified());
        verify(userStore).createSession(any(), anyLong(), anyBoolean());
    }

    @Test
    public void userOutsideOfAllowedDomainsCannotLogin() throws Exception {
        UserResource resource = userResource("other.com");
        assertUnauthorized(resource, UserLogin.builder().email(EMAIL).password("password").build());
        assertUnauthorized(resource, UserLogin.builder().email(EMAIL).token("123456").build());
    }

    @Test
    public void accountLogoutRevokesPortalSessions() throws Exception {
        AccountResource resource = new AccountResource();
        when(authCookie.wireName(anyString())).thenAnswer(call -> "__Host-" + call.getArgument(0));
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getCookies()).thenReturn(new Cookie[]{
                new Cookie("__Host-cf_usr_auth_a", "hsession"), new Cookie("cf_usr_auth_b", "session"), new Cookie("other", "value")});
        inject(resource, "request", request);
        inject(resource, "securityContext", mock(SecurityContext.class));
        inject(resource, "accountStore", mock(AccountStore.class));
        inject(resource, "userStore", userStore);
        inject(resource, "authCookie", authCookie);

        resource.accountLogoutAdmin();

        verify(userStore).revokeSession("hsession");
        verify(userStore).revokeSession("session");
        verify(authCookie).unsetAuthCookie(any(), any(), eq("cf_usr_auth_a"));
        verify(authCookie).unsetAuthCookie(any(), any(), eq("cf_usr_auth_b"));
        verifyNoMoreInteractions(userStore);
    }

    private void assertUnauthorized(UserResource resource, UserLogin login) {
        ApiException ex = assertThrows(ApiException.class, () -> resource.userLogin("project", login));
        assertEquals(Response.Status.UNAUTHORIZED, ex.getStatus());
        verify(userStore, never()).createSession(any(), anyLong(), anyBoolean());
    }

    private UserResource userResource(String allowedDomain) throws Exception {
        Project project = mock(Project.class, RETURNS_DEEP_STUBS);
        when(project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getVisibility()).thenReturn(VisibilityEnum.PRIVATE);
        when(project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods().getEmail()).thenReturn(
                new EmailSignup(EmailSignup.ModeEnum.SIGNUPANDLOGIN, EmailSignup.PasswordEnum.NONE,
                        EmailSignup.VerificationEnum.NONE, ImmutableList.of(allowedDomain)));
        when(project.getModel().getAccessRestrictedAt()).thenReturn(Instant.now());
        when(project.getIntercomEmailToIdentityFun()).thenReturn(email -> null);
        when(projectStore.getProject("project", true)).thenReturn(Optional.of(project));
        when(userStore.getUserByIdentifier("project", UserStore.IdentifierType.EMAIL, EMAIL)).thenReturn(Optional.of(user));
        when(userStore.getUser("project", "user", true)).thenReturn(Optional.of(user));
        when(userStore.createSession(any(), anyLong(), anyBoolean())).thenReturn(new UserSession("hsession", "project", "user", 1L, null));
        PasswordUtil passwordUtil = mock(PasswordUtil.class);
        when(passwordUtil.verify(any(), any(), any(), any())).thenReturn(true);
        TokenVerifyStore tokenVerifyStore = mock(TokenVerifyStore.class);
        when(tokenVerifyStore.useToken("123456", "loginViaEmail", "project", EMAIL)).thenReturn(true);
        UserResource.Config config = mock(UserResource.Config.class);
        when(config.sessionExpiry()).thenReturn(Duration.ofDays(1));

        UserResource resource = new UserResource();
        UserBindUtil userBindUtil = mock(UserBindUtil.class);
        when(userBindUtil.canSignIn(any())).thenReturn(true);
        when(userBindUtil.tryAdmit(any())).thenReturn(true);
        inject(resource, "userBindUtil", userBindUtil);
        inject(resource, "sanitizer", mock(Sanitizer.class));
        inject(resource, "config", config);
        inject(resource, "userStore", userStore);
        inject(resource, "projectStore", projectStore);
        inject(resource, "passwordUtil", passwordUtil);
        inject(resource, "tokenVerifyStore", tokenVerifyStore);
        inject(resource, "authCookie", authCookie);
        return resource;
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Class<?> clazz = target.getClass();
        while (true) {
            try {
                Field field = clazz.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException ex) {
                clazz = clazz.getSuperclass();
            }
        }
    }
}
