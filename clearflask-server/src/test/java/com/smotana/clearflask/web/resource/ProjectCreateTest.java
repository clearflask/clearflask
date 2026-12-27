// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.util.concurrent.Futures;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.VersionedConfigAdmin;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.billing.PlanVerifyStore;
import com.smotana.clearflask.billing.RequiresUpgradeException;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.JiraStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import com.smotana.clearflask.web.security.Sanitizer;
import org.junit.Before;
import org.junit.Test;

import javax.inject.Inject;
import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.Optional;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class ProjectCreateTest {

    private static final ConfigAdmin CONFIG = ModelUtil.createEmptyConfig("project").getConfig();

    private final ProjectResource resource = new ProjectResource();
    private final ProjectStore projects = mock(ProjectStore.class);
    private final AccountStore accounts = mock(AccountStore.class);
    private final UserStore users = mock(UserStore.class);
    private final IdeaStore ideas = mock(IdeaStore.class);
    private final CommentStore comments = mock(CommentStore.class);
    private final PlanVerifyStore planVerify = mock(PlanVerifyStore.class);
    private final Billing billing = mock(Billing.class);

    @Before
    public void setup() throws Exception {
        for (Field field : ProjectResource.class.getDeclaredFields()) {
            if (field.isAnnotationPresent(Inject.class) && !Modifier.isFinal(field.getType().getModifiers())) {
                field.setAccessible(true);
                field.set(resource, mock(field.getType()));
            }
        }
        ExtendedPrincipal principal = mock(ExtendedPrincipal.class);
        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.of("owner"));
        when(principal.getAuthenticatedSuperAccountIdOpt()).thenReturn(Optional.empty());
        ExtendedSecurityContext context = mock(ExtendedSecurityContext.class);
        when(context.getUserPrincipal()).thenReturn(principal);
        resource.securityContext = context;
        resource.sanitizer = mock(Sanitizer.class);
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getAccountId()).thenReturn("owner");
        when(account.getPlanid()).thenReturn("plan");
        when(accounts.getAccount(eq("owner"), anyBoolean())).thenReturn(Optional.of(account));
        when(projects.genProjectId(anyString())).thenReturn("project");
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getProjectId()).thenReturn("project");
        when(project.getAccountId()).thenReturn("owner");
        when(project.getVersionedConfigAdmin()).thenReturn(new VersionedConfigAdmin(CONFIG, "new"));
        when(projects.createProject(any(), any(), any())).thenReturn(project);
        when(comments.createIndex("project")).thenReturn(Futures.immediateFuture(null));
        when(ideas.createIndex("project")).thenReturn(Futures.immediateFuture(null));
        when(users.createIndex("project")).thenReturn(Futures.immediateFuture(null));
        // Enough to tell that creation went through
        when(users.accountCreateOrGet(any(), any())).thenThrow(new IllegalStateException("created"));
        when(planVerify.getProjectLimit("plan", "owner")).thenReturn(Optional.of(1L));
        ProjectResource.Config config = mock(ProjectResource.Config.class);
        when(config.integrationRemovalTimeout()).thenReturn(Duration.ofSeconds(10));
        inject(resource, "config", config);
        inject(resource, "projectStore", projects);
        inject(resource, "accountStore", accounts);
        inject(resource, "userStore", users);
        inject(resource, "ideaStore", ideas);
        inject(resource, "commentStore", comments);
        inject(resource, "planVerifyStore", planVerify);
        inject(resource, "billing", billing);
    }

    @Test(timeout = 30_000L)
    public void indexCreationIsRetried() {
        when(ideas.createIndex("project"))
                .thenReturn(Futures.immediateFailedFuture(new IllegalStateException("busy")))
                .thenReturn(Futures.immediateFuture(null));
        assertCreated();
        verify(ideas, times(2)).createIndex("project");
        verify(accounts).addProject("owner", "project", Optional.of(1L));
        verify(projects, never()).deleteProject(any());
    }

    @Test(timeout = 30_000L)
    public void nothingIsLeftBehindOverTheLimit() {
        when(accounts.addProject("owner", "project", Optional.of(1L))).thenThrow(new RequiresUpgradeException("limit"));
        assertThrows(RequiresUpgradeException.class, () -> resource.projectCreateAdmin(CONFIG));
        verify(projects).deleteProject("project");
        verify(ideas).deleteAllForProject("project");
        verify(users, never()).accountCreateOrGet(any(), any());
    }

    @Test(timeout = 30_000L)
    public void linkedJiraRequiresAccess() throws Exception {
        JiraStore jira = mock(JiraStore.class);
        inject(resource, "jiraStore", jira);
        doThrow(new ApiException(Response.Status.BAD_REQUEST)).when(jira).setupConfigJiraIntegration("owner", Optional.empty(), CONFIG);
        assertThrows(ApiException.class, () -> resource.projectCreateAdmin(CONFIG));
        verify(jira).setupConfigJiraIntegration("owner", Optional.empty(), CONFIG);
        verify(accounts, never()).addProject(any(), any(), any());
        verify(projects).deleteProject("project");
    }

    @Test(timeout = 30_000L)
    public void upgradedPlanIsNotHeldToTheFormerLimit() {
        doThrow(new RequiresUpgradeException("limit")).when(planVerify).verifyActionMeetsPlanRestrictions(any(), any(), any());
        when(billing.tryAutoUpgradePlan(any(), any())).thenReturn(true);
        assertCreated();
        verify(accounts).addProject("owner", "project", Optional.empty());
    }

    private void assertCreated() {
        assertEquals("created", assertThrows(IllegalStateException.class, () -> resource.projectCreateAdmin(CONFIG)).getMessage());
    }
}
