// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.base.Charsets;
import com.google.common.collect.ImmutableSet;
import com.google.common.hash.Hashing;
import com.google.common.io.BaseEncoding;
import com.google.common.util.concurrent.ListenableFuture;
import com.smotana.clearflask.api.model.AvailableJiraProjects;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.store.CommentStore.CommentAndIndexingFuture;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore.IdeaAndIndexingFuture;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraComment;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraIssue;
import io.dataspray.singletable.DynamoTable;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NonNull;
import lombok.Value;

import java.util.Optional;

import static com.smotana.clearflask.store.mysql.DefaultMysqlProvider.ID_MAX_LENGTH;
import static io.dataspray.singletable.TableType.Primary;

/**
 * Store interface for Jira integration, following the same patterns as GitHubStore.
 * Provides two-way sync between ClearFlask posts and Jira issues.
 */
public interface JiraStore {

    /**
     * Get available Jira projects for a user after OAuth authorization.
     *
     * @param accountId ClearFlask account ID
     * @param code      OAuth authorization code
     * @return List of available Jira projects the user can link
     */
    AvailableJiraProjects getProjectsForUser(String accountId, String code);

    /**
     * Get available issue types for a Jira project.
     *
     * @param accountId  ClearFlask account ID
     * @param cloudId    Jira Cloud instance ID
     * @param projectKey Jira project key
     * @return List of available issue types
     */
    com.smotana.clearflask.api.model.JiraIssueTypesResponse getIssueTypesForProject(String accountId, String cloudId, String projectKey);

    /**
     * Get available statuses for a Jira project.
     *
     * @param accountId  ClearFlask account ID
     * @param cloudId    Jira Cloud instance ID
     * @param projectKey Jira project key
     * @return List of available statuses
     */
    com.smotana.clearflask.api.model.JiraStatusesResponse getStatusesForProject(String accountId, String cloudId, String projectKey);

    /**
     * Set up or update the Jira integration configuration for a project.
     * This will register webhooks and store authorization.
     *
     * @param accountId      ClearFlask account ID
     * @param configPrevious Previous configuration (if updating)
     * @param configAdmin    New configuration
     */
    void setupConfigJiraIntegration(String accountId, Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin);

    /**
     * Remove Jira integration configuration for a project.
     *
     * @param projectId ClearFlask project ID
     */
    void removeIntegrationConfig(String projectId);

    /**
     * Remove the webhook registered with Jira. If Jira cannot be reached or no valid authorization is left, the
     * webhook is remembered so that removing it can be retried on its next event or when connecting again.
     *
     * @param projectId      ClearFlask project ID
     * @param cloudId        Jira Cloud instance ID
     * @param jiraProjectKey Jira project key
     */
    void removeIntegrationWebhook(String projectId, String cloudId, String jiraProjectKey);

    /**
     * Restores or extends webhooks of the given projects where needed, after the account authorized again. Projects not
     * linked with Jira are ignored.
     *
     * @param accountId          Account that authorized again
     * @param projectIds         Projects of the account
     * @param chosenProjectIdOpt Project whose link shall use the authorization of this account from now on
     */
    void renewWebhooksAsync(String accountId, ImmutableSet<String> projectIds, Optional<String> chosenProjectIdOpt);

    // ==================== Jira → ClearFlask (webhook handlers) ====================

    /**
     * Handle Jira issue webhook event (created, updated, deleted).
     *
     * @param project ClearFlask project
     * @param event   Jira issue event payload
     * @return Created/updated idea if applicable
     */
    Optional<IdeaAndIndexingFuture> jiraIssueEvent(Project project, JiraIssueEvent event);

    /**
     * Handle Jira comment webhook event (created, updated, deleted).
     *
     * @param project ClearFlask project
     * @param event   Jira comment event payload
     * @return Created/updated comment if applicable
     */
    Optional<CommentAndIndexingFuture<?>> jiraCommentEvent(Project project, JiraCommentEvent event);

    // ==================== ClearFlask → Jira ====================

    /**
     * Sync a newly created ClearFlask post to Jira (create issue).
     *
     * @param project ClearFlask project
     * @param idea    The created idea/post
     * @param user    User who created the post
     * @return Future containing the created Jira issue
     */
    ListenableFuture<Optional<JiraIssue>> cfPostCreatedAsync(Project project, IdeaModel idea, UserModel user);

    /**
     * Sync a ClearFlask comment to Jira.
     *
     * @param project ClearFlask project
     * @param idea    The parent idea/post
     * @param comment The created comment
     * @param user    User who created the comment
     * @return Future containing the created Jira comment
     */
    ListenableFuture<Optional<JiraComment>> cfCommentCreatedAsync(Project project, IdeaModel idea, CommentModel comment, UserModel user);

    /**
     * Sync status and/or response changes to Jira.
     *
     * @param project         ClearFlask project
     * @param idea            The idea with changes
     * @param statusChanged   Whether status was changed
     * @param responseChanged Whether response was changed
     * @return Future containing the sync result
     */
    ListenableFuture<Optional<JiraStatusAndOrResponse>> cfStatusAndOrResponseChangedAsync(Project project, IdeaModel idea, boolean statusChanged, boolean responseChanged);

    // ==================== Helper methods ====================

    /**
     * Generate a deterministic ClearFlask idea ID for a Jira issue.
     * Format: "jira-{issueKey}-{cloudId}", with a shortened cloudId if the ID would not fit in the search index
     *
     * @param issueKey Jira issue key (e.g., "PROJ-123")
     * @param cloudId  Jira Cloud instance ID
     * @return Deterministic idea ID
     */
    default String genDeterministicIdeaIdForJiraIssue(String issueKey, String cloudId) {
        String ideaId = genFullIdeaIdForJiraIssue(issueKey, cloudId);
        if (ideaId.length() <= ID_MAX_LENGTH) {
            return ideaId;
        }
        return "jira-" + issueKey + "-" + BaseEncoding.base64Url().omitPadding().encode(
                Hashing.murmur3_128().hashString(cloudId, Charsets.UTF_8).asBytes());
    }

    /**
     * @return ID of the post of a Jira issue, which for posts imported earlier may differ from
     * {@link #genDeterministicIdeaIdForJiraIssue}
     */
    String getIdeaIdForJiraIssue(String projectId, String issueKey, String cloudId);

    /**
     * Used to be the format for all issues.
     */
    default String genFullIdeaIdForJiraIssue(String issueKey, String cloudId) {
        return "jira-" + issueKey + "-" + cloudId;
    }

    /**
     * Generate a deterministic ClearFlask comment ID for a Jira comment.
     * Format: "jira-{commentId}-{cloudId}"
     *
     * @param commentId Jira comment ID
     * @param cloudId   Jira Cloud instance ID
     * @return Deterministic comment ID
     */
    default String genDeterministicCommentIdForJiraComment(String commentId, String cloudId) {
        return "jira-" + commentId + "-" + cloudId;
    }

    // ==================== Event classes ====================

    @Value
    @Builder
    class JiraIssueEvent {
        @NonNull String webhookEvent;  // jira:issue_created, jira:issue_updated, jira:issue_deleted
        @NonNull String issueKey;
        @NonNull String issueId;
        String summary;
        String description;  // JSON, either in ADF format or a string. JSON null if it was removed.
        String status;
        ImmutableSet<String> changedFields;  // Set if updated, null if the payload does not tell
        String issueType;
        String priority;
        String reporterAccountId;
        String reporterDisplayName;
        String reporterEmail;
        String issueUrl;
        boolean restricted;  // Issue has a security level
    }

    @Value
    @Builder(toBuilder = true)
    class JiraCommentEvent {
        @NonNull String webhookEvent;  // comment_created, comment_updated, comment_deleted
        @NonNull String issueKey;
        @NonNull String commentId;
        String body;  // JSON, either in ADF format or a string
        String authorAccountId;
        String authorDisplayName;
        String authorEmail;
        boolean restricted;  // Comment is not visible to everyone
        Boolean issueRestricted;  // Issue has a security level, null if the payload does not tell
        String projectTypeKey;  // software, business, service_desk, ...
    }

    @Value
    class JiraStatusAndOrResponse {
        @NonNull JiraIssue issue;
        @NonNull Optional<JiraComment> responseCommentOpt;
    }

    // ==================== DynamoDB models ====================

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "accountId", rangePrefix = "jiraAuth", rangeKeys = "cloudId")
    class JiraAuthorization {
        @NonNull
        String accountId;

        @NonNull
        String cloudId;

        @NonNull
        String accessToken;

        String refreshToken;  // Nullable - not provided when offline_access scope is not requested

        /** When the row is dropped, which is later than when the access token expires as it holds the refresh token. */
        @NonNull
        long ttlInEpochSec;

        /** Null for authorizations stored before this was tracked. */
        Long accessTokenExpiryEpochSec;
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "projectId", rangePrefix = "jiraWebhook", rangeKeys = "cloudId")
    class JiraWebhook {
        @NonNull
        String projectId;

        @NonNull
        String cloudId;

        @NonNull
        String webhookId;

        @NonNull
        String jiraProjectKey;

        /**
         * Whether the callback URL registered with Jira carries the per-project authentication token. Webhooks
         * registered before tokens existed are re-registered on the project's next config save; null means not yet.
         */
        Boolean hasToken;

        /**
         * Account whose authorization registered the webhook, null for webhooks registered before this was stored. It
         * thereby agreed to its authorization being used for this link.
         */
        String accountId;

        /**
         * Set once removing the webhook from Jira has failed. The record is kept to retry until then, which is when
         * Jira drops the webhook on its own.
         */
        Long ttlInEpochSec;

        /** When Jira drops the webhook unless it is extended, null for webhooks registered before this was tracked. */
        Long expiryEpochSec;
    }
}
