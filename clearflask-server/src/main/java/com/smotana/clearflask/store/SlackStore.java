// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.util.concurrent.ListenableFuture;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.SlackChannelLink;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore.IdeaAndIndexingFuture;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.CommentStore.CommentAndIndexingFuture;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore.UserModel;
import io.dataspray.singletable.DynamoTable;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NonNull;
import lombok.Value;

import java.util.List;
import java.util.Optional;

import static io.dataspray.singletable.TableType.Gsi;
import static io.dataspray.singletable.TableType.Primary;

/**
 * Handles two-way synchronization between ClearFlask and Slack.
 * <p>
 * Outbound (ClearFlask → Slack):
 * - New posts → Slack channel messages
 * - New comments → Slack thread replies
 * - Post status changes → Slack message updates, or thread replies for posts created from a Slack message
 * - Admin responses → Slack thread replies
 * <p>
 * Inbound (Slack → ClearFlask):
 * - New channel messages → ClearFlask posts
 * - Thread replies → ClearFlask comments
 * - Message edits → Post/comment updates
 * - Message deletions → Post/comment deletions
 */
public interface SlackStore {

    // ===== Configuration =====

    /**
     * Exchange OAuth code for Slack workspace access.
     * Stores the authorization (including the access token) server-side keyed by projectId,
     * and returns available workspace info and channels. The access token is intentionally
     * NOT included in the returned info — it never leaves the backend.
     *
     * @param accountId The account ID connecting the workspace
     * @param projectId The project the workspace will be associated with
     * @param code OAuth authorization code from Slack
     * @return Workspace information including teamId, teamName, and available channels
     */
    SlackWorkspaceInfo getWorkspaceInfoForUser(String accountId, String projectId, String code);

    /**
     * Get the server-side stored Slack access token for a project, if any.
     * Falls back to the legacy {@code config.slack.accessToken} for projects that
     * have not been migrated to the {@link SlackAuth} table yet.
     */
    Optional<String> getAccessTokenForProject(Project project);

    /**
     * Get available Slack channels that can be linked. A private channel is only included if it is already linked or if
     * whoever authorized the workspace is known to be a member.
     */
    List<SlackChannel> getAvailableChannels(String projectId);

    /**
     * Projects that events of a Slack team are routed to, all that have it configured and are authorized for it. Each one
     * only imports from the channels it links.
     */
    List<Project> getAuthorizedProjects(String teamId);

    /**
     * Whether the project's configured workspace is the given one and the project holds an authorization for it.
     * The {@code teamId} in the project config is user-editable and proves nothing by itself.
     */
    boolean isAuthorizedForTeam(Project project, String teamId);

    /**
     * Reject a config linking a workspace the project was not recently authorized for via OAuth, or newly linking a
     * private channel that whoever authorized it is not a member of. Has no side effects on the linked workspace.
     */
    void validateConfig(Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin);

    /**
     * Perform post-config-save actions for Slack integration, including routing of inbound events.
     * This is called AFTER the config is saved to the database, so webhook events can be properly handled.
     */
    void postConfigSaveActions(Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin);

    /**
     * Remove Slack integration from a project.
     */
    void removeIntegration(String projectId);

    // ===== Inbound: Slack → ClearFlask (Webhook handlers) =====

    /**
     * Handle new message in a linked Slack channel.
     * Creates a new ClearFlask post if syncSlackToPosts is enabled.
     */
    Optional<IdeaAndIndexingFuture> slackMessageCreated(Project project, SlackMessageEvent event);

    /**
     * Handle thread reply in Slack.
     * Creates a ClearFlask comment if syncRepliesToComments is enabled.
     */
    Optional<CommentAndIndexingFuture<?>> slackReplyCreated(Project project, SlackMessageEvent event);

    /**
     * Handle message edited in Slack.
     * Updates the corresponding post or comment.
     */
    void slackMessageEdited(Project project, SlackMessageEvent event);

    /**
     * Handle message deleted in Slack.
     * Marks the corresponding post or comment as deleted.
     */
    void slackMessageDeleted(Project project, SlackMessageEvent event);

    // ===== Outbound: ClearFlask → Slack (Async) =====

    /**
     * Post created in ClearFlask → send message to Slack channel.
     * Only sends if syncPostsToSlack is enabled for the category's channel link.
     */
    ListenableFuture<Optional<SlackMessageResult>> cfPostCreatedAsync(Project project, IdeaModel idea, UserModel author);

    /**
     * Comment created in ClearFlask → send thread reply to Slack.
     * Only sends if syncCommentsToReplies is enabled for the category's channel link.
     */
    ListenableFuture<Optional<SlackMessageResult>> cfCommentCreatedAsync(Project project, IdeaModel idea, CommentModel comment, UserModel author);

    /**
     * Comment updated in ClearFlask → update Slack message or post new reply.
     * If we have the mapping, updates the Slack message. Otherwise posts a new reply saying the comment was updated.
     * Only updates if syncCommentsToReplies is enabled for the category's channel link.
     */
    ListenableFuture<Optional<SlackMessageResult>> cfCommentUpdatedAsync(Project project, IdeaModel idea, CommentModel comment, UserModel author);

    /**
     * Post status changed → update Slack message, or reply to it if it was written by someone else.
     * Only updates if syncStatusUpdates is enabled for the category's channel link.
     *
     * @param suppressNotifications Do not reply, since Slack notifies everyone in the thread
     */
    ListenableFuture<Optional<SlackMessageResult>> cfPostStatusChangedAsync(Project project, IdeaModel idea, boolean suppressNotifications);

    /**
     * Admin response added → post as thread reply in Slack.
     * Only sends if syncResponseUpdates is enabled for the category's channel link.
     */
    ListenableFuture<Optional<SlackMessageResult>> cfResponseChangedAsync(Project project, IdeaModel idea);

    // ===== Models =====

    @Value
    @Builder
    class SlackWorkspaceInfo {
        @NonNull
        String teamId;
        @NonNull
        String teamName;
        @NonNull
        String botUserId;
        @NonNull
        List<SlackChannel> channels;
        /** Channel picked by the user during OAuth, if any. */
        String selectedChannelId;
        String selectedChannelName;
    }

    @Value
    class SlackChannel {
        String channelId;
        String channelName;
        boolean isPrivate;
        boolean isMember;
    }

    @Value
    class SlackMessageEvent {
        String teamId;
        String channelId;
        String userId;           // Slack user ID
        String messageTs;        // Message timestamp (unique ID)
        String threadTs;         // Thread timestamp (null for top-level messages)
        String text;             // Message text
        String eventType;        // message, message_changed, message_deleted
        String subtype;          // null for regular messages, bot_message, etc.
    }

    @Value
    class SlackMessageResult {
        String channelId;
        String messageTs;
        String threadTs;
    }

    /**
     * Mapping between Slack messages and ClearFlask posts.
     * Enables bidirectional sync by tracking which Slack message corresponds to which post.
     */
    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "projectId", rangePrefix = "slackMsg", rangeKeys = {"channelId", "messageTs"})
    @DynamoTable(type = Gsi, indexNumber = 1, partitionKeys = "projectId", rangePrefix = "slackMsgByPost", rangeKeys = "postId")
    class SlackMessageMapping {
        @NonNull
        String projectId;

        @NonNull
        String channelId;

        @NonNull
        String messageTs;

        @NonNull
        String postId;

        @NonNull
        String teamId;

        @NonNull
        Long createdEpochMs;

        Long lastSyncedEpochMs;
    }

    /**
     * Mapping between Slack thread replies and ClearFlask comments.
     */
    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "projectId", rangePrefix = "slackReply", rangeKeys = {"channelId", "threadTs", "messageTs"})
    @DynamoTable(type = Gsi, indexNumber = 1, partitionKeys = "projectId", rangePrefix = "slackReplyByComment", rangeKeys = "commentId")
    class SlackCommentMapping {
        @NonNull
        String projectId;

        @NonNull
        String channelId;

        @NonNull
        String threadTs;

        @NonNull
        String messageTs;

        @NonNull
        String postId;

        @NonNull
        String commentId;

        @NonNull
        String teamId;

        @NonNull
        Long createdEpochMs;
    }

    /**
     * The first ClearFlask project of a Slack team ID. Before {@link SlackTeamProjectMapping} it was the only one to
     * receive events.
     */
    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "teamId", rangePrefix = "slackTeam")
    @DynamoTable(type = Gsi, indexNumber = 1, partitionKeys = "accountId", rangePrefix = "slackTeamByAccount", rangeKeys = "projectId")
    class SlackTeamMapping {
        @NonNull
        String teamId;

        @NonNull
        String accountId;

        @NonNull
        String projectId;

        @NonNull
        Long updatedEpochMs;

        /** Whether projects connected before {@link SlackTeamProjectMapping} existed have been added to it. */
        Boolean allProjectsMapped;
    }

    /**
     * Mapping between Slack team ID and all ClearFlask projects that have it configured.
     * Used to quickly look up which projects a webhook event belongs to without scanning all projects.
     * Does not mean that the project is authorized, see {@link #isAuthorizedForTeam}.
     */
    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "teamId", rangePrefix = "slackTeamProject", rangeKeys = "projectId")
    class SlackTeamProjectMapping {
        @NonNull
        String teamId;

        @NonNull
        String projectId;

        @NonNull
        Long updatedEpochMs;
    }

    /**
     * Server-side storage of the Slack OAuth access token.
     * <p>
     * The token is stored exclusively on the server (never returned to the client) and is
     * keyed by projectId. Previously the token was stored in the user-editable
     * {@code config.slack.accessToken} property, which round-tripped the bot token through
     * the browser during OAuth setup; this table replaces that storage path.
     */
    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "projectId", rangePrefix = "slackAuth")
    class SlackAuth {
        @NonNull
        String projectId;

        @NonNull
        String accountId;

        @NonNull
        String teamId;

        @NonNull
        String accessToken;

        @NonNull
        String botUserId;

        @NonNull
        Long updatedEpochMs;

        /** Slack user that authorized the app. Unknown for older authorizations. */
        String authedUserId;

        /** Channel picked during OAuth, Slack only offers those the user has access to. */
        String selectedChannelId;
    }

    /**
     * Authorization of another workspace than the one the project is connected to. Kept aside until a config with that
     * workspace is published, so that an abandoned change does not break the existing connection.
     */
    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "projectId", rangePrefix = "slackPendingAuth")
    class SlackPendingAuth {
        @NonNull
        String projectId;

        @NonNull
        String accountId;

        @NonNull
        String teamId;

        @NonNull
        String accessToken;

        @NonNull
        String botUserId;

        @NonNull
        Long updatedEpochMs;

        String authedUserId;

        String selectedChannelId;

        public SlackPendingAuth(SlackAuth auth) {
            this(auth.getProjectId(), auth.getAccountId(), auth.getTeamId(), auth.getAccessToken(), auth.getBotUserId(),
                    auth.getUpdatedEpochMs(), auth.getAuthedUserId(), auth.getSelectedChannelId());
        }

        public SlackAuth toAuth() {
            return new SlackAuth(projectId, accountId, teamId, accessToken, botUserId, updatedEpochMs, authedUserId, selectedChannelId);
        }
    }
}
