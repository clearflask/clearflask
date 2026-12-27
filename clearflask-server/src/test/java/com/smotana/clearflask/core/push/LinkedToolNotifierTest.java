// SPDX-FileCopyrightText: 2026 Matus Faro
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push;

import com.google.common.util.concurrent.Futures;
import com.smotana.clearflask.api.model.IdeaStatus;
import com.smotana.clearflask.store.CommentStore.CommentAndIndexingFuture;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaAndIndexingFuture;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.util.WebhookService;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class LinkedToolNotifierTest {

    private final LinkedToolNotifier notifier = new LinkedToolNotifier();
    private final NotificationService notificationService = mock(NotificationService.class);
    private final WebhookService webhookService = mock(WebhookService.class);
    private final Project project = mock(Project.class);
    private final UserModel user = MockModelUtil.getRandomUser();
    private final IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder()
            .authorUserId(user.getUserId()).categoryId("category").statusId("done").build();
    private final CommentModel comment = MockModelUtil.getRandomComment().toBuilder()
            .ideaId(idea.getIdeaId()).authorUserId(user.getUserId()).edited(null).build();

    @Before
    public void setup() throws Exception {
        IdeaStore ideaStore = mock(IdeaStore.class);
        UserStore userStore = mock(UserStore.class);
        inject("notificationService", notificationService);
        inject("webhookService", webhookService);
        inject("ideaStore", ideaStore);
        inject("userStore", userStore);
        when(project.getProjectId()).thenReturn("project");
        when(project.getVersionedConfigAdmin()).thenReturn(ModelUtil.createEmptyConfig("project"));
        when(project.getStatus("category", "done")).thenReturn(Optional.of(mock(IdeaStatus.class)));
        when(ideaStore.getIdea("project", idea.getIdeaId())).thenReturn(Optional.of(idea));
        when(userStore.getUser("project", user.getUserId())).thenReturn(Optional.of(user));
    }

    @Test
    public void newCommentNotifies() {
        notifier.onCommentEvent(project, Optional.of(new CommentAndIndexingFuture<>(comment, Futures.immediateFuture(null))), false);
        verify(notificationService).onCommentReply(any(), eq(idea), eq(Optional.empty()), eq(comment), eq(user));
        verify(webhookService).eventCommentNew(idea, comment, user);
    }

    @Test
    public void commentOnImportedPostOnlyFiresWebhook() {
        notifier.onCommentEvent(project, Optional.of(new CommentAndIndexingFuture<>(comment, Futures.immediateFuture(null))), true);
        verifyNoInteractions(notificationService);
        verify(webhookService).eventCommentNew(idea, comment, user);
    }

    @Test
    public void otherCommentEventsAreSilent() {
        notifier.onCommentEvent(project, Optional.empty(), false);
        notifier.onCommentEvent(project, Optional.of(new CommentAndIndexingFuture<>(
                comment.toBuilder().edited(Instant.now()).build(), Futures.immediateFuture(null))), false);
        notifier.onStatusEvent(project, Optional.empty());
        verifyNoInteractions(notificationService, webhookService);
    }

    @Test
    public void statusNotifiesAllButImportedAuthor() {
        notifier.onStatusEvent(project, Optional.of(new IdeaAndIndexingFuture(idea, Futures.immediateFuture(null))));
        verify(notificationService).onStatusOrResponseChanged(any(), eq(idea), eq(true), eq(false), eq(Optional.of(user)));
        verify(webhookService).eventPostStatusChanged(idea);
    }

    private void inject(String name, Object value) throws Exception {
        Field field = LinkedToolNotifier.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(notifier, value);
    }
}
