// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.core.AuthorUpdater;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.VoteStore;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Role;
import org.junit.Test;
import org.mockito.InOrder;

import javax.ws.rs.core.SecurityContext;
import java.util.Optional;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class UserDeletionTest {

    @Test
    public void deletesProfilePictureButKeepsOtherImages() throws Exception {
        UserResource resource = new UserResource();
        UserStore userStore = mock(UserStore.class);
        ContentStore contentStore = mock(ContentStore.class);
        inject(resource, "userStore", userStore);
        inject(resource, "contentStore", contentStore);
        AuthorUpdater authorUpdater = mock(AuthorUpdater.class);
        inject(resource, "authorUpdater", authorUpdater);
        resource.securityContext = mock(SecurityContext.class);
        when(resource.securityContext.isUserInRole(Role.PROJECT_ADMIN)).thenReturn(true);
        // Must not fail the deletion
        doThrow(new IllegalStateException("denied")).when(contentStore).deleteProfilePics(anyString(), any());

        resource.userDeleteAdmin("project", "user");

        verify(userStore).deleteUsers("project", ImmutableList.of("user"));
        verify(contentStore).deleteProfilePics("project", ImmutableList.of("user"));
        verifyNoMoreInteractions(contentStore);
        verify(authorUpdater).onUsersDeleted("project", ImmutableList.of("user"));
    }

    @Test
    public void deletingYourselfAsAdminTakesBackVotes() throws Exception {
        UserResource resource = new UserResource();
        UserStore userStore = mock(UserStore.class);
        ProjectStore projectStore = mock(ProjectStore.class);
        VoteStore voteStore = mock(VoteStore.class);
        IdeaStore ideaStore = mock(IdeaStore.class);
        inject(resource, "userStore", userStore);
        inject(resource, "contentStore", mock(ContentStore.class));
        inject(resource, "projectStore", projectStore);
        inject(resource, "voteStore", voteStore);
        inject(resource, "ideaStore", ideaStore);
        inject(resource, "authorUpdater", mock(AuthorUpdater.class));
        UserStore.UserSession session = mock(UserStore.UserSession.class);
        when(session.getUserId()).thenReturn("user");
        resource.securityContext = mock(SecurityContext.class);
        when(resource.securityContext.isUserInRole(Role.PROJECT_ADMIN)).thenReturn(true);
        ExtendedSecurityContext.ExtendedPrincipal principal = mock(ExtendedSecurityContext.ExtendedPrincipal.class);
        when(principal.getAuthenticatedUserSessionOpt()).thenReturn(Optional.of(session));
        when(resource.securityContext.getUserPrincipal()).thenReturn(principal);
        VoteStore.VoteModel vote = mock(VoteStore.VoteModel.class);
        when(vote.getTargetId()).thenReturn("post");
        when(voteStore.voteListByUser("project", "user", Optional.empty()))
                .thenReturn(new VoteStore.ListResponse<>(ImmutableList.of(vote), Optional.empty()));
        when(voteStore.expressListByUser("project", "user", Optional.empty()))
                .thenReturn(new VoteStore.ListResponse<>(ImmutableList.of(), Optional.empty()));
        when(voteStore.fundListByUser("project", "user", Optional.empty()))
                .thenReturn(new VoteStore.ListResponse<>(ImmutableList.of(), Optional.empty()));
        IdeaStore.IdeaModel idea = mock(IdeaStore.IdeaModel.class);
        when(idea.getIdeaId()).thenReturn("post");
        when(ideaStore.getIdea("project", "post")).thenReturn(Optional.of(idea));

        resource.userDeleteAdmin("project", "user");

        InOrder inOrder = inOrder(ideaStore, userStore);
        inOrder.verify(ideaStore).voteIdea("project", "post", "user", VoteStore.VoteValue.None);
        inOrder.verify(userStore).deleteUsers("project", ImmutableList.of("user"));
    }
}
