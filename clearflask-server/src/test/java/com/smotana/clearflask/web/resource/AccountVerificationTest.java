// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.AccountAdmin;
import com.smotana.clearflask.api.model.AccountVerifyEmailAdmin;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.billing.PlanStore;
import com.smotana.clearflask.security.ClearFlaskSso;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.util.ChatwootUtil;
import com.smotana.clearflask.util.IntercomUtil;
import com.smotana.clearflask.web.security.AdminEmailVerification;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import com.smotana.clearflask.web.security.SuperAdminPredicate;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.*;

public class AccountVerificationTest {

    private final AccountStore accounts = mock(AccountStore.class);
    private final AdminEmailVerification verification = mock(AdminEmailVerification.class);
    private final AccountResource resource = new AccountResource();

    @Before
    public void setup() throws Exception {
        ExtendedPrincipal principal = mock(ExtendedPrincipal.class);
        when(principal.getAccountSessionOpt()).thenReturn(Optional.of(
                new AccountStore.AccountSession("current", "owner", "owner@example.com", 1L)));
        ExtendedSecurityContext context = mock(ExtendedSecurityContext.class);
        when(context.getUserPrincipal()).thenReturn(principal);
        resource.securityContext = context;
        IntercomUtil intercom = mock(IntercomUtil.class);
        when(intercom.getIdentity("owner@example.com")).thenReturn(Optional.of("intercom-hash"));
        ChatwootUtil chatwoot = mock(ChatwootUtil.class);
        when(chatwoot.getIdentity("owner@example.com")).thenReturn(Optional.of("chatwoot-hash"));
        PlanStore plans = mock(PlanStore.class);
        when(plans.getBasePlanId(any())).thenReturn("plan");
        ClearFlaskSso sso = mock(ClearFlaskSso.class);
        when(sso.generateToken(any())).thenReturn("jwt");
        when(verification.mode()).thenReturn(AdminEmailVerification.Mode.optional);
        inject("accountStore", accounts);
        inject("intercomUtil", intercom);
        inject("chatwootUtil", chatwoot);
        inject("planStore", plans);
        inject("cfSso", sso);
        inject("superAdminPredicate", mock(SuperAdminPredicate.class));
        inject("adminEmailVerification", verification);
    }

    @Test
    public void supportIdentityIsWithheldOnlyWhileUnverified() {
        AccountAdmin unverified = resend(false);
        assertNull(unverified.getIntercomIdentity());
        assertNull(unverified.getChatwootIdentity());
        for (Boolean verified : new Boolean[]{true, null}) {
            AccountAdmin result = resend(verified);
            assertEquals("intercom-hash", result.getIntercomIdentity());
            assertEquals("chatwoot-hash", result.getChatwootIdentity());
        }
    }

    @Test
    public void verifyingEndsOtherSessions() {
        verify(false);
        org.mockito.Mockito.verify(accounts).revokeSessions("owner", "current");
    }

    @Test
    public void repeatedOrLegacyVerificationKeepsOtherSessions() {
        verify(true);
        verify(null);
        org.mockito.Mockito.verify(accounts, never()).revokeSessions(any(), any());
    }

    private AccountAdmin resend(Boolean verified) {
        Account account = account(verified);
        when(accounts.getAccount("owner", false)).thenReturn(Optional.of(account));
        when(verification.send(account)).thenReturn(account);
        return resource.accountResendVerificationAdmin();
    }

    private void verify(Boolean verifiedBefore) {
        Account before = account(verifiedBefore);
        when(accounts.getAccount("owner", false)).thenReturn(Optional.of(before));
        when(verification.verify(before, "token")).thenReturn(account(true));
        AccountAdmin result = resource.accountVerifyEmailAdmin(new AccountVerifyEmailAdmin("token"));
        assertEquals("intercom-hash", result.getIntercomIdentity());
    }

    private static Account account(Boolean verified) {
        return Account.builder().accountId("owner").email("owner@example.com")
                .status(SubscriptionStatus.ACTIVE).planid("plan").created(Instant.EPOCH).name("Owner")
                .projectIds(ImmutableSet.of()).externalProjectIds(ImmutableSet.of()).digestOptOutForProjectIds(ImmutableSet.of())
                .emailVerified(verified).build();
    }

    private void inject(String name, Object value) throws Exception {
        Field field = AccountResource.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
