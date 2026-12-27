// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.AccountBindAdmin;
import com.smotana.clearflask.api.model.AccountBindAdminOauthToken;
import com.smotana.clearflask.api.model.AccountForgotPassword;
import com.smotana.clearflask.api.model.AccountLogin;
import com.smotana.clearflask.api.model.AccountUpdateAdmin;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.billing.PlanStore;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.security.ClearFlaskSso;
import com.smotana.clearflask.security.limiter.Limit;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.store.TokenVerifyStore;
import com.smotana.clearflask.util.ChatwootUtil;
import com.smotana.clearflask.util.IntercomUtil;
import com.smotana.clearflask.util.OAuthUtil;
import com.smotana.clearflask.util.PasswordUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.AdminEmailVerification;
import com.smotana.clearflask.web.security.AuthCookie;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import com.smotana.clearflask.web.security.RegistrationCaptcha;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.security.SuperAdminPredicate;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class AccountOauthLinkTest {

    private static final String EMAIL = "owner@example.com";

    private final AccountStore accounts = mock(AccountStore.class);
    private final AuthCookie authCookie = mock(AuthCookie.class);
    private final ExtendedPrincipal principal = mock(ExtendedPrincipal.class);
    private final PasswordUtil passwords = mock(PasswordUtil.class);
    private final TokenVerifyStore tokens = mock(TokenVerifyStore.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final AccountResource resource = new AccountResource();

    @Before
    public void setup() throws Exception {
        when(principal.getAccountSessionOpt()).thenReturn(Optional.empty());
        when(principal.getSuperAccountSessionOpt()).thenReturn(Optional.empty());
        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.empty());
        when(principal.getAuthenticatedSuperAccountIdOpt()).thenReturn(Optional.empty());
        ExtendedSecurityContext context = mock(ExtendedSecurityContext.class);
        when(context.getUserPrincipal()).thenReturn(principal);
        resource.securityContext = context;
        resource.sanitizer = mock(Sanitizer.class);
        AccountResource.Config config = mock(AccountResource.Config.class);
        when(config.oauthGithubClientId()).thenReturn("github");
        when(config.sessionExpiry()).thenReturn(Duration.ofDays(1));
        when(config.sessionRenewIfExpiringIn()).thenReturn(Duration.ZERO);
        AdminEmailVerification verification = mock(AdminEmailVerification.class);
        when(verification.mode()).thenReturn(AdminEmailVerification.Mode.optional);
        ClearFlaskSso sso = mock(ClearFlaskSso.class);
        when(sso.generateToken(any())).thenReturn("jwt");
        PlanStore plans = mock(PlanStore.class);
        when(plans.getBasePlanId(any())).thenReturn("plan");
        IntercomUtil intercom = mock(IntercomUtil.class);
        when(intercom.getIdentity(any())).thenReturn(Optional.empty());
        ChatwootUtil chatwoot = mock(ChatwootUtil.class);
        when(chatwoot.getIdentity(any())).thenReturn(Optional.empty());
        when(accounts.createSession(any(), anyLong())).thenReturn(new AccountStore.AccountSession("new", "owner", EMAIL, 1L));
        when(accounts.getAccountByOauthGuid(any())).thenReturn(Optional.empty());
        inject("config", config);
        inject("configApp", mock(Application.Config.class));
        inject("env", Environment.TEST);
        inject("accountStore", accounts);
        inject("registrationCaptcha", mock(RegistrationCaptcha.class));
        inject("authCookie", authCookie);
        inject("superAdminPredicate", mock(SuperAdminPredicate.class));
        inject("adminEmailVerification", verification);
        inject("cfSso", sso);
        inject("passwordUtil", passwords);
        inject("tokenVerifyStore", tokens);
        inject("notificationService", notifications);
        inject("planStore", plans);
        inject("intercomUtil", intercom);
        inject("chatwootUtil", chatwoot);
    }

    @Test
    public void matchingEmailIsLinkedUnlessPasswordWasReset() {
        Account account = account("hash", null, null);
        when(accounts.getAccountByEmail(EMAIL)).thenReturn(Optional.of(account));
        when(accounts.updateOauthGuid("owner", Optional.of("guid"))).thenReturn(account("hash", "guid", null));
        when(accounts.getAccount("owner", false)).thenReturn(Optional.of(account("hash", "guid", null)));
        assertTrue(signInWithGitHub().getOauthLinked());

        when(accounts.getAccountByEmail(EMAIL)).thenReturn(Optional.of(account("hash", null, "generation")));
        ApiException ex = assertThrows(ApiException.class, this::signInWithGitHub);
        assertEquals(Response.Status.CONFLICT, ex.getStatus());
        verify(accounts).updateOauthGuid(any(), any());

        // Accounts linked at the time are not affected
        when(accounts.getAccountByOauthGuid("guid")).thenReturn(Optional.of(account("hash", "guid", "generation")));
        assertTrue(signInWithGitHub().getOauthLinked());
    }

    @Test
    public void sessionIsNotIssuedIfPasswordIsResetMeanwhile() {
        when(accounts.getAccountByOauthGuid("guid")).thenReturn(Optional.of(account("hash", "guid", null)));
        when(accounts.getAccount("owner", false)).thenReturn(Optional.of(account("new-hash", null, "generation")));
        ApiException ex = assertThrows(ApiException.class, this::signInWithGitHub);
        assertEquals(Response.Status.CONFLICT, ex.getStatus());
        verify(accounts).revokeSession("new");
        verify(authCookie, never()).setAuthCookie(any(), any(), any(), any(), anyLong());
    }

    @Test
    public void providerReplacesAccountSignedInAlready() {
        login(account("hash", "other-guid", null).toBuilder().accountId("other").build());
        when(accounts.getAccountByOauthGuid("guid")).thenReturn(Optional.of(account("hash", "guid", null)));
        when(accounts.getAccount("owner", false)).thenReturn(Optional.of(account("hash", "guid", null)));
        assertEquals("owner", signInWithGitHub().getAccountId());
        verify(authCookie).setAuthCookie(any(), any(), any(), eq("new"), anyLong());
    }

    @Test
    public void accountWithoutPasswordIsToldToUseItsProvider() {
        Account account = account(null, "google-guid", null).toBuilder().emailVerified(null).build();
        when(accounts.getAccountByEmail(EMAIL)).thenReturn(Optional.of(account));
        ApiException ex = assertThrows(ApiException.class, this::signInWithGitHub);
        assertEquals(Response.Status.CONFLICT, ex.getStatus());
        assertTrue(ex.getUserFacingMessageOpt().get(), ex.getUserFacingMessageOpt().get().contains("different provider"));

        when(tokens.tryAcquireRecoveryEmail(EMAIL)).thenReturn(true, false);
        resource.accountForgotPassword(new AccountForgotPassword(EMAIL));
        resource.accountForgotPassword(new AccountForgotPassword(EMAIL));
        verify(notifications, times(1)).onAdminForgotPasswordOauth(account);
        verify(notifications, never()).onAdminForgotPassword(any(), any());
    }

    @Test
    public void sessionIsNotIssuedIfPasswordChangesDuringLogin() {
        AccountLogin login = new AccountLogin(EMAIL, "password");
        Account account = account("hash", null, null);
        when(accounts.getAccountByEmail(EMAIL)).thenReturn(Optional.of(account));
        when(passwords.verify(any(), eq("password"), eq(EMAIL), eq("hash"))).thenReturn(true);
        when(passwords.verify(any(), eq("password"), eq(EMAIL), eq("upgraded"))).thenReturn(true);
        when(passwords.needsRehash("hash")).thenReturn(true);
        when(accounts.rehashPassword(any(), any(), any())).thenReturn(Optional.empty());

        when(accounts.getAccount("owner", false)).thenReturn(Optional.of(account("new-hash", null, "generation")));
        ApiException ex = assertThrows(ApiException.class, () -> resource.accountLoginAdmin(login));
        assertEquals(Response.Status.UNAUTHORIZED, ex.getStatus());
        verify(accounts).revokeSession("new");
        verify(authCookie, never()).setAuthCookie(any(), any(), any(), any(), anyLong());

        // Another login has upgraded the hash of the same password
        when(accounts.getAccount("owner", false)).thenReturn(Optional.of(account("upgraded", null, null)));
        assertEquals("owner", resource.accountLoginAdmin(login).getAccountId());
    }

    @Test
    public void passwordIsNotChangedAfterReset() {
        Account account = account("hash", null, null);
        login(account);
        when(accounts.updatePassword(eq(account), any(), any())).thenReturn(Optional.empty());
        ApiException ex = assertThrows(ApiException.class, () ->
                resource.accountUpdateAdmin(AccountUpdateAdmin.builder().password("mine").build()));
        assertEquals(Response.Status.CONFLICT, ex.getStatus());
    }

    @Test
    public void passwordChangeIsBoundToSessionOfThatAccount() {
        Account account = account("hash", null, null);
        when(accounts.updatePassword(any(), any(), any())).thenReturn(Optional.of(account));
        AccountUpdateAdmin update = AccountUpdateAdmin.builder().password("mine").build();

        login(account);
        resource.accountUpdateAdmin(update);
        verify(accounts).updatePassword(eq(account), any(), eq(Optional.of("current")));

        // Only signed in as super admin
        when(principal.getAccountSessionOpt()).thenReturn(Optional.empty());
        when(principal.getSuperAccountSessionOpt()).thenReturn(Optional.of(new AccountStore.AccountSession("super", "owner", EMAIL, Long.MAX_VALUE)));
        resource.accountUpdateAdmin(update);
        verify(accounts).updatePassword(eq(account), any(), eq(Optional.of("super")));

        // Authenticated by API key while signed in to another account
        when(principal.getAccountSessionOpt()).thenReturn(Optional.of(new AccountStore.AccountSession("foreign", "other", EMAIL, Long.MAX_VALUE)));
        when(principal.getSuperAccountSessionOpt()).thenReturn(Optional.empty());
        resource.accountUpdateAdmin(update);
        verify(accounts).updatePassword(eq(account), any(), eq(Optional.empty()));
    }

    @Test
    public void loginIsRefusedIfSessionsWereRevokedMeanwhile() {
        Account account = account("hash", null, null);
        when(accounts.getAccountByEmail(EMAIL)).thenReturn(Optional.of(account));
        when(passwords.verify(any(), any(), any(), any())).thenReturn(true);
        when(accounts.getAccount("owner", false)).thenReturn(Optional.of(account.toBuilder().sessionGeneration("next").build()));
        assertThrows(ApiException.class, () -> resource.accountLoginAdmin(new AccountLogin(EMAIL, "password")));
        verify(accounts).revokeSession("new");
    }

    @Test
    public void invitationIsViewedWithoutCaptcha() throws Exception {
        assertEquals(-1, AccountResource.class.getMethod("accountViewInvitationAdmin", String.class)
                .getAnnotation(Limit.class).challengeAfter());
    }

    @Test
    public void unlinkingEndsOtherSessions() {
        login(account("hash", "guid", null));
        when(accounts.updateOauthGuid("owner", Optional.empty())).thenReturn(account("hash", null, "generation"));
        assertEquals(false, resource.accountUpdateAdmin(AccountUpdateAdmin.builder().unlinkOauth(true).build()).getOauthLinked());
        verify(accounts).revokeSessions("owner", "current");
    }

    @Test
    public void onlyWayToSignInCannotBeUnlinked() {
        login(account(null, "guid", null));
        assertThrows(ApiException.class, () -> resource.accountUpdateAdmin(AccountUpdateAdmin.builder().unlinkOauth(true).build()));
        verify(accounts, never()).updateOauthGuid(any(), any());
    }

    private void login(Account account) {
        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.of("owner"));
        when(principal.getAccountSessionOpt()).thenReturn(Optional.of(new AccountStore.AccountSession("current", "owner", EMAIL, Long.MAX_VALUE)));
        when(accounts.getAccount("owner", false)).thenReturn(Optional.of(account));
    }

    private com.smotana.clearflask.api.model.AccountAdmin signInWithGitHub() {
        try (MockedStatic<OAuthUtil> oauth = mockStatic(OAuthUtil.class)) {
            oauth.when(() -> OAuthUtil.fetch(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                    .thenReturn(Optional.of(new OAuthUtil.OAuthResult("guid", Optional.of("Owner"), Optional.of(EMAIL), true)));
            return resource.accountBindAdmin(AccountBindAdmin.builder()
                    .oauthToken(AccountBindAdminOauthToken.builder().id("github").code("code").build()).build()).getAccount();
        }
    }

    private static Account account(String password, String oauthGuid, String passwordResetGeneration) {
        return Account.builder().accountId("owner").email(EMAIL).password(password).oauthGuid(oauthGuid)
                .status(SubscriptionStatus.ACTIVE).planid("plan").created(Instant.EPOCH).name("Owner")
                .projectIds(ImmutableSet.of()).externalProjectIds(ImmutableSet.of()).digestOptOutForProjectIds(ImmutableSet.of())
                .emailVerified(true).passwordResetGeneration(passwordResetGeneration).build();
    }

    private void inject(String name, Object value) throws Exception {
        Field field = AccountResource.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
