// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.email;

import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.web.Application;
import org.joda.time.LocalDate;
import org.junit.Test;
import org.killbill.billing.catalog.api.PhaseType;
import org.killbill.billing.client.model.gen.EventSubscription;
import org.killbill.billing.client.model.gen.Subscription;
import org.killbill.billing.entitlement.api.SubscriptionEventType;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Method;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Optional;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class TrialEndingReminderServiceTest {

    @Test
    public void emailUsesExactEndIfKnown() throws Exception {
        Instant end = Instant.parse("2026-01-10T02:00:00Z");
        assertEquals(end, sentTrialEnd("America/New_York", Optional.of(end)));
    }

    @Test
    public void emailNamesTheDayTheTrialEnds() throws Exception {
        for (String zone : new String[]{"America/New_York", "UTC", "Asia/Tokyo"}) {
            assertEquals(zone, "2026-01-10", sentTrialEnd(zone, Optional.empty()).atZone(ZoneId.of(zone)).toLocalDate().toString());
        }
    }

    private Instant sentTrialEnd(String zone, Optional<Instant> exactEndOpt) throws Exception {
        TrialEndingReminderService service = new TrialEndingReminderService();
        TrialEndingReminderService.Config config = mock(TrialEndingReminderService.Config.class);
        when(config.sendDaysBeforeEnd()).thenReturn(5);
        Application.Config configApp = mock(Application.Config.class);
        when(configApp.zoneId()).thenReturn(zone);
        AccountStore accounts = mock(AccountStore.class);
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getAccountId()).thenReturn("acct");
        when(account.getStatus()).thenReturn(SubscriptionStatus.ACTIVETRIAL);
        when(accounts.setTrialReminderSent(eq("acct"), any())).thenReturn(account);
        EventSubscription event = new EventSubscription();
        event.setEventType(SubscriptionEventType.PHASE);
        event.setEffectiveDate(LocalDate.parse("2026-01-10"));
        event.setPhase("evergreen");
        Subscription subscription = mock(Subscription.class);
        when(subscription.getPhaseType()).thenReturn(PhaseType.TRIAL);
        when(subscription.getEvents()).thenReturn(ImmutableList.of(event));
        Billing billing = mock(Billing.class);
        when(billing.getSubscription("acct")).thenReturn(subscription);
        when(billing.getTrialEnd("acct")).thenReturn(exactEndOpt);
        NotificationService notifications = mock(NotificationService.class);
        inject(service, "config", config);
        inject(service, "configApp", configApp);
        inject(service, "accountStore", accounts);
        inject(service, "billing", billing);
        inject(service, "notificationService", notifications);

        Method processAccount = TrialEndingReminderService.class.getDeclaredMethod("processAccount", AccountStore.Account.class);
        processAccount.setAccessible(true);
        processAccount.invoke(service, account);

        ArgumentCaptor<Instant> trialEnd = ArgumentCaptor.forClass(Instant.class);
        verify(notifications).onTrialEnding(any(), trialEnd.capture());
        return trialEnd.getValue();
    }
}
