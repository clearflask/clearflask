// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.smotana.clearflask.antispam.AntiSpam;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.ForgotPassword;
import com.smotana.clearflask.api.model.NotificationMethods;
import com.smotana.clearflask.api.model.UserCreate;
import com.smotana.clearflask.api.model.UserLogin;
import com.smotana.clearflask.api.model.UserUpdate;
import com.smotana.clearflask.core.AuthorUpdater;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.TokenVerifyStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.IdentifierType;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.store.VoteStore;
import com.smotana.clearflask.store.VoteStore.ExpressModel;
import com.smotana.clearflask.store.VoteStore.FundModel;
import com.smotana.clearflask.store.VoteStore.ListResponse;
import com.smotana.clearflask.store.VoteStore.VoteModel;
import com.smotana.clearflask.store.VoteStore.VoteValue;
import com.smotana.clearflask.util.PasswordUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.AuthCookie;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.security.SignupEmailChallenge;
import com.smotana.clearflask.web.security.UserBindUtil;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InOrder;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class PortalUserLoginTest {

    private static final String PROJECT_ID = "project";
    private static final String EMAIL = "user@partner.com";

    private final UserResource resource = new UserResource();
    private final UserStore userStore = mock(UserStore.class);
    private final VoteStore voteStore = mock(VoteStore.class);
    private final IdeaStore ideaStore = mock(IdeaStore.class);
    private final TokenVerifyStore tokenVerifyStore = mock(TokenVerifyStore.class);
    private final NotificationService notificationService = mock(NotificationService.class);
    private final ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
    private final PasswordUtil passwordUtil = mock(PasswordUtil.class);
    private final AuthCookie authCookie = mock(AuthCookie.class);
    private final NotificationMethods notificationMethods = mock(NotificationMethods.class);

    @Before
    public void setup() throws Exception {
        ProjectStore projectStore = mock(ProjectStore.class);
        when(projectStore.getProject(PROJECT_ID, true)).thenReturn(Optional.of(project));
        when(project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods()).thenReturn(notificationMethods);
        when(project.getIntercomEmailToIdentityFun()).thenReturn(email -> null);
        when(passwordUtil.verify(any(), anyString(), anyString(), anyString())).thenReturn(true);
        UserResource.Config config = mock(UserResource.Config.class);
        when(config.sessionExpiry()).thenReturn(Duration.ofDays(1));
        when(config.sendOnEmailChangedEmailIfLastChangeGreaterThan()).thenReturn(Duration.ofDays(1));
        when(userStore.createSession(any(), anyLong(), anyBoolean())).thenReturn(new UserSession("session", PROJECT_ID, "user", 1L, null));
        when(userStore.confirmEmail(any(), eq(EMAIL))).thenAnswer(call -> Optional.of(call.getArgument(0)));
        when(tokenVerifyStore.createToken(any())).thenReturn(mock(TokenVerifyStore.Token.class));
        when(tokenVerifyStore.useToken("code", "loginViaEmail", PROJECT_ID, EMAIL)).thenReturn(true);
        when(tokenVerifyStore.tryAcquireVerificationEmail(any(), any(), any())).thenReturn(true);
        resource.sanitizer = mock(Sanitizer.class);
        UserBindUtil userBindUtil = mock(UserBindUtil.class);
        when(userBindUtil.canSignIn(any())).thenReturn(true);
        when(userBindUtil.tryAdmit(any())).thenReturn(true);
        inject("userBindUtil", userBindUtil);
        inject("userStore", userStore);
        inject("voteStore", voteStore);
        inject("ideaStore", ideaStore);
        inject("projectStore", projectStore);
        inject("tokenVerifyStore", tokenVerifyStore);
        inject("notificationService", notificationService);
        inject("passwordUtil", passwordUtil);
        inject("config", config);
        inject("authCookie", authCookie);
        inject("antiSpam", mock(AntiSpam.class));
        inject("authorUpdater", mock(AuthorUpdater.class));
        inject("signupEmailChallenge", mock(SignupEmailChallenge.class));
    }

    @Test
    public void loginIsRefusedOnceEmailIsTurnedOff() {
        user(false, true);
        assertLoginRefused();

        ApiException ex = assertThrows(ApiException.class, () -> resource.userCreate(PROJECT_ID, UserCreate.builder().email(EMAIL).build()));
        assertEquals("400: Email signup not allowed.", ex.getMessage());
        resource.forgotPassword(PROJECT_ID, new ForgotPassword(EMAIL));
        verifyNoInteractions(notificationService);
    }

    @Test
    public void loginIsRefusedOnceDomainIsRemoved() {
        user(false, true);
        email(EmailSignup.ModeEnum.SIGNUPANDLOGIN, ImmutableList.of("company.com"));
        assertLoginRefused();
        assertThrows(ApiException.class, () -> resource.userCreate(PROJECT_ID, UserCreate.builder().email(EMAIL).build()));
        verifyNoInteractions(notificationService);
    }

    @Test
    public void moderatorCanAlwaysLogin() {
        UserModel moderator = user(true, false);
        assertLoginAllowed("password", null);
        assertLoginAllowed(null, "code");
        resource.forgotPassword(PROJECT_ID, new ForgotPassword(EMAIL));
        verify(notificationService).onForgotPassword(any(), eq(moderator));
        verify(tokenVerifyStore, never()).tryAcquireRecoveryEmail(any());
        assertEquals(true, resource.userCreate(PROJECT_ID, UserCreate.builder().email(EMAIL).build()).getRequiresEmailLogin());
    }

    @Test
    public void existingUserCanLoginIfSignupsAreClosed() {
        user(false, false);
        email(EmailSignup.ModeEnum.LOGINONLY, null);
        assertLoginAllowed("password", null);
        assertLoginAllowed(null, "code");
        assertEquals(true, resource.userCreate(PROJECT_ID, UserCreate.builder().email(EMAIL).build()).getRequiresEmailLogin());
    }

    @Test
    public void allowedDomainNeedsProvenEmail() {
        email(EmailSignup.ModeEnum.SIGNUPANDLOGIN, ImmutableList.of("Partner.com"));
        UserModel unproven = user(false, false);
        assertLoginRefused("password", null, "Verify your email by signing in with a code sent to it");
        assertLoginAllowed(null, "code");
        verify(userStore).confirmEmail(unproven, EMAIL);
        user(false, true);
        assertLoginAllowed("password", null);
    }

    @Test
    public void singleSignOnUserCanLoginByCodeOnly() {
        email(EmailSignup.ModeEnum.SIGNUPANDLOGIN, null);
        UserModel user = user(false, true);
        when(userStore.getUserByIdentifier(PROJECT_ID, IdentifierType.EMAIL, EMAIL))
                .thenReturn(Optional.of(user.toBuilder().ssoGuid("guid").build()));
        assertLoginRefused("password", null);
        assertLoginAllowed(null, "code");
        resource.forgotPassword(PROJECT_ID, new ForgotPassword(EMAIL));
        verifyNoInteractions(notificationService);
        // Matched by an import, not a way to sign in
        when(userStore.getUserByIdentifier(PROJECT_ID, IdentifierType.EMAIL, EMAIL))
                .thenReturn(Optional.of(user.toBuilder().ssoGuid("gh-123").build()));
        assertLoginAllowed("password", null);
        resource.forgotPassword(PROJECT_ID, new ForgotPassword(EMAIL));
        verify(notificationService).onForgotPassword(any(), any());
    }

    @Test
    public void formerTeammateIsNotAMemberIfSignupsAreClosed() {
        email(EmailSignup.ModeEnum.LOGINONLY, null);
        UserModel user = user(false, true);
        when(userStore.getUserByIdentifier(PROJECT_ID, IdentifierType.EMAIL, EMAIL))
                .thenReturn(Optional.of(user.toBuilder().ssoGuid("account").formerAccountId("account").build()));
        assertLoginRefused(null, "code");
        assertEquals(Response.Status.UNAUTHORIZED, assertThrows(ApiException.class, () ->
                resource.userCreate(PROJECT_ID, UserCreate.builder().email(EMAIL).build())).getStatus());
        verifyNoInteractions(notificationService);
    }

    @Test
    public void loginIsRefusedIfCredentialsChangedMeanwhile() {
        email(EmailSignup.ModeEnum.SIGNUPANDLOGIN, null);
        UserModel user = user(false, true);
        when(passwordUtil.needsRehash("hash")).thenReturn(true);
        when(passwordUtil.verify(any(), anyString(), anyString(), eq("new-hash"))).thenReturn(false);
        when(userStore.rehashPassword(any(), any(), any(), any())).thenReturn(Optional.empty());
        for (UserModel changed : new UserModel[]{
                user.toBuilder().password("new-hash").build(),
                user.toBuilder().password(null).build(),
                user.toBuilder().email("new@example.com").build()}) {
            when(userStore.getUser(PROJECT_ID, "user", true)).thenReturn(Optional.of(changed));
            assertEquals(Response.Status.UNAUTHORIZED, assertThrows(ApiException.class, () ->
                    resource.userLogin(PROJECT_ID, new UserLogin(EMAIL, "password", null))).getStatus());
        }
        verify(userStore, times(3)).revokeSession(any(UserSession.class));
        verify(authCookie, never()).setAuthCookie(any(), any(), any(), any(), anyLong());
        // Another login has upgraded the hash of the same password
        when(userStore.getUser(PROJECT_ID, "user", true)).thenReturn(Optional.of(user.toBuilder().password("upgraded").build()));
        assertLoginAllowed("password", null);
    }

    @Test
    public void codeLoginIsRefusedIfEmailChangedMeanwhile() {
        email(EmailSignup.ModeEnum.SIGNUPANDLOGIN, null);
        user(false, false);
        when(userStore.confirmEmail(any(), any())).thenReturn(Optional.empty());
        assertLoginRefused(null, "code");
    }

    @Test
    public void emailChangeNeedsCodeIfSignupDoes() {
        login();
        user(false, true);
        email(EmailSignup.ModeEnum.SIGNUPANDLOGIN, ImmutableList.of("partner.com"));
        String newEmail = "new@partner.com";

        assertEquals(Response.Status.BAD_REQUEST, assertUpdateRefused("new@example.com", null));
        assertEquals(Response.Status.BAD_REQUEST, assertUpdateRefused("", null));
        verifyNoInteractions(notificationService);
        assertEquals(Response.Status.BAD_REQUEST, assertUpdateRefused(newEmail, "wrong"));
        verify(userStore, never()).updateUser(any(), any(), anyBoolean());

        when(tokenVerifyStore.tryAcquireVerificationEmail("userUpdateEmailVerify", PROJECT_ID, newEmail)).thenReturn(true, false);
        updateEmail(newEmail, null);
        updateEmail(newEmail, null);
        verify(notificationService, times(1)).onEmailVerify(any(), eq(newEmail), any());
        verify(userStore, times(2)).updateUser(any(), argThat((UserUpdate update) -> update.getEmail() == null), eq(false));

        when(tokenVerifyStore.useToken("code", "userUpdateEmailVerify/" + PROJECT_ID + "/user/" + newEmail)).thenReturn(true);
        updateEmail(newEmail, "code");
        verify(userStore).updateUser(any(), any(), eq(true));
    }

    @Test
    public void emailChangeNeedsNoCodeOtherwise() {
        login();
        user(false, false);
        updateEmail("a@example.com", null);
        email(EmailSignup.ModeEnum.SIGNUPANDLOGIN, null);
        updateEmail("b@example.com", null);
        // Same email is not a change
        email(EmailSignup.ModeEnum.SIGNUPANDLOGIN, ImmutableList.of("company.com"));
        updateEmail(EMAIL, null);
        verify(userStore, times(3)).updateUser(any(), any(), eq(false));
        verify(notificationService, never()).onEmailVerify(any(), any(), any());
    }

    private Response.Status assertUpdateRefused(String email, String code) {
        return assertThrows(ApiException.class, () -> updateEmail(email, code)).getStatus();
    }

    private void updateEmail(String email, String code) {
        resource.userUpdate(PROJECT_ID, "user", UserUpdate.builder().email(email).emailVerification(code).build());
    }

    @Test
    public void deletedUserTakesBackSupportFirst() {
        login();
        IdeaModel idea = mock(IdeaModel.class);
        when(idea.getIdeaId()).thenReturn("idea");
        when(ideaStore.getIdea(anyString(), anyString())).thenReturn(Optional.empty());
        when(ideaStore.getIdea(PROJECT_ID, "idea")).thenReturn(Optional.of(idea));
        when(ideaStore.getIdea(PROJECT_ID, "broken")).thenThrow(new RuntimeException("expected"));
        when(voteStore.voteListByUser(PROJECT_ID, "user", Optional.empty())).thenReturn(new ListResponse<>(ImmutableList.of(
                vote("broken"), vote("comment")), Optional.of("cursor")));
        when(voteStore.voteListByUser(PROJECT_ID, "user", Optional.of("cursor"))).thenReturn(new ListResponse<>(ImmutableList.of(
                vote("idea")), Optional.empty()));
        when(voteStore.expressListByUser(PROJECT_ID, "user", Optional.empty())).thenReturn(new ListResponse<>(ImmutableList.of(
                new ExpressModel("user", PROJECT_ID, "idea", ImmutableSet.of("+"))), Optional.empty()));
        when(voteStore.fundListByUser(PROJECT_ID, "user", Optional.empty())).thenReturn(new ListResponse<>(ImmutableList.of(
                new FundModel("user", PROJECT_ID, "idea", 5L), new FundModel("user", PROJECT_ID, "deleted", 5L)), Optional.empty()));

        resource.userDelete(PROJECT_ID, "user");

        InOrder order = inOrder(ideaStore, userStore);
        order.verify(userStore).revokeSessions(PROJECT_ID, "user", Optional.of("session"));
        order.verify(ideaStore).voteIdea(PROJECT_ID, "idea", "user", VoteValue.None);
        order.verify(ideaStore).expressIdeaSet(eq(PROJECT_ID), eq("idea"), eq("user"), any(), eq(Optional.empty()));
        order.verify(ideaStore).fundIdea(eq(PROJECT_ID), eq("idea"), eq("user"), eq(-5L), any(), any());
        order.verify(userStore).deleteUsers(PROJECT_ID, ImmutableList.of("user"));
        // Again for votes given meanwhile
        order.verify(ideaStore).voteIdea(PROJECT_ID, "idea", "user", VoteValue.None);
        order.verify(ideaStore).fundIdea(eq(PROJECT_ID), eq("idea"), eq("user"), eq(-5L), any(), any());
        verify(ideaStore, times(2)).voteIdea(any(), any(), any(), any());
        verify(ideaStore, times(2)).fundIdea(any(), any(), any(), anyLong(), any(), any());
    }

    private VoteModel vote(String targetId) {
        return new VoteModel("user", PROJECT_ID, targetId, VoteValue.Upvote.getValue());
    }

    private void assertLoginRefused() {
        assertLoginRefused("password", null);
        assertLoginRefused(null, "code");
    }

    private void assertLoginRefused(String password, String token) {
        assertLoginRefused(password, token, "Email or password incorrect");
    }

    private void assertLoginRefused(String password, String token, String message) {
        ApiException ex = assertThrows(ApiException.class, () -> resource.userLogin(PROJECT_ID, new UserLogin(EMAIL, password, token)));
        assertEquals(Response.Status.UNAUTHORIZED, ex.getStatus());
        assertEquals("401: " + message, ex.getMessage());
        verify(userStore, never()).createSession(any(), anyLong(), anyBoolean());
    }

    private void assertLoginAllowed(String password, String token) {
        assertEquals("user", resource.userLogin(PROJECT_ID, new UserLogin(EMAIL, password, token)).getUserId());
    }

    private void email(EmailSignup.ModeEnum mode, List<String> allowedDomains) {
        EmailSignup emailSignup = mock(EmailSignup.class);
        when(emailSignup.getMode()).thenReturn(mode);
        when(emailSignup.getAllowedDomains()).thenReturn(allowedDomains);
        when(notificationMethods.getEmail()).thenReturn(emailSignup);
    }

    private UserModel user(boolean isMod, boolean emailVerified) {
        UserModel user = new UserModel(
                PROJECT_ID, "user", null, isMod ? true : null, "user", EMAIL,
                emailVerified ? true : null, null, "hash", null, true, 0, null, null, null, Instant.now(),
                null, null, null, null, null, null, null, ImmutableSet.of());
        when(userStore.getUserByIdentifier(PROJECT_ID, IdentifierType.EMAIL, EMAIL)).thenReturn(Optional.of(user));
        when(userStore.getUser(PROJECT_ID, "user")).thenReturn(Optional.of(user));
        when(userStore.getUser(PROJECT_ID, "user", true)).thenReturn(Optional.of(user));
        when(userStore.updateUser(any(), any(), anyBoolean())).thenReturn(new UserStore.UserAndIndexingFuture(user, Futures.immediateFuture(null)));
        return user;
    }

    private void login() {
        ExtendedSecurityContext.ExtendedPrincipal principal = mock(ExtendedSecurityContext.ExtendedPrincipal.class);
        when(principal.getAuthenticatedUserSessionOpt()).thenReturn(Optional.of(new UserSession("session", PROJECT_ID, "user", 1L, null)));
        ExtendedSecurityContext securityContext = mock(ExtendedSecurityContext.class);
        when(securityContext.getUserPrincipal()).thenReturn(principal);
        resource.securityContext = securityContext;
    }

    private void inject(String name, Object value) throws Exception {
        for (Class<?> c = UserResource.class; c != null; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                field.setAccessible(true);
                field.set(resource, value);
                return;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(name);
    }
}
