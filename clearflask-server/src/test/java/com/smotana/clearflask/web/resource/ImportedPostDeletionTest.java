// SPDX-FileCopyrightText: 2026 Matus Faro
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.IdeaSearchAdmin;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.SearchResponse;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Sanitizer;
import org.junit.Before;
import org.junit.Test;
import org.mockito.InOrder;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.util.Optional;

import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.*;

/** Every way to delete a post on the portal must be remembered, so that integrations don't import the post again. */
public class ImportedPostDeletionTest {

    private static final String PROJECT_ID = "project";
    private static final String GITHUB_ID = "github-1-2-3";
    private static final String JIRA_ID = "jira-AB-1-cloud";

    private final IdeaResource resource = new IdeaResource();
    private final IdeaStore ideaStore = mock(IdeaStore.class);

    @Before
    public void setup() throws Exception {
        ProjectStore projectStore = mock(ProjectStore.class);
        when(projectStore.getProject(any(), anyBoolean())).thenReturn(Optional.of(mock(ProjectStore.Project.class)));
        ExtendedSecurityContext securityContext = mock(ExtendedSecurityContext.class);
        ExtendedSecurityContext.ExtendedPrincipal principal = mock(ExtendedSecurityContext.ExtendedPrincipal.class);
        UserSession session = mock(UserSession.class);
        when(session.getUserId()).thenReturn("user");
        when(securityContext.getUserPrincipal()).thenReturn(principal);
        when(principal.getAuthenticatedUserSessionOpt()).thenReturn(Optional.of(session));
        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.of("account"));
        resource.securityContext = securityContext;
        resource.sanitizer = mock(Sanitizer.class);
        inject("ideaStore", ideaStore);
        inject("commentStore", mock(CommentStore.class));
        inject("projectStore", projectStore);
        inject("billing", mock(Billing.class));
    }

    @Test
    public void deleteByAuthor() {
        when(ideaStore.getIdea(PROJECT_ID, GITHUB_ID)).thenReturn(Optional.empty());
        resource.ideaDelete(PROJECT_ID, GITHUB_ID);
        // In this order, otherwise an event in between would import the post again
        InOrder inOrder = inOrder(ideaStore);
        inOrder.verify(ideaStore).markImportedIdeasDeleted(PROJECT_ID, ImmutableSet.of(GITHUB_ID));
        inOrder.verify(ideaStore).deleteIdea(PROJECT_ID, GITHUB_ID, false);
    }

    @Test
    public void deleteByAuthorOfPostJustMerged() {
        when(ideaStore.deleteIdea(PROJECT_ID, GITHUB_ID, false)).thenThrow(new ApiException(Response.Status.CONFLICT, "expected"));
        assertThrows(ApiException.class, () -> resource.ideaDelete(PROJECT_ID, GITHUB_ID));
        verify(ideaStore).unmarkImportedIdeaDeleted(PROJECT_ID, GITHUB_ID);

        // Outcome is not known
        when(ideaStore.deleteIdea(PROJECT_ID, JIRA_ID, false)).thenThrow(new RuntimeException("expected"));
        assertThrows(RuntimeException.class, () -> resource.ideaDelete(PROJECT_ID, JIRA_ID));
        verify(ideaStore, never()).unmarkImportedIdeaDeleted(PROJECT_ID, JIRA_ID);
    }

    @Test
    public void deleteByAdmin() {
        resource.ideaDeleteAdmin(PROJECT_ID, JIRA_ID);
        InOrder inOrder = inOrder(ideaStore);
        inOrder.verify(ideaStore).markImportedIdeasDeleted(PROJECT_ID, ImmutableSet.of(JIRA_ID));
        inOrder.verify(ideaStore).deleteIdea(PROJECT_ID, JIRA_ID, true);
    }

    @Test
    public void bulkDeleteByAdmin() {
        ImmutableList<String> ideaIds = ImmutableList.of(GITHUB_ID, JIRA_ID);
        when(ideaStore.searchIdeas(any(), any(), anyBoolean(), any())).thenReturn(new SearchResponse(ideaIds, Optional.of("cursor"), 2, false));
        resource.ideaDeleteBulkAdmin(PROJECT_ID, IdeaSearchAdmin.builder().limit(10L).build());
        InOrder inOrder = inOrder(ideaStore);
        inOrder.verify(ideaStore).markImportedIdeasDeleted(PROJECT_ID, ideaIds);
        inOrder.verify(ideaStore).deleteIdeas(PROJECT_ID, ideaIds);
    }

    private void inject(String name, Object value) throws Exception {
        Field field = IdeaResource.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
