// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.util.concurrent.ListenableFuture;
import com.smotana.clearflask.api.model.AvailableRepos;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.store.CommentStore.CommentAndIndexingFuture;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore.IdeaAndIndexingFuture;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore.UserModel;
import io.dataspray.singletable.DynamoTable;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NonNull;
import lombok.Value;
import org.kohsuke.github.GHEventPayload;
import org.kohsuke.github.GHIssue;
import org.kohsuke.github.GHIssueComment;

import java.io.IOException;
import java.util.Optional;

import static io.dataspray.singletable.TableType.Primary;

public interface GitHubStore {
    AvailableRepos getReposForUser(String accountId, String code);

    void setupConfigGitHubIntegration(String accountId, Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin);

    /** Best effort. Call only after the config is saved, otherwise a failure would leave the repository linked without a webhook. */
    void removePreviousGitHubIntegration(Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin);

    void removeIntegrationConfig(String projectId);

    void removeIntegrationWebhook(String projectId, long installationId, long repositoryId);

    Optional<IdeaAndIndexingFuture> ghIssueEvent(Project project, GHEventPayload.Issue ghIssue) throws IOException;

    Optional<CommentAndIndexingFuture<?>> ghIssueCommentEvent(Project project, GHEventPayload.IssueComment ghIssueComment, String payload) throws IOException;

    Optional<IdeaAndIndexingFuture> ghReleaseEvent(Project project, GHEventPayload.Release ghRelease, String payload);

    ListenableFuture<Optional<GHIssueComment>> cfCommentCreatedAsync(Project project, IdeaModel idea, CommentModel comment, UserModel user);

    ListenableFuture<Optional<StatusAndOrResponse>> cfStatusAndOrResponseChangedAsync(Project project, IdeaModel idea, boolean statusChanged, boolean responseChanged);

    @Value
    class StatusAndOrResponse {
        @NonNull
        private GHIssue issue;
        @NonNull
        private Optional<GHIssueComment> responseCommentOpt;
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "accountId", rangePrefix = "githubAuth", rangeKeys = "repositoryId")
    class GitHubAuthorization {
        @NonNull
        String accountId;

        @NonNull
        long installationId;

        @NonNull
        long repositoryId;

        @NonNull
        long ttlInEpochSec;
    }
}
