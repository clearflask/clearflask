// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.amazonaws.services.dynamodbv2.AmazonDynamoDB;
import com.amazonaws.services.dynamodbv2.document.*;
import com.amazonaws.services.dynamodbv2.document.spec.*;
import com.amazonaws.services.dynamodbv2.document.utils.NameMap;
import com.amazonaws.services.dynamodbv2.document.utils.ValueMap;
import com.amazonaws.services.dynamodbv2.model.*;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Ascii;
import com.google.common.base.Charsets;
import com.google.common.base.Strings;
import com.google.common.collect.*;
import com.google.common.hash.BloomFilter;
import com.google.common.hash.Funnels;
import com.google.common.hash.HashFunction;
import com.google.common.hash.Hashing;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.gson.Gson;
import com.google.gson.GsonNonNull;
import com.google.gson.annotations.SerializedName;
import com.google.inject.Module;
import com.google.inject.*;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.name.Named;
import com.google.inject.name.Names;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.kik.config.ice.annotations.NoDefaultValue;
import com.kik.config.ice.convert.MoreConfigValueConverters;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.SearchEngine;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.elastic.ActionListeners;
import com.smotana.clearflask.store.elastic.ElasticUtil;
import com.smotana.clearflask.store.mysql.CompletionStageUtil;
import com.smotana.clearflask.store.mysql.DefaultMysqlProvider;
import com.smotana.clearflask.store.mysql.MoreSQLDataType;
import com.smotana.clearflask.store.mysql.MysqlUtil;
import com.smotana.clearflask.store.mysql.model.tables.JooqUser;
import com.smotana.clearflask.store.mysql.model.tables.records.JooqUserRecord;
import com.smotana.clearflask.util.BloomFilters;
import com.smotana.clearflask.util.BoundedCompressionCodecResolver;
import com.smotana.clearflask.util.EmailUtil;
import com.smotana.clearflask.util.Extern;
import com.smotana.clearflask.util.KeyedConcurrencyLimiter;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.util.OAuthUtil;
import com.smotana.clearflask.util.OAuthUtil.OAuthResult;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.util.WebhookService;
import io.dataspray.singletable.IndexSchema;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import io.jsonwebtoken.*;
import io.jsonwebtoken.impl.compression.GzipCompressionCodec;
import io.jsonwebtoken.security.SignatureException;
import lombok.NonNull;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.lucene.search.TotalHits;
import org.elasticsearch.action.admin.indices.delete.DeleteIndexRequest;
import org.elasticsearch.action.bulk.BulkRequest;
import org.elasticsearch.action.delete.DeleteRequest;
import org.elasticsearch.action.index.IndexRequest;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.action.support.WriteRequest;
import org.elasticsearch.action.update.UpdateRequest;
import org.elasticsearch.client.RequestOptions;
import org.elasticsearch.client.RestHighLevelClient;
import org.elasticsearch.client.indices.CreateIndexRequest;
import org.elasticsearch.client.indices.GetIndexRequest;
import org.elasticsearch.common.xcontent.XContentType;
import org.elasticsearch.index.query.BoolQueryBuilder;
import org.elasticsearch.index.query.MultiMatchQueryBuilder;
import org.elasticsearch.index.query.Operator;
import org.elasticsearch.index.query.QueryBuilders;
import org.elasticsearch.index.query.ZeroTermsQueryOption;
import org.elasticsearch.search.SearchHit;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.elasticsearch.search.sort.SortOrder;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Query;
import org.jooq.SortField;
import org.jooq.impl.SQLDataType;

import javax.annotation.Nullable;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import javax.ws.rs.core.Response;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider.DYNAMO_READ_BATCH_MAX_SIZE;
import static com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider.DYNAMO_WRITE_BATCH_MAX_SIZE;
import static com.smotana.clearflask.store.elastic.ElasticUtil.*;
import static com.smotana.clearflask.store.mysql.DefaultMysqlProvider.ID_MAX_LENGTH;
import static com.smotana.clearflask.util.ExplicitNull.orNull;

@Slf4j
@Singleton
public class DynamoElasticUserStore extends ManagedService implements UserStore {

    @Value
    public static class OAuthAuthorizationResponse {
        @NonNull
        @GsonNonNull
        @SerializedName("access_token")
        String accessToken;

        @SerializedName("refresh_token")
        String refreshToken;

        @SerializedName("expires_in")
        Long expiresIn;
    }

    public interface Config {
        /**
         * Intended for tests. Force immediate index refresh after write request.
         */
        @DefaultValue("false")
        boolean elasticForceRefresh();

        @DefaultValue("0.001")
        double voteBloomFilterFalsePositiveProbability();

        @DefaultValue("200")
        long voteBloomFilterExpectedInsertions();

        @DefaultValue("0.001")
        double commentVoteBloomFilterFalsePositiveProbability();

        @DefaultValue("100")
        long commentVoteBloomFilterExpectedInsertions();

        @DefaultValue("0.001")
        double expressBloomFilterFalsePositiveProbability();

        @DefaultValue("100")
        long expressBloomFilterExpectedInsertions();

        @DefaultValue("0.001")
        double fundBloomFilterFalsePositiveProbability();

        @DefaultValue("50")
        long fundBloomFilterExpectedInsertions();

        @NoDefaultValue
        SecretKey tokenSignerPrivKey();

        /**
         * This value can never be decreased.
         * Increase this value to match the number of DynamoDB shards.
         */
        @DefaultValue("8")
        long userCounterShardCount();

        @DefaultValue("true")
        boolean enableHistograms();
    }

    private static final String USER_INDEX = "user";
    private static final Duration SSO_TOKEN_REUSE_GRACE = Duration.ofMinutes(5);
    /** Tokens are parsed before they are authenticated, legitimate ones are far below this. */
    private static final int MAX_TOKEN_LENGTH = 16 * 1024;
    /** The mailbox a token was sent to */
    private static final String TOKEN_CLAIM_EMAIL = "eml";
    private static final int INDEXED_EMAIL_MAX_LENGTH = 255;
    private static final int BLOOM_UPDATE_MAX_ATTEMPTS = 10;
    private static final int BALANCE_UPDATE_MAX_ATTEMPTS = 10;
    private static final String OAUTH_GUID_PREFIX = "oauth:";

    private final HashFunction hashFunction = Hashing.murmur3_128(-223823442);

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private OutboundUrlGuard outboundUrlGuard;
    @Inject
    @Named("user")
    private ConfigSearch configSearch;
    @Inject
    private AmazonDynamoDB dynamo;
    @Inject
    private DynamoDB dynamoDoc;
    @Inject
    private SingleTable singleTable;
    @Inject
    private Provider<RestHighLevelClient> elastic;
    @Inject
    private ElasticUtil elasticUtil;
    @Inject
    private Gson gson;
    @Inject
    private WebhookService webhookService;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private Provider<DSLContext> mysql;
    @Inject
    private MysqlUtil mysqlUtil;

    private TableSchema<UserModel> userSchema;
    private IndexSchema<UserModel> userByProjectIdSchema;
    private TableSchema<IdentifierUser> identifierToUserIdSchema;
    private IndexSchema<IdentifierUser> identifierByProjectIdSchema;
    private TableSchema<UserSession> sessionByIdSchema;
    private IndexSchema<UserSession> sessionByUserSchema;
    private TableSchema<UserCounter> userCounterSchema;
    private CloseableHttpClient client;
    /** The request thread waits for a server chosen by the project, which must not get to hold many of them */
    private final KeyedConcurrencyLimiter oauthLimiter = new KeyedConcurrencyLimiter(5, Duration.ofSeconds(3));

    @Inject
    private void setup() {
        userSchema = singleTable.parseTableSchema(UserModel.class);
        userByProjectIdSchema = singleTable.parseGlobalSecondaryIndexSchema(2, UserModel.class);
        identifierToUserIdSchema = singleTable.parseTableSchema(IdentifierUser.class);
        identifierByProjectIdSchema = singleTable.parseGlobalSecondaryIndexSchema(2, IdentifierUser.class);
        sessionByIdSchema = singleTable.parseTableSchema(UserSession.class);
        sessionByUserSchema = singleTable.parseGlobalSecondaryIndexSchema(1, UserSession.class);
        userCounterSchema = singleTable.parseTableSchema(UserCounter.class);
    }

    @Override
    protected ImmutableSet<Class> serviceDependencies() {
        return ImmutableSet.of(DefaultMysqlProvider.class);
    }

    @Override
    protected void serviceStart() throws Exception {
        client = HttpClientBuilder.create().build();
        if (configApp.createIndexesOnStartup() && configApp.defaultSearchEngine().isWriteMysql()) {
            createIndexMysql();
        }
    }

    @Override
    protected void serviceStop() throws Exception {
        if (client != null) {
            client.close();
        }
    }

    @Extern
    @Override
    public ListenableFuture<Void> createIndex(String projectId) {
        if (projectStore.getSearchEngineForProject(projectId).isWriteElastic()) {
            return createIndexElasticSearch(projectId);
        } else {
            return Futures.immediateFuture(null);
        }
    }

    @Extern
    public void createIndexMysql() {
        log.debug("Creating Mysql table {}", USER_INDEX);
        mysql.get().createTableIfNotExists(USER_INDEX)
                .column("projectId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("userId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("name", SQLDataType.VARCHAR(255))
                .column("email", SQLDataType.VARCHAR(INDEXED_EMAIL_MAX_LENGTH))
                .column("created", MoreSQLDataType.DATETIME(6).notNull())
                .column("balance", SQLDataType.BIGINT)
                .column("isMod", SQLDataType.BOOLEAN)
                .primaryKey("projectId", "userId")
                .execute();
        mysqlUtil.createIndexIfNotExists(mysql.get().createIndex().on(JooqUser.USER, JooqUser.USER.PROJECTID));
        mysqlUtil.createIndexIfNotExists(mysql.get().createIndex().on(JooqUser.USER, JooqUser.USER.ISMOD));
    }

    @Extern
    public ListenableFuture<Void> createIndexElasticSearch(String projectId) {
        SettableFuture<Void> indexingFuture = SettableFuture.create();
        elastic.get().indices().createAsync(new CreateIndexRequest(elasticUtil.getIndexName(USER_INDEX, projectId))
                        .settings(gson.toJson(ImmutableMap.of(
                                "index", ImmutableMap.of(
                                        "analysis", ImmutableMap.of(
                                                "analyzer", ImmutableMap.of(
                                                        AUTOCOMPLETE_ANALYZER_NAME, AUTOCOMPLETE_ANALYZER
                                                ),
                                                "tokenizer", ImmutableMap.of(
                                                        AUTOCOMPLETE_TOKENIZER_NAME, AUTOCOMPLETE_TOKENIZER
                                                ))))), XContentType.JSON)
                        .mapping(gson.toJson(ImmutableMap.of(
                                "dynamic", "false",
                                "properties", ImmutableMap.builder()
                                        .put("name", ImmutableMap.of(
                                                "type", "text",
                                                "analyzer", AUTOCOMPLETE_ANALYZER_NAME,
                                                "index_prefixes", ImmutableMap.of(
                                                        "min_chars", 1,
                                                        "max_chars", 4)))
                                        .put("email", ImmutableMap.of(
                                                "type", "text",
                                                "analyzer", AUTOCOMPLETE_ANALYZER_NAME,
                                                "index_prefixes", ImmutableMap.of(
                                                        "min_chars", 1,
                                                        "max_chars", 4)))
                                        .put("created", ImmutableMap.of(
                                                "type", "date",
                                                "format", "epoch_second"))
                                        .put("balance", ImmutableMap.of(
                                                "type", "double"))
                                        .put("isMod", ImmutableMap.of(
                                                "type", "boolean"))
                                        .build())), XContentType.JSON),
                RequestOptions.DEFAULT,
                ActionListeners.fromFuture(indexingFuture, elasticUtil::isIndexAlreadyExistsException));
        return indexingFuture;
    }

    @Extern
    @Override
    public void repopulateIndex(String projectId, boolean deleteExistingIndex, boolean repopulateElasticSearch, boolean repopulateMysql) throws Exception {
        log.info("Repopulating index for project {} deleteExistingIndex {} repopulateElasticSearch {} repopulateMysql {}",
                projectId, deleteExistingIndex, repopulateElasticSearch, repopulateMysql);
        if (repopulateElasticSearch) {
            boolean indexAlreadyExists = elastic.get().indices().exists(
                    new GetIndexRequest(elasticUtil.getIndexName(USER_INDEX, projectId)),
                    RequestOptions.DEFAULT);
            if (indexAlreadyExists && deleteExistingIndex) {
                elastic.get().indices().delete(
                        new DeleteIndexRequest(elasticUtil.getIndexName(USER_INDEX, projectId)),
                        RequestOptions.DEFAULT);
            }
            if (!indexAlreadyExists || deleteExistingIndex) {
                createIndexElasticSearch(projectId).get();
            }
        }
        if (repopulateMysql && deleteExistingIndex) {
            mysql.get().deleteFrom(JooqUser.USER)
                    .where(JooqUser.USER.PROJECTID.eq(projectId))
                    .execute();
        }

        StreamSupport.stream(userByProjectIdSchema.index().query(new QuerySpec()
                                .withHashKey(userByProjectIdSchema.partitionKey(Map.of(
                                        "projectId", projectId)))
                                .withRangeKeyCondition(new RangeKeyCondition(userByProjectIdSchema.rangeKeyName())
                                        .beginsWith(userByProjectIdSchema.rangeValuePartial(Map.of()))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(userByProjectIdSchema::fromItem)
                .filter(user -> projectId.equals(user.getProjectId()))
                .forEach(user -> {
                    if (repopulateElasticSearch) {
                        try {
                            elastic.get().index(userToEsIndexRequest(user), RequestOptions.DEFAULT);
                        } catch (IOException ex) {
                            if (LogUtil.rateLimitAllowLog("dynamoelsaticuserstore-reindex-failure")) {
                                log.warn("Failed to re-index user {}", user.getUserId(), ex);
                            }
                        }
                    }
                    if (repopulateMysql) {
                        userToMysqlQuery(user).execute();
                    }
                });
    }

    @Override
    public UserAndIndexingFuture createUser(UserModel user) {
        releaseBrowserPushTokenFromOthers(user.getProjectId(), user.getUserId(), user.getBrowserPushToken());
        return createUser(user, false);
    }

    private UserAndIndexingFuture createUser(UserModel userToCreate, boolean isRetry) {
        UserModel user = userToCreate.toBuilder()
                .name(Sanitizer.limitStoredName(userToCreate.getName()))
                .build();
        try {
            dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(ImmutableList.<TransactWriteItem>builder()
                    .add(new TransactWriteItem().withPut(new Put()
                            .withTableName(userSchema.tableName())
                            .withItem(userSchema.toAttrMap(user))
                            // See toUser for one without the date
                            .withConditionExpression("attribute_not_exists(#partitionKey) OR attribute_not_exists(#created)")
                            .withExpressionAttributeNames(Map.of(
                                    "#partitionKey", userSchema.partitionKeyName(),
                                    "#created", "created"))))
                    .addAll(getUserIdentifiers(user).entrySet().stream()
                            .map(e -> new TransactWriteItem().withPut(new Put()
                                    .withTableName(identifierToUserIdSchema.tableName())
                                    .withItem(identifierToUserIdSchema.toAttrMap(toIdentifierUser(
                                            e.getKey(), e.getValue(), user.getProjectId(), user.getUserId())))
                                    .withConditionExpression("attribute_not_exists(#partitionKey)")
                                    .withExpressionAttributeNames(Map.of("#partitionKey", identifierToUserIdSchema.partitionKeyName()))))
                            .collect(ImmutableList.toImmutableList()))
                    .addAll(Optional.ofNullable(Strings.emptyToNull(user.getEmail()))
                            .filter(email -> !email.equals(toIdentifierHash(IdentifierType.EMAIL, email)))
                            .map(email -> exactEmailIsFree(user.getProjectId(), user.getUserId(), email))
                            .stream()
                            .collect(ImmutableList.toImmutableList()))
                    .build()));
        } catch (TransactionCanceledException ex) {
            if (ex.getCancellationReasons().stream().map(CancellationReason::getCode).anyMatch("ConditionalCheckFailed"::equals)) {
                // Looking them up removes the ones left behind by a deleted user
                if (!isRetry && getUserIdentifiers(user).entrySet().stream()
                        .filter(e -> getUserByIdentifier(user.getProjectId(), e.getKey(), e.getValue()).isEmpty())
                        .count() > 0L) {
                    return createUser(user, true);
                }
                throw new ApiException(Response.Status.CONFLICT, "User with your sign in details already exists, please choose another.", ex);
            }
            throw ex;
        }

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        indexUser(indexingFuture, user);

        // This should really be in the IdeaResource, but there are too many references to create a user
        webhookService.eventUserNew(user);

        return new UserAndIndexingFuture(user, indexingFuture);
    }

    @Override
    public UserModel createIntegrationUser(UserModel user) {
        try {
            return createUser(user).getUser();
        } catch (ApiException ex) {
            if (!Response.Status.CONFLICT.equals(ex.getStatus())) {
                throw ex;
            }
            // Either a concurrent event created the same user, or the email belongs to someone else
            return getUser(user.getProjectId(), user.getUserId())
                    .orElseGet(() -> createUser(user.toBuilder().email(null).build()).getUser());
        }
    }

    @Extern
    @Override
    public Optional<UserModel> getUser(String projectId, String userId) {
        return getUser(projectId, userId, false)
                .or(() -> getUser(projectId, userId, true));
    }

    @Override
    public Optional<UserModel> getUser(String projectId, String userId, boolean consistentRead) {
        return toUser(userSchema.table().getItem(new GetItemSpec()
                .withPrimaryKey(userSchema.primaryKey(Map.of(
                        "projectId", projectId,
                        "userId", userId)))
                .withConsistentRead(consistentRead)));
    }

    /**
     * Updates that raced with the deletion of a user used to leave behind a row with nothing but the updated attribute.
     * Treated as the deleted user that it is.
     */
    private Optional<UserModel> toUser(@Nullable Item item) {
        if (item == null) {
            return Optional.empty();
        }
        if (!item.isPresent("created")) {
            log.debug("Ignoring remains of a deleted user {}", item.get(userSchema.partitionKeyName()));
            return Optional.empty();
        }
        return Optional.of(userSchema.fromItem(item));
    }

    @Override
    public ImmutableMap<String, UserModel> getUsers(String projectId, ImmutableCollection<String> userIds) {
        if (userIds.isEmpty()) {
            return ImmutableMap.of();
        }
        // DynamoDB limits each batch to 100 distinct keys, including large subscriber lists.
        return StreamSupport.stream(Iterables.partition(ImmutableSet.copyOf(userIds), DYNAMO_READ_BATCH_MAX_SIZE).spliterator(), false)
                .flatMap(batch -> singleTable.retryUnprocessed(dynamoDoc.batchGetItem(new TableKeysAndAttributes(userSchema.tableName()).withPrimaryKeys(batch.stream()
                        .map(userId -> userSchema.primaryKey(Map.of(
                                "projectId", projectId,
                                "userId", userId)))
                        .toArray(PrimaryKey[]::new)))))
                .flatMap(item -> toUser(item).stream())
                .collect(ImmutableMap.toImmutableMap(
                        UserModel::getUserId,
                        i -> i));
    }

    @Override
    public Optional<UserModel> getUserByIdentifier(String projectId, IdentifierType type, String identifier) {
        String identifierHash = toIdentifierHash(type, identifier);
        if (type == IdentifierType.EMAIL && !identifierHash.equals(identifier)) {
            // Emails used to be stored in the spelling they were entered in
            return getUserByIdentifier(projectId, type, identifier, identifier)
                    .or(() -> getUserByIdentifier(projectId, type, identifier, identifierHash));
        }
        return getUserByIdentifier(projectId, type, identifier, identifierHash);
    }

    private Optional<UserModel> getUserByIdentifier(String projectId, IdentifierType type, String identifier, String identifierHash) {
        return Optional.ofNullable(identifierToUserIdSchema.fromItem(identifierToUserIdSchema.table().getItem(new GetItemSpec()
                        .withPrimaryKey(identifierToUserIdSchema.primaryKey(Map.of(
                                "projectId", projectId,
                                "type", type.getType(),
                                "identifierHash", identifierHash))))))
                .flatMap(identifierUser -> {
                    Optional<UserModel> userOpt = getUser(projectId, identifierUser.getUserId());
                    if (userOpt.isPresent() && !isIdentifiedBy(userOpt.get(), identifierUser, type, identifier)) {
                        // It may have just changed
                        userOpt = getUser(projectId, identifierUser.getUserId(), true);
                        if (userOpt.isPresent() && !isIdentifiedBy(userOpt.get(), identifierUser, type, identifier)) {
                            log.warn("Ignoring identifier of type {} that is not of its user, projectId {} userId {}",
                                    type.getType(), projectId, identifierUser.getUserId());
                            if (type != IdentifierType.GUID) {
                                deleteStaleIdentifier(userOpt.get(), identifierUser, type);
                            }
                            return Optional.empty();
                        }
                    }
                    if (userOpt.isEmpty()) {
                        log.warn("Removing identifier of type {} for non-existent user, projectId {} userId {}",
                                type.getType(), projectId, identifierUser.getUserId());
                        deleteDanglingIdentifier(identifierUser);
                    }
                    return userOpt;
                });
    }

    /** Whether the user found by an identifier is the one it was looked up for */
    private boolean isIdentifiedBy(UserModel user, IdentifierUser identifierUser, IdentifierType type, String identifier) {
        if (type == IdentifierType.EMAIL) {
            return EmailUtil.isSameAddress(identifier, user.getEmail());
        }
        if (type != IdentifierType.GUID) {
            return identifier.equals(getUserIdentifiers(user).get(type));
        }
        if (identifierUser.getIdentifierDigest() != null) {
            return identifierUser.getIdentifierDigest().equals(digestIdentifier(identifier));
        }
        if (identifier.equals(user.getSsoGuid())) {
            addIdentifierDigest(identifierUser, identifier);
            return true;
        }
        // Users can have further guids that were not recorded anywhere else. Only if this is the row of the known one, it
        // must be a different guid with the same hash.
        return Strings.isNullOrEmpty(user.getSsoGuid())
                || !hashIdentifier(user.getSsoGuid()).equals(identifierUser.getIdentifierHash());
    }

    private void addIdentifierDigest(IdentifierUser identifierUser, String identifier) {
        try {
            identifierToUserIdSchema.table().updateItem(new UpdateItemSpec()
                    .withPrimaryKey(identifierToUserIdSchema.primaryKey(identifierUser))
                    .withConditionExpression("#userId = :userId")
                    .withUpdateExpression("SET #identifierDigest = :identifierDigest")
                    .withNameMap(Map.of(
                            "#userId", "userId",
                            "#identifierDigest", "identifierDigest"))
                    .withValueMap(Map.of(
                            ":userId", identifierUser.getUserId(),
                            ":identifierDigest", digestIdentifier(identifier))));
        } catch (ConditionalCheckFailedException ex) {
            log.debug("Identifier already belongs to someone else, projectId {}", identifierUser.getProjectId());
        }
    }

    /** Parallel updates could leave a user with several identifiers of the same type. */
    private void deleteStaleIdentifier(UserModel user, IdentifierUser identifierUser, IdentifierType type) {
        String attribute = getUserAttribute(type);
        String value = getUserIdentifiers(user).get(type);
        if (value != null && toIdentifierHash(type, value).equals(identifierUser.getIdentifierHash())) {
            return;
        }
        Map<String, String> nameMap = Maps.newHashMap(Map.of("#partitionKey", userSchema.partitionKeyName()));
        Map<String, AttributeValue> valMap = Maps.newHashMap();
        String unchangedCondition = unchangedCondition(attribute, value, nameMap, valMap);
        try {
            dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(
                    new TransactWriteItem().withConditionCheck(new ConditionCheck()
                            .withTableName(userSchema.tableName())
                            .withKey(ItemUtils.toAttributeValueMap(userSchema.primaryKey(user)))
                            .withConditionExpression("attribute_exists(#partitionKey) AND " + unchangedCondition)
                            .withExpressionAttributeNames(nameMap)
                            .withExpressionAttributeValues(valMap)),
                    new TransactWriteItem().withDelete(new Delete()
                            .withTableName(identifierToUserIdSchema.tableName())
                            .withKey(ItemUtils.toAttributeValueMap(identifierToUserIdSchema.primaryKey(identifierUser)))
                            .withConditionExpression("#userId = :userId")
                            .withExpressionAttributeNames(Map.of("#userId", "userId"))
                            .withExpressionAttributeValues(Map.of(
                                    ":userId", identifierToUserIdSchema.toAttrValue("userId", user.getUserId()))))));
        } catch (TransactionCanceledException ex) {
            log.debug("Stale identifier changed meanwhile, projectId {} userId {}", user.getProjectId(), user.getUserId());
        }
    }

    private static String getUserAttribute(IdentifierType type) {
        switch (type) {
            case EMAIL:
                return "email";
            case IOS_PUSH:
                return "iosPushToken";
            case ANDROID_PUSH:
                return "androidPushToken";
            case BROWSER_PUSH:
                return "browserPushToken";
            case GUID:
                return "ssoGuid";
            default:
                throw new IllegalStateException("Unknown identifier type " + type);
        }
    }

    /** Condition for a user attribute to still have the value that was read, null and empty are the same */
    private String unchangedCondition(String attribute, @Nullable String value, Map<String, String> nameMap, Map<String, AttributeValue> valMap) {
        nameMap.put("#" + attribute, attribute);
        // Empty strings are never stored
        boolean isUnset = Strings.isNullOrEmpty(value);
        valMap.put(":" + attribute + "Unchanged", new AttributeValue().withS(isUnset ? "NULL" : value));
        return isUnset
                ? "(attribute_not_exists(#" + attribute + ") OR attribute_type(#" + attribute + ", :" + attribute + "Unchanged))"
                : "#" + attribute + " = :" + attribute + "Unchanged";
    }

    /** Leftover from an incomplete user deletion, it would prevent the same person from signing up again. */
    private void deleteDanglingIdentifier(IdentifierUser identifierUser) {
        try {
            identifierToUserIdSchema.table().deleteItem(new DeleteItemSpec()
                    .withPrimaryKey(identifierToUserIdSchema.primaryKey(identifierUser))
                    .withConditionExpression("#userId = :userId")
                    .withNameMap(Map.of("#userId", "userId"))
                    .withValueMap(Map.of(":userId", identifierUser.getUserId())));
        } catch (ConditionalCheckFailedException ex) {
            log.debug("Identifier already belongs to someone else, projectId {}", identifierUser.getProjectId());
        }
    }

    @Override
    public HistogramResponse histogram(String projectId, HistogramSearchAdmin searchAdmin) {
        if (!config.enableHistograms()) {
            return new HistogramResponse(ImmutableList.of(), new Hits(0L, null));
        }

        if (projectStore.getSearchEngineForProject(projectId).isReadElastic()) {
            return elasticUtil.histogram(
                    elasticUtil.getIndexName(USER_INDEX, projectId),
                    "created",
                    Optional.ofNullable(searchAdmin.getFilterCreatedStart()),
                    Optional.ofNullable(searchAdmin.getFilterCreatedEnd()),
                    Optional.ofNullable(searchAdmin.getInterval()),
                    Optional.empty());
        } else {
            return mysqlUtil.histogram(
                    JooqUser.USER,
                    JooqUser.USER.PROJECTID.eq(projectId),
                    JooqUser.USER.CREATED,
                    Optional.ofNullable(searchAdmin.getFilterCreatedStart()),
                    Optional.ofNullable(searchAdmin.getFilterCreatedEnd()),
                    Optional.ofNullable(searchAdmin.getInterval()),
                    Optional.empty());
        }
    }

    @Override
    public SearchUsersResponse searchUsers(String projectId, UserSearchAdmin userSearchAdmin, boolean useAccurateCursor, Optional<String> cursorOpt, Optional<Integer> pageSizeOpt) {
        if (projectStore.getSearchEngineForProject(projectId).isReadElastic()) {
            Optional<SortOrder> sortOrderOpt;
            if (userSearchAdmin.getSortOrder() != null) {
                switch (userSearchAdmin.getSortOrder()) {
                    case ASC:
                        sortOrderOpt = Optional.of(SortOrder.ASC);
                        break;
                    case DESC:
                        sortOrderOpt = Optional.of(SortOrder.DESC);
                        break;
                    default:
                        throw new ApiException(Response.Status.BAD_REQUEST,
                                "Sort order '" + userSearchAdmin.getSortOrder() + "' not supported");
                }
            } else {
                sortOrderOpt = Optional.empty();
            }

            ImmutableList<String> sortFields;
            if (userSearchAdmin.getSortBy() != null) {
                switch (userSearchAdmin.getSortBy()) {
                    case CREATED:
                        sortFields = ImmutableList.of("created");
                        break;
                    case FUNDSAVAILABLE:
                        sortFields = ImmutableList.of("balance");
                        break;
                    case FUNDEDIDEAS:
                    case SUPPORTEDIDEAS:
                    case FUNDEDAMOUNT:
                    case LASTACTIVE:
                    default:
                        throw new ApiException(Response.Status.BAD_REQUEST,
                                "Sorting by '" + userSearchAdmin.getSortBy() + "' not supported");
                }
            } else {
                sortFields = ImmutableList.of();
            }

            BoolQueryBuilder queryBuilder = QueryBuilders.boolQuery();
            if (userSearchAdmin.getIsMod() != null) {
                queryBuilder.must(QueryBuilders.termQuery("isMod", userSearchAdmin.getIsMod().booleanValue()));
            }
            if (!Strings.isNullOrEmpty(userSearchAdmin.getSearchText())) {
                MultiMatchQueryBuilder textQuery = QueryBuilders.multiMatchQuery(userSearchAdmin.getSearchText(), "name", "email");
                queryBuilder.must(useAccurateCursor
                        // All matches are about to be acted on, so similar ones must not be included
                        ? textQuery.operator(Operator.AND).zeroTermsQuery(ZeroTermsQueryOption.NONE)
                        : textQuery.fuzziness("AUTO").zeroTermsQuery(ZeroTermsQueryOption.ALL));
            }
            log.trace("User search query: {}", queryBuilder);
            ElasticUtil.SearchResponseWithCursor searchResponseWithCursor = elasticUtil.searchWithCursor(
                    new SearchRequest(elasticUtil.getIndexName(USER_INDEX, projectId))
                            .source(new SearchSourceBuilder()
                                    .fetchSource(false)
                                    .query(queryBuilder)),
                    cursorOpt, sortFields, sortOrderOpt, useAccurateCursor, pageSizeOpt, configSearch, ImmutableSet.of());

            SearchHit[] hits = searchResponseWithCursor.getSearchResponse().getHits().getHits();
            if (hits.length == 0) {
                return new SearchUsersResponse(
                        ImmutableList.of(),
                        Optional.empty(),
                        0L,
                        false);
            }

            ImmutableList<String> userIds = Arrays.stream(hits)
                    .map(SearchHit::getId)
                    .collect(ImmutableList.toImmutableList());

            return new SearchUsersResponse(
                    userIds,
                    searchResponseWithCursor.getCursorOpt(),
                    searchResponseWithCursor.getSearchResponse().getHits().getTotalHits().value,
                    searchResponseWithCursor.getSearchResponse().getHits().getTotalHits().relation == TotalHits.Relation.GREATER_THAN_OR_EQUAL_TO);
        } else {
            org.jooq.SortOrder sortOrder;
            if (userSearchAdmin.getSortOrder() != null) {
                switch (userSearchAdmin.getSortOrder()) {
                    case ASC:
                        sortOrder = org.jooq.SortOrder.ASC;
                        break;
                    case DESC:
                        sortOrder = org.jooq.SortOrder.DESC;
                        break;
                    default:
                        throw new ApiException(Response.Status.BAD_REQUEST,
                                "Sort order '" + userSearchAdmin.getSortOrder() + "' not supported");
                }
            } else {
                sortOrder = org.jooq.SortOrder.DEFAULT;
            }

            ImmutableList<SortField<?>> sortFields;
            if (userSearchAdmin.getSortBy() != null) {
                switch (userSearchAdmin.getSortBy()) {
                    case CREATED:
                        sortFields = ImmutableList.of(JooqUser.USER.CREATED.sort(sortOrder));
                        break;
                    case FUNDSAVAILABLE:
                        sortFields = ImmutableList.of(JooqUser.USER.BALANCE.sort(sortOrder));
                        break;
                    case FUNDEDIDEAS:
                    case SUPPORTEDIDEAS:
                    case FUNDEDAMOUNT:
                    case LASTACTIVE:
                    default:
                        throw new ApiException(Response.Status.BAD_REQUEST,
                                "Sorting by '" + userSearchAdmin.getSortBy() + "' not supported");
                }
            } else {
                sortFields = ImmutableList.of();
            }

            Condition conditions = JooqUser.USER.PROJECTID.eq(projectId);
            if (userSearchAdmin.getIsMod() != null) {
                conditions = conditions.and(userSearchAdmin.getIsMod()
                        ? JooqUser.USER.ISMOD.eq(true)
                        : JooqUser.USER.ISMOD.isNull().or(JooqUser.USER.ISMOD.eq(false)));
            }
            if (!Strings.isNullOrEmpty(userSearchAdmin.getSearchText())) {
                conditions = conditions.and(JooqUser.USER.NAME.contains(userSearchAdmin.getSearchText())
                        .or(JooqUser.USER.EMAIL.contains(userSearchAdmin.getSearchText())));
            }

            List<String> userIds = mysql.get().select(JooqUser.USER.USERID)
                    .from(JooqUser.USER)
                    .where(conditions)
                    // Offset-based paging skips rows unless ordering is unambiguous
                    .orderBy(ImmutableList.<SortField<?>>builder().addAll(sortFields).add(JooqUser.USER.USERID.asc()).build())
                    .offset(mysqlUtil.offset(cursorOpt))
                    .limit(mysqlUtil.pageSizeMax(configSearch, pageSizeOpt))
                    .fetch(JooqUser.USER.USERID);

            return new SearchUsersResponse(
                    ImmutableList.copyOf(userIds),
                    mysqlUtil.nextCursor(configSearch, cursorOpt, pageSizeOpt, userIds.size()),
                    userIds.size(),
                    true);
        }
    }

    @Override
    public void exportAllForProject(String projectId, Consumer<UserModel> consumer) {
        StreamSupport.stream(userByProjectIdSchema.index().query(new QuerySpec()
                                .withHashKey(userByProjectIdSchema.partitionKey(Map.of(
                                        "projectId", projectId)))
                                .withRangeKeyCondition(new RangeKeyCondition(userByProjectIdSchema.rangeKeyName())
                                        .beginsWith(userByProjectIdSchema.rangeValuePartial(Map.of()))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(userByProjectIdSchema::fromItem)
                .filter(user -> projectId.equals(user.getProjectId()))
                .forEach(consumer);
    }

    @Override
    public long getUserCountForProject(String projectId) {
        return StreamSupport.stream(userCounterSchema.table().query(new QuerySpec()
                                .withHashKey(userCounterSchema.partitionKey(Map.of(
                                        "projectId", projectId)))
                                .withRangeKeyCondition(new RangeKeyCondition(userCounterSchema.rangeKeyName())
                                        .beginsWith(userCounterSchema.rangeValuePartial(Map.of()))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(userCounterSchema::fromItem)
                .mapToLong(UserCounter::getCount)
                .sum();
    }

    @Override
    public void setUserTracked(String projectId, String userId) {
        HashMap<String, String> nameMap = Maps.newHashMap();
        HashMap<String, Object> valMap = Maps.newHashMap();
        List<String> conditions = Lists.newArrayList();
        List<String> setUpdates = Lists.newArrayList();

        nameMap.put("#isTracked", "isTracked");
        valMap.put(":true", true);
        nameMap.put("#partitionKey", userSchema.partitionKeyName());
        String conditionExpression = "attribute_exists(#partitionKey) AND #isTracked <> :true";
        String updateExpression = "SET #isTracked = :true";

        UserModel userModel;
        try {
            userModel = userSchema.fromItem(userSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(userSchema.primaryKey(Map.of(
                                    "projectId", projectId,
                                    "userId", userId)))
                            .withUpdateExpression(updateExpression)
                            .withConditionExpression(conditionExpression)
                            .withNameMap(nameMap)
                            .withValueMap(valMap)
                            .withReturnValues(ReturnValue.ALL_NEW))
                    .getItem());
        } catch (ConditionalCheckFailedException ex) {
            log.trace("User already tracked or deleted, projectId {} userId {}", projectId, userId, ex);
            return;
        }

        updateUserCountForProject(projectId, 1L);
    }

    @Extern
    @Override
    public void updateUserCountForProject(String projectId, long diff) {
        if (diff == 0L) {
            return;
        }
        long userCounterShardId = ThreadLocalRandom.current().nextLong(config.userCounterShardCount());
        HashMap<String, String> userCounterNameMap = Maps.newHashMap();
        HashMap<String, Object> userCounterValueMap = Maps.newHashMap();
        userCounterNameMap.put("#count", "count");
        userCounterValueMap.put(":diff", diff);
        userCounterValueMap.put(":zero", 0L);
        String userCounterUpdateExpression = userCounterSchema.upsertExpression(new UserCounter(projectId, userCounterShardId, diff), userCounterNameMap, userCounterValueMap,
                ImmutableSet.of("count"), ", #count = if_not_exists(#count, :zero) + :diff");
        log.trace("UserCounter update expression: {}", userCounterUpdateExpression);
        userCounterSchema.table().updateItem(new UpdateItemSpec()
                .withPrimaryKey(userCounterSchema.primaryKey(Map.of(
                        "shardId", userCounterShardId,
                        "projectId", projectId)))
                .withUpdateExpression(userCounterUpdateExpression)
                .withNameMap(userCounterNameMap)
                .withValueMap(userCounterValueMap));
    }

    @Override
    public UserAndIndexingFuture updateUser(String projectId, String userId, UserUpdateAdmin updatesAdmin) {
        return updateUser(projectId, userId, updatesAdmin, false, null, null, null, Optional.empty());
    }

    @FunctionalInterface
    private interface UpdateIdentifierFunction {
        void apply(IdentifierType type, String oldVal, String newVal);
    }

    @Override
    public UserAndIndexingFuture updateUser(String projectId, String userId, UserUpdate updates) {
        return updateUser(projectId, userId, updates, false);
    }

    @Override
    public UserAndIndexingFuture updateUser(String projectId, String userId, UserUpdate updates, boolean newEmailVerified) {
        return updateUser(projectId, userId, updates, newEmailVerified, Optional.empty());
    }

    @Override
    public UserAndIndexingFuture updateUser(UserModel expectedUser, UserUpdate updates, boolean newEmailVerified) {
        return updateUser(expectedUser.getProjectId(), expectedUser.getUserId(), updates, newEmailVerified, Optional.of(expectedUser));
    }

    private UserAndIndexingFuture updateUser(String projectId, String userId, UserUpdate updates, boolean newEmailVerified, Optional<UserModel> expectedUserOpt) {
        return updateUser(projectId, userId, new UserUpdateAdmin(
                        updates.getName(),
                        updates.getEmail(),
                        updates.getPassword(),
                        updates.getEmailNotify(),
                        null,
                        null,
                        null,
                        null,
                        null,
                        updates.getPic(),
                        updates.getPicUrl()),
                newEmailVerified,
                updates.getIosPushToken(),
                updates.getAndroidPushToken(),
                updates.getBrowserPushToken(),
                expectedUserOpt);
    }

    private UserAndIndexingFuture updateUser(
            String projectId,
            String userId,
            UserUpdateAdmin updates,
            boolean newEmailVerified,
            String iosPushToken,
            String androidPushToken,
            String browserPushToken,
            Optional<UserModel> expectedUserOpt) {
        UserModel user = getUser(projectId, userId, true).get();
        if (!Strings.isNullOrEmpty(updates.getPassword()) && user.hasSingleSignOn()) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Cannot change password when using Single Sign-On");
        }

        UserModel.UserModelBuilder userUpdatedBuilder = user.toBuilder();

        HashMap<String, String> nameMap = Maps.newHashMap();
        HashMap<String, AttributeValue> valMap = Maps.newHashMap();
        List<String> setUpdates = Lists.newArrayList();
        List<String> removeUpdates = Lists.newArrayList();
        ImmutableList.Builder<TransactWriteItem> transactionsBuilder = ImmutableList.builder();
        Map<String, Object> indexUpdates = Maps.newHashMap();
        JooqUserRecord mysqlUpdates = JooqUser.USER.newRecord();
        boolean updateAuthTokenValidityStart = false;
        List<String> conditions = Lists.newArrayList("attribute_exists(#partitionKey)");
        UpdateIdentifierFunction updateIdentifier = (type, oldVal, newVal) -> {
            // Otherwise a parallel update could leave its identifier behind
            conditions.add(unchangedCondition(getUserAttribute(type), oldVal, nameMap, valMap));
            if (!Strings.isNullOrEmpty(newVal)) {
                transactionsBuilder.add(new TransactWriteItem().withPut(new Put()
                        .withTableName(identifierToUserIdSchema.tableName())
                        .withItem(identifierToUserIdSchema.toAttrMap(toIdentifierUser(type, newVal, projectId, userId)))
                        .withConditionExpression("attribute_not_exists(#partitionKey)")
                        .withExpressionAttributeNames(Map.of("#partitionKey", identifierToUserIdSchema.partitionKeyName()))));
            }
            if (!Strings.isNullOrEmpty(oldVal)) {
                transactionsBuilder.add(new TransactWriteItem().withDelete(new Delete()
                        .withTableName(identifierToUserIdSchema.tableName())
                        .withKey(ItemUtils.toAttributeValueMap(identifierToUserIdSchema.primaryKey(ImmutableMap.of(
                                "identifierHash", type.isHashed() ? hashIdentifier(oldVal) : oldVal,
                                "type", type.getType(),
                                "projectId", projectId))))
                        .withConditionExpression("attribute_exists(#partitionKey) AND #userId = :userId")
                        .withExpressionAttributeNames(Map.of(
                                "#partitionKey", identifierToUserIdSchema.partitionKeyName(),
                                "#userId", "userId"))
                        .withExpressionAttributeValues(Map.of(
                                ":userId", identifierToUserIdSchema.toAttrValue("userId", userId)))));
            }
        };

        if (updates.getName() != null) {
            nameMap.put("#name", "name");
            valMap.put(":name", userSchema.toAttrValue("name", updates.getName()));
            setUpdates.add("#name = :name");
            indexUpdates.put("name", updates.getName());
            mysqlUpdates.setName(updates.getName());
            userUpdatedBuilder.name(updates.getName());
        }
        if (!Strings.isNullOrEmpty(updates.getEmail())
                && !updates.getEmail().equals(user.getEmail())
                && EmailUtil.isSameAddress(updates.getEmail(), user.getEmail())) {
            // Same mailbox in another spelling, whatever is known about it still holds
            conditions.add(unchangedCondition("email", user.getEmail(), nameMap, valMap));
            valMap.put(":email", userSchema.toAttrValue("email", updates.getEmail()));
            setUpdates.add("#email = :email");
            indexUpdates.put("email", updates.getEmail());
            mysqlUpdates.setEmail(limitIndexedEmail(updates.getEmail()));
            transactionsBuilder.addAll(updateEmailIdentifier(user, updates.getEmail()));
            userUpdatedBuilder.email(updates.getEmail());
        } else if (updates.getEmail() != null && !updates.getEmail().equals(Strings.nullToEmpty(user.getEmail()))) {
            updateAuthTokenValidityStart = true;
            nameMap.put("#email", "email");
            if (updates.getEmail().isEmpty()) {
                removeUpdates.add("#email");
            } else {
                valMap.put(":email", userSchema.toAttrValue("email", updates.getEmail()));
                setUpdates.add("#email = :email");
            }
            nameMap.put("#emailLastUpdated", "emailLastUpdated");
            Instant emailLastUpdated;
            if (newEmailVerified) {
                emailLastUpdated = null;
                removeUpdates.add("#emailLastUpdated");
            } else {
                emailLastUpdated = Instant.now();
                valMap.put(":emailLastUpdated", userSchema.toAttrValue("emailLastUpdated", emailLastUpdated));
                setUpdates.add("#emailLastUpdated = :emailLastUpdated");
            }
            Instant emailChangedAt = Instant.now();
            nameMap.put("#emailChangedAt", "emailChangedAt");
            valMap.put(":emailChangedAt", userSchema.toAttrValue("emailChangedAt", emailChangedAt));
            setUpdates.add("#emailChangedAt = :emailChangedAt");
            indexUpdates.put("email", updates.getEmail());
            mysqlUpdates.setEmail(limitIndexedEmail(updates.getEmail()));
            conditions.add(unchangedCondition("email", user.getEmail(), nameMap, valMap));
            transactionsBuilder.addAll(updateEmailIdentifier(user, updates.getEmail()));
            // Whatever was proven applied to the previous email only
            nameMap.put("#emailVerified", "emailVerified");
            // With a guid an unset flag means unknown rather than unverified
            if (newEmailVerified || !Strings.isNullOrEmpty(user.getSsoGuid())) {
                valMap.put(":emailVerified", userSchema.toAttrValue("emailVerified", newEmailVerified));
                setUpdates.add("#emailVerified = :emailVerified");
                userUpdatedBuilder.emailVerified(newEmailVerified);
            } else {
                removeUpdates.add("#emailVerified");
                userUpdatedBuilder.emailVerified(null);
            }
            userUpdatedBuilder.email(updates.getEmail())
                    .emailLastUpdated(emailLastUpdated)
                    .emailChangedAt(emailChangedAt);
        }
        if (updates.getPassword() != null) {
            updateAuthTokenValidityStart = true;
            if (expectedUserOpt.isPresent()) {
                UserModel expectedUser = expectedUserOpt.get();
                if (!Objects.equals(expectedUser.getPassword(), user.getPassword())
                        || !Objects.equals(expectedUser.getEmail(), user.getEmail())
                        || !Objects.equals(expectedUser.getAuthTokenValidityStart(), user.getAuthTokenValidityStart())) {
                    throw new ApiException(Response.Status.CONFLICT, "User was changed at the same time, please try again.");
                }
                conditions.add(unchangedCondition("password", user.getPassword(), nameMap, valMap));
                conditions.add(unchangedCondition("email", user.getEmail(), nameMap, valMap));
                nameMap.put("#authTokenValidityStart", "authTokenValidityStart");
                if (user.getAuthTokenValidityStart() == null) {
                    conditions.add("attribute_not_exists(#authTokenValidityStart)");
                } else {
                    valMap.put(":authTokenValidityStartUnchanged", userSchema.toAttrValue("authTokenValidityStart", user.getAuthTokenValidityStart()));
                    conditions.add("#authTokenValidityStart = :authTokenValidityStartUnchanged");
                }
            }
            nameMap.put("#password", "password");
            if (updates.getPassword().isEmpty()) {
                removeUpdates.add("#password");
            } else {
                valMap.put(":password", userSchema.toAttrValue("password", updates.getPassword()));
                setUpdates.add("#password = :password");
            }
            userUpdatedBuilder.password(updates.getPassword());
        }
        // Same as when signing up with an email
        Boolean emailNotify = updates.getEmailNotify() == null
                && Strings.isNullOrEmpty(user.getEmail())
                && !Strings.isNullOrEmpty(updates.getEmail())
                ? Boolean.TRUE : updates.getEmailNotify();
        if (emailNotify != null) {
            nameMap.put("#emailNotify", "emailNotify");
            valMap.put(":emailNotify", userSchema.toAttrValue("emailNotify", emailNotify));
            setUpdates.add("#emailNotify = :emailNotify");
            userUpdatedBuilder.emailNotify(emailNotify);
        }
        if (updates.getIosPush() == Boolean.FALSE) iosPushToken = "";
        if (iosPushToken != null) {
            nameMap.put("#iosPushToken", "iosPushToken");
            if (iosPushToken.isEmpty()) {
                removeUpdates.add("#iosPushToken");
            } else {
                valMap.put(":iosPushToken", userSchema.toAttrValue("iosPushToken", iosPushToken));
                setUpdates.add("#iosPushToken = :iosPushToken");
            }
            updateIdentifier.apply(IdentifierType.IOS_PUSH, user.getIosPushToken(), iosPushToken);
            userUpdatedBuilder.iosPushToken(iosPushToken);
        }
        if (updates.getAndroidPush() == Boolean.FALSE) androidPushToken = "";
        if (androidPushToken != null) {
            nameMap.put("#androidPushToken", "androidPushToken");
            if (androidPushToken.isEmpty()) {
                removeUpdates.add("#androidPushToken");
            } else {
                valMap.put(":androidPushToken", userSchema.toAttrValue("androidPushToken", androidPushToken));
                setUpdates.add("#androidPushToken = :androidPushToken");
            }
            updateIdentifier.apply(IdentifierType.ANDROID_PUSH, user.getAndroidPushToken(), androidPushToken);
            userUpdatedBuilder.androidPushToken(androidPushToken);
        }
        if (updates.getBrowserPush() == Boolean.FALSE) browserPushToken = "";
        if (browserPushToken != null) {
            releaseBrowserPushTokenFromOthers(projectId, userId, browserPushToken);
            nameMap.put("#browserPushToken", "browserPushToken");
            if (browserPushToken.isEmpty()) {
                removeUpdates.add("#browserPushToken");
            } else {
                valMap.put(":browserPushToken", userSchema.toAttrValue("browserPushToken", browserPushToken));
                setUpdates.add("#browserPushToken = :browserPushToken");
            }
            updateIdentifier.apply(IdentifierType.BROWSER_PUSH, user.getBrowserPushToken(), browserPushToken);
            userUpdatedBuilder.browserPushToken(browserPushToken);
        }
        if (updates.getIsMod() != null) {
            nameMap.put("#isMod", "isMod");
            if (updates.getIsMod() == Boolean.FALSE) {
                removeUpdates.add("#isMod");
            } else {
                valMap.put(":isMod", userSchema.toAttrValue("isMod", true));
                setUpdates.add("#isMod = :isMod");
            }
            userUpdatedBuilder.isMod(updates.getIsMod());
            indexUpdates.put("isMod", updates.getIsMod() == Boolean.TRUE);
            mysqlUpdates.setIsmod(updates.getIsMod());
            updateSessionsModStatus(projectId, userId, updates.getIsMod());
        }
        if (updates.getPic() != null) {
            nameMap.put("#pic", "pic");
            if (updates.getPic().isEmpty()) {
                removeUpdates.add("#pic");
            } else {
                valMap.put(":pic", userSchema.toAttrValue("pic", updates.getPic()));
                setUpdates.add("#pic = :pic");
            }
            userUpdatedBuilder.pic(updates.getPic());
        }
        if (updates.getPicUrl() != null) {
            nameMap.put("#picUrl", "picUrl");
            if (updates.getPicUrl().isEmpty()) {
                removeUpdates.add("#picUrl");
            } else {
                valMap.put(":picUrl", userSchema.toAttrValue("picUrl", updates.getPicUrl()));
                setUpdates.add("#picUrl = :picUrl");
            }
            userUpdatedBuilder.picUrl(updates.getPicUrl());
        }
        if (updateAuthTokenValidityStart) {
            // Tokens are issued in whole seconds, the one sent to invite a new moderator must be valid
            Instant authTokenValidityStart = updates.getIsMod() == Boolean.TRUE
                    ? Instant.now().truncatedTo(ChronoUnit.SECONDS) : Instant.now();
            nameMap.put("#authTokenValidityStart", "authTokenValidityStart");
            valMap.put(":authTokenValidityStart", userSchema.toAttrValue("authTokenValidityStart", authTokenValidityStart));
            setUpdates.add("#authTokenValidityStart = :authTokenValidityStart");
            userUpdatedBuilder.authTokenValidityStart(authTokenValidityStart);
        }

        String updateExpression = (setUpdates.isEmpty() ? "" : "SET " + String.join(", ", setUpdates))
                + (removeUpdates.isEmpty() ? "" : " REMOVE " + String.join(", ", removeUpdates));
        nameMap.put("#partitionKey", userSchema.partitionKeyName());
        if (Strings.isNullOrEmpty(updateExpression)) {
            // Nothing to update
            return new UserAndIndexingFuture(user, Futures.immediateFuture(null));
        }
        log.trace("updateUser with expression: {} {}", updateExpression, nameMap);

        Update update = new Update()
                .withTableName(userSchema.tableName())
                .withKey(ItemUtils.toAttributeValueMap(userSchema.primaryKey(Map.of(
                        "userId", userId,
                        "projectId", projectId))))
                .withUpdateExpression(updateExpression)
                .withConditionExpression(String.join(" AND ", conditions))
                .withExpressionAttributeNames(nameMap);
        if (!valMap.isEmpty()) {
            update.withExpressionAttributeValues(valMap);
        }
        transactionsBuilder.add(new TransactWriteItem().withUpdate(update));
        try {
            TransactWriteItemsResult transactWriteItemsResult = dynamo.transactWriteItems(new TransactWriteItemsRequest()
                    .withTransactItems(transactionsBuilder.build()));
        } catch (TransactionCanceledException ex) {
            if ("ConditionalCheckFailed".equals(Iterables.getLast(ex.getCancellationReasons()).getCode())) {
                throw new ApiException(Response.Status.CONFLICT, "User was changed at the same time, please try again.", ex);
            }
            if (ex.getCancellationReasons().stream().map(CancellationReason::getCode).anyMatch("ConditionalCheckFailed"::equals)) {
                throw new ApiException(Response.Status.CONFLICT, "User with your sign in details already exists, please choose another.", ex);
            }
            throw ex;
        }

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            if (indexUpdates.size() > 0) {
                elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(USER_INDEX, projectId), userId)
                                .doc(gson.toJson(indexUpdates), XContentType.JSON)
                                .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                        RequestOptions.DEFAULT,
                        searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexUser(f, projectId, userId))
                                : ActionListeners.onFailureRetry(() -> indexUser(projectId, userId)));
            } else if (searchEngine.isReadElastic()) {
                indexingFuture.set(null);
            }
        }
        if (searchEngine.isWriteMysql()) {
            if (mysqlUpdates.changed()) {
                CompletionStage<Integer> completionStage = mysql.get().update(JooqUser.USER)
                        .set(mysqlUpdates)
                        .where(JooqUser.USER.PROJECTID.eq(projectId)
                                .and(JooqUser.USER.USERID.eq(userId)))
                        .executeAsync();
                if (searchEngine.isReadMysql()) {
                    CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
                } else {
                    CompletionStageUtil.logFailure(completionStage);
                }
            } else if (searchEngine.isReadMysql()) {
                indexingFuture.set(null);
            }
        }

        return new UserAndIndexingFuture(userUpdatedBuilder.build(), indexingFuture);
    }

    @Override
    public void setFormerTeammate(UserModel user, String accountId) {
        Map<String, String> nameMap = Maps.newHashMap(Map.of(
                "#partitionKey", userSchema.partitionKeyName(),
                "#authTokenValidityStart", "authTokenValidityStart"));
        Map<String, Object> valMap = Maps.newHashMap(Map.of(
                ":authTokenValidityStart", userSchema.toDynamoValue("authTokenValidityStart", Instant.now())));
        List<String> setUpdates = Lists.newArrayList("#authTokenValidityStart = :authTokenValidityStart");
        if (user.getIsMod() == Boolean.TRUE && !Strings.isNullOrEmpty(user.getSsoGuid())) {
            nameMap.put("#formerModGuid", "formerModGuid");
            valMap.put(":formerModGuid", user.getSsoGuid());
            setUpdates.add("#formerModGuid = :formerModGuid");
        }
        // Otherwise the person has since signed in another way, which remains valid
        if (accountId.equals(user.getSsoGuid())) {
            nameMap.put("#formerAccountId", "formerAccountId");
            valMap.put(":formerAccountId", accountId);
            setUpdates.add("#formerAccountId = :formerAccountId");
        }
        userSchema.table().updateItem(new UpdateItemSpec()
                .withPrimaryKey(userSchema.primaryKey(user))
                .withConditionExpression("attribute_exists(#partitionKey)")
                .withUpdateExpression("SET " + String.join(", ", setUpdates))
                .withNameMap(nameMap)
                .withValueMap(valMap));
    }

    @Override
    public Optional<UserModel> rehashPassword(String projectId, String userId, String verifiedPasswordHash, String passwordHash) {
        try {
            return Optional.of(userSchema.fromItem(userSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(userSchema.primaryKey(Map.of(
                                    "projectId", projectId,
                                    "userId", userId)))
                            .withConditionExpression("attribute_exists(#partitionKey) AND #password = :verifiedPassword")
                            .withUpdateExpression("SET #password = :password")
                            .withNameMap(new NameMap()
                                    .with("#partitionKey", userSchema.partitionKeyName())
                                    .with("#password", "password"))
                            .withValueMap(new ValueMap()
                                    .withString(":password", passwordHash)
                                    .withString(":verifiedPassword", verifiedPasswordHash))
                            .withReturnValues(ReturnValue.ALL_NEW))
                    .getItem()));
        } catch (ConditionalCheckFailedException ex) {
            return Optional.empty();
        }
    }

    /**
     * A token identifies a browser, whoever used that browser before should no longer be notified there. Users that can
     * only sign in with the token keep it.
     */
    private void releaseBrowserPushTokenFromOthers(String projectId, String userId, String browserPushToken) {
        if (Strings.isNullOrEmpty(browserPushToken)) {
            return;
        }
        getUserByIdentifier(projectId, IdentifierType.BROWSER_PUSH, browserPushToken)
                .filter(other -> !userId.equals(other.getUserId()) && browserPushToken.equals(other.getBrowserPushToken()))
                .filter(other -> !Strings.isNullOrEmpty(other.getEmail()) || !Strings.isNullOrEmpty(other.getSsoGuid()))
                .ifPresent(other -> updateUser(projectId, other.getUserId(), UserUpdate.builder().browserPushToken("").build()));
    }

    /** Otherwise the same device could not subscribe again */
    private void releasePushIdentifiers(UserModel user) {
        getUserIdentifiers(user).forEach((type, value) -> {
            if (type != IdentifierType.IOS_PUSH && type != IdentifierType.ANDROID_PUSH && type != IdentifierType.BROWSER_PUSH) {
                return;
            }
            try {
                identifierToUserIdSchema.table().deleteItem(new DeleteItemSpec()
                        .withPrimaryKey(identifierToUserIdSchema.primaryKey(Map.of(
                                "projectId", user.getProjectId(),
                                "type", type.getType(),
                                "identifierHash", type.isHashed() ? hashIdentifier(value) : value)))
                        .withConditionExpression("#userId = :userId")
                        .withNameMap(new NameMap().with("#userId", "userId"))
                        .withValueMap(new ValueMap().withString(":userId", user.getUserId())));
            } catch (ConditionalCheckFailedException ex) {
                log.trace("Push identifier already released, projectId {} userId {}", user.getProjectId(), user.getUserId());
            }
        });
    }

    /** @throws ApiException If the user was deleted meanwhile, the update must not create it again */
    private UserModel updateBloom(String projectId, String userId, String id, String attribute, Function<UserModel, byte[]> getBloom, long expectedInsertions, double falsePositiveProbability) {
        for (int attempt = 1; attempt <= BLOOM_UPDATE_MAX_ATTEMPTS; attempt++) {
            UserModel user = (attempt == 1 ? getUser(projectId, userId) : getUser(projectId, userId, true))
                    .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "User not found"));
            byte[] bloomBytes = getBloom.apply(user);
            BloomFilter<CharSequence> bloomFilter = bloomBytes == null
                    ? BloomFilter.create(Funnels.stringFunnel(Charsets.UTF_8), expectedInsertions, falsePositiveProbability)
                    : BloomFilters.fromByteArray(bloomBytes, Funnels.stringFunnel(Charsets.UTF_8));
            if (!bloomFilter.put(id)) {
                return user;
            }
            ValueMap valueMap = new ValueMap().withBinary(":bloom", BloomFilters.toByteArray(bloomFilter));
            if (bloomBytes == null) {
                valueMap.withString(":nullType", "NULL");
            } else {
                valueMap.withBinary(":bloomUnchanged", bloomBytes);
            }
            try {
                return userSchema.fromItem(userSchema.table().updateItem(new UpdateItemSpec()
                                .withPrimaryKey(userSchema.primaryKey(user))
                                // A parallel vote would otherwise be lost
                                .withConditionExpression("attribute_exists(#partitionKey) AND " + (bloomBytes == null
                                        ? "(attribute_not_exists(#bloom) OR attribute_type(#bloom, :nullType))"
                                        : "#bloom = :bloomUnchanged"))
                                .withUpdateExpression("SET #bloom = :bloom")
                                .withNameMap(new NameMap()
                                        .with("#partitionKey", userSchema.partitionKeyName())
                                        .with("#bloom", attribute))
                                .withValueMap(valueMap)
                                .withReturnValues(ReturnValue.ALL_NEW))
                        .getItem());
            } catch (ConditionalCheckFailedException | TransactionConflictException ex) {
                log.trace("User changed at the same time, projectId {} userId {} attempt {}", projectId, userId, attempt);
                Uninterruptibles.sleepUninterruptibly(Duration.ofMillis(ThreadLocalRandom.current().nextLong(10L * attempt)));
            }
        }
        throw new ApiException(Response.Status.CONFLICT, "User was changed at the same time, please try again.");
    }

    @Override
    public UserModel userVoteUpdateBloom(String projectId, String userId, String ideaId) {
        return updateBloom(projectId, userId, ideaId, "voteBloom", UserModel::getVoteBloom,
                config.voteBloomFilterExpectedInsertions(), config.voteBloomFilterFalsePositiveProbability());
    }

    @Override
    public UserModel userCommentVoteUpdateBloom(String projectId, String userId, String commentId) {
        return updateBloom(projectId, userId, commentId, "commentVoteBloom", UserModel::getCommentVoteBloom,
                config.commentVoteBloomFilterExpectedInsertions(), config.commentVoteBloomFilterFalsePositiveProbability());
    }

    @Override
    public UserModel userExpressUpdateBloom(String projectId, String userId, String ideaId) {
        return updateBloom(projectId, userId, ideaId, "expressBloom", UserModel::getExpressBloom,
                config.expressBloomFilterExpectedInsertions(), config.expressBloomFilterFalsePositiveProbability());
    }

    @Override
    public UserModel userFundUpdateBloom(String projectId, String userId, String ideaId) {
        return updateBloom(projectId, userId, ideaId, "fundBloom", UserModel::getFundBloom,
                config.fundBloomFilterExpectedInsertions(), config.fundBloomFilterFalsePositiveProbability());
    }

    @Override
    public UserModel updateSubscription(String projectId, String userId, String categoryId, boolean subscribe) {
        return userSchema.fromItem(userSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(userSchema.primaryKey(Map.of(
                                "projectId", projectId,
                                "userId", userId)))
                        .withConditionExpression("attribute_exists(#partitionKey)")
                        .withUpdateExpression((subscribe ? "ADD" : "DELETE") + " #subscribedCategoryIds :categoryId")
                        .withNameMap(new NameMap()
                                .with("#subscribedCategoryIds", "subscribedCategoryIds")
                                .with("#partitionKey", userSchema.partitionKeyName()))
                        .withValueMap(new ValueMap().withStringSet(":categoryId", categoryId))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
    }

    @Override
    public UserAndIndexingFuture updateUserBalance(String projectId, String userId, long balanceDiff, Optional<String> updateBloomWithIdeaIdOpt) {
        updateBloomWithIdeaIdOpt.ifPresent(ideaId -> userFundUpdateBloom(projectId, userId, ideaId));

        HashMap<String, String> nameMap = Maps.newHashMap();
        HashMap<String, Object> valMap = Maps.newHashMap();
        List<String> conditions = Lists.newArrayList();
        List<String> setUpdates = Lists.newArrayList();

        nameMap.put("#balance", "balance");
        valMap.put(":balanceDiff", balanceDiff);
        valMap.put(":zero", 0L);

        setUpdates.add("#balance = if_not_exists(#balance, :zero) + :balanceDiff");

        nameMap.put("#partitionKey", userSchema.partitionKeyName());
        conditions.add("attribute_exists(#partitionKey)");
        if (balanceDiff == Long.MIN_VALUE) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Amount is too large");
        }
        if (balanceDiff < 0L) {
            valMap.put(":balanceDiffAbs", Math.negateExact(balanceDiff));
            conditions.add("#balance >= :balanceDiffAbs");
        }

        String updateExpression = "SET " + String.join(", ", setUpdates);
        log.trace("updateUserBalance expression: {}", updateExpression);
        for (int attempt = 1; ; attempt++) {
            try {
                UserModel userModel = userSchema.fromItem(userSchema.table().updateItem(new UpdateItemSpec()
                                .withPrimaryKey(userSchema.primaryKey(Map.of(
                                        "projectId", projectId,
                                        "userId", userId)))
                                .withUpdateExpression(updateExpression)
                                .withConditionExpression(String.join(" AND ", conditions))
                                .withNameMap(nameMap)
                                .withValueMap(valMap)
                                .withReturnValues(ReturnValue.ALL_NEW))
                        .getItem());
                return new UserAndIndexingFuture(userModel, indexUserBalance(userModel));
            } catch (ConditionalCheckFailedException ex) {
                if (balanceDiff >= 0L) {
                    throw new ApiException(Response.Status.NOT_FOUND, "User not found", ex);
                }
                if (LogUtil.rateLimitAllowLog("userStore-negativeBalanceWarn")) {
                    log.warn("Attempted to set balance below zero, projectId {} userId {} balanceDiff {} updateBloomWithIdeaIdOpt {}",
                            projectId, userId, balanceDiff, updateBloomWithIdeaIdOpt, ex);
                }
                throw new ApiException(Response.Status.BAD_REQUEST, "Not enough credits");
            } catch (TransactionConflictException ex) {
                if (attempt >= BALANCE_UPDATE_MAX_ATTEMPTS) {
                    throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "User was changed at the same time, please try again.", ex);
                }
                Uninterruptibles.sleepUninterruptibly(Duration.ofMillis(ThreadLocalRandom.current().nextLong(20L * attempt)));
            }
        }
    }

    @Override
    public ListenableFuture<Void> indexUserBalance(String projectId, String userId) {
        return Optional.ofNullable(userSchema.fromItem(userSchema.table().getItem(new GetItemSpec()
                        .withConsistentRead(true)
                        .withPrimaryKey(userSchema.primaryKey(Map.of(
                                "projectId", projectId,
                                "userId", userId))))))
                .map(this::indexUserBalance)
                .orElseGet(() -> Futures.immediateFuture(null));
    }

    private ListenableFuture<Void> indexUserBalance(UserModel user) {
        String projectId = user.getProjectId();
        String userId = user.getUserId();
        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(USER_INDEX, projectId), userId)
                            .doc(gson.toJson(Map.of("balance", user.getBalance())), XContentType.JSON)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexUser(f, projectId, userId))
                            : ActionListeners.onFailureRetry(() -> indexUser(projectId, userId)));
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().update(JooqUser.USER)
                    .set(JooqUser.USER.BALANCE, user.getBalance())
                    .where(JooqUser.USER.PROJECTID.eq(projectId)
                            .and(JooqUser.USER.USERID.eq(userId)))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return indexingFuture;
    }

    @Override
    public ListenableFuture<Void> deleteUsers(String projectId, ImmutableCollection<String> userIds) {
        if (userIds.isEmpty()) {
            return Futures.immediateFuture(null);
        }
        ImmutableCollection<UserModel> users = getUsers(projectId, userIds).values();
        ImmutableList<PrimaryKey> userKeys = userIds.stream()
                .map(userId -> userSchema.primaryKey(Map.of(
                        "projectId", projectId,
                        "userId", userId)))
                .distinct()
                .collect(ImmutableList.toImmutableList());
        if (users.isEmpty()) {
            batchDelete(userSchema.tableName(), userKeys);
            return Futures.immediateFuture(null);
        }

        // User rows go last so that a failure half way can be retried
        batchDelete(identifierToUserIdSchema.tableName(), users.stream()
                .flatMap(user -> getUserIdentifiers(user).entrySet().stream()
                        .flatMap(e -> (e.getKey() == IdentifierType.EMAIL
                                ? getOwnEmailIdentifierHashes(user).stream()
                                : Stream.of(toIdentifierHash(e.getKey(), e.getValue())))
                                .map(identifierHash -> identifierToUserIdSchema.primaryKey(Map.of(
                                        "projectId", projectId,
                                        "type", e.getKey().getType(),
                                        "identifierHash", identifierHash)))))
                .collect(ImmutableList.toImmutableList()));
        batchDelete(userSchema.tableName(), userKeys);

        updateUserCountForProject(projectId, -users.stream()
                .filter(user -> user.getIsTracked() == Boolean.TRUE)
                .count());

        // Not before, someone deleting themselves could not try again after a failure. Sessions are of no use without a user.
        users.forEach(user -> revokeSessions(projectId, user.getUserId(), Optional.empty()));

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            elastic.get().bulkAsync(new BulkRequest()
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL)
                            .add(users.stream()
                                    .map(user -> new DeleteRequest(elasticUtil.getIndexName(USER_INDEX, projectId), user.getUserId()))
                                    .collect(ImmutableList.toImmutableList())),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.fromFuture(indexingFuture)
                            : ActionListeners.logFailure());
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().deleteFrom(JooqUser.USER)
                    .where(JooqUser.USER.PROJECTID.eq(projectId)
                            .and(JooqUser.USER.USERID.in(users.stream()
                                    .map(UserModel::getUserId)
                                    .collect(Collectors.toList()))))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return indexingFuture;
    }

    private void batchDelete(String tableName, List<PrimaryKey> primaryKeys) {
        Iterables.partition(primaryKeys, DYNAMO_WRITE_BATCH_MAX_SIZE).forEach(batch ->
                singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(new TableWriteItems(tableName)
                        .withPrimaryKeysToDelete(batch.toArray(PrimaryKey[]::new)))));
    }

    @Override
    public String createToken(String projectId, String userId, Duration ttl) {
        return createToken(ImmutableMap.of(
                "pid", projectId,
                "uid", userId), ttl);
    }

    @Override
    public String createEmailToken(UserModel user, Duration ttl) {
        return createToken(ImmutableMap.of(
                "pid", user.getProjectId(),
                "uid", user.getUserId(),
                TOKEN_CLAIM_EMAIL, user.getEmail()), ttl);
    }

    private String createToken(ImmutableMap<String, Object> claims, Duration ttl) {
        Instant now = Instant.now();
        return Jwts.builder()
                .setIssuedAt(new Date(now.toEpochMilli()))
                .setExpiration(new Date(now.plus(ttl).toEpochMilli()))
                .addClaims(claims)
                .signWith(config.tokenSignerPrivKey(), MoreConfigValueConverters.TOKEN_ALGO)
                .compressWith(new GzipCompressionCodec())
                .compact();
    }

    @Extern
    @Override
    public Optional<UserModel> verifyToken(String token) {
        if (Strings.isNullOrEmpty(token)) {
            return Optional.empty();
        }
        if (token.length() > MAX_TOKEN_LENGTH) {
            log.trace("Token is too long, length {}", token.length());
            return Optional.empty();
        }

        Claims claims;
        try {
            claims = Jwts.parser()
                    .setSigningKey(config.tokenSignerPrivKey())
                    .setCompressionCodecResolver(new BoundedCompressionCodecResolver())
                    .parseClaimsJws(token)
                    .getBody();
        } catch (SignatureException ex) {
            // A well-formed but wrongly-signed token is more interesting (possible tampering).
            log.warn("Token signature verification failed: {}", ex.getMessage());
            return Optional.empty();
        } catch (ExpiredJwtException ex) {
            log.trace("Token is past expiration, length {}", token.length());
            return Optional.empty();
        } catch (JwtException ex) {
            // Malformed/unsupported tokens are expected on this public endpoint (stale or corrupted
            // client-supplied tokens); log quietly without the token value or stack trace.
            log.trace("Failed to parse token: {}", ex.getMessage());
            return Optional.empty();
        }

        String projectId;
        String userId;
        try {
            projectId = claims.get("pid", String.class);
            userId = claims.get("uid", String.class);
        } catch (RequiredTypeException ex) {
            log.warn("Invalid type in token (length {})", token.length());
            return Optional.empty();
        }
        if (projectId == null) {
            log.warn("Missing pid in token (length {})", token.length());
            return Optional.empty();
        }
        if (userId == null) {
            log.warn("Missing uid in token (length {})", token.length());
            return Optional.empty();
        }

        Optional<UserModel> userOpt = getUser(projectId, userId);
        if (!userOpt.isPresent()) {
            log.info("User in auth token does not exists, projectId {} userId {}",
                    projectId, userId);
            return Optional.empty();
        }

        // User ids were not always random, it may have been the id of a user since deleted
        if (claims.getIssuedAt() != null
                && userOpt.get().getCreated().truncatedTo(ChronoUnit.SECONDS).isAfter(claims.getIssuedAt().toInstant())) {
            log.debug("Token is older than its user, projectId {} userId {}", projectId, userId);
            return Optional.empty();
        }

        if (userOpt.get().getAuthTokenValidityStart() != null
                && claims.getIssuedAt() != null
                && userOpt.get().getAuthTokenValidityStart().isAfter(claims.getIssuedAt().toInstant())) {
            log.debug("Token is created prior to revocation {}, projectId {} userId {}",
                    userOpt.get().getAuthTokenValidityStart(), projectId, userId);
            return Optional.empty();
        }

        if (claims.get(TOKEN_CLAIM_EMAIL) != null) {
            if (!EmailUtil.isSameAddress(claims.get(TOKEN_CLAIM_EMAIL).toString(), userOpt.get().getEmail())) {
                log.debug("Token was sent to another email, projectId {} userId {}", projectId, userId);
                return Optional.empty();
            }
            return confirmEmail(userOpt.get(), userOpt.get().getEmail());
        }

        return userOpt;
    }

    @Extern
    @Override
    public Optional<UserModel> ssoCreateOrGet(String projectId, String secretKey, String token) {
        return ssoCreateOrGet(projectId, secretKey, token, (accountId, email) -> false);
    }

    @Override
    public Optional<UserModel> ssoCreateOrGet(String projectId, String secretKey, String token, BiPredicate<String, String> isAccountEmail) {
        if (Strings.isNullOrEmpty(token) || Strings.isNullOrEmpty(secretKey)) {
            return Optional.empty();
        }
        if (token.length() > MAX_TOKEN_LENGTH) {
            if (LogUtil.rateLimitAllowLog("ssoCreateOrGet-too-long")) {
                log.warn("SSO token is too long (length {}), projectId {}", token.length(), projectId);
            }
            return Optional.empty();
        }

        Claims claims;
        try {
            claims = Jwts.parser()
                    .setCompressionCodecResolver(new BoundedCompressionCodecResolver())
                    .setSigningKey(new SecretKeySpec(secretKey.getBytes(Charsets.UTF_8), SignatureAlgorithm.HS256.getJcaName()))
                    .parseClaimsJws(token)
                    .getBody();
        } catch (ExpiredJwtException ex) {
            if (LogUtil.rateLimitAllowLog("ssoCreateOrGet-expired-token")) {
                log.warn("Token is past expiration (length {}), projectId {}", token.length(), projectId);
            }
            return Optional.empty();
        } catch (JwtException ex) {
            if (LogUtil.rateLimitAllowLog("ssoCreateOrGet-failed-parse")) {
                // The message may contain parts of the token
                log.warn("Failed to parse token (length {}), projectId {}: {}", token.length(), projectId, ex.getClass().getSimpleName());
            }
            return Optional.empty();
        }

        String guid;
        Optional<String> emailOpt;
        Optional<String> nameOpt;
        Optional<Boolean> emailVerifiedOpt;
        try {
            guid = claims.get("guid", String.class);
            if (guid == null) {
                if (LogUtil.rateLimitAllowLog("ssoCreateOrGet-missing-guid")) {
                    log.warn("Missing guid in token (length {})", token.length());
                }
                return Optional.empty();
            }
            emailOpt = Optional.ofNullable(claims.get("email", String.class));
            nameOpt = Optional.ofNullable(claims.get("name", String.class));
            emailVerifiedOpt = Optional.ofNullable(claims.get("email_verified"))
                    .map(emailVerified -> "true".equals(emailVerified.toString()));
        } catch (RequiredTypeException ex) {
            if (LogUtil.rateLimitAllowLog("ssoCreateOrGet-invalid-type")) {
                log.warn("Invalid type in token (length {})", token.length(), ex);
            }
            return Optional.empty();
        }

        // Anyone that was once a teammate may still know the key and the account ids. A missing claim is fine, whoever has
        // the key could add it as well.
        if (isTeammateUser(projectId, guid, user -> emailOpt
                .filter(email -> emailVerifiedOpt.orElse(true))
                .filter(email -> EmailUtil.isSameAddress(email, user.getEmail()) || isAccountEmail.test(guid, email))
                .isPresent())) {
            if (LogUtil.rateLimitAllowLog("ssoCreateOrGet-teammate-refused")) {
                log.info("SSO token refused, guid is an account of a teammate, projectId {}", projectId);
            }
            return Optional.empty();
        }

        // The project vouches for its own users, so an email links to an existing user by default. Moderators can
        // see and change everything on the portal, linking to one needs an explicit claim that the email is verified.
        AtomicBoolean isAccessReset = new AtomicBoolean();
        Optional<UserModel> userModelOpt = createOrGet(projectId, guid, () -> emailOpt, () -> nameOpt, false,
                existingUser -> emailVerifiedOpt.orElse(existingUser.getIsMod() != Boolean.TRUE),
                emailVerifiedOpt.orElse(null),
                Optional.of(isAccessReset),
                false);
        if (userModelOpt.isEmpty()) {
            if (LogUtil.rateLimitAllowLog("ssoCreateOrGet-email-link-refused")) {
                log.warn("SSO token refused, email belongs to an existing user and is not verified, projectId {}", projectId);
            }
            return Optional.empty();
        }
        UserModel userModel = userModelOpt.get();

        // Linking just now invalidated earlier tokens. The one that did it is good and the page may send it again.
        if (!isAccessReset.get()
                && userModel.getAuthTokenValidityStart() != null
                && claims.getIssuedAt() != null
                && userModel.getAuthTokenValidityStart().minus(SSO_TOKEN_REUSE_GRACE).isAfter(claims.getIssuedAt().toInstant())) {
            log.debug("SSO Token is created prior to revocation {}, projectId {} userId {}",
                    userModel.getAuthTokenValidityStart(), projectId, userModel.getUserId());
            return Optional.empty();
        }

        // Moving the email invalidates earlier tokens, a page may keep sending one for longer than it can be reused
        if (claims.getIssuedAt() == null
                || claims.getIssuedAt().toInstant().isAfter(Instant.now().minus(SSO_TOKEN_REUSE_GRACE))) {
            userModel = followSignInEmail(userModel, guid, emailOpt, emailVerifiedOpt.orElse(null));
        }
        return Optional.of(userModel);
    }

    /** Whether a guid is of an account with access to the project and has a user that the caller is not known to own */
    private boolean isTeammateUser(String projectId, String guid, Predicate<UserModel> isOwner) {
        return projectStore.getProject(projectId, true)
                .filter(project -> project.isAdmin(guid))
                .flatMap(project -> getUserByIdentifier(projectId, IdentifierType.GUID, guid))
                .filter(isOwner.negate())
                .isPresent();
    }

    @Extern
    @Override
    public Optional<UserModel> oauthCreateOrGet(String projectId, NotificationMethodsOauth oauthProvider, String clientSecret, String redirectUrl, String code) {
        try (KeyedConcurrencyLimiter.Permit permit = oauthLimiter.acquire(projectId)
                .orElseThrow(() -> new ApiException(Response.Status.SERVICE_UNAVAILABLE,
                        "Too many logins in progress, please try again"))) {
            return oauthFetchAndCreateOrGet(projectId, oauthProvider, clientSecret, redirectUrl, code);
        }
    }

    private Optional<UserModel> oauthFetchAndCreateOrGet(String projectId, NotificationMethodsOauth oauthProvider, String clientSecret, String redirectUrl, String code) {
        return OAuthUtil
                .fetch(
                        outboundUrlGuard,
                        gson,
                        projectId,
                        redirectUrl,
                        oauthProvider.getTokenUrl(),
                        oauthProvider.getUserProfileUrl(),
                        oauthProvider.getGuidJsonPath(),
                        Optional.ofNullable(Strings.emptyToNull(oauthProvider.getNameJsonPath())),
                        Optional.ofNullable(Strings.emptyToNull(oauthProvider.getEmailUrl())),
                        Optional.ofNullable(Strings.emptyToNull(oauthProvider.getEmailJsonPath())),
                        oauthProvider.getClientId(),
                        clientSecret,
                        code)
                .map(result -> oauthCreateOrGet(projectId, oauthProvider, result));
    }

    @VisibleForTesting
    public UserModel oauthCreateOrGet(String projectId, NotificationMethodsOauth oauthProvider, OAuthResult result) {
        // Ids are only unique within a provider. The host identifies it even after the provider is set up anew.
        String guid = OAUTH_GUID_PREFIX + Strings.nullToEmpty(URI.create(oauthProvider.getUserProfileUrl().trim()).getHost()).toLowerCase()
                + ":" + result.getGuid();
        if (getUserByIdentifier(projectId, IdentifierType.GUID, guid).isEmpty()) {
            // Users created before ids were kept apart by provider
            Optional<UserModel> unscopedUserOpt = getUserByIdentifier(projectId, IdentifierType.GUID, result.getGuid())
                    .filter(user -> isSameOauthUser(projectId, user, result));
            if (unscopedUserOpt.isPresent()) {
                guid = result.getGuid();
            }
        }
        UserModel user = createOrGet(
                projectId,
                guid,
                result::getEmailOpt,
                result::getNameOpt,
                false,
                existingUser -> result.isEmailVerified(),
                result.isEmailVerified(),
                Optional.of(new AtomicBoolean()),
                false)
                .orElseThrow(() -> new ApiException(Response.Status.CONFLICT,
                        "User with your email already exists, please sign in using your email instead"));
        return followSignInEmail(user, guid, result.getEmailOpt(), result.isEmailVerified());
    }

    /**
     * Whether a user stored under an id that does not tell its source is the one signing in. If the project has several
     * sources, a different or missing email means that another source may happen to use the same id.
     */
    private boolean isSameOauthUser(String projectId, UserModel user, OAuthResult result) {
        if (Strings.isNullOrEmpty(user.getEmail())
                || EmailUtil.isSameAddress(user.getEmail(), result.getEmailOpt().orElse(null))) {
            return true;
        }
        return isOauthOnlySource(projectId);
    }

    private boolean isOauthOnlySource(String projectId) {
        return projectStore.getProject(projectId, true)
                .map(project -> project.getVersionedConfigAdmin().getConfig())
                // SSO tokens are accepted as long as there is a key
                .filter(config -> Strings.isNullOrEmpty(config.getSsoSecretKey()))
                .map(config -> config.getUsers().getOnboarding().getNotificationMethods())
                .filter(methods -> methods.getSso() == null && methods.getOauth().size() == 1)
                .isPresent();
    }

    @Extern
    @Override
    public UserModel createOrGet(String projectId, String guid, Optional<String> emailOpt, Optional<String> nameOpt, boolean isMod) {
        return createOrGet(projectId, guid, () -> emailOpt, () -> nameOpt, isMod);
    }

    @Override
    public UserModel createOrGet(String projectId, String guid, Supplier<Optional<String>> emailOptSupplier, Supplier<Optional<String>> nameOptSupplier, boolean isMod) {
        return createOrGet(projectId, guid, emailOptSupplier, nameOptSupplier, isMod, existingUser -> true, null, Optional.empty(), false)
                .orElseThrow();
    }

    @Override
    public UserModel importCreateOrGet(String projectId, String guid, Supplier<Optional<String>> emailOptSupplier, Supplier<Optional<String>> nameOptSupplier, boolean canLinkModerator) {
        return createOrGet(projectId, guid, emailOptSupplier, nameOptSupplier, false,
                existingUser -> canLinkModerator || existingUser.getIsMod() != Boolean.TRUE, null, Optional.empty(), true)
                .or(() -> createOrGet(projectId, guid, Optional::empty, nameOptSupplier, false, existingUser -> false, null, Optional.empty(), true))
                .orElseThrow();
    }

    @Override
    public void admitImportedUser(String projectId, String userId) {
        userSchema.table().updateItem(new UpdateItemSpec()
                .withPrimaryKey(userSchema.primaryKey(Map.of(
                        "projectId", projectId,
                        "userId", userId)))
                .withExpected(new Expected(userSchema.partitionKeyName()).exists())
                .addAttributeUpdate(new AttributeUpdate("importedOnly")
                        .put(userSchema.toDynamoValue("importedOnly", false))));
    }

    /**
     * @param canLinkByEmail    Whether a user that exists under the same email, but not under this guid, may be taken
     *                          over by it. Empty is returned if not.
     * @param emailVerified     Whether the email is known to belong to the holder of this guid, null if the source does
     *                          not say
     * @param signInAccessReset Present if the holder of this guid is signing in. If that links to a user whose email was
     *                          never proven, or is the first sign in of a guid attached without one, whoever had access
     *                          to that user loses it. This is then set to true.
     * @param isImport          Whether the user is needed as an author of imported content.
     */
    private Optional<UserModel> createOrGet(String projectId, String guid, Supplier<Optional<String>> emailOptSupplier, Supplier<Optional<String>> nameOptSupplier, boolean isMod, Predicate<UserModel> canLinkByEmail, @Nullable Boolean emailVerified, Optional<AtomicBoolean> signInAccessReset, boolean isImport) {
        Optional<UserModel> userOpt = getUserByIdentifier(projectId, IdentifierType.GUID, guid);
        if (signInAccessReset.isPresent() && userOpt.isPresent() && !guid.equals(userOpt.get().getSsoGuid())) {
            UserModel attachedUser = userOpt.get();
            // The claim says nothing about any other email
            boolean isSameEmail = emailOptSupplier.get()
                    .map(email -> EmailUtil.isSameAddress(email, attachedUser.getEmail()))
                    .orElse(emailVerified == null);
            // As long as nobody else is known to own the user, whoever proves the email later evicts this guid again
            boolean isUnowned = !attachedUser.hasProvenEmail() && !attachedUser.hasSingleSignOn() && attachedUser.getIsMod() != Boolean.TRUE;
            if (!claimAttachedGuid(attachedUser, guid, isUnowned || (isSameEmail && canLinkByEmail.test(attachedUser)))) {
                userOpt = Optional.empty();
            }
        }
        if (signInAccessReset.isPresent() && userOpt.isPresent()
                && (Strings.isNullOrEmpty(userOpt.get().getSsoGuid()) || isGuidReplacedByImport(userOpt.get(), guid))) {
            userOpt = Optional.of(restoreSignInGuid(userOpt.get(), guid));
        }
        if (!isImport && userOpt.isPresent() && userOpt.get().isImportedAuthorOnly()) {
            admitImportedUser(projectId, userOpt.get().getUserId());
        }
        // Looking up the email may be a remote call
        if (userOpt.isPresent() && signInAccessReset.isEmpty() && emailVerified == null) {
            return userOpt;
        }
        Optional<String> emailOpt = emailOptSupplier.get();
        if (userOpt.isPresent()) {
            // The guid may have been attached without a login to a user created by someone else
            if (signInAccessReset.isPresent()
                    && emailVerified != Boolean.FALSE
                    && userOpt.get().getEmailVerified() == Boolean.FALSE
                    && emailOpt.isPresent()
                    && EmailUtil.isSameAddress(emailOpt.get(), userOpt.get().getEmail())) {
                return Optional.of(linkGuid(userOpt.get(), guid, true, emailVerified, signInAccessReset, isImport));
            }
            return Optional.of(updateEmailVerified(userOpt.get(), emailOpt, emailVerified));
        }
        if (emailOpt.isPresent()) {
            userOpt = getUserByIdentifier(projectId, IdentifierType.EMAIL, emailOpt.get());
            if (userOpt.isPresent() && !canLinkByEmail.test(userOpt.get())) {
                return Optional.empty();
            }
            if (userOpt.isPresent() && signInAccessReset.isPresent() && isOtherPersonOfSameSource(userOpt.get(), guid, isMod)) {
                // The source has given the email to someone else since
                if (emailVerified == Boolean.FALSE) {
                    emailOpt = Optional.empty();
                } else {
                    moveSignInEmail(userOpt.get(), null, null);
                }
                userOpt = Optional.empty();
            }

            // A user already exists that was created a different way other than SSO, OAuth, ...
            // So let's associate that user with this GUID
            if (userOpt.isPresent()) {
                UserModel existingUser = userOpt.get();
                // Without a login keep an existing guid that is unproven, the login that proves the email has to remove it
                if (signInAccessReset.isEmpty()
                        && !existingUser.hasProvenEmail()
                        && !Strings.isNullOrEmpty(existingUser.getSsoGuid())) {
                    return userOpt;
                }
                UserModel linkedUser = linkGuid(existingUser, guid, false, emailVerified, signInAccessReset, isImport);
                if (isMod && linkedUser.getIsMod() != Boolean.TRUE) {
                    linkedUser = updateUser(projectId, linkedUser.getUserId(), UserUpdateAdmin.builder().isMod(true).build()).getUser();
                }
                return Optional.of(linkedUser);
            }
        }
        if (!userOpt.isPresent()) {
            Optional<String> nameOpt = nameOptSupplier.get();
            userOpt = Optional.of(createUser(new UserModel(
                    projectId,
                    genUserId(nameOpt),
                    guid,
                    isMod ? Boolean.TRUE : null,
                    nameOpt.orElse(null),
                    emailOpt.orElse(null),
                    emailOpt.isPresent() ? emailVerified : null,
                    null,
                    null,
                    null,
                    emailOpt.isPresent(),
                    0,
                    null,
                    null,
                    null,
                    Instant.now(),
                    null,  // pic
                    null,  // picUrl
                    null,
                    null,
                    null,
                    null,
                    null,  // isTracked
                    ImmutableSet.of(),
                    null,  // formerModGuid
                    isImport,
                    null,  // emailChangedAt
                    null))  // formerAccountId
                    .getUser());
        }
        return userOpt;
    }

    /**
     * Whether a user found by email signs in at the same place as the holder of the guid, but as someone else. Ids given by
     * an import or by another source are of the same person.
     */
    private boolean isOtherPersonOfSameSource(UserModel user, String guid, boolean isAccount) {
        String userGuid = user.getSsoGuid();
        if (!user.hasSingleSignOn() || guid.equals(userGuid)) {
            return false;
        }
        if (userGuid.startsWith(OAUTH_GUID_PREFIX)) {
            return guid.startsWith(userGuid.substring(0, userGuid.indexOf(':', OAUTH_GUID_PREFIX.length()) + 1));
        }
        boolean isUserOfAccount = projectStore.getProject(user.getProjectId(), true)
                .filter(project -> project.isAdmin(userGuid))
                .isPresent();
        if (isAccount) {
            return isUserOfAccount;
        }
        if (isUserOfAccount || userGuid.equals(user.getFormerAccountId())) {
            return false;
        }
        // OAuth ids from before they told the provider
        return !guid.startsWith(OAUTH_GUID_PREFIX) || isOauthOnlySource(user.getProjectId());
    }

    /**
     * Call when someone signs in with a guid other than the user's own.
     *
     * @param canLink Whether the holder of the guid could have been linked to the user when signing in
     * @return False if the guid was attached without a login and does not entitle to the user, it is then detached
     */
    private boolean claimAttachedGuid(UserModel user, String guid, boolean canLink) {
        IdentifierUser identifierUser = identifierToUserIdSchema.fromItem(identifierToUserIdSchema.table().getItem(new GetItemSpec()
                .withPrimaryKey(identifierToUserIdSchema.primaryKey(Map.of(
                        "projectId", user.getProjectId(),
                        "type", IdentifierType.GUID.getType(),
                        "identifierHash", toIdentifierHash(IdentifierType.GUID, guid))))
                .withConsistentRead(true)));
        if (identifierUser == null || !user.getUserId().equals(identifierUser.getUserId())) {
            return false;
        }
        if (identifierUser.getAttachedWithoutLogin() != Boolean.TRUE) {
            return true;
        }
        if (!canLink) {
            deleteDanglingIdentifier(identifierUser);
            return false;
        }
        try {
            identifierToUserIdSchema.table().updateItem(new UpdateItemSpec()
                    .withPrimaryKey(identifierToUserIdSchema.primaryKey(identifierUser))
                    .withConditionExpression("#userId = :userId")
                    .withUpdateExpression("REMOVE #attachedWithoutLogin")
                    .withNameMap(Map.of(
                            "#userId", "userId",
                            "#attachedWithoutLogin", "attachedWithoutLogin"))
                    .withValueMap(Map.of(":userId", identifierUser.getUserId())));
        } catch (ConditionalCheckFailedException ex) {
            return false;
        }
        return true;
    }

    private static boolean isGuidReplacedByImport(UserModel user, String guid) {
        return !Strings.isNullOrEmpty(user.getSsoGuid())
                && !user.getSsoGuid().equals(guid)
                && IMPORTED_SSO_GUID_PATTERN.matcher(user.getSsoGuid()).matches();
    }

    /**
     * Imports used to replace the guid of an existing member, and one attached without a login is not set at all. Only
     * the one used to sign in vouches for the user, see {@link com.smotana.clearflask.web.security.ProjectAccess}.
     */
    private UserModel restoreSignInGuid(UserModel user, String guid) {
        Map<String, String> nameMap = Maps.newHashMap(Map.of(
                "#ssoGuid", "ssoGuid",
                "#importedOnly", "importedOnly"));
        Map<String, Object> valMap = Maps.newHashMap(Map.of(
                ":ssoGuid", guid,
                ":importedOnly", false));
        String updateExpression = "SET #ssoGuid = :ssoGuid, #importedOnly = :importedOnly";
        String conditionExpression;
        if (Strings.isNullOrEmpty(user.getSsoGuid())) {
            nameMap.put("#partitionKey", userSchema.partitionKeyName());
            conditionExpression = "attribute_exists(#partitionKey) AND attribute_not_exists(#ssoGuid)";
            if (user.getEmailVerified() == null) {
                // Without a guid an unset flag means unverified, with one it means unknown
                nameMap.put("#emailVerified", "emailVerified");
                valMap.put(":emailVerified", false);
                updateExpression += ", #emailVerified = :emailVerified";
                conditionExpression += " AND attribute_not_exists(#emailVerified)";
            }
        } else {
            valMap.put(":ssoGuidOld", user.getSsoGuid());
            conditionExpression = "#ssoGuid = :ssoGuidOld";
        }
        try {
            return userSchema.fromItem(userSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(userSchema.primaryKey(user))
                            .withConditionExpression(conditionExpression)
                            .withUpdateExpression(updateExpression)
                            .withNameMap(nameMap)
                            .withValueMap(valMap)
                            .withReturnValues(ReturnValue.ALL_NEW))
                    .getItem());
        } catch (ConditionalCheckFailedException ex) {
            log.debug("User guid changed during login, projectId {} userId {}", user.getProjectId(), user.getUserId());
            return getUser(user.getProjectId(), user.getUserId(), true)
                    .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "User not found", ex));
        }
    }

    /** @param isGuidOfUser Whether the guid already identifies this user, false if it is yet unknown */
    private UserModel linkGuid(UserModel user, String guid, boolean isGuidOfUser, @Nullable Boolean emailVerified, Optional<AtomicBoolean> signInAccessReset, boolean isImport) {
        ImmutableList.Builder<TransactWriteItem> transactionsBuilder = ImmutableList.builder();
        Map<String, String> nameMap = Maps.newHashMap(Map.of(
                "#partitionKey", userSchema.partitionKeyName(),
                "#email", "email",
                "#ssoGuid", "ssoGuid",
                "#importedOnly", "importedOnly"));
        Map<String, AttributeValue> valMap = Maps.newHashMap(Map.of(
                ":email", userSchema.toAttrValue("email", user.getEmail()),
                // An existing member doesn't lose access by being matched to an imported author
                ":importedOnly", userSchema.toAttrValue("importedOnly", isImport && user.isImportedAuthorOnly())));
        List<String> setUpdates = Lists.newArrayList("#importedOnly = :importedOnly");
        if (signInAccessReset.isPresent()) {
            // Otherwise the user would be considered to use single sign-on without having ever done so
            valMap.put(":ssoGuid", userSchema.toAttrValue("ssoGuid", guid));
            setUpdates.add("#ssoGuid = :ssoGuid");
        }
        List<String> removeUpdates = Lists.newArrayList();
        if (signInAccessReset.isPresent()) {
            // From now on the email is the one of the login, see followSignInEmail
            nameMap.put("#emailChangedAt", "emailChangedAt");
            removeUpdates.add("#emailChangedAt");
        }
        // What is known about the email must not end up on another one changed meanwhile, and an identity linked meanwhile
        // would not be revoked
        String conditionExpression = "attribute_exists(#partitionKey) AND #email = :email AND " + ssoGuidUnchangedCondition(user, valMap);

        boolean isUnproven = !user.hasProvenEmail();
        boolean isAccessReset = signInAccessReset.isPresent() && isUnproven;
        if (isGuidOfUser) {
            // Parallel logins must not reset each other
            nameMap.put("#emailVerified", "emailVerified");
            valMap.put(":emailUnverified", userSchema.toAttrValue("emailVerified", false));
            conditionExpression += " AND #emailVerified = :emailUnverified";
        } else {
            transactionsBuilder.add(new TransactWriteItem().withPut(new Put()
                    .withTableName(identifierToUserIdSchema.tableName())
                    .withItem(identifierToUserIdSchema.toAttrMap(toIdentifierUser(
                            IdentifierType.GUID, guid, user.getProjectId(), user.getUserId()).toBuilder()
                            .attachedWithoutLogin(signInAccessReset.isEmpty() ? true : null).build()))
                    .withConditionExpression("attribute_not_exists(#partitionKey)")
                    .withExpressionAttributeNames(Map.of(
                            "#partitionKey", identifierToUserIdSchema.partitionKeyName()))));
        }

        if (isUnproven) {
            // Without a guid an unset flag means unverified, with one it means unknown. Make it explicit when attaching a
            // guid without a login, so that the first login can tell.
            Boolean emailVerifiedUpdated = emailVerified == null && signInAccessReset.isEmpty() ? Boolean.FALSE : emailVerified;
            nameMap.put("#emailVerified", "emailVerified");
            if (emailVerifiedUpdated == null) {
                removeUpdates.add("#emailVerified");
            } else {
                valMap.put(":emailVerified", userSchema.toAttrValue("emailVerified", emailVerifiedUpdated));
                setUpdates.add("#emailVerified = :emailVerified");
            }
            nameMap.put("#emailLastUpdated", "emailLastUpdated");
            removeUpdates.add("#emailLastUpdated");
        }
        if (isAccessReset) {
            // Tokens are issued in whole seconds, the ones issued as part of this login must stay valid
            Instant loginAt = Instant.now().truncatedTo(ChronoUnit.SECONDS);
            resetUnprovenAccess(user.getAuthTokenValidityStart() != null && user.getAuthTokenValidityStart().isAfter(loginAt)
                    ? user.getAuthTokenValidityStart() : loginAt, nameMap, valMap, setUpdates, removeUpdates);
            transactionsBuilder.addAll(revokeUnprovenIdentity(user, Optional.of(guid)));
            // Before linking, as linking happens only once and must not succeed if this fails
            revokeSessions(user.getProjectId(), user.getUserId(), Optional.empty());
        }

        transactionsBuilder.add(new TransactWriteItem().withUpdate(new Update()
                .withTableName(userSchema.tableName())
                .withKey(ItemUtils.toAttributeValueMap(userSchema.primaryKey(Map.of(
                        "userId", user.getUserId(),
                        "projectId", user.getProjectId()))))
                .withUpdateExpression("SET " + String.join(", ", setUpdates)
                        + (removeUpdates.isEmpty() ? "" : " REMOVE " + String.join(", ", removeUpdates)))
                .withConditionExpression(conditionExpression)
                .withExpressionAttributeNames(nameMap)
                .withExpressionAttributeValues(valMap)));
        try {
            dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(transactionsBuilder.build()));
        } catch (TransactionCanceledException ex) {
            if (ex.getCancellationReasons().stream().map(CancellationReason::getCode).anyMatch("ConditionalCheckFailed"::equals)) {
                if (isGuidOfUser) {
                    log.debug("User changed during login, projectId {} userId {}", user.getProjectId(), user.getUserId());
                    return getUser(user.getProjectId(), user.getUserId(), true)
                            .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "User not found", ex));
                }
                throw new ApiException(Response.Status.CONFLICT, "User with your email already exists", ex);
            }
            throw ex;
        }

        if (isAccessReset) {
            signInAccessReset.get().set(true);
            releasePushIdentifiers(user);
            // The password was still usable until now
            revokeSessions(user.getProjectId(), user.getUserId(), Optional.empty());
        }
        return getUser(user.getProjectId(), user.getUserId(), true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "User not found"));
    }

    /** Records what a login tells about the email, only if it is about the same email and nothing stronger is known. */
    private UserModel updateEmailVerified(UserModel user, Optional<String> loginEmailOpt, @Nullable Boolean emailVerified) {
        if (emailVerified == null
                || user.hasProvenEmail()
                || (emailVerified.equals(user.getEmailVerified()) && user.getEmailLastUpdated() == null)
                || Strings.isNullOrEmpty(user.getEmail())
                || loginEmailOpt.filter(email -> EmailUtil.isSameAddress(email, user.getEmail())).isEmpty()) {
            return user;
        }
        try {
            return userSchema.fromItem(userSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(userSchema.primaryKey(user))
                            .withConditionExpression("#email = :email")
                            .withUpdateExpression("SET #emailVerified = :emailVerified REMOVE #emailLastUpdated")
                            .withNameMap(new NameMap()
                                    .with("#email", "email")
                                    .with("#emailVerified", "emailVerified")
                                    .with("#emailLastUpdated", "emailLastUpdated"))
                            .withValueMap(new ValueMap()
                                    .withString(":email", user.getEmail())
                                    .withBoolean(":emailVerified", emailVerified))
                            .withReturnValues(ReturnValue.ALL_NEW))
                    .getItem());
        } catch (ConditionalCheckFailedException ex) {
            log.debug("User email changed during login, projectId {} userId {}", user.getProjectId(), user.getUserId());
            return user;
        }
    }

    @Override
    public UserModel accountCreateOrGet(String projectId, AccountStore.Account account) {
        UserModel user = createOrGet(projectId, account.getAccountId(), () -> Optional.of(account.getEmail()), () -> Optional.of(account.getName()), true,
                existingUser -> true, account.getEmailVerified(), Optional.of(new AtomicBoolean()), false)
                .orElseThrow();
        return followSignInEmail(user, account.getAccountId(), Optional.of(account.getEmail()), account.getEmailVerified());
    }

    /**
     * Call after someone signed in. If their email changed where they sign in, whoever has the previous one must not
     * receive login links nor be taken for this user. An email changed here since is kept.
     */
    private UserModel followSignInEmail(UserModel user, String guid, Optional<String> emailOpt, @Nullable Boolean emailVerified) {
        String email = emailOpt.map(Strings::emptyToNull).orElse(null);
        if (email == null
                || emailVerified == Boolean.FALSE
                || !guid.equals(user.getSsoGuid())
                // Someone else may have access until the login that proves it
                || user.getEmailVerified() == Boolean.FALSE
                || EmailUtil.isSameAddress(email, user.getEmail())
                || user.getEmailChangedAt() != null
                || user.getEmailLastUpdated() != null) {
            return user;
        }
        boolean isTaken = getUserByIdentifier(user.getProjectId(), IdentifierType.EMAIL, email)
                .filter(other -> !other.getUserId().equals(user.getUserId()))
                .isPresent();
        if (isTaken && Strings.isNullOrEmpty(user.getEmail())) {
            return user;
        }
        return moveSignInEmail(user, isTaken ? null : email, emailVerified);
    }

    /**
     * Earlier login links stop working, sessions are kept.
     *
     * @param email Null to leave the user without one until the next login
     */
    private UserModel moveSignInEmail(UserModel user, @Nullable String email, @Nullable Boolean emailVerified) {
        Map<String, String> nameMap = Maps.newHashMap(Map.of(
                "#partitionKey", userSchema.partitionKeyName(),
                "#ssoGuid", "ssoGuid",
                "#emailVerified", "emailVerified",
                "#authTokenValidityStart", "authTokenValidityStart"));
        // Tokens are issued in whole seconds, the ones issued as part of this login must stay valid
        Map<String, AttributeValue> valMap = Maps.newHashMap(Map.of(
                ":authTokenValidityStart", userSchema.toAttrValue("authTokenValidityStart", Instant.now().truncatedTo(ChronoUnit.SECONDS))));
        List<String> setUpdates = Lists.newArrayList("#authTokenValidityStart = :authTokenValidityStart");
        List<String> removeUpdates = Lists.newArrayList();
        String conditionExpression = "attribute_exists(#partitionKey) AND " + ssoGuidUnchangedCondition(user, valMap)
                + " AND " + unchangedCondition("email", user.getEmail(), nameMap, valMap);
        if (email == null) {
            removeUpdates.add("#email");
            nameMap.put("#emailChangedAt", "emailChangedAt");
            removeUpdates.add("#emailChangedAt");
            nameMap.put("#emailLastUpdated", "emailLastUpdated");
            removeUpdates.add("#emailLastUpdated");
        } else {
            valMap.put(":email", userSchema.toAttrValue("email", email));
            setUpdates.add("#email = :email");
            // Same as when signing up with an email. Every removal of an email sets the start, notifications may then have
            // been turned off by choice.
            if (Strings.isNullOrEmpty(user.getEmail()) && user.getAuthTokenValidityStart() == null) {
                nameMap.put("#emailNotify", "emailNotify");
                valMap.put(":emailNotify", userSchema.toAttrValue("emailNotify", true));
                setUpdates.add("#emailNotify = :emailNotify");
            }
        }
        if (email == null && user.getEmailVerified() == Boolean.FALSE) {
            // Someone else may still have access, see followSignInEmail
            nameMap.remove("#emailVerified");
        } else if (email == null || emailVerified == null) {
            removeUpdates.add("#emailVerified");
        } else {
            valMap.put(":emailVerified", userSchema.toAttrValue("emailVerified", true));
            setUpdates.add("#emailVerified = :emailVerified");
        }
        try {
            dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(ImmutableList.<TransactWriteItem>builder()
                    .add(new TransactWriteItem().withUpdate(new Update()
                            .withTableName(userSchema.tableName())
                            .withKey(ItemUtils.toAttributeValueMap(userSchema.primaryKey(user)))
                            .withConditionExpression(conditionExpression)
                            .withUpdateExpression("SET " + String.join(", ", setUpdates)
                                    + (removeUpdates.isEmpty() ? "" : " REMOVE " + String.join(", ", removeUpdates)))
                            .withExpressionAttributeNames(nameMap)
                            .withExpressionAttributeValues(valMap)))
                    .addAll(updateEmailIdentifier(user, email))
                    .build()));
        } catch (TransactionCanceledException ex) {
            if (ex.getCancellationReasons().stream().map(CancellationReason::getCode).noneMatch("ConditionalCheckFailed"::equals)) {
                throw ex;
            }
            // Next login tries again
            log.debug("User changed during login, projectId {} userId {}", user.getProjectId(), user.getUserId());
            return user;
        }
        UserModel userUpdated = getUser(user.getProjectId(), user.getUserId(), true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "User not found"));
        indexUser(userUpdated);
        return userUpdated;
    }

    @Override
    public Optional<UserModel> confirmEmail(UserModel user, String email) {
        if (!EmailUtil.isSameAddress(email, user.getEmail())) {
            return Optional.empty();
        }
        if (user.hasProvenEmail()) {
            return Optional.of(user);
        }
        revokeSessions(user.getProjectId(), user.getUserId(), Optional.empty());
        List<TransactWriteItem> revokeIdentity = revokeUnprovenIdentity(user, Optional.empty());
        Map<String, String> nameMap = Maps.newHashMap(Map.of(
                "#partitionKey", userSchema.partitionKeyName(),
                "#email", "email",
                "#ssoGuid", "ssoGuid",
                "#emailVerified", "emailVerified",
                "#emailLastUpdated", "emailLastUpdated"));
        Map<String, AttributeValue> valMap = Maps.newHashMap(Map.of(
                ":email", userSchema.toAttrValue("email", user.getEmail()),
                ":emailVerified", userSchema.toAttrValue("emailVerified", true)));
        List<String> setUpdates = Lists.newArrayList("#emailVerified = :emailVerified");
        List<String> removeUpdates = Lists.newArrayList("#emailLastUpdated");
        if (user.isImportedAuthorOnly()) {
            // Confirming the email is not enough to be let in, see UserBindUtil#tryAdmit
            nameMap.put("#importedOnly", "importedOnly");
            valMap.put(":importedOnly", userSchema.toAttrValue("importedOnly", true));
            setUpdates.add("#importedOnly = :importedOnly");
        }
        resetUnprovenAccess(Instant.now(), nameMap, valMap, setUpdates, removeUpdates);
        if (!revokeIdentity.isEmpty()) {
            removeUpdates.add("#ssoGuid");
        }
        String ssoGuidUnchangedCondition = ssoGuidUnchangedCondition(user, valMap);
        try {
            dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(ImmutableList.<TransactWriteItem>builder()
                    .add(new TransactWriteItem().withUpdate(new Update()
                            .withTableName(userSchema.tableName())
                            .withKey(ItemUtils.toAttributeValueMap(userSchema.primaryKey(Map.of(
                                    "projectId", user.getProjectId(),
                                    "userId", user.getUserId()))))
                            // The email may be changed at the same time
                            .withConditionExpression("attribute_exists(#partitionKey) AND #email = :email AND " + ssoGuidUnchangedCondition)
                            .withUpdateExpression("SET " + String.join(", ", setUpdates) + " REMOVE " + String.join(", ", removeUpdates))
                            .withExpressionAttributeNames(nameMap)
                            .withExpressionAttributeValues(valMap)))
                    .addAll(revokeIdentity)
                    .build()));
        } catch (TransactionCanceledException ex) {
            if (ex.getCancellationReasons().stream().map(CancellationReason::getCode).noneMatch("ConditionalCheckFailed"::equals)) {
                throw ex;
            }
            log.debug("User changed while confirming email, projectId {} userId {}", user.getProjectId(), user.getUserId());
            // It may have been confirmed by a parallel request
            return getUser(user.getProjectId(), user.getUserId(), true)
                    .filter(UserModel::hasProvenEmail)
                    .filter(userCurrent -> EmailUtil.isSameAddress(email, userCurrent.getEmail()));
        }
        releasePushIdentifiers(user);
        // The password was still usable until now
        revokeSessions(user.getProjectId(), user.getUserId(), Optional.empty());
        return getUser(user.getProjectId(), user.getUserId(), true);
    }

    @Override
    public Optional<UserModel> revokeUnprovenAccess(UserModel user) {
        // With single sign-on an unset flag means unknown
        if (user.hasProvenEmail() || (user.hasSingleSignOn() && user.getEmailVerified() != Boolean.FALSE)) {
            return Optional.empty();
        }
        Map<String, String> nameMap = Maps.newHashMap(Map.of(
                "#partitionKey", userSchema.partitionKeyName(),
                "#ssoGuid", "ssoGuid"));
        Map<String, AttributeValue> valMap = Maps.newHashMap();
        List<String> setUpdates = Lists.newArrayList();
        List<String> removeUpdates = Lists.newArrayList();
        // Tokens are issued in whole seconds, the one sent to invite the moderator must be valid
        resetUnprovenAccess(Instant.now().truncatedTo(ChronoUnit.SECONDS), nameMap, valMap, setUpdates, removeUpdates);
        String conditionExpression = "attribute_exists(#partitionKey) AND " + ssoGuidUnchangedCondition(user, valMap)
                + " AND " + unchangedCondition("email", user.getEmail(), nameMap, valMap);
        try {
            dynamo.updateItem(new UpdateItemRequest()
                    .withTableName(userSchema.tableName())
                    .withKey(ItemUtils.toAttributeValueMap(userSchema.primaryKey(user)))
                    .withConditionExpression(conditionExpression)
                    .withUpdateExpression("SET " + String.join(", ", setUpdates) + " REMOVE " + String.join(", ", removeUpdates))
                    .withExpressionAttributeNames(nameMap)
                    .withExpressionAttributeValues(valMap));
        } catch (ConditionalCheckFailedException ex) {
            throw new ApiException(Response.Status.CONFLICT, "User was changed at the same time, please try again.", ex);
        }
        releasePushIdentifiers(user);
        revokeSessions(user.getProjectId(), user.getUserId(), Optional.empty());
        return getUser(user.getProjectId(), user.getUserId(), true);
    }

    /** Whoever used the user before may not own the email, so nothing they could sign in with may keep working. */
    private void resetUnprovenAccess(Instant authTokenValidityStart, Map<String, String> nameMap, Map<String, AttributeValue> valMap, List<String> setUpdates, List<String> removeUpdates) {
        nameMap.put("#authTokenValidityStart", "authTokenValidityStart");
        valMap.put(":authTokenValidityStart", userSchema.toAttrValue("authTokenValidityStart", authTokenValidityStart));
        setUpdates.add("#authTokenValidityStart = :authTokenValidityStart");
        for (String attribute : new String[]{"password", "iosPushToken", "androidPushToken", "browserPushToken"}) {
            nameMap.put("#" + attribute, attribute);
            removeUpdates.add("#" + attribute);
        }
    }

    /** Expects #ssoGuid to be a defined name */
    private String ssoGuidUnchangedCondition(UserModel user, Map<String, AttributeValue> valMap) {
        if (user.getSsoGuid() == null) {
            return "attribute_not_exists(#ssoGuid)";
        }
        valMap.put(":ssoGuidOld", userSchema.toAttrValue("ssoGuid", user.getSsoGuid()));
        return "#ssoGuid = :ssoGuidOld";
    }

    /**
     * Whoever holds the identity that created the user could otherwise sign in again. A legitimate one links again by
     * email if its source vouches for the email. Otherwise it cannot be told apart and the owner has to keep signing in
     * by email.
     */
    private List<TransactWriteItem> revokeUnprovenIdentity(UserModel user, Optional<String> guidToKeepOpt) {
        String ssoGuid = user.getSsoGuid();
        if (Strings.isNullOrEmpty(ssoGuid)
                || guidToKeepOpt.filter(ssoGuid::equals).isPresent()
                || isIdentityKept(user)) {
            return ImmutableList.of();
        }
        return ImmutableList.of(new TransactWriteItem().withDelete(new Delete()
                .withTableName(identifierToUserIdSchema.tableName())
                .withKey(ItemUtils.toAttributeValueMap(identifierToUserIdSchema.primaryKey(Map.of(
                        "identifierHash", IdentifierType.GUID.isHashed() ? hashIdentifier(ssoGuid) : ssoGuid,
                        "type", IdentifierType.GUID.getType(),
                        "projectId", user.getProjectId()))))
                .withConditionExpression("attribute_not_exists(#partitionKey) OR #userId = :userId")
                .withExpressionAttributeNames(Map.of(
                        "#partitionKey", identifierToUserIdSchema.partitionKeyName(),
                        "#userId", "userId"))
                .withExpressionAttributeValues(Map.of(
                        ":userId", identifierToUserIdSchema.toAttrValue("userId", user.getUserId())))));
    }

    /**
     * Removing a teammate finds their user by account id. SSO cannot link to a moderator again unless the project vouches
     * for the email.
     */
    private boolean isIdentityKept(UserModel user) {
        if (IMPORTED_SSO_GUID_PATTERN.matcher(user.getSsoGuid()).matches()) {
            // Nobody signs in with these, but further content of the same author is matched by it
            return true;
        }
        return projectStore.getProject(user.getProjectId(), true)
                .filter(project -> project.isAdmin(user.getSsoGuid())
                        || (user.getIsMod() == Boolean.TRUE
                        && !user.getSsoGuid().startsWith(OAUTH_GUID_PREFIX)
                        && !Strings.isNullOrEmpty(project.getVersionedConfigAdmin().getConfig().getSsoSecretKey())))
                .isPresent();
    }

    @Extern
    @Override
    public UserSession createSession(UserModel user, long ttlInEpochSec, boolean isHostCookie) {
        UserSession userSession = new UserSession(
                genUserSessionId(isHostCookie),
                user.getProjectId(),
                user.getUserId(),
                ttlInEpochSec,
                user.getIsMod());
        sessionByIdSchema.table().putItem(new PutItemSpec()
                .withItem(sessionByIdSchema.toItem(userSession)));
        return userSession;
    }

    @Extern
    @Override
    public Optional<UserSession> getSession(String sessionId) {
        return Optional.ofNullable(sessionByIdSchema
                        .fromItem(sessionByIdSchema
                                .table().getItem(new GetItemSpec().withPrimaryKey(sessionByIdSchema
                                        .primaryKey(Map.of("sessionId", sessionId))))))
                .filter(userSession -> {
                    if (userSession.getTtlInEpochSec() < Instant.now().getEpochSecond()) {
                        log.debug("DynamoDB has an expired user session with expiry {}", userSession.getTtlInEpochSec());
                        return false;
                    }
                    return true;
                });
    }

    @Override
    public UserSession refreshSession(UserSession userSession, long ttlInEpochSec) {
        return sessionByIdSchema.fromItem(sessionByIdSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(sessionByIdSchema.primaryKey(userSession))
                        .withConditionExpression("attribute_exists(#partitionKey)")
                        .withUpdateExpression("SET #ttlInEpochSec = :ttlInEpochSec")
                        .withNameMap(new NameMap()
                                .with("#ttlInEpochSec", "ttlInEpochSec")
                                .with("#partitionKey", sessionByIdSchema.partitionKeyName()))
                        .withValueMap(new ValueMap().withLong(":ttlInEpochSec", ttlInEpochSec))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
    }

    @Override
    public void revokeSession(String sessionId) {
        sessionByIdSchema.table().deleteItem(new DeleteItemSpec()
                .withPrimaryKey(sessionByIdSchema.primaryKey(Map.of("sessionId", sessionId))));
    }

    @Override
    public void revokeSession(UserSession userSession) {
        sessionByIdSchema.table().deleteItem(new DeleteItemSpec()
                .withPrimaryKey(sessionByIdSchema.primaryKey(userSession)));
    }

    @Override
    public void revokeSessions(String projectId, String userId, Optional<String> sessionToLeaveOpt) {
        Iterables.partition(StreamSupport.stream(sessionByUserSchema.index().query(new QuerySpec()
                                        .withHashKey(sessionByUserSchema.partitionKey(Map.of(
                                                "userId", userId)))
                                        .withRangeKeyCondition(new RangeKeyCondition(sessionByUserSchema.rangeKeyName())
                                                .beginsWith(sessionByUserSchema.rangeValuePartial(Map.of()))))
                                .pages()
                                .spliterator(), false)
                        .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                        .map(sessionByUserSchema::fromItem)
                        .filter(session -> projectId.equals(session.getProjectId()))
                        .map(UserSession::getSessionId)
                        .filter(sessionId -> !sessionToLeaveOpt.isPresent() || !sessionToLeaveOpt.get().equals(sessionId))
                        .collect(ImmutableSet.toImmutableSet()), DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(sessionIdsBatch -> {
                    TableWriteItems tableWriteItems = new TableWriteItems(sessionByIdSchema.tableName());
                    sessionIdsBatch.stream()
                            .map(sessionId -> sessionByIdSchema.primaryKey(Map.of(
                                    "sessionId", sessionId)))
                            .forEach(tableWriteItems::addPrimaryKeyToDelete);
                    singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(tableWriteItems));
                });
    }

    /**
     * Update the isMod flag in all sessions for a user.
     * This is more user-friendly than revoking sessions when mod status changes.
     */
    private void updateSessionsModStatus(String projectId, String userId, Boolean isMod) {
        StreamSupport.stream(sessionByUserSchema.index().query(new QuerySpec()
                                .withHashKey(sessionByUserSchema.partitionKey(Map.of(
                                        "userId", userId)))
                                .withRangeKeyCondition(new RangeKeyCondition(sessionByUserSchema.rangeKeyName())
                                        .beginsWith(sessionByUserSchema.rangeValuePartial(Map.of()))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(sessionByUserSchema::fromItem)
                .filter(session -> projectId.equals(session.getProjectId()))
                .forEach(session -> {
                    UpdateItemSpec updateSpec = new UpdateItemSpec()
                            .withPrimaryKey(sessionByIdSchema.primaryKey(Map.of("sessionId", session.getSessionId())))
                            // The index may still list a session that was just revoked
                            .withConditionExpression("attribute_exists(#partitionKey)")
                            .withNameMap(new NameMap()
                                    .with("#partitionKey", sessionByIdSchema.partitionKeyName())
                                    .with("#isMod", "isMod"));
                    if (isMod == Boolean.TRUE) {
                        updateSpec.withUpdateExpression("SET #isMod = :isMod")
                                .withValueMap(new ValueMap().withBoolean(":isMod", true));
                    } else {
                        updateSpec.withUpdateExpression("REMOVE #isMod");
                    }
                    try {
                        sessionByIdSchema.table().updateItem(updateSpec);
                    } catch (ConditionalCheckFailedException ex) {
                        log.trace("Session already revoked, projectId {} userId {}", projectId, userId);
                    }
                });
    }

    @Extern
    @Override
    public ListenableFuture<Void> deleteAllForProject(String projectId) {
        // Delete users
        Iterables.partition(StreamSupport.stream(userByProjectIdSchema.index().query(new QuerySpec()
                                        .withHashKey(userByProjectIdSchema.partitionKey(Map.of(
                                                "projectId", projectId)))
                                        .withRangeKeyCondition(new RangeKeyCondition(userByProjectIdSchema.rangeKeyName())
                                                .beginsWith(userByProjectIdSchema.rangeValuePartial(Map.of()))))
                                .pages()
                                .spliterator(), false)
                        .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                        .map(userByProjectIdSchema::fromItem)
                        .filter(user -> projectId.equals(user.getProjectId()))
                        .map(UserModel::getUserId)
                        .collect(ImmutableSet.toImmutableSet()), DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(userIdsBatch -> {
                    TableWriteItems tableWriteItems = new TableWriteItems(userSchema.tableName());
                    userIdsBatch.stream()
                            .map(userId -> userSchema.primaryKey(Map.of(
                                    "userId", userId,
                                    "projectId", projectId)))
                            .forEach(tableWriteItems::addPrimaryKeyToDelete);
                    singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(tableWriteItems));
                });

        // Delete user identifiers
        Iterables.partition(StreamSupport.stream(identifierByProjectIdSchema.index().query(new QuerySpec()
                                        .withHashKey(identifierByProjectIdSchema.partitionKey(Map.of(
                                                "projectId", projectId)))
                                        .withRangeKeyCondition(new RangeKeyCondition(identifierByProjectIdSchema.rangeKeyName())
                                                .beginsWith(identifierByProjectIdSchema.rangeValuePartial(Map.of()))))
                                .pages()
                                .spliterator(), false)
                        .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                        .map(identifierByProjectIdSchema::fromItem)
                        .filter(identifier -> projectId.equals(identifier.getProjectId()))
                        .collect(ImmutableSet.toImmutableSet()), DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(identifiersBatch -> {
                    TableWriteItems tableWriteItems = new TableWriteItems(identifierToUserIdSchema.tableName());
                    identifiersBatch.stream()
                            .map(identifier -> identifierToUserIdSchema.primaryKey(Map.of(
                                    "identifierHash", identifier.getIdentifierHash(),
                                    "type", identifier.getType(),
                                    "projectId", projectId)))
                            .forEach(tableWriteItems::addPrimaryKeyToDelete);
                    singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(tableWriteItems));
                });

        // Delete user counter
        Iterables.partition(StreamSupport.stream(userCounterSchema.table().query(new QuerySpec()
                                        .withHashKey(userCounterSchema.partitionKey(Map.of(
                                                "projectId", projectId)))
                                        .withRangeKeyCondition(new RangeKeyCondition(userCounterSchema.rangeKeyName())
                                                .beginsWith(userCounterSchema.rangeValuePartial(Map.of()))))
                                .pages()
                                .spliterator(), false)
                        .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                        .map(userCounterSchema::fromItem)
                        .map(userCounterSchema::primaryKey)
                        .collect(ImmutableSet.toImmutableSet()), DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(userCounterShardPrimaryKeys -> {
                    TableWriteItems tableWriteItems = new TableWriteItems(userSchema.tableName());
                    userCounterShardPrimaryKeys.forEach(tableWriteItems::addPrimaryKeyToDelete);
                    singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(tableWriteItems));
                });

        // Delete user index
        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            elastic.get().indices().deleteAsync(new DeleteIndexRequest(elasticUtil.getIndexName(USER_INDEX, projectId)),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.fromFuture(indexingFuture)
                            : ActionListeners.logFailure());
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().deleteFrom(JooqUser.USER)
                    .where(JooqUser.USER.PROJECTID.eq(projectId))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        // Note: not deleting sessions, they will expire themselves eventually

        return indexingFuture;
    }

    private void indexUser(String projectId, String userId) {
        indexUser(SettableFuture.create(), projectId, userId);
    }

    private void indexUser(SettableFuture<Void> indexingFuture, String projectId, String userId) {
        Optional<UserModel> userOpt = getUser(projectId, userId);
        if (!userOpt.isPresent()) {
            SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
            if (searchEngine.isWriteElastic()) {
                elastic.get().deleteAsync(new DeleteRequest(elasticUtil.getIndexName(USER_INDEX, projectId), userId),
                        RequestOptions.DEFAULT,
                        searchEngine.isReadElastic()
                                ? ActionListeners.fromFuture(indexingFuture)
                                : ActionListeners.logFailure());
            }
            if (searchEngine.isWriteMysql()) {
                CompletionStage<Integer> completionStage = mysql.get().deleteFrom(JooqUser.USER)
                        .where(JooqUser.USER.PROJECTID.eq(projectId)
                                .and(JooqUser.USER.USERID.eq(userId)))
                        .executeAsync();
                if (searchEngine.isReadMysql()) {
                    CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
                } else {
                    CompletionStageUtil.logFailure(completionStage);
                }
            }
        } else {
            indexUser(indexingFuture, userOpt.get());
        }
    }

    private void indexUser(UserModel user) {
        indexUser(SettableFuture.create(), user);
    }

    private void indexUser(SettableFuture<Void> indexingFuture, UserModel user) {
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(user.getProjectId());
        if (searchEngine.isWriteElastic()) {
            elastic.get().indexAsync(userToEsIndexRequest(user),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic()
                            ? ActionListeners.fromFuture(indexingFuture)
                            : ActionListeners.logFailure());
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = userToMysqlQuery(user).executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }
    }

    private Query userToMysqlQuery(UserModel user) {
        JooqUserRecord record = JooqUser.USER.newRecord().values(
                user.getProjectId(),
                user.getUserId(),
                user.getName(),
                limitIndexedEmail(user.getEmail()),
                user.getCreated(),
                user.getBalance(),
                user.getIsMod());
        return mysql.get().insertInto(JooqUser.USER, JooqUser.USER.fields())
                .values(record)
                .onDuplicateKeyUpdate()
                .set(record);
    }

    /** Emails given by a login provider can be of any length, one that does not fit would keep the user out of the index */
    private static String limitIndexedEmail(@Nullable String email) {
        return email == null || email.length() <= INDEXED_EMAIL_MAX_LENGTH ? email : email.substring(0, INDEXED_EMAIL_MAX_LENGTH);
    }

    private IndexRequest userToEsIndexRequest(UserModel user) {
        return new IndexRequest(elasticUtil.getIndexName(USER_INDEX, user.getProjectId()))
                .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL)
                .id(user.getUserId())
                .source(gson.toJson(ImmutableMap.of(
                        "name", orNull(user.getName()),
                        "email", orNull(user.getEmail()),
                        "created", orNull(user.getCreated().getEpochSecond()),
                        "balance", orNull(user.getBalance()),
                        "isMod", user.getIsMod() == Boolean.TRUE
                )), XContentType.JSON);
    }

    private String hashIdentifier(String identifier) {
        return hashFunction.hashString(identifier, Charsets.UTF_8).toString();
    }

    private static String digestIdentifier(String identifier) {
        return Hashing.sha256().hashString(identifier, Charsets.UTF_8).toString();
    }

    private String toIdentifierHash(IdentifierType type, String identifier) {
        if (type == IdentifierType.EMAIL) {
            // Another spelling is the same mailbox
            return Ascii.toLowerCase(identifier);
        }
        return type.isHashed() ? hashIdentifier(identifier) : identifier;
    }

    private Map<String, AttributeValue> toEmailIdentifierKey(String projectId, String identifierHash) {
        return ItemUtils.toAttributeValueMap(identifierToUserIdSchema.primaryKey(Map.of(
                "projectId", projectId,
                "type", IdentifierType.EMAIL.getType(),
                "identifierHash", identifierHash)));
    }

    /** Identifiers of the user's email, one stored in a spelling other than lower case may be of another user */
    private ImmutableList<String> getOwnEmailIdentifierHashes(UserModel user) {
        if (Strings.isNullOrEmpty(user.getEmail())) {
            return ImmutableList.of();
        }
        return Stream.of(user.getEmail(), toIdentifierHash(IdentifierType.EMAIL, user.getEmail()))
                .distinct()
                .filter(identifierHash -> Optional.ofNullable(identifierToUserIdSchema.fromItem(identifierToUserIdSchema.table().getItem(new GetItemSpec()
                                .withPrimaryKey(identifierToUserIdSchema.primaryKey(Map.of(
                                        "projectId", user.getProjectId(),
                                        "type", IdentifierType.EMAIL.getType(),
                                        "identifierHash", identifierHash)))
                                .withConsistentRead(true))))
                        .filter(identifierUser -> user.getUserId().equals(identifierUser.getUserId()))
                        .isPresent())
                .collect(ImmutableList.toImmutableList());
    }

    /** Fails with a failed condition if someone else has the new email */
    private ImmutableList<TransactWriteItem> updateEmailIdentifier(UserModel user, @Nullable String newEmail) {
        ImmutableList.Builder<TransactWriteItem> transactionsBuilder = ImmutableList.builder();
        Map<String, String> nameMap = Map.of(
                "#partitionKey", identifierToUserIdSchema.partitionKeyName(),
                "#userId", "userId");
        Map<String, AttributeValue> valMap = Map.of(
                ":userId", identifierToUserIdSchema.toAttrValue("userId", user.getUserId()));
        String newIdentifierHash = Strings.isNullOrEmpty(newEmail) ? null : toIdentifierHash(IdentifierType.EMAIL, newEmail);
        if (newIdentifierHash != null) {
            transactionsBuilder.add(new TransactWriteItem().withPut(new Put()
                    .withTableName(identifierToUserIdSchema.tableName())
                    .withItem(identifierToUserIdSchema.toAttrMap(toIdentifierUser(
                            IdentifierType.EMAIL, newEmail, user.getProjectId(), user.getUserId())))
                    .withConditionExpression("attribute_not_exists(#partitionKey) OR #userId = :userId")
                    .withExpressionAttributeNames(nameMap)
                    .withExpressionAttributeValues(valMap)));
            if (!newIdentifierHash.equals(newEmail) && !newEmail.equals(user.getEmail())) {
                transactionsBuilder.add(exactEmailIsFree(user.getProjectId(), user.getUserId(), newEmail));
            }
        }
        getOwnEmailIdentifierHashes(user).stream()
                .filter(identifierHash -> !identifierHash.equals(newIdentifierHash))
                .map(identifierHash -> new TransactWriteItem().withDelete(new Delete()
                        .withTableName(identifierToUserIdSchema.tableName())
                        .withKey(toEmailIdentifierKey(user.getProjectId(), identifierHash))
                        .withConditionExpression("attribute_exists(#partitionKey) AND #userId = :userId")
                        .withExpressionAttributeNames(nameMap)
                        .withExpressionAttributeValues(valMap)))
                .forEach(transactionsBuilder::add);
        return transactionsBuilder.build();
    }

    private TransactWriteItem exactEmailIsFree(String projectId, String userId, String email) {
        return new TransactWriteItem().withConditionCheck(new ConditionCheck()
                .withTableName(identifierToUserIdSchema.tableName())
                .withKey(toEmailIdentifierKey(projectId, email))
                .withConditionExpression("attribute_not_exists(#partitionKey) OR #userId = :userId")
                .withExpressionAttributeNames(Map.of(
                        "#partitionKey", identifierToUserIdSchema.partitionKeyName(),
                        "#userId", "userId"))
                .withExpressionAttributeValues(Map.of(
                        ":userId", identifierToUserIdSchema.toAttrValue("userId", userId))));
    }

    private IdentifierUser toIdentifierUser(IdentifierType type, String identifier, String projectId, String userId) {
        return new IdentifierUser(
                type.getType(),
                toIdentifierHash(type, identifier),
                projectId,
                userId,
                type == IdentifierType.GUID ? digestIdentifier(identifier) : null,
                null);
    }

    private ImmutableMap<IdentifierType, String> getUserIdentifiers(UserModel user) {
        ImmutableMap.Builder<IdentifierType, String> identifiersBuilder = ImmutableMap.builder();
        if (!Strings.isNullOrEmpty(user.getEmail())) {
            identifiersBuilder.put(IdentifierType.EMAIL, user.getEmail());
        }
        if (!Strings.isNullOrEmpty(user.getBrowserPushToken())) {
            identifiersBuilder.put(IdentifierType.BROWSER_PUSH, user.getBrowserPushToken());
        }
        if (!Strings.isNullOrEmpty(user.getAndroidPushToken())) {
            identifiersBuilder.put(IdentifierType.ANDROID_PUSH, user.getAndroidPushToken());
        }
        if (!Strings.isNullOrEmpty(user.getIosPushToken())) {
            identifiersBuilder.put(IdentifierType.IOS_PUSH, user.getIosPushToken());
        }
        if (!Strings.isNullOrEmpty(user.getSsoGuid())) {
            identifiersBuilder.put(IdentifierType.GUID, user.getSsoGuid());
        }
        return identifiersBuilder.build();
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(UserStore.class).to(DynamoElasticUserStore.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                install(ConfigSystem.configModule(ConfigSearch.class, Names.named("user")));
                install(OutboundUrlGuard.module());
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(DynamoElasticUserStore.class).asEagerSingleton();
            }
        };
    }
}
