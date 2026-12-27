// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.store.VoteStore.VoteValue;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.web.Application;
import io.dataspray.singletable.DynamoTable;
import lombok.*;

import javax.annotation.Nullable;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.google.common.base.Preconditions.checkArgument;
import static io.dataspray.singletable.TableType.Gsi;
import static io.dataspray.singletable.TableType.Primary;

public interface ProjectStore {

    default String genProjectId(String slug) {
        return IdUtil.contentUnique(slug);
    }

    default String genConfigVersion() {
        return IdUtil.randomAscId();
    }

    Optional<Project> getProjectBySlug(String slug, boolean useCache);

    Optional<Project> getProject(String projectId, boolean useCache);

    ImmutableSet<Project> getProjects(ImmutableSet<String> projectIds, boolean useCache);

    default void listAllProjects(Consumer<Project> consumer) {
        listAllProjects(consumer, projectModel -> {
        });
    }

    /**
     * @param notLoadableConsumer Receives projects that had to be skipped as their config cannot be loaded
     */
    void listAllProjects(Consumer<Project> consumer, Consumer<ProjectModel> notLoadableConsumer);

    ListResponse listProjects(Optional<String> cursorOpt, int pageSize, boolean populateCache);

    /**
     * Get global search engine
     */
    SearchEngine getSearchEngine();

    /**
     * Get global search engine
     */
    SearchEngine getSearchEngineForProject(String projectId);

    /**
     * Throws if a project with this config could not be loaded again.
     */
    void validateConfig(ConfigAdmin configAdmin);

    Project createProject(String accountId, String projectId, VersionedConfigAdmin versionedConfigAdmin);

    default void updateConfig(String projectId, Optional<String> previousVersion, VersionedConfigAdmin versionedConfigAdmin, boolean isSuperAdmin) {
        updateConfig(projectId, previousVersion, versionedConfigAdmin, isSuperAdmin, Optional.empty());
    }

    /**
     * @param callerAccountId account making the change if it may not be the project owner, i.e. a teammate
     */
    void updateConfig(String projectId, Optional<String> previousVersion, VersionedConfigAdmin versionedConfigAdmin, boolean isSuperAdmin, Optional<String> callerAccountId);

    /**
     * Throws if {@link #updateConfig} would currently refuse the change. Call before making changes elsewhere that depend
     * on the config being saved.
     */
    void validateConfigUpdate(String projectId, Optional<String> previousVersion, ConfigAdmin configAdmin, boolean isSuperAdmin, Optional<String> callerAccountId);

    void addWebhookListener(String projectId, WebhookListener listener);

    void removeWebhookListener(String projectId, WebhookListener listener);

    /**
     * Takes the project offline for portal users while its content is being deleted. Admins keep access so that an
     * interrupted deletion can be repeated. No-op if the project does not exist.
     */
    void markProjectDeleting(String projectId);

    void deleteProject(String projectId);


    default String genInvitationId() {
        return IdUtil.randomId();
    }

    /**
     * Creates an invitation, or renews the one still pending for the same email.
     *
     * @param inviteeName      Name of who is inviting
     * @param inviterAccountId Account that is inviting, it can only be accepted while that account is an admin
     */
    InvitationModel createInvitation(String projectId, String invitedEmail, String inviteeName, String inviterAccountId);

    Optional<InvitationModel> getInvitation(String invitationId);

    ImmutableList<InvitationModel> getInvitations(String projectId);

    default String acceptInvitation(String invitationId, String accepteeAccountId) {
        return acceptInvitation(invitationId, accepteeAccountId, Optional.empty());
    }

    /**
     * @param teammatesMax Limit of people on the project including its owner
     * @return projectId
     */
    String acceptInvitation(String invitationId, String accepteeAccountId, Optional<Long> teammatesMax);

    void revokeInvitation(String projectId, String invitationId);

    Project addAdmin(String projectId, String adminAccountId);

    Project removeAdmin(String projectId, String adminAccountId);

    Project changeOwner(String projectId, String newOwnerAccountId);

    @Value
    class ListResponse {
        ImmutableList<Project> projects;
        Optional<String> cursorOpt;
    }

    interface Project {
        String getName();

        String getLink();

        ProjectModel getModel();

        String getAccountId();

        boolean isAdmin(String accountId);

        /**
         * True once deletion has started, see {@link ProjectStore#markProjectDeleting}
         */
        boolean isDeleting();

        String getProjectId();

        String getVersion();

        VersionedConfig getVersionedConfig();

        VersionedConfigAdmin getVersionedConfigAdmin();

        double getCategoryExpressionWeight(String categoryId, String expression);

        ImmutableCollection<Category> getCategories();

        Optional<Category> getCategory(String categoryId);

        Optional<IdeaStatus> getStatus(String categoryId, String statusId);

        /**
         * Whether the status has disablePublicDisplay set to true, or had when it was removed. Posts in it should be
         * hidden from non-admin users.
         */
        default boolean isStatusHidden(String categoryId, @Nullable String statusId) {
            return !Strings.isNullOrEmpty(statusId)
                    && getStatus(categoryId, statusId)
                    .filter(status -> status.getDisablePublicDisplay() == Boolean.TRUE)
                    .isPresent();
        }

        /**
         * Status of newly created posts. Empty if the category has none or it refers to a status that was removed.
         */
        default Optional<String> getEntryStatusId(String categoryId) {
            return getCategory(categoryId)
                    .map(category -> category.getWorkflow().getEntryStatus())
                    .filter(statusId -> !Strings.isNullOrEmpty(statusId))
                    .filter(statusId -> getStatus(categoryId, statusId).isPresent());
        }

        /**
         * Returns status IDs that have disablePublicDisplay set to true, for excluding posts by status ID alone.
         * Status IDs are only unique within a category, so an ID that is also used by a public status in another
         * category is left out. Use {@link #isStatusHidden} to decide whether a particular post is hidden.
         */
        ImmutableSet<String> getHiddenStatusIds();

        boolean isVotingAllowed(VoteValue voteValue, String categoryId, Optional<String> statusIdOpt);

        boolean isExpressingAllowed(String categoryId, Optional<String> statusIdOpt);

        boolean isFundingAllowed(String categoryId, Optional<String> statusIdOpt);

        void areTagsAllowedByUser(List<String> tagIds, String categoryId);

        Function<String, String> getIntercomEmailToIdentityFun();

        ImmutableSet<WebhookListener> getWebhookListenerUrls(WebhookListener.ResourceType resourceType, String eventType);

        ImmutableSet<WebhookListener> getAllWebhookListeners();

        String getHostnameFromSubdomain();

        Optional<String> getHostnameFromDomain();

        String getHostname();

        static String getHostname(ConfigAdmin configAdmin, Application.Config configApp) {
            return Strings.isNullOrEmpty(configAdmin.getDomain())
                    ? configAdmin.getSlug() + "." + configApp.domain()
                    : configAdmin.getDomain();
        }

        Optional<GitHub> getGitHubIntegration();

        Optional<GitLab> getGitLabIntegration();

        Optional<SearchEngine> getSearchEngineOverride();
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "projectId", rangePrefix = "project")
    @DynamoTable(type = Gsi, indexNumber = 2, shardKeys = "projectId", shardCount = 30, rangePrefix = "projectSharded", rangeKeys = "projectId")
    class ProjectModel {
        @NonNull
        String accountId;

        @NonNull
        ImmutableSet<String> adminsAccountIds;

        @NonNull
        String projectId;

        /**
         * Config version mainly used to make sure we don't overwrite each other's changes
         */
        @NonNull
        String version;

        /**
         * Schema version mainly used for automatic upgrades
         *
         * @deprecated ConfigSchemaUpgrader auto-upgrades during JSON serialization.
         */
        @Deprecated
        Long schemaVersion;

        @NonNull
        ImmutableSet<String> webhookListeners;

        @NonNull
        String configJson;

        /**
         * Version for auto-upgrades.
         * <p>
         * Currently only for ElasticSearch schema updates
         */
        Long projectVersion;

        /**
         * Last time the project became private or a private project narrowed who may sign in. Users that joined before
         * then have to satisfy the current sign-in rules. Null if it has not happened since this is recorded.
         */
        Instant accessRestrictedAt;

        /**
         * Only set once project deletion has started
         */
        Boolean deleting;

        /**
         * Category and status id of statuses that were hidden from public when they were removed. Posts keep their
         * status and have to stay hidden. Null if none were removed.
         */
        ImmutableSet<String> removedHiddenStatuses;
    }

    @Value
    @AllArgsConstructor
    class WebhookListener {
        @NonNull
        ResourceType resourceType;

        @NonNull
        String eventType;

        @NonNull
        String url;

        public enum ResourceType {
            POST,
            COMMENT,
            USER
        }
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "slug", rangePrefix = "projectIdBySlug")
    @DynamoTable(type = Gsi, indexNumber = 2, partitionKeys = "projectId", rangePrefix = "slugByProjectId")
    class SlugModel {
        @NonNull
        String slug;

        @NonNull
        String projectId;

        /**
         * Only set once released, end of the period during which other accounts cannot claim the slug
         */
        Long ttlInEpochSec;

        /**
         * Only set once released, after this the slug no longer leads to the project. If missing, ttlInEpochSec
         * applies instead.
         */
        Long resolveUntilEpochSec;

        /**
         * When the slug was claimed. Missing if claimed before this was tracked.
         */
        Long claimedEpochSec;
    }

    /**
     * Remembers who last used a custom domain. Customers often leave their DNS pointing at us, so once released, DNS
     * alone does not prove that another account claiming it owns it.
     */
    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "domain", rangePrefix = "releasedDomainByDomain")
    class ReleasedDomainModel {
        @NonNull
        String domain;

        @NonNull
        String accountId;
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "invitationId", rangePrefix = "invitation")
    @DynamoTable(type = Gsi, indexNumber = 1, partitionKeys = "projectId", rangePrefix = "invitationByProjectId")
    class InvitationModel {
        @NonNull
        String invitationId;

        @NonNull
        String projectId;

        @NonNull
        String invitedEmail;

        @NonNull
        String inviteeName;

        /**
         * Should be NonNull, however some projects in the past had an empty string as name so we need to handle nulls
         */
        String projectName;

        String isAcceptedByAccountId;

        @NonNull
        Long ttlInEpochSec;

        /**
         * Null for invitations created before this was tracked
         */
        String inviterAccountId;

        public String getProjectNameNonNull() {
            return Strings.isNullOrEmpty(projectName) ? projectId : projectName;
        }

        public boolean isAccepted() {
            return !Strings.isNullOrEmpty(getIsAcceptedByAccountId());
        }

        public InvitationAdmin toInvitationAdmin() {
            return new InvitationAdmin(
                    getInvitationId(),
                    getInvitedEmail());
        }
    }

    @Getter
    enum SearchEngine {
        READWRITE_ELASTICSEARCH(true, false, true, false),
        READWRITE_MYSQL(false, true, false, true),
        READ_ELASTICSEARCH_WRITE_BOTH(true, false, true, true),
        READ_MYSQL_WRITE_BOTH(false, true, true, true);
        private final boolean isReadElastic;
        private final boolean isReadMysql;
        private final boolean isWriteElastic;
        private final boolean isWriteMysql;

        SearchEngine(boolean isReadElastic, boolean isReadMysql, boolean isWriteElastic, boolean isWriteMysql) {
            checkArgument(isReadElastic != isReadMysql, "Can only read from one source");
            checkArgument(isWriteElastic || isWriteMysql, "Must write to at least one source");
            checkArgument(!isReadElastic || isWriteElastic, "Cannot read from elastic source we're not writing to");
            checkArgument(!isReadMysql || isWriteMysql, "Cannot read from mysql source we're not writing to");
            this.isReadElastic = isReadElastic;
            this.isReadMysql = isReadMysql;
            this.isWriteElastic = isWriteElastic;
            this.isWriteMysql = isWriteMysql;
        }
    }
}
