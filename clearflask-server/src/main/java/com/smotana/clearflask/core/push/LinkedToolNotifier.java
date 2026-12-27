// SPDX-FileCopyrightText: 2026 Matus Faro
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.smotana.clearflask.store.CommentStore.CommentAndIndexingFuture;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaAndIndexingFuture;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.web.util.WebhookService;
import lombok.extern.slf4j.Slf4j;

import java.util.Optional;

/**
 * Notifies of changes made in a linked tool, such as GitHub or Slack, the same way as if they were made on the portal.
 * The author of a post that was imported from the very same tool is left out, the tool already notifies its own users.
 */
@Slf4j
@Singleton
public class LinkedToolNotifier {

    @Inject
    private NotificationService notificationService;
    @Inject
    private WebhookService webhookService;
    @Inject
    private IdeaStore ideaStore;
    @Inject
    private UserStore userStore;

    /** @param resultOpt Outcome of processing an event, ignored unless it added a comment */
    public void onCommentEvent(Project project, Optional<CommentAndIndexingFuture<?>> resultOpt, boolean isPostFromTool) {
        try {
            Optional<CommentModel> commentOpt = resultOpt.<CommentModel>map(CommentAndIndexingFuture::getCommentModel)
                    .filter(comment -> comment.getEdited() == null && !comment.isDeleted());
            if (commentOpt.isEmpty()) {
                return;
            }
            CommentModel comment = commentOpt.get();
            Optional<IdeaModel> ideaOpt = ideaStore.getIdea(project.getProjectId(), comment.getIdeaId());
            Optional<UserModel> authorOpt = userStore.getUser(project.getProjectId(), comment.getAuthorUserId());
            if (ideaOpt.isEmpty() || authorOpt.isEmpty()) {
                return;
            }
            if (!isPostFromTool) {
                notificationService.onCommentReply(
                        project.getVersionedConfigAdmin().getConfig(),
                        ideaOpt.get(),
                        Optional.empty(),
                        comment,
                        authorOpt.get());
            }
            webhookService.eventCommentNew(ideaOpt.get(), comment, authorOpt.get());
        } catch (Exception ex) {
            log.warn("Failed to notify of a comment from a linked tool, projectId {}", project.getProjectId(), ex);
        }
    }

    /** @param resultOpt Outcome of processing an event that changed the status of a post imported from the tool */
    public void onStatusEvent(Project project, Optional<IdeaAndIndexingFuture> resultOpt) {
        try {
            if (resultOpt.isEmpty()) {
                return;
            }
            IdeaModel idea = resultOpt.get().getIdea();
            if (idea.getStatusId() == null || project.getStatus(idea.getCategoryId(), idea.getStatusId()).isEmpty()) {
                return;
            }
            notificationService.onStatusOrResponseChanged(
                    project.getVersionedConfigAdmin().getConfig(),
                    idea,
                    true,
                    false,
                    userStore.getUser(project.getProjectId(), idea.getAuthorUserId()));
            webhookService.eventPostStatusChanged(idea);
        } catch (Exception ex) {
            log.warn("Failed to notify of a status from a linked tool, projectId {}", project.getProjectId(), ex);
        }
    }
}
