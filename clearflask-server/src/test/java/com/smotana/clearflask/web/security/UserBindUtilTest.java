// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.NotificationMethods;
import com.smotana.clearflask.api.model.Onboarding;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.antispam.AntiSpam;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.ForgotPassword;
import com.smotana.clearflask.api.model.UserCreate;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.TokenVerifyStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.resource.UserResource;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import javax.ws.rs.core.Response;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.BiPredicate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class UserBindUtilTest {

    private final UserStore userStore = mock(UserStore.class);
    private final ProjectStore projectStore = mock(ProjectStore.class);
    private final AccountStore accountStore = mock(AccountStore.class);
    private final AuthCookie authCookie = mock(AuthCookie.class);
    private boolean secure = true;
    private final TokenVerifyStore tokenVerifyStore = mock(TokenVerifyStore.class);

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

        // Signed out on purpose, unlike guests they can sign in again
        when(user.getSsoGuid()).thenReturn("guid");
        assertEquals(Optional.empty(), bind("mine", Optional.empty(), Optional.empty(), Optional.of("push")));
    }

    @Test
    public void emailChangeRecoverySignsInOnce() throws Exception {
        UserModel user = mock(UserModel.class);
        when(user.getProjectId()).thenReturn("mine");
        when(user.getUserId()).thenReturn("john-doe-1");
        when(userStore.getUser("mine", "john-doe-1")).thenReturn(Optional.of(user));
        when(userStore.createSession(any(), anyLong(), anyBoolean())).thenReturn(new UserSession("session", "mine", "john-doe-1", 1L, null));
        when(tokenVerifyStore.createTokenWithExpiry(any(Duration.class), anyString()))
                .thenReturn(new TokenVerifyStore.Token("target", "se-cr_et", 1L));
        when(tokenVerifyStore.useToken("se-cr_et", "userEmailChangeRecovery/mine/john-doe-1")).thenReturn(true, false);
        String authToken = EmailChangeRecovery.createAuthToken(tokenVerifyStore, "mine", "john-doe-1", false, true, Duration.ofDays(7));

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
        when(user.hasSingleSignOn()).thenReturn(true);
        when(userStore.getUser("mine", "user")).thenReturn(Optional.of(user));
        when(tokenVerifyStore.useToken("token", "userEmailChangeRecovery/mine/user")).thenReturn(true);

        assertEquals(Optional.empty(), bind("mine", "emailchange.user.token"));
        verify(userStore, never()).createSession(any(), anyLong(), anyBoolean());
    }

    @Test
    public void emailChangeRecoveryIsRefusedOnceNewEmailIsProven() throws Exception {
        UserModel user = mock(UserModel.class);
        when(user.getProjectId()).thenReturn("mine");
        when(user.getUserId()).thenReturn("user");
        when(userStore.getUser("mine", "user")).thenReturn(Optional.of(user));
        when(userStore.createSession(any(), anyLong(), anyBoolean())).thenReturn(session("hnew", "mine"));
        when(tokenVerifyStore.createTokenWithExpiry(any(), eq("userEmailChangeRecovery/mine/u.user"))).thenReturn(new TokenVerifyStore.Token("target", "token", 1L));
        when(tokenVerifyStore.useToken("token", "userEmailChangeRecovery/mine/user")).thenReturn(true);
        when(tokenVerifyStore.useToken("token", "userEmailChangeRecovery/mine/u.user")).thenReturn(true);
        String unverified = EmailChangeRecovery.createAuthToken(tokenVerifyStore, "mine", "user", false, false, Duration.ofDays(7));

        assertEquals(Optional.of(user), bind("mine", unverified));
        when(user.hasProvenEmail()).thenReturn(true);
        assertEquals(Optional.empty(), bind("mine", unverified));
        // Verified by whoever changed it
        assertEquals(Optional.of(user), bind("mine", "emailchange.user.token"));
    }

    @Test
    public void emailChangeRecoveryIsRefusedOnceMadeModerator() throws Exception {
        UserModel user = mock(UserModel.class);
        when(user.getProjectId()).thenReturn("mine");
        when(user.getUserId()).thenReturn("user");
        when(user.getIsMod()).thenReturn(true);
        when(userStore.getUser("mine", "user")).thenReturn(Optional.of(user));
        when(userStore.createSession(any(), anyLong(), anyBoolean())).thenReturn(session("hnew", "mine"));
        when(tokenVerifyStore.createTokenWithExpiry(any(), any())).thenReturn(new TokenVerifyStore.Token("target", "token", 1L));
        when(tokenVerifyStore.useToken("token", "userEmailChangeRecovery/mine/u.user")).thenReturn(true);
        when(tokenVerifyStore.useToken("token", "userEmailChangeRecovery/mine/m.user")).thenReturn(true);

        assertEquals(Optional.empty(), bind("mine", EmailChangeRecovery.createAuthToken(tokenVerifyStore, "mine", "user", false, false, Duration.ofDays(7))));
        // Already was one when the email changed
        String moderator = EmailChangeRecovery.createAuthToken(tokenVerifyStore, "mine", "user", true, false, Duration.ofDays(7));
        assertEquals(Optional.of(user), bind("mine", moderator));
        when(user.hasProvenEmail()).thenReturn(true);
        assertEquals(Optional.empty(), bind("mine", moderator));
    }

    @Test
    public void importedAuthorSignsInOnlyIfTheyCouldSignUp() throws Exception {
        UserModel user = mock(UserModel.class);
        when(user.getProjectId()).thenReturn("mine");
        when(user.getUserId()).thenReturn("user");
        when(user.getEmail()).thenReturn("author@example.com");
        when(user.isImportedAuthorOnly()).thenReturn(true);
        when(userStore.verifyToken("token")).thenReturn(Optional.of(user));
        when(userStore.createSession(any(), anyLong(), anyBoolean())).thenReturn(new UserSession("session", "mine", "user", 1L, null));

        for (EmailSignup closed : new EmailSignup[]{
                null,
                emailSignup(EmailSignup.ModeEnum.LOGINONLY, null),
                emailSignup(EmailSignup.ModeEnum.SIGNUPANDLOGIN, ImmutableList.of("company.com"))}) {
            setEmailSignup(closed);
            assertEquals(Optional.empty(), bind("mine"));
        }
        verify(userStore, never()).createSession(any(), anyLong(), anyBoolean());
        verify(userStore, never()).admitImportedUser(any(), any());

        for (EmailSignup open : new EmailSignup[]{
                emailSignup(EmailSignup.ModeEnum.SIGNUPANDLOGIN, null),
                emailSignup(EmailSignup.ModeEnum.SIGNUPANDLOGIN, ImmutableList.of("example.com"))}) {
            setEmailSignup(open);
            assertEquals(Optional.of(user), bind("mine"));
        }
        verify(userStore, times(2)).createSession(any(), anyLong(), anyBoolean());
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
        when(tokenVerifyStore.createToken(any(), any(), any())).thenReturn(new TokenVerifyStore.Token("target", "code", 1L));
        when(tokenVerifyStore.tryAcquireVerificationEmail(any(), any(), any())).thenReturn(true);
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
        inject(resource, "signupEmailChallenge", mock(SignupEmailChallenge.class));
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

    @Test
    public void currentEmailOfTeammateIsRecognized() throws Exception {
        setEmailSignup(emailSignup(EmailSignup.ModeEnum.SIGNUPANDLOGIN, null));
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getEmail()).thenReturn("Owner@example.com");
        when(account.getEmailVerified()).thenReturn(null);
        when(accountStore.getAccount("owner", true)).thenReturn(Optional.of(account));
        when(userStore.ssoCreateOrGet(any(), any(), any(), any())).thenReturn(Optional.empty());
        bind("mine", Optional.empty(), Optional.empty(), Optional.empty(), Optional.of("sso"));
        ArgumentCaptor<BiPredicate<String, String>> isAccountEmail = ArgumentCaptor.forClass(BiPredicate.class);
        verify(userStore).ssoCreateOrGet(eq("mine"), any(), eq("sso"), isAccountEmail.capture());

        assertTrue(isAccountEmail.getValue().test("owner", "owner@example.com"));
        assertFalse(isAccountEmail.getValue().test("owner", "other@example.com"));
        when(account.getEmailVerified()).thenReturn(false);
        assertFalse(isAccountEmail.getValue().test("owner", "owner@example.com"));
    }

    @Test
    public void ssoTokenWinsOverSessionOfSomeoneElse() throws Exception {
        setEmailSignup(emailSignup(EmailSignup.ModeEnum.SIGNUPANDLOGIN, null));
        UserModel guest = mock(UserModel.class);
        when(guest.getUserId()).thenReturn("user");
        when(userStore.getUser("mine", "user")).thenReturn(Optional.of(guest));
        UserModel ssoUser = mock(UserModel.class);
        when(ssoUser.getUserId()).thenReturn("sso");
        Optional<UserSession> session = Optional.of(new UserSession(UserStore.HOST_COOKIE_SESSION_ID_PREFIX + "session", "mine", "user", Instant.now().plus(Duration.ofDays(2)).getEpochSecond(), null));
        when(userStore.createSession(any(), anyLong(), anyBoolean())).thenReturn(new UserSession("new", "mine", "sso", 1L, null));
        when(userStore.ssoCreateOrGet(eq("mine"), any(), eq("sso"), any())).thenReturn(Optional.of(ssoUser));

        assertEquals(Optional.of(ssoUser), bind("mine", session, Optional.empty(), Optional.empty(), Optional.of("sso")));
        verify(userStore).createSession(eq(ssoUser), anyLong(), anyBoolean());

        // Same user keeps the session unless it was just revoked
        when(ssoUser.getUserId()).thenReturn("user");
        assertEquals(Optional.of(guest), bind("mine", session, Optional.empty(), Optional.empty(), Optional.of("sso")));
        verify(userStore, times(1)).createSession(any(), anyLong(), anyBoolean());
        when(ssoUser.getAuthTokenValidityStart()).thenReturn(Instant.now());
        assertEquals(Optional.of(ssoUser), bind("mine", session, Optional.empty(), Optional.empty(), Optional.of("sso")));
        verify(userStore, times(2)).createSession(any(), anyLong(), anyBoolean());

        // Outdated or refused token
        when(userStore.ssoCreateOrGet(eq("mine"), any(), eq("sso"), any())).thenReturn(Optional.empty());
        assertEquals(Optional.of(guest), bind("mine", session, Optional.empty(), Optional.empty(), Optional.of("sso")));
        when(userStore.ssoCreateOrGet(eq("mine"), any(), eq("sso"), any())).thenThrow(new ApiException(Response.Status.FORBIDDEN, "refused"));
        assertEquals(Optional.of(guest), bind("mine", session, Optional.empty(), Optional.empty(), Optional.of("sso")));
        assertThrows(ApiException.class, () -> bind("mine", Optional.empty(), Optional.empty(), Optional.empty(), Optional.of("sso")));
        verify(userStore, times(2)).createSession(any(), anyLong(), anyBoolean());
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
        when(project.getModel().getAccessRestrictedAt()).thenReturn(null);
        when(projectStore.getProject(eq("mine"), anyBoolean())).thenReturn(Optional.of(project));
    }

    private Optional<UserModel> bind(String projectId) throws Exception {
        return bind(projectId, "token");
    }

    private Optional<UserModel> bind(String projectId, String authToken) throws Exception {
        return bind(projectId, Optional.empty(), Optional.of(authToken));
    }

    private Optional<UserModel> bind(String projectId, Optional<UserSession> sessionOpt, Optional<String> authTokenOpt) throws Exception {
        return bind(projectId, sessionOpt, authTokenOpt, Optional.empty());
    }

    private Optional<UserModel> bind(String projectId, Optional<UserSession> sessionOpt, Optional<String> authTokenOpt, Optional<String> browserPushTokenOpt) throws Exception {
        return bind(projectId, sessionOpt, authTokenOpt, browserPushTokenOpt, Optional.empty());
    }

    private Optional<UserModel> bind(String projectId, Optional<UserSession> sessionOpt, Optional<String> authTokenOpt, Optional<String> browserPushTokenOpt, Optional<String> ssoTokenOpt) throws Exception {
        when(authCookie.wireName(any())).thenAnswer(call -> (secure ? "__Host-" : "") + call.getArgument(0));
        doCallRealMethod().when(authCookie).isHostCookie(any());
        UserBindUtil bind = new UserBindUtil();
        UserResource.Config config = mock(UserResource.Config.class);
        when(config.sessionExpiry()).thenReturn(Duration.ofDays(1));
        when(config.sessionRenewIfExpiringIn()).thenReturn(Duration.ofHours(1));
        inject(bind, "configUserResource", config);
        inject(bind, "userStore", userStore);
        inject(bind, "projectStore", projectStore);
        inject(bind, "accountStore", accountStore);
        inject(bind, "authCookie", authCookie);
        inject(bind, "tokenVerifyStore", tokenVerifyStore);
        return bind.userBind(mock(HttpServletRequest.class), mock(HttpServletResponse.class), projectId,
                sessionOpt.map(session -> new ExtendedPrincipal("user", "127.0.0.1", Optional.empty(), Optional.empty(),
                        Optional.of(session), Optional.empty(), Optional.empty())),
                ssoTokenOpt, authTokenOpt, Optional.empty(), browserPushTokenOpt);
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
