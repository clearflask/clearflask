// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.amazonaws.services.dynamodbv2.AmazonDynamoDB;
import com.amazonaws.services.dynamodbv2.document.*;
import com.amazonaws.services.dynamodbv2.document.spec.*;
import com.amazonaws.services.dynamodbv2.model.CancellationReason;
import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.amazonaws.services.dynamodbv2.model.ReturnValue;
import com.amazonaws.services.dynamodbv2.model.TransactWriteItem;
import com.amazonaws.services.dynamodbv2.model.TransactWriteItemsRequest;
import com.amazonaws.services.dynamodbv2.model.TransactionCanceledException;
import com.amazonaws.services.dynamodbv2.model.Update;
import com.google.common.base.Strings;
import com.google.common.base.Suppliers;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.*;
import com.google.common.collect.Sets.SetView;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.gson.Gson;
import com.google.inject.Module;
import com.google.inject.*;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.name.Named;
import com.google.inject.name.Names;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.SearchEngine;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.VoteStore;
import com.smotana.clearflask.store.VoteStore.TransactionAndFundPrevious;
import com.smotana.clearflask.store.VoteStore.VoteValue;
import com.smotana.clearflask.store.elastic.ActionListeners;
import com.smotana.clearflask.store.elastic.ElasticScript;
import com.smotana.clearflask.store.elastic.ElasticUtil;
import com.smotana.clearflask.store.elastic.ElasticUtil.ConfigSearch;
import com.smotana.clearflask.store.mysql.*;
import com.smotana.clearflask.store.mysql.model.tables.JooqIdea;
import com.smotana.clearflask.store.mysql.model.tables.JooqIdeaFunders;
import com.smotana.clearflask.store.mysql.model.tables.JooqIdeaTags;
import com.smotana.clearflask.store.mysql.model.tables.JooqUser;
import com.smotana.clearflask.store.mysql.model.tables.records.JooqIdeaRecord;
import com.smotana.clearflask.store.mysql.model.tables.records.JooqIdeaTagsRecord;
import com.smotana.clearflask.util.*;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.Expression;
import io.dataspray.singletable.*;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.StringUtils;
import org.apache.lucene.search.TotalHits;
import org.elasticsearch.action.admin.indices.delete.DeleteIndexRequest;
import org.elasticsearch.action.bulk.BulkRequest;
import org.elasticsearch.action.delete.DeleteRequest;
import org.elasticsearch.action.index.IndexRequest;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.action.support.IndicesOptions;
import org.elasticsearch.action.support.WriteRequest;
import org.elasticsearch.action.update.UpdateRequest;
import org.elasticsearch.client.RequestOptions;
import org.elasticsearch.client.RestHighLevelClient;
import org.elasticsearch.client.core.CountRequest;
import org.elasticsearch.client.indices.CreateIndexRequest;
import org.elasticsearch.client.indices.GetIndexRequest;
import org.elasticsearch.common.xcontent.XContentType;
import org.elasticsearch.index.query.*;
import org.elasticsearch.index.query.MoreLikeThisQueryBuilder.Item;
import org.elasticsearch.index.query.functionscore.FunctionScoreQueryBuilder;
import org.elasticsearch.index.query.functionscore.RandomScoreFunctionBuilder;
import org.elasticsearch.search.SearchHit;
import org.elasticsearch.search.aggregations.AggregationBuilders;
import org.elasticsearch.search.aggregations.bucket.terms.Terms;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.elasticsearch.search.sort.SortOrder;
import org.jooq.*;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;
import org.jooq.util.mysql.MySQLDataType;
import rx.Observable;

import javax.annotation.Nullable;
import javax.ws.rs.core.Response;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider.DYNAMO_WRITE_BATCH_MAX_SIZE;
import static com.smotana.clearflask.store.mysql.DefaultMysqlProvider.ID_MAX_LENGTH;
import static com.smotana.clearflask.util.ExplicitNull.orNull;
import static org.jooq.SortOrder.DESC;

@Slf4j
@Singleton
public class DynamoElasticIdeaStore extends ManagedService implements IdeaStore {

    public interface Config {
        /**
         * Intended for tests. Force immediate index refresh after write request.
         */
        @DefaultValue("false")
        boolean elasticForceRefresh();

        @DefaultValue("true")
        boolean enableSimilarToIdea();

        @DefaultValue("true")
        boolean enableHistograms();

        @DefaultValue("true")
        boolean enableSearchCache();

        @DefaultValue("PT5M")
        Duration searchCacheExpireAfterWritePeriod();

        Observable<Duration> searchCacheExpireAfterWritePeriodObservable();

        @DefaultValue("PT1M")
        Duration searchCacheExpireAfterAccessPeriod();

        Observable<Duration> searchCacheExpireAfterAccessPeriodObservable();
    }

    public static final String IDEA_INDEX = "idea";
    public static final String IDEA_TAGS_INDEX = "idea_tags";
    public static final String IDEA_FUNDERS_INDEX = "idea_funders";
    private static final int REFUND_ATTEMPTS_MAX = 3;
    private static final int INDEX_TAGS_ATTEMPTS_MAX = 5;
    private static final int INDEX_CONFLICT_RETRIES = 5;
    private static final Pattern RANDOM_CURSOR_PATTERN = Pattern.compile("([a-zA-Z0-9-]{1,64})\\.(.+)");
    private static final int MERGE_ATTEMPTS_MAX = 4;
    private static final long EXP_DECAY_PERIOD_MILLIS = Duration.ofDays(7).toMillis();
    private static final Pattern EXTRACT_GITHUB_ISSUE_FROM_IDEA_ID_MATCHER = Pattern.compile("github-(?<issueNumber>[0-9]+)-(?<issueId>[0-9]+)-(?<repositoryId>[0-9]+)");
    private static final Pattern EXTRACT_GITLAB_ISSUE_FROM_IDEA_ID_MATCHER = Pattern.compile("gitlab-(?<issueIid>[0-9]+)-(?<issueId>[0-9]+)-(?<projectId>[0-9]+)");
    private static final ImmutableSet<String> IMPORTED_IDEA_ID_PREFIXES = ImmutableSet.of("github-", "gitlab-", "jira-", "slack-");

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    @Named("idea")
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
    private VoteStore voteStore;
    @Inject
    private UserStore userStore;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private Sanitizer sanitizer;
    @Inject
    private Provider<DSLContext> mysql;
    @Inject
    private MysqlUtil mysqlUtil;

    private TableSchema<IdeaModel> ideaSchema;
    private IndexSchema<IdeaModel> ideaByProjectIdSchema;
    private TableSchema<ImportedIdeaDeleted> importedIdeaDeletedSchema;
    private IndexSchema<ImportedIdeaDeleted> importedIdeaDeletedByProjectIdSchema;
    private ExpDecayScore expDecayScoreWeek;
    private Cache<IdeaSearchKey, SearchResponse> ideaSearchCache;

    @Inject
    private void setup() {
        ideaSchema = singleTable.parseTableSchema(IdeaModel.class);
        ideaByProjectIdSchema = singleTable.parseGlobalSecondaryIndexSchema(2, IdeaModel.class);
        importedIdeaDeletedSchema = singleTable.parseTableSchema(ImportedIdeaDeleted.class);
        importedIdeaDeletedByProjectIdSchema = singleTable.parseGlobalSecondaryIndexSchema(2, ImportedIdeaDeleted.class);

        expDecayScoreWeek = new ExpDecayScore(EXP_DECAY_PERIOD_MILLIS);

        Stream.of(config.searchCacheExpireAfterAccessPeriodObservable(),
                        config.searchCacheExpireAfterWritePeriodObservable())
                .forEach(o -> o.subscribe(v -> setupIdeaSearchCache()));
        setupIdeaSearchCache();
    }

    private void setupIdeaSearchCache() {
        ideaSearchCache = CacheBuilder.newBuilder()
                .expireAfterWrite(config.searchCacheExpireAfterWritePeriod())
                .expireAfterAccess(config.searchCacheExpireAfterAccessPeriod())
                .weakValues()
                .build();
    }

    @Override
    protected ImmutableSet<Class> serviceDependencies() {
        return ImmutableSet.of(DefaultMysqlProvider.class, DynamoElasticUserStore.class);
    }

    @Override
    protected void serviceStart() throws Exception {
        if (configApp.createIndexesOnStartup() && configApp.defaultSearchEngine().isWriteMysql()) {
            createIndexMysql();
        }
    }

    @Extern
    @Override
    public Optional<GitHubIssueMetadata> extractGitHubIssueFromIdeaId(String ideaId) {
        Matcher matcher = EXTRACT_GITHUB_ISSUE_FROM_IDEA_ID_MATCHER.matcher(ideaId);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        return Optional.of(new GitHubIssueMetadata(
                Long.parseLong(matcher.group("issueNumber")),
                Long.parseLong(matcher.group("issueId")),
                Long.parseLong(matcher.group("repositoryId"))));
    }

    @Extern
    @Override
    public Optional<GitLabIssueMetadata> extractGitLabIssueFromIdeaId(String ideaId) {
        Matcher matcher = EXTRACT_GITLAB_ISSUE_FROM_IDEA_ID_MATCHER.matcher(ideaId);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        return Optional.of(new GitLabIssueMetadata(
                Long.parseLong(matcher.group("issueIid")),
                Long.parseLong(matcher.group("issueId")),
                Long.parseLong(matcher.group("projectId"))));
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

    public void createIndexMysql() {
        log.info("Creating Mysql table {}", IDEA_INDEX);
        //noinspection removal
        mysql.get().createTableIfNotExists(IDEA_INDEX)
                .column("projectId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("postId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("authorUserId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("authorName", SQLDataType.VARCHAR(255))
                .column("authorIsMod", SQLDataType.BOOLEAN)
                .column("created", MoreSQLDataType.DATETIME(6).notNull())
                .column("lastActivity", MoreSQLDataType.DATETIME_AUTO_UPDATE(6).notNull())
                .column("title", MySQLDataType.TEXT.notNull())
                .column("description", MySQLDataType.MEDIUMTEXT)
                .column("response", MySQLDataType.MEDIUMTEXT)
                .column("responseAuthorUserId", SQLDataType.VARCHAR(255))
                .column("responseAuthorName", SQLDataType.VARCHAR(255))
                .column("categoryId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("statusId", SQLDataType.VARCHAR(ID_MAX_LENGTH))
                .column("commentCount", SQLDataType.BIGINT)
                .column("childCommentCount", SQLDataType.BIGINT)
                .column("funded", SQLDataType.BIGINT)
                .column("fundGoal", SQLDataType.BIGINT)
                .column("fundersCount", SQLDataType.BIGINT)
                .column("voteValue", SQLDataType.BIGINT)
                .column("votersCount", SQLDataType.BIGINT)
                .column("expressionsValue", SQLDataType.DOUBLE)
                .column("trendScore", SQLDataType.DOUBLE)
                .column("mergedToPostId", SQLDataType.VARCHAR(ID_MAX_LENGTH))
                .column("order", SQLDataType.DOUBLE)
                .column("visibility", SQLDataType.VARCHAR(20))
                .primaryKey("projectId", "postId")
                .execute();
        mysqlUtil.createIndexIfNotExists(mysql.get().createIndex().on(JooqIdea.IDEA, JooqIdea.IDEA.PROJECTID));
        mysqlUtil.createIndexIfNotExists(mysql.get().createIndex().on(JooqIdea.IDEA, JooqIdea.IDEA.AUTHORUSERID));
        mysqlUtil.createIndexIfNotExists(mysql.get().createIndex().on(JooqIdea.IDEA, JooqIdea.IDEA.CATEGORYID));
        mysqlUtil.createIndexIfNotExists(mysql.get().createIndex().on(JooqIdea.IDEA, JooqIdea.IDEA.STATUSID));
        mysqlUtil.createIndexIfNotExists(mysql.get().createIndex().on(JooqIdea.IDEA, JooqIdea.IDEA.CREATED));
        mysqlUtil.createIndexIfNotExists(mysql.get().createIndex().on(JooqIdea.IDEA, JooqIdea.IDEA.LASTACTIVITY));
        mysqlUtil.createIndexIfNotExists(mysql.get().createIndex().on(JooqIdea.IDEA, JooqIdea.IDEA.MERGEDTOPOSTID));
        mysql.get().createTableIfNotExists(IDEA_TAGS_INDEX)
                .column("projectId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("postId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("tagId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .primaryKey("projectId", "postId", "tagId")
                .constraints(DSL.foreignKey(JooqIdeaTags.IDEA_TAGS.PROJECTID, JooqIdeaTags.IDEA_TAGS.POSTID)
                        .references(JooqIdea.IDEA, JooqIdea.IDEA.PROJECTID, JooqIdea.IDEA.POSTID)
                        .onDeleteCascade())
                .execute();
        mysql.get().createTableIfNotExists(IDEA_FUNDERS_INDEX)
                .column("projectId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("postId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("funderUserId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .primaryKey("projectId", "postId", "funderUserId")
                .constraint(DSL.foreignKey(JooqIdeaFunders.IDEA_FUNDERS.PROJECTID, JooqIdeaFunders.IDEA_FUNDERS.POSTID)
                        .references(JooqIdea.IDEA, JooqIdea.IDEA.PROJECTID, JooqIdea.IDEA.POSTID)
                        .onDeleteCascade())
                .constraint(DSL.foreignKey(JooqIdeaFunders.IDEA_FUNDERS.PROJECTID, JooqIdeaFunders.IDEA_FUNDERS.FUNDERUSERID)
                        .references(JooqUser.USER, JooqUser.USER.PROJECTID, JooqUser.USER.USERID)
                        .onDeleteCascade())
                .execute();
    }

    @Extern
    public ListenableFuture<Void> createIndexElasticSearch(String projectId) {
        SettableFuture<Void> indexingFuture = SettableFuture.create();
        elastic.get().indices().createAsync(new CreateIndexRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId)).mapping(gson.toJson(ImmutableMap.of(
                        "dynamic", "false",
                        "properties", ImmutableMap.builder()
                                .put("authorUserId", ImmutableMap.of(
                                        "type", "keyword"))
                                .put("authorName", ImmutableMap.of(
                                        "type", "keyword"))
                                .put("authorIsMod", ImmutableMap.of(
                                        "type", "boolean"))
                                .put("created", ImmutableMap.of(
                                        "type", "date",
                                        "format", "epoch_second"))
                                .put("lastActivity", ImmutableMap.of(
                                        "type", "date",
                                        "format", "epoch_second"))
                                .put("title", ImmutableMap.of(
                                        "type", "text",
                                        "index_prefixes", ImmutableMap.of()))
                                .put("description", ImmutableMap.of(
                                        "type", "text",
                                        "index_prefixes", ImmutableMap.of()))
                                .put("response", ImmutableMap.of(
                                        "type", "text",
                                        "index_prefixes", ImmutableMap.of()))
                                .put("responseAuthorUserId", ImmutableMap.of(
                                        "type", "keyword"))
                                .put("responseAuthorName", ImmutableMap.of(
                                        "type", "keyword"))
                                .put("categoryId", ImmutableMap.of(
                                        "type", "keyword"))
                                .put("statusId", ImmutableMap.of(
                                        "type", "keyword"))
                                .put("tagIds", ImmutableMap.of(
                                        "type", "keyword"))
                                .put("commentCount", ImmutableMap.of(
                                        "type", "long"))
                                .put("childCommentCount", ImmutableMap.of(
                                        "type", "long"))
                                .put("funded", ImmutableMap.of(
                                        "type", "double"))
                                .put("fundGoal", ImmutableMap.of(
                                        "type", "double"))
                                .put("fundersCount", ImmutableMap.of(
                                        "type", "long"))
                                .put("funderUserIds", ImmutableMap.of(
                                        "type", "keyword"))
                                .put("voteValue", ImmutableMap.of(
                                        "type", "long"))
                                .put("votersCount", ImmutableMap.of(
                                        "type", "long"))
                                .put("expressionsValue", ImmutableMap.of(
                                        "type", "double"))
                                .put("expressions", ImmutableMap.of(
                                        "type", "keyword"))
                                .put("trendScore", ImmutableMap.of(
                                        "type", "double"))
                                .put("mergedToPostId", ImmutableMap.of(
                                        "type", "keyword"))
                                .put("order", ImmutableMap.of(
                                        "type", "double"))
                                .put("visibility", ImmutableMap.of(
                                        "type", "keyword"))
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
                    new GetIndexRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId)),
                    RequestOptions.DEFAULT);
            if (indexAlreadyExists && deleteExistingIndex) {
                elastic.get().indices().delete(
                        new DeleteIndexRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId)),
                        RequestOptions.DEFAULT);
            }
            if (!indexAlreadyExists || deleteExistingIndex) {
                createIndex(projectId).get();
            }
        }
        if (repopulateMysql && deleteExistingIndex) {
            mysql.get().deleteFrom(JooqIdea.IDEA)
                    .where(JooqIdea.IDEA.PROJECTID.eq(projectId))
                    .execute();
        }

        StreamSupport.stream(ideaByProjectIdSchema.index().query(new QuerySpec()
                                .withHashKey(ideaByProjectIdSchema.partitionKey(Map.of(
                                        "projectId", projectId)))
                                .withRangeKeyCondition(new RangeKeyCondition(ideaByProjectIdSchema.rangeKeyName())
                                        .beginsWith(ideaByProjectIdSchema.rangeValuePartial(Map.of()))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(ideaByProjectIdSchema::fromItem)
                .filter(idea -> projectId.equals(idea.getProjectId()))
                .forEach(idea -> {
                    ImmutableSet<String> funderUserIds = getFunderUserIds(idea, ImmutableSet.of());
                    if (repopulateElasticSearch) {
                        try {
                            elastic.get().update(ideaToEsUpdateRequest(idea, funderUserIds), RequestOptions.DEFAULT);
                        } catch (IOException ex) {
                            if (LogUtil.rateLimitAllowLog("dynamoelsaticideastore-reindex-failure")) {
                                log.warn("Failed to re-index idea {}", idea.getIdeaId(), ex);
                            }
                        }
                    }
                    if (repopulateMysql) {
                        ideaToMysqlRecords(idea, funderUserIds).fetchMany();
                    }
                });
    }

    @Override
    public IdeaAndIndexingFuture createIdeaAndUpvote(IdeaModel idea) {
        voteStore.vote(idea.getProjectId(), idea.getAuthorUserId(), idea.getIdeaId(), VoteValue.Upvote);

        IdeaModel ideaUpvoted = idea.toBuilder()
                .voteValue(idea.getVoteValue() == null ? 1 : idea.getVoteValue() + 1)
                .votersCount(idea.getVotersCount() == null ? 1 : idea.getVotersCount() + 1)
                .trendScore(expDecayScoreWeek.updateScore(
                        idea.getTrendScore() == null ? 0 : idea.getTrendScore(),
                        System.currentTimeMillis()))
                .build();

        // No need to update bloom filter, it is assumed own ideas are always upvoted

        ListenableFuture<Void> indexingFuture = this.createIdea(ideaUpvoted);

        return new IdeaAndIndexingFuture(ideaUpvoted, indexingFuture);
    }

    @Override
    public ListenableFuture<Void> createIdea(IdeaModel idea) {
        try {
            ideaSchema.table().putItem(new PutItemSpec()
                    .withItem(ideaSchema.toItem(idea))
                    .withConditionExpression("attribute_not_exists(#partitionKey)")
                    .withNameMap(Map.of("#partitionKey", ideaSchema.partitionKeyName())));
        } catch (ConditionalCheckFailedException ex) {
            throw new ApiException(Response.Status.CONFLICT, "Similar title already exists, please choose another.", ex);
        }

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        indexIdea(indexingFuture, idea);

        return indexingFuture;
    }

    /**
     * Funders are not part of the post itself.
     *
     * @param fundersMoved Funders just moved here by a merge, may not be listed by the store yet
     */
    private ImmutableSet<String> getFunderUserIds(IdeaModel idea, ImmutableSet<String> fundersMoved) {
        if (idea.getFunded() == null || idea.getFunded() <= 0L) {
            return fundersMoved;
        }
        ImmutableSet.Builder<String> funderUserIds = ImmutableSet.<String>builder().addAll(fundersMoved);
        Optional<String> cursorOpt = Optional.empty();
        do {
            VoteStore.ListResponse<VoteStore.FundModel> funds = voteStore.fundListByTarget(idea.getProjectId(), idea.getIdeaId(), cursorOpt);
            funds.getItems().stream()
                    .map(VoteStore.FundModel::getUserId)
                    .forEach(funderUserIds::add);
            cursorOpt = funds.getCursorOpt();
        } while (cursorOpt.isPresent());
        return funderUserIds.build();
    }

    private Queries ideaToMysqlRecords(IdeaModel idea, ImmutableSet<String> funderUserIds) {
        JooqIdeaRecord ideaRecord = JooqIdea.IDEA.newRecord();
        ideaRecord.setProjectid(idea.getProjectId());
        ideaRecord.setPostid(idea.getIdeaId());
        ideaRecord.setAuthoruserid(MysqlUtil.toAuthorUserId(idea.getAuthorUserId()));
        ideaRecord.setAuthorname(idea.getAuthorName());
        ideaRecord.setAuthorismod(idea.getAuthorIsMod());
        ideaRecord.setCreated(idea.getCreated());
        ideaRecord.setLastactivity(idea.getCreated());
        ideaRecord.setTitle(idea.getTitle());
        ideaRecord.setDescription(idea.getDescriptionAsText(sanitizer));
        ideaRecord.setResponse(idea.getResponseAsText(sanitizer));
        ideaRecord.setResponseauthoruserid(idea.getResponseAuthorUserId());
        ideaRecord.setResponseauthorname(idea.getResponseAuthorName());
        ideaRecord.setCategoryid(idea.getCategoryId());
        ideaRecord.setStatusid(idea.getStatusId());
        ideaRecord.setCommentcount(idea.getCommentCount());
        ideaRecord.setChildcommentcount(idea.getChildCommentCount());
        ideaRecord.setFunded(idea.getFunded());
        ideaRecord.setVotevalue(idea.getVoteValue());
        ideaRecord.setVoterscount(idea.getVotersCount());
        ideaRecord.setExpressionsvalue(idea.getExpressionsValue());
        ideaRecord.setTrendscore(idea.getTrendScore());
        ideaRecord.setMergedtopostid(idea.getMergedToPostId());
        ideaRecord.setOrder(idea.getOrder());
        ideaRecord.setVisibility(idea.getVisibility() == null ? null : idea.getVisibility().name());

        InsertValuesStepN<JooqIdeaRecord> ideaInsert = mysql.get().insertInto(JooqIdea.IDEA, JooqIdea.IDEA.fields())
                .values(ideaRecord);
        // The post only holds the initial score, the current one is maintained in the index
        ideaRecord.changed(JooqIdea.IDEA.TRENDSCORE, false);
        List<Query> queries = Lists.newArrayList(ideaInsert
                .onDuplicateKeyUpdate()
                .set(ideaRecord));
        queries.add(staleTagsToMysqlDelete(idea.getProjectId(), idea.getIdeaId(), idea.getTagIds()));
        if (!idea.getTagIds().isEmpty()) {
            queries.add(tagsToMysqlInsert(idea.getProjectId(), idea.getIdeaId(), idea.getTagIds()));
        }
        funderUserIds.stream()
                .map(funderUserId -> funderToMysqlInsert(idea.getProjectId(), idea.getIdeaId(), funderUserId))
                .forEach(queries::add);
        return mysql.get().queries(queries);
    }

    private Query staleTagsToMysqlDelete(String projectId, String ideaId, ImmutableSet<String> tagIds) {
        return mysql.get().deleteFrom(JooqIdeaTags.IDEA_TAGS)
                .where(JooqIdeaTags.IDEA_TAGS.PROJECTID.eq(projectId)
                        .and(JooqIdeaTags.IDEA_TAGS.POSTID.eq(ideaId))
                        .and(JooqIdeaTags.IDEA_TAGS.TAGID.notIn(tagIds)));
    }

    private CompletionStage<Void> indexTagsMysql(String projectId, String ideaId) {
        return indexTagsMysql(projectId, ideaId, INDEX_TAGS_ATTEMPTS_MAX);
    }

    /**
     * Edits of the same post are indexed one after another, each with the latest tags.
     */
    private CompletionStage<Void> indexTagsMysql(String projectId, String ideaId, int attemptsLeft) {
        return mysql.get().transactionAsync(configuration -> {
            DSLContext transaction = DSL.using(configuration);
            transaction.select(JooqIdea.IDEA.POSTID)
                    .from(JooqIdea.IDEA)
                    .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                            .and(JooqIdea.IDEA.POSTID.eq(ideaId)))
                    .forUpdate()
                    .fetch();
            ImmutableSet<String> tagIds = findIdeaConsistent(projectId, ideaId)
                    .map(IdeaModel::getTagIds)
                    .orElse(ImmutableSet.of());
            // Deleting a range would also lock the gap around it and block tags of other posts
            Set<String> staleTagIds = Sets.difference(
                    transaction.select(JooqIdeaTags.IDEA_TAGS.TAGID)
                            .from(JooqIdeaTags.IDEA_TAGS)
                            .where(JooqIdeaTags.IDEA_TAGS.PROJECTID.eq(projectId)
                                    .and(JooqIdeaTags.IDEA_TAGS.POSTID.eq(ideaId)))
                            .fetchSet(JooqIdeaTags.IDEA_TAGS.TAGID),
                    tagIds);
            if (!staleTagIds.isEmpty()) {
                transaction.deleteFrom(JooqIdeaTags.IDEA_TAGS)
                        .where(JooqIdeaTags.IDEA_TAGS.PROJECTID.eq(projectId)
                                .and(JooqIdeaTags.IDEA_TAGS.POSTID.eq(ideaId))
                                .and(JooqIdeaTags.IDEA_TAGS.TAGID.in(staleTagIds)))
                        .execute();
            }
            if (!tagIds.isEmpty()) {
                transaction.execute(tagsToMysqlInsert(projectId, ideaId, tagIds));
            }
        }).handle((result, ex) -> {
            if (ex == null) {
                return CompletableFuture.<Void>completedFuture(null);
            }
            if (attemptsLeft > 1 && mysqlUtil.isDeadlock(ex)) {
                return indexTagsMysql(projectId, ideaId, attemptsLeft - 1);
            }
            return CompletableFuture.<Void>failedFuture(ex);
        }).thenCompose(Function.identity());
    }

    private Query tagsToMysqlInsert(String projectId, String ideaId, ImmutableSet<String> tagIds) {
        InsertValuesStep3<JooqIdeaTagsRecord, String, String, String> tagsInsert = mysql.get().insertInto(JooqIdeaTags.IDEA_TAGS,
                JooqIdeaTags.IDEA_TAGS.PROJECTID, JooqIdeaTags.IDEA_TAGS.POSTID, JooqIdeaTags.IDEA_TAGS.TAGID);
        for (String tagId : tagIds) {
            tagsInsert = tagsInsert.values(projectId, ideaId, tagId);
        }
        return tagsInsert
                .onDuplicateKeyUpdate()
                .set(JooqIdeaTags.IDEA_TAGS.TAGID, JooqIdeaTags.IDEA_TAGS.TAGID);
    }

    /**
     * If changed, also change in {@link ExpDecayScore} and exp-decay.painless.
     * <p>
     * Not a custom function: an existing one cannot be replaced, as the database user may not be allowed to. The one
     * created by earlier versions, exp_decay, never adds up votes, because MySQL rounds a division of integers to four
     * decimals.
     */
    private static Field<Double> trendScoreNextMysql(long timeInMillis) {
        Field<Double> prevScore = DSL.coalesce(JooqIdea.IDEA.TRENDSCORE, DSL.inline(0d));
        Field<Double> timeScore = DSL.inline((double) timeInMillis / EXP_DECAY_PERIOD_MILLIS);
        return DSL.greatest(prevScore, timeScore)
                .plus(DSL.ln(DSL.exp(DSL.abs(prevScore.minus(timeScore)).neg()).plus(DSL.inline(1d))).coerce(SQLDataType.DOUBLE));
    }

    private static Field<Double> trendScoreNextMysql() {
        return trendScoreNextMysql(System.currentTimeMillis());
    }

    private Query funderToMysqlInsert(String projectId, String ideaId, String userId) {
        return mysql.get().insertInto(JooqIdeaFunders.IDEA_FUNDERS, JooqIdeaFunders.IDEA_FUNDERS.fields())
                .values(projectId, ideaId, userId)
                .onDuplicateKeyIgnore();
    }

    private IndexRequest ideaToEsIndexRequest(IdeaModel idea, ImmutableSet<String> funderUserIds) {
        IndexRequest req = new IndexRequest(elasticUtil.getIndexName(IDEA_INDEX, idea.getProjectId()))
                .id(idea.getIdeaId())
                .source(gson.toJson(ImmutableMap.builder()
                        .put("authorUserId", idea.getAuthorUserId())
                        .put("authorName", orNull(idea.getAuthorName()))
                        .put("authorIsMod", orNull(idea.getAuthorIsMod()))
                        .put("created", idea.getCreated().getEpochSecond())
                        .put("lastActivity", idea.getCreated().getEpochSecond())
                        .put("title", idea.getTitle())
                        .put("description", orNull(idea.getDescriptionAsText(sanitizer)))
                        .put("response", orNull(idea.getResponseAsText(sanitizer)))
                        .put("responseAuthorUserId", orNull(idea.getResponseAuthorUserId()))
                        .put("responseAuthorName", orNull(idea.getResponseAuthorName()))
                        .put("categoryId", idea.getCategoryId())
                        .put("statusId", orNull(idea.getStatusId()))
                        .put("tagIds", idea.getTagIds())
                        .put("commentCount", idea.getCommentCount())
                        .put("childCommentCount", idea.getCommentCount())
                        .put("funded", orNull(idea.getFunded()))
                        .put("fundGoal", orNull(idea.getFundGoal()))
                        .put("fundersCount", orNull(idea.getFundersCount()))
                        .put("funderUserIds", funderUserIds)
                        .put("voteValue", orNull(idea.getVoteValue()))
                        .put("votersCount", orNull(idea.getVotersCount()))
                        .put("expressionsValue", orNull(idea.getExpressionsValue()))
                        .put("expressions", idea.getExpressions() == null ? ExplicitNull.get() : idea.getExpressions().keySet())
                        .put("trendScore", orNull(idea.getTrendScore()))
                        .put("mergedToPostId", orNull(idea.getMergedToPostId()))
                        // In dynamo this is empty unless explicitly set.
                        // In ES it is always populated for sorting as it is
                        // not easy to fallback to a value of created unless
                        // script sorting is used.
                        .put("order", idea.getOrderOrDefault())
                        .put("visibility", orNull(idea.getVisibility() == null ? null : idea.getVisibility().name()))
                        .build()), XContentType.JSON);
        return req;
    }

    /**
     * The post only holds the initial trend score, the current one is maintained in the index and is left alone.
     */
    private UpdateRequest ideaToEsUpdateRequest(IdeaModel idea, ImmutableSet<String> funderUserIds) {
        IndexRequest indexRequest = ideaToEsIndexRequest(idea, funderUserIds);
        Map<String, Object> indexUpdates = indexRequest.sourceAsMap();
        indexUpdates.remove("trendScore");
        return new UpdateRequest(indexRequest.index(), indexRequest.id())
                .doc(indexUpdates)
                .upsert(indexRequest)
                .retryOnConflict(INDEX_CONFLICT_RETRIES);
    }

    @Override
    public ListenableFuture<List<Void>> createIdeas(String projectId, Iterable<IdeaModel> ideas) {
        ArrayList<ListenableFuture<Void>> indexingFutures = Lists.newArrayList();
        Iterables.partition(ideas, DYNAMO_WRITE_BATCH_MAX_SIZE).forEach(ideasBatch -> {
            checkState(ideasBatch.stream().map(IdeaModel::getProjectId).allMatch(projectId::equals));
            singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(new TableWriteItems(ideaSchema.tableName())
                    .withItemsToPut(ideasBatch.stream()
                            .map(ideaSchema::toItem)
                            .collect(ImmutableList.toImmutableList()))));

            SettableFuture<Void> indexingFuture = SettableFuture.create();
            SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
            if (searchEngine.isWriteElastic()) {
                elastic.get().bulkAsync(new BulkRequest()
                                .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL)
                                .add(ideasBatch.stream()
                                        .map(idea -> ideaToEsIndexRequest(idea, getFunderUserIds(idea, ImmutableSet.of())))
                                        .collect(ImmutableList.toImmutableList())),
                        RequestOptions.DEFAULT,
                        searchEngine.isReadElastic() ? ActionListeners.fromFuture(indexingFuture)
                                : ActionListeners.logFailure());
            }
            if (searchEngine.isWriteMysql()) {
                List<CompletionStage<?>> completionStages = ideasBatch.stream()
                        .map(idea -> ideaToMysqlRecords(idea, getFunderUserIds(idea, ImmutableSet.of())))
                        .map(mysqlUtil::sequentialBatch)
                        .collect(Collectors.toList());
                if (searchEngine.isReadMysql()) {
                    CompletionStageUtil.toSettableFuture(indexingFuture, completionStages);
                } else {
                    CompletionStageUtil.logFailure(completionStages);
                }
            }
            indexingFutures.add(indexingFuture);
        });
        return Futures.allAsList(indexingFutures);
    }

    @Extern
    @Override
    public Optional<IdeaModel> getIdea(String projectId, String ideaId) {
        return parseIdea(ideaSchema.table().getItem(new GetItemSpec()
                        .withPrimaryKey(ideaSchema.primaryKey(Map.of(
                                "projectId", projectId,
                                "ideaId", ideaId)))))
                .map(this::upgradeExpressionsProperty);
    }

    /**
     * A write racing with deletion may have left behind a row with nothing but counters, which counts as deleted.
     */
    private Optional<IdeaModel> parseIdea(@Nullable com.amazonaws.services.dynamodbv2.document.Item item) {
        return Optional.ofNullable(item)
                .filter(i -> i.isPresent("authorUserId"))
                .map(ideaSchema::fromItem);
    }

    @Override
    public ImmutableMap<String, IdeaModel> getIdeas(String projectId, ImmutableCollection<String> ideaIds) {
        if (ideaIds.isEmpty()) {
            return ImmutableMap.of();
        }
        return singleTable.retryUnprocessed(dynamoDoc.batchGetItem(new TableKeysAndAttributes(ideaSchema.tableName()).withPrimaryKeys(ideaIds.stream()
                        .distinct()
                        .map(ideaId -> ideaSchema.primaryKey(Map.of(
                                "projectId", projectId,
                                "ideaId", ideaId)))
                        .toArray(PrimaryKey[]::new))))
                .map(this::parseIdea)
                .flatMap(Optional::stream)
                .map(this::upgradeExpressionsProperty)
                .collect(ImmutableMap.toImmutableMap(
                        IdeaModel::getIdeaId,
                        i -> i));
    }

    @Override
    public LinkResponse linkIdeas(String projectId, String ideaId, String parentIdeaId, boolean undo, BiFunction<String, String, Double> categoryExpressionToWeightMapper) {
        ConnectResponse connectResponse = connectIdeas(projectId, ideaId, parentIdeaId, false, undo, categoryExpressionToWeightMapper);
        return new LinkResponse(connectResponse.idea, connectResponse.parentIdea);
    }

    @Override
    public MergeResponse mergeIdeas(String projectId, String ideaId, String parentIdeaId, boolean undo, BiFunction<String, String, Double> categoryExpressionToWeightMapper) {
        ConnectResponse connectResponse = connectIdeas(projectId, ideaId, parentIdeaId, true, undo, categoryExpressionToWeightMapper);

        // Update search index for merged idea (mergedToPostId field, and visibility which may be changed by an undo)
        String visibility = connectResponse.getIdea().getVisibility() == null ? null : connectResponse.getIdea().getVisibility().name();
        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            ImmutableMap.Builder<Object, Object> updates = ImmutableMap.builder();
            updates.put("mergedToPostId", orNull(connectResponse.getIdea().getMergedToPostId()));
            updates.put("funded", orNull(connectResponse.getIdea().getFunded()));
            updates.put("fundersCount", orNull(connectResponse.getIdea().getFundersCount()));
            if (!undo) {
                updates.put("funderUserIds", ImmutableSet.of());
            } else {
                updates.put("visibility", orNull(visibility));
            }
            elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId), ideaId)
                            .doc(gson.toJson(updates.build()), XContentType.JSON)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexIdea(f, connectResponse.getIdea()))
                            : ActionListeners.onFailureRetry(() -> indexIdea(connectResponse.getIdea())));
            // Also re-index parent idea to update votes, expressions, funding, trend score
            indexIdea(SettableFuture.create(), connectResponse.getParentIdea(), connectResponse.getFundersMoved());
        }
        if (searchEngine.isWriteMysql()) {
            List<CompletionStage<?>> completionStages = Lists.newArrayList();
            completionStages.add(mysql.get().update(JooqIdea.IDEA)
                    .set(JooqIdea.IDEA.MERGEDTOPOSTID, connectResponse.getIdea().getMergedToPostId())
                    .set(JooqIdea.IDEA.FUNDED, connectResponse.getIdea().getFunded())
                    .set(JooqIdea.IDEA.FUNDERSCOUNT, connectResponse.getIdea().getFundersCount())
                    .set(JooqIdea.IDEA.VISIBILITY, visibility)
                    .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                            .and(JooqIdea.IDEA.POSTID.eq(ideaId)))
                    .executeAsync());
            if (!undo) {
                completionStages.add(mysql.get().deleteFrom(JooqIdeaFunders.IDEA_FUNDERS)
                        .where(JooqIdeaFunders.IDEA_FUNDERS.PROJECTID.eq(projectId)
                                .and(JooqIdeaFunders.IDEA_FUNDERS.POSTID.eq(ideaId)))
                        .executeAsync());
            }
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStages);
            } else {
                CompletionStageUtil.logFailure(completionStages);
            }
            if (undo) {
                // May be missing, posts used to be dropped from the index while merged
                indexIdea(connectResponse.getIdea());
            }
            // Also re-index parent idea in MySQL to update votes, expressions, funding
            indexIdea(SettableFuture.create(), connectResponse.getParentIdea(), connectResponse.getFundersMoved());
        }

        return new MergeResponse(connectResponse.idea, connectResponse.parentIdea, indexingFuture);
    }

    private ConnectResponse connectIdeas(String projectId, String ideaId, String parentIdeaId, boolean merge, boolean undo, BiFunction<String, String, Double> categoryExpressionToWeightMapper) {
        if (ideaId.equals(parentIdeaId)) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Cannot connect to itself");
        }
        ImmutableMap<String, IdeaModel> ideas = getIdeas(projectId, ImmutableSet.of(ideaId, parentIdeaId));
        IdeaModel idea = ideas.get(ideaId);
        IdeaModel parentIdea = ideas.get(parentIdeaId);
        if (merge && undo && idea != null && parentIdea == null
                && parentIdeaId.equals(idea.getMergedToPostId())
                && !ideaExistsConsistent(projectId, parentIdeaId)) {
            // Parent was deleted without releasing this post, there is nothing to move back
            // Unknown whether it was private, comments made since the merge are only revealed by an explicit choice
            IdeaModel ideaReleased = releaseMergedIdea(projectId, ideaId, parentIdeaId, true);
            return new ConnectResponse(ideaReleased, ideaReleased, ImmutableSet.of());
        }
        if (idea == null || parentIdea == null) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Does not exist");
        }

        // 1. Update link/merge between posts. This must succeed before moving anything as it ensures
        // both posts are in a valid state and settles concurrent merges.
        ExpressionBuilder ideaExpressionBuilder = ideaSchema.expressionBuilder()
                .conditionExists();
        ExpressionBuilder parentIdeaExpressionBuilder = ideaSchema.expressionBuilder()
                .conditionExists();
        if (merge) {
            if (!undo) {
                if (!Strings.isNullOrEmpty(idea.getMergedToPostId())) {
                    throw new ApiException(Response.Status.BAD_REQUEST, "Cannot merge a post that's already merged");
                }
                ideaExpressionBuilder.conditionFieldNotExists("mergedToPostId");
                ideaExpressionBuilder.set("mergedToPostId", parentIdeaId);
                ideaExpressionBuilder.set("mergedToPostTime", Instant.now());

                if (!Strings.isNullOrEmpty(parentIdea.getMergedToPostId())) {
                    throw new ApiException(Response.Status.BAD_REQUEST, "Cannot merge into a post that's already merged");
                }
                Set<String> parentExpressions = getExpressionsInUse(parentIdea);
                Set<String> mergedExpressions = Sets.union(parentExpressions, getExpressionsInUse(idea));
                if (mergedExpressions.size() > EXPRESSIONS_PER_IDEA_MAX && mergedExpressions.size() > parentExpressions.size()) {
                    throw new ApiException(Response.Status.BAD_REQUEST, "Too many different expressions");
                }
                parentIdeaExpressionBuilder.conditionFieldNotExists("mergedToPostId");
                parentIdeaExpressionBuilder.add("mergedPostIds", ImmutableSet.of(idea.getIdeaId()));
            } else {
                if (!parentIdeaId.equals(idea.getMergedToPostId())) {
                    throw new ApiException(Response.Status.BAD_REQUEST, "Cannot undo a merge that's not merged");
                }
                ideaExpressionBuilder.conditionFieldEquals("mergedToPostId", parentIdeaId);
                ideaExpressionBuilder.remove("mergedToPostId");
                ideaExpressionBuilder.remove("mergedToPostTime");
                lowerFundsToStored(idea, ideaExpressionBuilder);
                if (isHiddenFromPublic(parentIdea)) {
                    // Comments made since the merge were written inside the parent
                    ideaExpressionBuilder.set("visibility", IdeaVisibility.PRIVATE);
                }

                if (!Strings.isNullOrEmpty(parentIdea.getMergedToPostId())) {
                    throw new ApiException(Response.Status.BAD_REQUEST, "Cannot undo a merge from a post that's already merged");
                }
                parentIdeaExpressionBuilder.conditionFieldNotExists("mergedToPostId");
                parentIdeaExpressionBuilder.delete("mergedPostIds", ImmutableSet.of(idea.getIdeaId()));
            }
        } else {
            if (!Strings.isNullOrEmpty(idea.getMergedToPostId())) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Cannot link a post that's already merged");
            }
            ideaExpressionBuilder.conditionFieldNotExists("mergedToPostId");
            if (!Strings.isNullOrEmpty(parentIdea.getMergedToPostId())) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Cannot link to a post that's already merged");
            }
            parentIdeaExpressionBuilder.conditionFieldNotExists("mergedToPostId");
            if (!undo) {
                ideaExpressionBuilder.add("linkedToPostIds", ImmutableSet.of(parentIdeaId));
                parentIdeaExpressionBuilder.add("linkedFromPostIds", ImmutableSet.of(ideaId));
            } else {
                ideaExpressionBuilder.delete("linkedToPostIds", ImmutableSet.of(parentIdeaId));
                parentIdeaExpressionBuilder.delete("linkedFromPostIds", ImmutableSet.of(ideaId));
            }
        }

        try {
            dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(
                    toTransactUpdate(projectId, ideaId, ideaExpressionBuilder.build()),
                    toTransactUpdate(projectId, parentIdeaId, parentIdeaExpressionBuilder.build())));
        } catch (TransactionCanceledException ex) {
            if (ex.getCancellationReasons().stream().map(CancellationReason::getCode)
                    .anyMatch(code -> "ConditionalCheckFailed".equals(code) || "TransactionConflict".equals(code))) {
                throw new ApiException(Response.Status.CONFLICT, "Post was changed at the same time, please try again", ex);
            }
            throw ex;
        }

        // Filled as funds are moved, also needed if the merge fails half way
        ImmutableSet.Builder<String> fundersMoved = ImmutableSet.builder();
        if (merge) {
            try {
                moveVotesAndFunds(projectId, idea, parentIdea, undo, categoryExpressionToWeightMapper, fundersMoved);
            } catch (RuntimeException ex) {
                log.error("Failed to move votes and funds, may need to be corrected manually, projectId {} postId {} parentPostId {} undo {}",
                        projectId, ideaId, parentIdeaId, undo, ex);
                if (!undo && !ideaExistsConsistent(projectId, parentIdeaId)) {
                    // Deletion of the parent has not seen the funds that were moved after it
                    fundersMoved.build().forEach(userId -> {
                        try {
                            refundFund(projectId, parentIdeaId, userId, refundSummary("deleted", Optional.of(parentIdea)));
                        } catch (RuntimeException refundEx) {
                            log.error("Failed to refund, delete the post again to retry, projectId {} postId {} userId {}",
                                    projectId, parentIdeaId, userId, refundEx);
                        }
                    });
                    throw new ApiException(Response.Status.CONFLICT, "Post was deleted at the same time", ex);
                }
                throw ex;
            }
        }

        return new ConnectResponse(
                getIdeaConsistent(projectId, ideaId),
                getIdeaConsistent(projectId, parentIdeaId),
                fundersMoved.build());
    }

    /**
     * Posts merged in the past kept their counters even though the funds were moved to the parent.
     */
    private void lowerFundsToStored(IdeaModel idea, ExpressionBuilder ideaExpressionBuilder) {
        long funded = idea.getFunded() == null ? 0L : idea.getFunded();
        long fundersCount = idea.getFundersCount() == null ? 0L : idea.getFundersCount();
        if (funded <= 0L && fundersCount <= 0L) {
            return;
        }
        long fundedStored = 0L;
        long fundersCountStored = 0L;
        Optional<String> cursorOpt = Optional.empty();
        do {
            VoteStore.ListResponse<VoteStore.FundModel> funds = voteStore.fundListByTarget(idea.getProjectId(), idea.getIdeaId(), cursorOpt);
            for (VoteStore.FundModel fund : funds.getItems()) {
                fundedStored += fund.getFundAmount();
                fundersCountStored += fund.getFundAmount() > 0L ? 1L : 0L;
            }
            cursorOpt = funds.getCursorOpt();
        } while (cursorOpt.isPresent());
        if (fundedStored < funded) {
            ideaExpressionBuilder.set("funded", fundedStored);
        }
        if (fundersCountStored < fundersCount) {
            ideaExpressionBuilder.set("fundersCount", fundersCountStored);
        }
    }

    /**
     * Turns a post back into a standalone post when the post it was merged into is gone. Funds were moved to the
     * parent, the counters left on this post no longer represent any credits.
     */
    private IdeaModel releaseMergedIdea(String projectId, String ideaId, String parentIdeaId, boolean makePrivate) {
        ExpressionBuilder expressionBuilder = ideaSchema.expressionBuilder().conditionExists();
        expressionBuilder.conditionFieldEquals("mergedToPostId", parentIdeaId);
        expressionBuilder.remove("mergedToPostId");
        expressionBuilder.remove("mergedToPostTime");
        expressionBuilder.remove("funded");
        expressionBuilder.remove("fundersCount");
        if (makePrivate) {
            expressionBuilder.set("visibility", IdeaVisibility.PRIVATE);
        }
        try {
            return updateIdea(projectId, ideaId, expressionBuilder.build()).get();
        } catch (ConditionalCheckFailedException ex) {
            throw new ApiException(Response.Status.CONFLICT, "Post was changed at the same time, please try again", ex);
        }
    }

    private boolean ideaExistsConsistent(String projectId, String ideaId) {
        return findIdeaConsistent(projectId, ideaId).isPresent();
    }

    private Optional<IdeaModel> findIdeaConsistent(String projectId, String ideaId) {
        return parseIdea(ideaSchema.table().getItem(new GetItemSpec()
                .withConsistentRead(true)
                .withPrimaryKey(ideaSchema.primaryKey(Map.of(
                        "projectId", projectId,
                        "ideaId", ideaId)))));
    }

    private TransactWriteItem toTransactUpdate(String projectId, String ideaId, Expression expression) {
        return new TransactWriteItem().withUpdate(new Update()
                .withTableName(ideaSchema.tableName())
                .withKey(ItemUtils.toAttributeValueMap(ideaSchema.primaryKey(Map.of(
                        "projectId", projectId,
                        "ideaId", ideaId))))
                .withUpdateExpression(expression.updateExpression().orElse(null))
                .withConditionExpression(expression.conditionExpression().orElse(null))
                .withExpressionAttributeNames(expression.nameMap().orElse(null))
                .withExpressionAttributeValues(expression.valMap().map(ItemUtils::fromSimpleMap).orElse(null)));
    }

    private IdeaModel getIdeaConsistent(String projectId, String ideaId) {
        return Optional.ofNullable(ideaSchema.fromItem(ideaSchema.table().getItem(new GetItemSpec()
                        .withConsistentRead(true)
                        .withPrimaryKey(ideaSchema.primaryKey(Map.of(
                                "projectId", projectId,
                                "ideaId", ideaId))))))
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Idea not found"));
    }

    /**
     * @param fundersMoved Users whose funds were moved are added here
     */
    private void moveVotesAndFunds(String projectId, IdeaModel idea, IdeaModel parentIdea, boolean undo, BiFunction<String, String, Double> categoryExpressionToWeightMapper, ImmutableSet.Builder<String> fundersMoved) {
        String ideaId = idea.getIdeaId();
        String parentIdeaId = parentIdea.getIdeaId();
        // 2. Move over votes, expressions and funds
        long parentIdeaVoteDiff = 0L;
        long parentIdeaVotersDiff = 0L;
        double parentIdeaExpressionValueDiff = 0d;
        Map<String, Long> parentIdeaExpressionDiff = Maps.newHashMap();
        long parentIdeaFundDiff = 0L;
        long parentIdeaFundersDiff = 0L;
        long ideaFundDiff = 0L;
        long ideaFundersDiff = 0L;
        if (!undo) {
            // Counters no longer change as nobody can vote nor fund a merged post. What was added right before the merge
            // may be missing in the listing at first, as it is read from an eventually consistent index.
            IdeaModel ideaMerged = getIdeaConsistent(projectId, ideaId);
            long votersExpected = Optional.ofNullable(ideaMerged.getVotersCount()).orElse(0L);
            long expressionsExpected = Optional.ofNullable(ideaMerged.getExpressions()).orElse(ImmutableMap.of()).values().stream()
                    .mapToLong(Long::longValue).sum();
            long fundedExpected = Optional.ofNullable(ideaMerged.getFunded()).orElse(0L);
            Set<String> votersFound = Sets.newHashSet();
            Map<String, ImmutableSet<String>> expressionsFound = Maps.newHashMap();
            Supplier<Boolean> isRefunded = Suppliers.memoize(() -> isRefundedOnMerge(projectId, idea, parentIdea));
            boolean isVoteMissing = true;
            boolean isExpressionMissing = true;
            boolean isFundMissing = true;
            for (int attempt = 1; ; attempt++) {
                if (isVoteMissing) {
                    Optional<String> voteCursorOpt = Optional.empty();
                    do {
                        VoteStore.ListResponse<VoteStore.VoteModel> voteModelListResponse = voteStore.voteListByTarget(projectId, ideaId, voteCursorOpt);
                        voteCursorOpt = voteModelListResponse.getCursorOpt();
                        for (VoteStore.VoteModel vote : voteModelListResponse.getItems()) {
                            if (vote.getVote() == 0 || !votersFound.add(vote.getUserId())) {
                                continue;
                            }
                            if (voteStore.voteMerge(projectId, vote.getUserId(), ideaId, parentIdeaId, VoteValue.fromValue(vote.getVote()))) {
                                parentIdeaVoteDiff += vote.getVote();
                                parentIdeaVotersDiff++;
                                updateBloomAfterMerge(parentIdea, vote.getUserId(), userStore::userVoteUpdateBloom);
                            }
                        }
                    } while (voteCursorOpt.isPresent());
                    isVoteMissing = votersFound.size() < votersExpected;
                }
                if (isExpressionMissing) {
                    Optional<String> expressionCursorOpt = Optional.empty();
                    do {
                        VoteStore.ListResponse<VoteStore.ExpressModel> expressModelListResponse = voteStore.expressListByTarget(projectId, ideaId, expressionCursorOpt);
                        expressionCursorOpt = expressModelListResponse.getCursorOpt();
                        for (VoteStore.ExpressModel express : expressModelListResponse.getItems()) {
                            if (express.getExpressions().size() == 0
                                    || express.getExpressions().equals(expressionsFound.put(express.getUserId(), express.getExpressions()))) {
                                continue;
                            }
                            // Merging several posts must not give a user more expressions on the parent than they could add directly
                            ImmutableSet<String> expressions = voteStore.expressMerge(projectId, express.getUserId(), ideaId, parentIdeaId, express.getExpressions(), EXPRESSIONS_PER_USER_MAX);
                            if (expressions.isEmpty()) {
                                continue;
                            }
                            updateBloomAfterMerge(parentIdea, express.getUserId(), userStore::userExpressUpdateBloom);
                            for (String expression : expressions) {
                                parentIdeaExpressionDiff.compute(expression, (e, oldValue) -> oldValue == null
                                        ? 1L : (oldValue + 1L));
                                parentIdeaExpressionValueDiff += categoryExpressionToWeightMapper.apply(parentIdea.getCategoryId(), expression);
                            }
                        }
                    } while (expressionCursorOpt.isPresent());
                    isExpressionMissing = expressionsFound.values().stream().mapToLong(Set::size).sum() < expressionsExpected;
                }
                if (isFundMissing) {
                    Optional<String> fundCursorOpt = Optional.empty();
                    do {
                        // Future optimization: Instead of reading all then deleting all and upsert into parent idea,
                        // Just skip the first reading and just delete all.
                        VoteStore.ListResponse<VoteStore.FundModel> fundModelListResponse = voteStore.fundListByTarget(projectId, ideaId, fundCursorOpt);
                        fundCursorOpt = fundModelListResponse.getCursorOpt();
                        for (VoteStore.FundModel fund : fundModelListResponse.getItems()) {
                            if (fund.getFundAmount() == 0L) {
                                continue;
                            }
                            if (isRefunded.get()) {
                                Optional<Long> amountRefundedOpt = refundFund(projectId, ideaId, fund.getUserId(), refundSummary("merged", Optional.of(idea)));
                                // Otherwise user does not exist
                                if (amountRefundedOpt.isPresent()) {
                                    if (amountRefundedOpt.get() > 0L) {
                                        ideaFundDiff -= amountRefundedOpt.get();
                                        ideaFundersDiff--;
                                    }
                                    continue;
                                }
                            }
                            VoteStore.FundTransfer fundTransfer = voteStore.fundTransferBetweenTargets(projectId, fund.getUserId(), ideaId, parentIdeaId);
                            if (fundTransfer.getAmountTransferred() > 0L) {
                                ideaFundDiff -= fundTransfer.getAmountTransferred();
                                ideaFundersDiff--;
                                parentIdeaFundDiff += fundTransfer.getAmountTransferred();
                                if (fundTransfer.getTargetAmountPrevious() == 0L) {
                                    parentIdeaFundersDiff++;
                                }
                                fundersMoved.add(fund.getUserId());
                                updateBloomAfterMerge(parentIdea, fund.getUserId(), userStore::userFundUpdateBloom);
                            }
                        }
                    } while (fundCursorOpt.isPresent());
                    isFundMissing = -ideaFundDiff < fundedExpected;
                }

                // Counters may also be higher for good, undoing a merge used to leave the funds with the parent
                if (!isVoteMissing && !isExpressionMissing && !isFundMissing || attempt >= MERGE_ATTEMPTS_MAX) {
                    break;
                }
                Uninterruptibles.sleepUninterruptibly(100L * attempt, TimeUnit.MILLISECONDS);
            }
        } else {
            // Only takes back what the merge has added. Votes moved by a merge in the past are not marked as such and
            // cannot be told apart from those given directly to the parent, so they stay.
            Optional<String> voteCursorOpt = Optional.empty();
            do {
                VoteStore.ListResponse<VoteStore.VoteModel> voteModelListResponse = voteStore.voteListByTarget(projectId, ideaId, voteCursorOpt);
                voteCursorOpt = voteModelListResponse.getCursorOpt();
                for (VoteStore.VoteModel vote : voteModelListResponse.getItems()) {
                    if (vote.getVote() == 0) {
                        continue;
                    }
                    VoteValue prevVote = voteStore.voteUnmerge(projectId, vote.getUserId(), ideaId, parentIdeaId);
                    parentIdeaVoteDiff -= prevVote.getValue();
                    if (prevVote.getValue() != 0) {
                        parentIdeaVotersDiff--;
                    }
                }
            } while (voteCursorOpt.isPresent());

            Optional<String> expressionCursorOpt = Optional.empty();
            do {
                VoteStore.ListResponse<VoteStore.ExpressModel> expressModelListResponse = voteStore.expressListByTarget(projectId, ideaId, expressionCursorOpt);
                expressionCursorOpt = expressModelListResponse.getCursorOpt();
                for (VoteStore.ExpressModel express : expressModelListResponse.getItems()) {
                    if (express.getExpressions().size() == 0) {
                        continue;
                    }
                    for (String expression : voteStore.expressUnmerge(projectId, express.getUserId(), ideaId, parentIdeaId)) {
                        parentIdeaExpressionDiff.compute(expression, (e, oldValue) -> oldValue == null
                                ? -1L : (oldValue - 1L));
                        parentIdeaExpressionValueDiff -= categoryExpressionToWeightMapper.apply(parentIdea.getCategoryId(), expression);
                    }
                }
            } while (expressionCursorOpt.isPresent());

            // Funding merge-back omitted, cannot merge back for now for simplicity
        }

        // 3. Add vote, expression and fund diffs to parent
        ExpressionBuilder countersBuilder = ideaSchema.expressionBuilder().conditionExists();
        if (parentIdeaVoteDiff != 0L) {
            countersBuilder.setIncrement("voteValue", parentIdeaVoteDiff);
        }
        if (parentIdeaVotersDiff != 0L) {
            countersBuilder.setIncrement("votersCount", parentIdeaVotersDiff);
        }
        if (parentIdeaExpressionValueDiff != 0d) {
            countersBuilder.setIncrement("expressionsValue", parentIdeaExpressionValueDiff);
        }
        if (parentIdeaFundDiff != 0L) {
            countersBuilder.setIncrement("funded", parentIdeaFundDiff);
        }
        if (parentIdeaFundersDiff != 0L) {
            countersBuilder.setIncrement("fundersCount", parentIdeaFundersDiff);
        }

        updateIdea(projectId, parentIdeaId, countersBuilder.build());
        Map<Boolean, List<Map.Entry<String, Long>>> parentIdeaExpressionDiffByIsNew = parentIdeaExpressionDiff.entrySet().stream()
                .collect(Collectors.partitioningBy(entry -> !undo
                        && (parentIdea.getExpressions() == null || !parentIdea.getExpressions().containsKey(entry.getKey()))));
        updateExpressionCounts(projectId, parentIdeaId, parentIdeaExpressionDiffByIsNew.get(false), false);
        updateExpressionCounts(projectId, parentIdeaId, parentIdeaExpressionDiffByIsNew.get(true), true);

        // Unlike votes and expressions, funds are no longer on the merged post
        if (ideaFundDiff != 0L) {
            try {
                updateIdea(projectId, ideaId, ideaSchema.expressionBuilder()
                        .conditionExists()
                        .conditionFieldEquals("mergedToPostId", parentIdeaId)
                        .setIncrement("funded", ideaFundDiff)
                        .setIncrement("fundersCount", ideaFundersDiff)
                        .build());
            } catch (ConditionalCheckFailedException ex) {
                log.debug("Post was deleted or released from its parent, which already reset its counters, projectId {} postId {}", projectId, ideaId);
            }
        }
    }

    private interface BloomUpdate {
        UserModel update(String projectId, String userId, String ideaId);
    }

    /**
     * Without this, users would not see what they gave to the merged post on the parent.
     */
    private void updateBloomAfterMerge(IdeaModel parentIdea, String userId, BloomUpdate bloomUpdate) {
        if (userId.equals(parentIdea.getAuthorUserId())) {
            return;
        }
        try {
            bloomUpdate.update(parentIdea.getProjectId(), userId, parentIdea.getIdeaId());
        } catch (RuntimeException ex) {
            // User may be deleted already, must not leave the merge half way
            log.warn("Failed to update bloom filter after merge, projectId {} userId {} parentPostId {}",
                    parentIdea.getProjectId(), userId, parentIdea.getIdeaId(), ex);
        }
    }

    private static Set<String> getExpressionsInUse(IdeaModel idea) {
        return idea.getExpressions() == null
                ? ImmutableSet.of()
                : Maps.filterValues(idea.getExpressions(), count -> count > 0L).keySet();
    }

    /**
     * Without this, credits would end up on a post where the funder can neither see nor withdraw them. Credits already
     * locked by the status of the merged post stay locked if only the status of the parent locks them too.
     */
    private boolean isRefundedOnMerge(String projectId, IdeaModel idea, IdeaModel parentIdea) {
        return projectStore.getProject(projectId, true)
                .filter(project -> !isFundingAllowed(project, parentIdea))
                .filter(project -> isFundingAllowed(project, idea)
                        || !project.getCategory(parentIdea.getCategoryId())
                        .filter(category -> category.getSupport().getFund())
                        .isPresent())
                .isPresent();
    }

    private boolean isFundingAllowed(ProjectStore.Project project, IdeaModel idea) {
        try {
            return project.isFundingAllowed(idea.getCategoryId(), Optional.ofNullable(idea.getStatusId()));
        } catch (ApiException ex) {
            // Category or status was deleted
            return false;
        }
    }

    /**
     * @param isNew Whether expressions are not yet present on the post. Concurrent merges into the same post
     *              each pass the initial limit check, here the size is limited again to keep the post within the
     *              DynamoDB item limit.
     */
    private void updateExpressionCounts(String projectId, String ideaId, List<Map.Entry<String, Long>> expressionDiff, boolean isNew) {
        // Batched to stay within the DynamoDB limit on expression length
        Iterables.partition(expressionDiff, 25).forEach(expressionDiffBatch -> {
            ExpressionBuilder expressionsBuilder = ideaSchema.expressionBuilder().conditionExists();
            if (isNew) {
                expressionsBuilder.condition("size(expressions) < " + expressionsBuilder.constantMapping("sizeMax", 2 * EXPRESSIONS_PER_IDEA_MAX));
            }
            String zeroValue = expressionsBuilder.constantMapping("zero", 0L);
            int expressionCounter = 0;
            for (Map.Entry<String, Long> entry : expressionDiffBatch) {
                String expressionField = expressionsBuilder.fieldMapping("expr" + expressionCounter, entry.getKey());
                String diffValue = expressionsBuilder.constantMapping("val" + expressionCounter, entry.getValue());
                expressionsBuilder.setExpression(String.format(
                        "expressions.%s = if_not_exists(expressions.%s, %s) + %s",
                        expressionField, expressionField, zeroValue, diffValue));
                expressionCounter++;
            }
            try {
                updateIdea(projectId, ideaId, expressionsBuilder.build())
                        .ifPresent(ideaUpdated -> removeUnusedExpressions(ideaUpdated,
                                expressionDiffBatch.stream().map(Map.Entry::getKey).collect(ImmutableList.toImmutableList())));
            } catch (ConditionalCheckFailedException ex) {
                if (!isNew) {
                    throw ex;
                }
                log.warn("Skipped merging {} expressions, post has too many, projectId {} postId {}",
                        expressionDiffBatch.size(), projectId, ideaId);
            }
        });
    }

    private Optional<IdeaModel> updateIdea(String projectId, String ideaId, Expression expression) {
        if (expression.updateExpression().isEmpty()) {
            return Optional.empty();
        }
        log.trace("update idea expression {}", expression);
        return Optional.of(ideaSchema.fromItem(ideaSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(ideaSchema.primaryKey(Map.of(
                                "projectId", projectId,
                                "ideaId", ideaId)))
                        .withUpdateExpression(expression.updateExpression().orElse(null))
                        .withConditionExpression(expression.conditionExpression().orElse(null))
                        .withNameMap(expression.nameMap().orElse(null))
                        .withValueMap(expression.valMap().orElse(null))
                        .withReturnValues(ReturnValue.ALL_NEW))
                .getItem()));
    }

    @Value
    class ConnectResponse {
        IdeaModel idea;
        IdeaModel parentIdea;
        ImmutableSet<String> fundersMoved;
    }

    /**
     * Fails with not found instead of re-creating a post that was deleted in the meantime.
     *
     * @param onMissing Undo what was recorded in other places
     */
    private IdeaModel updateExistingIdea(String projectId, String ideaId, String updateExpression, Map<String, String> nameMap, Map<String, Object> valMap, Runnable onMissing) {
        try {
            return updateIdea(projectId, ideaId, updateExpression, "attribute_exists(authorUserId)", nameMap, valMap);
        } catch (ConditionalCheckFailedException ex) {
            onMissing.run();
            throw new ApiException(Response.Status.NOT_FOUND, "Idea not found", ex);
        }
    }

    /**
     * Same as {@link #updateExistingIdea}, but also fails if the post was merged in the meantime. What a user gave to
     * it would otherwise stay on a post that is hidden behind its parent and can no longer be changed.
     *
     * @param isWithdrawal Taking back is always possible, such as when the user is deleted
     * @param onMerged     Undo what was recorded in other places
     */
    private IdeaModel updateUnmergedIdea(String projectId, String ideaId, boolean isWithdrawal, String updateExpression, Map<String, String> nameMap, Map<String, Object> valMap, Runnable onMissing, Runnable onMerged) {
        if (isWithdrawal) {
            return updateExistingIdea(projectId, ideaId, updateExpression, nameMap, valMap, onMissing);
        }
        try {
            return updateIdea(projectId, ideaId, updateExpression, "attribute_exists(authorUserId) AND attribute_not_exists(mergedToPostId)", nameMap, valMap);
        } catch (ConditionalCheckFailedException ex) {
            if (ideaExistsConsistent(projectId, ideaId)) {
                onMerged.run();
                throw new ApiException(Response.Status.CONFLICT, "Post was changed at the same time, please try again", ex);
            }
            onMissing.run();
            throw new ApiException(Response.Status.NOT_FOUND, "Idea not found", ex);
        }
    }

    private IdeaModel updateIdea(String projectId, String ideaId, String updateExpression, String conditionExpression, Map<String, String> nameMap, Map<String, Object> valMap) {
        return ideaSchema.fromItem(ideaSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(ideaSchema.primaryKey(Map.of(
                                "projectId", projectId,
                                "ideaId", ideaId)))
                        .withReturnValues(ReturnValue.ALL_NEW)
                        .withConditionExpression(conditionExpression)
                        .withNameMap(nameMap.isEmpty() ? null : nameMap)
                        .withValueMap(valMap)
                        .withUpdateExpression(updateExpression))
                .getItem());
    }

    @Override
    public HistogramResponse histogram(String projectId, IdeaHistogramSearchAdmin ideaHistogramSearchAdmin) {
        if (!config.enableHistograms()) {
            return new HistogramResponse(ImmutableList.of(), new Hits(0L, null));
        }

        IdeaSearchAdmin ideaSearchAdmin = new IdeaSearchAdmin(
                null,
                ideaHistogramSearchAdmin.getFilterCategoryIds(),
                null,
                ideaHistogramSearchAdmin.getFilterStatusIds(),
                null,
                ideaHistogramSearchAdmin.getFilterTagIds(),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        if (projectStore.getSearchEngineForProject(projectId).isReadElastic()) {
            return elasticUtil.histogram(
                    elasticUtil.getIndexName(IDEA_INDEX, projectId),
                    "created",
                    Optional.ofNullable(ideaHistogramSearchAdmin.getFilterCreatedStart()),
                    Optional.ofNullable(ideaHistogramSearchAdmin.getFilterCreatedEnd()),
                    Optional.ofNullable(ideaHistogramSearchAdmin.getInterval()),
                    Optional.of(searchIdeasQuery(ideaSearchAdmin, Optional.empty(), false, ImmutableSet.of(), false))); // histogram is admin-only, show all
        } else {
            return mysqlUtil.histogram(
                    JooqIdea.IDEA,
                    JooqIdea.IDEA.PROJECTID.eq(projectId),
                    JooqIdea.IDEA.CREATED,
                    Optional.ofNullable(ideaHistogramSearchAdmin.getFilterCreatedStart()),
                    Optional.ofNullable(ideaHistogramSearchAdmin.getFilterCreatedEnd()),
                    Optional.ofNullable(ideaHistogramSearchAdmin.getInterval()),
                    Optional.of(searchIdeasCondition(projectId, ideaSearchAdmin, Optional.empty(), false, ImmutableSet.of()))); // histogram is admin-only, show all
        }
    }

    @Override
    public SearchResponse searchIdeas(String projectId, IdeaSearch ideaSearch, Optional<String> requestorUserIdOpt, ImmutableSet<String> hiddenStatusIds, Optional<String> cursorOpt) {
        return searchIdeas(
                projectId,
                new IdeaSearchAdmin(
                        ideaSearch.getSortBy() == null ? null : IdeaSearchAdmin.SortByEnum.valueOf(ideaSearch.getSortBy().name()),
                        ideaSearch.getFilterCategoryIds(),
                        ideaSearch.getInvertCategory(),
                        ideaSearch.getFilterStatusIds(),
                        ideaSearch.getInvertStatus(),
                        ideaSearch.getFilterTagIds(),
                        ideaSearch.getInvertTag(),
                        ideaSearch.getFilterAuthorId(),
                        ideaSearch.getInvertAuthorId(),
                        ideaSearch.getSearchText(),
                        ideaSearch.getFundedByMeAndActive(),
                        ideaSearch.getLimit(),
                        ideaSearch.getSimilarToIdeaId(),
                        ideaSearch.getRestrictTagIds(),
                        null,
                        null,
                        null,
                        null),
                requestorUserIdOpt,
                false,
                true, // excludePrivate: true for regular users
                hiddenStatusIds,
                cursorOpt);
    }

    @Override
    public SearchResponse searchIdeas(String projectId, IdeaSearchAdmin ideaSearchAdmin, boolean useAccurateCursor, Optional<String> cursorOpt) {
        return searchIdeas(projectId, ideaSearchAdmin, Optional.empty(), useAccurateCursor, false, ImmutableSet.of(), cursorOpt); // excludePrivate: false for admins, no hidden status filtering
    }

    @Override
    public SearchResponse searchIdeas(String projectId, IdeaSearchAdmin ideaSearchAdmin, boolean excludePrivate, ImmutableSet<String> hiddenStatusIds, Optional<String> cursorOpt) {
        return searchIdeas(projectId, ideaSearchAdmin, Optional.empty(), false, excludePrivate, hiddenStatusIds, cursorOpt);
    }

    @Value
    public static class SearchIdeasConditions {
        Condition conditions;
        Condition conditionsRange;
    }

    private SearchIdeasConditions searchIdeasCondition(
            String projectId,
            IdeaSearchAdmin ideaSearchAdmin,
            Optional<String> requestorUserIdOpt,
            boolean excludePrivate,
            ImmutableSet<String> hiddenStatusIds) {
        List<Condition> conditions = Lists.newArrayList();
        List<Condition> conditionsRange = Lists.newArrayList();

        // Table is shared by all projects
        conditions.add(JooqIdea.IDEA.PROJECTID.eq(projectId));

        if (ideaSearchAdmin.getFundedByMeAndActive() == Boolean.TRUE) {
            checkArgument(requestorUserIdOpt.isPresent());
            conditions.add(DSL.exists(DSL.selectOne()
                    .from(JooqIdeaFunders.IDEA_FUNDERS)
                    .where(JooqIdeaFunders.IDEA_FUNDERS.PROJECTID.eq(JooqIdea.IDEA.PROJECTID)
                            .and(JooqIdeaFunders.IDEA_FUNDERS.POSTID.eq(JooqIdea.IDEA.POSTID))
                            .and(JooqIdeaFunders.IDEA_FUNDERS.FUNDERUSERID.eq(requestorUserIdOpt.get())))));
            // TODO how to check for activeness?? (Figure out which content and states allow funding and filter here)
        }

        if (!Strings.isNullOrEmpty(ideaSearchAdmin.getFilterAuthorId())) {
            if (ideaSearchAdmin.getInvertAuthorId() == Boolean.TRUE) {
                conditions.add(JooqIdea.IDEA.AUTHORUSERID.ne(MysqlUtil.toAuthorUserId(ideaSearchAdmin.getFilterAuthorId())));
            } else {
                conditions.add(JooqIdea.IDEA.AUTHORUSERID.eq(MysqlUtil.toAuthorUserId(ideaSearchAdmin.getFilterAuthorId())));
            }
        }

        if (!Strings.isNullOrEmpty(ideaSearchAdmin.getSimilarToIdeaId())) {
            // TODO Instead of an extra select here, embed this directly into the sql
            List<String> similarToIdeaTitleList = mysql.get().select(JooqIdea.IDEA.TITLE)
                    .from(JooqIdea.IDEA)
                    .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                            .and(JooqIdea.IDEA.POSTID.eq(ideaSearchAdmin.getSimilarToIdeaId())))
                    .limit(1)
                    .fetch(JooqIdea.IDEA.TITLE);
            if (!similarToIdeaTitleList.isEmpty()) {
                conditions.add(mysqlUtil.similarToCondition(
                        similarToIdeaTitleList.get(0),
                        JooqIdea.IDEA.TITLE,
                        JooqIdea.IDEA.DESCRIPTION));
            }
            // Don't select self
            conditions.add(JooqIdea.IDEA.POSTID.ne(ideaSearchAdmin.getSimilarToIdeaId()));
        }

        if (!Strings.isNullOrEmpty(ideaSearchAdmin.getSearchText())) {
            conditions.add(mysqlUtil.similarToCondition(
                    ideaSearchAdmin.getSearchText(),
                    JooqIdea.IDEA.TITLE,
                    JooqIdea.IDEA.DESCRIPTION));
        }

        if (ideaSearchAdmin.getFilterCategoryIds() != null && !ideaSearchAdmin.getFilterCategoryIds().isEmpty()) {
            Condition condition = JooqIdea.IDEA.CATEGORYID.in(ideaSearchAdmin.getFilterCategoryIds());
            if (ideaSearchAdmin.getInvertCategory() == Boolean.TRUE) {
                condition = condition.not();
            }
            conditions.add(condition);
        }

        if (ideaSearchAdmin.getFilterStatusIds() != null && !ideaSearchAdmin.getFilterStatusIds().isEmpty()) {
            conditions.add(ideaSearchAdmin.getInvertStatus() == Boolean.TRUE
                    ? JooqIdea.IDEA.STATUSID.isNull()
                    .or(JooqIdea.IDEA.STATUSID.notIn(ideaSearchAdmin.getFilterStatusIds()))
                    : JooqIdea.IDEA.STATUSID.in(ideaSearchAdmin.getFilterStatusIds()));
        }

        if (ideaSearchAdmin.getFilterTagIds() != null && !ideaSearchAdmin.getFilterTagIds().isEmpty()) {
            Condition condition = DSL.exists(DSL.selectOne()
                    .from(JooqIdeaTags.IDEA_TAGS)
                    .where(JooqIdeaTags.IDEA_TAGS.PROJECTID.eq(JooqIdea.IDEA.PROJECTID)
                            .and(JooqIdeaTags.IDEA_TAGS.POSTID.eq(JooqIdea.IDEA.POSTID))
                            .and(JooqIdeaTags.IDEA_TAGS.TAGID.in(ideaSearchAdmin.getFilterTagIds()))));
            if (ideaSearchAdmin.getInvertTag() == Boolean.TRUE) {
                condition = condition.not();
            }
            conditions.add(condition);
        }

        if (ideaSearchAdmin.getRestrictTagIds() != null && !ideaSearchAdmin.getRestrictTagIds().isEmpty()) {
            // Not a join, the post may match by a different tag than the filter above
            conditions.add(JooqIdea.IDEA.POSTID.in(DSL.select(JooqIdeaTags.IDEA_TAGS.POSTID)
                    .from(JooqIdeaTags.IDEA_TAGS)
                    .where(JooqIdeaTags.IDEA_TAGS.PROJECTID.eq(projectId)
                            .and(JooqIdeaTags.IDEA_TAGS.TAGID.in(ideaSearchAdmin.getRestrictTagIds())))));
        }

        if (ideaSearchAdmin.getFilterCreatedStart() != null) {
            conditionsRange.add(JooqIdea.IDEA.CREATED.greaterOrEqual(ideaSearchAdmin.getFilterCreatedStart()));
        }

        if (ideaSearchAdmin.getFilterCreatedEnd() != null) {
            conditionsRange.add(JooqIdea.IDEA.CREATED.lessOrEqual(ideaSearchAdmin.getFilterCreatedEnd()));
        }

        if (ideaSearchAdmin.getFilterLastActivityStart() != null) {
            conditionsRange.add(JooqIdea.IDEA.LASTACTIVITY.greaterOrEqual(ideaSearchAdmin.getFilterLastActivityStart()));
        }

        if (ideaSearchAdmin.getFilterLastActivityEnd() != null) {
            conditionsRange.add(JooqIdea.IDEA.LASTACTIVITY.lessOrEqual(ideaSearchAdmin.getFilterLastActivityEnd()));
        }

        // Do not look up posts merged into other posts
        conditions.add(JooqIdea.IDEA.MERGEDTOPOSTID.isNull());

        // Filter out private posts for non-admin users
        if (excludePrivate) {
            conditions.add(JooqIdea.IDEA.VISIBILITY.isNull()
                    .or(JooqIdea.IDEA.VISIBILITY.ne(IdeaVisibility.PRIVATE.name())));
        }

        // Filter out posts with hidden statuses for regular users
        if (hiddenStatusIds != null && !hiddenStatusIds.isEmpty()) {
            conditions.add(JooqIdea.IDEA.STATUSID.isNull()
                    .or(JooqIdea.IDEA.STATUSID.notIn(hiddenStatusIds)));
        }

        return new SearchIdeasConditions(
                mysqlUtil.and(conditions),
                mysqlUtil.and(conditionsRange));
    }

    private QueryBuilder searchIdeasQuery(
            IdeaSearchAdmin ideaSearchAdmin,
            Optional<String> requestorUserIdOpt,
            boolean excludePrivate,
            ImmutableSet<String> hiddenStatusIds,
            boolean exactSearchText) {
        BoolQueryBuilder query = QueryBuilders.boolQuery();

        if (ideaSearchAdmin.getFundedByMeAndActive() == Boolean.TRUE) {
            checkArgument(requestorUserIdOpt.isPresent());
            query.must(QueryBuilders.termQuery("funderUserIds", requestorUserIdOpt.get()));
            // TODO how to check for activeness?? (Figure out which content and states allow funding and filter here)
        }

        if (!Strings.isNullOrEmpty(ideaSearchAdmin.getFilterAuthorId())) {
            if (ideaSearchAdmin.getInvertAuthorId() == Boolean.TRUE) {
                query.mustNot(QueryBuilders.termQuery("authorUserId", ideaSearchAdmin.getFilterAuthorId()));
            } else {
                query.must(QueryBuilders.termQuery("authorUserId", ideaSearchAdmin.getFilterAuthorId()));
            }
        }

        if (!Strings.isNullOrEmpty(ideaSearchAdmin.getSimilarToIdeaId())) {
            query.mustNot(QueryBuilders.termsQuery("ideaId", ideaSearchAdmin.getSimilarToIdeaId()));
            query.must(QueryBuilders.moreLikeThisQuery(
                            new String[]{"title", "description"},
                            null,
                            new Item[]{new Item(null, ideaSearchAdmin.getSimilarToIdeaId())})
                    .minTermFreq(1)
                    .minDocFreq(1)
                    .maxQueryTerms(10));
        }

        if (!Strings.isNullOrEmpty(ideaSearchAdmin.getSearchText())) {
            MultiMatchQueryBuilder searchTextQuery = QueryBuilders.multiMatchQuery(ideaSearchAdmin.getSearchText(),
                            "title", "description", "response")
                    .field("title", 6f)
                    .field("description", 2f);
            if (!exactSearchText) {
                searchTextQuery.fuzziness("AUTO")
                        .zeroTermsQuery(ZeroTermsQueryOption.ALL);
            }
            query.must(searchTextQuery);
        }

        if (ideaSearchAdmin.getFilterCategoryIds() != null && !ideaSearchAdmin.getFilterCategoryIds().isEmpty()) {
            TermsQueryBuilder termsCategory = QueryBuilders.termsQuery("categoryId", ideaSearchAdmin.getFilterCategoryIds().toArray());
            if (ideaSearchAdmin.getInvertCategory() == Boolean.TRUE) {
                query.mustNot(termsCategory);
            } else {
                query.filter(termsCategory);
            }
        }

        if (ideaSearchAdmin.getFilterStatusIds() != null && !ideaSearchAdmin.getFilterStatusIds().isEmpty()) {
            TermsQueryBuilder termsStatus = QueryBuilders.termsQuery("statusId", ideaSearchAdmin.getFilterStatusIds().toArray());
            if (ideaSearchAdmin.getInvertStatus() == Boolean.TRUE) {
                query.mustNot(termsStatus);
            } else {
                query.filter(termsStatus);
            }
        }

        if (ideaSearchAdmin.getFilterTagIds() != null && !ideaSearchAdmin.getFilterTagIds().isEmpty()) {
            TermsQueryBuilder termsTag = QueryBuilders.termsQuery("tagIds", ideaSearchAdmin.getFilterTagIds().toArray());
            if (ideaSearchAdmin.getInvertTag() == Boolean.TRUE) {
                query.mustNot(termsTag);
            } else {
                query.filter(termsTag);
            }
        }

        if (ideaSearchAdmin.getRestrictTagIds() != null && !ideaSearchAdmin.getRestrictTagIds().isEmpty()) {
            query.filter(QueryBuilders.termsQuery("tagIds", ideaSearchAdmin.getRestrictTagIds().toArray()));
        }

        if (ideaSearchAdmin.getFilterCreatedStart() != null || ideaSearchAdmin.getFilterCreatedEnd() != null) {
            RangeQueryBuilder createdRangeQuery = QueryBuilders.rangeQuery("created");
            if (ideaSearchAdmin.getFilterCreatedStart() != null) {
                createdRangeQuery.gte(ideaSearchAdmin.getFilterCreatedStart().getEpochSecond());
            }
            if (ideaSearchAdmin.getFilterCreatedEnd() != null) {
                createdRangeQuery.lte(ideaSearchAdmin.getFilterCreatedEnd().getEpochSecond());
            }
            query.filter(createdRangeQuery);
        }

        if (ideaSearchAdmin.getFilterLastActivityStart() != null || ideaSearchAdmin.getFilterLastActivityEnd() != null) {
            // TODO Decide when last activity will be updated, don't forget to update it
            RangeQueryBuilder lastActivityRangeQuery = QueryBuilders.rangeQuery("lastActivity");
            if (ideaSearchAdmin.getFilterLastActivityStart() != null) {
                lastActivityRangeQuery.gte(ideaSearchAdmin.getFilterLastActivityStart().getEpochSecond());
            }
            if (ideaSearchAdmin.getFilterLastActivityEnd() != null) {
                lastActivityRangeQuery.lte(ideaSearchAdmin.getFilterLastActivityEnd().getEpochSecond());
            }
            query.filter(lastActivityRangeQuery);
        }

        // Do not look up posts merged into other posts
        query.mustNot(QueryBuilders.existsQuery("mergedToPostId"));

        // Filter out private posts for non-admin users
        if (excludePrivate) {
            query.mustNot(QueryBuilders.termQuery("visibility", IdeaVisibility.PRIVATE.name()));
        }

        // Filter out posts with hidden statuses for regular users
        if (hiddenStatusIds != null && !hiddenStatusIds.isEmpty()) {
            query.mustNot(QueryBuilders.termsQuery("statusId", hiddenStatusIds.toArray()));
        }

        return query;
    }

    @Value
    static class IdeaSearchKey {
        String projectId;
        IdeaSearchAdmin ideaSearchAdmin;
        boolean useAccurateCursor;
        boolean excludePrivate;
        ImmutableSet<String> hiddenStatusIds;
        Optional<String> cursorOpt;
    }

    private SearchResponse searchIdeas(
            String projectId,
            IdeaSearchAdmin ideaSearchAdmin,
            Optional<String> requestorUserIdOpt,
            boolean useAccurateCursor,
            boolean excludePrivate,
            ImmutableSet<String> hiddenStatusIds,
            final Optional<String> cursorOptOriginal) {
        Optional<String> cursorOpt = cursorOptOriginal;
        if (!Strings.isNullOrEmpty(ideaSearchAdmin.getSimilarToIdeaId())
                && !config.enableSimilarToIdea()) {
            return new SearchResponse(
                    ImmutableList.of(),
                    Optional.empty(),
                    0L,
                    false);
        }

        boolean useCache = config.enableSearchCache()
                && cursorOpt.isEmpty()
                && !useAccurateCursor
                && ideaSearchAdmin.getFundedByMeAndActive() != Boolean.TRUE
                && ideaSearchAdmin.getSearchText() == null;
        IdeaSearchKey key = new IdeaSearchKey(
                projectId, ideaSearchAdmin, useAccurateCursor, excludePrivate, hiddenStatusIds, cursorOpt);
        if (useCache) {
            SearchResponse cachedResponse = ideaSearchCache.getIfPresent(key);
            if (cachedResponse != null) {
                return cachedResponse;
            }
        }
        Optional<Integer> limitOpt = Optional.ofNullable(ideaSearchAdmin.getLimit()).map(Long::intValue);

        // Following pages need to continue with the same random order
        Optional<String> randomSeedOpt = Optional.empty();
        if (ideaSearchAdmin.getSortBy() == IdeaSearchAdmin.SortByEnum.RANDOM) {
            Optional<Matcher> matcherOpt = cursorOpt.map(RANDOM_CURSOR_PATTERN::matcher).filter(Matcher::matches);
            randomSeedOpt = Optional.of(matcherOpt.map(matcher -> matcher.group(1)).orElseGet(IdUtil::randomId));
            cursorOpt = matcherOpt.map(matcher -> matcher.group(2)).or(() -> cursorOptOriginal);
        }

        SearchResponse searchResponse;
        if (projectStore.getSearchEngineForProject(projectId).isReadElastic()) {
            QueryBuilder query = searchIdeasQuery(ideaSearchAdmin, requestorUserIdOpt, excludePrivate, hiddenStatusIds,
                    // Used when acting on all matching posts
                    useAccurateCursor);

            Optional<SortOrder> sortOrderOpt;
            ImmutableList<String> sortFields;
            if (ideaSearchAdmin.getSortBy() != null
                    && Strings.isNullOrEmpty(ideaSearchAdmin.getSimilarToIdeaId())
                    && Strings.isNullOrEmpty(ideaSearchAdmin.getSearchText())) {
                switch (ideaSearchAdmin.getSortBy()) {
                    case TOP:
                        sortFields = ImmutableList.of("funded", "voteValue", "expressionsValue");
                        sortOrderOpt = Optional.of(SortOrder.DESC);
                        break;
                    case NEW:
                        sortFields = ImmutableList.of("created");
                        sortOrderOpt = Optional.of(SortOrder.DESC);
                        break;
                    case TRENDING:
                        sortFields = ImmutableList.of("trendScore", "funded", "voteValue", "expressionsValue");
                        sortOrderOpt = Optional.of(SortOrder.DESC);
                        break;
                    case RANDOM:
                        sortFields = ImmutableList.of();
                        sortOrderOpt = Optional.empty();
                        query = new FunctionScoreQueryBuilder(query, new RandomScoreFunctionBuilder()
                                .seed(randomSeedOpt.get())
                                .setField("created"));
                        break;
                    case DRAGANDDROP:
                        sortFields = ImmutableList.of("order", "created");
                        sortOrderOpt = Optional.of(SortOrder.ASC);
                        break;
                    default:
                        throw new ApiException(Response.Status.BAD_REQUEST,
                                "Sorting by '" + ideaSearchAdmin.getSortBy() + "' not supported");
                }
            } else if (Strings.isNullOrEmpty(ideaSearchAdmin.getSearchText())) {
                sortFields = ImmutableList.of("funded", "voteValue", "expressionsValue");
                sortOrderOpt = Optional.of(SortOrder.DESC);
            } else {
                sortFields = ImmutableList.of();
                sortOrderOpt = Optional.empty();
            }

            log.trace("Idea search query: {}", query);
            ElasticUtil.SearchResponseWithCursor searchResponseWithCursor = elasticUtil.searchWithCursor(
                    new SearchRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId)).source(new SearchSourceBuilder()
                            .fetchSource(false)
                            .query(query)),
                    cursorOpt, sortFields, sortOrderOpt, useAccurateCursor, limitOpt, configSearch, ImmutableSet.of());

            SearchHit[] hits = searchResponseWithCursor.getSearchResponse().getHits().getHits();
            log.trace("searchIdeas hitsSize {} query {}", hits.length, ideaSearchAdmin);

            if (hits.length == 0) {
                searchResponse = new SearchResponse(
                        ImmutableList.of(),
                        Optional.empty(),
                        0L,
                        false);
            } else {
                searchResponse = new SearchResponse(
                        Arrays.stream(hits)
                                .map(SearchHit::getId)
                                .collect(ImmutableList.toImmutableList()),
                        searchResponseWithCursor.getCursorOpt(),
                        searchResponseWithCursor.getSearchResponse().getHits().getTotalHits().value,
                        searchResponseWithCursor.getSearchResponse().getHits().getTotalHits().relation == TotalHits.Relation.GREATER_THAN_OR_EQUAL_TO);
            }
        } else {
            SearchIdeasConditions searchConditions = searchIdeasCondition(projectId, ideaSearchAdmin, requestorUserIdOpt, excludePrivate, hiddenStatusIds);

            final ImmutableList<SortField<?>> sortFields;
            if (ideaSearchAdmin.getSortBy() != null
                    && Strings.isNullOrEmpty(ideaSearchAdmin.getSimilarToIdeaId())
                    && Strings.isNullOrEmpty(ideaSearchAdmin.getSearchText())) {
                switch (ideaSearchAdmin.getSortBy()) {
                    case TOP:
                        sortFields = ImmutableList.of(JooqIdea.IDEA.FUNDED.sort(DESC), JooqIdea.IDEA.VOTEVALUE.sort(DESC), JooqIdea.IDEA.EXPRESSIONSVALUE.sort(DESC));
                        break;
                    case NEW:
                        sortFields = ImmutableList.of(JooqIdea.IDEA.CREATED.sort(DESC));
                        break;
                    case TRENDING:
                        sortFields = ImmutableList.of(JooqIdea.IDEA.TRENDSCORE.sort(DESC), JooqIdea.IDEA.FUNDED.sort(DESC), JooqIdea.IDEA.VOTEVALUE.sort(DESC), JooqIdea.IDEA.EXPRESSIONSVALUE.sort(DESC));
                        break;
                    case RANDOM:
                        sortFields = ImmutableList.of(DSL.md5(DSL.concat(JooqIdea.IDEA.POSTID, DSL.val(randomSeedOpt.get()))).asc());
                        break;
                    case DRAGANDDROP:
                        sortFields = ImmutableList.of(DSL.coalesce(JooqIdea.IDEA.ORDER, DSL.epoch(JooqIdea.IDEA.CREATED).mul(1000)).asc());
                        break;
                    default:
                        throw new ApiException(Response.Status.BAD_REQUEST,
                                "Sorting by '" + ideaSearchAdmin.getSortBy() + "' not supported");
                }
            } else if (Strings.isNullOrEmpty(ideaSearchAdmin.getSearchText())) {
                sortFields = ImmutableList.of(JooqIdea.IDEA.FUNDED.sort(DESC), JooqIdea.IDEA.VOTEVALUE.sort(DESC), JooqIdea.IDEA.EXPRESSIONSVALUE.sort(DESC));
            } else {
                sortFields = ImmutableList.of();
            }

            List<String> postIds = mysql.get().select(JooqIdea.IDEA.POSTID)
                    .from(JooqIdea.IDEA)
                    .where(mysqlUtil.and(
                            searchConditions.getConditions(),
                            searchConditions.getConditionsRange()))
                    // Offset-based paging skips rows unless ordering is unambiguous
                    .orderBy(ImmutableList.<SortField<?>>builder().addAll(sortFields).add(JooqIdea.IDEA.POSTID.asc()).build())
                    .offset(mysqlUtil.offset(cursorOpt))
                    .limit(mysqlUtil.pageSizeMax(configSearch, Optional.ofNullable(ideaSearchAdmin.getLimit()).map(Long::intValue)))
                    .fetch(JooqIdea.IDEA.POSTID);

            searchResponse = new SearchResponse(
                    ImmutableList.copyOf(postIds),
                    mysqlUtil.nextCursor(configSearch, cursorOpt, limitOpt, postIds.size()),
                    postIds.size(),
                    true);
        }

        if (randomSeedOpt.isPresent()) {
            String randomSeed = randomSeedOpt.get();
            searchResponse = new SearchResponse(
                    searchResponse.getIdeaIds(),
                    searchResponse.getCursorOpt().map(cursor -> randomSeed + "." + cursor),
                    searchResponse.getTotalHits(),
                    searchResponse.isTotalHitsGte());
        }

        if (useCache) {
            ideaSearchCache.put(key, searchResponse);
        }

        return searchResponse;
    }

    @Override
    public long countIdeas(String projectId) {
        if (projectStore.getSearchEngineForProject(projectId).isReadElastic()) {
            try {
                return elastic.get().count(new CountRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId))
                                        // Index is missing if project is partially deleted
                                        .indicesOptions(IndicesOptions.lenientExpandOpen()),
                                RequestOptions.DEFAULT)
                        .getCount();
            } catch (IOException ex) {
                throw new RuntimeException(ex);
            }
        } else {
            return mysql.get().fetchCount(JooqIdea.IDEA, JooqIdea.IDEA.PROJECTID.eq(projectId));
        }
    }

    @Override
    public IdeaAggregateResponse countIdeas(String projectId, String categoryId) {
        if (projectStore.getSearchEngineForProject(projectId).isReadElastic()) {
            org.elasticsearch.action.search.SearchResponse response = elasticUtil.retry(() -> elastic.get().search(new SearchRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId))
                    .source(new SearchSourceBuilder()
                            .fetchSource(false)
                            .query(QueryBuilders.boolQuery()
                                    .must(QueryBuilders.termQuery("categoryId", categoryId))
                                    .mustNot(QueryBuilders.existsQuery("mergedToPostId")))
                            .aggregation(AggregationBuilders
                                    .terms("statuses")
                                    .field("statusId"))
                            .aggregation(AggregationBuilders
                                    .terms("tags")
                                    .field("tagIds"))), RequestOptions.DEFAULT));

            long total = response.getHits().getTotalHits().value;
            ImmutableMap.Builder<String, Long> statusesBuilder = ImmutableMap.builder();
            ImmutableMap.Builder<String, Long> tagsBuilder = ImmutableMap.builder();
            response.getAggregations().<Terms>get("statuses").getBuckets()
                    .forEach(bucket -> statusesBuilder.put(bucket.getKeyAsString(), bucket.getDocCount()));
            response.getAggregations().<Terms>get("tags").getBuckets()
                    .forEach(bucket -> tagsBuilder.put(bucket.getKeyAsString(), bucket.getDocCount()));

            return new IdeaAggregateResponse(
                    total,
                    statusesBuilder.build(),
                    tagsBuilder.build());
        } else {
            return new IdeaAggregateResponse(
                    mysql.get().selectCount()
                            .from(JooqIdea.IDEA)
                            .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                                    .and(JooqIdea.IDEA.CATEGORYID.eq(categoryId))
                                    .and(JooqIdea.IDEA.MERGEDTOPOSTID.isNull()))
                            .fetchOne().component1().longValue(),
                    mysql.get().select(JooqIdea.IDEA.STATUSID, DSL.count())
                            .from(JooqIdea.IDEA)
                            .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                                    .and(JooqIdea.IDEA.CATEGORYID.eq(categoryId))
                                    .and(JooqIdea.IDEA.STATUSID.isNotNull())
                                    .and(JooqIdea.IDEA.MERGEDTOPOSTID.isNull()))
                            .groupBy(JooqIdea.IDEA.STATUSID)
                            .fetchMap(JooqIdea.IDEA.STATUSID, r -> r.component2().longValue()),
                    mysql.get().select(JooqIdeaTags.IDEA_TAGS.TAGID, DSL.count())
                            .from(JooqIdea.IDEA
                                    .join(JooqIdeaTags.IDEA_TAGS, JoinType.JOIN)
                                    .on(JooqIdeaTags.IDEA_TAGS.PROJECTID.eq(JooqIdea.IDEA.PROJECTID)
                                            .and(JooqIdeaTags.IDEA_TAGS.POSTID.eq(JooqIdea.IDEA.POSTID))))
                            .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                                    .and(JooqIdea.IDEA.CATEGORYID.eq(categoryId))
                                    .and(JooqIdeaTags.IDEA_TAGS.TAGID.isNotNull())
                                    .and(JooqIdea.IDEA.MERGEDTOPOSTID.isNull()))
                            .groupBy(JooqIdeaTags.IDEA_TAGS.TAGID)
                            .fetchMap(JooqIdeaTags.IDEA_TAGS.TAGID, r -> r.component2().longValue()));
        }
    }

    @Override
    public void exportAllForProject(String projectId, Consumer<IdeaModel> consumer) {
        StreamSupport.stream(ideaByProjectIdSchema.index().query(new QuerySpec()
                                .withHashKey(ideaByProjectIdSchema.partitionKey(Map.of(
                                        "projectId", projectId)))
                                .withRangeKeyCondition(new RangeKeyCondition(ideaByProjectIdSchema.rangeKeyName())
                                        .beginsWith(ideaByProjectIdSchema.rangeValuePartial(Map.of()))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(ideaByProjectIdSchema::fromItem)
                .filter(idea -> projectId.equals(idea.getProjectId()))
                .forEach(consumer);
    }

    @Override
    public IdeaAndIndexingFuture updateIdeaByAuthor(String projectId, String ideaId, IdeaUpdate ideaUpdate, Optional<Boolean> authorIsModOpt) {
        return updateIdea(projectId, ideaId,
                IdeaUpdateAdmin.builder()
                        .title(ideaUpdate.getTitle())
                        .description(ideaUpdate.getDescription())
                        .externalUrl(ideaUpdate.getExternalUrl())
                        .build(),
                Optional.empty(),
                authorIsModOpt);
    }

    /**
     * The author is shown for the response, or for the status if there is no response.
     */
    private boolean isResponseAuthorChanged(String projectId, String ideaId, IdeaUpdateAdmin ideaUpdateAdmin, Optional<UserModel> responseAuthor) {
        String response = ideaUpdateAdmin.getResponse();
        String statusId = ideaUpdateAdmin.getStatusId();
        if (response == null && statusId == null) {
            return false;
        }
        if (response != null && responseAuthor.isPresent()) {
            return true;
        }
        Optional<IdeaModel> ideaPreviousOpt = findIdeaConsistent(projectId, ideaId);
        String responsePrevious = ideaPreviousOpt.map(IdeaModel::getResponseAsUnsafeHtml).orElse("");
        if (response != null && !response.equals(responsePrevious)) {
            return true;
        }
        // Changing only the status must not take over the response of someone else
        return statusId != null
                && responsePrevious.isEmpty()
                && (responseAuthor.isPresent() || !ideaPreviousOpt.map(IdeaModel::getStatusId).equals(Optional.of(statusId)));
    }

    @Override
    public IdeaAndIndexingFuture updateIdea(String projectId, String ideaId, IdeaUpdateAdmin ideaUpdateAdmin, Optional<UserModel> responseAuthor) {
        return updateIdea(projectId, ideaId, ideaUpdateAdmin, responseAuthor, Optional.empty());
    }

    private IdeaAndIndexingFuture updateIdea(String projectId, String ideaId, IdeaUpdateAdmin ideaUpdateAdmin, Optional<UserModel> responseAuthor, Optional<Boolean> authorIsModOpt) {
        UpdateItemSpec updateItemSpec = new UpdateItemSpec()
                .withPrimaryKey(ideaSchema.primaryKey(Map.of(
                        "projectId", projectId,
                        "ideaId", ideaId)))
                .withExpected(new Expected(ideaSchema.partitionKeyName()).exists())
                .withReturnValues(ReturnValue.ALL_NEW);
        Map<String, Object> indexUpdatesElastic = Maps.newHashMap();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        JooqIdeaRecord indexUpdatesMysql = JooqIdea.IDEA.newRecord();
        boolean isTagsChangedMysql = false;

        if (authorIsModOpt.isPresent()) {
            updateItemSpec.addAttributeUpdate(new AttributeUpdate("authorIsMod")
                    .put(ideaSchema.toDynamoValue("authorIsMod", authorIsModOpt.get())));
            if (searchEngine.isWriteElastic()) {
                indexUpdatesElastic.put("authorIsMod", authorIsModOpt.get());
            }
            if (searchEngine.isWriteMysql()) {
                indexUpdatesMysql.setAuthorismod(authorIsModOpt.get());
            }
        }
        if (ideaUpdateAdmin.getCoverImg() != null) {
            updateItemSpec.addAttributeUpdate(new AttributeUpdate("coverImg")
                    .put(ideaSchema.toDynamoValue("coverImg", ideaUpdateAdmin.getCoverImg())));
        }
        if (ideaUpdateAdmin.getTitle() != null) {
            updateItemSpec.addAttributeUpdate(new AttributeUpdate("title")
                    .put(ideaSchema.toDynamoValue("title", ideaUpdateAdmin.getTitle())));
            if (searchEngine.isWriteElastic()) {
                indexUpdatesElastic.put("title", ideaUpdateAdmin.getTitle());
            }
            if (searchEngine.isWriteMysql()) {
                indexUpdatesMysql.setTitle(ideaUpdateAdmin.getTitle());
            }
        }
        if (ideaUpdateAdmin.getDescription() != null) {
            if (ideaUpdateAdmin.getDescription().isEmpty()) {
                updateItemSpec.addAttributeUpdate(new AttributeUpdate("description").delete());
            } else {
                updateItemSpec.addAttributeUpdate(new AttributeUpdate("description")
                        .put(ideaSchema.toDynamoValue("description", ideaUpdateAdmin.getDescription())));
            }
            String descriptionAsPlainText = sanitizer.richHtmlToPlaintext(ideaUpdateAdmin.getDescription());
            if (searchEngine.isWriteElastic()) {
                indexUpdatesElastic.put("description", descriptionAsPlainText);
            }
            if (searchEngine.isWriteMysql()) {
                indexUpdatesMysql.setDescription(descriptionAsPlainText);
            }
        }
        if (isResponseAuthorChanged(projectId, ideaId, ideaUpdateAdmin, responseAuthor)) {
            updateItemSpec.addAttributeUpdate(new AttributeUpdate("responseEdited")
                    .put(ideaSchema.toDynamoValue("responseEdited", Instant.now())));
            // Without a known author, the previous one must not be left on text they did not write
            Map<String, String> authorUpdates = Maps.newHashMap();
            authorUpdates.put("responseAuthorUserId", responseAuthor.map(UserModel::getUserId).orElse(null));
            authorUpdates.put("responseAuthorName", responseAuthor.map(UserModel::getName).orElse(null));
            authorUpdates.put("responseAuthorPic", responseAuthor.map(UserModel::getPic).orElse(null));
            authorUpdates.put("responseAuthorPicUrl", responseAuthor.map(UserModel::getPicUrl).orElse(null));
            authorUpdates.forEach((attribute, value) -> updateItemSpec.addAttributeUpdate(value == null
                    ? new AttributeUpdate(attribute).delete()
                    : new AttributeUpdate(attribute).put(ideaSchema.toDynamoValue(attribute, value))));
            if (searchEngine.isWriteElastic()) {
                indexUpdatesElastic.put("responseAuthorUserId", Strings.nullToEmpty(authorUpdates.get("responseAuthorUserId")));
                indexUpdatesElastic.put("responseAuthorName", Strings.nullToEmpty(authorUpdates.get("responseAuthorName")));
            }
            if (searchEngine.isWriteMysql()) {
                indexUpdatesMysql.setResponseauthoruserid(authorUpdates.get("responseAuthorUserId"));
                indexUpdatesMysql.setResponseauthorname(authorUpdates.get("responseAuthorName"));
            }
        }
        if (ideaUpdateAdmin.getResponse() != null) {
            if (ideaUpdateAdmin.getResponse().isEmpty()) {
                updateItemSpec.addAttributeUpdate(new AttributeUpdate("response").delete());
                if (searchEngine.isWriteElastic()) {
                    indexUpdatesElastic.put("response", "");
                }
                if (searchEngine.isWriteMysql()) {
                    indexUpdatesMysql.setResponse(null);
                }
            } else {
                updateItemSpec.addAttributeUpdate(new AttributeUpdate("response")
                        .put(ideaSchema.toDynamoValue("response", ideaUpdateAdmin.getResponse())));
                String responseAsPlainText = sanitizer.richHtmlToPlaintext(ideaUpdateAdmin.getResponse());
                if (searchEngine.isWriteElastic()) {
                    indexUpdatesElastic.put("response", responseAsPlainText);
                }
                if (searchEngine.isWriteMysql()) {
                    indexUpdatesMysql.setResponse(responseAsPlainText);
                }
            }
        }
        if (ideaUpdateAdmin.getStatusId() != null) {
            updateItemSpec.addAttributeUpdate(new AttributeUpdate("statusId")
                    .put(ideaSchema.toDynamoValue("statusId", ideaUpdateAdmin.getStatusId())));
            if (searchEngine.isWriteElastic()) {
                indexUpdatesElastic.put("statusId", ideaUpdateAdmin.getStatusId());
            }
            if (searchEngine.isWriteMysql()) {
                indexUpdatesMysql.setStatusid(ideaUpdateAdmin.getStatusId());
            }
        }
        if (ideaUpdateAdmin.getTagIds() != null) {
            ImmutableSet<String> tagIds = ImmutableSet.copyOf(ideaUpdateAdmin.getTagIds());
            if (tagIds.isEmpty()) {
                updateItemSpec.addAttributeUpdate(new AttributeUpdate("tagIds")
                        .delete());
            } else {
                updateItemSpec.addAttributeUpdate(new AttributeUpdate("tagIds")
                        .put(ideaSchema.toDynamoValue("tagIds", tagIds)));
            }
            if (searchEngine.isWriteElastic()) {
                indexUpdatesElastic.put("tagIds", tagIds);
            }
            if (searchEngine.isWriteMysql()) {
                isTagsChangedMysql = true;
            }
        }
        if (ideaUpdateAdmin.getFundGoal() != null) {
            updateItemSpec.addAttributeUpdate(new AttributeUpdate("fundGoal")
                    .put(ideaSchema.toDynamoValue("fundGoal", ideaUpdateAdmin.getFundGoal())));
            if (searchEngine.isWriteElastic()) {
                indexUpdatesElastic.put("fundGoal", ideaUpdateAdmin.getFundGoal());
            }
            if (searchEngine.isWriteMysql()) {
                indexUpdatesMysql.setFundgoal(ideaUpdateAdmin.getFundGoal());
            }
        }
        if (ideaUpdateAdmin.getOrder() != null) {
            updateItemSpec.addAttributeUpdate(new AttributeUpdate("order")
                    .put(ideaSchema.toDynamoValue("order", ideaUpdateAdmin.getOrder())));
            if (searchEngine.isWriteElastic()) {
                indexUpdatesElastic.put("order", ideaUpdateAdmin.getOrder());
            }
            if (searchEngine.isWriteMysql()) {
                indexUpdatesMysql.setOrder(ideaUpdateAdmin.getOrder());
            }
        }
        if (ideaUpdateAdmin.getVisibility() != null) {
            updateItemSpec.addAttributeUpdate(new AttributeUpdate("visibility")
                    .put(ideaSchema.toDynamoValue("visibility", ideaUpdateAdmin.getVisibility())));
            if (searchEngine.isWriteElastic()) {
                indexUpdatesElastic.put("visibility", ideaUpdateAdmin.getVisibility().name());
            }
            if (searchEngine.isWriteMysql()) {
                indexUpdatesMysql.setVisibility(ideaUpdateAdmin.getVisibility().name());
            }
        }
        if (ideaUpdateAdmin.getAdminNotes() != null) {
            if (Strings.isNullOrEmpty(ideaUpdateAdmin.getAdminNotes())) {
                updateItemSpec.addAttributeUpdate(new AttributeUpdate("adminNotes").delete());
            } else {
                updateItemSpec.addAttributeUpdate(new AttributeUpdate("adminNotes")
                        .put(ideaSchema.toDynamoValue("adminNotes", ideaUpdateAdmin.getAdminNotes())));
            }
            // adminNotes is intentionally not indexed in ElasticSearch/MySQL to prevent
            // accidental exposure through search results
        }
        if (ideaUpdateAdmin.getExternalUrl() != null) {
            if (ideaUpdateAdmin.getExternalUrl().isEmpty()) {
                updateItemSpec.addAttributeUpdate(new AttributeUpdate("externalUrl").delete());
            } else {
                updateItemSpec.addAttributeUpdate(new AttributeUpdate("externalUrl")
                        .put(ideaSchema.toDynamoValue("externalUrl", ideaUpdateAdmin.getExternalUrl())));
            }
        }

        IdeaModel idea;
        try {
            idea = ideaSchema.fromItem(ideaSchema.table().updateItem(updateItemSpec).getItem());
        } catch (ConditionalCheckFailedException ex) {
            throw new ApiException(Response.Status.NOT_FOUND, "Post not found", ex);
        }

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        if (searchEngine.isWriteElastic()) {
            if (indexUpdatesElastic.size() > 0) {
                elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId), idea.getIdeaId())
                                .doc(gson.toJson(indexUpdatesElastic), XContentType.JSON)
                                .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                        RequestOptions.DEFAULT,
                        searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexIdea(f, projectId, ideaId))
                                : ActionListeners.onFailureRetry(() -> indexIdea(projectId, ideaId)));
            } else if (searchEngine.isReadElastic()) {
                indexingFuture.set(null);
            }
        }
        if (searchEngine.isWriteMysql()) {
            List<CompletionStage<?>> completionStages = Lists.newArrayList();
            if (isTagsChangedMysql) {
                completionStages.add(indexTagsMysql(projectId, ideaId));
            }
            if (indexUpdatesMysql.changed()) {
                CompletionStage<Integer> completionStage = mysql.get().update(JooqIdea.IDEA)
                        .set(indexUpdatesMysql)
                        .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                                .and(JooqIdea.IDEA.POSTID.eq(ideaId)))
                        .executeAsync();
                completionStages.add(completionStage);
            }
            if (searchEngine.isReadMysql()) {
                if (completionStages.isEmpty()) {
                    indexingFuture.set(null);
                } else {
                    CompletionStageUtil.toSettableFuture(indexingFuture, completionStages);
                }
            } else {
                CompletionStageUtil.logFailure(completionStages);
            }
        }

        return new IdeaAndIndexingFuture(idea, indexingFuture);
    }

    @Override
    public void updateAuthor(String projectId, ImmutableMap<String, String> newUserIds, @Nullable String name, @Nullable String pic, @Nullable String picUrl) {
        if (newUserIds.isEmpty()) {
            return;
        }
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        getIdeaIdsWrittenBy(projectId, newUserIds.keySet()).forEach(ideaId -> {
            Map<String, Object> indexUpdatesElastic = Maps.newHashMap();
            getIdea(projectId, ideaId).ifPresent(idea -> {
                if (newUserIds.containsKey(idea.getAuthorUserId())
                        && updateAuthor(idea, "author", idea.getAuthorUserId(), newUserIds.get(idea.getAuthorUserId()), name, pic, picUrl)) {
                    indexUpdatesElastic.put("authorUserId", newUserIds.get(idea.getAuthorUserId()));
                    indexUpdatesElastic.put("authorName", orNull(name));
                }
                if (idea.getResponseAuthorUserId() != null && newUserIds.containsKey(idea.getResponseAuthorUserId())
                        && updateAuthor(idea, "responseAuthor", idea.getResponseAuthorUserId(), newUserIds.get(idea.getResponseAuthorUserId()), name, pic, picUrl)) {
                    indexUpdatesElastic.put("responseAuthorUserId", newUserIds.get(idea.getResponseAuthorUserId()));
                    indexUpdatesElastic.put("responseAuthorName", orNull(name));
                }
            });
            if (searchEngine.isWriteElastic() && !indexUpdatesElastic.isEmpty()) {
                elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId), ideaId)
                                .doc(gson.toJson(indexUpdatesElastic), XContentType.JSON),
                        RequestOptions.DEFAULT,
                        ActionListeners.onFailureRetry(() -> indexIdea(projectId, ideaId)));
            }
        });
        if (searchEngine.isWriteMysql()) {
            newUserIds.forEach((userId, newUserId) -> {
                mysql.get().update(JooqIdea.IDEA)
                        .set(JooqIdea.IDEA.AUTHORNAME, name)
                        .set(JooqIdea.IDEA.AUTHORUSERID, MysqlUtil.toAuthorUserId(newUserId))
                        .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                                .and(JooqIdea.IDEA.AUTHORUSERID.eq(MysqlUtil.toAuthorUserId(userId))))
                        .execute();
                mysql.get().update(JooqIdea.IDEA)
                        .set(JooqIdea.IDEA.RESPONSEAUTHORNAME, name)
                        .set(JooqIdea.IDEA.RESPONSEAUTHORUSERID, newUserId)
                        .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                                .and(JooqIdea.IDEA.RESPONSEAUTHORUSERID.eq(userId)))
                        .execute();
            });
        }
    }

    private Collection<String> getIdeaIdsWrittenBy(String projectId, ImmutableCollection<String> userIds) {
        if (!projectStore.getSearchEngineForProject(projectId).isReadElastic()) {
            return mysql.get().select(JooqIdea.IDEA.POSTID)
                    .from(JooqIdea.IDEA)
                    .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                            .and(JooqIdea.IDEA.AUTHORUSERID.in(Collections2.transform(userIds, MysqlUtil::toAuthorUserId))
                                    .or(JooqIdea.IDEA.RESPONSEAUTHORUSERID.in(userIds))))
                    .fetch(JooqIdea.IDEA.POSTID);
        }
        Set<String> ideaIds = Sets.newLinkedHashSet();
        Optional<String> cursorOpt = Optional.empty();
        boolean hasProgress;
        do {
            ElasticUtil.SearchResponseWithCursor response = elasticUtil.searchWithCursor(
                    new SearchRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId)).source(new SearchSourceBuilder()
                            .query(QueryBuilders.boolQuery()
                                    .should(QueryBuilders.termsQuery("authorUserId", userIds))
                                    .should(QueryBuilders.termsQuery("responseAuthorUserId", userIds))
                                    .minimumShouldMatch(1))),
                    cursorOpt, ImmutableList.of(), Optional.empty(), true, Optional.empty(), configSearch, ImmutableSet.of());
            hasProgress = false;
            for (SearchHit hit : response.getSearchResponse().getHits().getHits()) {
                hasProgress |= ideaIds.add(hit.getId());
            }
            cursorOpt = response.getCursorOpt();
        } while (cursorOpt.isPresent() && hasProgress);
        return ideaIds;
    }

    /** @return False if it was deleted or written by someone else meanwhile */
    private boolean updateAuthor(IdeaModel idea, String attributePrefix, String userId, String newUserId, @Nullable String name, @Nullable String pic, @Nullable String picUrl) {
        List<String> setUpdates = Lists.newArrayList("#userId = :newUserId");
        List<String> removeUpdates = Lists.newArrayList();
        Map<String, String> nameMap = Maps.newHashMap(Map.of("#userId", attributePrefix + "UserId"));
        Map<String, Object> valMap = Maps.newHashMap(Map.of(":userId", userId, ":newUserId", newUserId));
        setOrRemove(attributePrefix + "Name", name, setUpdates, removeUpdates, nameMap, valMap);
        setOrRemove(attributePrefix + "Pic", pic, setUpdates, removeUpdates, nameMap, valMap);
        setOrRemove(attributePrefix + "PicUrl", picUrl, setUpdates, removeUpdates, nameMap, valMap);
        try {
            ideaSchema.table().updateItem(new UpdateItemSpec()
                    .withPrimaryKey(ideaSchema.primaryKey(idea))
                    .withConditionExpression("#userId = :userId")
                    .withUpdateExpression(toUpdateExpression(setUpdates, removeUpdates))
                    .withNameMap(nameMap)
                    .withValueMap(valMap));
            return true;
        } catch (ConditionalCheckFailedException ex) {
            return false;
        }
    }

    static void setOrRemove(String attribute, @Nullable String value, List<String> setUpdates, List<String> removeUpdates, Map<String, String> nameMap, Map<String, Object> valMap) {
        nameMap.put("#" + attribute, attribute);
        if (Strings.isNullOrEmpty(value)) {
            removeUpdates.add("#" + attribute);
        } else {
            valMap.put(":" + attribute, value);
            setUpdates.add("#" + attribute + " = :" + attribute);
        }
    }

    static String toUpdateExpression(List<String> setUpdates, List<String> removeUpdates) {
        return (setUpdates.isEmpty() ? "" : "SET " + String.join(", ", setUpdates))
                + (removeUpdates.isEmpty() ? "" : " REMOVE " + String.join(", ", removeUpdates));
    }

    /** Not when a vote is taken back, by then the user may be deleted */
    private void updateVoteBloom(IdeaModel idea, String userId, VoteValue vote) {
        if (vote != VoteValue.None && !userId.equals(idea.getAuthorUserId())) {
            userStore.userVoteUpdateBloom(idea.getProjectId(), userId, idea.getIdeaId());
        }
    }

    private void updateExpressBloom(IdeaModel idea, String userId, ImmutableSet<String> expressions) {
        if (!expressions.isEmpty() && !userId.equals(idea.getAuthorUserId())) {
            userStore.userExpressUpdateBloom(idea.getProjectId(), userId, idea.getIdeaId());
        }
    }

    @Override
    public IdeaAndIndexingFuture voteIdea(String projectId, String ideaId, String userId, VoteValue vote) {
        VoteValue votePrev = voteStore.vote(projectId, userId, ideaId, vote);
        if (vote == votePrev) {
            IdeaModel idea = getIdea(projectId, ideaId).orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Idea not found"));
            // It may have failed the first time
            updateVoteBloom(idea, userId, vote);
            return new IdeaAndIndexingFuture(idea, Futures.immediateFuture(null));
        }

        HashMap<String, String> nameMap = Maps.newHashMap();
        HashMap<String, Object> valMap = Maps.newHashMap();
        valMap.put(":zero", 0);
        List<String> setUpdates = Lists.newArrayList();

        int voteDiff = vote.getValue() - votePrev.getValue();
        if (voteDiff != 0) {
            nameMap.put("#voteValue", "voteValue");
            valMap.put(":voteDiff", voteDiff);
            setUpdates.add("#voteValue = if_not_exists(#voteValue, :zero) + :voteDiff");
        }

        int votersCountDiff = Math.abs(vote.getValue()) - Math.abs((votePrev.getValue()));
        if (votersCountDiff != 0) {
            nameMap.put("#votersCount", "votersCount");
            valMap.put(":votersCountDiff", votersCountDiff);
            setUpdates.add("#votersCount = if_not_exists(#votersCount, :zero) + :votersCountDiff");
        }

        String updateExpression = "SET " + String.join(", ", setUpdates);
        log.trace("VoteIdea expression: {}", updateExpression);

        IdeaModel idea = updateUnmergedIdea(projectId, ideaId, vote == VoteValue.None, updateExpression, nameMap, valMap,
                () -> voteStore.vote(projectId, userId, ideaId, VoteValue.None),
                () -> voteStore.vote(projectId, userId, ideaId, votePrev));

        updateVoteBloom(idea, userId, vote);

        boolean updateTrend = false;
        Map<String, Object> indexUpdatesElastic = Maps.newHashMap();
        Map<Object, Object> indexUpdatesMysql = Maps.newHashMap();
        if (voteDiff != 0) {
            updateTrend = true;
            indexUpdatesElastic.put("voteValue", orNull(idea.getVoteValue()));
            indexUpdatesMysql.put(JooqIdea.IDEA.VOTEVALUE, idea.getVoteValue());
            indexUpdatesMysql.put(JooqIdea.IDEA.TRENDSCORE, trendScoreNextMysql());
        }
        if (votersCountDiff != 0) {
            indexUpdatesElastic.put("votersCount", orNull(idea.getVotersCount()));
            indexUpdatesMysql.put(JooqIdea.IDEA.VOTERSCOUNT, idea.getVotersCount());
        }

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            if (!indexUpdatesElastic.isEmpty() || updateTrend) {
                UpdateRequest updateRequest = new UpdateRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId), idea.getIdeaId());
                if (updateTrend) {
                    updateRequest.script(ElasticScript.EXP_DECAY.toScript(ImmutableMap.of(
                            "decayPeriodInMillis", EXP_DECAY_PERIOD_MILLIS,
                            "timeInMillis", System.currentTimeMillis(),
                            "extraUpdates", indexUpdatesElastic)));
                } else {
                    updateRequest.doc(gson.toJson(indexUpdatesElastic), XContentType.JSON);
                }
                elastic.get().updateAsync(updateRequest.setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                        RequestOptions.DEFAULT,
                        searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexIdea(f, projectId, ideaId))
                                : ActionListeners.onFailureRetry(() -> indexIdea(projectId, ideaId)));
            } else if (searchEngine.isReadElastic()) {
                indexingFuture.set(null);
            }
        }
        if (searchEngine.isWriteMysql()) {
            if (!indexUpdatesMysql.isEmpty()) {
                CompletionStage<Integer> completionStage = mysql.get().update(JooqIdea.IDEA)
                        .set(indexUpdatesMysql)
                        .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                                .and(JooqIdea.IDEA.POSTID.eq(ideaId)))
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

        return new IdeaAndIndexingFuture(idea, indexingFuture);
    }

    @Override
    public IdeaAndExpressionsAndIndexingFuture expressIdeaSet(String projectId, String ideaId, String userId, Function<String, Double> expressionToWeightMapper, Optional<String> expressionOpt) {
        ImmutableSet<String> expressionsPrev = voteStore.express(projectId, userId, ideaId, expressionOpt);
        ImmutableSet<String> expressions = expressionOpt.map(ImmutableSet::of).orElse(ImmutableSet.of());

        if (expressionsPrev.equals(expressions)) {
            IdeaModel idea = getIdea(projectId, ideaId).orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Idea not found"));
            updateExpressBloom(idea, userId, expressions);
            return new IdeaAndExpressionsAndIndexingFuture(expressions, idea, Futures.immediateFuture(null));
        }

        SetView<String> expressionsAdded = Sets.difference(expressions, expressionsPrev);
        SetView<String> expressionsRemoved = Sets.difference(expressionsPrev, expressions);

        HashMap<String, String> nameMap = Maps.newHashMap();
        HashMap<String, Object> valMap = Maps.newHashMap();
        valMap.put(":one", 1);
        valMap.put(":zero", 0);

        double expressionsValueDiff = 0d;
        List<String> setUpdates = Lists.newArrayList();

        int expressionAddedCounter = 0;
        for (String expressionAdded : expressionsAdded) {
            String nameValue = "#exprAdd" + expressionAddedCounter++;
            nameMap.put(nameValue, expressionAdded);
            setUpdates.add("expressions." + nameValue + " = if_not_exists(expressions." + nameValue + ", :zero) + :one");
            expressionsValueDiff += expressionToWeightMapper.apply(expressionAdded);
        }

        int expressionRemovedCounter = 0;
        for (String expressionRemoved : expressionsRemoved) {
            String nameValue = "#exprRem" + expressionRemovedCounter++;
            nameMap.put(nameValue, expressionRemoved);
            setUpdates.add("expressions." + nameValue + " = if_not_exists(expressions." + nameValue + ", :zero) - :one");
            expressionsValueDiff -= expressionToWeightMapper.apply(expressionRemoved);
        }

        if (expressionsValueDiff != 0d) {
            nameMap.put("#expressionsValue", "expressionsValue");
            valMap.put(":expValDiff", Math.abs(expressionsValueDiff));
            setUpdates.add("#expressionsValue = if_not_exists(#expressionsValue, :zero) " + (expressionsValueDiff > 0 ? "+" : "-") + " :expValDiff");
        }

        String updateExpression = "SET " + String.join(", ", setUpdates);
        log.trace("ExpressIdeaSet expression: {}", updateExpression);

        IdeaModel idea = removeUnusedExpressions(updateUnmergedIdea(projectId, ideaId, expressionsAdded.isEmpty(), updateExpression, nameMap, valMap,
                () -> voteStore.express(projectId, userId, ideaId, Optional.empty()),
                () -> {
                    voteStore.expressMultiRemove(projectId, userId, ideaId, expressionsAdded.immutableCopy());
                    if (!expressionsRemoved.isEmpty()) {
                        voteStore.expressMultiAdd(projectId, userId, ideaId, expressionsRemoved.immutableCopy());
                    }
                }), expressionsRemoved);

        updateExpressBloom(idea, userId, expressions);

        Map<String, Object> indexUpdatesElastic = Maps.newHashMap();
        Map<Object, Object> indexUpdatesMysql = Maps.newHashMap();
        indexUpdatesElastic.put("expressions", idea.getExpressions().keySet());
        if (expressionsValueDiff != 0d) {
            indexUpdatesElastic.put("expressionsValue", idea.getExpressionsValue());
            indexUpdatesMysql.put(JooqIdea.IDEA.EXPRESSIONSVALUE, idea.getExpressionsValue());
            indexUpdatesMysql.put(JooqIdea.IDEA.TRENDSCORE, trendScoreNextMysql());
        }

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId), idea.getIdeaId())
                            .script(ElasticScript.EXP_DECAY.toScript(ImmutableMap.of(
                                    "decayPeriodInMillis", EXP_DECAY_PERIOD_MILLIS,
                                    "timeInMillis", System.currentTimeMillis(),
                                    "extraUpdates", indexUpdatesElastic)))
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexIdea(f, projectId, ideaId))
                            : ActionListeners.onFailureRetry(() -> indexIdea(projectId, ideaId)));
        }
        if (searchEngine.isWriteMysql()) {
            if (!indexUpdatesMysql.isEmpty()) {
                CompletionStage<Integer> completionStage = mysql.get().update(JooqIdea.IDEA)
                        .set(indexUpdatesMysql)
                        .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                                .and(JooqIdea.IDEA.POSTID.eq(ideaId)))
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

        return new IdeaAndExpressionsAndIndexingFuture(expressions, idea, indexingFuture);
    }

    @Override
    public IdeaAndExpressionsAndIndexingFuture expressIdeaAdd(String projectId, String ideaId, String userId, Function<String, Double> expressionToWeightMapper, String expression) {
        ImmutableSet<String> expressionsPrev = voteStore.expressMultiAdd(projectId, userId, ideaId, ImmutableSet.of(expression));

        if (expressionsPrev.contains(expression)) {
            IdeaModel idea = getIdea(projectId, ideaId).orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Idea not found"));
            updateExpressBloom(idea, userId, expressionsPrev);
            return new IdeaAndExpressionsAndIndexingFuture(expressionsPrev, idea, Futures.immediateFuture(null));
        }

        double expressionValueDiff = expressionToWeightMapper.apply(expression);
        IdeaModel idea = updateUnmergedIdea(projectId, ideaId, false,
                "SET expressions.#exprAdd = if_not_exists(expressions.#exprAdd, :zero) + :one, expressionsValue = if_not_exists(expressionsValue, :zero) " + (expressionValueDiff > 0 ? "+" : "-") + " :val",
                Map.of("#exprAdd", expression),
                Map.of(":val", Math.abs(expressionValueDiff), ":one", 1, ":zero", 0),
                () -> voteStore.express(projectId, userId, ideaId, Optional.empty()),
                () -> voteStore.expressMultiRemove(projectId, userId, ideaId, ImmutableSet.of(expression)));

        updateExpressBloom(idea, userId, ImmutableSet.of(expression));

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            Map<String, Object> indexUpdates = Maps.newHashMap();
            indexUpdates.put("expressions", idea.getExpressions().keySet());
            indexUpdates.put("expressionsValue", idea.getExpressionsValue());
            elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId), idea.getIdeaId())
                            .script(ElasticScript.EXP_DECAY.toScript(ImmutableMap.of(
                                    "decayPeriodInMillis", EXP_DECAY_PERIOD_MILLIS,
                                    "timeInMillis", System.currentTimeMillis(),
                                    "extraUpdates", indexUpdates)))
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexIdea(f, projectId, ideaId))
                            : ActionListeners.onFailureRetry(() -> indexIdea(projectId, ideaId)));
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().update(JooqIdea.IDEA)
                    .set(JooqIdea.IDEA.EXPRESSIONSVALUE, idea.getExpressionsValue())
                    .set(JooqIdea.IDEA.TRENDSCORE, trendScoreNextMysql())
                    .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                            .and(JooqIdea.IDEA.POSTID.eq(ideaId)))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return new IdeaAndExpressionsAndIndexingFuture(
                ImmutableSet.<String>builder()
                        .addAll(expressionsPrev)
                        .add(expression)
                        .build(),
                idea, indexingFuture);
    }

    @Override
    public IdeaAndExpressionsAndIndexingFuture expressIdeaRemove(String projectId, String ideaId, String userId, Function<String, Double> expressionToWeightMapper, String expression) {
        ImmutableSet<String> expressionsPrev = voteStore.expressMultiRemove(projectId, userId, ideaId, ImmutableSet.of(expression));

        if (!expressionsPrev.contains(expression)) {
            return new IdeaAndExpressionsAndIndexingFuture(expressionsPrev, getIdea(projectId, ideaId).orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Idea not found")), Futures.immediateFuture(null));
        }

        double expressionValueDiff = -expressionToWeightMapper.apply(expression);
        IdeaModel idea = removeUnusedExpressions(updateExistingIdea(projectId, ideaId,
                "SET expressions.#exprRem = if_not_exists(expressions.#exprRem, :zero) - :one, expressionsValue = if_not_exists(expressionsValue, :zero) " + (expressionValueDiff > 0 ? "+" : "-") + " :val",
                Map.of("#exprRem", expression),
                Map.of(":val", Math.abs(expressionValueDiff), ":one", 1, ":zero", 0),
                () -> voteStore.express(projectId, userId, ideaId, Optional.empty())), ImmutableSet.of(expression));

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            Map<String, Object> indexUpdates = Maps.newHashMap();
            indexUpdates.put("expressions", idea.getExpressions().keySet());
            indexUpdates.put("expressionsValue", idea.getExpressionsValue());
            elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId), idea.getIdeaId())
                            .script(ElasticScript.EXP_DECAY.toScript(ImmutableMap.of(
                                    "decayPeriodInMillis", EXP_DECAY_PERIOD_MILLIS,
                                    "timeInMillis", System.currentTimeMillis(),
                                    "extraUpdates", indexUpdates)))
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexIdea(f, projectId, ideaId))
                            : ActionListeners.onFailureRetry(() -> indexIdea(projectId, ideaId)));
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().update(JooqIdea.IDEA)
                    .set(JooqIdea.IDEA.EXPRESSIONSVALUE, idea.getExpressionsValue())
                    .set(JooqIdea.IDEA.TRENDSCORE, trendScoreNextMysql())
                    .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                            .and(JooqIdea.IDEA.POSTID.eq(ideaId)))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return new IdeaAndExpressionsAndIndexingFuture(
                ImmutableSet.copyOf(Sets.difference(expressionsPrev, ImmutableSet.of(expression))),
                idea, indexingFuture);
    }

    /**
     * Expressions no longer used by anyone would otherwise stay in the post forever.
     */
    private IdeaModel removeUnusedExpressions(IdeaModel idea, Collection<String> expressions) {
        IdeaModel ideaUpdated = idea;
        for (String expression : expressions) {
            Long count = ideaUpdated.getExpressions() == null ? null : ideaUpdated.getExpressions().get(expression);
            if (count == null || count > 0L) {
                continue;
            }
            try {
                ideaUpdated = ideaSchema.fromItem(ideaSchema.table().updateItem(new UpdateItemSpec()
                                .withPrimaryKey(ideaSchema.primaryKey(Map.of(
                                        "projectId", idea.getProjectId(),
                                        "ideaId", idea.getIdeaId())))
                                .withReturnValues(ReturnValue.ALL_NEW)
                                .withNameMap(Map.of("#expr", expression))
                                .withValueMap(Map.of(":zero", 0))
                                .withConditionExpression("expressions.#expr <= :zero")
                                .withUpdateExpression("REMOVE expressions.#expr"))
                        .getItem());
            } catch (ConditionalCheckFailedException ex) {
                // Someone else just used or removed this expression
            }
        }
        return ideaUpdated;
    }

    @Override
    public IdeaTransactionAndIndexingFuture fundIdea(String projectId, String ideaId, String userId, long fundDiff, String transactionType, String summary) {
        if (fundDiff == 0L) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Cannot fund zero");
        }

        TransactionAndFundPrevious transactionAndFundPrevious = voteStore.fund(projectId, userId, ideaId, fundDiff, transactionType, summary);
        boolean hasFundedBefore = transactionAndFundPrevious.getFundAmountPrevious() > 0L;
        long resultingFundAmount = transactionAndFundPrevious.getFundAmountPrevious() + fundDiff;

        HashMap<String, String> nameMap = Maps.newHashMap();
        HashMap<String, Object> valMap = Maps.newHashMap();
        valMap.put(":zero", 0);
        List<String> setUpdates = Lists.newArrayList();

        nameMap.put("#funded", "funded");
        valMap.put(":fundDiff", fundDiff);
        setUpdates.add("#funded = if_not_exists(#funded, :zero) + :fundDiff");

        if (!hasFundedBefore && resultingFundAmount != 0L) {
            nameMap.put("#fundersCount", "fundersCount");
            valMap.put(":one", 1);
            setUpdates.add("#fundersCount = if_not_exists(#fundersCount, :zero) + :one");
        } else if (hasFundedBefore && resultingFundAmount == 0L) {
            nameMap.put("#fundersCount", "fundersCount");
            valMap.put(":one", 1);
            setUpdates.add("#fundersCount = if_not_exists(#fundersCount, :zero) - :one");
        }

        String updateExpression = "SET " + String.join(", ", setUpdates);
        log.trace("FundIdea expression: {}", updateExpression);

        IdeaModel idea = updateUnmergedIdea(projectId, ideaId, fundDiff < 0L, updateExpression, nameMap, valMap, () -> {
            if (fundDiff < 0L) {
                // Already taken from the post, caller will not get to give it to the user
                userStore.updateUserBalance(projectId, userId, -fundDiff, Optional.empty());
            }
            // Whoever takes the fund record gives the refund, deletion of the post may have done so already
            refundFund(projectId, ideaId, userId, refundSummary("deleted", Optional.empty()));
        }, () -> {
            try {
                voteStore.fund(projectId, userId, ideaId, -fundDiff, transactionType, summary);
            } catch (ConditionalCheckFailedException ex) {
                // Merge has already moved it to the parent, where the user can take it back
                return;
            }
            // Already taken from the user, caller will not get to give it to the post
            userStore.updateUserBalance(projectId, userId, fundDiff, Optional.empty());
        });

        Map<String, Object> indexUpdatesElastic = Maps.newHashMap();
        JooqIdeaRecord indexUpdatesMysql = JooqIdea.IDEA.newRecord();
        List<Query> indexQueriesMysql = Lists.newArrayList();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        ImmutableMap.Builder<String, Object> scriptParamsBuilder = ImmutableMap.builder();
        if (searchEngine.isWriteElastic()) {
            scriptParamsBuilder.put("extraUpdates", indexUpdatesElastic);
            scriptParamsBuilder.put("decayPeriodInMillis", EXP_DECAY_PERIOD_MILLIS);
            scriptParamsBuilder.put("timeInMillis", System.currentTimeMillis());
            indexUpdatesElastic.put("funded", orNull(idea.getFunded()));
        }
        if (searchEngine.isWriteMysql()) {
            indexUpdatesMysql.setFunded(idea.getFunded());
        }
        if (!hasFundedBefore && resultingFundAmount != 0L) {
            if (searchEngine.isWriteElastic()) {
                indexUpdatesElastic.put("fundersCount", idea.getFundersCount());
                scriptParamsBuilder.put("extraArrayAdditions",
                        ImmutableMap.of("funderUserIds", userId));
            }
            if (searchEngine.isWriteMysql()) {
                indexUpdatesMysql.setFunderscount(idea.getFundersCount());
                indexQueriesMysql.add(funderToMysqlInsert(projectId, ideaId, userId));
            }
        } else if (hasFundedBefore && resultingFundAmount == 0L) {

            if (searchEngine.isWriteElastic()) {
                indexUpdatesElastic.put("fundersCount", idea.getFundersCount());
                scriptParamsBuilder.put("extraArrayDeletions",
                        ImmutableMap.of("funderUserIds", userId));
            }
            if (searchEngine.isWriteMysql()) {
                indexUpdatesMysql.setFunderscount(idea.getFundersCount());
                indexQueriesMysql.add(mysql.get().deleteFrom(JooqIdeaFunders.IDEA_FUNDERS)
                        .where(JooqIdeaFunders.IDEA_FUNDERS.PROJECTID.eq(projectId)
                                .and(JooqIdeaFunders.IDEA_FUNDERS.POSTID.eq(ideaId))
                                .and(JooqIdeaFunders.IDEA_FUNDERS.FUNDERUSERID.eq(userId))));
            }
        }

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        if (searchEngine.isWriteElastic()) {
            elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId), idea.getIdeaId())
                            .script(ElasticScript.EXP_DECAY.toScript(scriptParamsBuilder.build()))
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexIdea(f, projectId, ideaId))
                            : ActionListeners.onFailureRetry(() -> indexIdea(projectId, ideaId)));
        }
        if (searchEngine.isWriteMysql()) {
            List<CompletionStage<?>> completionStages = Lists.newArrayList();
            completionStages.add(mysql.get().update(JooqIdea.IDEA)
                    .set(indexUpdatesMysql)
                    .set(JooqIdea.IDEA.TRENDSCORE, trendScoreNextMysql())
                    .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                            .and(JooqIdea.IDEA.POSTID.eq(ideaId)))
                    .executeAsync());
            if (!indexQueriesMysql.isEmpty()) {
                indexQueriesMysql.stream()
                        .map(Query::executeAsync)
                        .forEach(completionStages::add);
            }
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStages);
            } else {
                CompletionStageUtil.logFailure(completionStages);
            }
        }

        return new IdeaTransactionAndIndexingFuture(
                resultingFundAmount,
                idea,
                transactionAndFundPrevious.getTransaction(),
                indexingFuture);
    }

    @Extern
    @Override
    public IdeaAndIndexingFuture incrementIdeaCommentCount(String projectId, String ideaId, boolean incrementChildCount) {
        IdeaModel idea = updateExistingIdea(projectId, ideaId,
                "ADD commentCount :one" + (incrementChildCount ? ", childCommentCount :one" : ""),
                Map.of(),
                Map.of(":one", 1),
                () -> {
                });

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            ImmutableMap.Builder<Object, Object> updates = ImmutableMap.builder();
            updates.put("commentCount", idea.getCommentCount());
            if (incrementChildCount) {
                updates.put("childCommentCount", idea.getChildCommentCount());
            }
            elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId), idea.getIdeaId())
                            .doc(gson.toJson(updates.build()), XContentType.JSON)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexIdea(f, projectId, ideaId))
                            : ActionListeners.onFailureRetry(() -> indexIdea(projectId, ideaId)));
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().update(JooqIdea.IDEA)
                    .set(JooqIdea.IDEA.COMMENTCOUNT, idea.getCommentCount())
                    .set(JooqIdea.IDEA.CHILDCOMMENTCOUNT, idea.getChildCommentCount())
                    .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                            .and(JooqIdea.IDEA.POSTID.eq(ideaId)))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return new IdeaAndIndexingFuture(idea, indexingFuture);
    }

    /**
     * Deletes the post and gives back what others have put into it: posts merged into it become standalone posts
     * again and funders get their credits back.
     */
    private void deleteIdeaAndRelease(String projectId, String ideaId, boolean deleteMerged) {
        ExpressionBuilder expressionBuilder = ideaSchema.expressionBuilder()
                .conditionExists();
        if (!deleteMerged) {
            expressionBuilder.conditionFieldNotExists("mergedToPostId");
        }
        Expression expression = expressionBuilder.build();
        log.trace("delete idea expression {}", expression);

        Optional<IdeaModel> ideaOpt = Optional.empty();
        try {
            ideaOpt = parseIdea(ideaSchema.table().deleteItem(new DeleteItemSpec()
                            .withPrimaryKey(ideaSchema.primaryKey(Map.of(
                                    "projectId", projectId,
                                    "ideaId", ideaId)))
                            .withReturnValues(ReturnValue.ALL_OLD)
                            .withConditionExpression(expression.conditionExpression().orElse(null))
                            .withNameMap(expression.nameMap().orElse(null)))
                    .getItem());
        } catch (ConditionalCheckFailedException ex) {
            if (!deleteMerged && ideaExistsConsistent(projectId, ideaId)) {
                throw new ApiException(Response.Status.CONFLICT, "Cannot delete a merged post", ex);
            }
            // Already deleted
        }

        ideaOpt.ifPresent(this::releaseMergedIdeas);
        refundFunds(projectId, ideaId, ideaOpt);
    }

    private boolean isHiddenFromPublic(IdeaModel idea) {
        return idea.getVisibility() == IdeaVisibility.PRIVATE
                || projectStore.getProject(idea.getProjectId(), true)
                .map(project -> project.isStatusHidden(idea.getCategoryId(), idea.getStatusId()))
                .orElse(false);
    }

    private void releaseMergedIdeas(IdeaModel parentIdea) {
        if (parentIdea.getMergedPostIds().isEmpty()) {
            return;
        }
        // A merged post is as private as its parent, including comments made since
        boolean makePrivate = isHiddenFromPublic(parentIdea);
        parentIdea.getMergedPostIds().forEach(mergedPostId -> {
            try {
                indexIdea(releaseMergedIdea(parentIdea.getProjectId(), mergedPostId, parentIdea.getIdeaId(), makePrivate));
            } catch (ApiException ex) {
                // Deleted or no longer merged
                log.debug("Skipped releasing merged post, projectId {} postId {}", parentIdea.getProjectId(), mergedPostId, ex);
            } catch (RuntimeException ex) {
                log.error("Failed to release merged post, can be unmerged manually, projectId {} postId {} parentPostId {}",
                        parentIdea.getProjectId(), mergedPostId, parentIdea.getIdeaId(), ex);
            }
        });
    }

    private void refundFunds(String projectId, String ideaId, Optional<IdeaModel> ideaOpt) {
        String summary = refundSummary("deleted", ideaOpt);
        // Funds of a merged post were moved to its parent
        long expected = ideaOpt
                .filter(idea -> Strings.isNullOrEmpty(idea.getMergedToPostId()))
                .map(IdeaModel::getFunded)
                .orElse(0L);
        long refunded = 0L;
        for (int attempt = 1; ; attempt++) {
            long left = 0L;
            boolean hasFailed = false;
            Optional<String> cursorOpt = Optional.empty();
            do {
                VoteStore.ListResponse<VoteStore.FundModel> funds = voteStore.fundListByTarget(projectId, ideaId, cursorOpt);
                for (VoteStore.FundModel fund : funds.getItems()) {
                    try {
                        Optional<Long> amountOpt = refundFund(projectId, ideaId, fund.getUserId(), summary);
                        refunded += amountOpt.orElse(0L);
                        // User no longer exists
                        left += amountOpt.isPresent() ? 0L : fund.getFundAmount();
                    } catch (RuntimeException ex) {
                        hasFailed = true;
                        log.warn("Failed to refund, projectId {} postId {} userId {} amount {} attempt {}",
                                projectId, ideaId, fund.getUserId(), fund.getFundAmount(), attempt, ex);
                    }
                }
                cursorOpt = funds.getCursorOpt();
            } while (cursorOpt.isPresent());

            if (!hasFailed && refunded + left >= expected) {
                return;
            }
            if (attempt >= REFUND_ATTEMPTS_MAX) {
                log.error("Refunded less than expected, delete the post again to retry unless the post counter was wrong, projectId {} postId {} expected {} refunded {} deletedUsers {} hasFailed {}",
                        projectId, ideaId, expected, refunded, left, hasFailed);
                return;
            }
            // A recent fund may not be listed yet
            Uninterruptibles.sleepUninterruptibly(200L * attempt, TimeUnit.MILLISECONDS);
        }
    }

    private static String refundSummary(String reason, Optional<IdeaModel> ideaOpt) {
        return "Refund for " + reason + " " + ideaOpt
                .map(idea -> StringUtils.abbreviate(idea.getTitle(), 40))
                .orElse("post");
    }

    /**
     * @return Amount refunded, or empty if user does not exist
     */
    private Optional<Long> refundFund(String projectId, String ideaId, String userId, String summary) {
        Optional<Long> amountOpt = voteStore.fundRefund(projectId, userId, ideaId, TransactionType.VOTE.name(), summary);
        if (amountOpt.isPresent() && amountOpt.get() > 0L) {
            try {
                userStore.indexUserBalance(projectId, userId);
            } catch (RuntimeException ex) {
                log.warn("Failed to index balance after refund, projectId {} userId {}", projectId, userId, ex);
            }
        }
        return amountOpt;
    }

    @Extern
    @Override
    public ListenableFuture<Void> deleteIdea(String projectId, String ideaId, boolean deleteMerged) {
        deleteIdeaAndRelease(projectId, ideaId, deleteMerged);

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            elastic.get().deleteAsync(new DeleteRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId), ideaId)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexIdea(f, projectId, ideaId))
                            : ActionListeners.onFailureRetry(() -> indexIdea(projectId, ideaId)));
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().delete(JooqIdea.IDEA)
                    .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                            .and(JooqIdea.IDEA.POSTID.eq(ideaId)))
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
    public ListenableFuture<Void> deleteIdeas(String projectId, ImmutableCollection<String> ideaIds) {
        if (ideaIds.isEmpty()) {
            return Futures.immediateFuture(null);
        }
        ideaIds.forEach(ideaId -> deleteIdeaAndRelease(projectId, ideaId, true));

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            elastic.get().bulkAsync(new BulkRequest()
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL)
                            .add(ideaIds.stream()
                                    .map(ideaId -> new DeleteRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId), ideaId))
                                    .collect(ImmutableList.toImmutableList())),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.fromFuture(indexingFuture)
                            : ActionListeners.logFailure());
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().delete(JooqIdea.IDEA)
                    .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                            .and(JooqIdea.IDEA.POSTID.in(ideaIds)))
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
    public void markImportedIdeasDeleted(String projectId, ImmutableCollection<String> ideaIds) {
        Iterables.partition(ideaIds.stream()
                        .filter(ideaId -> IMPORTED_IDEA_ID_PREFIXES.stream().anyMatch(ideaId::startsWith))
                        .collect(ImmutableSet.toImmutableSet()), DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(batch -> singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(new TableWriteItems(importedIdeaDeletedSchema.tableName())
                        .withItemsToPut(batch.stream()
                                .map(ideaId -> importedIdeaDeletedSchema.toItem(new ImportedIdeaDeleted(projectId, ideaId)))
                                .collect(ImmutableList.toImmutableList())))));
    }

    @Override
    public void unmarkImportedIdeaDeleted(String projectId, String ideaId) {
        if (IMPORTED_IDEA_ID_PREFIXES.stream().noneMatch(ideaId::startsWith)) {
            return;
        }
        importedIdeaDeletedSchema.table().deleteItem(importedIdeaDeletedSchema.primaryKey(Map.of(
                "projectId", projectId,
                "ideaId", ideaId)));
    }

    @Override
    public boolean isImportedIdeaDeleted(String projectId, String ideaId) {
        return importedIdeaDeletedSchema.table().getItem(new GetItemSpec()
                .withPrimaryKey(importedIdeaDeletedSchema.primaryKey(Map.of(
                        "projectId", projectId,
                        "ideaId", ideaId)))) != null;
    }

    @Extern
    @Override
    public ListenableFuture<Void> deleteAllForProject(String projectId) {
        // Delete markers of deleted imported ideas
        Iterables.partition(StreamSupport.stream(importedIdeaDeletedByProjectIdSchema.index().query(new QuerySpec()
                                        .withHashKey(importedIdeaDeletedByProjectIdSchema.partitionKey(Map.of(
                                                "projectId", projectId)))
                                        .withRangeKeyCondition(new RangeKeyCondition(importedIdeaDeletedByProjectIdSchema.rangeKeyName())
                                                .beginsWith(importedIdeaDeletedByProjectIdSchema.rangeValuePartial(Map.of()))))
                                .pages()
                                .spliterator(), false)
                        .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                        .map(importedIdeaDeletedByProjectIdSchema::fromItem)
                        .filter(deleted -> projectId.equals(deleted.getProjectId()))
                        .map(ImportedIdeaDeleted::getIdeaId)
                        .collect(ImmutableSet.toImmutableSet()), DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(batch -> singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(new TableWriteItems(importedIdeaDeletedSchema.tableName())
                        .withPrimaryKeysToDelete(batch.stream()
                                .map(ideaId -> importedIdeaDeletedSchema.primaryKey(Map.of(
                                        "projectId", projectId,
                                        "ideaId", ideaId)))
                                .toArray(PrimaryKey[]::new)))));

        // Delete ideas
        Iterables.partition(StreamSupport.stream(ideaByProjectIdSchema.index().query(new QuerySpec()
                                        .withHashKey(ideaByProjectIdSchema.partitionKey(Map.of(
                                                "projectId", projectId)))
                                        .withRangeKeyCondition(new RangeKeyCondition(ideaByProjectIdSchema.rangeKeyName())
                                                .beginsWith(ideaByProjectIdSchema.rangeValuePartial(Map.of()))))
                                .pages()
                                .spliterator(), false)
                        .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                        .map(ideaByProjectIdSchema::fromItem)
                        .filter(idea -> projectId.equals(idea.getProjectId()))
                        .map(IdeaModel::getIdeaId)
                        .collect(ImmutableSet.toImmutableSet()), DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(ideaIdsBatch -> {
                    TableWriteItems tableWriteItems = new TableWriteItems(ideaSchema.tableName());
                    ideaIdsBatch.stream()
                            .map(ideaId -> ideaSchema.primaryKey(Map.of(
                                    "ideaId", ideaId,
                                    "projectId", projectId)))
                            .forEach(tableWriteItems::addPrimaryKeyToDelete);
                    singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(tableWriteItems));
                });

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            elastic.get().indices().deleteAsync(new DeleteIndexRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId)),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.fromFuture(indexingFuture)
                            : ActionListeners.logFailure());
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().delete(JooqIdea.IDEA)
                    .where(JooqIdea.IDEA.PROJECTID.eq(projectId))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return indexingFuture;
    }

    private void indexIdea(String projectId, String ideaId) {
        indexIdea(SettableFuture.create(), projectId, ideaId);
    }

    private void indexIdea(SettableFuture<Void> indexingFuture, String projectId, String ideaId) {
        Optional<IdeaModel> ideaOpt = getIdea(projectId, ideaId);
        if (!ideaOpt.isPresent()) {
            SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
            if (searchEngine.isWriteElastic()) {
                elastic.get().deleteAsync(new DeleteRequest(elasticUtil.getIndexName(IDEA_INDEX, projectId), ideaId),
                        RequestOptions.DEFAULT,
                        searchEngine.isReadElastic()
                                ? ActionListeners.fromFuture(indexingFuture)
                                : ActionListeners.logFailure());
            }
            if (searchEngine.isWriteMysql()) {
                CompletionStage<Integer> completionStage = mysql.get().deleteFrom(JooqIdea.IDEA)
                        .where(JooqIdea.IDEA.PROJECTID.eq(projectId)
                                .and(JooqIdea.IDEA.POSTID.eq(ideaId)))
                        .executeAsync();
                if (searchEngine.isReadMysql()) {
                    CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
                } else {
                    CompletionStageUtil.logFailure(completionStage);
                }
            }
        } else {
            indexIdea(indexingFuture, ideaOpt.get());
        }
    }

    private void indexIdea(IdeaModel idea) {
        indexIdea(SettableFuture.create(), idea);
    }

    private void indexIdea(SettableFuture<Void> indexingFuture, IdeaModel idea) {
        indexIdea(indexingFuture, idea, ImmutableSet.of());
    }

    private void indexIdea(SettableFuture<Void> indexingFuture, IdeaModel idea, ImmutableSet<String> fundersMoved) {
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(idea.getProjectId());
        ImmutableSet<String> funderUserIds = getFunderUserIds(idea, fundersMoved);
        if (searchEngine.isWriteElastic()) {
            elastic.get().updateAsync(ideaToEsUpdateRequest(idea, funderUserIds)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic()
                            ? ActionListeners.fromFuture(indexingFuture)
                            : ActionListeners.logFailure());
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysqlUtil.sequentialBatch(ideaToMysqlRecords(idea, funderUserIds));
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }
    }

    private IdeaModel upgradeExpressionsProperty(IdeaModel post) {
        if (post.getExpressions() != null) {
            return post;
        }

        log.info("Updating post {} in project {} with missing expressions property",
                post.getIdeaId(), post.getProjectId());
        try {
            return ideaSchema.fromItem(ideaSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(ideaSchema.primaryKey(Map.of(
                                    "projectId", post.getProjectId(),
                                    "ideaId", post.getIdeaId())))
                            .withReturnValues(ReturnValue.ALL_NEW)
                            .withNameMap(ImmutableMap.of("#expressions", "expressions"))
                            .withValueMap(ImmutableMap.of(":expressions", ideaSchema.toDynamoValue("expressions", ImmutableMap.of())))
                            .withConditionExpression("attribute_exists(authorUserId) AND attribute_not_exists(#expressions)")
                            .withUpdateExpression("SET #expressions = :expressions"))
                    .getItem());
        } catch (ConditionalCheckFailedException ex) {
            // Nothing to do, already fixed
            return post;
        }
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(IdeaStore.class).to(DynamoElasticIdeaStore.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                install(ConfigSystem.configModule(ConfigSearch.class, Names.named("idea")));
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(DynamoElasticIdeaStore.class).asEagerSingleton();
            }
        };
    }
}
