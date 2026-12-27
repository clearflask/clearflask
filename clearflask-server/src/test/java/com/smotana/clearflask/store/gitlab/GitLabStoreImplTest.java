// SPDX-FileCopyrightText: 2026 Matus Faro
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.gitlab;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.gson.Gson;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.GitLab;
import com.smotana.clearflask.api.model.GitLabStatusSync;
import com.smotana.clearflask.api.model.IdeaStatus;
import com.smotana.clearflask.api.model.IdeaUpdateAdmin;
import com.smotana.clearflask.api.model.IdeaVisibility;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.MarkdownAndQuillUtil;
import com.smotana.clearflask.util.ModelUtil;
import org.gitlab4j.api.utils.JacksonJson;
import org.gitlab4j.api.webhook.IssueEvent;
import org.gitlab4j.api.webhook.NoteEvent;
import org.gitlab4j.api.webhook.ReleaseEvent;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class GitLabStoreImplTest {

    private static final String POST_ID = "gitlab-7-70-1";
    private static final String COMMENT_ID = "gitlab-5";

    private final GitLabStoreImpl store = new GitLabStoreImpl();
    private final IdeaStore ideaStore = mock(IdeaStore.class);
    private final CommentStore commentStore = mock(CommentStore.class);
    private final UserStore userStore = mock(UserStore.class);
    private final ListeningExecutorService executor = mock(ListeningExecutorService.class);
    private final Project project = mock(Project.class);

    @Before
    public void setup() throws Exception {
        GitLabStoreImpl.Config config = mock(GitLabStoreImpl.Config.class);
        when(config.enabled()).thenReturn(true);
        MarkdownAndQuillUtil markdown = mock(MarkdownAndQuillUtil.class);
        when(markdown.markdownToQuill(any(), any(), any(), any())).thenReturn("content");
        when(config.oauthInstanceUrl()).thenReturn("https://gitlab.com");
        inject("config", config);
        inject("ideaStore", ideaStore);
        inject("commentStore", commentStore);
        inject("userStore", userStore);
        inject("markdownAndQuillUtil", markdown);
        inject("executor", executor);
        com.smotana.clearflask.api.model.GitLab integration = mock(com.smotana.clearflask.api.model.GitLab.class);
        when(integration.getProjectId()).thenReturn(1L);
        when(integration.getCommentSync()).thenReturn(true);
        when(integration.getResponseSync()).thenReturn(true);
        when(integration.getCreateWithCategoryId()).thenReturn("category");
        when(integration.getCreateReleaseWithCategoryId()).thenReturn("releases");
        when(project.getProjectId()).thenReturn("project");
        when(project.getGitLabIntegration()).thenReturn(Optional.of(integration));
        when(ideaStore.isSyncedOutward(any())).thenCallRealMethod();
        when(ideaStore.isContentSyncedOutward(any(), any())).thenCallRealMethod();
        when(ideaStore.genDeterministicIdeaIdForGitlabIssue(anyLong(), anyLong(), anyLong())).thenReturn(POST_ID);
        when(ideaStore.extractGitLabIssueFromIdeaId(POST_ID)).thenReturn(Optional.of(new IdeaStore.GitLabIssueMetadata(7, 70, 1)));
        when(ideaStore.getIdea("project", POST_ID)).thenReturn(Optional.of(MockModelUtil.getRandomIdea()));
        when(commentStore.genDeterministicCommentIdForGitlabNote(5L)).thenReturn(COMMENT_ID);
        when(commentStore.createCommentAndUpvoteIfNotExists(any())).thenReturn(Optional.empty());
        when(commentStore.updateCommentIfNotDeleted(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
        when(userStore.importCreateOrGet(any(), any(), any(), any(), eq(false))).thenReturn(MockModelUtil.getRandomUser());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void onlyRealEmailsAreUsed() throws Exception {
        when(commentStore.getComment("project", POST_ID, COMMENT_ID)).thenReturn(Optional.empty());
        for (String email : new String[]{"[REDACTED]", "", "author@example.com"}) {
            note(email);
        }
        ArgumentCaptor<Supplier<Optional<String>>> emails = ArgumentCaptor.forClass(Supplier.class);
        verify(userStore, times(3)).importCreateOrGet(eq("project"), eq("gl-9"), emails.capture(), any(), eq(false));
        assertEquals(Optional.empty(), emails.getAllValues().get(0).get());
        assertEquals(Optional.empty(), emails.getAllValues().get(1).get());
        assertEquals(Optional.of("author@example.com"), emails.getAllValues().get(2).get());
    }

    @Test
    public void knownNoteOnlyUpdatesContent() throws Exception {
        when(commentStore.getComment("project", POST_ID, COMMENT_ID)).thenReturn(Optional.of(MockModelUtil.getRandomComment()));
        note("");
        verify(commentStore).updateCommentIfNotDeleted(eq("project"), eq(POST_ID), eq(COMMENT_ID), any(), any());
        verify(commentStore, never()).createCommentAndUpvoteIfNotExists(any());
        verifyNoInteractions(userStore);
    }

    @Test
    public void sentNoteDoesNotRunCommandsNorComeBack() throws Exception {
        MarkdownAndQuillUtil markdown = new MarkdownAndQuillUtil();
        String noteText = store.toNoteText(markdown.markdownSign("user", "wrote",
                markdown.quillToIssueMarkdown("<p>text</p><p>/close</p><p>  /assign me</p><p>and/or</p>", "https://p.example.com/post/a")));
        assertFalse(noteText, Pattern.compile("(?m)^\\s*/\\w").matcher(noteText).find());
        assertTrue(noteText, noteText.contains("and/or"));

        when(commentStore.getComment("project", POST_ID, COMMENT_ID)).thenReturn(Optional.empty());
        note("", noteText);
        verify(commentStore, never()).createCommentAndUpvoteIfNotExists(any());
        note("", "text");
        verify(commentStore).createCommentAndUpvoteIfNotExists(any());
    }

    @Test
    public void statusIsKeptWhenIssueFollowsIt() throws Exception {
        GitLabStatusSync statusSync = mock(GitLabStatusSync.class);
        when(project.getStatus(any(), any())).thenReturn(Optional.of(mock(IdeaStatus.class)));
        when(statusSync.getOpenStatus()).thenReturn("open");
        when(statusSync.getClosedStatus()).thenReturn("closed");
        when(statusSync.getClosedStatuses()).thenReturn(ImmutableList.of("completed"));
        when(project.getGitLabIntegration().get().getStatusSync()).thenReturn(statusSync);

        issue("completed", "close");
        issue("planned", "reopen");
        verify(ideaStore, never()).updateIdea(any(), any(), any(IdeaUpdateAdmin.class), any());

        issue("planned", "close");
        issue("completed", "reopen");
        issue("closed", "reopen");
        verify(ideaStore, times(3)).updateIdea(any(), any(), any(IdeaUpdateAdmin.class), any());
    }

    private void issue(String statusId, String action) throws Exception {
        when(ideaStore.getIdea("project", POST_ID)).thenReturn(Optional.of(MockModelUtil.getRandomIdea().toBuilder().statusId(statusId).build()));
        when(ideaStore.updateIdea(any(), any(), any(IdeaUpdateAdmin.class), any())).thenReturn(new IdeaStore.IdeaAndIndexingFuture(MockModelUtil.getRandomIdea(), Futures.immediateFuture(null)));
        store.glIssueEvent(project, new JacksonJson().unmarshal(IssueEvent.class, "{\"object_kind\":\"issue\",\"project\":{\"id\":1},"
                + "\"user\":{\"id\":9,\"name\":\"author\"},"
                + "\"object_attributes\":{\"id\":70,\"iid\":7,\"title\":\"title\",\"description\":\"text\",\"action\":\"" + action + "\"}}"));
    }

    @Test
    public void privatePostIsNotSyncedOutward() throws Exception {
        IdeaModel post = MockModelUtil.getRandomIdea().toBuilder().ideaId(POST_ID).visibility(IdeaVisibility.PRIVATE).build();
        assertEquals(Optional.empty(), store.cfCommentCreatedAsync(project, post, MockModelUtil.getRandomComment(), MockModelUtil.getRandomUser()).get());
        assertEquals(Optional.empty(), store.cfStatusAndOrResponseChangedAsync(project, post, false, true).get());
        verifyNoInteractions(executor);

        post = post.toBuilder().visibility(null).build();
        store.cfCommentCreatedAsync(project, post, MockModelUtil.getRandomComment(), MockModelUtil.getRandomUser());
        store.cfStatusAndOrResponseChangedAsync(project, post, false, true);
        verify(executor, times(2)).submit(any(Callable.class));
    }

    @Test
    public void postMergedIntoPrivatePostIsNotSyncedOutward() throws Exception {
        IdeaModel post = MockModelUtil.getRandomIdea().toBuilder().projectId("project").ideaId(POST_ID).visibility(null).mergedToPostId("parent").build();
        when(ideaStore.getIdea("project", "parent")).thenReturn(Optional.of(MockModelUtil.getRandomIdea().toBuilder().visibility(IdeaVisibility.PRIVATE).build()));
        assertEquals(Optional.empty(), store.cfCommentCreatedAsync(project, post, MockModelUtil.getRandomComment(), MockModelUtil.getRandomUser()).get());
        assertEquals(Optional.empty(), store.cfStatusAndOrResponseChangedAsync(project, post, false, true).get());
        verifyNoInteractions(executor);
    }

    @Test
    public void contentOfPostWithHiddenStatusIsNotSyncedOutward() throws Exception {
        IdeaModel post = MockModelUtil.getRandomIdea().toBuilder().ideaId(POST_ID).visibility(null).categoryId("category").statusId("hidden").build();
        when(project.isStatusHidden("category", "hidden")).thenReturn(true);
        assertEquals(Optional.empty(), store.cfCommentCreatedAsync(project, post, MockModelUtil.getRandomComment(), MockModelUtil.getRandomUser()).get());
        assertEquals(Optional.empty(), store.cfStatusAndOrResponseChangedAsync(project, post, true, true).get());
        verifyNoInteractions(executor);

        // The issue still follows the status
        when(project.getGitLabIntegration().get().getStatusSync()).thenReturn(mock(GitLabStatusSync.class));
        store.cfStatusAndOrResponseChangedAsync(project, post, true, false);
        verify(executor).submit(any(Callable.class));
    }

    @Test
    public void openedIssueAndReleaseAreImportedOnce() throws Exception {
        String releaseId = "gitlab-release-3-1";
        when(ideaStore.genDeterministicIdeaIdForGitlabRelease(anyLong(), anyLong())).thenReturn(releaseId);
        when(ideaStore.createIdeaAndUpvote(any())).thenReturn(new IdeaStore.IdeaAndIndexingFuture(MockModelUtil.getRandomIdea(), Futures.immediateFuture(null)));
        when(userStore.createOrGet(any(), any(), any(Supplier.class), any(Supplier.class), eq(false))).thenReturn(MockModelUtil.getRandomUser());
        when(project.getCategory(any())).thenReturn(Optional.empty());

        when(ideaStore.getIdea("project", releaseId)).thenReturn(Optional.of(MockModelUtil.getRandomIdea()));
        openIssueAndCreateRelease();
        for (String ideaId : new String[]{POST_ID, releaseId}) {
            when(ideaStore.getIdea("project", ideaId)).thenReturn(Optional.empty());
            when(ideaStore.isImportedIdeaDeleted("project", ideaId)).thenReturn(true);
        }
        openIssueAndCreateRelease();
        verify(ideaStore, never()).createIdeaAndUpvote(any());

        when(ideaStore.isImportedIdeaDeleted(any(), any())).thenReturn(false);
        openIssueAndCreateRelease();
        verify(ideaStore, times(2)).createIdeaAndUpvote(any());
    }

    @Test
    public void closedIssueOnlySetsStatusOfPostCategory() throws Exception {
        GitLabStatusSync statusSync = mock(GitLabStatusSync.class);
        when(statusSync.getClosedStatus()).thenReturn("closed");
        when(statusSync.getOpenStatus()).thenReturn("open");
        when(project.getGitLabIntegration().get().getStatusSync()).thenReturn(statusSync);
        when(project.getStatus("current", "closed")).thenReturn(Optional.of(mock(IdeaStatus.class)));
        when(ideaStore.updateIdea(any(), any(), any(IdeaUpdateAdmin.class), any())).thenReturn(new IdeaStore.IdeaAndIndexingFuture(MockModelUtil.getRandomIdea(), Futures.immediateFuture(null)));

        when(ideaStore.getIdea("project", POST_ID)).thenReturn(Optional.of(MockModelUtil.getRandomIdea().toBuilder().categoryId("previous").build()));
        issueEvent("close");
        issueEvent("reopen");
        verify(ideaStore, never()).updateIdea(any(), any(), any(IdeaUpdateAdmin.class), any());

        when(ideaStore.getIdea("project", POST_ID)).thenReturn(Optional.of(MockModelUtil.getRandomIdea().toBuilder().categoryId("current").build()));
        issueEvent("close");
        verify(ideaStore).updateIdea("project", POST_ID, IdeaUpdateAdmin.builder().statusId("closed").build(), Optional.empty());
    }

    @Test
    public void statusFollowsIssueUnlessItAlreadyMatches() throws Exception {
        GitLabStatusSync statusSync = mock(GitLabStatusSync.class);
        when(statusSync.getClosedStatuses()).thenReturn(ImmutableList.of("done", "rejected"));
        when(statusSync.getClosedStatus()).thenReturn("done");
        when(statusSync.getOpenStatus()).thenReturn("open");
        when(project.getGitLabIntegration().get().getStatusSync()).thenReturn(statusSync);
        when(project.getStatus(eq("category"), any())).thenReturn(Optional.of(mock(IdeaStatus.class)));
        when(ideaStore.updateIdea(any(), any(), any(), any())).thenReturn(new IdeaStore.IdeaAndIndexingFuture(MockModelUtil.getRandomIdea(), Futures.immediateFuture(null)));

        changeIssueState("close", "category", "rejected");
        changeIssueState("reopen", "category", "planned");
        changeIssueState("close", "other", "planned");
        verify(ideaStore, never()).updateIdea(any(), any(), any(), any());

        changeIssueState("close", "category", "planned");
        verify(ideaStore).updateIdea(eq("project"), eq(POST_ID), eq(IdeaUpdateAdmin.builder().statusId("done").build()), any());
        changeIssueState("reopen", "category", "rejected");
        verify(ideaStore).updateIdea(eq("project"), eq(POST_ID), eq(IdeaUpdateAdmin.builder().statusId("open").build()), any());
    }

    private void changeIssueState(String action, String categoryId, String statusId) throws Exception {
        when(ideaStore.getIdea("project", POST_ID)).thenReturn(Optional.of(MockModelUtil.getRandomIdea().toBuilder().categoryId(categoryId).statusId(statusId).build()));
        store.glIssueEvent(project, new JacksonJson().unmarshal(IssueEvent.class, "{\"object_kind\":\"issue\",\"project\":{\"id\":1},"
                + "\"object_attributes\":{\"id\":70,\"iid\":7,\"action\":\"" + action + "\"}}"));
    }

    @Test
    public void unnamedReleaseIsNamedByTag() throws Exception {
        when(ideaStore.genDeterministicIdeaIdForGitlabRelease(anyLong(), anyLong())).thenReturn("gitlab-release-3-1");
        when(userStore.createOrGet(any(), any(), any(Supplier.class), any(Supplier.class), eq(false))).thenReturn(MockModelUtil.getRandomUser());
        when(ideaStore.createIdeaAndUpvote(any())).thenReturn(new IdeaStore.IdeaAndIndexingFuture(MockModelUtil.getRandomIdea(), Futures.immediateFuture(null)));
        store.glReleaseEvent(project, new JacksonJson().unmarshal(ReleaseEvent.class, "{\"object_kind\":\"release\",\"id\":3,\"project\":{\"id\":1},"
                + "\"tag\":\"tag-1\",\"description\":\"text\",\"action\":\"create\"}"));
        verify(ideaStore).createIdeaAndUpvote(argThat(idea -> "tag-1".equals(idea.getTitle())));
    }

    @Test
    public void onlyChangeOfProjectNeedsGitLab() {
        GitLab linked = GitLab.builder().projectId(1L).name("p").projectPath("g/p").createWithCategoryId("category").build();
        ConfigAdmin before = ModelUtil.createEmptyConfig("project").getConfig().toBuilder().gitlab(linked).build();
        ConfigAdmin after = before.toBuilder().gitlab(linked.toBuilder()
                .createWithCategoryId("other").gitlabInstanceUrl("https://gitlab.com/").build()).build();
        GitLabStoreImpl spy = spy(store);
        spy.setupConfigGitLabIntegration("account", Optional.of(before), after);
        spy.removePreviousGitLabIntegration(Optional.of(before), after);
        ConfigAdmin unlinked = before.toBuilder().gitlab(null).build();
        spy.setupConfigGitLabIntegration("account", Optional.of(before), unlinked);
        verify(spy, never()).removeIntegrationWebhook(any(), any(), anyLong());

        doThrow(new RuntimeException("unavailable")).when(spy).removeIntegrationWebhook(any(), any(), anyLong());
        spy.removePreviousGitLabIntegration(Optional.of(before), unlinked);
        verify(spy).removeIntegrationWebhook("project", "https://gitlab.com", 1L);
    }

    private void openIssueAndCreateRelease() throws Exception {
        issueEvent("open");
        store.glReleaseEvent(project, new JacksonJson().unmarshal(ReleaseEvent.class, "{\"object_kind\":\"release\",\"id\":3,\"project\":{\"id\":1},"
                + "\"name\":\"v1\",\"description\":\"text\",\"action\":\"create\"}"));
    }

    private void issueEvent(String action) throws Exception {
        store.glIssueEvent(project, new JacksonJson().unmarshal(IssueEvent.class, "{\"object_kind\":\"issue\",\"project\":{\"id\":1},"
                + "\"user\":{\"id\":9,\"name\":\"author\"},"
                + "\"object_attributes\":{\"id\":70,\"iid\":7,\"title\":\"title\",\"description\":\"text\",\"action\":\"" + action + "\"}}"));
    }

    private void note(String email) throws Exception {
        note(email, "text");
    }

    private void note(String email, String text) throws Exception {
        store.glNoteEvent(project, new JacksonJson().unmarshal(NoteEvent.class, "{\"object_kind\":\"note\",\"project\":{\"id\":1},\"issue\":{\"iid\":7,\"id\":70},"
                + "\"user\":{\"id\":9,\"name\":\"author\",\"email\":\"" + email + "\"},"
                + "\"object_attributes\":{\"id\":5,\"note\":" + new Gson().toJson(text) + "}}"));
    }

    private void inject(String name, Object value) throws Exception {
        Field field = GitLabStoreImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(store, value);
    }
}
