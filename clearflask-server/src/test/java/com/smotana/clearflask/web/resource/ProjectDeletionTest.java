// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.DraftStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.VoteStore;
import com.smotana.clearflask.web.ApiException;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InOrder;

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

        ProjectStore.ProjectModel model = mock(ProjectStore.ProjectModel.class);
        when(model.getAdminsAccountIds()).thenReturn(ImmutableSet.of("teammate"));
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getAccountId()).thenReturn("owner");
        when(project.getModel()).thenReturn(model);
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
}
