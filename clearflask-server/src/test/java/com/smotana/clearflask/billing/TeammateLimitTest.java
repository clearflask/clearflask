// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.billing;

import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.web.ApiException;
import org.junit.Test;

import java.util.Optional;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class TeammateLimitTest {

    @Test
    public void starterPlanIsLimitedToOwner() throws Exception {
        AccountStore accountStore = mock(AccountStore.class);
        PlanStore planStore = mock(PlanStore.class);
        when(accountStore.getAccount(eq("owner"), anyBoolean())).thenReturn(Optional.of(mock(AccountStore.Account.class)));
        when(planStore.getBasePlanId(anyString())).thenAnswer(call -> call.getArgument(0));
        CommonPlanVerifyStore store = new CommonPlanVerifyStore();
        inject(store, "accountStore", accountStore);
        inject(store, "planStore", planStore);

        assertThrows(RequiresUpgradeException.class, () ->
                store.verifyTeammateInviteMeetsPlanRestrictions("cloud-starter-monthly", "owner", true));
        store.verifyTeammateInviteMeetsPlanRestrictions("cloud-monthly2", "owner", true);
    }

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

    @Test
    public void joiningIsLimitedByCurrentTeammatesOnly() throws Exception {
        CommonPlanVerifyStore store = mock(CommonPlanVerifyStore.class, CALLS_REAL_METHODS);
        AccountStore accountStore = mock(AccountStore.class);
        ProjectStore projectStore = mock(ProjectStore.class);
        PlanStore planStore = mock(PlanStore.class);
        AccountStore.Account account = mock(AccountStore.Account.class);
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        ProjectStore.ProjectModel model = mock(ProjectStore.ProjectModel.class);
        when(project.getModel()).thenReturn(model);
        when(account.getProjectIds()).thenReturn(ImmutableSet.of("project"));
        when(accountStore.getAccount(eq("owner"), anyBoolean())).thenReturn(Optional.of(account));
        when(projectStore.getProject(anyString(), anyBoolean())).thenReturn(Optional.of(project));
        when(planStore.getBasePlanId(anyString())).thenAnswer(call -> call.getArgument(0));
        inject(store, "accountStore", accountStore);
        inject(store, "projectStore", projectStore);
        inject(store, "planStore", planStore);

        when(model.getAdminsAccountIds()).thenReturn(ImmutableSet.of());
        long limit = store.verifyTeammateJoinMeetsPlanRestrictions("pitchground-b-lifetime", "owner", "new").orElseThrow();
        ImmutableSet<String> full = java.util.stream.LongStream.range(1, limit).mapToObj(i -> "admin" + i).collect(ImmutableSet.toImmutableSet());
        when(model.getAdminsAccountIds()).thenReturn(full);
        org.junit.Assert.assertThrows(ApiException.class, () -> store.verifyTeammateJoinMeetsPlanRestrictions("pitchground-b-lifetime", "owner", "new"));
        // Already on another project of the same owner
        store.verifyTeammateJoinMeetsPlanRestrictions("pitchground-b-lifetime", "owner", "admin1");
        verify(projectStore, never()).getInvitations(anyString());
    }
}
