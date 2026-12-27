// SPDX-FileCopyrightText: 2026 Matus Faro
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.jira;

import com.google.common.util.concurrent.ListeningExecutorService;
import com.smotana.clearflask.api.model.IdeaVisibility;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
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
        when(ideaStore.isContentSyncedOutward(any(), any())).thenCallRealMethod();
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

    @Test
    public void contentOfPostWithHiddenStatusIsNotSyncedOutward() throws Exception {
        IdeaModel imported = MockModelUtil.getRandomIdea().toBuilder().ideaId("jira-AB-1-cloud").visibility(null).categoryId("category").statusId("hidden").build();
        when(project.isStatusHidden("category", "hidden")).thenReturn(true);
        assertEquals(Optional.empty(), store.cfCommentCreatedAsync(project, imported, MockModelUtil.getRandomComment(), MockModelUtil.getRandomUser()).get());
        assertEquals(Optional.empty(), store.cfStatusAndOrResponseChangedAsync(project, imported, false, true).get());
        assertEquals(Optional.empty(), store.cfPostCreatedAsync(project, imported.toBuilder().ideaId("post").build(), MockModelUtil.getRandomUser()).get());
        verifyNoInteractions(executor);

        // The issue still follows the status
        com.smotana.clearflask.api.model.JiraStatusSync statusSync = mock(com.smotana.clearflask.api.model.JiraStatusSync.class);
        when(statusSync.getStatusMap()).thenReturn(java.util.Map.of("hidden", "Done"));
        com.smotana.clearflask.api.model.Jira jira = project.getVersionedConfigAdmin().getConfig().getJira();
        when(jira.getStatusSync()).thenReturn(statusSync);
        store.cfStatusAndOrResponseChangedAsync(project, imported, true, false);
        verify(executor).submit(any(Callable.class));
    }

    private void inject(String name, Object value) throws Exception {
        Field field = JiraStoreImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(store, value);
    }
}
