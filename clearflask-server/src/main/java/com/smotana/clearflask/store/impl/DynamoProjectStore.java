// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.amazonaws.SdkBaseException;
import com.amazonaws.services.dynamodbv2.AmazonDynamoDB;
import com.amazonaws.services.dynamodbv2.document.*;
import com.amazonaws.services.dynamodbv2.document.spec.*;
import com.amazonaws.services.dynamodbv2.document.utils.NameMap;
import com.amazonaws.services.dynamodbv2.document.utils.ValueMap;
import com.amazonaws.services.dynamodbv2.model.*;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.*;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.CertStore.KeypairModel;
import com.smotana.clearflask.store.CertStore.KeypairModel.KeypairType;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.WebhookListener.ResourceType;
import com.smotana.clearflask.store.VoteStore.VoteValue;
import com.smotana.clearflask.util.*;
import com.smotana.clearflask.util.AdminEmailIdentity;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.ProjectAccess;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.security.SuperAdminPredicate;
import io.dataspray.singletable.IndexSchema;
import io.dataspray.singletable.ShardPageResult;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.elasticsearch.ElasticsearchException;

import javax.annotation.Nullable;
import javax.ws.rs.core.Response;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider.DYNAMO_READ_BATCH_MAX_SIZE;
import static com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider.DYNAMO_WRITE_BATCH_MAX_SIZE;
import static com.smotana.clearflask.util.ProjectUpgraderImpl.PROJECT_VERSION_LATEST;

@Slf4j
@Singleton
public class DynamoProjectStore implements ProjectStore {

    /** Including a trailing dot */
    private static final int HOSTNAME_MAX_LENGTH = 254;
    private static final String SLUG_TAKEN_MESSAGE = "Slug is already taken, please choose another.";
    private static final String PROJECT_MODIFIED_MESSAGE = "Project was modified by someone else while you were editing. Cannot merge changes.";

    public interface Config {
        @DefaultValue("true")
        boolean enableSlugCacheRead();

        @DefaultValue("PT1H")
        Duration slugCacheExpireAfterWrite();

        /**
         * During slug migration, how long the old slug keeps leading to the project.
         * If changed, update documentation including in api-project.yaml.
         */
        @DefaultValue("P1D")
        Duration slugExpireAfterMigration();

        /**
         * How long after slugExpireAfterMigration the old slug cannot be claimed by another account.
         * Must outlast UserResource.Config.sessionExpiry, browsers still hold sessions for that hostname.
         */
        @DefaultValue("P310D")
        Duration slugReserveAfterMigration();

        /**
         * A slug held for less than this is not reserved once released. Otherwise a single project could block any
         * number of names for everyone else by renaming repeatedly.
         */
        @DefaultValue("P1D")
        Duration slugReserveMinHeld();

        /**
         * Hosted service only, hostnames under our own domain which may be used as a project's custom domain even if
         * the project is not owned by a super admin.
         */
        @DefaultValue(value = "", innerType = String.class)
        Set<String> allowedCustomDomainsUnderOwnDomain();

        @DefaultValue("true")
        boolean enableConfigCacheRead();

        @DefaultValue("PT1M")
        Duration configCacheExpireAfterWrite();

        @DefaultValue("P30D")
        Duration invitationExpireAfterCreation();

        @DefaultValue("P1D")
        Duration invitationExpireAfterAccepted();

        /**
         * Maximum number of webhook listeners per project across all event types. Projects already above it keep
         * their listeners but cannot add more.
         */
        @DefaultValue("100")
        int webhookListenersMax();
    }

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private Environment env;
    @Inject
    private AmazonDynamoDB dynamo;
    @Inject
    private DynamoDB dynamoDoc;
    @Inject
    private SingleTable singleTable;
    @Inject
    private Gson gson;
    @Inject
    private Sanitizer sanitizer;
    @Inject
    private ProjectUtil projectUtil;
    @Inject
    private com.smotana.clearflask.store.AccountStore accountStore;
    @Inject
    private SuperAdminPredicate superAdminPredicate;
    @Inject
    private ConfigSchemaUpgrader configSchemaUpgrader;
    @Inject
    private ProjectUpgrader projectUpgrader;
    @Inject
    private IntercomUtil intercomUtil;

    private TableSchema<ProjectModel> projectSchema;
    private IndexSchema<ProjectModel> projectShardedSchema;
    private TableSchema<SlugModel> slugSchema;
    private IndexSchema<SlugModel> slugByProjectSchema;
    private TableSchema<ReleasedDomainModel> releasedDomainSchema;
    private TableSchema<KeypairModel> keypairSchema;
    private TableSchema<InvitationModel> invitationSchema;
    private IndexSchema<InvitationModel> invitationByProjectSchema;
    private Cache<String, Optional<SlugModel>> slugCache;
    private Cache<String, Optional<Project>> projectCache;

    @Inject
    private void setup() {
        slugCache = CacheBuilder.newBuilder()
                .expireAfterWrite(config.slugCacheExpireAfterWrite())
                .maximumSize(10_000)
                .build();
        projectCache = CacheBuilder.newBuilder()
                .expireAfterWrite(config.configCacheExpireAfterWrite())
                .maximumSize(10_000)
                .build();

        projectSchema = singleTable.parseTableSchema(ProjectModel.class);
        projectShardedSchema = singleTable.parseGlobalSecondaryIndexSchema(2, ProjectModel.class);
        slugSchema = singleTable.parseTableSchema(SlugModel.class);
        slugByProjectSchema = singleTable.parseGlobalSecondaryIndexSchema(2, SlugModel.class);
        releasedDomainSchema = singleTable.parseTableSchema(ReleasedDomainModel.class);
        keypairSchema = singleTable.parseTableSchema(KeypairModel.class);
        invitationSchema = singleTable.parseTableSchema(InvitationModel.class);
        invitationByProjectSchema = singleTable.parseGlobalSecondaryIndexSchema(1, InvitationModel.class);
    }

    @Extern
    @Override
    public Optional<Project> getProjectBySlug(String slugRaw, boolean useCache) {
        if (slugRaw.length() > HOSTNAME_MAX_LENGTH) {
            return Optional.empty();
        }
        // A trailing dot and letter case do not change which host a hostname refers to
        String slug = (slugRaw.endsWith(".") ? slugRaw.substring(0, slugRaw.length() - 1) : slugRaw).toLowerCase(Locale.ROOT);
        Optional<String> subdomainOpt = slug.endsWith("." + configApp.domain())
                ? Optional.of(slug.substring(0, slug.indexOf('.')))
                : Optional.empty();

        Optional<SlugModel> slugModelOpt;
        if (env.isSelfHostLike()) {
            // Custom domains are commonly under the install's own domain
            slugModelOpt = getSlugModel(slug, useCache)
                    .filter(DynamoProjectStore::isResolving)
                    .or(() -> subdomainOpt.flatMap(subdomain -> getSlugModel(subdomain, useCache)));
        } else if (subdomainOpt.isPresent()) {
            // A subdomain belongs to the project owning the bare slug. It must take precedence, otherwise
            // a project with a custom domain set to that hostname would shadow it.
            slugModelOpt = getSlugModel(subdomainOpt.get(), useCache)
                    .or(() -> getSlugModel(slug, useCache)
                            .filter(slugModel -> isAllowedUnderOwnDomain(slugModel, useCache)));
        } else {
            slugModelOpt = getSlugModel(slug, useCache);
        }
        return slugModelOpt
                .filter(DynamoProjectStore::isResolving)
                .flatMap(slugModel -> getProject(slugModel.getProjectId(), useCache))
                .filter(Predicate.not(Project::isDeleting));
    }

    /**
     * Custom domains under our own domain can no longer be saved, but our own portals and rows of other projects saved
     * in the past may still exist.
     */
    private boolean isAllowedUnderOwnDomain(SlugModel slugModel, boolean useCache) {
        if (Optional.ofNullable(config.allowedCustomDomainsUnderOwnDomain()).orElse(ImmutableSet.of()).contains(slugModel.getSlug())
                || getProject(slugModel.getProjectId(), useCache)
                .flatMap(project -> accountStore.getAccount(project.getAccountId(), true))
                .filter(account -> !Boolean.FALSE.equals(account.getEmailVerified()))
                .filter(account -> superAdminPredicate.isEmailSuperAdmin(account.getEmail()))
                .isPresent()) {
            return true;
        }
        if (LogUtil.rateLimitAllowLog("projectStore-customDomainUnderOwnDomain-" + slugModel.getSlug())) {
            log.warn("Ignoring custom domain {} of project {}, it is under our own domain and not allowed by config",
                    slugModel.getSlug(), slugModel.getProjectId());
        }
        return false;
    }

    private Optional<SlugModel> getSlugModel(String slug, boolean useCache) {
        if (config.enableSlugCacheRead() && useCache) {
            Optional<SlugModel> slugModelCachedOpt = slugCache.getIfPresent(slug);
            //noinspection OptionalAssignedToNull
            if (slugModelCachedOpt != null) {
                return slugModelCachedOpt;
            }
        }
        Optional<SlugModel> slugModelOpt = Optional.ofNullable(slugSchema.fromItem(slugSchema.table()
                .getItem(new GetItemSpec()
                        .withConsistentRead(!useCache)
                        .withPrimaryKey(slugSchema
                                .primaryKey(Map.of("slug", slug))))));
        slugCache.put(slug, slugModelOpt);
        return slugModelOpt;
    }

    private static boolean isResolving(SlugModel slugModel) {
        return !isPast(slugModel.getResolveUntilEpochSec() != null
                ? slugModel.getResolveUntilEpochSec()
                : slugModel.getTtlInEpochSec());
    }

    private static boolean isPast(Long epochSec) {
        return epochSec != null && epochSec <= Instant.now().getEpochSecond();
    }

    /**
     * Slugs cannot contain a dot
     */
    private static boolean isCustomDomain(String slug) {
        return slug.indexOf('.') != -1;
    }

    /**
     * Prepares claiming slugs and custom domains for a project.
     *
     * @param callerAccountId account making the change, either the owner of the project or a teammate
     * @param slugsToRelease  other slugs written by the same transaction
     */
    private ImmutableList<TransactWriteItem> claimSlugs(Set<String> slugs, Set<String> slugsToRelease, String projectId, String accountId, String callerAccountId, boolean isSuperAdmin, String takenMessage) {
        ImmutableList.Builder<TransactWriteItem> transactionsBuilder = ImmutableList.builder();
        slugs.forEach(slug -> transactionsBuilder.add(new TransactWriteItem()
                .withPut(claimSlug(slug, projectId, accountId, callerAccountId, isSuperAdmin, takenMessage))));
        slugs.stream()
                .flatMap(slug -> getCounterpart(slug).stream())
                // A transaction cannot refer to the same item twice
                .filter(counterpart -> !slugs.contains(counterpart) && !slugsToRelease.contains(counterpart))
                .forEach(counterpart -> transactionsBuilder.add(new TransactWriteItem()
                        .withConditionCheck(claimCounterpart(counterpart, projectId, callerAccountId, isSuperAdmin, takenMessage))));
        return transactionsBuilder.build();
    }

    /**
     * Prepares claiming a slug or custom domain for a project. Throws if the account is not entitled to it.
     */
    private Put claimSlug(String slug, String projectId, String accountId, String callerAccountId, boolean isSuperAdmin, String takenMessage) {
        Optional<SlugModel> existingOpt = getSlugModel(slug, false);
        boolean isOrphan = existingOpt.filter(existing -> isOrphan(existing, projectId)).isPresent();

        // When self-hosting, the installation's own hostname serves both the dashboard and the project claiming it
        if (env.isSelfHostLike() && !isSuperAdmin && slug.equals(getOwnDomain())
                && !existingOpt.filter(DynamoProjectStore::isResolving).map(SlugModel::getProjectId).filter(projectId::equals).isPresent()
                && !isOwnedByAccount(slug, callerAccountId) && !isInstallationOwner(callerAccountId)) {
            if (!isOrphan && existingOpt.filter(DynamoProjectStore::isResolving).isPresent()) {
                throw new ApiException(Response.Status.CONFLICT, takenMessage);
            }
            throw new ApiException(Response.Status.BAD_REQUEST, "'" + slug + "' is reserved for the administrator of this installation."
                    + " Choose another domain or leave it empty, or sign in as the super admin with a verified email or as the first account of this installation.");
        }

        ImmutableMap.Builder<String, String> nameMap = ImmutableMap.<String, String>builder()
                .put("#partitionKey", slugSchema.partitionKeyName())
                .put("#projectId", "projectId");
        ImmutableMap.Builder<String, AttributeValue> valMap = ImmutableMap.<String, AttributeValue>builder()
                .put(":projectId", new AttributeValue(projectId));
        // Allow changing your mind and rollback slug if slug still exists part of migration
        String condition = "attribute_not_exists(#partitionKey) OR #projectId = :projectId";

        if (!existingOpt.map(SlugModel::getProjectId).filter(projectId::equals).isPresent()) {
            if (existingOpt.isPresent()) {
                SlugModel existing = existingOpt.get();
                if (!isOrphan && (isResolving(existing) || !canTakeOver(existing, accountId, isSuperAdmin))) {
                    throw new ApiException(Response.Status.CONFLICT, takenMessage);
                }
                nameMap.put("#ttl", "ttlInEpochSec");
                valMap.put(":releasedProjectId", new AttributeValue(existing.getProjectId()));
                if (existing.getTtlInEpochSec() == null) {
                    condition += " OR (#projectId = :releasedProjectId AND attribute_not_exists(#ttl))";
                } else {
                    condition += " OR (#projectId = :releasedProjectId AND #ttl = :releasedTtl)";
                    valMap.put(":releasedTtl", new AttributeValue().withN(existing.getTtlInEpochSec().toString()));
                }
            }
            if (isCustomDomain(slug) && isDomainUsedByAnotherAccount(slug, accountId)) {
                sanitizer.domainOwnership(slug, accountId, isSuperAdmin);
            }
        }

        // Taking back a reserved slug must not shorten its next reservation. On the other hand, a slug which was not
        // reserved starts over, otherwise names could be aged by taking them back in turns.
        Long claimedEpochSec = existingOpt.isPresent() && !isOrphan && isHeldOrReserved(existingOpt.get())
                ? existingOpt.get().getClaimedEpochSec()
                : (Long) Instant.now().getEpochSecond();

        return new Put()
                .withTableName(slugSchema.tableName())
                .withItem(slugSchema.toAttrMap(new SlugModel(slug, projectId, null, null, claimedEpochSec)))
                .withConditionExpression(condition)
                .withExpressionAttributeNames(nameMap.build())
                .withExpressionAttributeValues(valMap.build());
    }

    /**
     * When self-hosting, a project is reachable under its slug as a subdomain of the installation's own domain, but a
     * custom domain with the same hostname takes precedence. Returns the slug for such a custom domain and vice versa.
     */
    private Optional<String> getCounterpart(String slug) {
        String ownDomain = getOwnDomain();
        if (!env.isSelfHostLike() || slug.equals(ownDomain)) {
            return Optional.empty();
        }
        if (slug.endsWith("." + ownDomain)) {
            return Optional.of(slug.substring(0, slug.length() - ownDomain.length() - 1));
        }
        return isCustomDomain(slug) ? Optional.empty() : Optional.of(slug + "." + ownDomain);
    }

    /**
     * Throws if the counterpart serves a project of another account, and prepares checking that it stays that way.
     */
    private ConditionCheck claimCounterpart(String counterpart, String projectId, String callerAccountId, boolean isSuperAdmin, String takenMessage) {
        Optional<SlugModel> existingOpt = getSlugModel(counterpart, false);
        // Super admins may replace what a slug leads to, but would not notice their own slug leading elsewhere
        boolean mayReplace = isSuperAdmin && !isCustomDomain(counterpart);
        if (!mayReplace && existingOpt.filter(DynamoProjectStore::isResolving)
                .filter(existing -> !projectId.equals(existing.getProjectId()))
                .filter(existing -> !isOrphan(existing, projectId))
                .isPresent()
                && !isOwnedByAccount(counterpart, callerAccountId)) {
            throw new ApiException(Response.Status.CONFLICT, takenMessage);
        }
        ConditionCheck check = new ConditionCheck()
                .withTableName(slugSchema.tableName())
                .withKey(ItemUtils.toAttributeValueMap(slugSchema.primaryKey(Map.of("slug", counterpart))));
        return existingOpt.isPresent()
                ? check.withConditionExpression("attribute_not_exists(#partitionKey) OR #projectId = :projectId")
                .withExpressionAttributeNames(Map.of("#partitionKey", slugSchema.partitionKeyName(), "#projectId", "projectId"))
                .withExpressionAttributeValues(Map.of(":projectId", new AttributeValue(existingOpt.get().getProjectId())))
                : check.withConditionExpression("attribute_not_exists(#partitionKey)")
                .withExpressionAttributeNames(Map.of("#partitionKey", slugSchema.partitionKeyName()));
    }

    private String getOwnDomain() {
        return configApp.domain().toLowerCase(Locale.ROOT);
    }

    private boolean isOwnedByAccount(String slug, String accountId) {
        return getSlugModel(slug, false)
                .flatMap(slugModel -> getProject(slugModel.getProjectId(), false))
                .map(Project::getAccountId)
                .filter(accountId::equals)
                .isPresent();
    }

    /**
     * The super admin email may have been left at its default, so the first account is trusted as well.
     */
    private boolean isInstallationOwner(String accountId) {
        if (accountStore.getAccount(accountId, false)
                .filter(account -> !Boolean.FALSE.equals(account.getEmailVerified()))
                .filter(account -> superAdminPredicate.isEmailSuperAdmin(account.getEmail()))
                .isPresent()) {
            return true;
        }
        AtomicReference<com.smotana.clearflask.store.AccountStore.Account> firstAccount = new AtomicReference<>();
        accountStore.listAllAccounts(account -> firstAccount.accumulateAndGet(account, (first, other) ->
                first == null || other.getCreated().isBefore(first.getCreated()) ? other : first));
        return firstAccount.get() != null && firstAccount.get().getAccountId().equals(accountId);
    }

    /**
     * Left behind by a project that was deleted while its hostname was being changed. A slug is only ever stored along
     * with its project.
     */
    private boolean isOrphan(SlugModel slugModel, String claimingProjectId) {
        return !claimingProjectId.equals(slugModel.getProjectId())
                && slugModel.getTtlInEpochSec() == null
                && getProject(slugModel.getProjectId(), false).isEmpty();
    }

    private static boolean isHeldOrReserved(SlugModel slugModel) {
        return slugModel.getTtlInEpochSec() == null
                || slugModel.getResolveUntilEpochSec() == null
                || (slugModel.getTtlInEpochSec() > slugModel.getResolveUntilEpochSec() && !isPast(slugModel.getTtlInEpochSec()));
    }

    private boolean canTakeOver(SlugModel released, String accountId, boolean isSuperAdmin) {
        return isPast(released.getTtlInEpochSec())
                || isSuperAdmin
                || env.isSelfHostLike()
                // Ownership of a custom domain can be proven instead
                || isCustomDomain(released.getSlug())
                || getProject(released.getProjectId(), false)
                .map(Project::getAccountId)
                .map(accountId::equals)
                .orElse(true);
    }

    private boolean isDomainUsedByAnotherAccount(String domain, String accountId) {
        Optional<ReleasedDomainModel> releasedDomainOpt = Optional.ofNullable(releasedDomainSchema.fromItem(releasedDomainSchema.table()
                .getItem(new GetItemSpec()
                        .withConsistentRead(true)
                        .withPrimaryKey(releasedDomainSchema.primaryKey(Map.of("domain", domain))))));
        if (releasedDomainOpt.isPresent()) {
            return !releasedDomainOpt.get().getAccountId().equals(accountId);
        }
        // Domains released before we started keeping track have only their certificate's keypair left behind
        return keypairSchema.table().getItem(new GetItemSpec()
                .withPrimaryKey(keypairSchema.primaryKey(Map.of(
                        "id", domain,
                        "type", KeypairType.CERT)))) != null;
    }

    @Extern
    @Override
    public Optional<Project> getProject(String projectId, boolean useCache) {
        if (config.enableConfigCacheRead() && useCache) {
            final Optional<Project> projectCachedOpt = projectCache.getIfPresent(projectId);
            //noinspection OptionalAssignedToNull
            if (projectCachedOpt != null) {
                return projectCachedOpt;
            }
        }
        Optional<Project> projectOpt = Optional.ofNullable(projectSchema.fromItem(projectSchema.table()
                        .getItem(new GetItemSpec()
                                .withConsistentRead(!useCache)
                                .withPrimaryKey(projectSchema
                                        .primaryKey(Map.of("projectId", projectId)))
                                .withConsistentRead(!useCache))))
                .map(this::getProjectWithUpgrade);
        projectCache.put(projectId, projectOpt);
        return projectOpt;
    }

    @Override
    public ImmutableSet<Project> getProjects(ImmutableSet<String> projectIds, boolean useCache) {
        if (projectIds.isEmpty()) {
            return ImmutableSet.of();
        }
        ImmutableSet<Project> projects = Streams.stream(Iterables.partition(projectIds, DYNAMO_READ_BATCH_MAX_SIZE))
                .flatMap(projectIdsBatch -> singleTable.retryUnprocessed(dynamoDoc.batchGetItem(new BatchGetItemSpec()
                        .withTableKeyAndAttributes(new TableKeysAndAttributes(projectSchema.tableName())
                                .withConsistentRead(!useCache)
                                .withPrimaryKeys(projectIdsBatch.stream()
                                        .map(projectId -> projectSchema.primaryKey(Map.of("projectId", projectId)))
                                        .toArray(PrimaryKey[]::new))))))
                .map(projectSchema::fromItem)
                .map(this::getProjectIfLoadable)
                .flatMap(Optional::stream)
                .collect(ImmutableSet.toImmutableSet());
        projects.forEach(project -> projectCache.put(project.getProjectId(), Optional.of(project)));
        return projects;
    }

    @Override
    public void listAllProjects(Consumer<Project> consumer, Consumer<ProjectModel> notLoadableConsumer) {
        Optional<String> cursorOpt = Optional.empty();
        do {
            ShardPageResult<ProjectModel> result = singleTable.fetchShardNextPage(
                    projectShardedSchema,
                    cursorOpt,
                    DYNAMO_READ_BATCH_MAX_SIZE);
            cursorOpt = result.getCursorOpt();
            result.getItems().forEach(projectModel -> getProjectIfLoadable(projectModel)
                    .ifPresentOrElse(consumer, () -> notLoadableConsumer.accept(projectModel)));
        } while (cursorOpt.isPresent());
    }

    @Override
    public ListResponse listProjects(Optional<String> cursorOpt, int pageSize, boolean populateCache) {
        ShardPageResult<ProjectModel> shardPageResult = singleTable.fetchShardNextPage(
                projectShardedSchema,
                cursorOpt,
                pageSize);
        ImmutableList<Project> projects = shardPageResult.getItems().stream()
                .map(this::getProjectIfLoadable)
                .flatMap(Optional::stream)
                .collect(ImmutableList.toImmutableList());
        if (populateCache) {
            projectCache.putAll(projects.stream()
                    .collect(Collectors.toMap(Project::getProjectId, Optional::of)));
        }
        return new ListResponse(projects, shardPageResult.getCursorOpt());
    }

    @Override
    public SearchEngine getSearchEngine() {
        return configApp.forceSearchEngine()
                .orElseGet(configApp::defaultSearchEngine);
    }

    @Override
    public SearchEngine getSearchEngineForProject(String projectId) {
        return configApp.forceSearchEngine()
                .orElse(getProject(projectId, true)
                        .flatMap(Project::getSearchEngineOverride)
                        .orElseGet(configApp::defaultSearchEngine));
    }

    @Override
    public void validateConfig(ConfigAdmin configAdmin) {
        try {
            Set<String> categoryIds = new HashSet<>();
            configAdmin.getContent().getCategories().forEach(category -> {
                assertUniqueId("category", category.getCategoryId(), categoryIds);
                Set<String> statusIds = new HashSet<>();
                category.getWorkflow().getStatuses().forEach(status -> assertUniqueId("status", status.getStatusId(), statusIds));
                Optional.ofNullable(category.getTagging())
                        .map(Tagging::getTags)
                        .ifPresent(tags -> tags.forEach(tag -> sanitizer.id(tag.getTagId())));
                Set<String> expressions = new HashSet<>();
                Optional.ofNullable(category.getSupport().getExpress())
                        .map(Expressing::getLimitEmojiSet)
                        .ifPresent(limitEmojiSet -> limitEmojiSet
                                .forEach(expression -> assertUniqueId("expression", expression.getDisplay(), expressions)));
            });
            String configJson = gson.toJson(configAdmin);
            if (removeNullElements(gson.fromJson(configJson, JsonElement.class))) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Project configuration has an empty element in a list");
            }
            configSchemaUpgrader.upgrade(configJson);
            new ProjectImpl(new ProjectModel(
                    "validate",
                    ImmutableSet.of(),
                    configAdmin.getProjectId(),
                    "validate",
                    configAdmin.getSchemaVersion(),
                    ImmutableSet.of(),
                    configJson,
                    PROJECT_VERSION_LATEST,
                    null,
                    null,
                    null));
        } catch (ApiException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Project configuration is invalid", ex);
        }
    }

    /**
     * @return Whether any list contained a null
     */
    private static boolean removeNullElements(JsonElement element) {
        boolean removed = false;
        if (element.isJsonArray()) {
            for (Iterator<JsonElement> iterator = element.getAsJsonArray().iterator(); iterator.hasNext(); ) {
                JsonElement child = iterator.next();
                if (child.isJsonNull()) {
                    iterator.remove();
                    removed = true;
                } else {
                    removed |= removeNullElements(child);
                }
            }
        } else if (element.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
                removed |= removeNullElements(entry.getValue());
            }
        }
        return removed;
    }

    private void assertUniqueId(String name, String id, Set<String> seenIds) {
        if (id == null) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Project configuration has a " + name + " without an ID");
        }
        sanitizer.id(id);
        if (!seenIds.add(id)) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Project configuration has more than one " + name + " '" + id + "'");
        }
    }

    @Override
    public Project createProject(String accountId, String projectId, VersionedConfigAdmin versionedConfigAdmin) {
        validateConfig(versionedConfigAdmin.getConfig());
        String subdomain = versionedConfigAdmin.getConfig().getSlug();
        Optional<String> domainOpt = Optional.ofNullable(Strings.emptyToNull(versionedConfigAdmin.getConfig().getDomain()));
        ProjectModel projectModel = new ProjectModel(
                accountId,
                ImmutableSet.of(),
                projectId,
                versionedConfigAdmin.getVersion(),
                versionedConfigAdmin.getConfig().getSchemaVersion(),
                ImmutableSet.of(),
                gson.toJson(versionedConfigAdmin.getConfig()),
                PROJECT_VERSION_LATEST,
                null,
                null,
                null);
        String takenMessage = "Project name, slug or domain already taken, please choose another.";
        try {
            Set<String> slugsToClaim = new LinkedHashSet<>();
            slugsToClaim.add(subdomain);
            domainOpt.ifPresent(slugsToClaim::add);
            ImmutableList.Builder<TransactWriteItem> transactionsBuilder = ImmutableList.<TransactWriteItem>builder()
                    .addAll(claimSlugs(slugsToClaim, Set.of(), projectId, accountId, accountId, false, takenMessage))
                    .add(new TransactWriteItem().withPut(new Put()
                            .withTableName(projectSchema.tableName())
                            .withItem(projectSchema.toAttrMap(projectModel))
                            .withConditionExpression("attribute_not_exists(#partitionKey)")
                            .withExpressionAttributeNames(ImmutableMap.of("#partitionKey", projectSchema.partitionKeyName()))));
            dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(
                    transactionsBuilder.build()));
        } catch (TransactionCanceledException ex) {
            if (ex.getCancellationReasons().stream().map(CancellationReason::getCode).anyMatch(code -> "ConditionalCheckFailed".equals(code) || "TransactionConflict".equals(code))) {
                throw new ApiException(Response.Status.CONFLICT, takenMessage, ex);
            }
            throw ex;
        }
        ProjectImpl project = new ProjectImpl(projectModel);
        projectCache.put(projectId, Optional.of(project));
        slugCache.invalidate(subdomain);
        domainOpt.ifPresent(slugCache::invalidate);
        return project;
    }

    @Override
    public void validateConfigUpdate(String projectId, Optional<String> previousVersionOpt, ConfigAdmin configAdmin, boolean isSuperAdmin, Optional<String> callerAccountIdOpt) {
        validateConfig(configAdmin);
        Project project = getProject(projectId, false)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        prepareSlugChange(project, previousVersionOpt, configAdmin, isSuperAdmin, callerAccountIdOpt);
        assertEntryStatusesExist(project.getVersionedConfigAdmin().getConfig(), configAdmin);
    }

    /**
     * New posts would be assigned a status that does not exist. A reference that was already broken is let through.
     */
    private static void assertEntryStatusesExist(ConfigAdmin previous, ConfigAdmin configAdmin) {
        Set<String> alreadyMissing = getCategoriesMissingEntryStatus(previous)
                .map(Category::getCategoryId)
                .collect(Collectors.toSet());
        getCategoriesMissingEntryStatus(configAdmin)
                .filter(category -> !alreadyMissing.contains(category.getCategoryId()))
                .findFirst()
                .ifPresent(category -> {
                    throw new ApiException(Response.Status.BAD_REQUEST, "Default status of category '" + category.getName()
                            + "' does not exist, please choose another one");
                });
    }

    private static Stream<Category> getCategoriesMissingEntryStatus(ConfigAdmin configAdmin) {
        return configAdmin.getContent().getCategories().stream()
                .filter(category -> !Strings.isNullOrEmpty(category.getWorkflow().getEntryStatus()))
                .filter(category -> category.getWorkflow().getStatuses().stream()
                        .map(IdeaStatus::getStatusId)
                        .noneMatch(category.getWorkflow().getEntryStatus()::equals));
    }

    private static ImmutableSet<String> getRemovedHiddenStatuses(ConfigAdmin previous, ConfigAdmin configAdmin) {
        return Sets.difference(
                getStatuses(previous, status -> status.getDisablePublicDisplay() == Boolean.TRUE),
                getStatuses(configAdmin, status -> true)).immutableCopy();
    }

    private static ImmutableSet<String> getStatuses(ConfigAdmin configAdmin, Predicate<IdeaStatus> filter) {
        return configAdmin.getContent().getCategories().stream()
                .flatMap(category -> category.getWorkflow().getStatuses().stream()
                        .filter(filter)
                        .map(status -> packRemovedStatus(category.getCategoryId(), status.getStatusId())))
                .collect(ImmutableSet.toImmutableSet());
    }

    private static String packRemovedStatus(String categoryId, String statusId) {
        return StringSerdeUtil.mergeStrings(categoryId, statusId);
    }

    @Value
    private static class SlugChange {
        ImmutableSet<String> slugsToClaim;
        ImmutableSet<String> slugsToRelease;
        ImmutableList<TransactWriteItem> claims;
    }

    /**
     * Throws if the project was modified since the previous version or is not entitled to its new slug or custom domain.
     */
    private SlugChange prepareSlugChange(Project project, Optional<String> previousVersionOpt, ConfigAdmin configAdmin, boolean isSuperAdmin, Optional<String> callerAccountIdOpt) {
        if (project.isDeleting()) {
            throw new ApiException(Response.Status.CONFLICT, "Project is being deleted");
        }
        if (previousVersionOpt.isPresent() && !previousVersionOpt.get().equals(project.getVersion())) {
            throw new ApiException(Response.Status.PRECONDITION_FAILED, PROJECT_MODIFIED_MESSAGE);
        }

        Set<String> slugsToClaim = new LinkedHashSet<>();
        Set<String> slugsToRelease = new LinkedHashSet<>();

        Optional<String> domainPreviousOpt = Optional.ofNullable(Strings.emptyToNull(project.getVersionedConfigAdmin().getConfig().getDomain()));
        Optional<String> domainOpt = Optional.ofNullable(Strings.emptyToNull(configAdmin.getDomain()));
        if (!domainOpt.equals(domainPreviousOpt)) {
            domainOpt.ifPresent(domain -> sanitizer.domain(domain, isSuperAdmin));
            domainOpt.ifPresent(slugsToClaim::add);
            domainPreviousOpt.ifPresent(slugsToRelease::add);
        }

        String subdomainPrevious = project.getVersionedConfigAdmin().getConfig().getSlug();
        String subdomain = configAdmin.getSlug();
        if (!subdomain.equals(subdomainPrevious)) {
            sanitizer.subdomain(subdomain, isSuperAdmin);
            slugsToClaim.add(subdomain);
            slugsToRelease.add(subdomainPrevious);
        }

        slugsToRelease.remove(subdomain);
        domainOpt.ifPresent(slugsToRelease::remove);
        // Never write over a hostname that already belongs to another project
        slugsToRelease.removeIf(slug -> getSlugModel(slug, false)
                .filter(slugModel -> !project.getProjectId().equals(slugModel.getProjectId()))
                .isPresent());

        return new SlugChange(
                ImmutableSet.copyOf(slugsToClaim),
                ImmutableSet.copyOf(slugsToRelease),
                claimSlugs(slugsToClaim, slugsToRelease, project.getProjectId(), project.getAccountId(),
                        callerAccountIdOpt.orElseGet(project::getAccountId), isSuperAdmin, SLUG_TAKEN_MESSAGE));
    }

    @Override
    public void updateConfig(String projectId, Optional<String> previousVersionOpt, VersionedConfigAdmin versionedConfigAdmin, boolean isSuperAdmin, Optional<String> callerAccountIdOpt) {
        validateConfig(versionedConfigAdmin.getConfig());
        Project project = getProject(projectId, false)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        SlugChange slugChange = prepareSlugChange(project, previousVersionOpt, versionedConfigAdmin.getConfig(), isSuperAdmin, callerAccountIdOpt);
        assertEntryStatusesExist(project.getVersionedConfigAdmin().getConfig(), versionedConfigAdmin.getConfig());
        ImmutableSet<String> slugsToClaim = slugChange.getSlugsToClaim();
        ImmutableSet<String> slugsToRelease = slugChange.getSlugsToRelease();
        ImmutableList<TransactWriteItem> claims = slugChange.getClaims();

        if ((!slugsToClaim.isEmpty() || !slugsToRelease.isEmpty()) && LogUtil.rateLimitAllowLog("projectStore-slugChange")) {
            log.info("Project {} changing slug from '{}' to '{}'", projectId, slugsToRelease, slugsToClaim);
        }

        ImmutableList.Builder<TransactWriteItem> transactionsBuilder = ImmutableList.builder();
        // Claims go first, cancellation reasons are matched by index below
        transactionsBuilder.addAll(claims);

        HashMap<String, String> nameMap = Maps.newHashMap();
        HashMap<String, Object> valMap = Maps.newHashMap();
        List<String> setUpdates = Lists.newArrayList();
        // A hostname claimed after its deletion has looked them up would be left behind
        String conditionExpression = "attribute_exists(#partitionKey) AND attribute_not_exists(#deleting)";

        nameMap.put("#partitionKey", projectSchema.partitionKeyName());
        nameMap.put("#deleting", "deleting");

        nameMap.put("#configJson", "configJson");
        valMap.put(":configJson", gson.toJson(versionedConfigAdmin.getConfig()));
        setUpdates.add("#configJson = :configJson");

        nameMap.put("#version", "version");
        valMap.put(":version", versionedConfigAdmin.getVersion());
        setUpdates.add("#version = :version");

        nameMap.put("#schemaVersion", "schemaVersion");
        valMap.put(":schemaVersion", versionedConfigAdmin.getConfig().getSchemaVersion());
        setUpdates.add("#schemaVersion = :schemaVersion");

        if (ProjectAccess.isRestricted(project.getVersionedConfigAdmin().getConfig(), versionedConfigAdmin.getConfig())) {
            nameMap.put("#accessRestrictedAt", "accessRestrictedAt");
            valMap.put(":accessRestrictedAt", projectSchema.toDynamoValue("accessRestrictedAt", Instant.now()));
            setUpdates.add("#accessRestrictedAt = :accessRestrictedAt");
        }

        // Slug changes are derived from the project as read above, so it must not have changed since
        if (previousVersionOpt.isPresent() || !slugsToClaim.isEmpty() || !slugsToRelease.isEmpty()) {
            valMap.put(":previousVersion", project.getVersion());
            conditionExpression += " AND #version = :previousVersion";
        }

        String updateExpression = "SET " + String.join(", ", setUpdates);
        ImmutableSet<String> removedHiddenStatuses = getRemovedHiddenStatuses(
                project.getVersionedConfigAdmin().getConfig(), versionedConfigAdmin.getConfig());
        if (!removedHiddenStatuses.isEmpty()) {
            nameMap.put("#removedHiddenStatuses", "removedHiddenStatuses");
            valMap.put(":removedHiddenStatuses", projectSchema.toDynamoValue("removedHiddenStatuses", removedHiddenStatuses));
            updateExpression += " ADD #removedHiddenStatuses :removedHiddenStatuses";
        }
        log.trace("updateConfig with expression: {} {} {}", updateExpression, nameMap, valMap);

        transactionsBuilder.add(new TransactWriteItem().withUpdate(new Update()
                .withTableName(projectSchema.tableName())
                .withKey(ItemUtils.toAttributeValueMap(projectSchema.primaryKey(Map.of(
                        "projectId", projectId))))
                .withExpressionAttributeNames(nameMap)
                .withExpressionAttributeValues(ItemUtils.fromSimpleMap(valMap))
                .withUpdateExpression(updateExpression)
                .withConditionExpression(conditionExpression)));

        Instant now = Instant.now();
        Instant resolveUntil = now.plus(config.slugExpireAfterMigration());
        slugsToRelease.forEach(slug -> {
            Long claimedEpochSec = getSlugModel(slug, false).map(SlugModel::getClaimedEpochSec).orElse(null);
            boolean isReserved = claimedEpochSec == null
                    || !Instant.ofEpochSecond(claimedEpochSec).plus(config.slugReserveMinHeld()).isAfter(now);
            transactionsBuilder.add(new TransactWriteItem().withPut(new Put()
                    .withTableName(slugSchema.tableName())
                    .withItem(slugSchema.toAttrMap(new SlugModel(
                            slug,
                            projectId,
                            (isReserved ? resolveUntil.plus(config.slugReserveAfterMigration()) : resolveUntil).getEpochSecond(),
                            resolveUntil.getEpochSecond(),
                            claimedEpochSec)))
                    .withConditionExpression("attribute_not_exists(#partitionKey) OR #projectId = :projectId")
                    .withExpressionAttributeNames(Map.of(
                            "#partitionKey", slugSchema.partitionKeyName(),
                            "#projectId", "projectId"))
                    .withExpressionAttributeValues(Map.of(
                            ":projectId", new AttributeValue(projectId)))));
            if (isCustomDomain(slug)) {
                transactionsBuilder.add(new TransactWriteItem().withPut(new Put()
                        .withTableName(releasedDomainSchema.tableName())
                        .withItem(releasedDomainSchema.toAttrMap(new ReleasedDomainModel(slug, project.getAccountId())))));
            }
        });

        try {
            dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(transactionsBuilder.build()));
        } catch (TransactionCanceledException ex) {
            List<CancellationReason> reasons = ex.getCancellationReasons();
            if (reasons.stream().limit(claims.size()).map(CancellationReason::getCode).anyMatch("ConditionalCheckFailed"::equals)) {
                throw new ApiException(Response.Status.CONFLICT, SLUG_TAKEN_MESSAGE, ex);
            }
            if (reasons.stream().map(CancellationReason::getCode).anyMatch(code -> "ConditionalCheckFailed".equals(code) || "TransactionConflict".equals(code))) {
                throw new ApiException(Response.Status.PRECONDITION_FAILED, PROJECT_MODIFIED_MESSAGE, ex);
            }
            throw ex;
        } finally {
            slugCache.invalidateAll(slugsToClaim);
            slugCache.invalidateAll(slugsToRelease);
            projectCache.invalidate(projectId);
        }
    }

    @Override
    public void addWebhookListener(String projectId, WebhookListener listener) {
        try {
            updateWebhookListener(projectId, listener, true);
        } catch (ConditionalCheckFailedException ex) {
            if (!getProject(projectId, false).isPresent()) {
                throw new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner", ex);
            }
            throw new ApiException(Response.Status.BAD_REQUEST, "Maximum number of webhook listeners reached, please remove unused ones", ex);
        }
    }

    @Override
    public void removeWebhookListener(String projectId, WebhookListener listener) {
        updateWebhookListener(projectId, listener, false);
    }

    private void updateWebhookListener(String projectId, WebhookListener listener, boolean set) {
        String packedListener = packWebhookListener(listener);
        ValueMap valueMap = new ValueMap().withStringSet(":webhookListener", packedListener);
        String conditionExpression = "attribute_exists(#partitionKey)";
        if (set) {
            // Subscribing an existing listener again must keep succeeding even when at the limit
            conditionExpression += " AND (attribute_not_exists(#webhookListeners)"
                    + " OR size(#webhookListeners) < :listenersMax"
                    + " OR contains(#webhookListeners, :listener))";
            valueMap.withInt(":listenersMax", config.webhookListenersMax())
                    .withString(":listener", packedListener);
        }
        projectSchema.table().updateItem(new UpdateItemSpec()
                .withPrimaryKey(projectSchema.primaryKey(Map.of("projectId", projectId)))
                .withConditionExpression(conditionExpression)
                .withUpdateExpression((set ? "ADD" : "DELETE") + " #webhookListeners :webhookListener")
                .withNameMap(new NameMap()
                        .with("#webhookListeners", "webhookListeners")
                        .with("#partitionKey", projectSchema.partitionKeyName()))
                .withValueMap(valueMap)
                .withReturnValues(ReturnValue.ALL_NEW));
        projectCache.invalidate(projectId);
    }

    @Override
    public void markProjectDeleting(String projectId) {
        try {
            projectSchema.table().updateItem(new UpdateItemSpec()
                    .withPrimaryKey(projectSchema.primaryKey(Map.of("projectId", projectId)))
                    .withConditionExpression("attribute_exists(#partitionKey)")
                    .withUpdateExpression("SET #deleting = :deleting")
                    .withNameMap(new NameMap()
                            .with("#deleting", "deleting")
                            .with("#partitionKey", projectSchema.partitionKeyName()))
                    .withValueMap(new ValueMap().withBoolean(":deleting", true)));
        } catch (ConditionalCheckFailedException ex) {
            log.info("Project {} already deleted", projectId);
        }
        projectCache.invalidate(projectId);
    }

    private void recordReleasedDomainIfUnknown(String domain, String accountId) {
        try {
            releasedDomainSchema.table().putItem(new PutItemSpec()
                    .withItem(releasedDomainSchema.toItem(new ReleasedDomainModel(domain, accountId)))
                    .withConditionExpression("attribute_not_exists(#partitionKey)")
                    .withNameMap(new NameMap().with("#partitionKey", releasedDomainSchema.partitionKeyName())));
        } catch (ConditionalCheckFailedException ex) {
            log.debug("Release of domain {} already recorded", domain);
        }
    }

    @Extern
    @Override
    public void deleteProject(String projectId) {
        ImmutableSet<SlugModel> slugs = StreamSupport.stream(slugByProjectSchema.index().query(new QuerySpec()
                                .withHashKey(slugByProjectSchema.partitionKey(Map.of(
                                        "projectId", projectId)))
                                .withRangeKeyCondition(new RangeKeyCondition(slugByProjectSchema.rangeKeyName())
                                        .beginsWith(slugByProjectSchema.rangeValuePartial(Map.of()))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(slugByProjectSchema::fromItem)
                .filter(slug -> projectId.equals(slug.getProjectId()))
                .collect(ImmutableSet.toImmutableSet());

        // Must precede deleting anything, a retry after a partial deletion no longer knows the owner
        getProject(projectId, false).ifPresent(project -> {
            slugs.stream()
                    .map(SlugModel::getSlug)
                    .filter(DynamoProjectStore::isCustomDomain)
                    .forEach(domain -> releasedDomainSchema.table().putItem(new PutItemSpec()
                            .withItem(releasedDomainSchema.toItem(new ReleasedDomainModel(domain, project.getAccountId())))));
            // Projects saved in the past may have lost the slug of their domain
            Optional.ofNullable(Strings.emptyToNull(project.getVersionedConfigAdmin().getConfig().getDomain()))
                    .filter(DynamoProjectStore::isCustomDomain)
                    .filter(domain -> getSlugModel(domain, false).isEmpty())
                    .ifPresent(domain -> recordReleasedDomainIfUnknown(domain, project.getAccountId()));
        });

        // Delete Slug
        Iterables.partition(slugs, DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(slugsBatch -> {
                    TableWriteItems tableWriteItems = new TableWriteItems(slugSchema.tableName());
                    slugsBatch.stream()
                            .map(slugModel -> slugSchema.primaryKey(Map.of(
                                    "slug", slugModel.getSlug())))
                            .forEach(tableWriteItems::addPrimaryKeyToDelete);
                    singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(tableWriteItems));
                    slugsBatch.stream().map(SlugModel::getSlug).forEach(slugCache::invalidate);
                });

        // Delete project last, an interrupted deletion can only be repeated while the project still exists
        projectSchema.table().deleteItem(new DeleteItemSpec()
                .withPrimaryKey(projectSchema.primaryKey(ImmutableMap.of(
                        "projectId", projectId))));
        projectCache.invalidate(projectId);
    }

    @Override
    public InvitationModel createInvitation(String projectId, String invitedEmail, String inviteeName, String inviterAccountId) {
        Project project = getProject(projectId, true).orElseThrow();
        InvitationModel invitation = new InvitationModel(
                getInvitations(projectId).stream()
                        .filter(Predicate.not(InvitationModel::isAccepted))
                        .filter(pending -> AdminEmailIdentity.canonical(pending.getInvitedEmail()).equals(AdminEmailIdentity.canonical(invitedEmail)))
                        .map(InvitationModel::getInvitationId)
                        .findFirst()
                        .orElseGet(this::genInvitationId),
                projectId,
                invitedEmail,
                inviteeName,
                projectUtil.getProjectName(project.getVersionedConfigAdmin().getConfig()),
                null,
                Instant.now().plus(config.invitationExpireAfterCreation()).getEpochSecond(),
                inviterAccountId);
        try {
            invitationSchema.table().putItem(new PutItemSpec()
                    .withItem(invitationSchema.toItem(invitation))
                    .withConditionExpression("attribute_not_exists(#isAcceptedByAccountId)")
                    .withNameMap(new NameMap().with("#isAcceptedByAccountId", "isAcceptedByAccountId")));
        } catch (ConditionalCheckFailedException ex) {
            throw new ApiException(Response.Status.CONFLICT, "Invitation was just accepted", ex);
        }
        return invitation;
    }

    @Override
    public Optional<InvitationModel> getInvitation(String invitationId) {
        return Optional.ofNullable(invitationSchema
                        .fromItem(invitationSchema
                                .table().getItem(invitationSchema
                                        .primaryKey(Map.of(
                                                "invitationId", invitationId)))))
                .filter(invitation -> {
                    if (invitation.getTtlInEpochSec() < Instant.now().getEpochSecond()) {
                        log.debug("DynamoDB has an expired invitation with expiry {}", invitation.getTtlInEpochSec());
                        return false;
                    }
                    return true;
                });
    }

    @Override
    public ImmutableList<InvitationModel> getInvitations(String projectId) {
        return StreamSupport.stream(invitationByProjectSchema.index().query(new QuerySpec()
                                .withHashKey(invitationByProjectSchema.partitionKey(Map.of(
                                        "projectId", projectId)))
                                .withRangeKeyCondition(new RangeKeyCondition(invitationByProjectSchema.rangeKeyName())
                                        .beginsWith(invitationByProjectSchema.rangeValuePartial(Map.of()))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(invitationByProjectSchema::fromItem)
                .filter(invitation -> {
                    if (invitation.getTtlInEpochSec() < Instant.now().getEpochSecond()) {
                        log.debug("DynamoDB has an expired invitation with expiry {}", invitation.getTtlInEpochSec());
                        return false;
                    }
                    return true;
                })
                .collect(ImmutableList.toImmutableList());
    }

    @Override
    public String acceptInvitation(String invitationId, String accepteeAccountId, Optional<Long> teammatesMaxOpt) {
        InvitationModel invitation = getInvitation(invitationId)
                .filter(Predicate.not(InvitationModel::isAccepted))
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Invitation expired"));
        com.smotana.clearflask.store.AccountStore.Account acceptingAccount = accountStore.getAccount(accepteeAccountId, false)
                .orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED));
        if (!Boolean.TRUE.equals(acceptingAccount.getEmailVerified())) {
            throw new ApiException(Response.Status.FORBIDDEN, "Verify your email address before accepting a project invitation.");
        }
        if (invitation.getInviterAccountId() != null
                && !getProject(invitation.getProjectId(), false)
                .filter(project -> project.isAdmin(invitation.getInviterAccountId()))
                .isPresent()) {
            throw new ApiException(Response.Status.NOT_FOUND, "Invitation expired");
        }
        // Read the proven identity from storage; never trust a caller-supplied email claim.
        if (!AdminEmailIdentity.canonical(invitation.getInvitedEmail())
                .equals(AdminEmailIdentity.canonical(acceptingAccount.getEmail()))) {
            throw new ApiException(Response.Status.FORBIDDEN, "Sign in with the invited email address");
        }
        String projectCondition = "attribute_exists(#partitionKey) AND #accountId <> :adminAccountId";
        ImmutableMap.Builder<String, AttributeValue> projectValues = ImmutableMap.<String, AttributeValue>builder()
                .put(":adminAccountId", projectSchema.toAttrValue("adminsAccountIds", ImmutableSet.of(accepteeAccountId)));
        if (teammatesMaxOpt.isPresent()) {
            // Several invitations may be accepted at the same time
            projectCondition += " AND (attribute_not_exists(#adminsAccountIds) OR size(#adminsAccountIds) < :adminsMax OR contains(#adminsAccountIds, :adminId))";
            // Owner is not among the admins
            projectValues.put(":adminsMax", new AttributeValue().withN(Long.toString(teammatesMaxOpt.get() - 1)));
            projectValues.put(":adminId", new AttributeValue(accepteeAccountId));
        }
        try {
            dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(ImmutableList.<TransactWriteItem>builder()
                .add(new TransactWriteItem().withUpdate(new Update()
                        .withTableName(projectSchema.tableName())
                        .withKey(ItemUtils.toAttributeValueMap(projectSchema.primaryKey(Map.of(
                                "projectId", invitation.getProjectId()))))
                        .withConditionExpression(projectCondition)
                        .withUpdateExpression("ADD #adminsAccountIds :adminAccountId")
                        .withExpressionAttributeNames(Map.of(
                                "#partitionKey", projectSchema.partitionKeyName(),
                                "#accountId", "accountId",
                                "#adminsAccountIds", "adminsAccountIds"))
                        .withExpressionAttributeValues(projectValues.build())))
                .add(new TransactWriteItem().withUpdate(new Update()
                        .withTableName(invitationSchema.tableName())
                        .withKey(ItemUtils.toAttributeValueMap(invitationSchema.primaryKey(Map.of(
                                "invitationId", invitationId))))
                        .withConditionExpression("attribute_exists(#partitionKey) AND attribute_not_exists(#isAcceptedByAccountId) AND #ttlInEpochSec > :now")
                        .withUpdateExpression("SET #isAcceptedByAccountId = :isAcceptedByAccountId, #ttlInEpochSec = :ttlInEpochSec")
                        .withExpressionAttributeNames(Map.of(
                                "#partitionKey", invitationSchema.partitionKeyName(),
                                "#isAcceptedByAccountId", "isAcceptedByAccountId",
                                "#ttlInEpochSec", "ttlInEpochSec"))
                        .withExpressionAttributeValues(Map.of(
                                ":now", invitationSchema.toAttrValue("ttlInEpochSec", Instant.now().getEpochSecond()),
                                ":isAcceptedByAccountId", invitationSchema.toAttrValue("isAcceptedByAccountId", accepteeAccountId),
                                ":ttlInEpochSec", invitationSchema.toAttrValue("ttlInEpochSec",
                                        Instant.now().plus(config.invitationExpireAfterAccepted()).getEpochSecond())))))
                .build()));
        } catch (TransactionCanceledException ex) {
            if (teammatesMaxOpt.isPresent()
                    && getProject(invitation.getProjectId(), false)
                    .filter(project -> project.getModel().getAdminsAccountIds().size() >= teammatesMaxOpt.get() - 1)
                    .isPresent()) {
                throw new ApiException(Response.Status.BAD_REQUEST, "This project has reached the teammate limit of its plan", ex);
            }
            throw ex;
        }
        projectCache.invalidate(invitation.getProjectId());
        return invitation.getProjectId();
    }

    @Override
    public void revokeInvitation(String projectId, String invitationId) {
        invitationSchema.table().deleteItem(new DeleteItemSpec()
                .withConditionExpression("attribute_exists(#partitionKey) AND #projectId = :projectId")
                .withNameMap(Map.of(
                        "#partitionKey", invitationSchema.partitionKeyName(),
                        "#projectId", "projectId"))
                .withValueMap(Map.of(":projectId", projectId))
                .withPrimaryKey(invitationSchema.primaryKey(Map.of("invitationId", invitationId))));
    }

    @Override
    public Project addAdmin(String projectId, String adminAccountId) {
        Project project = new ProjectImpl(projectSchema.fromItem(projectSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(projectSchema.primaryKey(Map.of("projectId", projectId)))
                        .withConditionExpression("attribute_exists(#partitionKey) AND #accountId <> :adminAccountId")
                        .withUpdateExpression("ADD #adminsAccountIds :adminAccountId")
                        .withNameMap(Map.of(
                                "#partitionKey", projectSchema.partitionKeyName(),
                                "#accountId", "accountId",
                                "#adminsAccountIds", "adminsAccountIds"))
                        .withValueMap(Map.of(
                                ":adminAccountId", projectSchema.toDynamoValue("adminsAccountIds", ImmutableSet.of(adminAccountId))))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem()));
        projectCache.put(projectId, Optional.of(project));
        return project;
    }

    @Override
    public Project removeAdmin(String projectId, String adminAccountId) {
        Project project = new ProjectImpl(projectSchema.fromItem(projectSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(projectSchema.primaryKey(Map.of("projectId", projectId)))
                        .withConditionExpression("attribute_exists(#partitionKey)")
                        .withUpdateExpression("DELETE #adminsAccountIds :adminAccountId")
                        .withNameMap(Map.of(
                                "#partitionKey", projectSchema.partitionKeyName(),
                                "#adminsAccountIds", "adminsAccountIds"))
                        .withValueMap(Map.of(
                                ":adminAccountId", projectSchema.toDynamoValue("adminsAccountIds", ImmutableSet.of(adminAccountId))))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem()));
        projectCache.put(projectId, Optional.of(project));
        return project;
    }

    @Override
    public Project changeOwner(String projectId, String newOwnerAccountId) {
        Project project = new ProjectImpl(projectSchema.fromItem(projectSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(projectSchema.primaryKey(Map.of("projectId", projectId)))
                        .withConditionExpression("attribute_exists(#partitionKey) AND #accountId <> :newOwnerAccountId")
                        .withUpdateExpression("SET #accountId = :newOwnerAccountId")
                        .withNameMap(Map.of(
                                "#partitionKey", projectSchema.partitionKeyName(),
                                "#accountId", "accountId"))
                        .withValueMap(Map.of(
                                ":newOwnerAccountId", projectSchema.toDynamoValue("accountId", newOwnerAccountId)))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem()));
        projectCache.put(projectId, Optional.of(project));
        return project;
    }

    private String packWebhookListener(WebhookListener listener) {
        return StringSerdeUtil.mergeStrings(listener.getResourceType().name(), listener.getEventType(), listener.getUrl());
    }

    private Optional<WebhookListener> unpackWebhookListener(String listenerStr) {
        String[] listenerParts = StringSerdeUtil.unMergeString(listenerStr);
        if (listenerParts.length != 3) {
            return Optional.empty();
        }
        return Optional.of(new WebhookListener(
                ResourceType.valueOf(listenerParts[0]),
                listenerParts[1],
                listenerParts[2]));
    }

    /**
     * For loading many projects at once, one that is broken must not take the rest down with it. Failures that are not
     * caused by the project itself are thrown, the project would otherwise appear to be gone.
     */
    private Optional<Project> getProjectIfLoadable(ProjectModel projectModel) {
        try {
            return Optional.of(getProjectWithUpgrade(projectModel));
        } catch (SdkBaseException | ElasticsearchException | ApiException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            if (LogUtil.rateLimitAllowLog("projectStore-notLoadable-" + projectModel.getProjectId())) {
                log.error("Skipping project {}, failed to load", projectModel.getProjectId(), ex);
            }
            return Optional.empty();
        }
    }

    private Project getProjectWithUpgrade(ProjectModel projectModel) {
        // Upgrade config schema if necessary
        Optional<String> configUpgradedOpt = configSchemaUpgrader.upgrade(projectModel.getConfigJson());
        if (configUpgradedOpt.isPresent()) {
            projectModel = projectModel.toBuilder()
                    .configJson(configUpgradedOpt.get())
                    .build();
            try {
                projectSchema.table().putItem(new PutItemSpec()
                        .withItem(projectSchema.toItem(projectModel))
                        .withConditionExpression("#version = :version")
                        .withNameMap(Map.of("#version", "version"))
                        .withValueMap(Map.of(":version", projectModel.getVersion())));
            } catch (ConditionalCheckFailedException ex) {
                log.warn("Writing upgraded project failed, will let someone else upgrade it later", ex);
            }
            projectCache.invalidate(projectModel.getProjectId());
        }

        // Upgrade project if necessary
        Optional<Long> projectVersionUpgradedOpt = projectUpgrader.upgrade(projectModel);
        if (projectVersionUpgradedOpt.isPresent()) {
            projectModel = projectModel.toBuilder()
                    .projectVersion(projectVersionUpgradedOpt.get())
                    .build();
            projectSchema.table().updateItem(new UpdateItemSpec()
                    .withPrimaryKey(projectSchema.primaryKey(Map.of(
                            "projectId", projectModel.getProjectId())))
                    .withNameMap(Map.of("#projectVersion", "projectVersion"))
                    .withValueMap(Map.of(":projectVersion", projectModel.getProjectVersion()))
                    .withUpdateExpression("SET #projectVersion = :projectVersion"));
        }

        return new ProjectImpl(projectModel);
    }

    @EqualsAndHashCode(of = {"accountId", "projectId", "version"})
    @ToString(of = {"accountId", "projectId", "version"})
    private class ProjectImpl implements Project {
        private static final double EXPRESSION_WEIGHT_DEFAULT = 1d;
        private final ProjectModel model;
        private final String accountId;
        private final String projectId;
        private final String version;
        private final VersionedConfig versionedConfig;
        private final VersionedConfigAdmin versionedConfigAdmin;
        private final ImmutableMap<String, ImmutableMap<String, Double>> categoryExpressionToWeight;
        private final ImmutableMap<String, Category> categories;
        /** By category id and status id */
        private final ImmutableTable<String, String, IdeaStatus> statuses;
        private final Function<String, String> intercomEmailToIdentityFun;
        private final ImmutableMap<String, ImmutableSet<WebhookListener>> webhookEventToListeners;

        private ProjectImpl(ProjectModel projectModel) {
            this.model = projectModel;
            this.accountId = projectModel.getAccountId();
            this.projectId = projectModel.getProjectId();
            this.version = projectModel.getVersion();
            // Can no longer be saved, but a config saved in the past has to load for it to be corrected
            JsonElement configJson = gson.fromJson(projectModel.getConfigJson(), JsonElement.class);
            if (removeNullElements(configJson)) {
                log.warn("Project {} config has null elements, ignoring them", projectId);
            }
            this.versionedConfig = new VersionedConfig(gson.fromJson(configJson, com.smotana.clearflask.api.model.Config.class), projectModel.getVersion());
            this.versionedConfigAdmin = new VersionedConfigAdmin(gson.fromJson(configJson, ConfigAdmin.class), projectModel.getVersion());
            this.categoryExpressionToWeight = this.versionedConfig.getConfig().getContent().getCategories().stream()
                    .filter(category -> category.getSupport().getExpress() != null)
                    .filter(category -> category.getSupport().getExpress().getLimitEmojiSet() != null)
                    .collect(ImmutableMap.toImmutableMap(
                            Category::getCategoryId,
                            category -> category.getSupport().getExpress().getLimitEmojiSet().stream()
                                    .collect(ImmutableMap.toImmutableMap(
                                            Expression::getDisplay,
                                            Expression::getWeight,
                                            this::keepFirstDuplicate)),
                            this::keepFirstDuplicate));
            this.categories = this.versionedConfig.getConfig().getContent().getCategories().stream()
                    .collect(ImmutableMap.toImmutableMap(
                            Category::getCategoryId,
                            c -> c,
                            this::keepFirstDuplicate));

            com.google.common.collect.Table<String, String, IdeaStatus> statusesById = HashBasedTable.create();
            this.versionedConfig.getConfig().getContent().getCategories().forEach(category ->
                    category.getWorkflow().getStatuses().forEach(status ->
                            statusesById.row(category.getCategoryId()).putIfAbsent(status.getStatusId(), status)));
            this.statuses = ImmutableTable.copyOf(statusesById);
            this.intercomEmailToIdentityFun = Optional.ofNullable(Strings.emptyToNull(this.versionedConfigAdmin.getConfig().getIntercomIdentityVerificationSecret()))
                    .map(intercomUtil::getEmailToIdentityFun)
                    .orElse((email) -> null);
            this.webhookEventToListeners = projectModel.getWebhookListeners() == null
                    ? ImmutableMap.of()
                    : ImmutableMap.copyOf(projectModel.getWebhookListeners().stream()
                    .map(DynamoProjectStore.this::unpackWebhookListener)
                    .flatMap(Optional::stream)
                    .collect(Collectors.groupingBy(
                            l -> webhookListenerSearchKey(l.getResourceType(), l.getEventType()),
                            Collectors.mapping(l -> l, ImmutableSet.toImmutableSet()))));
        }

        /**
         * Duplicate ids can no longer be saved, but a config saved in the past has to load for it to be corrected.
         */
        private <T> T keepFirstDuplicate(T first, T duplicate) {
            if (LogUtil.rateLimitAllowLog("projectStore-duplicateId-" + projectId)) {
                log.warn("Project {} config has duplicate ids, ignoring all but the first", projectId);
            }
            return first;
        }

        @Override
        public String getName() {
            return projectUtil.getProjectName(versionedConfigAdmin.getConfig());
        }

        @Override
        public String getLink() {
            return "https://" + getHostname();
        }

        @Override
        public ProjectModel getModel() {
            return model;
        }

        @Override
        public String getAccountId() {
            return accountId;
        }

        @Override
        public boolean isAdmin(String accountId) {
            return model.getAccountId().equals(accountId)
                    || model.getAdminsAccountIds().contains(accountId);
        }

        @Override
        public boolean isDeleting() {
            return Boolean.TRUE.equals(model.getDeleting());
        }

        @Override
        public String getProjectId() {
            return projectId;
        }

        @Override
        public String getVersion() {
            return version;
        }

        public VersionedConfig getVersionedConfig() {
            return versionedConfig;
        }

        public VersionedConfigAdmin getVersionedConfigAdmin() {
            return versionedConfigAdmin;
        }

        @Override
        public double getCategoryExpressionWeight(String category, String expression) {
            ImmutableMap<String, Double> expressionToWeight = categoryExpressionToWeight.get(category);
            if (expressionToWeight == null) {
                return EXPRESSION_WEIGHT_DEFAULT;
            }
            return expressionToWeight.getOrDefault(expression, EXPRESSION_WEIGHT_DEFAULT);
        }

        @Override
        public ImmutableCollection<Category> getCategories() {
            return categories.values();
        }

        @Override
        public Optional<Category> getCategory(String categoryId) {
            return Optional.ofNullable(categories.get(categoryId));
        }

        @Override
        public Optional<IdeaStatus> getStatus(String categoryId, String statusId) {
            return Optional.ofNullable(this.statuses.get(categoryId, statusId));
        }

        @Override
        public boolean isStatusHidden(String categoryId, @Nullable String statusId) {
            if (Strings.isNullOrEmpty(statusId)) {
                return false;
            }
            return getStatus(categoryId, statusId)
                    .map(status -> status.getDisablePublicDisplay() == Boolean.TRUE)
                    .orElseGet(() -> model.getRemovedHiddenStatuses() != null
                            && model.getRemovedHiddenStatuses().contains(packRemovedStatus(categoryId, statusId)));
        }

        @Override
        public ImmutableSet<String> getHiddenStatusIds() {
            Map<Boolean, Set<String>> statusIdsByHidden = this.versionedConfig.getConfig().getContent().getCategories().stream()
                    .flatMap(category -> category.getWorkflow().getStatuses().stream())
                    .collect(Collectors.partitioningBy(
                            status -> status.getDisablePublicDisplay() == Boolean.TRUE,
                            Collectors.mapping(IdeaStatus::getStatusId, Collectors.toSet())));
            Optional.ofNullable(model.getRemovedHiddenStatuses()).orElse(ImmutableSet.of()).stream()
                    .map(StringSerdeUtil::unMergeString)
                    // The status may be back
                    .filter(categoryAndStatusId -> getStatus(categoryAndStatusId[0], categoryAndStatusId[1]).isEmpty())
                    .forEach(categoryAndStatusId -> statusIdsByHidden.get(true).add(categoryAndStatusId[1]));
            return Sets.difference(statusIdsByHidden.get(true), statusIdsByHidden.get(false)).immutableCopy();
        }

        @Override
        public boolean isVotingAllowed(VoteValue voteValue, String categoryId, Optional<String> statusIdOpt) {
            Optional<Voting> votingOpt = Optional.ofNullable(getCategory(categoryId)
                    .orElseThrow(() -> new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Cannot find category"))
                    .getSupport()
                    .getVote());
            if (!votingOpt.isPresent()) {
                return false;
            } else if (voteValue == VoteValue.Downvote && votingOpt.get().getEnableDownvotes() != Boolean.TRUE) {
                return false;
            }

            if (statusIdOpt.isPresent()) {
                // The status may have been removed since
                if (getStatus(categoryId, statusIdOpt.get())
                        .filter(status -> status.getDisableVoting() == Boolean.TRUE)
                        .isPresent()) {
                    return false;
                }
            }

            return true;
        }

        @Override
        public boolean isExpressingAllowed(String categoryId, Optional<String> statusIdOpt) {
            Optional<Expressing> expressOpt = Optional.ofNullable(getCategory(categoryId)
                    .orElseThrow(() -> new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Cannot find category"))
                    .getSupport()
                    .getExpress());
            if (!expressOpt.isPresent()) {
                return false;
            }

            if (statusIdOpt.isPresent()) {
                // The status may have been removed since
                if (getStatus(categoryId, statusIdOpt.get())
                        .filter(status -> status.getDisableExpressions() == Boolean.TRUE)
                        .isPresent()) {
                    return false;
                }
            }

            return true;
        }

        @Override
        public boolean isFundingAllowed(String categoryId, Optional<String> statusIdOpt) {
            boolean fundAllowed = getCategory(categoryId)
                    .orElseThrow(() -> new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Cannot find category"))
                    .getSupport()
                    .getFund();
            if (!fundAllowed) {
                return false;
            }

            if (statusIdOpt.isPresent()) {
                // The status may have been removed since
                if (getStatus(categoryId, statusIdOpt.get())
                        .filter(status -> status.getDisableFunding() == Boolean.TRUE)
                        .isPresent()) {
                    return false;
                }
            }

            return true;
        }

        @Override
        public void areTagsAllowedByUser(List<String> tagIds, String categoryId) throws ApiException {
            if (tagIds == null || tagIds.isEmpty()) {
                return;
            }
            Optional<Category> categoryOpt = getCategory(categoryId);
            if (!categoryOpt.isPresent()) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Cannot find this category");
            }
            categoryOpt.stream()
                    .map(Category::getTagging)
                    .flatMap(tagging -> tagging.getTagGroups().stream())
                    .forEach(group -> {
                        if (group.getMaxRequired() == null && group.getMinRequired() == null && group.getUserSettable()) {
                            return;
                        }
                        long tagsInGroupCount = tagIds.stream()
                                .filter(tagId -> group.getTagIds().contains(tagId))
                                .count();
                        if (!group.getUserSettable() && tagsInGroupCount > 0L) {
                            throw new ApiException(Response.Status.BAD_REQUEST, "Tags for " + group.getName() + " are not allowed");
                        }
                        if (group.getMaxRequired() != null && group.getMaxRequired() < tagsInGroupCount) {
                            throw new ApiException(Response.Status.BAD_REQUEST, "Maximum tags for " + group.getName() + " is " + group.getMaxRequired());
                        }
                        if (group.getMinRequired() != null && group.getMinRequired() > tagsInGroupCount) {
                            throw new ApiException(Response.Status.BAD_REQUEST, "Minimum tags for " + group.getName() + " is " + group.getMinRequired());
                        }
                    });

        }

        @Override
        public Function<String, String> getIntercomEmailToIdentityFun() {
            return intercomEmailToIdentityFun;
        }

        @Override
        public ImmutableSet<WebhookListener> getWebhookListenerUrls(ResourceType resourceType, String event) {
            return webhookEventToListeners.getOrDefault(webhookListenerSearchKey(resourceType, event), ImmutableSet.of());
        }

        @Override
        public ImmutableSet<WebhookListener> getAllWebhookListeners() {
            return webhookEventToListeners.values().stream()
                    .flatMap(ImmutableSet::stream)
                    .collect(ImmutableSet.toImmutableSet());
        }

        @Override
        public String getHostnameFromSubdomain() {
            return versionedConfigAdmin.getConfig().getSlug() + "." + configApp.domain();
        }

        @Override
        public Optional<String> getHostnameFromDomain() {
            return Optional.ofNullable(Strings.emptyToNull(versionedConfigAdmin.getConfig().getDomain()));
        }

        private String webhookListenerSearchKey(ResourceType resourceType, String event) {
            return resourceType.name() + event;
        }

        @Override
        public String getHostname() {
            return Project.getHostname(versionedConfigAdmin.getConfig(), configApp);
        }

        @Override
        public Optional<GitHub> getGitHubIntegration() {
            return Optional.ofNullable(versionedConfigAdmin.getConfig().getGithub());
        }

        @Override
        public Optional<GitLab> getGitLabIntegration() {
            return Optional.ofNullable(versionedConfigAdmin.getConfig().getGitlab());
        }

        @Override
        public Optional<SearchEngine> getSearchEngineOverride() {
            return Optional.ofNullable(getVersionedConfigAdmin().getConfig().getForceSearchEngine())
                    .flatMap(forceSearchEngine -> {
                        switch (forceSearchEngine) {
                            case ELASTICSEARCH:
                                return Optional.of(SearchEngine.READWRITE_ELASTICSEARCH);
                            case MYSQL:
                                return Optional.of(SearchEngine.READWRITE_MYSQL);
                            case ELASTICSEARCHWRITEBOTH:
                                return Optional.of(SearchEngine.READ_ELASTICSEARCH_WRITE_BOTH);
                            case MYSQLWRITEBOTH:
                                return Optional.of(SearchEngine.READ_MYSQL_WRITE_BOTH);
                            default:
                                if (LogUtil.rateLimitAllowLog("dynamo-project-store-invalid-searchEngineOverride")) {
                                    log.warn("Invalid value for forceSearchEngine '{}' for project {}",
                                            forceSearchEngine, getProjectId());
                                }
                                return Optional.empty();
                        }
                    });
        }    }

    /**
     * One time operation to add AccountEmail's GSI 2 keys
     */
    @Extern
    @VisibleForTesting
    public long upgradeAddGsi2ToAProjectSchema() {
        Map<String, AttributeValue> exclusiveStartKey = null;
        long migrated = 0;
        do {
            ScanResult result = dynamo.scan(new ScanRequest()
                    .withLimit(DYNAMO_WRITE_BATCH_MAX_SIZE)
                    .withFilterExpression("#primaryRangeKeyName = :primaryRangeValue AND attribute_not_exists(#gsiRangeKeyName)")
                    .withExpressionAttributeNames(Map.of(
                            "#primaryRangeKeyName", projectSchema.rangeKeyName(),
                            "#gsiRangeKeyName", projectShardedSchema.rangeKeyName()))
                    .withExpressionAttributeValues(Map.of(
                            ":primaryRangeValue", new AttributeValue(projectSchema.rangeKey(Map.of()).getValue().toString())))
                    .withTableName(projectSchema.tableName())
                    .withExclusiveStartKey(exclusiveStartKey));
            exclusiveStartKey = result.getLastEvaluatedKey();
            if (!result.getItems().isEmpty()) {
                migrated += result.getItems().size();
                singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(new TableWriteItems(projectSchema.tableName())
                        .withItemsToPut(result.getItems().stream()
                                .map(projectSchema::fromAttrMap)
                                .map(projectSchema::toItem)
                                .collect(ImmutableList.toImmutableList()))));
            }
        } while (exclusiveStartKey != null && !exclusiveStartKey.isEmpty());
        return migrated;
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(ProjectStore.class).to(DynamoProjectStore.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
