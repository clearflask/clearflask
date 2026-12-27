// SPDX-FileCopyrightText: 2026 Matus Faro
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.smotana.clearflask.core.push.LinkedToolNotifier;
import com.smotana.clearflask.store.GitHubStore;
import com.smotana.clearflask.store.GitLabStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.github.GitHubClientProvider;
import com.smotana.clearflask.util.WebhookTokenUtil;
import org.junit.Before;
import org.junit.Test;
import org.kohsuke.github.GitHub;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.BadRequestException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Authenticated webhook events must also be about the very repository or project that is linked. */
public class GitWebhookResourceTest {

    private static final String SECRET = "secret";

    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final ProjectStore projectStore = mock(ProjectStore.class);
    private final Project project = mock(Project.class);
    private final GitHubStore gitHubStore = mock(GitHubStore.class);
    private final GitLabStore gitLabStore = mock(GitLabStore.class);
    private final LinkedToolNotifier notifier = mock(LinkedToolNotifier.class);

    @Before
    public void setup() {
        when(projectStore.getProject(eq("project"), anyBoolean())).thenReturn(Optional.of(project));
        com.smotana.clearflask.api.model.GitHub gitHub = mock(com.smotana.clearflask.api.model.GitHub.class);
        when(gitHub.getInstallationId()).thenReturn(10L);
        when(gitHub.getRepositoryId()).thenReturn(1L);
        when(project.getGitHubIntegration()).thenReturn(Optional.of(gitHub));
        com.smotana.clearflask.api.model.GitLab gitLab = mock(com.smotana.clearflask.api.model.GitLab.class);
        when(gitLab.getProjectId()).thenReturn(1L);
        when(project.getGitLabIntegration()).thenReturn(Optional.of(gitLab));
    }

    @Test
    public void gitHubEventOfAnotherRepositoryIsRejected() {
        for (String event : new String[]{"issues", "issue_comment", "release"}) {
            assertThrows(event, BadRequestException.class, () -> gitHub(event, "{\"repository\":{\"id\":2},\"issue\":{},\"comment\":{},\"release\":{}}"));
            assertThrows(event, BadRequestException.class, () -> gitHub(event, "{\"issue\":{},\"comment\":{},\"release\":{}}"));
        }
        verifyNoInteractions(gitHubStore);
    }

    @Test
    public void gitHubEventOfLinkedRepositoryIsProcessed() throws Exception {
        for (String event : new String[]{"issues", "issue_comment", "release", "ping"}) {
            gitHub(event, "{\"repository\":{\"id\":1},\"issue\":{},\"comment\":{},\"release\":{}}");
        }
        verify(gitHubStore).ghIssueEvent(eq(project), any());
        verify(gitHubStore).ghIssueCommentEvent(eq(project), any(), any());
        verify(gitHubStore).ghReleaseEvent(eq(project), any(), any());
    }

    @Test
    public void onlyIssueStateAndCommentsNotify() throws Exception {
        String token = GitLabResource.webhookToken(SECRET, "project", 1L);
        gitHub("issues", "{\"action\":\"edited\",\"repository\":{\"id\":1},\"issue\":{}}");
        gitLab("Issue Hook", token, "{\"project\":{\"id\":1},\"object_attributes\":{\"action\":\"update\"}}");
        verifyNoInteractions(notifier);

        gitHub("issues", "{\"action\":\"closed\",\"repository\":{\"id\":1},\"issue\":{}}");
        gitLab("Issue Hook", token, "{\"user\":{\"id\":9,\"state\":\"active\"},\"project\":{\"id\":1},\"object_attributes\":{\"action\":\"close\"}}");
        verify(notifier, times(2)).onStatusEvent(eq(project), any());
        gitHub("issue_comment", "{\"repository\":{\"id\":1},\"issue\":{},\"comment\":{}}");
        gitLab("Note Hook", token, "{\"project\":{\"id\":1}}");
        verify(notifier, times(2)).onCommentEvent(eq(project), any(), eq(true));
    }

    @Test
    public void gitHubEventBeforeIntegrationIsSavedKeepsWebhook() throws Exception {
        when(projectStore.getProject("project", true)).thenReturn(Optional.of(mock(Project.class)));
        gitHub("issues", "{\"action\":\"opened\",\"repository\":{\"id\":1},\"issue\":{}}");
        verify(gitHubStore).ghIssueEvent(eq(project), any());

        when(projectStore.getProject("project", false)).thenReturn(Optional.of(mock(Project.class)));
        gitHub("ping", "{\"repository\":{\"id\":1}}");
        verify(gitHubStore, never()).removeIntegrationWebhook(any(), anyLong(), anyLong());
    }

    @Test
    public void gitLabEventOfAnotherProjectIsRejected() {
        String token = GitLabResource.webhookToken(SECRET, "project", 1L);
        for (String event : new String[]{"Issue Hook", "Note Hook", "Release Hook"}) {
            assertThrows(event, BadRequestException.class, () -> gitLab(event, token, "{\"project\":{\"id\":2}}"));
            assertThrows(event, BadRequestException.class, () -> gitLab(event, token, "{}"));
        }
        verifyNoInteractions(gitLabStore);
    }

    @Test
    public void gitLabEventOfLinkedProjectIsProcessed() throws Exception {
        String token = GitLabResource.webhookToken(SECRET, "project", 1L);
        for (String event : new String[]{"Issue Hook", "Note Hook", "Release Hook"}) {
            gitLab(event, token, "{\"project\":{\"id\":1}}");
        }
        verify(gitLabStore).glIssueEvent(eq(project), any());
        verify(gitLabStore).glNoteEvent(eq(project), any());
        verify(gitLabStore).glReleaseEvent(eq(project), any());
    }

    @Test
    public void gitLabTokenIsOnlyValidForItsOwnLinkAndSecret() {
        for (String token : new String[]{SECRET, GitLabResource.webhookToken(SECRET, "project", 2L),
                GitLabResource.webhookToken(SECRET, "other", 1L), GitLabResource.webhookToken("previous", "project", 1L)}) {
            assertThrows(BadRequestException.class, () -> gitLab("Issue Hook", token, "{\"project\":{\"id\":1}}"));
        }
        verifyNoInteractions(gitLabStore);
    }

    private void gitHub(String event, String payload) throws Exception {
        GitHubResource resource = new GitHubResource();
        GitHubResource.Config config = mock(GitHubResource.Config.class);
        when(config.webhookSecret()).thenReturn(SECRET);
        GitHubClientProvider clientProvider = mock(GitHubClientProvider.class);
        when(clientProvider.getInstallationClient(10L)).thenReturn(new GitHubClientProvider.GitHubInstallation(GitHub.offline(), () -> true));
        inject(resource, "config", config);
        inject(resource, "request", request);
        inject(resource, "projectStore", projectStore);
        inject(resource, "gitHubStore", gitHubStore);
        inject(resource, "gitHubClientProvider", clientProvider);
        inject(resource, "linkedToolNotifier", notifier);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        when(request.getHeader("X-Hub-Signature-256")).thenReturn("sha256=" + WebhookTokenUtil.toHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8))));
        when(request.getHeader("X-GitHub-Event")).thenReturn(event);
        when(request.getHeader("X-GitHub-Delivery")).thenReturn("guid");
        when(request.getHeader("user-agent")).thenReturn("GitHub-Hookshot/1");
        resource.webhookRepo("project", 10L, 1L, payload);
    }

    private void gitLab(String event, String token, String payload) throws Exception {
        GitLabResource resource = new GitLabResource();
        GitLabResource.Config config = mock(GitLabResource.Config.class);
        when(config.webhookSecret()).thenReturn(SECRET);
        inject(resource, "config", config);
        inject(resource, "request", request);
        inject(resource, "projectStore", projectStore);
        inject(resource, "gitLabStore", gitLabStore);
        inject(resource, "linkedToolNotifier", notifier);
        when(request.getHeader("X-Gitlab-Token")).thenReturn(token);
        when(request.getHeader("X-Gitlab-Event")).thenReturn(event);
        resource.webhook("project", 1L, payload.replaceFirst("\\{", "{\"object_kind\":\"" + event.split(" ")[0].toLowerCase() + "\"" + (payload.equals("{}") ? "" : ",")));
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
