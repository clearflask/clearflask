// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.smotana.clearflask.api.model.IdeaCreateAdmin;
import com.smotana.clearflask.api.model.IdeaStatus;
import com.smotana.clearflask.api.model.IdeaVisibility;
import com.smotana.clearflask.api.model.IdeaWithVote;
import com.smotana.clearflask.api.model.NotifySubscribers;
import com.smotana.clearflask.api.model.VoteOption;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.web.util.WebhookService;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.JiraStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.SlackStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Sanitizer;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** Creating a private post must not announce its title to users who cannot open it. */
public class PrivatePostCreateNotificationTest {

    private static final String PROJECT_ID = "project";
    private static final String AUTHOR_ID = "author";

    private NotificationService notificationService;
    private UserStore.UserModel author;
    private ProjectStore.Project project;
    private IdeaResource resource;

    @Before
    public void setup() throws Exception {
        notificationService = mock(NotificationService.class);
        IdeaStore ideaStore = mock(IdeaStore.class);
        when(ideaStore.genIdeaId(anyString())).thenReturn("post");
        when(ideaStore.createIdea(any(IdeaStore.IdeaModel.class))).thenReturn(Futures.immediateFuture(null));
        when(ideaStore.createIdeaAndUpvote(any())).thenAnswer(i ->
                new IdeaStore.IdeaAndIndexingFuture(i.getArgument(0), Futures.immediateFuture(null)));
        ProjectStore projectStore = mock(ProjectStore.class);
        project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        when(project.getCategory("category")).thenReturn(Optional.of(
                ModelUtil.createEmptyConfig(PROJECT_ID).getConfig().getContent().getCategories().get(0)));
        when(project.getStatus("category", "status")).thenReturn(Optional.of(mock(IdeaStatus.class)));
        when(project.isVotingAllowed(any(), any(), any())).thenReturn(false);
        when(projectStore.getProject(anyString(), anyBoolean())).thenReturn(Optional.of(project));
        author = mock(UserStore.UserModel.class);
        when(author.getUserId()).thenReturn(AUTHOR_ID);
        UserStore userStore = mock(UserStore.class);
        when(userStore.getUser(PROJECT_ID, AUTHOR_ID)).thenReturn(Optional.of(author));

        resource = new IdeaResource();
        resource.securityContext = mock(ExtendedSecurityContext.class);
        when(resource.securityContext.isUserInRole(any())).thenReturn(true);
        resource.sanitizer = mock(Sanitizer.class);
        inject("notificationService", notificationService);
        inject("ideaStore", ideaStore);
        inject("projectStore", projectStore);
        inject("userStore", userStore);
        inject("billing", mock(Billing.class));
        inject("webhookService", mock(WebhookService.class));
        inject("slackStore", mock(SlackStore.class));
        inject("jiraStore", mock(JiraStore.class));
    }

    @Test
    public void privatePost_notAnnounced() {
        create(IdeaVisibility.PRIVATE);
        verifyNoInteractions(notificationService);
    }

    @Test
    public void privatePost_moderatorAuthorNotified() {
        when(author.getIsMod()).thenReturn(true);
        create(IdeaVisibility.PRIVATE);
        verify(notificationService).onPostCreatedOnBehalfOf(any(), any(), any());
        verifyNoMoreInteractions(notificationService);
    }

    @Test
    public void publicPost_announced() {
        create(null);
        verify(notificationService).onPostCreated(any(), any(), any(), any());
        verify(notificationService).onPostCreatedOnBehalfOf(any(), any(), any());
    }

    @Test
    public void voteIsReturnedOnlyToTheAuthor() {
        when(project.isVotingAllowed(any(), any(), any())).thenReturn(true);
        assertNull(create(null).getVote().getVote());
        logIn("other");
        assertNull(create(null).getVote().getVote());
        logIn(AUTHOR_ID);
        assertEquals(VoteOption.UPVOTE, create(null).getVote().getVote());
    }

    private void logIn(String userId) {
        UserStore.UserSession session = mock(UserStore.UserSession.class);
        when(session.getUserId()).thenReturn(userId);
        ExtendedSecurityContext.ExtendedPrincipal principal = mock(ExtendedSecurityContext.ExtendedPrincipal.class);
        when(principal.getAuthenticatedUserSessionOpt()).thenReturn(Optional.of(session));
        when(resource.securityContext.getUserPrincipal()).thenReturn(principal);
    }

    private IdeaWithVote create(IdeaVisibility visibility) {
        IdeaWithVote idea = resource.ideaCreateAdmin(PROJECT_ID, IdeaCreateAdmin.builder()
                .authorUserId(AUTHOR_ID)
                .title("Confidential")
                .categoryId("category")
                .statusId("status")
                .tagIds(ImmutableList.of())
                .visibility(visibility)
                .notifySubscribers(new NotifySubscribers("New post", "Confidential"))
                .build(), null);
        assertEquals("post", idea.getIdeaId());
        return idea;
    }

    private void inject(String name, Object value) throws Exception {
        Field field = IdeaResource.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
