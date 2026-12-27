// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.email;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.store.AccountStore.SearchAccountsResponse;
import com.smotana.clearflask.web.resource.ProjectResource;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import static org.mockito.Mockito.*;

public class ProjectDeletionServiceTest {

    private final ProjectDeletionService service = new ProjectDeletionService();
    private final AccountStore accounts = mock(AccountStore.class);
    private final Billing billing = mock(Billing.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final ProjectResource projects = mock(ProjectResource.class);

    @Before
    public void setup() throws Exception {
        ProjectDeletionService.Config config = mock(ProjectDeletionService.Config.class);
        when(config.enabled()).thenReturn(true);
        when(config.emailReminderEnabled()).thenReturn(true);
        when(config.deletionEnabled()).thenReturn(true);
        when(config.reminderDaysBeforeDeletion()).thenReturn(30);
        inject("config", config);
        inject("accountStore", accounts);
        inject("billing", billing);
        inject("notificationService", notifications);
        inject("projectResource", projects);
    }

    @Test
    public void deletesBlockedAccountAfterReminder() {
        Account account = blockedAccount(100, 31L);
        billingStatus(SubscriptionStatus.BLOCKED);
        service.processAll();
        verify(projects).projectDeleteAdmin(account, "project");
    }

    @Test
    public void deletesAccountWithoutStatusChangeTime() {
        Account account = blockedAccount(null, 31L);
        billingStatus(SubscriptionStatus.BLOCKED);
        service.processAll();
        verify(projects).projectDeleteAdmin(account, "project");
    }

    @Test
    public void keepsProjectsIfAccountIsPaying() {
        blockedAccount(100, 31L);
        billingStatus(SubscriptionStatus.ACTIVE);
        service.processAll();
        verifyNoInteractions(projects, notifications);
    }

    @Test
    public void keepsProjectsIfBillingFails() {
        blockedAccount(100, 31L);
        when(billing.updateAndGetEntitlementStatus(any(), any(), any(), any())).thenThrow(new RuntimeException("test"));
        service.processAll();
        verifyNoInteractions(projects, notifications);
    }

    @Test
    public void remindsAgainIfBlockedAgain() {
        Account account = blockedAccount(1, 35L);
        billingStatus(SubscriptionStatus.BLOCKED);
        service.processAll();
        verifyNoInteractions(projects);
        verify(notifications).onProjectDeletionImminent(account);
        verify(accounts).setProjectDeletionReminderSent("account");
    }

    @Test
    public void doesNotRemindPayingAccount() {
        blockedAccount(100, null);
        billingStatus(SubscriptionStatus.ACTIVE);
        service.processAll();
        verifyNoInteractions(projects, notifications);
        verify(accounts, never()).setProjectDeletionReminderSent(any());
    }

    @Test
    public void failedRunDoesNotEscapeToScheduler() throws Exception {
        when(accounts.searchAccounts(any(), anyBoolean(), any(), any())).thenThrow(new RuntimeException("test"));
        for (Object target : new Object[]{service, new TrialEndingReminderService()}) {
            if (target instanceof TrialEndingReminderService) {
                TrialEndingReminderService.Config config = mock(TrialEndingReminderService.Config.class);
                when(config.enabled()).thenReturn(true);
                inject(target, "config", config);
                inject(target, "accountStore", accounts);
            }
            Method method = target.getClass().getDeclaredMethod("processAllSafely");
            method.setAccessible(true);
            method.invoke(target);
        }
        verify(accounts, times(2)).searchAccounts(any(), anyBoolean(), any(), any());
    }

    private void billingStatus(SubscriptionStatus status) {
        when(billing.updateAndGetEntitlementStatus(any(), any(), any(), any())).thenReturn(status);
    }

    private Account blockedAccount(Integer blockedDaysAgo, Long remindedDaysAgo) {
        Instant now = Instant.now();
        Account account = new Account("account", "a@example.com", SubscriptionStatus.BLOCKED, null, "cloud-monthly2",
                now.minus(365, ChronoUnit.DAYS), "name", null, ImmutableSet.of("project"), ImmutableSet.of(), null,
                ImmutableMap.of(), ImmutableMap.of(), null, ImmutableSet.of(), null,
                remindedDaysAgo == null ? null : now.minus(remindedDaysAgo, ChronoUnit.DAYS), "cus_1",
                blockedDaysAgo == null ? null : now.minus(blockedDaysAgo, ChronoUnit.DAYS), null);
        when(accounts.getAccount("account", false)).thenReturn(Optional.of(account));
        when(accounts.searchAccounts(any(), anyBoolean(), any(), any())).thenAnswer(i ->
                new SearchAccountsResponse(i.<com.smotana.clearflask.api.model.AccountSearchSuperAdmin>getArgument(0)
                        .getFilterStatus().contains(SubscriptionStatus.BLOCKED) ? ImmutableList.of(account) : ImmutableList.of(),
                        Optional.empty()));
        return account;
    }

    private void inject(String name, Object value) throws Exception {
        inject(service, name, value);
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
