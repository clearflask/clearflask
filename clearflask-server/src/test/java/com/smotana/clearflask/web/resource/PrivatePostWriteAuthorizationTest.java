// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.CommentCreate;
import com.smotana.clearflask.api.model.CommentUpdate;
import com.smotana.clearflask.api.model.CommentVoteUpdate;
import com.smotana.clearflask.api.model.IdeaVisibility;
import com.smotana.clearflask.api.model.IdeaVoteUpdate;
import com.smotana.clearflask.api.model.VoteOption;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.security.Sanitizer;
import org.junit.Before;
import org.junit.Test;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * User-facing endpoints that act on a post by id must treat a Private post as non-existent for anyone who is not
 * a project admin or moderator: no side effects and nothing about the post in the response.
 */
public class PrivatePostWriteAuthorizationTest {

    private static final String PROJECT_ID = "project";
    private static final String PRIVATE_ID = "secret";
    private static final String PUBLIC_ID = "public";
    private static final String USER_ID = "ordinary-user";

    private IdeaStore ideaStore;
    private CommentStore commentStore;
    private ProjectStore projectStore;
    private UserStore userStore;
    private ExtendedSecurityContext securityContext;

    @Before
    public void setup() {
        ideaStore = mock(IdeaStore.class);
        commentStore = mock(CommentStore.class);
        projectStore = mock(ProjectStore.class);
        userStore = mock(UserStore.class);
        securityContext = mock(ExtendedSecurityContext.class);

        ExtendedSecurityContext.ExtendedPrincipal principal = mock(ExtendedSecurityContext.ExtendedPrincipal.class);
        UserStore.UserSession session = mock(UserStore.UserSession.class);
        when(securityContext.getUserPrincipal()).thenReturn(principal);
        when(securityContext.isUserInRole(Role.PROJECT_USER)).thenReturn(true);
        when(principal.getAuthenticatedUserSessionOpt()).thenReturn(Optional.of(session));
        when(session.getUserId()).thenReturn(USER_ID);

        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        when(projectStore.getProject(anyString(), anyBoolean())).thenReturn(Optional.of(project));
        UserStore.UserModel user = mock(UserStore.UserModel.class);
        when(userStore.getUser(PROJECT_ID, USER_ID)).thenReturn(Optional.of(user));

        IdeaStore.IdeaModel privatePost = post(PRIVATE_ID, IdeaVisibility.PRIVATE);
        IdeaStore.IdeaModel publicPost = post(PUBLIC_ID, IdeaVisibility.PUBLIC);
        when(ideaStore.getIdea(PROJECT_ID, PRIVATE_ID)).thenReturn(Optional.of(privatePost));
        when(ideaStore.getIdea(PROJECT_ID, PUBLIC_ID)).thenReturn(Optional.of(publicPost));
        when(ideaStore.getIdeas(any(), any())).thenReturn(ImmutableMap.of(
                PRIVATE_ID, privatePost,
                PUBLIC_ID, publicPost));
    }

    @Test
    public void ideaVoteUpdate_emptyUpdateOnPrivatePost_notFound() throws Exception {
        VoteResource resource = init(new VoteResource());
        assertNotFound(() -> resource.ideaVoteUpdate(PROJECT_ID, PRIVATE_ID, new IdeaVoteUpdate(null, null, null)));
        verify(ideaStore, never()).voteIdea(anyString(), anyString(), anyString(), any());
    }

    @Test
    public void ideaVoteUpdate_voteOnPrivatePost_notFound() throws Exception {
        VoteResource resource = init(new VoteResource());
        assertNotFound(() -> resource.ideaVoteUpdate(PROJECT_ID, PRIVATE_ID, IdeaVoteUpdate.builder().vote(VoteOption.UPVOTE).build()));
        verify(ideaStore, never()).voteIdea(anyString(), anyString(), anyString(), any());
    }

    @Test
    public void commentVoteUpdate_onPrivatePost_notFound() throws Exception {
        VoteResource resource = init(new VoteResource());
        assertNotFound(() -> resource.commentVoteUpdate(PROJECT_ID, PRIVATE_ID, "comment", new CommentVoteUpdate(VoteOption.UPVOTE)));
        verifyNoInteractions(commentStore);
    }

    @Test
    public void commentCreate_onPrivatePost_notFound() throws Exception {
        CommentResource resource = init(new CommentResource());
        assertNotFound(() -> resource.commentCreate(PROJECT_ID, PRIVATE_ID, new CommentCreate(null, "hello", null)));
        verifyNoInteractions(commentStore);
    }

    @Test
    public void commentCreate_mergedPostIdPointingAtPrivatePost_notFound() throws Exception {
        CommentResource resource = init(new CommentResource());
        assertNotFound(() -> resource.commentCreate(PROJECT_ID, PUBLIC_ID, new CommentCreate(null, "hello", PRIVATE_ID)));
        verifyNoInteractions(commentStore);
    }

    @Test
    public void commentUpdate_onPrivatePost_notFound() throws Exception {
        CommentResource resource = init(new CommentResource());
        assertNotFound(() -> resource.commentUpdate(PROJECT_ID, PRIVATE_ID, "comment", new CommentUpdate("edited")));
        verifyNoInteractions(commentStore);
    }

    @Test
    public void commentDelete_onPrivatePost_notFound() throws Exception {
        CommentResource resource = init(new CommentResource());
        assertNotFound(() -> resource.commentDelete(PROJECT_ID, PRIVATE_ID, "comment"));
        verifyNoInteractions(commentStore);
    }

    @Test
    public void ideaMerge_intoPrivatePost_notFound() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        assertNotFound(() -> resource.ideaMerge(PROJECT_ID, PUBLIC_ID, PRIVATE_ID));
        verify(ideaStore, never()).mergeIdeas(anyString(), anyString(), anyString(), anyBoolean(), any());
    }

    @Test
    public void ideaMerge_privatePostIntoPublic_notFound() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        assertNotFound(() -> resource.ideaMerge(PROJECT_ID, PRIVATE_ID, PUBLIC_ID));
        verify(ideaStore, never()).mergeIdeas(anyString(), anyString(), anyString(), anyBoolean(), any());
    }

    @Test
    public void ideaDelete_privatePost_notFound() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        assertNotFound(() -> resource.ideaDelete(PROJECT_ID, PRIVATE_ID));
        verify(ideaStore, never()).deleteIdea(anyString(), anyString(), anyBoolean());
        verifyNoInteractions(commentStore);
    }

    private <T extends AbstractResource> T init(T resource) throws Exception {
        resource.securityContext = securityContext;
        resource.sanitizer = mock(Sanitizer.class);
        injectIfPresent(resource, "ideaStore", ideaStore);
        injectIfPresent(resource, "commentStore", commentStore);
        injectIfPresent(resource, "projectStore", projectStore);
        injectIfPresent(resource, "userStore", userStore);
        return resource;
    }

    private static void injectIfPresent(Object target, String name, Object value) throws Exception {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
            }
        }
    }

    private static void assertNotFound(Runnable call) {
        try {
            call.run();
            fail("Expected private post to be reported as not found");
        } catch (ApiException ex) {
            assertEquals(Response.Status.NOT_FOUND, ex.getStatus());
        }
    }

    private static IdeaStore.IdeaModel post(String ideaId, IdeaVisibility visibility) {
        return IdeaStore.IdeaModel.builder()
                .projectId(PROJECT_ID)
                .ideaId(ideaId)
                .authorUserId("author")
                .created(Instant.now())
                .title("Confidential roadmap")
                .description("Secret description")
                .categoryId("category")
                .tagIds(ImmutableSet.of())
                .linkedToPostIds(ImmutableSet.of())
                .linkedFromPostIds(ImmutableSet.of())
                .mergedPostIds(ImmutableSet.of())
                .visibility(visibility)
                .build();
    }
}
