// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.GitHub;
import com.smotana.clearflask.api.model.GitLab;
import com.smotana.clearflask.api.model.Jira;
import com.smotana.clearflask.api.model.Slack;
import com.smotana.clearflask.api.model.VersionedConfigAdmin;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.CertStore.KeypairModel.KeypairType;
import com.smotana.clearflask.store.CertStore;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.DraftStore;
import com.smotana.clearflask.store.GitHubStore;
import com.smotana.clearflask.store.GitLabStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.JiraStore;
import com.smotana.clearflask.store.LlmHistoryStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.SlackStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.VoteStore;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InOrder;

import java.time.Duration;
import java.util.Optional;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class ProjectDeletionTest {

    private static final String PROJECT_ID = "project";

    private final ProjectResource resource = new ProjectResource();
    private final AccountStore accountStore = mock(AccountStore.class);
    private final ProjectStore projectStore = mock(ProjectStore.class);
    private final UserStore userStore = mock(UserStore.class);
    private final IdeaStore ideaStore = mock(IdeaStore.class);
    private final CommentStore commentStore = mock(CommentStore.class);
    private final VoteStore voteStore = mock(VoteStore.class);
    private final ContentStore contentStore = mock(ContentStore.class);
    private final Billing billing = mock(Billing.class);
    private final GitHubStore gitHub = mock(GitHubStore.class);
    private final GitLabStore gitLab = mock(GitLabStore.class);
    private final JiraStore jira = mock(JiraStore.class);
    private final SlackStore slack = mock(SlackStore.class);
    private final LlmHistoryStore llm = mock(LlmHistoryStore.class);
    private final CertStore certs = mock(CertStore.class);
    private final ConfigAdmin projectConfig = mock(ConfigAdmin.class);
    private final ProjectResource.Config config = mock(ProjectResource.Config.class);

    @Before
    public void setup() throws Exception {
        inject(resource, "accountStore", accountStore);
        inject(resource, "projectStore", projectStore);
        inject(resource, "userStore", userStore);
        inject(resource, "ideaStore", ideaStore);
        inject(resource, "draftStore", mock(DraftStore.class));
        inject(resource, "commentStore", commentStore);
        inject(resource, "voteStore", voteStore);
        inject(resource, "contentStore", contentStore);
        inject(resource, "billing", billing);

        when(config.integrationRemovalTimeout()).thenReturn(Duration.ofSeconds(10));
        GitHub gitHubConfig = mock(GitHub.class);
        when(gitHubConfig.getInstallationId()).thenReturn(1L);
        when(gitHubConfig.getRepositoryId()).thenReturn(2L);
        GitLab gitLabConfig = mock(GitLab.class);
        when(gitLabConfig.getProjectId()).thenReturn(3L);
        when(projectConfig.getJira()).thenReturn(mock(Jira.class));
        when(projectConfig.getSlack()).thenReturn(mock(Slack.class));
        when(projectConfig.getDomain()).thenReturn("feedback.customer.com");
        ProjectStore.InvitationModel invitation = mock(ProjectStore.InvitationModel.class);
        when(invitation.getInvitationId()).thenReturn("invitation");
        when(projectStore.getInvitations("project")).thenReturn(ImmutableList.of(invitation));
        Application.Config configApp = mock(Application.Config.class);
        when(configApp.domain()).thenReturn("clearflask.com");
        inject(resource, "config", config);
        inject(resource, "configApp", configApp);
        inject(resource, "gitHubStore", gitHub);
        inject(resource, "gitLabStore", gitLab);
        inject(resource, "jiraStore", jira);
        inject(resource, "slackStore", slack);
        inject(resource, "llmHistoryStore", llm);
        inject(resource, "certStore", certs);

        ProjectStore.ProjectModel model = mock(ProjectStore.ProjectModel.class);
        when(model.getAdminsAccountIds()).thenReturn(ImmutableSet.of("teammate"));
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getAccountId()).thenReturn("owner");
        when(project.getModel()).thenReturn(model);
        when(project.getProjectId()).thenReturn("project");
        when(project.getVersionedConfigAdmin()).thenReturn(new VersionedConfigAdmin(projectConfig, "0"));
        when(project.getGitHubIntegration()).thenReturn(Optional.of(gitHubConfig));
        when(project.getGitLabIntegration()).thenReturn(Optional.of(gitLabConfig));
        when(projectStore.getProject(eq(PROJECT_ID), anyBoolean())).thenReturn(Optional.of(project));
        for (String accountId : new String[]{"owner", "teammate"}) {
            AccountStore.Account account = mock(AccountStore.Account.class);
            when(account.getAccountId()).thenReturn(accountId);
            when(accountStore.getAccount(eq(accountId), anyBoolean())).thenReturn(Optional.of(account));
        }
        when(accountStore.removeProject(anyString(), anyString())).thenReturn(
                new AccountStore.AccountAndIndexingFuture(mock(AccountStore.Account.class), Futures.immediateFuture(null)));
    }

    @Test
    public void removesProjectFromOwnerRegardlessOfCaller() {
        resource.projectDeleteAdmin(PROJECT_ID);

        verify(accountStore).removeProject("owner", PROJECT_ID);
        verify(accountStore).removeExternalProject("teammate", PROJECT_ID);
        verify(billing).recordUsage(Billing.UsageType.POST_DELETED, "owner", PROJECT_ID);
    }

    @Test
    public void removesProjectOnlyAfterItsContent() {
        resource.projectDeleteAdmin(PROJECT_ID);

        InOrder order = inOrder(projectStore, userStore, ideaStore, commentStore, voteStore, contentStore, accountStore);
        order.verify(projectStore).markProjectDeleting(PROJECT_ID);
        order.verify(userStore).deleteAllForProject(PROJECT_ID);
        order.verify(ideaStore).deleteAllForProject(PROJECT_ID);
        order.verify(commentStore).deleteAllForProject(PROJECT_ID);
        order.verify(voteStore).deleteAllForProject(PROJECT_ID);
        order.verify(contentStore).deleteAllForProject(PROJECT_ID);
        order.verify(projectStore).deleteProject(PROJECT_ID);
        order.verify(accountStore).removeProject("owner", PROJECT_ID);
    }

    @Test
    public void interruptedDeletionCanBeRepeated() {
        when(commentStore.deleteAllForProject(PROJECT_ID))
                .thenThrow(new IllegalStateException("throttled"))
                .thenReturn(Futures.immediateFuture(null));

        assertThrows(ApiException.class, () -> resource.projectDeleteAdmin(PROJECT_ID));
        verify(projectStore, never()).deleteProject(anyString());
        verify(accountStore, never()).removeProject(anyString(), anyString());

        resource.projectDeleteAdmin(PROJECT_ID);
        verify(projectStore).deleteProject(PROJECT_ID);
        verify(accountStore).removeProject("owner", PROJECT_ID);
    }

    @Test
    public void contentStoreFailureDoesNotAbortDeletion() {
        doThrow(new IllegalStateException("denied")).when(contentStore).deleteAllForProject(PROJECT_ID);

        resource.projectDeleteAdmin(PROJECT_ID);
        verify(projectStore).deleteProject(PROJECT_ID);
    }

    @Test(timeout = 30_000L)
    public void removesIntegrationsBeforeProjectAndLeftoversAfter() {
        resource.projectDeleteAdmin(PROJECT_ID);

        InOrder order = inOrder(gitLab, projectStore, llm);
        order.verify(gitLab).removeIntegrationWebhook("project", "https://gitlab.com", 3L);
        order.verify(llm).deleteForProject("project");
        order.verify(projectStore).deleteProject("project");
        verify(gitHub).removeIntegrationWebhook("project", 1L, 2L);
        verify(jira).removeIntegrationConfig("project");
        verify(slack).removeIntegration("project");
        verify(projectStore).revokeInvitation("project", "invitation");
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

        resource.projectDeleteAdmin(PROJECT_ID);

        verify(projectStore).deleteProject("project");
        verify(certs).deleteCert("feedback.customer.com");
    }

    @Test(timeout = 30_000L)
    public void completesWhenThirdPartyHangs() {
        when(config.integrationRemovalTimeout()).thenReturn(Duration.ofMillis(200));
        doAnswer(i -> {
            Thread.sleep(60_000L);
            return null;
        }).when(jira).removeIntegrationConfig(any());

        resource.projectDeleteAdmin(PROJECT_ID);

        verify(projectStore).deleteProject("project");
    }

    @Test(timeout = 30_000L)
    public void keepsCertificatesStillInUse() {
        when(projectStore.getProjectBySlug("feedback.customer.com", false)).thenReturn(Optional.of(mock(ProjectStore.Project.class)));
        resource.projectDeleteAdmin(PROJECT_ID);
        when(projectConfig.getDomain()).thenReturn("shared.clearflask.com");
        resource.projectDeleteAdmin(PROJECT_ID);
        verifyNoInteractions(certs);
    }
}
