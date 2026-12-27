// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.ProjectOwnerPlan;
import com.smotana.clearflask.api.model.Slack;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.api.model.VersionedConfigAdmin;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.billing.PlanConstants;
import com.smotana.clearflask.billing.PlanStore;
import com.smotana.clearflask.billing.PlanVerifyStore;
import com.smotana.clearflask.billing.RequiresUpgradeException;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.GitHubStore;
import com.smotana.clearflask.store.GitLabStore;
import com.smotana.clearflask.store.JiraStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.SlackStore;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import com.smotana.clearflask.web.security.Sanitizer;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InOrder;

import javax.inject.Inject;
import javax.ws.rs.ForbiddenException;
import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class LapsedLicenseConfigTest {

    private static final VersionedConfigAdmin EMPTY = ModelUtil.createEmptyConfig("project");
    private static final ConfigAdmin CONFIG = EMPTY.getConfig();
    private static final String PROJECT_ID = CONFIG.getProjectId();

    private final ProjectResource resource = new ProjectResource();
    private final ProjectStore projects = mock(ProjectStore.class);
    private final PlanVerifyStore planVerify = mock(PlanVerifyStore.class);
    private final AccountStore.Account owner = mock(AccountStore.Account.class);

    @Before
    public void setup() throws Exception {
        injectMocks(resource);
        ExtendedPrincipal principal = mock(ExtendedPrincipal.class);
        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.of("owner"));
        when(principal.getAuthenticatedSuperAccountIdOpt()).thenReturn(Optional.empty());
        ExtendedSecurityContext context = mock(ExtendedSecurityContext.class);
        when(context.getUserPrincipal()).thenReturn(principal);
        resource.securityContext = context;
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getAccountId()).thenReturn("owner");
        when(project.getVersionedConfigAdmin()).thenReturn(EMPTY);
        when(projects.getProject(eq(PROJECT_ID), anyBoolean())).thenReturn(Optional.of(project));
        when(projects.genConfigVersion()).thenReturn("version");
        resource.sanitizer = mock(Sanitizer.class);
        AccountStore accounts = mock(AccountStore.class);
        when(accounts.getAccount(eq("owner"), anyBoolean())).thenReturn(Optional.of(owner));
        when(owner.getPlanid()).thenReturn("selfhost-licensed");
        when(owner.getAccountId()).thenReturn("owner");
        inject("projectStore", projects);
        inject("accountStore", accounts);
        inject("planVerifyStore", planVerify);
    }

    @Test
    public void licensedFeaturesCanBeTurnedOffWithoutLicense() throws Exception {
        inject("env", Environment.PRODUCTION_SELF_HOST);
        for (SubscriptionStatus status : new SubscriptionStatus[]{SubscriptionStatus.BLOCKED, SubscriptionStatus.CANCELLED}) {
            when(owner.getStatus()).thenReturn(status);
            resource.configSetAdmin(PROJECT_ID, CONFIG, null);
        }
        verify(planVerify, times(2)).verifyConfigMeetsPlanRestrictions("self-host", "owner", CONFIG);
        verify(projects, times(2)).updateConfig(any(), any(), any(), anyBoolean(), any());

        doThrow(new RequiresUpgradeException("test")).when(planVerify).verifyConfigMeetsPlanRestrictions("self-host", "owner", CONFIG);
        assertThrows(RequiresUpgradeException.class, () -> resource.configSetAdmin(PROJECT_ID, CONFIG, null));
        verify(projects, times(2)).updateConfig(any(), any(), any(), anyBoolean(), any());
    }

    @Test
    public void activeSelfHostKeepsFeaturesInUse() throws Exception {
        inject("env", Environment.PRODUCTION_SELF_HOST);
        when(owner.getStatus()).thenReturn(SubscriptionStatus.ACTIVE);
        when(owner.getPlanid()).thenReturn("self-host");
        resource.configSetAdmin(PROJECT_ID, CONFIG, null);
        verify(planVerify).verifyConfigUpdateMeetsPlanRestrictions("self-host", "owner", EMPTY.getConfig(), CONFIG);
        verify(planVerify, never()).verifyConfigMeetsPlanRestrictions(any(), any(), any());
    }

    @Test
    public void inactiveCloudOwnerIsRefused() throws Exception {
        inject("env", Environment.PRODUCTION_AWS);
        when(owner.getStatus()).thenReturn(SubscriptionStatus.BLOCKED);
        assertThrows(ForbiddenException.class, () -> resource.configSetAdmin(PROJECT_ID, CONFIG, null));
        verify(projects, never()).updateConfig(any(), any(), any(), anyBoolean(), any());

        when(owner.getStatus()).thenReturn(SubscriptionStatus.ACTIVE);
        resource.configSetAdmin(PROJECT_ID, CONFIG, null);
        verify(planVerify).verifyConfigMeetsPlanRestrictions("selfhost-licensed", "owner", CONFIG);
        verify(projects).updateConfig(any(), any(), any(), anyBoolean(), any());
    }

    @Test
    public void teammateIsToldPlanOfOwner() throws Exception {
        PlanStore plans = mock(PlanStore.class);
        when(plans.getBasePlanId(any())).thenAnswer(invocation -> invocation.getArgument(0));
        inject("planStore", plans);
        ProjectStore.Project project = projects.getProject(PROJECT_ID, true).get();
        AccountStore.Account teammate = mock(AccountStore.Account.class);
        when(teammate.getAccountId()).thenReturn("teammate");
        when(owner.getAccountId()).thenReturn("owner");
        when(owner.getStatus()).thenReturn(SubscriptionStatus.ACTIVE);
        when(owner.getAddons()).thenReturn(ImmutableMap.of(PlanConstants.ADDON_WHITELABEL, "true", "other", "private"));

        inject("env", Environment.PRODUCTION_AWS);
        assertEquals(new ProjectOwnerPlan("selfhost-licensed", SubscriptionStatus.ACTIVE, ImmutableMap.of(PlanConstants.ADDON_WHITELABEL, "true")),
                resource.getOwnerPlan(teammate, project));
        assertNull(resource.getOwnerPlan(owner, project));

        inject("env", Environment.PRODUCTION_SELF_HOST);
        when(owner.getStatus()).thenReturn(SubscriptionStatus.BLOCKED);
        assertEquals("self-host", resource.getOwnerPlan(teammate, project).getBasePlanId());
    }

    @Test
    public void previousLinkIsRemovedOnceSaved() throws Exception {
        inject("env", Environment.PRODUCTION_AWS);
        when(owner.getStatus()).thenReturn(SubscriptionStatus.ACTIVE);
        GitHubStore gitHub = mock(GitHubStore.class);
        GitLabStore gitLab = mock(GitLabStore.class);
        inject("gitHubStore", gitHub);
        inject("gitLabStore", gitLab);
        resource.configSetAdmin(PROJECT_ID, CONFIG, null);
        InOrder inOrder = inOrder(projects, gitHub, gitLab);
        inOrder.verify(projects).updateConfig(any(), any(), any(), anyBoolean(), any());
        inOrder.verify(gitHub).removePreviousGitHubIntegration(Optional.of(CONFIG), CONFIG);
        inOrder.verify(gitLab).removePreviousGitLabIntegration(Optional.of(CONFIG), CONFIG);
    }

    @Test
    public void refusedSaveChangesNothingElsewhere() throws Exception {
        inject("env", Environment.PRODUCTION_AWS);
        when(owner.getStatus()).thenReturn(SubscriptionStatus.ACTIVE);
        GitHubStore gitHub = mock(GitHubStore.class);
        GitLabStore gitLab = mock(GitLabStore.class);
        JiraStore jira = mock(JiraStore.class);
        Billing billing = mock(Billing.class);
        inject("gitHubStore", gitHub);
        inject("gitLabStore", gitLab);
        inject("jiraStore", jira);
        inject("billing", billing);
        doThrow(new RequiresUpgradeException("test")).when(planVerify).verifyConfigMeetsPlanRestrictions(any(), any(), any());
        doThrow(new ApiException(Response.Status.CONFLICT)).when(projects).validateConfigUpdate(PROJECT_ID, Optional.of("last"), CONFIG, false, Optional.of("owner"));
        assertThrows(ApiException.class, () -> resource.configSetAdmin(PROJECT_ID, CONFIG, "last"));
        verifyNoInteractions(gitHub, gitLab, jira, billing);
        verify(projects, never()).updateConfig(any(), any(), any(), anyBoolean(), any());
    }

    @Test
    public void limitsOfOwnerApplyWhenTeammateSaves() throws Exception {
        inject("env", Environment.PRODUCTION_AWS);
        when(owner.getStatus()).thenReturn(SubscriptionStatus.ACTIVE);
        when(owner.getAccountId()).thenReturn("owner");
        ExtendedPrincipal principal = (ExtendedPrincipal) resource.securityContext.getUserPrincipal();
        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.of("teammate"));
        resource.configSetAdmin(PROJECT_ID, CONFIG, null);
        verify(planVerify).verifyConfigMeetsPlanRestrictions("selfhost-licensed", "owner", CONFIG);
    }

    @Test
    public void slackTokenIsKeptButNotShown() throws Exception {
        inject("env", Environment.PRODUCTION_AWS);
        when(owner.getStatus()).thenReturn(SubscriptionStatus.ACTIVE);
        ConfigAdmin stored = CONFIG.toBuilder().slack(Slack.builder()
                .teamId("team").teamName("Team").accessToken("secret").botUserId("bot").channelLinks(ImmutableList.of()).build()).build();
        ProjectStore.Project project = projects.getProject(PROJECT_ID, false).get();
        when(project.getVersionedConfigAdmin()).thenReturn(new VersionedConfigAdmin(stored, "last"));

        ConfigAdmin shown = resource.configGetAdmin(PROJECT_ID).getConfig();
        assertNull(shown.getSlack().getAccessToken());
        assertEquals("team", shown.getSlack().getTeamId());

        assertEquals("secret", saved(shown).getSlack().getAccessToken());
        assertNull(saved(shown.toBuilder().slack(shown.getSlack().toBuilder().teamId("other").accessToken("submitted").build()).build())
                .getSlack().getAccessToken());
        SlackStore slackStore = mock(SlackStore.class);
        when(slackStore.isAuthorizedForTeam(project, "team")).thenReturn(true);
        inject("slackStore", slackStore);
        assertNull(saved(shown).getSlack().getAccessToken());
    }

    private ConfigAdmin saved(ConfigAdmin config) {
        clearInvocations(projects);
        assertNull(resource.configSetAdmin(PROJECT_ID, config, null).getConfig().getSlack().getAccessToken());
        org.mockito.ArgumentCaptor<VersionedConfigAdmin> captor = org.mockito.ArgumentCaptor.forClass(VersionedConfigAdmin.class);
        verify(projects).updateConfig(any(), any(), captor.capture(), anyBoolean(), any());
        return captor.getValue().getConfig();
    }

    private static void injectMocks(Object target) throws Exception {
        for (Field field : target.getClass().getDeclaredFields()) {
            if (field.isAnnotationPresent(Inject.class) && !Modifier.isFinal(field.getType().getModifiers())) {
                field.setAccessible(true);
                field.set(target, mock(field.getType()));
            }
        }
    }

    private void inject(String name, Object value) throws Exception {
        Field field = resource.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
