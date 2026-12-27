// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.smotana.clearflask.antispam.AntiSpam;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.IdeaCreateAdmin;
import com.smotana.clearflask.api.model.NotifySubscribers;
import com.smotana.clearflask.api.model.UserCreate;
import com.smotana.clearflask.api.model.UserCreateResponse;
import com.smotana.clearflask.api.model.UserLogin;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.security.limiter.Limit;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.TokenVerifyStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.security.SignupEmailChallenge;
import com.smotana.clearflask.web.security.UserBindUtil;
import org.junit.Before;
import org.junit.Test;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class UserCreateEmailCooldownTest {

    private static final String EMAIL = "user@example.test";

    private final UserStore userStore = mock(UserStore.class);
    private final TokenVerifyStore tokenVerifyStore = mock(TokenVerifyStore.class);
    private final NotificationService notificationService = mock(NotificationService.class);
    private final SignupEmailChallenge signupEmailChallenge = mock(SignupEmailChallenge.class);
    private final UserResource resource = new UserResource();

    @Before
    public void setup() throws Exception {
        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        EmailSignup emailSignup = mock(EmailSignup.class);
        when(emailSignup.getMode()).thenReturn(EmailSignup.ModeEnum.SIGNUPANDLOGIN);
        when(emailSignup.getVerification()).thenReturn(EmailSignup.VerificationEnum.REQUIRED);
        when(emailSignup.getAllowedDomains()).thenReturn(null);
        when(project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods().getEmail()).thenReturn(emailSignup);
        ProjectStore projectStore = mock(ProjectStore.class);
        when(projectStore.getProject("project", true)).thenReturn(Optional.of(project));
        when(userStore.getUserByIdentifier(any(), any(), any())).thenReturn(Optional.empty());
        when(tokenVerifyStore.createToken(any(), any(), any())).thenReturn(new TokenVerifyStore.Token("target", "token", 0L));
        resource.sanitizer = mock(Sanitizer.class);
        UserBindUtil userBindUtil = mock(UserBindUtil.class);
        when(userBindUtil.canSignIn(any())).thenReturn(true);
        when(userBindUtil.tryAdmit(any())).thenReturn(true);
        inject("userBindUtil", userBindUtil);
        inject("antiSpam", mock(AntiSpam.class));
        inject("signupEmailChallenge", signupEmailChallenge);
        inject("projectStore", projectStore);
        inject("userStore", userStore);
        inject("tokenVerifyStore", tokenVerifyStore);
        inject("notificationService", notificationService);
    }

    @Test
    public void repeatedSignupSendsOneEmailWithSameResponse() {
        when(tokenVerifyStore.tryAcquireVerificationEmail("userCreateEmailVerify", "project", EMAIL)).thenReturn(true, false);
        UserCreateResponse first = resource.userCreate("project", UserCreate.builder().email(EMAIL).build());
        UserCreateResponse second = resource.userCreate("project", UserCreate.builder().email(EMAIL).build());
        assertEquals(first, second);
        assertEquals(true, second.getRequiresEmailVerification());
        verify(notificationService, times(1)).onEmailVerify(any(), any(), any());
        verify(tokenVerifyStore, times(1)).createToken(any(), any(), any());
    }

    @Test
    public void repeatedLoginSendsOneEmailWithSameResponse() {
        when(userStore.getUserByIdentifier("project", UserStore.IdentifierType.EMAIL, EMAIL)).thenReturn(Optional.of(mock(UserStore.UserModel.class)));
        when(tokenVerifyStore.tryAcquireVerificationEmail("loginViaEmail", "project", EMAIL)).thenReturn(true, false);
        UserCreateResponse first = resource.userCreate("project", UserCreate.builder().email(EMAIL).build());
        UserCreateResponse second = resource.userCreate("project", UserCreate.builder().email(EMAIL).build());
        assertEquals(first, second);
        verify(notificationService, times(1)).onEmailLogin(any(), any(), any());
        verify(tokenVerifyStore, times(1)).createToken(any(), any(), any());
    }

    @Test
    public void codeRequestedForOneSpellingWorksForAnother() {
        when(tokenVerifyStore.tryAcquireVerificationEmail(any(), any(), any())).thenReturn(true, false);
        resource.userCreate("project", UserCreate.builder().email("USER@example.test").build());
        resource.userCreate("project", UserCreate.builder().email(EMAIL).build());
        verify(tokenVerifyStore, times(1)).createToken(any(), any(), any());
        verify(tokenVerifyStore).createToken("userCreateEmailVerify", "project", EMAIL);
        verify(notificationService).onEmailVerify(any(), eq("USER@example.test"), any());

        assertInvalidCode("User@Example.test");
        verify(tokenVerifyStore).useToken("code", "userCreateEmailVerify", "project", EMAIL);
        // Issued before codes were bound to the lower-case address
        verify(tokenVerifyStore).useToken("code", "userCreateEmailVerify", "project", "User@Example.test");
    }

    @Test
    public void loginCodeRequestedForOneSpellingWorksForAnother() {
        UserStore.UserModel user = mock(UserStore.UserModel.class);
        when(userStore.getUserByIdentifier(any(), any(), any())).thenReturn(Optional.of(user));
        when(tokenVerifyStore.tryAcquireVerificationEmail(any(), any(), any())).thenReturn(true);
        resource.userCreate("project", UserCreate.builder().email("USER@example.test").build());
        verify(tokenVerifyStore).createToken("loginViaEmail", "project", EMAIL);

        try {
            resource.userLogin("project", UserLogin.builder().email("User@Example.test").token("code").build());
            fail("Expected rejection");
        } catch (ApiException ex) {
            assertEquals(Response.Status.UNAUTHORIZED, ex.getStatus());
        }
        verify(tokenVerifyStore).useToken("code", "loginViaEmail", "project", EMAIL);
        verify(tokenVerifyStore).useToken("code", "loginViaEmail", "project", "User@Example.test");
    }

    private void assertInvalidCode(String email) {
        try {
            resource.userCreate("project", UserCreate.builder().email(email).emailVerification("code").build());
            fail("Expected rejection");
        } catch (ApiException ex) {
            assertEquals(Response.Status.BAD_REQUEST, ex.getStatus());
        }
    }

    @Test
    public void challengeAppearsOnlyAfterRepeatedSignups() throws Exception {
        Limit limit = UserResource.class.getMethod("userCreate", String.class, UserCreate.class).getAnnotation(Limit.class);
        assertTrue(limit.challengeAfter() >= 10);
    }

    @Test
    public void loginsAndSignupsAreChallengedSeparately() {
        when(tokenVerifyStore.tryAcquireVerificationEmail(any(), any(), any())).thenReturn(true);
        doThrow(new ApiException(Response.Status.TOO_MANY_REQUESTS)).when(signupEmailChallenge).require(any(), eq("project"));
        UserCreate request = UserCreate.builder().email(EMAIL).build();
        assertThrows(ApiException.class, () -> resource.userCreate("project", request));

        UserStore.UserModel user = mock(UserStore.UserModel.class);
        when(userStore.getUserByIdentifier(any(), any(), any())).thenReturn(Optional.of(user));
        when(user.hasProvenEmail()).thenReturn(true);
        doThrow(new ApiException(Response.Status.TOO_MANY_REQUESTS)).when(signupEmailChallenge).requireForLogin(any(), eq("project"));
        assertThrows(ApiException.class, () -> resource.userCreate("project", request));
        verify(tokenVerifyStore, never()).tryAcquireVerificationEmail(any(), any(), any());

        doNothing().when(signupEmailChallenge).requireForLogin(any(), any());
        assertEquals(true, resource.userCreate("project", request).getRequiresEmailLogin());
        verify(notificationService).onEmailLogin(any(), eq(user), any());
    }

    @Test
    public void overlongSubscriberNotificationIsRejected() {
        IdeaResource ideaResource = new IdeaResource();
        ideaResource.sanitizer = new Sanitizer();
        for (NotifySubscribers notify : new NotifySubscribers[]{
                new NotifySubscribers("t".repeat(101), "body"), new NotifySubscribers("title", "b".repeat(2001))}) {
            IdeaCreateAdmin create = mock(IdeaCreateAdmin.class);
            when(create.getTitle()).thenReturn("title");
            when(create.getNotifySubscribers()).thenReturn(notify);
            try {
                ideaResource.ideaCreateAdmin("project", create, null);
                fail("Expected rejection");
            } catch (ApiException ex) {
                assertEquals(Response.Status.BAD_REQUEST, ex.getStatus());
            }
        }
    }

    private void inject(String name, Object value) throws Exception {
        Field field = UserResource.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
