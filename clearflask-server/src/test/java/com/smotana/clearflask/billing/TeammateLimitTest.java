// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.billing;

import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ProjectStore;
import org.junit.Test;

import java.util.Optional;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class TeammateLimitTest {

    @Test
    public void toleratesReferenceToDeletedProject() throws Exception {
        CommonPlanVerifyStore store = mock(CommonPlanVerifyStore.class, CALLS_REAL_METHODS);
        AccountStore accountStore = mock(AccountStore.class);
        ProjectStore projectStore = mock(ProjectStore.class);
        PlanStore planStore = mock(PlanStore.class);
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getProjectIds()).thenReturn(ImmutableSet.of("deleted"));
        when(accountStore.getAccount(eq("owner"), anyBoolean())).thenReturn(Optional.of(account));
        when(projectStore.getProject(anyString(), anyBoolean())).thenReturn(Optional.empty());
        when(projectStore.getInvitations(anyString())).thenReturn(com.google.common.collect.ImmutableList.of());
        when(planStore.getBasePlanId(anyString())).thenAnswer(call -> call.getArgument(0));
        inject(store, "accountStore", accountStore);
        inject(store, "projectStore", projectStore);
        inject(store, "planStore", planStore);

        store.verifyTeammateInviteMeetsPlanRestrictions("pitchground-b-lifetime", "owner", true);
    }
}
