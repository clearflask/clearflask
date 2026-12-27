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
import com.google.common.base.Strings;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.gson.Gson;
import com.google.inject.*;
import com.google.inject.Module;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.name.Named;
import com.google.inject.name.Names;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.AccountSearchSuperAdmin;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.billing.RequiresUpgradeException;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.SearchEngine;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.elastic.ActionListeners;
import com.smotana.clearflask.store.elastic.ElasticUtil;
import com.smotana.clearflask.store.mysql.CompletionStageUtil;
import com.smotana.clearflask.store.mysql.DefaultMysqlProvider;
import com.smotana.clearflask.store.mysql.MoreSQLDataType;
import com.smotana.clearflask.store.mysql.MysqlUtil;
import com.smotana.clearflask.store.mysql.model.tables.JooqAccount;
import com.smotana.clearflask.store.mysql.model.tables.records.JooqAccountRecord;
import com.smotana.clearflask.util.Extern;
import com.smotana.clearflask.util.AdminEmailIdentity;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.*;
import lombok.extern.slf4j.Slf4j;
import org.elasticsearch.ElasticsearchStatusException;
import org.elasticsearch.action.admin.indices.delete.DeleteIndexRequest;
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
import org.elasticsearch.index.query.MultiMatchQueryBuilder;
import org.elasticsearch.index.query.QueryBuilder;
import org.elasticsearch.index.query.QueryBuilders;
import org.elasticsearch.index.query.ZeroTermsQueryOption;
import org.elasticsearch.search.SearchHit;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.jooq.DSLContext;
import org.jooq.Query;
import org.jooq.impl.SQLDataType;

import javax.ws.rs.core.Response;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider.DYNAMO_READ_BATCH_MAX_SIZE;
import static com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider.DYNAMO_WRITE_BATCH_MAX_SIZE;
import static com.smotana.clearflask.store.mysql.DefaultMysqlProvider.ID_MAX_LENGTH;
import static com.smotana.clearflask.util.ExplicitNull.orNull;


@Slf4j
@Singleton
public class DynamoElasticAccountStore extends ManagedService implements AccountStore {

    private static final String ACCOUNT_INDEX = "account";
    private static final String SESSION_GENERATION_INITIAL = "initial";

    public interface Config {
        /**
         * Intended for tests. Force immediate index refresh after write request.
         */
        @DefaultValue("false")
        boolean elasticForceRefresh();

        @DefaultValue("true")
        boolean enableConfigCacheRead();

        @DefaultValue("PT1M")
        Duration configCacheExpireAfterWrite();
    }

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    @Named("account")
    private ElasticUtil.ConfigSearch configSearch;
    @Inject
    private AmazonDynamoDB dynamo;
    @Inject
    private DynamoDB dynamoDoc;
    @Inject
    private SingleTable singleTable;
    @Inject
    private Gson gson;
    @Inject
    private ElasticUtil elasticUtil;
    @Inject
    private Provider<RestHighLevelClient> elastic;
    @Inject
    private Provider<DSLContext> mysql;
    @Inject
    private MysqlUtil mysqlUtil;
    @Inject
    private UserStore userStore;
    @Inject
    private IdeaStore ideaStore;
    @Inject
    private ProjectStore projectStore;

    private TableSchema<Account> accountSchema;
    private IndexSchema<Account> accountByApiKeySchema;
    private IndexSchema<Account> accountByOauthGuidSchema;
    private IndexSchema<Account> accountByStripeCustomerIdSchema;
    private TableSchema<AccountEmail> accountIdByEmailSchema;
    private IndexSchema<AccountEmail> accountIdShardedSchema;
    private TableSchema<AccountSession> sessionBySessionIdSchema;
    private IndexSchema<AccountSession> sessionByAccountIdSchema;
    private Cache<String, Optional<Account>> accountCache;

    @Override
    protected ImmutableSet<Class> serviceDependencies() {
        return ImmutableSet.of(DefaultMysqlProvider.class);
    }

    @Override
    protected void serviceStart() throws Exception {
        accountCache = CacheBuilder.newBuilder()
                .expireAfterWrite(config.configCacheExpireAfterWrite())
                .maximumSize(10_000)
                .build();

        accountSchema = singleTable.parseTableSchema(Account.class);
        accountByApiKeySchema = singleTable.parseGlobalSecondaryIndexSchema(1, Account.class);
        accountByOauthGuidSchema = singleTable.parseGlobalSecondaryIndexSchema(2, Account.class);
        accountByStripeCustomerIdSchema = singleTable.parseGlobalSecondaryIndexSchema(3, Account.class);
        accountIdByEmailSchema = singleTable.parseTableSchema(AccountEmail.class);
        accountIdShardedSchema = singleTable.parseGlobalSecondaryIndexSchema(2, AccountEmail.class);
        sessionBySessionIdSchema = singleTable.parseTableSchema(AccountSession.class);
        sessionByAccountIdSchema = singleTable.parseGlobalSecondaryIndexSchema(1, AccountSession.class);

        if (configApp.createIndexesOnStartup()) {
            SearchEngine searchEngine = configApp.defaultSearchEngine();
            if (searchEngine.isWriteElastic()) {
                createIndexElasticSearch().get();
            }
            if (searchEngine.isWriteMysql()) {
                createIndexMysql();
            }
        }
    }

    @Extern
    public ListenableFuture<Void> createIndexElasticSearch() throws IOException {
        boolean exists = elastic.get().indices().exists(new GetIndexRequest(ACCOUNT_INDEX), RequestOptions.DEFAULT);
        if (!exists) {
            log.info("Creating ElasticSearch index {}", ACCOUNT_INDEX);
            try {
                SettableFuture<Void> indexingFuture = SettableFuture.create();
                elastic.get().indices().createAsync(new CreateIndexRequest(ACCOUNT_INDEX).mapping(gson.toJson(ImmutableMap.of(
                                "dynamic", "false",
                                "properties", ImmutableMap.builder()
                                        .put("name", ImmutableMap.of(
                                                "type", "text",
                                                "index_prefixes", ImmutableMap.of()))
                                        .put("email", ImmutableMap.of(
                                                "type", "text",
                                                "index_prefixes", ImmutableMap.of()))
                                        .put("status", ImmutableMap.of(
                                                "type", "keyword"))
                                        .put("planid", ImmutableMap.of(
                                                "type", "keyword"))
                                        .put("created", ImmutableMap.of(
                                                "type", "date",
                                                "format", "epoch_second"))
                                        .put("projectIds", ImmutableMap.of(
                                                "type", "keyword"))
                                        .build())), XContentType.JSON),
                        RequestOptions.DEFAULT,
                        ActionListeners.fromFuture(indexingFuture, elasticUtil::isIndexAlreadyExistsException));
                return indexingFuture;
            } catch (ElasticsearchStatusException ex) {
                if (!"resource_already_exists_exception".equals(ex.getResourceType())) {
                    throw ex;
                }
            }
        }
        return Futures.immediateFuture(null);
    }

    @Extern
    public void createIndexMysql() throws IOException {
        log.info("Creating Mysql table {}", ACCOUNT_INDEX);
        mysql.get().createTableIfNotExists(ACCOUNT_INDEX)
                .column("accountId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("name", SQLDataType.VARCHAR(Math.max(255, (int) Sanitizer.NAME_MAX_LENGTH)).notNull())
                .column("email", SQLDataType.VARCHAR(255).notNull())
                .column("status", SQLDataType.VARCHAR(255).notNull())
                .column("planid", SQLDataType.VARCHAR(255).notNull())
                .column("created", MoreSQLDataType.DATETIME(6).notNull())
                .primaryKey("accountId")
                .execute();
    }

    @Override
    public AccountAndIndexingFuture createAccount(Account account) {
        try {
            dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(
                    new TransactWriteItem().withPut(new Put()
                            .withTableName(accountIdByEmailSchema.tableName())
                            .withItem(accountIdByEmailSchema.toAttrMap(new AccountEmail(
                                    AdminEmailIdentity.canonical(account.getEmail()), account.getAccountId())))
                            .withConditionExpression("attribute_not_exists(#pk)")
                            .withExpressionAttributeNames(Map.of("#pk", accountIdByEmailSchema.partitionKeyName()))),
                    new TransactWriteItem().withPut(new Put()
                            .withTableName(accountSchema.tableName())
                            .withItem(accountSchema.toAttrMap(account))
                            .withConditionExpression("attribute_not_exists(#pk)")
                            .withExpressionAttributeNames(Map.of("#pk", accountSchema.partitionKeyName())))));
        } catch (TransactionCanceledException ex) {
            if (ex.getCancellationReasons() != null && ex.getCancellationReasons().stream()
                    .anyMatch(reason -> "ConditionalCheckFailed".equals(reason.getCode()))) {
                throw new ApiException(Response.Status.CONFLICT, "Email already in use, please sign in or reset your password.", ex);
            }
            throw ex;
        }

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        indexAccount(indexingFuture, account);

        return new AccountAndIndexingFuture(account, indexingFuture);
    }

    @Extern
    @Override
    public Optional<Account> getAccount(String accountId, boolean useCache) {
        if (config.enableConfigCacheRead() && useCache) {
            final Optional<Account> accountCachedOpt = accountCache.getIfPresent(accountId);
            //noinspection OptionalAssignedToNull
            if (accountCachedOpt != null) {
                return accountCachedOpt;
            }
        }
        Optional<Account> accountOpt = Optional.ofNullable(accountSchema
                .fromItem(accountSchema
                        .table().getItem(new GetItemSpec()
                                .withPrimaryKey(accountSchema
                                        .primaryKey(Map.of(
                                                "accountId", accountId)))
                                .withConsistentRead(!useCache))));
        accountCache.put(accountId, accountOpt);
        return accountOpt;
    }

    @Override
    public ImmutableMap<String, Account> getAccounts(Collection<String> accountIds, boolean useCache) {
        if (accountIds.isEmpty()) {
            return ImmutableMap.of();
        }
        ImmutableMap.Builder<String, Account> resultBuilder = ImmutableMap.builder();
        singleTable.retryUnprocessed(dynamoDoc.batchGetItem(new TableKeysAndAttributes(accountSchema.tableName())
                        .withPrimaryKeys(accountIds.stream()
                                // An account may be listed under more than one spelling of its email
                                .distinct()
                                .filter(accountId -> {
                                    if (!useCache) {
                                        return true;
                                    }
                                    Optional<Optional<Account>> accountOptOpt = Optional.ofNullable(accountCache.getIfPresent(accountId));
                                    if (accountOptOpt.isEmpty()) {
                                        return true;
                                    }
                                    if (accountOptOpt.get().isPresent()) {
                                        resultBuilder.put(accountId, accountOptOpt.get().get());
                                    }
                                    return false;
                                })
                                .map(accountId -> accountSchema
                                        .primaryKey(Map.of(
                                                "accountId", accountId)))
                                .toArray(PrimaryKey[]::new))))
                .map(i -> accountSchema.fromItem(i))
                .forEach(account -> {
                    if (useCache) {
                        accountCache.put(account.getAccountId(), Optional.of(account));
                    }
                    resultBuilder.put(account.getAccountId(), account);
                });
        return resultBuilder.build();
    }

    @Override
    public Optional<Account> getAccountByApiKey(String apiKey) {
        ImmutableList<Account> accountsByApiKey = StreamSupport.stream(accountByApiKeySchema.index().query(new QuerySpec()
                                .withHashKey(accountByApiKeySchema.partitionKey(Map.of(
                                        "apiKey", apiKey)))
                                .withRangeKeyCondition(new RangeKeyCondition(accountByApiKeySchema.rangeKeyName())
                                        .beginsWith(accountByApiKeySchema.rangeValuePartial(Map.of()))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(accountByApiKeySchema::fromItem)
                .collect(ImmutableList.toImmutableList());
        accountsByApiKey.forEach(account -> accountCache.put(account.getAccountId(), Optional.of(account)));
        if (accountsByApiKey.size() > 1) {
            if (LogUtil.rateLimitAllowLog("accountStore-multiple-accounts-same-apikey")) {
                log.error("Multiple accounts found for same apiKey, account emails {}",
                        accountsByApiKey.stream().map(Account::getEmail).collect(Collectors.toList()));
            }
            throw new ApiException(Response.Status.UNAUTHORIZED, "Your API key is misconfigured");
        } else if (accountsByApiKey.size() == 1) {
            return Optional.of(accountsByApiKey.get(0));
        } else {
            return Optional.empty();
        }
    }

    @Override
    public Optional<Account> getAccountByStripeCustomerId(String stripeCustomerId) {
        ImmutableList<Account> accounts = StreamSupport.stream(accountByStripeCustomerIdSchema.index().query(new QuerySpec()
                                .withHashKey(accountByStripeCustomerIdSchema.partitionKey(Map.of(
                                        "stripeCustomerId", stripeCustomerId)))
                                .withRangeKeyCondition(new RangeKeyCondition(accountByStripeCustomerIdSchema.rangeKeyName())
                                        .beginsWith(accountByStripeCustomerIdSchema.rangeValuePartial(Map.of()))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(accountByStripeCustomerIdSchema::fromItem)
                .collect(ImmutableList.toImmutableList());
        accounts.forEach(account -> accountCache.put(account.getAccountId(), Optional.of(account)));
        if (accounts.size() > 1) {
            if (LogUtil.rateLimitAllowLog("accountStore-multiple-accounts-same-stripeCustomerId")) {
                log.error("Multiple accounts found for same stripeCustomerId, account emails {}",
                        accounts.stream().map(Account::getEmail).collect(Collectors.toList()));
            }
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Multiple accounts share a Stripe customer id");
        } else if (accounts.size() == 1) {
            return Optional.of(accounts.get(0));
        } else {
            return Optional.empty();
        }
    }

    @Override
    public Optional<Account> getAccountByOauthGuid(String oauthGuid) {
        ImmutableList<Account> accounts = StreamSupport.stream(accountByOauthGuidSchema.index().query(new QuerySpec()
                                .withHashKey(accountByOauthGuidSchema.partitionKey(Map.of(
                                        "oauthGuid", oauthGuid)))
                                .withRangeKeyCondition(new RangeKeyCondition(accountByOauthGuidSchema.rangeKeyName())
                                        .beginsWith(accountByOauthGuidSchema.rangeValuePartial(Map.of()))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(accountByOauthGuidSchema::fromItem)
                .collect(ImmutableList.toImmutableList());
        accounts.forEach(account -> accountCache.put(account.getAccountId(), Optional.of(account)));
        if (accounts.size() > 1) {
            if (LogUtil.rateLimitAllowLog("accountStore-multiple-accounts-same-apikey")) {
                log.error("Multiple accounts found for same oauthKey, account emails {}",
                        accounts.stream().map(Account::getEmail).collect(Collectors.toList()));
            }
            throw new ApiException(Response.Status.UNAUTHORIZED, "There is an issue with signing in to your account, please contact support");
        } else if (accounts.size() == 1) {
            return Optional.of(accounts.get(0));
        } else {
            return Optional.empty();
        }
    }

    @Extern
    @Override
    public Optional<Account> getAccountByEmail(String email) {
        // Preserve exact legacy identities; all new registrations use a canonical unique key.
        AccountEmail index = accountIdByEmailSchema.fromItem(accountIdByEmailSchema.table().getItem(new GetItemSpec()
                .withPrimaryKey(accountIdByEmailSchema.primaryKey(Map.of("email", email)))
                .withConsistentRead(true)));
        if (index == null && !email.equals(AdminEmailIdentity.canonical(email))) {
            index = accountIdByEmailSchema.fromItem(accountIdByEmailSchema.table().getItem(new GetItemSpec()
                    .withPrimaryKey(accountIdByEmailSchema.primaryKey(Map.of("email", AdminEmailIdentity.canonical(email))))
                    .withConsistentRead(true)));
        }
        return Optional.ofNullable(index).flatMap(entry -> getAccount(entry.getAccountId(), false));
    }

    @Extern
    @Override
    public void repopulateIndex(boolean deleteExistingIndex, boolean repopulateElasticSearch, boolean repopulateMysql) throws Exception {
        log.info("Repopulating index for accounts deleteExistingIndex {} repopulateElasticSearch {} repopulateMysql {}",
                deleteExistingIndex, repopulateElasticSearch, repopulateMysql);
        if (repopulateElasticSearch) {
            boolean indexAlreadyExists = elastic.get().indices().exists(new GetIndexRequest(ACCOUNT_INDEX), RequestOptions.DEFAULT);
            if (indexAlreadyExists && deleteExistingIndex) {
                elastic.get().indices().delete(
                        new DeleteIndexRequest(ACCOUNT_INDEX),
                        RequestOptions.DEFAULT);
            }
            if (!indexAlreadyExists || deleteExistingIndex) {
                createIndexElasticSearch().get();
            }
        }
        if (repopulateMysql && deleteExistingIndex) {
            mysql.get().deleteFrom(JooqAccount.ACCOUNT).execute();
        }

        listAllAccounts(account -> {
            if (repopulateElasticSearch) {
                try {
                    elastic.get().index(accountToEsIndexRequest(account), RequestOptions.DEFAULT);
                } catch (IOException ex) {
                    if (LogUtil.rateLimitAllowLog("dynamoelsaticaccountstore-reindex-failure")) {
                        log.warn("Failed to re-index account {}", account.getAccountId(), ex);
                    }
                }
            }
            if (repopulateMysql) {
                accountToMysqlQuery(account).execute();
            }
        });
    }

    @Override
    public boolean isEmailAvailable(String email) {
        return getAccountByEmail(email).isEmpty();
    }

    @Override
    public void listAllAccounts(Consumer<Account> consumer) {
        Optional<String> cursorOpt = Optional.empty();
        do {
            ShardPageResult<AccountEmail> result = singleTable.fetchShardNextPage(
                    accountIdShardedSchema,
                    cursorOpt,
                    DYNAMO_READ_BATCH_MAX_SIZE);
            cursorOpt = result.getCursorOpt();

            getAccounts(result.getItems().stream()
                    .map(AccountEmail::getAccountId)
                    .collect(Collectors.toList()), false)
                    .values()
                    .forEach(consumer);
        } while (cursorOpt.isPresent());
    }

    @Override
    public SearchAccountsResponse listAccounts(Optional<String> cursorOpt, int pageSize, boolean useCache) {
        ShardPageResult<AccountEmail> shardPageResult = singleTable.fetchShardNextPage(
                accountIdShardedSchema,
                cursorOpt,
                pageSize);
        return new SearchAccountsResponse(
                getAccounts(shardPageResult.getItems().stream()
                        .map(AccountEmail::getAccountId)
                        .collect(Collectors.toList()), useCache).values().asList(),
                shardPageResult.getCursorOpt());
    }

    @Override
    public SearchAccountsResponse searchAccounts(AccountSearchSuperAdmin accountSearchSuperAdmin, boolean useAccurateCursor, Optional<String> cursorOpt, Optional<Integer> pageSizeOpt) {

        final Optional<String> searchTextOpt = Optional.ofNullable(Strings.emptyToNull(accountSearchSuperAdmin.getSearchText()));

        final Stream<String> accountIdsStream;
        final Optional<String> cursorOptNext;
        if (configApp.defaultSearchEngine().isReadElastic()) {
            if (accountSearchSuperAdmin.getFilterPlanid() != null && !accountSearchSuperAdmin.getFilterPlanid().isEmpty()) {
                log.error("searchAccounts filtering by planid is not supported in elastic search");
            }
            if (accountSearchSuperAdmin.getFilterStatus() != null && !accountSearchSuperAdmin.getFilterStatus().isEmpty()) {
                log.error("searchAccounts filtering by status is not supported in elastic search");
            }
            if (accountSearchSuperAdmin.getFilterCreatedStart() != null) {
                log.error("searchAccounts filtering by created start is not supported in elastic search");
            }
            if (accountSearchSuperAdmin.getFilterCreatedEnd() != null) {
                log.error("searchAccounts filtering by created end is not supported in elastic search");
            }
            QueryBuilder queryBuilder;
            if (searchTextOpt.isPresent()) {
                // Prefix match so partially typed names and emails find their account; fuzzy match for typos
                queryBuilder = QueryBuilders.boolQuery()
                        .should(QueryBuilders.multiMatchQuery(searchTextOpt.get(),
                                        "email", "name")
                                .field("email", 2f)
                                .type(MultiMatchQueryBuilder.Type.PHRASE_PREFIX)
                                .boost(2f))
                        .should(QueryBuilders.multiMatchQuery(searchTextOpt.get(),
                                        "email", "name")
                                .field("email", 2f)
                                .fuzziness("AUTO")
                                .zeroTermsQuery(ZeroTermsQueryOption.ALL))
                        .minimumShouldMatch(1);
            } else {
                queryBuilder = QueryBuilders.matchAllQuery();
            }
            log.trace("Account search query: {}", queryBuilder);
            ElasticUtil.SearchResponseWithCursor searchResponseWithCursor = elasticUtil.searchWithCursor(
                    new SearchRequest(ACCOUNT_INDEX)
                            .source(new SearchSourceBuilder()
                                    .fetchSource(false)
                                    .query(queryBuilder)),
                    cursorOpt, ImmutableList.of(), Optional.empty(), useAccurateCursor, pageSizeOpt, configSearch, ImmutableSet.of());

            SearchHit[] hits = searchResponseWithCursor.getSearchResponse().getHits().getHits();
            if (hits.length == 0) {
                return new SearchAccountsResponse(ImmutableList.of(), Optional.empty());
            }
            accountIdsStream = Arrays.stream(hits).map(SearchHit::getId);
            cursorOptNext = searchResponseWithCursor.getCursorOpt();
        } else {
            int offset = mysqlUtil.offset(cursorOpt);
            int pageSize = mysqlUtil.pageSizeMax(configSearch, pageSizeOpt);
            List<String> accountIds = mysql.get().select(JooqAccount.ACCOUNT.ACCOUNTID)
                    .from(JooqAccount.ACCOUNT)
                    .where(mysqlUtil.and(
                            searchTextOpt.map(searchText ->
                                    JooqAccount.ACCOUNT.EMAIL.likeIgnoreCase("%" + searchTextOpt.get() + "%")
                                            .or(JooqAccount.ACCOUNT.NAME.likeIgnoreCase("%" + searchTextOpt.get() + "%"))
                                            .or(JooqAccount.ACCOUNT.PLANID.likeIgnoreCase("%" + searchTextOpt.get() + "%"))),
                            Optional.ofNullable(accountSearchSuperAdmin.getFilterCreatedStart())
                                    .map(JooqAccount.ACCOUNT.CREATED::greaterOrEqual),
                            Optional.ofNullable(accountSearchSuperAdmin.getFilterCreatedEnd())
                                    .map(JooqAccount.ACCOUNT.CREATED::lessOrEqual),
                            Optional.ofNullable(accountSearchSuperAdmin.getFilterPlanid())
                                    .filter(Predicate.not(List::isEmpty))
                                    .map(Boolean.TRUE.equals(accountSearchSuperAdmin.getInvertPlanid())
                                            ? JooqAccount.ACCOUNT.PLANID::notIn
                                            : JooqAccount.ACCOUNT.PLANID::in),
                            Optional.ofNullable(accountSearchSuperAdmin.getFilterStatus())
                                    .filter(Predicate.not(List::isEmpty))
                                    .map(Boolean.TRUE.equals(accountSearchSuperAdmin.getInvertStatus())
                                            ? JooqAccount.ACCOUNT.STATUS::notIn
                                            : JooqAccount.ACCOUNT.STATUS::in)))
                    .offset(offset)
                    .limit(pageSize)
                    .fetch(JooqAccount.ACCOUNT.ACCOUNTID);
            if (accountIds.isEmpty()) {
                return new SearchAccountsResponse(ImmutableList.of(), Optional.empty());
            }
            accountIdsStream = accountIds.stream();
            cursorOptNext = mysqlUtil.nextCursor(configSearch, cursorOpt, pageSizeOpt, accountIds.size());
        }

        ImmutableList<String> rankedAccountIds = accountIdsStream.collect(ImmutableList.toImmutableList());
        // Batch get returns items in arbitrary order, restore the search ranking
        ImmutableMap<String, Account> accountsById = singleTable.retryUnprocessed(dynamoDoc.batchGetItem(new TableKeysAndAttributes(accountSchema.tableName())
                        .withPrimaryKeys(rankedAccountIds.stream()
                                .map(accountId -> accountSchema.primaryKey(ImmutableMap.of(
                                        "accountId", accountId)))
                                .toArray(PrimaryKey[]::new))))
                .map(accountSchema::fromItem)
                .collect(ImmutableMap.toImmutableMap(Account::getAccountId, a -> a, (a, b) -> a));
        ImmutableList<Account> accounts = rankedAccountIds.stream()
                .distinct()
                .map(accountsById::get)
                .filter(Objects::nonNull)
                .collect(ImmutableList.toImmutableList());
        accounts.forEach(account -> accountCache.put(account.getAccountId(), Optional.of(account)));

        return new SearchAccountsResponse(
                accounts,
                cursorOptNext);
    }

    @Override
    public long getUserCountForAccount(String accountId) {
        return getAccount(accountId, false)
                .map(Account::getProjectIds)
                .map(Collection::stream)
                .orElse(Stream.empty())
                .mapToLong(userStore::getUserCountForProject)
                .sum();
    }

    @Override
    public long getTeammateCountForAccount(String accountId) {
        return getAccount(accountId, false)
                .map(Account::getProjectIds)
                .map(projectIds -> projectStore.getProjects(projectIds, false))
                .stream()
                .flatMap(Collection::stream)
                .map(ProjectStore.Project::getModel)
                .map(ProjectStore.ProjectModel::getAdminsAccountIds)
                .flatMap(accountIds -> Stream.concat(accountIds.stream(), Stream.of(accountId)))
                .distinct()
                .count();
    }

    @Override
    public long getPostCountForAccount(String accountId) {
        return getAccount(accountId, false).stream()
                .flatMap(account -> account.getProjectIds().stream())
                .mapToLong(ideaStore::countIdeas)
                .sum();
    }

    @Extern
    public String setPlan(String accountId, String planid) {
        return setPlan(accountId, planid, Optional.empty()).getAccount().toString();
    }

    @Override
    public AccountAndIndexingFuture setPlan(String accountId, String planid, Optional<ImmutableMap<String, String>> addonsOpt) {
        ExpressionBuilder expressionBuilder = accountSchema.expressionBuilder();
        addonsOpt.ifPresent(addons -> expressionBuilder.set("addons", addons));
        Expression expression = expressionBuilder
                .conditionExists()
                .set("planid", planid)
                .build();
        Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                        .withConditionExpression(expression.conditionExpression().orElse(null))
                        .withUpdateExpression(expression.updateExpression().orElse(null))
                        .withNameMap(expression.nameMap().orElse(null))
                        .withValueMap(expression.valMap().orElse(null))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
        accountCache.put(accountId, Optional.of(account));

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = configApp.defaultSearchEngine();
        if (searchEngine.isWriteElastic()) {
            elastic.get().updateAsync(new UpdateRequest(ACCOUNT_INDEX, accountId)
                            .doc(gson.toJson(ImmutableMap.of(
                                    "planid", planid
                            )), XContentType.JSON)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexAccount(f, accountId))
                            : ActionListeners.onFailureRetry(() -> indexAccount(accountId)));
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().update(JooqAccount.ACCOUNT)
                    .set(JooqAccount.ACCOUNT.PLANID, planid)
                    .where(JooqAccount.ACCOUNT.ACCOUNTID.eq(accountId))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return new AccountAndIndexingFuture(account, indexingFuture);
    }

    @Override
    public boolean shouldSendTrialEndedNotification(String accountId, String planId) {
        try {
            accountSchema.table().updateItem(new UpdateItemSpec()
                    .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                    .withConditionExpression("attribute_exists(#partitionKey) and #trialEndedNotificationSentForPlanId <> :planId")
                    .withUpdateExpression("SET #trialEndedNotificationSentForPlanId = :planId")
                    .withNameMap(new NameMap()
                            .with("#trialEndedNotificationSentForPlanId", "trialEndedNotificationSentForPlanId")
                            .with("#partitionKey", accountSchema.partitionKeyName()))
                    .withValueMap(new ValueMap()
                            .with(":planId", planId))
                    .withReturnValues(ReturnValue.NONE));
        } catch (ConditionalCheckFailedException ex) {
            return false;
        }
        return true;
    }

    @Override
    public Account updateAddons(String accountId, Map<String, String> addons, boolean overwriteMap) {
        if (addons == null) {
            addons = ImmutableMap.of();
        }
        if (overwriteMap) {
            Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                            .withConditionExpression("attribute_exists(#partitionKey)")
                            .withUpdateExpression("SET #addons = :addons")
                            .withNameMap(new NameMap()
                                    .with("#partitionKey", accountSchema.partitionKeyName())
                                    .with("#addons", "addons"))
                            .withValueMap(new ValueMap().with(":addons", accountSchema.toDynamoValue("addons", addons)))
                            .withReturnValues(ReturnValue.ALL_NEW))
                    .getItem());
            accountCache.put(accountId, Optional.of(account));
            return account;
        } else {
            if (addons.isEmpty()) {
                return getAccount(accountId, true).get();
            }

            ExpressionBuilder expressionBuilder = accountSchema.expressionBuilder();
            addons.forEach((key, val) -> {
                if (!Strings.isNullOrEmpty(val)) {
                    expressionBuilder.set(ImmutableList.of("addons", key), val);
                } else {
                    expressionBuilder.remove(ImmutableList.of("addons", key));
                }
            });
            Expression expression = expressionBuilder.build();
            log.trace("update addons expression {}", expression);
            Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                            .withConditionExpression("attribute_exists(#partitionKey)")
                            .withUpdateExpression(expression.updateExpression().orElse(null))
                            .withConditionExpression(expression.conditionExpression().orElse(null))
                            .withNameMap(expression.nameMap().orElse(null))
                            .withValueMap(expression.valMap().orElse(null))
                            .withReturnValues(ReturnValue.ALL_NEW))
                    .getItem());
            accountCache.put(accountId, Optional.of(account));
            return account;
        }
    }

    @Extern
    @Override
    public AccountAndIndexingFuture addProject(String accountId, String projectId) {
        return addProject(accountId, projectId, Optional.empty());
    }

    @Override
    public AccountAndIndexingFuture addProject(String accountId, String projectId, Optional<Long> projectsMaxOpt) {
        String condition = "attribute_exists(#partitionKey)";
        ValueMap valueMap = new ValueMap().withStringSet(":projectId", projectId);
        if (projectsMaxOpt.isPresent()) {
            // More than one project may be created at the same time
            condition += " AND (size(#projectIds) < :projectsMax OR contains(#projectIds, :id)"
                    + (projectsMaxOpt.get() > 0L ? " OR attribute_not_exists(#projectIds))" : ")");
            valueMap.withLong(":projectsMax", projectsMaxOpt.get())
                    .withString(":id", projectId);
        }
        Account account;
        try {
            account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                            .withConditionExpression(condition)
                            .withUpdateExpression("ADD #projectIds :projectId")
                            .withNameMap(new NameMap()
                                    .with("#projectIds", "projectIds")
                                    .with("#partitionKey", accountSchema.partitionKeyName()))
                            .withValueMap(valueMap)
                            .withReturnValues(ReturnValue.ALL_NEW))
                    .getItem());
        } catch (ConditionalCheckFailedException ex) {
            if (projectsMaxOpt.isPresent() && getAccount(accountId, false).isPresent()) {
                throw new RequiresUpgradeException("Your plan has reached project limit");
            }
            throw ex;
        }
        accountCache.put(accountId, Optional.of(account));

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = configApp.defaultSearchEngine();
        if (searchEngine.isWriteElastic()) {
            elastic.get().updateAsync(new UpdateRequest(ACCOUNT_INDEX, accountId)
                            .doc(gson.toJson(ImmutableMap.of(
                                    "projectIds", orNull(account.getProjectIds())
                            )), XContentType.JSON)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexAccount(f, accountId))
                            : ActionListeners.onFailureRetry(() -> indexAccount(accountId)));
        }
        if (searchEngine.isWriteMysql() && searchEngine.isReadMysql()) {
            indexingFuture.set(null); // Nothing to update on Mysql
        }

        return new AccountAndIndexingFuture(account, indexingFuture);
    }

    @Extern
    @Override
    public AccountAndIndexingFuture removeProject(String accountId, String projectId) {
        Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                        .withConditionExpression("attribute_exists(#partitionKey)")
                        .withUpdateExpression("DELETE #projectIds :projectId")
                        .withNameMap(new NameMap()
                                .with("#projectIds", "projectIds")
                                .with("#partitionKey", accountSchema.partitionKeyName()))
                        .withValueMap(new ValueMap().withStringSet(":projectId", projectId))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
        accountCache.put(accountId, Optional.of(account));

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = configApp.defaultSearchEngine();
        if (searchEngine.isWriteElastic()) {
            elastic.get().updateAsync(new UpdateRequest(ACCOUNT_INDEX, accountId)
                            .doc(gson.toJson(ImmutableMap.of(
                                    "projectIds", orNull(account.getProjectIds())
                            )), XContentType.JSON)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexAccount(f, accountId))
                            : ActionListeners.onFailureRetry(() -> indexAccount(accountId)));
        }
        if (searchEngine.isWriteMysql() && searchEngine.isReadMysql()) {
            indexingFuture.set(null); // Nothing to update on Mysql
        }

        return new AccountAndIndexingFuture(account, indexingFuture);
    }

    @Override
    public Account addExternalProject(String accountId, String projectId) {
        return accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                        .withConditionExpression("attribute_exists(#partitionKey)")
                        .withUpdateExpression("ADD #externalProjectIds :projectId")
                        .withNameMap(new NameMap()
                                .with("#externalProjectIds", "externalProjectIds")
                                .with("#partitionKey", accountSchema.partitionKeyName()))
                        .withValueMap(new ValueMap().withStringSet(":projectId", projectId))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
    }

    @Override
    public Account removeExternalProject(String accountId, String projectId) {
        return accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                        .withConditionExpression("attribute_exists(#partitionKey)")
                        .withUpdateExpression("DELETE #externalProjectIds :projectId")
                        .withNameMap(new NameMap()
                                .with("#externalProjectIds", "externalProjectIds")
                                .with("#partitionKey", accountSchema.partitionKeyName()))
                        .withValueMap(new ValueMap().withStringSet(":projectId", projectId))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
    }

    @Extern
    @Override
    public Account updateOauthGuid(String accountId, Optional<String> oauthGuidOpt) {
        ExpressionBuilder expressionBuilder = accountSchema.expressionBuilder()
                .conditionExists();
        // This is "yet another" rare case where the attribute to update is also a partition key.
        // Explicitly set it here to update GSI
        if (oauthGuidOpt.isPresent()) {
            // Neither a reset nor an unlink may be undone by a sign-in that started before it
            expressionBuilder.conditionFieldNotExists("passwordResetGeneration")
                    .set("oauthGuid", oauthGuidOpt.get())
                    .set(accountByOauthGuidSchema.partitionKeyName(), accountByOauthGuidSchema.partitionKey(Map.of("oauthGuid", oauthGuidOpt.get())).getValue())
                    .set(accountByOauthGuidSchema.rangeKeyName(), accountByOauthGuidSchema.rangeKey(Map.of()).getValue());
        } else {
            // Otherwise signing in with a provider that lists this email would link it right back
            expressionBuilder.set("passwordResetGeneration", UUID.randomUUID().toString())
                    .remove("oauthGuid")
                    .remove(accountByOauthGuidSchema.partitionKeyName())
                    .remove(accountByOauthGuidSchema.rangeKeyName());
        }
        Expression expression = expressionBuilder.build();
        log.trace("update oauth guid expression {}", expression);
        Account account;
        try {
            account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                            .withConditionExpression(expression.conditionExpression().orElse(null))
                            .withUpdateExpression(expression.updateExpression().orElse(null))
                            .withNameMap(expression.nameMap().orElse(null))
                            .withValueMap(expression.valMap().orElse(null))
                            .withReturnValues(ReturnValue.ALL_NEW))
                    .getItem());
        } catch (ConditionalCheckFailedException ex) {
            throw new ApiException(Response.Status.CONFLICT, "Sign-in methods of this account have changed, please sign in with your email and password", ex);
        }
        accountCache.put(accountId, Optional.of(account));
        return account;
    }

    @Extern
    @Override
    public Account setStripeCustomerId(String accountId, Optional<String> stripeCustomerIdOpt) {
        return setStripeCustomerId(accountId, stripeCustomerIdOpt, accountSchema.expressionBuilder()
                .conditionExists());
    }

    @Override
    public Optional<Account> linkStripeCustomer(String accountId, String stripeCustomerId) {
        try {
            return Optional.of(setStripeCustomerId(accountId, Optional.of(stripeCustomerId), accountSchema.expressionBuilder()
                    .conditionExists()
                    .conditionFieldNotExists("stripeCustomerId")));
        } catch (ConditionalCheckFailedException ex) {
            return Optional.empty();
        }
    }

    private Account setStripeCustomerId(String accountId, Optional<String> stripeCustomerIdOpt, ExpressionBuilder expressionBuilder) {
        if (stripeCustomerIdOpt.isPresent()) {
            expressionBuilder.set("stripeCustomerId", stripeCustomerIdOpt.get())
                    .set(accountByStripeCustomerIdSchema.partitionKeyName(), accountByStripeCustomerIdSchema.partitionKey(Map.of("stripeCustomerId", stripeCustomerIdOpt.get())).getValue())
                    .set(accountByStripeCustomerIdSchema.rangeKeyName(), accountByStripeCustomerIdSchema.rangeKey(Map.of()).getValue());
        } else {
            expressionBuilder.remove("stripeCustomerId")
                    .remove(accountByStripeCustomerIdSchema.partitionKeyName())
                    .remove(accountByStripeCustomerIdSchema.rangeKeyName());
        }
        Expression expression = expressionBuilder.build();
        Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                        .withConditionExpression(expression.conditionExpression().orElse(null))
                        .withUpdateExpression(expression.updateExpression().orElse(null))
                        .withNameMap(expression.nameMap().orElse(null))
                        .withValueMap(expression.valMap().orElse(null))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
        accountCache.put(accountId, Optional.of(account));
        return account;
    }

    @Extern
    @Override
    public AccountAndIndexingFuture updateName(String accountId, String name) {
        Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                        .withConditionExpression("attribute_exists(#partitionKey)")
                        .withUpdateExpression("SET #name = :name")
                        .withNameMap(new NameMap()
                                .with("#name", "name")
                                .with("#partitionKey", accountSchema.partitionKeyName()))
                        .withValueMap(new ValueMap().withString(":name", name))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
        accountCache.put(accountId, Optional.of(account));

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = configApp.defaultSearchEngine();
        if (searchEngine.isWriteElastic()) {
            elastic.get().updateAsync(new UpdateRequest(ACCOUNT_INDEX, accountId)
                            .doc(gson.toJson(ImmutableMap.of(
                                    "name", account.getName()
                            )), XContentType.JSON)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexAccount(f, accountId))
                            : ActionListeners.onFailureRetry(() -> indexAccount(accountId)));
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().update(JooqAccount.ACCOUNT)
                    .set(JooqAccount.ACCOUNT.NAME, account.getName())
                    .where(JooqAccount.ACCOUNT.ACCOUNTID.eq(accountId))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return new AccountAndIndexingFuture(account, indexingFuture);
    }

    @Override
    public Optional<Account> updatePassword(Account expectedAccount, String password, Optional<String> sessionToLeaveOpt) {
        String accountId = expectedAccount.getAccountId();
        Map<String, String> names = Maps.newHashMap(Map.of("#password", "password", "#resetGeneration", "passwordResetGeneration"));
        Map<String, AttributeValue> values = Maps.newHashMap(Map.of(":password", accountSchema.toAttrValue("password", password)));
        String condition;
        if (Strings.isNullOrEmpty(expectedAccount.getPassword())) {
            condition = "attribute_not_exists(#password)";
        } else {
            condition = "#password = :expectedPassword";
            values.put(":expectedPassword", accountSchema.toAttrValue("password", expectedAccount.getPassword()));
        }
        if (expectedAccount.getPasswordResetGeneration() == null) {
            condition += " AND attribute_not_exists(#resetGeneration)";
        } else {
            condition += " AND #resetGeneration = :expectedResetGeneration";
            values.put(":expectedResetGeneration", accountSchema.toAttrValue("passwordResetGeneration", expectedAccount.getPasswordResetGeneration()));
        }
        try {
            updateAndEndSessions(expectedAccount, sessionToLeaveOpt, condition, "#password = :password", names, values);
        } catch (TransactionCanceledException ex) {
            return Optional.empty();
        }
        deleteSessions(accountId, sessionToLeaveOpt);
        return getAccount(accountId, false);
    }

    @Extern
    @Override
    public Optional<Account> resetPassword(Account expectedAccount, String passwordHash) {
        String accountId = expectedAccount.getAccountId();
        String generation = UUID.randomUUID().toString();
        String expectedGeneration = expectedAccount.getPasswordResetGeneration();
        ValueMap values = new ValueMap()
                .withString(":password", passwordHash)
                .withString(":expectedPassword", expectedAccount.getPassword())
                .withString(":expectedEmail", expectedAccount.getEmail())
                .withString(":generation", generation)
                .withString(":sessionGeneration", UUID.randomUUID().toString());
        String generationCondition = "attribute_not_exists(#generation)";
        if (expectedGeneration != null) {
            values.withString(":expectedGeneration", expectedGeneration);
            generationCondition = "#generation = :expectedGeneration";
        }

        // Whoever linked a provider while they had access to the mailbox would otherwise keep access to the account
        String updateExpression = "SET #password = :password, #generation = :generation, #sessionGeneration = :sessionGeneration"
                + " REMOVE #oauthGuid, #oauthGuidIndexPk, #oauthGuidIndexSk";
        NameMap names = new NameMap()
                .with("#password", "password")
                .with("#email", "email")
                .with("#generation", "passwordResetGeneration")
                .with("#sessionGeneration", "sessionGeneration")
                .with("#oauthGuid", "oauthGuid")
                .with("#oauthGuidIndexPk", accountByOauthGuidSchema.partitionKeyName())
                .with("#oauthGuidIndexSk", accountByOauthGuidSchema.rangeKeyName());
        if (Boolean.FALSE.equals(expectedAccount.getEmailVerified())) {
            updateExpression += ", " + API_KEY_ATTRIBUTES;
            names.putAll(removeApiKeyNames());
        }

        // Sessions without a generation are only ended by deleting them. One that is still around once the new password
        // is stored could be used to change it right back.
        deleteSessions(accountId, Optional.empty());
        Account account;
        try {
            account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                            .withConditionExpression("#password = :expectedPassword AND #email = :expectedEmail AND " + generationCondition)
                            .withUpdateExpression(updateExpression)
                            .withNameMap(names)
                            .withValueMap(values)
                            .withReturnValues(ReturnValue.ALL_NEW))
                    .getItem());
        } catch (ConditionalCheckFailedException ex) {
            return Optional.empty();
        }
        accountCache.put(accountId, Optional.of(account));
        deleteSessions(accountId, Optional.empty());
        return Optional.of(account);
    }

    @Override
    public Optional<Account> rehashPassword(String accountId, String verifiedPasswordHash, String passwordHash) {
        try {
            return Optional.of(setPassword(accountId, passwordHash, "attribute_exists(#partitionKey) AND #password = :verifiedPassword",
                    new NameMap(), new ValueMap().withString(":verifiedPassword", verifiedPasswordHash)));
        } catch (ConditionalCheckFailedException ex) {
            return Optional.empty();
        }
    }

    private Account setPassword(String accountId, String password, String condition, NameMap names, ValueMap values) {
        Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                        .withConditionExpression(condition)
                        .withUpdateExpression("SET #password = :password")
                        .withNameMap(names
                                .with("#password", "password")
                                .with("#partitionKey", accountSchema.partitionKeyName()))
                        .withValueMap(values.withString(":password", password))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
        accountCache.put(accountId, Optional.of(account));
        return account;
    }

    @Extern
    @Override
    public AccountAndIndexingFuture updateEmail(String accountId, String emailNew, String sessionIdToLeave) {
        Account accountOld = getAccount(accountId, false).get();
        String canonicalNew = AdminEmailIdentity.canonical(emailNew);
        ImmutableList.Builder<TransactWriteItem> writes = ImmutableList.builder();
        writes.add(new TransactWriteItem().withPut(new Put()
                .withTableName(accountIdByEmailSchema.tableName())
                .withItem(accountIdByEmailSchema.toAttrMap(new AccountEmail(canonicalNew, accountId)))
                .withConditionExpression("attribute_not_exists(#pk) OR #owner = :owner")
                .withExpressionAttributeNames(Map.of("#pk", accountIdByEmailSchema.partitionKeyName(), "#owner", "accountId"))
                .withExpressionAttributeValues(Map.of(":owner", accountIdByEmailSchema.toAttrValue("accountId", accountId)))));
        for (String previous : new LinkedHashSet<>(List.of(accountOld.getEmail(), AdminEmailIdentity.canonical(accountOld.getEmail())))) {
            if (previous.equals(canonicalNew)) continue;
            AccountEmail entry = accountIdByEmailSchema.fromItem(accountIdByEmailSchema.table().getItem(new GetItemSpec()
                    .withPrimaryKey(accountIdByEmailSchema.primaryKey(Map.of("email", previous))).withConsistentRead(true)));
            if (entry != null && accountId.equals(entry.getAccountId())) {
                writes.add(new TransactWriteItem().withDelete(new Delete()
                        .withTableName(accountIdByEmailSchema.tableName())
                        .withKey(ItemUtils.toAttributeValueMap(accountIdByEmailSchema.primaryKey(Map.of("email", previous))))
                        .withConditionExpression("#owner = :owner")
                        .withExpressionAttributeNames(Map.of("#owner", "accountId"))
                        .withExpressionAttributeValues(Map.of(":owner", accountIdByEmailSchema.toAttrValue("accountId", accountId)))));
            }
        }
        writes.add(new TransactWriteItem().withUpdate(new Update()
                .withTableName(accountSchema.tableName())
                .withKey(ItemUtils.toAttributeValueMap(accountSchema.primaryKey(Map.of("accountId", accountId))))
                .withConditionExpression("#email = :previous")
                .withUpdateExpression("SET #email = :email, #verified = :no REMOVE #pending, #sent, #next")
                .withExpressionAttributeNames(Map.of("#email", "email", "#verified", "emailVerified", "#pending", "pendingInvitationId",
                        "#sent", "emailVerificationSentAt", "#next", "emailVerificationResendAfter"))
                .withExpressionAttributeValues(Map.of(":email", accountSchema.toAttrValue("email", emailNew),
                        ":previous", accountSchema.toAttrValue("email", accountOld.getEmail()), ":no", accountSchema.toAttrValue("emailVerified", false)))));
        try {
            dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(writes.build()));
        } catch (TransactionCanceledException ex) {
            throw new ApiException(Response.Status.CONFLICT, "Email is already in use or the account changed. Please try again.", ex);
        }
        Account account = revokeSessions(accountId, Optional.of(sessionIdToLeave)).orElse(accountOld).toBuilder().email(emailNew).emailVerified(false).pendingInvitationId(null)
                .emailVerificationSentAt(null).emailVerificationResendAfter(null).build();
        accountCache.put(accountId, Optional.of(account));

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = configApp.defaultSearchEngine();
        if (searchEngine.isWriteElastic()) {
            elastic.get().updateAsync(new UpdateRequest(ACCOUNT_INDEX, accountId)
                            .doc(gson.toJson(ImmutableMap.of(
                                    "email", account.getEmail()
                            )), XContentType.JSON)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexAccount(f, accountId))
                            : ActionListeners.onFailureRetry(() -> indexAccount(accountId)));
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().update(JooqAccount.ACCOUNT)
                    .set(JooqAccount.ACCOUNT.EMAIL, account.getEmail())
                    .where(JooqAccount.ACCOUNT.ACCOUNTID.eq(accountId))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return new AccountAndIndexingFuture(account, indexingFuture);
    }

    @Extern
    @Override
    public Account verifyEmail(String accountId, String expectedEmail) {
        String updateExpression = "SET #verified = :verified";
        Map<String, String> names = new HashMap<>(Map.of(
                "#pk", accountSchema.partitionKeyName(), "#email", "email", "#verified", "emailVerified"));
        // Legacy accounts have no flag; those keep the API key their integrations use
        if (getAccount(accountId, false).map(Account::getEmailVerified).filter(Boolean.FALSE::equals).isPresent()) {
            updateExpression += " REMOVE " + API_KEY_ATTRIBUTES;
            names.putAll(removeApiKeyNames());
        }
        ImmutableList.Builder<TransactWriteItem> writes = ImmutableList.builder();
        String canonicalEmail = AdminEmailIdentity.canonical(expectedEmail);
        if (!canonicalEmail.equals(expectedEmail)) {
            AccountEmail entry = accountIdByEmailSchema.fromItem(accountIdByEmailSchema.table().getItem(new GetItemSpec()
                    .withPrimaryKey(accountIdByEmailSchema.primaryKey(Map.of("email", expectedEmail))).withConsistentRead(true)));
            if (entry != null && accountId.equals(entry.getAccountId())) {
                writes.add(new TransactWriteItem().withDelete(new Delete()
                        .withTableName(accountIdByEmailSchema.tableName())
                        .withKey(ItemUtils.toAttributeValueMap(accountIdByEmailSchema.primaryKey(Map.of("email", expectedEmail))))
                        .withConditionExpression("attribute_not_exists(#pk) OR #owner = :owner")
                        .withExpressionAttributeNames(Map.of("#pk", accountIdByEmailSchema.partitionKeyName(), "#owner", "accountId"))
                        .withExpressionAttributeValues(Map.of(":owner", accountIdByEmailSchema.toAttrValue("accountId", accountId)))));
            }
        }
        try {
            dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(writes.add(
                    new TransactWriteItem().withPut(new Put()
                            .withTableName(accountIdByEmailSchema.tableName())
                            .withItem(accountIdByEmailSchema.toAttrMap(new AccountEmail(canonicalEmail, accountId)))
                            .withConditionExpression("attribute_not_exists(#pk) OR #owner = :owner")
                            .withExpressionAttributeNames(Map.of("#pk", accountIdByEmailSchema.partitionKeyName(), "#owner", "accountId"))
                            .withExpressionAttributeValues(Map.of(":owner", accountIdByEmailSchema.toAttrValue("accountId", accountId)))),
                    new TransactWriteItem().withUpdate(new Update()
                            .withTableName(accountSchema.tableName())
                            .withKey(ItemUtils.toAttributeValueMap(accountSchema.primaryKey(Map.of("accountId", accountId))))
                            .withConditionExpression("attribute_exists(#pk) AND #email = :email")
                            .withUpdateExpression(updateExpression)
                            .withExpressionAttributeNames(names)
                            .withExpressionAttributeValues(Map.of(":email", accountSchema.toAttrValue("email", expectedEmail),
                                    ":verified", accountSchema.toAttrValue("emailVerified", true))))).build()));
        } catch (TransactionCanceledException ex) {
            if (ex.getCancellationReasons() != null && ex.getCancellationReasons().stream()
                    .anyMatch(reason -> "ConditionalCheckFailed".equals(reason.getCode()))) {
                throw new ApiException(Response.Status.CONFLICT, "This email is associated with another account or has changed. Contact support to resolve the account identity.");
            }
            throw ex;
        }
        accountCache.invalidate(accountId);
        return getAccount(accountId, false).orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED));
    }

    @Override
    public Optional<Account> claimEmailVerificationSend(String accountId, String expectedEmail, long now, long next) {
        try {
            Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                    .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                    .withConditionExpression("attribute_exists(#pk) AND #email = :email AND (attribute_not_exists(#verified) OR #verified = :no) AND (attribute_not_exists(#next) OR #next <= :now)")
                    .withUpdateExpression("SET #next = :next")
                    .withNameMap(Map.of("#pk", accountSchema.partitionKeyName(), "#email", "email", "#verified", "emailVerified", "#next", "emailVerificationResendAfter"))
                    .withValueMap(new ValueMap().withString(":email", expectedEmail).withBoolean(":no", false)
                            .withLong(":now", now).withLong(":next", next))
                    .withReturnValues(ReturnValue.ALL_NEW)).getItem());
            accountCache.put(accountId, Optional.of(account));
            return Optional.of(account);
        } catch (ConditionalCheckFailedException ex) {
            return Optional.empty();
        }
    }

    @Override
    public void waiveEmailVerification(String accountId) {
        try {
            accountSchema.table().updateItem(new UpdateItemSpec()
                    .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                    .withConditionExpression("attribute_exists(#pk)")
                    .withUpdateExpression("SET #required = :no")
                    .withNameMap(Map.of("#pk", accountSchema.partitionKeyName(), "#required", "emailVerificationRequiredAtSignup"))
                    .withValueMap(new ValueMap().withBoolean(":no", false)));
        } catch (ConditionalCheckFailedException ignored) {
            // Deleted in the meantime
        }
        accountCache.invalidate(accountId);
    }

    @Override
    public void finishEmailVerificationSend(String accountId, long claim, boolean sent) {
        try {
            UpdateItemSpec update = new UpdateItemSpec()
                    .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                    .withConditionExpression("attribute_exists(#pk) AND #next = :claim");
            ValueMap values = new ValueMap().withLong(":claim", claim);
            NameMap names = new NameMap().with("#pk", accountSchema.partitionKeyName()).with("#next", "emailVerificationResendAfter");
            if (sent) {
                update.withUpdateExpression("SET #sent = :sent");
                names.with("#sent", "emailVerificationSentAt");
                values.with(":sent", accountSchema.toDynamoValue("emailVerificationSentAt", Instant.now()));
            } else {
                update.withUpdateExpression("SET #next = :zero");
                values.withLong(":zero", 0);
            }
            accountSchema.table().updateItem(update.withNameMap(names).withValueMap(values));
        } catch (ConditionalCheckFailedException ignored) {
            // A newer delivery attempt owns the cooldown; leave it intact.
        }
        accountCache.invalidate(accountId);
    }

    @Override
    public Account clearPendingInvitation(String accountId) {
        Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                .withConditionExpression("attribute_exists(#pk)")
                .withUpdateExpression("REMOVE #pending")
                .withNameMap(Map.of("#pk", accountSchema.partitionKeyName(), "#pending", "pendingInvitationId"))
                .withReturnValues(ReturnValue.ALL_NEW)).getItem());
        accountCache.put(accountId, Optional.of(account));
        return account;
    }

    private static final String API_KEY_ATTRIBUTES = "#apiKey, #apiKeyIndexPk, #apiKeyIndexSk";

    /** The index attributes have to go too, otherwise the key keeps resolving to the account */
    private Map<String, String> removeApiKeyNames() {
        return Map.of(
                "#apiKey", "apiKey",
                "#apiKeyIndexPk", accountByApiKeySchema.partitionKeyName(),
                "#apiKeyIndexSk", accountByApiKeySchema.rangeKeyName());
    }

    @Override
    public Account updateApiKey(String accountId, String apiKey) {
        Expression expression = accountSchema.expressionBuilder()
                .conditionExists()
                .set("apiKey", apiKey)
                /*
                 * This is a rare case where the attribute to update is also a partition key.
                 * Explicitly set it here to update GSI
                 */
                .set(accountByApiKeySchema.partitionKeyName(), accountByApiKeySchema.partitionKey(Map.of("apiKey", apiKey)).getValue())
                .set(accountByApiKeySchema.rangeKeyName(), accountByApiKeySchema.rangeKey(Map.of()).getValue())
                .build();
        Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                        .withConditionExpression(expression.conditionExpression().orElse(null))
                        .withUpdateExpression(expression.updateExpression().orElse(null))
                        .withNameMap(expression.nameMap().orElse(null))
                        .withValueMap(expression.valMap().orElse(null))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
        accountCache.put(accountId, Optional.of(account));
        return account;
    }

    @Override
    public Account removeApiKey(String accountId) {
        NameMap names = new NameMap()
                .with("#partitionKey", accountSchema.partitionKeyName());
        names.putAll(removeApiKeyNames());
        Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                        .withConditionExpression("attribute_exists(#partitionKey)")
                        .withUpdateExpression("REMOVE " + API_KEY_ATTRIBUTES)
                        .withNameMap(names)
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
        accountCache.put(accountId, Optional.of(account));
        return account;
    }

    @Override
    public AccountAndIndexingFuture updateStatus(String accountId, SubscriptionStatus status) {
        // Atomic-with-no-op-on-unchanged: we want #statusChangedAt to bump ONLY when #status
        // actually changes value. Otherwise StripeSyncService's nightly reconcile (which
        // re-writes the same status) would reset the timer every day and break the 90-day
        // overdue clock used by StripeOverdueEscalationService.
        Account account;
        try {
            account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                            .withConditionExpression("attribute_exists(#partitionKey) AND (attribute_not_exists(#status) OR #status <> :status)")
                            .withUpdateExpression("SET #status = :status, #statusChangedAt = :now")
                            .withNameMap(new NameMap()
                                    .with("#status", "status")
                                    .with("#statusChangedAt", "statusChangedAt")
                                    .with("#partitionKey", accountSchema.partitionKeyName()))
                            .withValueMap(new ValueMap()
                                    .with(":status", accountSchema.toDynamoValue("status", status))
                                    .with(":now", accountSchema.toDynamoValue("statusChangedAt", Instant.now())))
                            .withReturnValues(ReturnValue.ALL_NEW))
                    .getItem());
        } catch (com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException ex) {
            // Either account doesn't exist, or status was already the requested value. The
            // common case is the latter (nightly reconciles); fetch + return current state
            // so callers see a stable AccountAndIndexingFuture.
            Optional<Account> existing = getAccount(accountId, false);
            if (existing.isEmpty()) {
                throw new ApiException(Response.Status.NOT_FOUND, "Account not found", ex);
            }
            return new AccountAndIndexingFuture(existing.get(), Futures.immediateFuture(null));
        } catch (RuntimeException ex) {
            // Access depends on the status stored, callers usually retry rather than report this
            log.error("Failed to change status of account {} to {}", accountId, status, ex);
            throw ex;
        }
        accountCache.put(accountId, Optional.of(account));

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = configApp.defaultSearchEngine();
        if (searchEngine.isWriteElastic()) {
            elastic.get().updateAsync(new UpdateRequest(ACCOUNT_INDEX, accountId)
                            .doc(gson.toJson(ImmutableMap.of(
                                    "status", account.getStatus()
                            )), XContentType.JSON)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexAccount(f, accountId))
                            : ActionListeners.onFailureRetry(() -> indexAccount(accountId)));
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().update(JooqAccount.ACCOUNT)
                    .set(JooqAccount.ACCOUNT.STATUS, account.getStatus().name())
                    .where(JooqAccount.ACCOUNT.ACCOUNTID.eq(accountId))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return new AccountAndIndexingFuture(account, indexingFuture);
    }

    @Override
    public Optional<Account> updateAttrs(Account expectedAccount, Map<String, String> attrs) {
        String accountId = expectedAccount.getAccountId();
        ValueMap values = new ValueMap().withMap(":attrs", attrs);
        String condition;
        if (expectedAccount.getAttrs() == null || expectedAccount.getAttrs().isEmpty()) {
            condition = "(attribute_not_exists(#attrs) OR attribute_type(#attrs, :nullType) OR #attrs = :empty)";
            values.withString(":nullType", "NULL").withMap(":empty", ImmutableMap.of());
        } else {
            condition = "#attrs = :expectedAttrs";
            values.withMap(":expectedAttrs", expectedAccount.getAttrs());
        }
        Account account;
        try {
            account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                            .withConditionExpression("attribute_exists(#partitionKey) AND " + condition)
                            .withUpdateExpression("SET #attrs = :attrs")
                            .withNameMap(new NameMap()
                                    .with("#partitionKey", accountSchema.partitionKeyName())
                                    .with("#attrs", "attrs"))
                            .withValueMap(values)
                            .withReturnValues(ReturnValue.ALL_NEW))
                    .getItem());
        } catch (ConditionalCheckFailedException ex) {
            return Optional.empty();
        }
        accountCache.put(accountId, Optional.of(account));
        return Optional.of(account);
    }

    @Override
    public Account setWeeklyDigestOptOut(String accountId, ImmutableSet<String> digestOptOutForProjectIds) {
        ExpressionBuilder expressionBuilder = accountSchema.expressionBuilder().conditionExists();
        if (digestOptOutForProjectIds.isEmpty()) {
            expressionBuilder.remove("digestOptOutForProjectIds");
        } else {
            expressionBuilder.set("digestOptOutForProjectIds", digestOptOutForProjectIds);
        }
        Expression expression = expressionBuilder.build();
        Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                        .withConditionExpression(expression.conditionExpression().orElse(null))
                        .withUpdateExpression(expression.updateExpression().orElse(null))
                        .withNameMap(expression.nameMap().orElse(null))
                        .withValueMap(expression.valMap().orElse(null))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
        accountCache.put(accountId, Optional.of(account));
        return account;
    }

    @Override
    public Account setTrialReminderSent(String accountId, Instant trialEnd) {
        Expression expression = accountSchema.expressionBuilder()
                .conditionExists()
                .set("trialEndingReminderSent", true)
                .set("trialEndingReminderSentFor", trialEnd)
                .build();
        Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                        .withConditionExpression(expression.conditionExpression().orElse(null))
                        .withUpdateExpression(expression.updateExpression().orElse(null))
                        .withNameMap(expression.nameMap().orElse(null))
                        .withValueMap(expression.valMap().orElse(null))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
        accountCache.put(accountId, Optional.of(account));
        return account;
    }

    @Override
    public Account setProjectDeletionReminderSent(String accountId) {
        Expression expression = accountSchema.expressionBuilder()
                .conditionExists()
                .set("projectDeletionReminderSent", Instant.now())
                .build();
        Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                        .withConditionExpression(expression.conditionExpression().orElse(null))
                        .withUpdateExpression(expression.updateExpression().orElse(null))
                        .withNameMap(expression.nameMap().orElse(null))
                        .withValueMap(expression.valMap().orElse(null))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
        accountCache.put(accountId, Optional.of(account));
        return account;
    }

    @Extern
    @Override
    public ListenableFuture<Void> deleteAccount(String accountId) {
        String email = getAccount(accountId, false).orElseThrow().getEmail();
        ImmutableList.Builder<TransactWriteItem> deletes = ImmutableList.builder();
        for (String key : new LinkedHashSet<>(List.of(email, AdminEmailIdentity.canonical(email)))) {
            AccountEmail entry = accountIdByEmailSchema.fromItem(accountIdByEmailSchema.table().getItem(new GetItemSpec()
                    .withPrimaryKey(accountIdByEmailSchema.primaryKey(Map.of("email", key))).withConsistentRead(true)));
            if (entry != null && accountId.equals(entry.getAccountId())) {
                deletes.add(new TransactWriteItem().withDelete(new Delete()
                        .withTableName(accountIdByEmailSchema.tableName())
                        .withKey(ItemUtils.toAttributeValueMap(accountIdByEmailSchema.primaryKey(Map.of("email", key))))
                        .withConditionExpression("#owner = :owner")
                        .withExpressionAttributeNames(Map.of("#owner", "accountId"))
                        .withExpressionAttributeValues(Map.of(":owner", accountIdByEmailSchema.toAttrValue("accountId", accountId)))));
            }
        }
        deletes.add(new TransactWriteItem().withDelete(new Delete()
                .withTableName(accountSchema.tableName())
                .withKey(ItemUtils.toAttributeValueMap(accountSchema.primaryKey(Map.of("accountId", accountId))))
                .withConditionExpression("#email = :email")
                .withExpressionAttributeNames(Map.of("#email", "email"))
                .withExpressionAttributeValues(Map.of(":email", accountSchema.toAttrValue("email", email)))));
        dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(deletes.build()));
        accountCache.invalidate(accountId);
        revokeSessions(accountId);

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = configApp.defaultSearchEngine();
        if (searchEngine.isWriteElastic()) {
            elastic.get().deleteAsync(new DeleteRequest(ACCOUNT_INDEX, accountId)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexAccount(f, accountId))
                            : ActionListeners.onFailureRetry(() -> indexAccount(accountId)));
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().delete(JooqAccount.ACCOUNT)
                    .where(JooqAccount.ACCOUNT.ACCOUNTID.eq(accountId))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return indexingFuture;
    }

    @Extern
    @Override
    public AccountSession createSession(Account account, long ttlInEpochSec) {
        AccountSession accountSession = new AccountSession(genSessionId(), account.getAccountId(), account.getEmail(), ttlInEpochSec, sessionGeneration(account));
        sessionBySessionIdSchema.table().putItem(new PutItemSpec()
                .withItem(sessionBySessionIdSchema.toItem(accountSession)));
        return accountSession;
    }

    @Extern
    @Override
    public Optional<AccountSession> getSession(String sessionId) {
        return getSession(sessionId, false)
                .or(() -> getSession(sessionId, true));
    }

    private Optional<AccountSession> getSession(String sessionId, boolean consistentRead) {
        return Optional.ofNullable(sessionBySessionIdSchema
                        .fromItem(sessionBySessionIdSchema
                                .table().getItem(new GetItemSpec()
                                        .withPrimaryKey(sessionBySessionIdSchema.primaryKey(Map.of("sessionId", sessionId)))
                                        .withConsistentRead(consistentRead))))
                .filter(session -> {
                    if (session.getTtlInEpochSec() < Instant.now().getEpochSecond()) {
                        log.debug("DynamoDB has an expired account session with expiry {}", session.getTtlInEpochSec());
                        return false;
                    }
                    return true;
                })
                .filter(session -> session.getSessionGeneration() == null
                        || getAccount(session.getAccountId(), false)
                        .filter(account -> session.getSessionGeneration().equals(sessionGeneration(account)))
                        .isPresent());
    }

    private static String sessionGeneration(Account account) {
        // Sessions need to tell this apart from not having recorded it
        return account.getSessionGeneration() == null ? SESSION_GENERATION_INITIAL : account.getSessionGeneration();
    }

    @Override
    public AccountSession refreshSession(AccountSession accountSession, long ttlInEpochSec) {
        return sessionBySessionIdSchema.fromItem(sessionBySessionIdSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(sessionBySessionIdSchema.primaryKey(accountSession))
                        .withConditionExpression("attribute_exists(#partitionKey)")
                        .withUpdateExpression("SET #ttlInEpochSec = :ttlInEpochSec")
                        .withNameMap(new NameMap()
                                .with("#ttlInEpochSec", "ttlInEpochSec")
                                .with("#partitionKey", sessionBySessionIdSchema.partitionKeyName()))
                        .withValueMap(new ValueMap().withLong(":ttlInEpochSec", ttlInEpochSec))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem());
    }

    @Extern
    @Override
    public void revokeSession(String sessionId) {
        sessionBySessionIdSchema.table().deleteItem(new DeleteItemSpec()
                .withPrimaryKey(sessionBySessionIdSchema.primaryKey(Map.of(
                        "sessionId", sessionId))));
    }

    @Extern
    @Override
    public void revokeSessions(String accountId) {
        revokeSessions(accountId, Optional.empty());
    }

    @Override
    public void revokeSessions(String accountId, String sessionToLeave) {
        revokeSessions(accountId, Optional.of(sessionToLeave));
    }

    /**
     * @return Updated account, empty if it no longer exists
     */
    private Optional<Account> revokeSessions(String accountId, Optional<String> sessionToLeaveOpt) {
        Optional<Account> accountOpt = renewSessionGeneration(accountId, sessionToLeaveOpt.filter(Predicate.not(String::isEmpty)));
        deleteSessions(accountId, sessionToLeaveOpt);
        return accountOpt;
    }

    private Optional<Account> renewSessionGeneration(String accountId, Optional<String> sessionToLeaveOpt) {
        for (int attempt = 0; sessionToLeaveOpt.isPresent() && attempt < 3; attempt++) {
            Optional<Account> accountOpt = getAccount(accountId, false);
            if (accountOpt.isEmpty()) {
                return Optional.empty();
            }
            try {
                updateAndEndSessions(accountOpt.get(), sessionToLeaveOpt, "attribute_exists(#partitionKey)", "",
                        Map.of("#partitionKey", accountSchema.partitionKeyName()), Map.of());
                return getAccount(accountId, false);
            } catch (TransactionCanceledException ex) {
                log.debug("Could not keep session while revoking others of account {}", accountId, ex);
            }
        }
        // Either there is no session to leave or it is not valid itself
        try {
            Account account = accountSchema.fromItem(accountSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(accountSchema.primaryKey(Map.of("accountId", accountId)))
                            .withConditionExpression("attribute_exists(#partitionKey)")
                            .withUpdateExpression("SET #sessionGeneration = :sessionGeneration")
                            .withNameMap(new NameMap()
                                    .with("#sessionGeneration", "sessionGeneration")
                                    .with("#partitionKey", accountSchema.partitionKeyName()))
                            .withValueMap(new ValueMap().withString(":sessionGeneration", UUID.randomUUID().toString()))
                            .withReturnValues(ReturnValue.ALL_NEW))
                    .getItem());
            accountCache.put(accountId, Optional.of(account));
            return Optional.of(account);
        } catch (ConditionalCheckFailedException ex) {
            return Optional.empty();
        }
    }

    /**
     * Updates the account and moves it, along with the session to leave, to a new session generation. Refused if that
     * session is no longer valid or if sessions were revoked since the account was loaded.
     */
    private void updateAndEndSessions(Account expectedAccount, Optional<String> sessionToLeaveOpt,
            String condition, String setUpdate, Map<String, String> names, Map<String, AttributeValue> values) throws TransactionCanceledException {
        String generation = UUID.randomUUID().toString();
        Map<String, String> accountNames = Maps.newHashMap(names);
        accountNames.put("#sessionGeneration", "sessionGeneration");
        Map<String, AttributeValue> accountValues = Maps.newHashMap(values);
        accountValues.put(":sessionGeneration", accountSchema.toAttrValue("sessionGeneration", generation));
        String generationCondition = "attribute_not_exists(#sessionGeneration)";
        if (expectedAccount.getSessionGeneration() != null) {
            accountValues.put(":expectedSessionGeneration", accountSchema.toAttrValue("sessionGeneration", expectedAccount.getSessionGeneration()));
            generationCondition = "#sessionGeneration = :expectedSessionGeneration";
        }
        ImmutableList.Builder<TransactWriteItem> writes = ImmutableList.builder();
        writes.add(new TransactWriteItem().withUpdate(new Update()
                .withTableName(accountSchema.tableName())
                .withKey(ItemUtils.toAttributeValueMap(accountSchema.primaryKey(Map.of("accountId", expectedAccount.getAccountId()))))
                .withConditionExpression(condition + " AND " + generationCondition)
                .withUpdateExpression("SET #sessionGeneration = :sessionGeneration" + (setUpdate.isEmpty() ? "" : ", " + setUpdate))
                .withExpressionAttributeNames(accountNames)
                .withExpressionAttributeValues(accountValues)));
        sessionToLeaveOpt.ifPresent(sessionId -> writes.add(new TransactWriteItem().withUpdate(new Update()
                .withTableName(sessionBySessionIdSchema.tableName())
                .withKey(ItemUtils.toAttributeValueMap(sessionBySessionIdSchema.primaryKey(Map.of("sessionId", sessionId))))
                .withConditionExpression("#accountId = :accountId AND (attribute_not_exists(#sessionGeneration) OR #sessionGeneration = :expectedSessionGeneration)")
                .withUpdateExpression("SET #sessionGeneration = :sessionGeneration")
                .withExpressionAttributeNames(Map.of("#accountId", "accountId", "#sessionGeneration", "sessionGeneration"))
                .withExpressionAttributeValues(Map.of(
                        ":accountId", sessionBySessionIdSchema.toAttrValue("accountId", expectedAccount.getAccountId()),
                        ":expectedSessionGeneration", sessionBySessionIdSchema.toAttrValue("sessionGeneration", sessionGeneration(expectedAccount)),
                        ":sessionGeneration", sessionBySessionIdSchema.toAttrValue("sessionGeneration", generation))))));
        dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(writes.build()));
    }

    private void deleteSessions(String accountId, Optional<String> sessionToLeaveOpt) {
        Iterables.partition(StreamSupport.stream(sessionByAccountIdSchema.index().query(new QuerySpec()
                                        .withHashKey(sessionByAccountIdSchema.partitionKey(Map.of(
                                                "accountId", accountId)))
                                        .withRangeKeyCondition(new RangeKeyCondition(sessionByAccountIdSchema.rangeKeyName())
                                                .beginsWith(sessionByAccountIdSchema.rangeValuePartial(Map.of()))))
                                .pages()
                                .spliterator(), false)
                        .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                        .map(sessionByAccountIdSchema::fromItem)
                        .map(AccountSession::getSessionId)
                        .filter(sessionId -> !sessionToLeaveOpt.isPresent() || !sessionToLeaveOpt.get().equals(sessionId))
                        .collect(ImmutableSet.toImmutableSet()), DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(sessionIdsBatch -> {
                    TableWriteItems tableWriteItems = new TableWriteItems(sessionBySessionIdSchema.tableName());
                    sessionIdsBatch.stream()
                            .map(sessionId -> sessionBySessionIdSchema.primaryKey(Map.of(
                                    "sessionId", sessionId)))
                            .forEach(tableWriteItems::addPrimaryKeyToDelete);
                    singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(tableWriteItems));
                });
    }

    private void indexAccount(String accountId) {
        indexAccount(SettableFuture.create(), accountId);
    }

    private void indexAccount(SettableFuture<Void> indexingFuture, String accountId) {
        Optional<Account> accountOpt = getAccount(accountId, true);
        if (!accountOpt.isPresent()) {
            SearchEngine searchEngine = configApp.defaultSearchEngine();
            if (searchEngine.isWriteElastic()) {
                elastic.get().deleteAsync(new DeleteRequest(ACCOUNT_INDEX, accountId),
                        RequestOptions.DEFAULT, ActionListeners.fromFuture(indexingFuture));
            }
            if (searchEngine.isWriteMysql()) {
                mysql.get().delete(JooqAccount.ACCOUNT)
                        .where(JooqAccount.ACCOUNT.ACCOUNTID.eq(accountId))
                        .executeAsync();
            }
        } else {
            indexAccount(indexingFuture, accountOpt.get());
        }
    }

    private void indexAccount(SettableFuture<Void> indexingFuture, Account account) {
        SearchEngine searchEngine = configApp.defaultSearchEngine();
        if (searchEngine.isWriteElastic()) {
            elastic.get().indexAsync(accountToEsIndexRequest(account),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic()
                            ? ActionListeners.fromFuture(indexingFuture)
                            : ActionListeners.logFailure());
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = accountToMysqlQuery(account).executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }
    }

    private Query accountToMysqlQuery(Account account) {
        JooqAccountRecord record = mysql.get().newRecord(JooqAccount.ACCOUNT);
        record.setAccountid(account.getAccountId());
        record.setName(account.getName());
        record.setEmail(account.getEmail());
        record.setStatus(account.getStatus().name());
        record.setPlanid(account.getPlanid());
        record.setCreated(account.getCreated());
        return mysql.get().insertInto(JooqAccount.ACCOUNT, JooqAccount.ACCOUNT.fields())
                .values(record)
                .onDuplicateKeyUpdate()
                .set(record);
    }

    private IndexRequest accountToEsIndexRequest(Account account) {
        return new IndexRequest(ACCOUNT_INDEX)
                .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL)
                .id(account.getAccountId())
                .source(gson.toJson(ImmutableMap.builder()
                        .put("name", account.getName())
                        .put("email", account.getEmail())
                        .put("status", account.getStatus())
                        .put("planid", account.getPlanid())
                        .put("created", account.getCreated().getEpochSecond())
                        .put("projectIds", orNull(account.getProjectIds()))
                        .build()), XContentType.JSON);
    }

    /**
     * One time operation to add AccountEmail's GSI 2 keys
     */
    @Extern
    @VisibleForTesting
    public long upgradeAddGsi2ToAccountEmailSchema() {
        Map<String, AttributeValue> exclusiveStartKey = null;
        long migrated = 0;
        do {
            ScanResult result = dynamo.scan(new ScanRequest()
                    .withLimit(DYNAMO_WRITE_BATCH_MAX_SIZE)
                    .withFilterExpression("#primaryRangeKeyName = :primaryRangeValue AND attribute_not_exists(#gsiRangeKeyName)")
                    .withExpressionAttributeNames(Map.of(
                            "#primaryRangeKeyName", accountIdByEmailSchema.rangeKeyName(),
                            "#gsiRangeKeyName", accountIdShardedSchema.rangeKeyName()))
                    .withExpressionAttributeValues(Map.of(
                            ":primaryRangeValue", new AttributeValue(accountIdByEmailSchema.rangeKey(Map.of()).getValue().toString())))
                    .withTableName(accountIdByEmailSchema.tableName())
                    .withExclusiveStartKey(exclusiveStartKey));
            exclusiveStartKey = result.getLastEvaluatedKey();
            if (!result.getItems().isEmpty()) {
                migrated += result.getItems().size();
                singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(new TableWriteItems(accountIdByEmailSchema.tableName())
                        .withItemsToPut(result.getItems().stream()
                                .map(accountIdByEmailSchema::fromAttrMap)
                                .map(accountIdByEmailSchema::toItem)
                                .collect(ImmutableList.toImmutableList()))));
            }
        } while (exclusiveStartKey != null && !exclusiveStartKey.isEmpty());
        return migrated;
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(AccountStore.class).to(DynamoElasticAccountStore.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                install(ConfigSystem.configModule(ElasticUtil.ConfigSearch.class, Names.named("account")));
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(DynamoElasticAccountStore.class).asEagerSingleton();
            }
        };
    }
}
