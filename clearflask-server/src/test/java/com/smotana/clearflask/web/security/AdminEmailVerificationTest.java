// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.core.push.message.OnAdminEmailVerification;
import com.smotana.clearflask.core.push.provider.EmailService;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.store.TokenVerifyStore;
import com.smotana.clearflask.web.ApiException;
import org.junit.Test;
import javax.ws.rs.WebApplicationException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class AdminEmailVerificationTest {
    @Test public void mandatoryGatesOnlyNewUnverifiedAccounts() throws Exception {
        Fixture f = new Fixture();
        assertTrue(f.service.requiresVerification(f.account));
        when(f.account.getEmailVerificationRequiredAtSignup()).thenReturn(null);
        when(f.account.getEmailVerified()).thenReturn(null);
        assertFalse(f.service.requiresVerification(f.account));
        when(f.account.getEmailVerified()).thenReturn(true);
        assertFalse(f.service.requiresVerification(f.account));
    }
    @Test public void offAndOptionalAllowContinuation() throws Exception {
        Fixture f = new Fixture();
        for (String mode : new String[]{"off", "optional"}) {
            when(f.config.mode()).thenReturn(mode);
            assertFalse(f.service.requiresVerification(f.account));
        }
    }
    @Test public void enablingMandatoryPreservesAccountsCreatedWithOptionalOrOffPolicy() throws Exception {
        Fixture f = new Fixture();
        when(f.account.getEmailVerificationRequiredAtSignup()).thenReturn(false);
        when(f.config.mode()).thenReturn("optional"); assertFalse(f.service.requiresVerification(f.account));
        when(f.config.mode()).thenReturn("mandatory"); assertFalse(f.service.requiresVerification(f.account));
        when(f.account.getEmailVerificationRequiredAtSignup()).thenReturn(null);
        assertFalse(f.service.requiresVerification(f.account));
    }
    @Test(expected = IllegalArgumentException.class) public void invalidModeDoesNotDisableTheGate() throws Exception {
        Fixture f = new Fixture(); when(f.config.mode()).thenReturn("typo"); f.service.mode();
    }
    @Test public void platformWithoutMailServerDoesNotLockOutItsAdministrator() throws Exception {
        Fixture f = new Fixture(); when(f.mail.isConfigured()).thenReturn(false);
        assertTrue(f.service.requiresVerification(f.account));
        inject(f.service, "env", Environment.PRODUCTION_PLATFORM);
        assertEquals(AdminEmailVerification.Mode.optional, f.service.mode());
        assertFalse(f.service.requiresVerification(f.account));
        when(f.config.mode()).thenReturn("off");
        assertEquals(AdminEmailVerification.Mode.off, f.service.mode());
        when(f.config.mode()).thenReturn("mandatory"); when(f.mail.isConfigured()).thenReturn(true);
        assertTrue(f.service.requiresVerification(f.account));
    }
    @Test public void accountLetInWithoutMailServerKeepsAccessOnceThereIsOne() throws Exception {
        Fixture f = new Fixture(); inject(f.service, "env", Environment.PRODUCTION_PLATFORM);
        doAnswer(invocation -> when(f.account.getEmailVerificationRequiredAtSignup()).thenReturn(false))
                .when(f.accounts).waiveEmailVerification("owner");
        f.service.onAdmitted(f.account);
        when(f.mail.isConfigured()).thenReturn(false); when(f.config.mode()).thenReturn("off");
        f.service.onAdmitted(f.account);
        verify(f.accounts, never()).waiveEmailVerification(any());

        when(f.config.mode()).thenReturn("mandatory");
        assertFalse(f.service.requiresVerification(f.account));
        f.service.onAdmitted(f.account); f.service.onAdmitted(f.account);
        verify(f.accounts, times(1)).waiveEmailVerification("owner");
        when(f.mail.isConfigured()).thenReturn(true);
        assertFalse(f.service.requiresVerification(f.account));
    }
    @Test public void failedWaiverDoesNotFailTheRequest() throws Exception {
        Fixture f = new Fixture(); inject(f.service, "env", Environment.PRODUCTION_PLATFORM);
        when(f.mail.isConfigured()).thenReturn(false);
        doThrow(new IllegalStateException()).when(f.accounts).waiveEmailVerification(any());
        f.service.onAdmitted(f.account);
    }
    @Test public void failureNamesMissingMailServer() throws Exception {
        Fixture f = new Fixture(); doThrow(new IllegalStateException("SMTP unavailable")).when(f.mail).send(any());
        when(f.mail.isConfigured()).thenReturn(false);
        ApiException ex = assertThrows(ApiException.class, () -> f.service.send(f.account));
        assertTrue(ex.getUserFacingMessageOpt().get().contains("not configured"));
    }
    @Test public void offDoesNotAutomaticallySendVerification() throws Exception {
        Fixture f = new Fixture(); when(f.config.mode()).thenReturn("off");
        assertSame(f.account, f.service.afterSignup(f.account));
        verifyNoInteractions(f.tokens);
        verify(f.mail, never()).send(any());
    }
    @Test public void offInvitationSignupKeepsPendingContextWithoutAutomaticallySending() throws Exception {
        Fixture f = new Fixture(); when(f.config.mode()).thenReturn("off");
        when(f.account.getPendingInvitationId()).thenReturn("invitation");
        assertSame(f.account, f.service.afterSignup(f.account));
        assertEquals("invitation", f.account.getPendingInvitationId());
        verify(f.mail, never()).send(any());
    }
    @Test public void sendsPurposeBoundTokenToStoredMailbox() throws Exception {
        Fixture f = new Fixture(); f.service.send(f.account);
        verify(f.tokens).createToken("adminEmailVerification", "owner", "owner@example.com");
        verify(f.template).email(f.account, "owner:opaque-token", "");
        verify(f.accounts).finishEmailVerificationSend(eq("owner"), anyLong(), eq(true));
    }
    @Test public void concurrentOrThrottledSendDoesNotIssueAnotherToken() throws Exception {
        Fixture f = new Fixture();
        when(f.accounts.claimEmailVerificationSend(anyString(), anyString(), anyLong(), anyLong())).thenReturn(Optional.empty());
        when(f.account.getEmailVerificationResendAfter()).thenReturn(Instant.now().plusSeconds(60).getEpochSecond());
        try { f.service.send(f.account); fail(); }
        catch (WebApplicationException ex) { assertEquals(429, ex.getResponse().getStatus()); assertNotNull(ex.getResponse().getHeaderString("Retry-After")); }
        verifyNoInteractions(f.tokens);
        verify(f.mail, never()).send(any());
    }
    @Test public void deliveryFailureReleasesCooldownAndSignupRemainsRecoverable() throws Exception {
        Fixture f = new Fixture(); doThrow(new IllegalStateException("SMTP unavailable")).when(f.mail).send(any());
        assertSame(f.account, f.service.afterSignup(f.account));
        verify(f.accounts).finishEmailVerificationSend(eq("owner"), anyLong(), eq(false));
        assertFalse(f.account.getEmailVerified());
    }
    @Test public void disabledMailPreservesSignupAndDoesNotClaimOrIssueTokens() throws Exception {
        Fixture f = new Fixture(); when(f.mail.isEnabled()).thenReturn(false);
        assertSame(f.account, f.service.afterSignup(f.account));
        verify(f.accounts, never()).claimEmailVerificationSend(anyString(), anyString(), anyLong(), anyLong());
        verifyNoInteractions(f.tokens);
    }
    @Test public void wrongAuthenticatedAccountDoesNotConsumeToken() throws Exception {
        Fixture f = new Fixture();
        try { f.service.verify(f.account, "another-account:opaque-token"); fail(); }
        catch (ApiException ex) { assertEquals(403, ex.getStatus().getStatusCode()); }
        verifyNoInteractions(f.tokens);
        verify(f.accounts, never()).verifyEmail(anyString(), anyString());
    }
    @Test public void verificationUsesAccountAndCurrentCanonicalEmail() throws Exception {
        Fixture f = new Fixture();
        when(f.tokens.useToken("opaque-token", "adminEmailVerification", "owner", "owner@example.com")).thenReturn(true);
        Account verified = mock(Account.class);
        when(f.accounts.verifyEmail("owner", "Owner@Example.com")).thenReturn(verified);
        assertSame(verified, f.service.verify(f.account, "owner:opaque-token"));
    }
    @Test public void invalidExpiredOrConsumedTokenCannotSetFlag() throws Exception {
        Fixture f = new Fixture();
        try { f.service.verify(f.account, "owner:expired-token"); fail(); }
        catch (ApiException ex) { assertEquals(400, ex.getStatus().getStatusCode()); }
        verify(f.accounts, never()).verifyEmail(anyString(), anyString());
    }
    @Test public void verificationIsIdempotentForAlreadyVerifiedOwner() throws Exception {
        Fixture f = new Fixture(); when(f.account.getEmailVerified()).thenReturn(true);
        assertSame(f.account, f.service.verify(f.account, "owner:old-token"));
        verifyNoInteractions(f.tokens);
    }
    @Test public void pendingAccountAllowlistDoesNotPermitAdministrativeWrites() {
        assertTrue(AuthenticationFilter.allowsUnverifiedAccount("POST", "v1/admin/account/email/verification"));
        assertTrue(AuthenticationFilter.allowsUnverifiedAccount("POST", "api/v1/admin/account/email/verification/resend"));
        assertTrue(AuthenticationFilter.allowsUnverifiedAccount("POST", "v1/admin/account/bind"));
        assertTrue(AuthenticationFilter.allowsUnverifiedAccount("POST", "v1/admin/account/logout"));
        assertTrue(AuthenticationFilter.allowsUnverifiedAccount("POST", "v1/support/message"));
        assertTrue(AuthenticationFilter.allowsUnverifiedAccount("GET", "v1/admin/account/invitation"));
        assertFalse(AuthenticationFilter.allowsUnverifiedAccount("POST", "v1/admin/account/invitation"));
        assertFalse(AuthenticationFilter.allowsUnverifiedAccount("POST", "v1/admin/account/update"));
        assertFalse(AuthenticationFilter.allowsUnverifiedAccount("POST", "v1/project/admin"));
        assertFalse(AuthenticationFilter.allowsUnverifiedAccount("POST", "v1/superadmin/abuse/registration"));
        assertFalse(AuthenticationFilter.allowsUnverifiedAccount("GET", "v1/admin/account/email/verification"));
        assertFalse(AuthenticationFilter.allowsUnverifiedAccount("POST", "v1/admin/account/email/verification/extra"));
    }
    private static class Fixture {
        final AdminEmailVerification service = new AdminEmailVerification();
        final AdminEmailVerification.Config config = mock(AdminEmailVerification.Config.class);
        final AccountStore accounts = mock(AccountStore.class);
        final TokenVerifyStore tokens = mock(TokenVerifyStore.class);
        final EmailService mail = mock(EmailService.class);
        final OnAdminEmailVerification template = mock(OnAdminEmailVerification.class);
        final Account account = mock(Account.class);
        Fixture() throws Exception {
            when(mail.isEnabled()).thenReturn(true); when(mail.isConfigured()).thenReturn(true);
            when(config.mode()).thenReturn("mandatory"); when(config.resendCooldown()).thenReturn(Duration.ofMinutes(1)); when(config.origin()).thenReturn("");
            when(account.getEmailVerificationRequiredAtSignup()).thenReturn(true);
            when(account.getAccountId()).thenReturn("owner"); when(account.getEmail()).thenReturn("Owner@Example.com"); when(account.getEmailVerified()).thenReturn(false);
            when(accounts.getAccount("owner", false)).thenReturn(Optional.of(account));
            when(accounts.claimEmailVerificationSend(anyString(), anyString(), anyLong(), anyLong())).thenReturn(Optional.of(account));
            when(tokens.createToken(anyString(), anyString(), anyString())).thenReturn(new TokenVerifyStore.Token("target", "opaque-token", Instant.now().plusSeconds(900).getEpochSecond()));
            when(template.email(any(), anyString(), anyString())).thenReturn(new EmailService.Email("Owner@Example.com", "Verify", "html", "text", "owner", "ADMIN_EMAIL_VERIFICATION"));
            inject(service, "env", Environment.PRODUCTION_SELF_HOST); inject(service, "config", config); inject(service, "accounts", accounts); inject(service, "tokens", tokens); inject(service, "emailService", mail); inject(service, "email", template);
        }
    }
    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); field.set(target, value);
    }
}
