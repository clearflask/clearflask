// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.antispam.AntiSpam;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.ForgotPassword;
import com.smotana.clearflask.api.model.UserCreate;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.TokenVerifyStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.resource.UserResource;
import org.junit.Test;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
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
    public void importedAuthorSignsInOnlyIfTheyCouldSignUp() throws Exception {
        UserModel user = mock(UserModel.class);
        when(user.getProjectId()).thenReturn("mine");
        when(user.getUserId()).thenReturn("user");
        when(user.getEmail()).thenReturn("author@example.com");
        when(user.isImportedAuthorOnly()).thenReturn(true);
        when(userStore.verifyToken("token")).thenReturn(Optional.of(user));
        when(userStore.createSession(any(), anyLong())).thenReturn(new UserSession("session", "mine", "user", 1L, null));

        for (EmailSignup closed : new EmailSignup[]{
                null,
                emailSignup(EmailSignup.ModeEnum.LOGINONLY, null),
                emailSignup(EmailSignup.ModeEnum.SIGNUPANDLOGIN, ImmutableList.of("company.com"))}) {
            setEmailSignup(closed);
            assertEquals(Optional.empty(), bind("mine"));
        }
        verify(userStore, never()).createSession(any(), anyLong());
        verify(userStore, never()).admitImportedUser(any(), any());

        for (EmailSignup open : new EmailSignup[]{
                emailSignup(EmailSignup.ModeEnum.SIGNUPANDLOGIN, null),
                emailSignup(EmailSignup.ModeEnum.SIGNUPANDLOGIN, ImmutableList.of("example.com"))}) {
            setEmailSignup(open);
            assertEquals(Optional.of(user), bind("mine"));
        }
        verify(userStore, times(2)).createSession(any(), anyLong());
        verify(userStore, times(2)).admitImportedUser("mine", "user");
    }

    @Test
    public void importedAuthorIsNotEmailedALoginLinkWhenSignupIsClosed() throws Exception {
        UserModel user = mock(UserModel.class);
        when(user.getProjectId()).thenReturn("mine");
        when(user.getEmail()).thenReturn("author@example.com");
        when(userStore.getUserByIdentifier("mine", UserStore.IdentifierType.EMAIL, "author@example.com")).thenReturn(Optional.of(user));
        NotificationService notificationService = mock(NotificationService.class);
        TokenVerifyStore tokenVerifyStore = mock(TokenVerifyStore.class);
        when(tokenVerifyStore.createToken(any())).thenReturn(new TokenVerifyStore.Token("target", "code", 1L));
        when(tokenVerifyStore.tryAcquireRecoveryEmail(any())).thenReturn(true);
        UserResource resource = new UserResource();
        UserBindUtil bind = new UserBindUtil();
        inject(bind, "userStore", userStore);
        inject(bind, "projectStore", projectStore);
        inject(resource, "userBindUtil", bind);
        inject(resource, "userStore", userStore);
        inject(resource, "projectStore", projectStore);
        inject(resource, "notificationService", notificationService);
        inject(resource, "tokenVerifyStore", tokenVerifyStore);
        inject(resource, "antiSpam", mock(AntiSpam.class));
        inject(resource, "sanitizer", mock(Sanitizer.class));
        UserCreate create = UserCreate.builder().email("author@example.com").build();

        setEmailSignup(emailSignup(EmailSignup.ModeEnum.LOGINONLY, null));
        when(user.isImportedAuthorOnly()).thenReturn(true);
        assertThrows(ApiException.class, () -> resource.userCreate("mine", create));
        resource.forgotPassword("mine", new ForgotPassword("author@example.com"));
        verifyNoInteractions(notificationService);

        // Same for a regular member keeps working
        when(user.isImportedAuthorOnly()).thenReturn(false);
        resource.userCreate("mine", create);
        verify(notificationService).onEmailLogin(any(), any(), any());
        resource.forgotPassword("mine", new ForgotPassword("author@example.com"));
        verify(notificationService).onForgotPassword(any(), any());
    }

    private EmailSignup emailSignup(EmailSignup.ModeEnum mode, List<String> allowedDomains) {
        return EmailSignup.builder()
                .mode(mode)
                .verification(EmailSignup.VerificationEnum.NONE)
                .allowedDomains(allowedDomains)
                .build();
    }

    private void setEmailSignup(EmailSignup emailSignup) {
        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        when(project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods().getEmail()).thenReturn(emailSignup);
        when(projectStore.getProject(eq("mine"), anyBoolean())).thenReturn(Optional.of(project));
    }

    private Optional<UserModel> bind(String projectId) throws Exception {
        UserBindUtil bind = new UserBindUtil();
        UserResource.Config config = mock(UserResource.Config.class);
        when(config.sessionExpiry()).thenReturn(Duration.ofDays(1));
        inject(bind, "configUserResource", config);
        inject(bind, "userStore", userStore);
        inject(bind, "projectStore", projectStore);
        inject(bind, "authCookie", mock(AuthCookie.class));
        return bind.userBind(mock(HttpServletRequest.class), mock(HttpServletResponse.class), projectId,
                Optional.empty(), Optional.empty(), Optional.of("token"), Optional.empty(), Optional.empty());
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Class<?> clazz = target.getClass();
        while (Arrays.stream(clazz.getDeclaredFields()).noneMatch(f -> f.getName().equals(name))) {
            clazz = clazz.getSuperclass();
        }
        Field field = clazz.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
