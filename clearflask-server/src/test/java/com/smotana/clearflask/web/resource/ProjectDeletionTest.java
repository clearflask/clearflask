// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.GitHub;
import com.smotana.clearflask.api.model.GitLab;
import com.smotana.clearflask.api.model.Jira;
import com.smotana.clearflask.api.model.Slack;
import com.smotana.clearflask.api.model.VersionedConfigAdmin;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.store.*;
import com.smotana.clearflask.store.CertStore.KeypairModel.KeypairType;
import com.smotana.clearflask.web.Application;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Answers;
import org.mockito.InOrder;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

public class ProjectDeletionTest {

    private final ProjectResource resource = new ProjectResource();
    private final ProjectResource.Config config = mock(ProjectResource.Config.class);
    private final ProjectStore projects = mock(ProjectStore.class);
    private final GitHubStore gitHub = mock(GitHubStore.class);
    private final GitLabStore gitLab = mock(GitLabStore.class);
    private final JiraStore jira = mock(JiraStore.class);
    private final SlackStore slack = mock(SlackStore.class);
    private final LlmHistoryStore llm = mock(LlmHistoryStore.class);
    private final CertStore certs = mock(CertStore.class);
    private final AccountStore.Account account = mock(AccountStore.Account.class);
    private final ConfigAdmin projectConfig = mock(ConfigAdmin.class);

    @Before
    public void setup() throws Exception {
        when(config.integrationRemovalTimeout()).thenReturn(Duration.ofSeconds(10));
        when(account.getAccountId()).thenReturn("account");
        GitHub gitHubConfig = mock(GitHub.class);
        when(gitHubConfig.getInstallationId()).thenReturn(1L);
        when(gitHubConfig.getRepositoryId()).thenReturn(2L);
        GitLab gitLabConfig = mock(GitLab.class);
        when(gitLabConfig.getProjectId()).thenReturn(3L);
        when(projectConfig.getJira()).thenReturn(mock(Jira.class));
        when(projectConfig.getSlack()).thenReturn(mock(Slack.class));
        when(projectConfig.getDomain()).thenReturn("feedback.customer.com");
        ProjectStore.ProjectModel projectModel = mock(ProjectStore.ProjectModel.class);
        when(projectModel.getAdminsAccountIds()).thenReturn(ImmutableSet.of());
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getProjectId()).thenReturn("project");
        when(project.getModel()).thenReturn(projectModel);
        when(project.getVersionedConfigAdmin()).thenReturn(new VersionedConfigAdmin(projectConfig, "0"));
        when(project.getGitHubIntegration()).thenReturn(Optional.of(gitHubConfig));
        when(project.getGitLabIntegration()).thenReturn(Optional.of(gitLabConfig));
        when(projects.getProject("project", false)).thenReturn(Optional.of(project));
        ProjectStore.InvitationModel invitation = mock(ProjectStore.InvitationModel.class);
        when(invitation.getInvitationId()).thenReturn("invitation");
        when(projects.getInvitations("project")).thenReturn(ImmutableList.of(invitation));
        Application.Config configApp = mock(Application.Config.class);
        when(configApp.domain()).thenReturn("clearflask.com");

        inject("config", config);
        inject("configApp", configApp);
        inject("projectStore", projects);
        inject("gitHubStore", gitHub);
        inject("gitLabStore", gitLab);
        inject("jiraStore", jira);
        inject("slackStore", slack);
        inject("llmHistoryStore", llm);
        inject("certStore", certs);
        inject("accountStore", mock(AccountStore.class, Answers.RETURNS_DEEP_STUBS));
        inject("userStore", mock(UserStore.class));
        inject("ideaStore", mock(IdeaStore.class));
        inject("draftStore", mock(DraftStore.class));
        inject("commentStore", mock(CommentStore.class));
        inject("voteStore", mock(VoteStore.class));
        inject("billing", mock(Billing.class));
    }

    @Test(timeout = 30_000L)
    public void removesIntegrationsBeforeProjectAndLeftoversAfter() {
        resource.projectDeleteAdmin(account, "project");

        InOrder order = inOrder(gitLab, projects, llm);
        order.verify(gitLab).removeIntegrationWebhook("project", "https://gitlab.com", 3L);
        order.verify(projects).deleteProject("project");
        order.verify(llm).deleteForProject("project");
        verify(gitHub).removeIntegrationWebhook("project", 1L, 2L);
        verify(jira).removeIntegrationConfig("project");
        verify(slack).removeIntegration("project");
        verify(projects).revokeInvitation("project", "invitation");
        verify(certs).deleteCert("feedback.customer.com");
        verify(certs).deleteKeypair(KeypairType.CERT, "feedback.customer.com");
        verify(certs).deleteKeypair(KeypairType.ACCOUNT, "feedback.customer.com");
    }

    @Test(timeout = 30_000L)
    public void completesWhenCleanupFails() {
        doThrow(new RuntimeException("expected")).when(gitHub).removeIntegrationWebhook(any(), anyLong(), anyLong());
        doThrow(new RuntimeException("expected")).when(gitLab).removeIntegrationWebhook(any(), any(), anyLong());
        doThrow(new RuntimeException("expected")).when(jira).removeIntegrationConfig(any());
        doThrow(new RuntimeException("expected")).when(slack).removeIntegration(any());
        doThrow(new RuntimeException("expected")).when(llm).deleteForProject(any());

        resource.projectDeleteAdmin(account, "project");

        verify(projects).deleteProject("project");
        verify(certs).deleteCert("feedback.customer.com");
    }

    @Test(timeout = 30_000L)
    public void completesWhenThirdPartyHangs() {
        when(config.integrationRemovalTimeout()).thenReturn(Duration.ofMillis(200));
        doAnswer(i -> {
            Thread.sleep(60_000L);
            return null;
        }).when(jira).removeIntegrationConfig(any());

        resource.projectDeleteAdmin(account, "project");

        verify(projects).deleteProject("project");
    }

    @Test(timeout = 30_000L)
    public void keepsCertificatesStillInUse() {
        when(projects.getProjectBySlug("feedback.customer.com", false)).thenReturn(Optional.of(mock(ProjectStore.Project.class)));
        resource.projectDeleteAdmin(account, "project");
        when(projectConfig.getDomain()).thenReturn("shared.clearflask.com");
        resource.projectDeleteAdmin(account, "project");
        verifyNoInteractions(certs);
    }

    private void inject(String name, Object value) throws Exception {
        Field field = ProjectResource.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
