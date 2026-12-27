// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.billing.PlanStore;
import com.smotana.clearflask.billing.SelfHostPlanStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.SlackStore;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import com.smotana.clearflask.web.security.Role;
import org.junit.Test;

import javax.annotation.security.RolesAllowed;
import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Optional;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** What an invited teammate needs, whose own account may have no plan of its own. */
public class AccountIntegrationAccessTest {

    @Test
    public void connectingDoesNotDependOnOwnPlan() {
        for (String name : ImmutableSet.of("gitHubGetReposAdmin", "jiraGetProjectsAdmin", "jiraGetIssueTypesAdmin",
                "jiraGetStatusesAdmin", "gitLabGetProjectsAdmin", "slackGetWorkspaceInfoAdmin")) {
            Method method = Arrays.stream(AccountResource.class.getDeclaredMethods())
                    .filter(m -> m.getName().equals(name) && m.isAnnotationPresent(RolesAllowed.class))
                    .findAny().orElseThrow();
            assertArrayEquals(name, new String[]{Role.ADMINISTRATOR}, method.getAnnotation(RolesAllowed.class).value());
        }
    }

    @Test
    public void slackIsConnectedByAnyProjectAdmin() throws Exception {
        AccountResource resource = new AccountResource();
        ExtendedPrincipal principal = mock(ExtendedPrincipal.class);
        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.of("teammate"));
        ExtendedSecurityContext context = mock(ExtendedSecurityContext.class);
        when(context.getUserPrincipal()).thenReturn(principal);
        resource.securityContext = context;
        ProjectStore projectStore = mock(ProjectStore.class);
        ProjectStore.Project shared = mock(ProjectStore.Project.class);
        when(shared.isAdmin("teammate")).thenReturn(true);
        when(projectStore.getProject("shared", false)).thenReturn(Optional.of(shared));
        when(projectStore.getProject("other", false)).thenReturn(Optional.of(mock(ProjectStore.Project.class)));
        when(projectStore.getProject("missing", false)).thenReturn(Optional.empty());
        SlackStore slackStore = mock(SlackStore.class);
        SlackStore.SlackWorkspaceInfo info = SlackStore.SlackWorkspaceInfo.builder()
                .teamId("team").teamName("name").botUserId("bot").channels(ImmutableList.of()).build();
        when(slackStore.getWorkspaceInfoForUser("teammate", "shared", "code")).thenReturn(info);
        inject(resource, "projectStore", projectStore);
        inject(resource, "slackStore", slackStore);

        assertEquals("team", resource.slackGetWorkspaceInfoAdmin("shared", "code").getTeamId());
        for (String projectId : ImmutableSet.of("other", "missing")) {
            ApiException ex = assertThrows(ApiException.class, () -> resource.slackGetWorkspaceInfoAdmin(projectId, "code"));
            assertEquals(Response.Status.FORBIDDEN, ex.getStatus());
        }
        verify(slackStore, times(1)).getWorkspaceInfoForUser(any(), any(), any());
    }

    @Test
    public void teammatePlanIsKnownToSelfHostButNotOffered() {
        SelfHostPlanStore plans = new SelfHostPlanStore();
        assertEquals("Teammate", plans.getPlan(PlanStore.TEAMMATE_PLAN_ID, Optional.empty()).orElseThrow().getTitle());
        assertTrue(plans.getAllPlans().getPlans().stream()
                .noneMatch(plan -> PlanStore.TEAMMATE_PLAN_ID.equals(plan.getBasePlanId())));
        assertEquals(2, plans.getAccountChangePlanOptions("account").size());
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
