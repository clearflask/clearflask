// SPDX-FileCopyrightText: 2026 Matus Faro
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.github;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.MoreExecutors;
import com.smotana.clearflask.api.model.AvailableRepo;
import com.smotana.clearflask.api.model.Category;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.GitHubStatusSync;
import com.smotana.clearflask.api.model.IdeaStatus;
import com.smotana.clearflask.api.model.IdeaUpdateAdmin;
import com.smotana.clearflask.api.model.IdeaVisibility;
import com.smotana.clearflask.billing.Billing;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.ColorUtil;
import com.smotana.clearflask.util.MarkdownAndQuillUtil;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.Sanitizer;
import com.sun.net.httpserver.HttpServer;
import org.junit.Before;
import org.junit.Test;
import org.kohsuke.github.GHEventPayload;
import org.kohsuke.github.GHIssue;
import org.kohsuke.github.GHIssueState;
import org.kohsuke.github.GHLabel;
import org.kohsuke.github.GHRepository;
import org.kohsuke.github.GitHub;
import org.kohsuke.github.GitHubBuilder;
import org.kohsuke.github.HttpException;
import org.kohsuke.github.PagedIterable;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class GitHubStoreImplTest {

    private static final String PROJECT_ID = "project";
    private static final String POST_ID = "github-7-70-1";
    private static final String RELEASE_ID = "github-release-3-1";
    private static final String COMMENT_ID = "github-5";

    private final GitHubStoreImpl store = new GitHubStoreImpl();
    private final GitHubClientProvider clientProvider = mock(GitHubClientProvider.class);
    private final IdeaStore ideaStore = mock(IdeaStore.class);
    private final CommentStore commentStore = mock(CommentStore.class);
    private final UserStore userStore = mock(UserStore.class);
    private final Project project = mock(Project.class);
    private final GHRepository repository = mock(GHRepository.class);
    private final GHIssue issue = mock(GHIssue.class);
    private final com.smotana.clearflask.api.model.GitHub integration = mock(com.smotana.clearflask.api.model.GitHub.class);

    @Before
    public void setup() throws Exception {
        GitHubStoreImpl.Config config = mock(GitHubStoreImpl.Config.class);
        when(config.enabled()).thenReturn(true);
        MarkdownAndQuillUtil markdown = mock(MarkdownAndQuillUtil.class);
        when(markdown.markdownToQuill(anyString(), anyString(), anyString(), any())).thenReturn("content");
        inject("config", config);
        inject("configApp", mock(Application.Config.class));
        inject("gitHubClientProvider", clientProvider);
        inject("ideaStore", ideaStore);
        inject("commentStore", commentStore);
        inject("userStore", userStore);
        inject("billing", mock(Billing.class));
        inject("markdownAndQuillUtil", markdown);
        inject("sanitizer", mock(Sanitizer.class));
        inject("colorUtil", new ColorUtil());
        inject("executor", MoreExecutors.newDirectExecutorService());

        when(project.getProjectId()).thenReturn(PROJECT_ID);
        when(project.getGitHubIntegration()).thenReturn(Optional.of(integration));
        when(integration.getInstallationId()).thenReturn(10L);
        when(integration.getRepositoryId()).thenReturn(1L);
        when(integration.getCommentSync()).thenReturn(true);
        when(integration.getResponseSync()).thenReturn(true);

        GitHub client = mock(GitHub.class);
        when(clientProvider.getInstallationClient(10L)).thenReturn(new GitHubClientProvider.GitHubInstallation(client, () -> true));
        when(client.getRepositoryById(1L)).thenReturn(repository);
        when(repository.getIssue(7)).thenReturn(issue);

        when(ideaStore.isSyncedOutward(any())).thenCallRealMethod();
        when(ideaStore.isContentSyncedOutward(any(), any())).thenCallRealMethod();
        when(ideaStore.extractGitHubIssueFromIdeaId(POST_ID)).thenReturn(Optional.of(new IdeaStore.GitHubIssueMetadata(7, 70, 1)));
        when(ideaStore.genDeterministicIdeaIdForGithubIssue(anyLong(), anyLong(), anyLong())).thenReturn(POST_ID);
        when(ideaStore.genDeterministicIdeaIdForGithubRelease(anyLong(), anyLong())).thenReturn(RELEASE_ID);
        when(commentStore.genDeterministicCommentIdForGithubIssueComment(anyLong())).thenReturn(COMMENT_ID);
        when(ideaStore.updateIdea(any(), any(), any(), any())).thenReturn(new IdeaStore.IdeaAndIndexingFuture(post(null), Futures.immediateFuture(null)));
        when(userStore.importCreateOrGet(any(), any(), any(), any(), eq(true))).thenReturn(MockModelUtil.getRandomUser());
    }

    @Test
    public void onlyReposAdministeredByUserAreOffered() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        String endpoint = "http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort();
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            // Not to be confused with per_page
            boolean isSecondPage = "page=2".equals(exchange.getRequestURI().getQuery());
            String body = null;
            if (path.equals("/user")) {
                body = "{\"login\":\"me\",\"id\":1}";
            } else if (path.equals("/user/installations")) {
                body = "{\"total_count\":1,\"installations\":[{\"id\":10}]}";
            } else if (path.equals("/user/installations/10/repositories") && !isSecondPage) {
                exchange.getResponseHeaders().add("Link", "<" + endpoint + path + "?page=2>; rel=\"next\"");
                body = "{\"total_count\":4,\"repositories\":["
                        + "{\"id\":1,\"full_name\":\"org/admin\",\"permissions\":{\"admin\":true,\"push\":true,\"pull\":true}},"
                        + "{\"id\":2,\"full_name\":\"org/readonly\",\"permissions\":{\"admin\":false,\"push\":false,\"pull\":true}},"
                        + "{\"id\":3,\"full_name\":\"org/unknown\"}]}";
            } else if (path.equals("/user/installations/10/repositories")) {
                body = "{\"total_count\":4,\"repositories\":["
                        + "{\"id\":4,\"full_name\":\"org/admin2\",\"permissions\":{\"admin\":true,\"push\":true,\"pull\":true}}]}";
            }
            byte[] bytes = (body == null ? "{}" : body).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(body == null ? 404 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            assertEquals(
                    ImmutableList.of(new AvailableRepo(10L, 1L, "org/admin"), new AvailableRepo(10L, 4L, "org/admin2")),
                    store.getAdministeredRepos(new GitHubBuilder().withEndpoint(endpoint).withOAuthToken("user-token").build()));
        } finally {
            server.stop(0);
        }
        // The app's own access must play no role
        verifyNoInteractions(clientProvider);
    }

    @Test
    public void editedCommentOnlyUpdatesContent() throws Exception {
        when(ideaStore.getIdea(PROJECT_ID, POST_ID)).thenReturn(Optional.of(post(null)));
        when(commentStore.getComment(PROJECT_ID, POST_ID, COMMENT_ID)).thenReturn(Optional.of(MockModelUtil.getRandomComment()));
        when(commentStore.updateCommentIfNotDeleted(any(), any(), any(), any(), any())).thenReturn(Optional.empty());

        commentEvent("edited");

        verify(commentStore).updateCommentIfNotDeleted(eq(PROJECT_ID), eq(POST_ID), eq(COMMENT_ID), any(), any());
        verify(commentStore, never()).createCommentAndUpvote(any());
        verify(commentStore, never()).createCommentAndUpvoteIfNotExists(any());
        verifyNoInteractions(userStore);
    }

    @Test
    public void unknownCommentIsImportedOnlyForExistingPost() throws Exception {
        when(commentStore.getComment(PROJECT_ID, POST_ID, COMMENT_ID)).thenReturn(Optional.empty());
        when(commentStore.createCommentAndUpvoteIfNotExists(any())).thenReturn(Optional.empty());

        when(ideaStore.getIdea(PROJECT_ID, POST_ID)).thenReturn(Optional.empty());
        commentEvent("created");
        commentEvent("edited");
        verify(commentStore, never()).createCommentAndUpvoteIfNotExists(any());

        when(ideaStore.getIdea(PROJECT_ID, POST_ID)).thenReturn(Optional.of(post(null)));
        commentEvent("created");
        commentEvent("edited");
        verify(commentStore, times(2)).createCommentAndUpvoteIfNotExists(any());
        verify(commentStore, never()).updateCommentIfNotDeleted(any(), any(), any(), any(), any());
    }

    @Test
    public void openedIssueIsImportedOnce() throws Exception {
        when(ideaStore.createIdeaAndUpvote(any())).thenReturn(new IdeaStore.IdeaAndIndexingFuture(post(null), Futures.immediateFuture(null)));
        when(project.getCategory(any())).thenReturn(Optional.empty());
        when(integration.getCreateWithCategoryId()).thenReturn("category");

        when(ideaStore.getIdea(PROJECT_ID, POST_ID)).thenReturn(Optional.of(post(IdeaVisibility.PRIVATE)));
        openedEvent();
        when(ideaStore.getIdea(PROJECT_ID, POST_ID)).thenReturn(Optional.empty());
        when(ideaStore.isImportedIdeaDeleted(PROJECT_ID, POST_ID)).thenReturn(true);
        openedEvent();
        verify(ideaStore, never()).createIdeaAndUpvote(any());

        when(ideaStore.isImportedIdeaDeleted(PROJECT_ID, POST_ID)).thenReturn(false);
        openedEvent();
        verify(ideaStore).createIdeaAndUpvote(any());
    }

    @Test
    public void closedIssueOnlySetsStatusOfPostCategory() throws Exception {
        GitHubStatusSync statusSync = mock(GitHubStatusSync.class);
        when(statusSync.getClosedStatus()).thenReturn("closed");
        when(statusSync.getOpenStatus()).thenReturn("open");
        when(integration.getStatusSync()).thenReturn(statusSync);
        when(project.getStatus("current", "closed")).thenReturn(Optional.of(mock(IdeaStatus.class)));
        when(ideaStore.updateIdea(any(), any(), any(IdeaUpdateAdmin.class), any())).thenReturn(new IdeaStore.IdeaAndIndexingFuture(post(null), Futures.immediateFuture(null)));

        when(ideaStore.getIdea(PROJECT_ID, POST_ID)).thenReturn(Optional.of(post(null).toBuilder().categoryId("previous").build()));
        issueEvent("closed");
        issueEvent("reopened");
        verify(ideaStore, never()).updateIdea(any(), any(), any(IdeaUpdateAdmin.class), any());

        when(ideaStore.getIdea(PROJECT_ID, POST_ID)).thenReturn(Optional.of(post(null).toBuilder().categoryId("current").build()));
        issueEvent("closed");
        verify(ideaStore).updateIdea(PROJECT_ID, POST_ID, IdeaUpdateAdmin.builder().statusId("closed").build(), Optional.empty());
    }

    @Test
    public void deletedIssueTakesCommentsAlong() throws Exception {
        // Comments of a merged post are part of the parent post
        when(ideaStore.getIdea(PROJECT_ID, POST_ID)).thenReturn(Optional.of(post(null).toBuilder().mergedToPostId("parent").build()));
        issueEvent("deleted");
        verify(ideaStore).deleteIdea(PROJECT_ID, POST_ID, true);
        verify(commentStore, never()).deleteCommentsForIdea(any(), any());

        when(ideaStore.getIdea(PROJECT_ID, POST_ID)).thenReturn(Optional.of(post(null)));
        issueEvent("deleted");
        verify(commentStore).deleteCommentsForIdea(PROJECT_ID, POST_ID);
    }

    @Test
    public void releaseDeletedOnPortalIsNotImportedAgain() throws Exception {
        when(ideaStore.getIdea(PROJECT_ID, RELEASE_ID)).thenReturn(Optional.empty());
        when(ideaStore.isImportedIdeaDeleted(PROJECT_ID, RELEASE_ID)).thenReturn(true);
        String payload = "{\"action\":\"edited\",\"repository\":{\"id\":1},\"sender\":{\"id\":9},"
                + "\"release\":{\"id\":3,\"name\":\"v1\",\"body\":\"text\",\"html_url\":\"https://github.com/o/r/releases/1\"}}";
        store.ghReleaseEvent(project, GitHub.offline().parseEventPayload(new StringReader(payload), GHEventPayload.Release.class), payload);
        verify(ideaStore, never()).createIdeaAndUpvote(any());
    }

    @Test
    public void onlyPublishedReleaseIsImported() throws Exception {
        when(integration.getCreateReleaseWithCategoryId()).thenReturn("category");
        when(ideaStore.getIdea(PROJECT_ID, RELEASE_ID)).thenReturn(Optional.empty());
        when(ideaStore.createIdeaAndUpvote(any())).thenReturn(new IdeaStore.IdeaAndIndexingFuture(post(null), Futures.immediateFuture(null)));
        releaseEvent("edited", true, "v1");
        releaseEvent("edited", false, "v1");
        when(integration.getCreateReleaseWithCategoryId()).thenReturn(null);
        releaseEvent("published", false, "v1");
        verify(ideaStore, never()).createIdeaAndUpvote(any());

        when(integration.getCreateReleaseWithCategoryId()).thenReturn("category");
        releaseEvent("published", false, null);
        verify(ideaStore).createIdeaAndUpvote(argThat(idea -> "tag-1".equals(idea.getTitle())));

        when(ideaStore.getIdea(PROJECT_ID, RELEASE_ID)).thenReturn(Optional.of(post(null)));
        releaseEvent("edited", false, "");
        verify(ideaStore).updateIdea(eq(PROJECT_ID), eq(RELEASE_ID), argThat((IdeaUpdateAdmin update) -> "tag-1".equals(update.getTitle())), any());
    }

    @Test
    public void renamedIssueRenamesPost() throws Exception {
        when(ideaStore.getIdea(PROJECT_ID, POST_ID)).thenReturn(Optional.of(post(null)));
        issueEvent("edited", ",\"changes\":{\"title\":{\"from\":\"old\"}}");
        verify(ideaStore).updateIdea(eq(PROJECT_ID), eq(POST_ID), eq(IdeaUpdateAdmin.builder().title("title").build()), any());
    }

    @Test
    public void statusFollowsIssueUnlessItAlreadyMatches() throws Exception {
        GitHubStatusSync statusSync = mock(GitHubStatusSync.class);
        when(statusSync.getClosedStatuses()).thenReturn(ImmutableList.of("done", "rejected"));
        when(statusSync.getClosedStatus()).thenReturn("done");
        when(statusSync.getOpenStatus()).thenReturn("open");
        when(integration.getStatusSync()).thenReturn(statusSync);
        when(project.getStatus(eq("category"), any())).thenReturn(Optional.of(mock(IdeaStatus.class)));

        // Issue was closed by us
        givenPost("category", "rejected");
        issueEvent("closed");
        givenPost("category", "planned");
        issueEvent("reopened");
        // Status is not one of the category
        givenPost("other", "planned");
        issueEvent("closed");
        verify(ideaStore, never()).updateIdea(any(), any(), any(), any());

        givenPost("category", "planned");
        issueEvent("closed");
        verify(ideaStore).updateIdea(eq(PROJECT_ID), eq(POST_ID), eq(IdeaUpdateAdmin.builder().statusId("done").build()), any());
        givenPost("category", "rejected");
        issueEvent("reopened");
        verify(ideaStore).updateIdea(eq(PROJECT_ID), eq(POST_ID), eq(IdeaUpdateAdmin.builder().statusId("open").build()), any());
    }

    @Test
    public void lateEventOfOurOwnChangeIsIgnored() throws Exception {
        GitHubStatusSync statusSync = mock(GitHubStatusSync.class);
        when(statusSync.getClosedStatuses()).thenReturn(ImmutableList.of("accepted", "closed"));
        when(statusSync.getClosedStatus()).thenReturn("accepted");
        when(statusSync.getOpenStatus()).thenReturn("new");
        when(integration.getStatusSync()).thenReturn(statusSync);
        when(project.getStatus(eq("category"), any())).thenReturn(Optional.of(mock(IdeaStatus.class)));
        when(clientProvider.getAppUserLogin()).thenReturn("clearflask[bot]");

        // Status was changed to closed and then to considering before the first event arrived
        givenPost("category", "considering");
        issueEvent("closed", ",\"sender\":{\"id\":5,\"login\":\"clearflask[bot]\"}");
        givenPost("category", "accepted");
        issueEvent("reopened", ",\"sender\":{\"id\":5,\"login\":\"clearflask[bot]\"}");
        verify(ideaStore, never()).updateIdea(any(), any(), any(), any());

        givenPost("category", "considering");
        issueEvent("closed", ",\"sender\":{\"id\":6,\"login\":\"stale[bot]\"}");
        issueEvent("closed", ",\"sender\":{\"id\":7,\"login\":\"clearflask\"}");
        when(clientProvider.getAppUserLogin()).thenThrow(new IOException("unavailable"));
        issueEvent("closed", ",\"sender\":{\"id\":5,\"login\":\"clearflask[bot]\"}");
        verify(ideaStore, times(3)).updateIdea(eq(PROJECT_ID), eq(POST_ID), eq(IdeaUpdateAdmin.builder().statusId("accepted").build()), any());
    }

    @Test
    public void unlinkingSucceedsOnceAppIsUninstalled() throws Exception {
        for (Exception gone : new Exception[]{new FileNotFoundException("url"), new HttpException("gone", 404, "Not Found", "url"), new HttpException("gone", 410, "Gone", "url")}) {
            doThrow(gone).when(clientProvider).getInstallationClient(10L);
            store.removeIntegrationWebhook(PROJECT_ID, 10L, 1L);
        }
    }

    @Test
    public void onlyChangeOfRepositoryNeedsGitHub() throws Exception {
        com.smotana.clearflask.api.model.GitHub linked = com.smotana.clearflask.api.model.GitHub.builder()
                .installationId(10L).repositoryId(1L).name("o/r").createWithCategoryId("category").build();
        ConfigAdmin before = ModelUtil.createEmptyConfig(PROJECT_ID).getConfig().toBuilder().github(linked).build();
        ConfigAdmin after = before.toBuilder().github(linked.toBuilder().createWithCategoryId("other").build()).build();

        store.setupConfigGitHubIntegration("account", Optional.of(before), after);
        store.removePreviousGitHubIntegration(Optional.of(before), after);
        ConfigAdmin unlinked = before.toBuilder().github(null).build();
        store.setupConfigGitHubIntegration("account", Optional.of(before), unlinked);
        verifyNoInteractions(clientProvider);

        // Config is already saved by now
        doThrow(new IOException("unavailable")).when(clientProvider).getInstallationClient(10L);
        store.removePreviousGitHubIntegration(Optional.of(before), unlinked);
        verify(clientProvider).getInstallationClient(10L);
    }

    @Test
    public void privatePostIsNotSyncedOutward() throws Exception {
        IdeaModel post = post(IdeaVisibility.PRIVATE);
        when(integration.getStatusSync()).thenReturn(mock(GitHubStatusSync.class));
        assertEquals(Optional.empty(), store.cfCommentCreatedAsync(project, post, MockModelUtil.getRandomComment(), MockModelUtil.getRandomUser()).get());
        assertEquals(Optional.empty(), store.cfStatusAndOrResponseChangedAsync(project, post, true, true).get());
        verifyNoInteractions(clientProvider);
    }

    @Test
    public void postMergedIntoPrivatePostIsNotSyncedOutward() throws Exception {
        IdeaModel post = post(null).toBuilder().mergedToPostId("parent").build();
        when(ideaStore.getIdea(PROJECT_ID, "parent")).thenReturn(Optional.of(post(IdeaVisibility.PRIVATE)));
        assertEquals(Optional.empty(), store.cfCommentCreatedAsync(project, post, MockModelUtil.getRandomComment(), MockModelUtil.getRandomUser()).get());
        assertEquals(Optional.empty(), store.cfStatusAndOrResponseChangedAsync(project, post, false, true).get());
        verifyNoInteractions(clientProvider);

        when(ideaStore.getIdea(PROJECT_ID, "parent")).thenReturn(Optional.of(post(IdeaVisibility.PUBLIC)));
        store.cfCommentCreatedAsync(project, post, MockModelUtil.getRandomComment(), MockModelUtil.getRandomUser());
        verify(issue).comment(any());
    }

    @Test
    public void publicPostIsSyncedOutward() throws Exception {
        CommentModel comment = MockModelUtil.getRandomComment();
        store.cfCommentCreatedAsync(project, post(null), comment, MockModelUtil.getRandomUser());
        store.cfCommentCreatedAsync(project, post(IdeaVisibility.PUBLIC), comment, MockModelUtil.getRandomUser());
        verify(issue, times(2)).comment(any());
    }

    @Test
    public void hiddenStatusNameIsNotPublished() throws Exception {
        GHLabel previous = label(1, "Planned");
        GHLabel unrelated = label(2, "bug");
        when(issue.getLabels()).thenReturn(ImmutableList.of(previous, unrelated));
        when(issue.getState()).thenReturn(GHIssueState.OPEN);
        setupStatus(true);

        store.cfStatusAndOrResponseChangedAsync(project, post(null), true, false).get();

        verify(repository, never()).createLabel(any(), any(), any());
        verify(issue, never()).addLabels(any(GHLabel.class));
        verifyOnlyLabelRemoved(previous);
        verify(issue).close();
    }

    @Test
    public void contentOfPostWithHiddenStatusIsNotSyncedOutward() throws Exception {
        GHLabel previous = label(1, "Planned");
        when(issue.getLabels()).thenReturn(ImmutableList.of(previous));
        when(issue.getState()).thenReturn(GHIssueState.OPEN);
        setupStatus(true);
        when(project.isStatusHidden(any(), any())).thenCallRealMethod();
        IdeaModel post = post(null).toBuilder().statusId("current").response("response").responseAuthorName("staff").build();

        assertEquals(Optional.empty(), store.cfCommentCreatedAsync(project, post, MockModelUtil.getRandomComment(), MockModelUtil.getRandomUser()).get());
        assertEquals(Optional.empty(), store.cfStatusAndOrResponseChangedAsync(project, post, false, true).get());
        verifyNoInteractions(clientProvider);

        // The issue still follows the status
        assertEquals(Optional.empty(), store.cfStatusAndOrResponseChangedAsync(project, post, true, true).get().get().getResponseCommentOpt());
        verify(issue, never()).comment(any());
        verifyOnlyLabelRemoved(previous);
        verify(issue).close();
    }

    @Test
    public void postMergedIntoPostWithHiddenStatusIsNotSyncedOutward() throws Exception {
        IdeaModel post = post(null).toBuilder().statusId("open").mergedToPostId("parent").build();
        when(ideaStore.getIdea(PROJECT_ID, "parent")).thenReturn(Optional.of(post(null).toBuilder().categoryId("category").statusId("hidden").build()));
        when(project.isStatusHidden("category", "hidden")).thenReturn(true);
        assertEquals(Optional.empty(), store.cfCommentCreatedAsync(project, post, MockModelUtil.getRandomComment(), MockModelUtil.getRandomUser()).get());
        verifyNoInteractions(clientProvider);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void publicStatusNameIsPublished() throws Exception {
        PagedIterable<GHLabel> repositoryLabels = mock(PagedIterable.class);
        when(repositoryLabels.toList()).thenReturn(ImmutableList.of());
        when(repository.listLabels()).thenReturn(repositoryLabels);
        setupStatus(null);

        store.cfStatusAndOrResponseChangedAsync(project, post(null), true, false);

        verify(repository).createLabel(eq("Internal"), any(), any());
    }

    @Test
    public void rateLimitIsNotLostPermission() throws Exception {
        ProjectStore projectStore = mock(ProjectStore.class);
        inject("projectStore", projectStore);
        GitHub client = clientProvider.getInstallationClient(10L).getClient();
        when(client.getRepositoryById(1L)).thenThrow(new HttpException("rate limit", 429, "Too Many Requests", "url"));

        ApiException ex = assertThrows(ApiException.class, () -> store.removeIntegrationWebhook(PROJECT_ID, 10L, 1L));
        assertEquals(503, ex.getStatus().getStatusCode());

        ListenableFuture<?> comment = comment(project);
        assertThrows(ExecutionException.class, comment::get);
        verifyNoInteractions(projectStore);
    }

    @Test(timeout = 10_000L)
    public void slowInstallationTakesOneThread() throws Exception {
        ExecutorService pool = Executors.newCachedThreadPool();
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger started = new AtomicInteger();
        try {
            inject("executor", MoreExecutors.listeningDecorator(pool));
            when(issue.comment(any())).thenAnswer(invocation -> {
                started.incrementAndGet();
                release.await();
                return null;
            });
            List<ListenableFuture<?>> slow = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                slow.add(comment(project));
            }

            GHIssue otherIssue = mock(GHIssue.class);
            GHRepository otherRepository = mock(GHRepository.class);
            GitHub otherClient = mock(GitHub.class);
            when(otherRepository.getIssue(7)).thenReturn(otherIssue);
            when(otherClient.getRepositoryById(1L)).thenReturn(otherRepository);
            when(clientProvider.getInstallationClient(11L)).thenReturn(new GitHubClientProvider.GitHubInstallation(otherClient, () -> true));
            com.smotana.clearflask.api.model.GitHub otherIntegration = mock(com.smotana.clearflask.api.model.GitHub.class);
            when(otherIntegration.getInstallationId()).thenReturn(11L);
            when(otherIntegration.getRepositoryId()).thenReturn(1L);
            when(otherIntegration.getCommentSync()).thenReturn(true);
            Project otherProject = mock(Project.class);
            when(otherProject.getProjectId()).thenReturn("other");
            when(otherProject.getGitHubIntegration()).thenReturn(Optional.of(otherIntegration));
            // A mock cannot return the posted comment
            assertThrows(ExecutionException.class, comment(otherProject)::get);
            verify(otherIssue).comment(any());

            assertTrue(started.get() <= 1);
            assertEquals(2, ((ThreadPoolExecutor) pool).getLargestPoolSize());
            release.countDown();
            for (ListenableFuture<?> future : slow) {
                assertThrows(ExecutionException.class, future::get);
            }
            assertEquals(5, started.get());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private ListenableFuture<?> comment(Project project) {
        return store.cfCommentCreatedAsync(project, post(null), MockModelUtil.getRandomComment(), MockModelUtil.getRandomUser());
    }

    private void verifyOnlyLabelRemoved(GHLabel label) throws Exception {
        verify(issue).removeLabels(argThat((Collection<GHLabel> labels) -> labels.size() == 1 && labels.contains(label)));
    }

    private void setupStatus(Boolean isHidden) {
        IdeaStatus planned = mock(IdeaStatus.class);
        when(planned.getName()).thenReturn("Planned");
        IdeaStatus current = mock(IdeaStatus.class);
        when(current.getStatusId()).thenReturn("current");
        when(current.getName()).thenReturn("Internal");
        when(current.getDisablePublicDisplay()).thenReturn(isHidden);
        Category category = mock(Category.class, RETURNS_DEEP_STUBS);
        when(category.getWorkflow().getStatuses()).thenReturn(ImmutableList.of(planned, current));
        when(project.getCategory(any())).thenReturn(Optional.of(category));
        when(project.getStatus(any(), any())).thenReturn(Optional.of(current));
        GitHubStatusSync statusSync = mock(GitHubStatusSync.class);
        when(statusSync.getClosedStatuses()).thenReturn(ImmutableList.of("current"));
        when(integration.getStatusSync()).thenReturn(statusSync);
    }

    private GHLabel label(long id, String name) {
        GHLabel label = mock(GHLabel.class);
        when(label.getId()).thenReturn(id);
        when(label.getName()).thenReturn(name);
        return label;
    }

    private IdeaModel post(IdeaVisibility visibility) {
        return MockModelUtil.getRandomIdea().toBuilder()
                .projectId(PROJECT_ID)
                .ideaId(POST_ID)
                .visibility(visibility)
                .build();
    }

    private void openedEvent() throws Exception {
        issueEvent("opened");
    }

    private void givenPost(String categoryId, String statusId) {
        when(ideaStore.getIdea(PROJECT_ID, POST_ID)).thenReturn(Optional.of(post(null).toBuilder().categoryId(categoryId).statusId(statusId).build()));
    }

    private void releaseEvent(String action, boolean isDraft, String name) throws Exception {
        String payload = "{\"action\":\"" + action + "\",\"repository\":{\"id\":1},\"sender\":{\"id\":9},\"changes\":{\"name\":{\"from\":\"old\"}},"
                + "\"release\":{\"id\":3,\"draft\":" + isDraft + ",\"name\":" + (name == null ? null : "\"" + name + "\"") + ",\"tag_name\":\"tag-1\","
                + "\"body\":\"text\",\"html_url\":\"https://github.com/o/r/releases/1\"}}";
        store.ghReleaseEvent(project, GitHub.offline().parseEventPayload(new StringReader(payload), GHEventPayload.Release.class), payload);
    }

    private void issueEvent(String action) throws Exception {
        issueEvent(action, "");
    }

    private void issueEvent(String action, String extra) throws Exception {
        String payload = "{\"action\":\"" + action + "\",\"repository\":{\"id\":1}" + extra + ","
                + "\"issue\":{\"number\":7,\"id\":70,\"title\":\"title\",\"body\":\"text\",\"html_url\":\"https://github.com/o/r/issues/7\",\"user\":{\"id\":9,\"login\":\"author\"}}}";
        store.ghIssueEvent(project, GitHub.offline().parseEventPayload(new StringReader(payload), GHEventPayload.Issue.class));
    }

    private void commentEvent(String action) throws Exception {
        String payload = "{\"action\":\"" + action + "\",\"repository\":{\"id\":1},\"issue\":{\"number\":7,\"id\":70},"
                + "\"changes\":{\"body\":{\"from\":\"old\"}},"
                + "\"comment\":{\"id\":5,\"body\":\"new\",\"updated_at\":\"2026-01-01T00:00:00Z\",\"user\":{\"id\":9}}}";
        store.ghIssueCommentEvent(project, GitHub.offline().parseEventPayload(new StringReader(payload), GHEventPayload.IssueComment.class), payload);
    }

    private void inject(String name, Object value) throws Exception {
        Field field = GitHubStoreImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(store, value);
    }

    @Test
    public void ownAppNeedsItsClientId() throws Exception {
        GitHubStoreImpl.Config config = mock(GitHubStoreImpl.Config.class);
        when(config.enabled()).thenReturn(true);
        when(config.clientId()).thenReturn(GitHubStoreImpl.Config.class.getMethod("clientId").getAnnotation(DefaultValue.class).value());
        inject("config", config);
        inject("env", Environment.PRODUCTION_AWS);
        assertFalse(store.isClientIdMissing());
        inject("env", Environment.PRODUCTION_SELF_HOST);
        assertTrue(store.isClientIdMissing());
        when(config.clientId()).thenReturn("Iv1.own");
        assertFalse(store.isClientIdMissing());
    }
}
