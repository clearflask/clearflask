// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.billing;

import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.AccountStore.SearchAccountsResponse;
import com.smotana.clearflask.store.ServiceSecretStore;
import com.smotana.clearflask.web.ApiException;
import org.junit.Before;
import org.junit.Test;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class StripeOverdueEscalationServiceTest {

    private final StripeOverdueEscalationService service = new StripeOverdueEscalationService();
    private final StripeOverdueEscalationService.Config config = mock(StripeOverdueEscalationService.Config.class);
    private final AccountStore accounts = mock(AccountStore.class);
    private final Billing billing = mock(Billing.class);
    private final StripeBilling stripeBilling = mock(StripeBilling.class);
    private final ServiceSecretStore state = mock(ServiceSecretStore.class);
    private final AccountStore.Account account = mock(AccountStore.Account.class);

    @Before
    public void setup() throws Exception {
        when(config.enabled()).thenReturn(true);
        when(config.cancelEnabled()).thenReturn(true);
        when(config.overdueDays()).thenReturn(90);
        when(config.firstRunCutoff()).thenReturn("2020-01-01T00:00:00Z");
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
        inject(service, "serviceStateStore", state);
    }

    @Test
    public void accountWithPaymentMethodIsNotEscalated() throws Exception {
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

    @Test
    public void failedCancellationIsRetried() throws Exception {
        doThrow(new ApiException(Response.Status.INTERNAL_SERVER_ERROR)).doNothing().when(stripeBilling).cancelForOverdue(account);
        service.processAll();
        verify(accounts, never()).updateStatus(any(), any());
        service.processAll();
        verify(accounts).updateStatus("acct", SubscriptionStatus.BLOCKED);
    }

    @Test
    public void clockSurvivesRestartAndSkipsAccountsLapsedBeforeFirstRun() throws Exception {
        when(config.firstRunCutoff()).thenReturn("");
        Instant firstRun = Instant.now().minus(Duration.ofDays(200));
        when(state.putIfAbsent(eq(StripeOverdueEscalationService.FIRST_RUN_NAME), any())).thenReturn(firstRun.toString());

        service.processAll();
        when(account.getStatusChangedAt()).thenReturn(firstRun.minusSeconds(1));
        service.processAll();
        when(account.getStatusChangedAt()).thenReturn(Instant.now().minus(Duration.ofDays(89)));
        service.processAll();
        verify(stripeBilling, never()).cancelForOverdue(any());

        when(account.getStatusChangedAt()).thenReturn(Instant.now().minus(Duration.ofDays(91)));
        service.processAll();
        verify(stripeBilling).cancelForOverdue(account);
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
