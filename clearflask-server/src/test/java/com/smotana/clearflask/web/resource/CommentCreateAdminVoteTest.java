// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.smotana.clearflask.api.model.CommentCreateAdmin;
import com.smotana.clearflask.api.model.VoteOption;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.GitHubStore;
import com.smotana.clearflask.store.GitLabStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.JiraStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.SlackStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.util.DeletedCommentIds;
import com.smotana.clearflask.web.util.WebhookService;
import org.junit.Before;
import org.junit.Test;

import java.util.Optional;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class CommentCreateAdminVoteTest {

    private CommentResource resource;

    @Before
    public void setup() throws Exception {
        UserStore.UserModel author = mock(UserStore.UserModel.class);
        when(author.getUserId()).thenReturn("author");
        UserStore userStore = mock(UserStore.class);
        when(userStore.getUser("project", "author")).thenReturn(Optional.of(author));
        ProjectStore projectStore = mock(ProjectStore.class);
        when(projectStore.getProject(anyString(), anyBoolean()))
                .thenReturn(Optional.of(mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS)));
        IdeaStore ideaStore = mock(IdeaStore.class);
        when(ideaStore.getIdea("project", "post")).thenReturn(Optional.of(mock(IdeaStore.IdeaModel.class)));
        CommentStore commentStore = mock(CommentStore.class);
        when(commentStore.genCommentId()).thenReturn("comment");
        when(commentStore.createCommentAndUpvote(any())).thenAnswer(i -> {
            CommentStore.CommentModel comment = i.getArgument(0);
            CommentStore.CommentAndIndexingFuture result = mock(CommentStore.CommentAndIndexingFuture.class);
            when(result.getCommentModel()).thenReturn(comment);
            return result;
        });

        resource = new CommentResource();
        resource.securityContext = mock(ExtendedSecurityContext.class);
        resource.sanitizer = mock(Sanitizer.class);
        when(resource.sanitizer.content(any())).thenReturn("content");
        inject(resource, "userStore", userStore);
        inject(resource, "projectStore", projectStore);
        inject(resource, "ideaStore", ideaStore);
        inject(resource, "commentStore", commentStore);
        inject(resource, "deletedCommentIds", new DeletedCommentIds(commentStore, mock(ServerSecret.class)));
        inject(resource, "notificationService", mock(NotificationService.class));
        inject(resource, "billing", mock(Billing.class));
        inject(resource, "webhookService", mock(WebhookService.class));
        inject(resource, "gitHubStore", mock(GitHubStore.class));
        inject(resource, "gitLabStore", mock(GitLabStore.class));
        inject(resource, "jiraStore", mock(JiraStore.class));
        inject(resource, "slackStore", mock(SlackStore.class));
    }

    @Test
    public void voteIsReturnedOnlyToTheAuthor() {
        assertNull(create());
        logIn("other");
        assertNull(create());
        logIn("author");
        assertEquals(VoteOption.UPVOTE, create());
    }

    private VoteOption create() {
        return resource.commentCreateAdmin("project", "post", CommentCreateAdmin.builder()
                .authorUserId("author")
                .content("content")
                .build()).getVote();
    }

    private void logIn(String userId) {
        UserStore.UserSession session = mock(UserStore.UserSession.class);
        when(session.getUserId()).thenReturn(userId);
        ExtendedSecurityContext.ExtendedPrincipal principal = mock(ExtendedSecurityContext.ExtendedPrincipal.class);
        when(principal.getAuthenticatedUserSessionOpt()).thenReturn(Optional.of(session));
        when(resource.securityContext.getUserPrincipal()).thenReturn(principal);
    }
}
