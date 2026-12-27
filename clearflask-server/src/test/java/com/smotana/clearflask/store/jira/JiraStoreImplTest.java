// SPDX-FileCopyrightText: 2026 Matus Faro
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.jira;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.smotana.clearflask.api.model.IdeaVisibility;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaAndIndexingFuture;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.JiraStore.JiraIssueEvent;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.Optional;
import java.util.concurrent.Callable;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class JiraStoreImplTest {

    private final JiraStoreImpl store = new JiraStoreImpl();
    private final IdeaStore ideaStore = mock(IdeaStore.class);
    private final UserStore userStore = mock(UserStore.class);
    private final ListeningExecutorService executor = mock(ListeningExecutorService.class);
    private final Project project = mock(Project.class, RETURNS_DEEP_STUBS);

    @Before
    public void setup() throws Exception {
        JiraStoreImpl.Config config = mock(JiraStoreImpl.Config.class);
        when(config.enabled()).thenReturn(true);
        inject("config", config);
        inject("ideaStore", ideaStore);
        inject("commentStore", mock(CommentStore.class));
        inject("userStore", userStore);
        inject("executor", executor);
        when(project.getProjectId()).thenReturn("project");
        when(ideaStore.isSyncedOutward(any())).thenCallRealMethod();
        com.smotana.clearflask.api.model.Jira jira = mock(com.smotana.clearflask.api.model.Jira.class);
        when(jira.getCloudId()).thenReturn("cloud");
        when(jira.getCommentSync()).thenReturn(true);
        when(jira.getResponseSync()).thenReturn(true);
        when(jira.getAutoCreateIssue()).thenReturn(true);
        when(jira.getCreateWithCategoryId()).thenReturn("category");
        when(project.getVersionedConfigAdmin().getConfig().getJira()).thenReturn(jira);
        when(userStore.getUser(any(), any())).thenReturn(Optional.of(MockModelUtil.getRandomUser()));
    }

    @Test
    public void postDeletedOnPortalIsNotImportedAgain() {
        when(ideaStore.getIdea(any(), any())).thenReturn(Optional.empty());
        when(ideaStore.isImportedIdeaDeleted("project", "jira-AB-1-cloud")).thenReturn(true);
        for (String event : new String[]{"jira:issue_created", "jira:issue_updated"}) {
            store.jiraIssueEvent(project, issue(event, "AB-1"));
        }
        verify(ideaStore, never()).createIdeaAndUpvote(any());

        when(ideaStore.createIdeaAndUpvote(any())).thenReturn(new IdeaAndIndexingFuture(MockModelUtil.getRandomIdea(), Futures.immediateFuture(null)));
        store.jiraIssueEvent(project, issue("jira:issue_updated", "AB-2"));
        verify(ideaStore).createIdeaAndUpvote(any());
    }

    @Test
    public void privatePostIsNotSyncedOutward() throws Exception {
        IdeaModel imported = MockModelUtil.getRandomIdea().toBuilder().ideaId("jira-AB-1-cloud").visibility(IdeaVisibility.PRIVATE).build();
        IdeaModel created = MockModelUtil.getRandomIdea().toBuilder().categoryId("category").visibility(IdeaVisibility.PRIVATE).build();
        assertEquals(Optional.empty(), store.cfCommentCreatedAsync(project, imported, MockModelUtil.getRandomComment(), MockModelUtil.getRandomUser()).get());
        assertEquals(Optional.empty(), store.cfStatusAndOrResponseChangedAsync(project, imported, false, true).get());
        assertEquals(Optional.empty(), store.cfPostCreatedAsync(project, created, MockModelUtil.getRandomUser()).get());
        verifyNoInteractions(executor);

        store.cfCommentCreatedAsync(project, imported.toBuilder().visibility(null).build(), MockModelUtil.getRandomComment(), MockModelUtil.getRandomUser());
        store.cfStatusAndOrResponseChangedAsync(project, imported.toBuilder().visibility(null).build(), false, true);
        store.cfPostCreatedAsync(project, created.toBuilder().visibility(null).build(), MockModelUtil.getRandomUser());
        verify(executor, times(3)).submit(any(Callable.class));
    }

    @Test
    public void postMergedIntoPrivatePostIsNotSyncedOutward() throws Exception {
        IdeaModel post = MockModelUtil.getRandomIdea().toBuilder().projectId("project").ideaId("jira-AB-1-cloud").visibility(null).mergedToPostId("parent").build();
        when(ideaStore.getIdea("project", "parent")).thenReturn(Optional.of(MockModelUtil.getRandomIdea().toBuilder().visibility(IdeaVisibility.PRIVATE).build()));
        assertEquals(Optional.empty(), store.cfCommentCreatedAsync(project, post, MockModelUtil.getRandomComment(), MockModelUtil.getRandomUser()).get());
        assertEquals(Optional.empty(), store.cfStatusAndOrResponseChangedAsync(project, post, false, true).get());
        verifyNoInteractions(executor);
    }

    private JiraIssueEvent issue(String event, String key) {
        return JiraIssueEvent.builder().webhookEvent(event).issueKey(key).issueId("1").summary("title").reporterAccountId("1").build();
    }

    private void inject(String name, Object value) throws Exception {
        Field field = JiraStoreImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(store, value);
    }
}
