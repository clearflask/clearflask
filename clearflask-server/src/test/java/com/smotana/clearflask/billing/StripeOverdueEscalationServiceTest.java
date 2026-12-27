// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.billing;

import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.AccountStore.SearchAccountsResponse;
import org.junit.Test;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.*;

public class StripeOverdueEscalationServiceTest {

    @Test
    public void accountWithPaymentMethodIsNotEscalated() throws Exception {
        StripeOverdueEscalationService service = new StripeOverdueEscalationService();
        StripeOverdueEscalationService.Config config = mock(StripeOverdueEscalationService.Config.class);
        when(config.enabled()).thenReturn(true);
        when(config.cancelEnabled()).thenReturn(true);
        when(config.overdueDays()).thenReturn(90);
        when(config.firstRunCutoff()).thenReturn("2020-01-01T00:00:00Z");
        AccountStore accounts = mock(AccountStore.class);
        Billing billing = mock(Billing.class);
        StripeBilling stripeBilling = mock(StripeBilling.class);
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getAccountId()).thenReturn("acct");
        when(account.getStripeCustomerId()).thenReturn("cus_1");
        when(account.getStatus()).thenReturn(SubscriptionStatus.NOPAYMENTMETHOD);
        when(account.getStatusChangedAt()).thenReturn(Instant.EPOCH);
        when(accounts.searchAccounts(any(), anyBoolean(), any(), any()))
                .thenReturn(new SearchAccountsResponse(ImmutableList.of(account), Optional.empty()));
        when(billing.updateAndGetEntitlementStatus(any(), any(), any(), any())).thenReturn(SubscriptionStatus.NOPAYMENTMETHOD);
        inject(service, "config", config);
        inject(service, "accountStore", accounts);
        inject(service, "billing", billing);
        inject(service, "stripeBilling", stripeBilling);

        when(stripeBilling.hasPaymentMethod("acct")).thenThrow(new RuntimeException("unavailable")).thenReturn(true);
        service.processAll();
        service.processAll();
        verify(stripeBilling, never()).cancelForOverdue(any());
        verify(accounts, never()).updateStatus(any(), any());

        doReturn(false).when(stripeBilling).hasPaymentMethod("acct");
        service.processAll();
        verify(stripeBilling).cancelForOverdue(account);
        verify(accounts).updateStatus("acct", SubscriptionStatus.BLOCKED);
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
