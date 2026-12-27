// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.amazonaws.services.dynamodbv2.AmazonDynamoDB;
import com.amazonaws.services.dynamodbv2.document.Page;
import com.amazonaws.services.dynamodbv2.document.*;
import com.amazonaws.services.dynamodbv2.document.spec.DeleteItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.GetItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.QuerySpec;
import com.amazonaws.services.dynamodbv2.document.spec.PutItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.UpdateItemSpec;
import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.amazonaws.services.dynamodbv2.model.ReturnValue;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.*;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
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
import com.smotana.clearflask.store.*;
import com.smotana.clearflask.store.IdeaStore.IdeaAndIndexingFuture;
import com.smotana.clearflask.store.ProjectStore.SearchEngine;
import com.smotana.clearflask.store.VoteStore.VoteValue;
import com.smotana.clearflask.store.elastic.ActionListeners;
import com.smotana.clearflask.store.elastic.ElasticUtil;
import com.smotana.clearflask.store.mysql.*;
import com.smotana.clearflask.store.mysql.model.routines.JooqVoteWilson;
import com.smotana.clearflask.store.mysql.model.tables.JooqComment;
import com.smotana.clearflask.store.mysql.model.tables.JooqCommentParentId;
import com.smotana.clearflask.store.mysql.model.tables.records.JooqCommentParentIdRecord;
import com.smotana.clearflask.store.mysql.model.tables.records.JooqCommentRecord;
import com.smotana.clearflask.util.ExplicitNull;
import com.smotana.clearflask.util.Extern;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.util.WilsonScoreInterval;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.Expression;
import io.dataspray.singletable.ExpressionBuilder;
import io.dataspray.singletable.IndexSchema;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import lombok.extern.slf4j.Slf4j;
import org.elasticsearch.action.admin.indices.delete.DeleteIndexRequest;
import org.elasticsearch.action.delete.DeleteRequest;
import org.elasticsearch.action.index.IndexRequest;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.action.search.SearchResponse;
import org.elasticsearch.action.support.WriteRequest;
import org.elasticsearch.action.update.UpdateRequest;
import org.elasticsearch.client.RequestOptions;
import org.elasticsearch.client.RestHighLevelClient;
import org.elasticsearch.client.indices.CreateIndexRequest;
import org.elasticsearch.client.indices.GetIndexRequest;
import org.elasticsearch.common.document.DocumentField;
import org.elasticsearch.common.xcontent.XContentType;
import org.elasticsearch.index.query.BoolQueryBuilder;
import org.elasticsearch.index.query.QueryBuilders;
import org.elasticsearch.index.query.ZeroTermsQueryOption;
import org.elasticsearch.index.reindex.DeleteByQueryRequest;
import org.elasticsearch.search.SearchHit;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.elasticsearch.search.sort.SortOrder;
import org.jooq.Table;
import org.jooq.*;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;
import org.jooq.util.mysql.MySQLDataType;
import rx.Observable;

import javax.annotation.Nullable;
import javax.ws.rs.core.Response;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static com.google.common.base.Preconditions.checkArgument;
import static com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider.DYNAMO_READ_BATCH_MAX_SIZE;
import static com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider.DYNAMO_WRITE_BATCH_MAX_SIZE;
import static com.smotana.clearflask.store.mysql.DefaultMysqlProvider.ID_MAX_LENGTH;
import static com.smotana.clearflask.util.ExplicitNull.orNull;
import static org.jooq.SortOrder.ASC;
import static org.jooq.SortOrder.DESC;

@Slf4j
@Singleton
public class DynamoElasticCommentStore extends ManagedService implements CommentStore {

    public interface Config {
        /**
         * Intended for tests. Force immediate index refresh after write request.
         */
        @DefaultValue("false")
        boolean elasticForceRefresh();

        @DefaultValue("3")
        int searchInitialDepthLimit();

        @DefaultValue("20")
        int searchInitialFetchMax();

        @DefaultValue("50")
        int searchSubsequentFetchMax();

        @DefaultValue("0.95")
        double scoreWilsonConfidenceLevel();

        Observable<Double> scoreWilsonConfidenceLevelObservable();

        @DefaultValue("true")
        boolean enableHistograms();
    }

    private static final String COMMENT_INDEX = "comment";
    private static final String COMMENT_PARENT_ID_INDEX = "comment_parent_id";
    private static final long SEARCH_LIMIT_MAX = 50L;

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    @Named("comment")
    private ElasticUtil.ConfigSearch configSearch;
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
    @Named("cursor")
    private ServerSecret serverSecretCursor;
    @Inject
    private Gson gson;
    @Inject
    private IdeaStore ideaStore;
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

    private TableSchema<CommentModel> commentSchema;
    private IndexSchema<CommentModel> commentByProjectIdSchema;
    private WilsonScoreInterval wilsonScoreInterval;

    @Inject
    private void setup() {
        commentSchema = singleTable.parseTableSchema(CommentModel.class);
        commentByProjectIdSchema = singleTable.parseGlobalSecondaryIndexSchema(2, CommentModel.class);

        config.scoreWilsonConfidenceLevelObservable().subscribe(scoreWilsonConfidenceLevel -> wilsonScoreInterval =
                new WilsonScoreInterval(scoreWilsonConfidenceLevel));
        wilsonScoreInterval = new WilsonScoreInterval(config.scoreWilsonConfidenceLevel());
    }

    @Override
    protected ImmutableSet<Class> serviceDependencies() {
        return ImmutableSet.of(DefaultMysqlProvider.class);
    }

    @Override
    protected void serviceStart() throws Exception {
        if (configApp.createIndexesOnStartup()) {
            SearchEngine searchEngine = configApp.defaultSearchEngine();
            if (searchEngine.isWriteMysql()) {
                createIndexMysql();
            }
        }
    }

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
        log.info("Creating Mysql table {}", COMMENT_INDEX);
        //noinspection removal
        mysql.get().createTableIfNotExists(COMMENT_INDEX)
                .column("projectId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("postId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("commentId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("level", SQLDataType.BIGINT.notNull())
                .column("childCommentCount", SQLDataType.BIGINT.notNull())
                .column("authorUserId", SQLDataType.VARCHAR(ID_MAX_LENGTH))
                .column("authorName", SQLDataType.VARCHAR(255))
                .column("authorIsMod", SQLDataType.BOOLEAN)
                .column("created", MoreSQLDataType.DATETIME(6).notNull())
                .column("edited", MoreSQLDataType.DATETIME(6))
                .column("content", MySQLDataType.MEDIUMTEXT)
                .column("upvotes", SQLDataType.BIGINT.notNull())
                .column("downvotes", SQLDataType.BIGINT.notNull())
                .column("score", SQLDataType.DOUBLE.notNull())
                .primaryKey("projectId", "postId", "commentId")
                .execute();
        mysqlUtil.createIndexIfNotExists(mysql.get().createIndex().on(JooqComment.COMMENT, JooqComment.COMMENT.PROJECTID));
        mysqlUtil.createIndexIfNotExists(mysql.get().createIndex().on(JooqComment.COMMENT, JooqComment.COMMENT.PROJECTID, JooqComment.COMMENT.POSTID));
        mysqlUtil.createIndexIfNotExists(mysql.get().createIndex().on(JooqComment.COMMENT, JooqComment.COMMENT.AUTHORUSERID));
        mysql.get().createTableIfNotExists(COMMENT_PARENT_ID_INDEX)
                .column("projectId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("postId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("commentId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .column("parentCommentId", SQLDataType.VARCHAR(ID_MAX_LENGTH).notNull())
                .primaryKey("projectId", "postId", "commentId", "parentCommentId")
                .constraints(DSL.foreignKey(JooqCommentParentId.COMMENT_PARENT_ID.PROJECTID, JooqCommentParentId.COMMENT_PARENT_ID.POSTID, JooqCommentParentId.COMMENT_PARENT_ID.COMMENTID)
                        .references(JooqComment.COMMENT, JooqComment.COMMENT.PROJECTID, JooqComment.COMMENT.POSTID, JooqComment.COMMENT.COMMENTID)
                        .onDeleteCascade())
                .execute();
        mysqlUtil.createIndexIfNotExists(mysql.get().createIndex().on(JooqCommentParentId.COMMENT_PARENT_ID, JooqCommentParentId.COMMENT_PARENT_ID.PROJECTID, JooqCommentParentId.COMMENT_PARENT_ID.POSTID));
        mysqlUtil.createFunctionIfNotExists(MysqlCustomFunction.WILSON);
    }

    @Extern
    public ListenableFuture<Void> createIndexElasticSearch(String projectId) {
        SettableFuture<Void> indexingFuture = SettableFuture.create();
        if (projectStore.getSearchEngineForProject(projectId).isWriteElastic()) {
            elastic.get().indices().createAsync(new CreateIndexRequest(elasticUtil.getIndexName(COMMENT_INDEX, projectId)).mapping(gson.toJson(ImmutableMap.of(
                            "dynamic", "false",
                            "properties", ImmutableMap.builder()
                                    .put("ideaId", ImmutableMap.of(
                                            "type", "keyword"))
                                    .put("parentCommentIds", ImmutableMap.of(
                                            "type", "keyword"))
                                    .put("level", ImmutableMap.of(
                                            "type", "integer"))
                                    .put("childCommentCount", ImmutableMap.of(
                                            "type", "integer"))
                                    .put("authorUserId", ImmutableMap.of(
                                            "type", "keyword"))
                                    .put("authorName", ImmutableMap.of(
                                            "type", "keyword"))
                                    .put("authorIsMod", ImmutableMap.of(
                                            "type", "boolean"))
                                    .put("created", ImmutableMap.of(
                                            "type", "date",
                                            "format", "epoch_second"))
                                    .put("edited", ImmutableMap.of(
                                            "type", "date",
                                            "format", "epoch_second"))
                                    .put("content", ImmutableMap.of(
                                            "type", "text",
                                            "index_prefixes", ImmutableMap.of()))
                                    .put("upvotes", ImmutableMap.of(
                                            "type", "integer"))
                                    .put("downvotes", ImmutableMap.of(
                                            "type", "integer"))
                                    .put("score", ImmutableMap.of(
                                            "type", "double"))
                                    .build())), XContentType.JSON),
                    RequestOptions.DEFAULT,
                    ActionListeners.fromFuture(indexingFuture, elasticUtil::isIndexAlreadyExistsException));
        } else {
            indexingFuture.set(null); // Nothing to do here
        }
        return indexingFuture;
    }

    @Extern
    @Override
    public void repopulateIndex(String projectId, boolean deleteExistingIndex, boolean repopulateElasticSearch, boolean repopulateMysql) throws Exception {
        log.info("Repopulating index for project {} deleteExistingIndex {} repopulateElasticSearch {} repopulateMysql {}",
                projectId, deleteExistingIndex, repopulateElasticSearch, repopulateMysql);
        if (repopulateElasticSearch) {
            boolean indexAlreadyExists = elastic.get().indices().exists(
                    new GetIndexRequest(elasticUtil.getIndexName(COMMENT_INDEX, projectId)),
                    RequestOptions.DEFAULT);
            if (indexAlreadyExists && deleteExistingIndex) {
                elastic.get().indices().delete(
                        new DeleteIndexRequest(elasticUtil.getIndexName(COMMENT_INDEX, projectId)),
                        RequestOptions.DEFAULT);
            }
            if (!indexAlreadyExists || deleteExistingIndex) {
                createIndexElasticSearch(projectId).get();
            }
        }
        if (repopulateMysql && deleteExistingIndex) {
            mysql.get().deleteFrom(JooqComment.COMMENT)
                    .where(JooqComment.COMMENT.PROJECTID.eq(projectId))
                    .execute();
        }

        StreamSupport.stream(commentByProjectIdSchema.index().query(new QuerySpec()
                                .withHashKey(commentByProjectIdSchema.partitionKey(Map.of(
                                        "projectId", projectId)))
                                .withRangeKeyCondition(new RangeKeyCondition(commentByProjectIdSchema.rangeKeyName())
                                        .beginsWith(commentByProjectIdSchema.rangeValuePartial(Map.of()))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(commentByProjectIdSchema::fromItem)
                .filter(comment -> projectId.equals(comment.getProjectId()))
                .forEach(comment -> {
                    if (repopulateElasticSearch) {
                        try {
                            elastic.get().index(commentToEsIndexRequest(comment), RequestOptions.DEFAULT);
                        } catch (IOException ex) {
                            if (LogUtil.rateLimitAllowLog("dynamoelasticcommentstore-reindex-failure")) {
                                log.warn("Failed to re-index comment id {} projectId {}", comment.getCommentId(), projectId, ex);
                            }
                        }
                    }
                    if (repopulateMysql) {
                        commentToMysqlQuery(comment).fetchMany();
                    }
                });
    }

    @Extern
    @Override
    public double computeCommentScore(int upvotes, int downvotes) {
        // https://www.evanmiller.org/how-not-to-sort-by-average-rating.html
        return wilsonScoreInterval.lowerBound(
                upvotes + downvotes,
                upvotes);
    }

    @Override
    public CommentAndIndexingFuture<List<Void>> createCommentAndUpvote(CommentModel comment) {
        checkArgument(comment.getParentCommentIds().size() == comment.getLevel());

        VoteValue votePrev = voteStore.vote(comment.getProjectId(), comment.getAuthorUserId(), comment.getCommentId(), VoteValue.Upvote);
        CommentModel commentWithVote = comment.toBuilder()
                .upvotes(comment.getUpvotes() + 1).build();

        commentSchema.table().putItem(commentSchema.toItem(commentWithVote));
        return onCommentCreated(commentWithVote);
    }

    @Override
    public Optional<CommentAndIndexingFuture<List<Void>>> createCommentAndUpvoteIfNotExists(CommentModel comment) {
        checkArgument(comment.getParentCommentIds().size() == comment.getLevel());

        CommentModel commentWithVote = comment.toBuilder()
                .upvotes(comment.getUpvotes() + 1).build();
        try {
            commentSchema.table().putItem(new PutItemSpec()
                    .withItem(commentSchema.toItem(commentWithVote))
                    .withConditionExpression("attribute_not_exists(#partitionKey)")
                    .withNameMap(Map.of("#partitionKey", commentSchema.partitionKeyName())));
        } catch (ConditionalCheckFailedException ex) {
            return Optional.empty();
        }
        voteStore.vote(comment.getProjectId(), comment.getAuthorUserId(), comment.getCommentId(), VoteValue.Upvote);
        return Optional.of(onCommentCreated(commentWithVote));
    }

    private CommentAndIndexingFuture<List<Void>> onCommentCreated(CommentModel commentWithVote) {
        IdeaAndIndexingFuture incrementResponse;
        try {
            incrementResponse = ideaStore.incrementIdeaCommentCount(commentWithVote.getProjectId(), commentWithVote.getIdeaId(), commentWithVote.getLevel() == 0);
        } catch (ApiException ex) {
            if (ex.getStatus() == Response.Status.NOT_FOUND) {
                // Post and its comments were deleted in the meantime
                commentSchema.table().deleteItem(new DeleteItemSpec()
                        .withPrimaryKey(commentSchema.primaryKey(Map.of(
                                "projectId", commentWithVote.getProjectId(),
                                "ideaId", commentWithVote.getIdeaId(),
                                "commentId", commentWithVote.getCommentId()))));
                voteStore.vote(commentWithVote.getProjectId(), commentWithVote.getAuthorUserId(), commentWithVote.getCommentId(), VoteValue.None);
            }
            throw ex;
        }

        Optional<SettableFuture<Void>> parentIndexingFutureOpt = Optional.empty();
        Optional<Long> parentChildCommentCountOpt = commentWithVote.getLevel() > 0
                ? incrementParentCommentCount(commentWithVote) : Optional.empty();
        if (parentChildCommentCountOpt.isPresent()) {
            String parentCommentId = Iterables.getLast(commentWithVote.getParentCommentIds());
            long parentChildCommentCount = parentChildCommentCountOpt.get();

            SettableFuture<Void> parentIndexingFuture = SettableFuture.create();
            SearchEngine searchEngine = projectStore.getSearchEngineForProject(commentWithVote.getProjectId());
            if (searchEngine.isWriteElastic()) {
                elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(COMMENT_INDEX, commentWithVote.getProjectId()), parentCommentId)
                                .doc(gson.toJson(ImmutableMap.of(
                                        "childCommentCount", parentChildCommentCount
                                )), XContentType.JSON)
                                .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                        RequestOptions.DEFAULT,
                        searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(parentIndexingFuture, f -> indexComment(f, commentWithVote.getProjectId(), commentWithVote.getIdeaId(), commentWithVote.getCommentId()))
                                : ActionListeners.onFailureRetry(() -> indexComment(commentWithVote.getProjectId(), commentWithVote.getIdeaId(), commentWithVote.getCommentId())));
            }
            if (searchEngine.isWriteMysql()) {
                CompletionStage<Integer> completionStage = mysql.get().update(JooqComment.COMMENT)
                        .set(JooqComment.COMMENT.CHILDCOMMENTCOUNT, parentChildCommentCount)
                        .where(JooqComment.COMMENT.PROJECTID.eq(commentWithVote.getProjectId())
                                .and(JooqComment.COMMENT.POSTID.eq(commentWithVote.getIdeaId()))
                                .and(JooqComment.COMMENT.COMMENTID.eq(commentWithVote.getCommentId())))
                        .executeAsync();
                if (searchEngine.isReadMysql()) {
                    CompletionStageUtil.toSettableFuture(parentIndexingFuture, completionStage);
                } else {
                    CompletionStageUtil.logFailure(completionStage);
                }
            }

            parentIndexingFutureOpt = Optional.of(parentIndexingFuture);
        }

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        indexComment(indexingFuture, commentWithVote);

        ImmutableList.Builder<ListenableFuture<Void>> builder = ImmutableList.builder();
        builder.add(indexingFuture);
        builder.add(incrementResponse.getIndexingFuture());
        parentIndexingFutureOpt.ifPresent(builder::add);
        return new CommentAndIndexingFuture<>(commentWithVote, Futures.allAsList(builder.build()));
    }

    /**
     * Empty if parent was deleted in the meantime, it must not be re-created with only the counter.
     */
    private Optional<Long> incrementParentCommentCount(CommentModel comment) {
        try {
            return Optional.of(commentSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(commentSchema.primaryKey(ImmutableMap.of(
                                    "projectId", comment.getProjectId(),
                                    "ideaId", comment.getIdeaId(),
                                    "commentId", Iterables.getLast(comment.getParentCommentIds()))))
                            .withConditionExpression("attribute_exists(#partitionKey)")
                            .withUpdateExpression("ADD childCommentCount :one")
                            .withNameMap(Map.of("#partitionKey", commentSchema.partitionKeyName()))
                            .withValueMap(Map.of(":one", 1))
                            .withReturnValues(ReturnValue.ALL_NEW))
                    .getItem()
                    .getLong("childCommentCount"));
        } catch (ConditionalCheckFailedException ex) {
            return Optional.empty();
        }
    }

    @Extern
    @Override
    public Optional<CommentModel> getComment(String projectId, String ideaId, String commentId) {
        return Optional.ofNullable(commentSchema.fromItem(commentSchema.table().getItem(new GetItemSpec()
                .withPrimaryKey(commentSchema.primaryKey(Map.of(
                        "projectId", projectId,
                        "ideaId", ideaId,
                        "commentId", commentId))))));
    }

    @Override
    public ImmutableMap<String, CommentModel> getComments(String projectId, String ideaId, Collection<String> commentIds) {
        if (commentIds.isEmpty()) {
            return ImmutableMap.of();
        }
        return StreamSupport.stream(Iterables.partition(ImmutableSet.copyOf(commentIds), DYNAMO_READ_BATCH_MAX_SIZE).spliterator(), false)
                .flatMap(commentIdsBatch -> singleTable.retryUnprocessed(dynamoDoc.batchGetItem(new TableKeysAndAttributes(commentSchema.tableName())
                        .withPrimaryKeys(commentIdsBatch.stream()
                                .map(commentId -> commentSchema.primaryKey(ImmutableMap.of(
                                        "projectId", projectId,
                                        "ideaId", ideaId,
                                        "commentId", commentId)))
                                .toArray(PrimaryKey[]::new)))))
                .map(i -> commentSchema.fromItem(i))
                .collect(ImmutableMap.toImmutableMap(
                        CommentModel::getCommentId,
                        i -> i));
    }

    @Override
    public HistogramResponse histogram(String projectId, HistogramSearchAdmin searchAdmin) {
        if (!config.enableHistograms()) {
            return new HistogramResponse(ImmutableList.of(), new Hits(0L, null));
        }

        if (projectStore.getSearchEngineForProject(projectId).isReadElastic()) {
            return elasticUtil.histogram(
                    elasticUtil.getIndexName(COMMENT_INDEX, projectId),
                    "created",
                    Optional.ofNullable(searchAdmin.getFilterCreatedStart()),
                    Optional.ofNullable(searchAdmin.getFilterCreatedEnd()),
                    Optional.ofNullable(searchAdmin.getInterval()),
                    Optional.empty());
        } else {
            return mysqlUtil.histogram(
                    JooqComment.COMMENT,
                    JooqComment.COMMENT.PROJECTID.eq(projectId),
                    JooqComment.COMMENT.CREATED,
                    Optional.ofNullable(searchAdmin.getFilterCreatedStart()),
                    Optional.ofNullable(searchAdmin.getFilterCreatedEnd()),
                    Optional.ofNullable(searchAdmin.getInterval()),
                    Optional.empty());
        }
    }

    @Override
    public SearchCommentsResponse searchComments(String projectId, CommentSearchAdmin commentSearchAdmin, boolean useAccurateCursor, Optional<String> cursorOpt) {
        Optional<SortOrder> sortOrderElasticOpt;
        org.jooq.SortOrder sortOrderMysql;
        if (commentSearchAdmin.getSortBy() != null) {
            switch (Optional.ofNullable(commentSearchAdmin.getSortOrder()).orElse(CommentSearchAdmin.SortOrderEnum.DESC)) {
                case ASC:
                    sortOrderElasticOpt = Optional.of(SortOrder.ASC);
                    sortOrderMysql = org.jooq.SortOrder.ASC;
                    break;
                case DESC:
                    sortOrderElasticOpt = Optional.of(SortOrder.DESC);
                    sortOrderMysql = DESC;
                    break;
                default:
                    throw new ApiException(Response.Status.BAD_REQUEST,
                            "Sort order '" + commentSearchAdmin.getSortOrder() + "' not supported");
            }
        } else {
            sortOrderElasticOpt = Optional.empty();
            sortOrderMysql = org.jooq.SortOrder.DEFAULT;
        }

        final ImmutableList<String> sortFieldsElastic;
        final ImmutableList<SortField<?>> sortFieldsMysql;
        if (commentSearchAdmin.getSortBy() != null) {
            switch (commentSearchAdmin.getSortBy()) {
                case CREATED:
                    sortFieldsElastic = ImmutableList.of("created");
                    sortFieldsMysql = ImmutableList.of(JooqComment.COMMENT.CREATED.sort(sortOrderMysql));
                    break;
                case EDITED:
                    sortFieldsElastic = ImmutableList.of("edited");
                    sortFieldsMysql = ImmutableList.of(JooqComment.COMMENT.EDITED.sort(sortOrderMysql));
                    break;
                case TOP:
                    sortFieldsElastic = ImmutableList.of("score");
                    sortFieldsMysql = ImmutableList.of(JooqComment.COMMENT.SCORE.sort(sortOrderMysql));
                    break;
                default:
                    throw new ApiException(Response.Status.BAD_REQUEST,
                            "Sorting by '" + commentSearchAdmin.getSortBy() + "' not supported");
            }
        } else {
            sortFieldsElastic = ImmutableList.of();
            sortFieldsMysql = ImmutableList.of();
        }

        Optional<Integer> limitOpt = Optional.ofNullable(commentSearchAdmin.getLimit())
                .map(limit -> (int) Math.max(1L, Math.min(limit, SEARCH_LIMIT_MAX)));
        int pageSize = limitOpt.orElse(10);
        if (Strings.isNullOrEmpty(commentSearchAdmin.getSearchText())
                && Strings.isNullOrEmpty(commentSearchAdmin.getFilterAuthorId())
                && sortFieldsElastic.isEmpty()) {
            // If no search term, do a simple dynamo query
            Page<Item, QueryOutcome> page = commentByProjectIdSchema.index().query(new QuerySpec()
                            .withHashKey(commentByProjectIdSchema.partitionKey(Map.of(
                                    "projectId", projectId)))
                            .withRangeKeyCondition(new RangeKeyCondition(commentByProjectIdSchema.rangeKeyName())
                                    .beginsWith(commentByProjectIdSchema.rangeValuePartial(Map.of())))
                            .withMaxPageSize(pageSize)
                            .withScanIndexForward(SortOrder.DESC.equals(sortOrderElasticOpt.orElse(SortOrder.DESC)))
                            .withExclusiveStartKey(cursorOpt
                                    .map(serverSecretCursor::decryptString)
                                    .map(commentByProjectIdSchema::toExclusiveStartKey)
                                    .orElse(null)))
                    .firstPage();

            return new SearchCommentsResponse(
                    page.getLowLevelResult()
                            .getItems()
                            .stream()
                            .map(item -> commentByProjectIdSchema.fromItem(item))
                            .collect(ImmutableList.toImmutableList()),
                    Optional.ofNullable(page.getLowLevelResult()
                                    .getQueryResult()
                                    .getLastEvaluatedKey())
                            .map(commentByProjectIdSchema::serializeLastEvaluatedKey)
                            .map(serverSecretCursor::encryptString));
        } else {
            // For complex searches, fallback to elasticsearch/mysql
            final PrimaryKey[] primaryKeys;
            final Optional<String> nextCursorOpt;
            if (projectStore.getSearchEngineForProject(projectId).isReadElastic()) {
                BoolQueryBuilder queryBuilder = QueryBuilders.boolQuery();
                if (!Strings.isNullOrEmpty(commentSearchAdmin.getFilterAuthorId())) {
                    queryBuilder.must(QueryBuilders.termQuery("authorUserId", commentSearchAdmin.getFilterAuthorId()));
                }
                if (!Strings.isNullOrEmpty(commentSearchAdmin.getSearchText())) {
                    queryBuilder.must(QueryBuilders.multiMatchQuery(commentSearchAdmin.getSearchText(), "content", "authorName")
                            .fuzziness("AUTO").zeroTermsQuery(ZeroTermsQueryOption.ALL));
                }
                log.trace("Comment search query: {}", queryBuilder);
                ElasticUtil.SearchResponseWithCursor searchResponseWithCursor = elasticUtil.searchWithCursor(
                        new SearchRequest(elasticUtil.getIndexName(COMMENT_INDEX, projectId))
                                .source(new SearchSourceBuilder()
                                        .fetchSource(true)
                                        .query(queryBuilder)),
                        cursorOpt, sortFieldsElastic, sortOrderElasticOpt, useAccurateCursor, Optional.of(pageSize), configSearch, ImmutableSet.of("ideaId"));

                SearchHit[] hits = searchResponseWithCursor.getSearchResponse().getHits().getHits();
                primaryKeys = Arrays.stream(hits)
                        .map(hit -> commentSchema.primaryKey(ImmutableMap.of(
                                "projectId", projectId,
                                "ideaId", hit.getSourceAsMap().get("ideaId"),
                                "commentId", hit.getId())))
                        .toArray(PrimaryKey[]::new);
                nextCursorOpt = searchResponseWithCursor.getCursorOpt();
            } else {
                Optional<Condition> conditionFilterAuthorIdOpt = Optional.ofNullable(Strings.emptyToNull(commentSearchAdmin.getFilterAuthorId()))
                        .map(MysqlUtil::toAuthorUserId)
                        .map(JooqComment.COMMENT.AUTHORUSERID::eq);

                Optional<Condition> conditionSearchTextOpt = Optional.ofNullable(Strings.emptyToNull(commentSearchAdmin.getSearchText()))
                        .map(searchText -> JooqComment.COMMENT.CONTENT.contains(searchText)
                                .or(JooqComment.COMMENT.AUTHORNAME.contains(searchText)));
                primaryKeys = mysql.get().select(JooqComment.COMMENT.POSTID, JooqComment.COMMENT.COMMENTID)
                        .from(JooqComment.COMMENT)
                        .where(mysqlUtil.and(mysqlUtil.and(
                                        conditionSearchTextOpt,
                                        conditionFilterAuthorIdOpt),
                                JooqComment.COMMENT.PROJECTID.eq(projectId)))
                        // Offset-based paging skips rows unless ordering is unambiguous
                        .orderBy(ImmutableList.<SortField<?>>builder()
                                .addAll(sortFieldsMysql)
                                .add(JooqComment.COMMENT.POSTID.asc(), JooqComment.COMMENT.COMMENTID.asc())
                                .build())
                        .offset(mysqlUtil.offset(cursorOpt))
                        .limit(mysqlUtil.pageSizeMax(configSearch, limitOpt))
                        .stream()
                        .map(hit -> commentSchema.primaryKey(ImmutableMap.of(
                                "projectId", projectId,
                                "ideaId", hit.component1(),
                                "commentId", hit.component2())))
                        .toArray(PrimaryKey[]::new);
                nextCursorOpt = mysqlUtil.nextCursor(configSearch, cursorOpt, limitOpt, primaryKeys.length);
            }

            if (primaryKeys.length == 0) {
                return new SearchCommentsResponse(ImmutableList.of(), Optional.empty());
            }

            // Items are not returned in the order they were requested
            Map<PrimaryKey, CommentModel> commentsByKey = singleTable.retryUnprocessed(dynamoDoc.batchGetItem(new TableKeysAndAttributes(commentSchema.tableName())
                            .withPrimaryKeys(primaryKeys)))
                    .map(i -> commentSchema.fromItem(i))
                    .collect(Collectors.toMap(
                            comment -> commentSchema.primaryKey(ImmutableMap.of(
                                    "projectId", comment.getProjectId(),
                                    "ideaId", comment.getIdeaId(),
                                    "commentId", comment.getCommentId())),
                            Function.identity()));
            boolean isSearchByContent = !Strings.isNullOrEmpty(commentSearchAdmin.getSearchText())
                    || !Strings.isNullOrEmpty(commentSearchAdmin.getFilterAuthorId());
            ImmutableList<CommentModel> comments = Arrays.stream(primaryKeys)
                    .map(commentsByKey::get)
                    .filter(Objects::nonNull)
                    // Comments deleted in the past kept their author and content in the ElasticSearch index
                    .filter(comment -> !isSearchByContent || !comment.isDeleted())
                    .collect(ImmutableList.toImmutableList());

            return new SearchCommentsResponse(comments, nextCursorOpt);
        }
    }

    @Override
    public ImmutableSet<CommentModel> getCommentsForPost(String projectId, String ideaId, ImmutableSet<String> mergedPostIds, Optional<String> parentCommentIdOpt, ImmutableSet<String> excludeChildrenCommentIds, Optional<Instant> createdUntilOpt) {
        // If we have a post with merged posts, we need to query them individually
        Map<String, Set<String>> postIdToCommentIds = Maps.newHashMap();

        boolean isInitial = !parentCommentIdOpt.isPresent() && excludeChildrenCommentIds.isEmpty();
        int fetchMax = isInitial
                ? config.searchInitialFetchMax()
                : config.searchSubsequentFetchMax();

        // Excluded are children the client already has. Their replies are excluded too, otherwise they could fill up
        // every page and the remaining children would never be reached. Some of the ids are actually merged post ids.
        ImmutableSet<String> excludePostIds = Sets.intersection(excludeChildrenCommentIds, mergedPostIds).immutableCopy();
        ImmutableSet<String> excludeCommentIds = Sets.difference(excludeChildrenCommentIds, mergedPostIds).immutableCopy();

        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isReadElastic()) {
            BoolQueryBuilder queryBuilder = QueryBuilders.boolQuery();
            if (parentCommentIdOpt.isPresent() && mergedPostIds.contains(parentCommentIdOpt.get())) {
                // parent comment id is actually a merged post
                queryBuilder.must(QueryBuilders.termQuery("ideaId", parentCommentIdOpt.get()));
            } else {
                if (mergedPostIds.isEmpty()) {
                    queryBuilder.must(QueryBuilders.termQuery("ideaId", ideaId));
                } else {
                    queryBuilder.must(QueryBuilders.termsQuery("ideaId", Stream.concat(Stream.of(ideaId), mergedPostIds.stream()).toArray()));
                }
                parentCommentIdOpt.ifPresent(parentCommentId -> queryBuilder.must(QueryBuilders
                        .termQuery("parentCommentIds", parentCommentId)));
                if (!excludePostIds.isEmpty()) {
                    queryBuilder.mustNot(QueryBuilders.termsQuery("ideaId", excludePostIds.toArray()));
                }
            }
            if (!excludeCommentIds.isEmpty()) {
                // Single clauses, the number of clauses in a query is limited
                queryBuilder.mustNot(QueryBuilders.idsQuery().addIds(excludeCommentIds.toArray(String[]::new)));
                queryBuilder.mustNot(QueryBuilders.termsQuery("parentCommentIds", excludeCommentIds.toArray()));
            }
            createdUntilOpt.ifPresent(createdUntil -> queryBuilder.must(QueryBuilders
                    .rangeQuery("created").lte(createdUntil.getEpochSecond())));
            int searchInitialDepthLimit = config.searchInitialDepthLimit();
            if (isInitial && searchInitialDepthLimit >= 0) {
                queryBuilder.must(QueryBuilders
                        .rangeQuery("level").lt(searchInitialDepthLimit));
            }
            log.trace("Comment search query: {}", queryBuilder);
            SearchRequest searchRequest = new SearchRequest(elasticUtil.getIndexName(COMMENT_INDEX, projectId))
                    .source(new SearchSourceBuilder()
                            .fetchSource(false)
                            .fetchField("parentCommentIds")
                            .fetchField("ideaId")
                            .size(fetchMax)
                            .sort("score", SortOrder.DESC)
                            .sort("upvotes", SortOrder.DESC)
                            .sort("downvotes", SortOrder.ASC)
                            .sort("created", SortOrder.ASC)
                            .query(queryBuilder));

            SearchResponse searchResponse;
            searchResponse = elasticUtil.retry(() -> elastic.get().search(searchRequest, RequestOptions.DEFAULT));

            for (SearchHit hit : searchResponse.getHits().getHits()) {
                String postId = hit.field("ideaId").getValue();

                Set<String> commentIds = postIdToCommentIds.computeIfAbsent(postId, k -> Sets.newHashSet());

                // Add our comment to the corresponding post
                commentIds.add(hit.getId());

                // Include all parent comments as well
                DocumentField parentCommentIds = hit.field("parentCommentIds");
                if (parentCommentIds != null && !parentCommentIds.getValues().isEmpty()) {
                    // parentCommentIds must be a list of Strings
                    List<String> values = (List<String>) (Object) parentCommentIds.getValues();
                    commentIds.addAll(values);
                }
            }
        } else {
            // Table is shared by all projects
            Condition conditions = JooqComment.COMMENT.PROJECTID.eq(projectId);
            Table table = JooqComment.COMMENT;
            List<SelectField> selectFields = Lists.newArrayList(JooqComment.COMMENT.POSTID, JooqComment.COMMENT.COMMENTID);
            if (parentCommentIdOpt.isPresent() && mergedPostIds.contains(parentCommentIdOpt.get())) {
                // parent comment id is actually a merged post
                conditions = conditions.and(JooqComment.COMMENT.POSTID.eq(parentCommentIdOpt.get()));
            } else {
                if (mergedPostIds.isEmpty()) {
                    conditions = conditions.and(JooqComment.COMMENT.POSTID.eq(ideaId));
                } else {
                    conditions = conditions.and(JooqComment.COMMENT.POSTID.in(Stream.concat(Stream.of(ideaId), mergedPostIds.stream()).toArray(String[]::new)));
                }
                if (parentCommentIdOpt.isPresent()) {
                    table = JooqComment.COMMENT.join(JooqCommentParentId.COMMENT_PARENT_ID, JoinType.JOIN)
                            .on(JooqCommentParentId.COMMENT_PARENT_ID.PROJECTID.eq(JooqComment.COMMENT.PROJECTID)
                                    .and(JooqCommentParentId.COMMENT_PARENT_ID.POSTID.eq(JooqComment.COMMENT.POSTID))
                                    .and(JooqCommentParentId.COMMENT_PARENT_ID.COMMENTID.eq(JooqComment.COMMENT.COMMENTID)));
                    selectFields.add(JooqCommentParentId.COMMENT_PARENT_ID.PARENTCOMMENTID);
                    conditions = conditions.and(JooqCommentParentId.COMMENT_PARENT_ID.PARENTCOMMENTID.eq(parentCommentIdOpt.get()));
                }
                if (!excludePostIds.isEmpty()) {
                    conditions = conditions.and(JooqComment.COMMENT.POSTID.notIn(excludePostIds));
                }
            }
            if (!excludeCommentIds.isEmpty()) {
                JooqCommentParentId excludedParent = JooqCommentParentId.COMMENT_PARENT_ID.as("excluded_parent");
                conditions = conditions
                        .and(JooqComment.COMMENT.COMMENTID.notIn(excludeCommentIds))
                        .andNotExists(DSL.selectOne()
                                .from(excludedParent)
                                .where(excludedParent.PROJECTID.eq(JooqComment.COMMENT.PROJECTID)
                                        .and(excludedParent.POSTID.eq(JooqComment.COMMENT.POSTID))
                                        .and(excludedParent.COMMENTID.eq(JooqComment.COMMENT.COMMENTID))
                                        .and(excludedParent.PARENTCOMMENTID.in(excludeCommentIds))));
            }
            if (createdUntilOpt.isPresent()) {
                conditions = conditions.and(JooqComment.COMMENT.CREATED.le(createdUntilOpt.get()));
            }
            int searchInitialDepthLimit = config.searchInitialDepthLimit();
            if (isInitial && searchInitialDepthLimit >= 0) {
                conditions = conditions.and(JooqComment.COMMENT.LEVEL.lt((long) searchInitialDepthLimit));
            }

            mysql.get().select(selectFields)
                    .from(table)
                    .where(conditions)
                    .orderBy(
                            JooqComment.COMMENT.SCORE.sort(DESC),
                            JooqComment.COMMENT.UPVOTES.sort(DESC),
                            JooqComment.COMMENT.DOWNVOTES.sort(ASC),
                            JooqComment.COMMENT.CREATED.sort(DESC))
                    .limit(fetchMax)
                    .forEach(record -> {
                        String postId = record.get(0, String.class);
                        Set<String> commentIds = postIdToCommentIds.computeIfAbsent(postId, k -> Sets.newHashSet());
                        record.intoStream()
                                .skip(1) // First record is post id
                                .filter(Objects::nonNull)
                                .map(val -> (String) val)
                                .forEach(commentIds::add);
                    });
        }

        return postIdToCommentIds.entrySet().stream()
                .flatMap(e -> getCommentsAndParents(projectId, e.getKey(), e.getValue(), parentCommentIdOpt))
                // Search index of ElasticSearch is only precise to a second
                .filter(comment -> createdUntilOpt.isEmpty() || !comment.getCreated().isAfter(createdUntilOpt.get()))
                .collect(ImmutableSet.toImmutableSet());
    }

    /**
     * A reply is only displayed under its parent, so parents up to the one that was requested have to be included.
     */
    private Stream<CommentModel> getCommentsAndParents(String projectId, String ideaId, Set<String> commentIds, Optional<String> parentCommentIdOpt) {
        ImmutableMap<String, CommentModel> comments = getComments(projectId, ideaId, commentIds);
        ImmutableSet<String> missingParentIds = comments.values().stream()
                .map(CommentModel::getParentCommentIds)
                .flatMap(parentIds -> parentIds.subList(parentCommentIdOpt.map(parentIds::indexOf).orElse(-1) + 1, parentIds.size()).stream())
                .filter(parentId -> !comments.containsKey(parentId))
                .collect(ImmutableSet.toImmutableSet());
        return Stream.concat(
                comments.values().stream(),
                getComments(projectId, ideaId, missingParentIds).values().stream());
    }

    @Override
    public void exportAllForProject(String projectId, Consumer<CommentModel> consumer) {
        StreamSupport.stream(commentByProjectIdSchema.index().query(new QuerySpec()
                                .withHashKey(commentByProjectIdSchema.partitionKey(Map.of(
                                        "projectId", projectId)))
                                .withRangeKeyCondition(new RangeKeyCondition(commentByProjectIdSchema.rangeKeyName())
                                        .beginsWith(commentByProjectIdSchema.rangeValuePartial(Map.of()))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(commentByProjectIdSchema::fromItem)
                .filter(comment -> projectId.equals(comment.getProjectId()))
                .forEach(consumer);
    }

    @Override
    public CommentAndIndexingFuture<Void> updateComment(String projectId, String ideaId, String commentId, Instant updated, CommentUpdate commentUpdate, Optional<Boolean> authorIsModOpt) {
        return updateCommentIfNotDeleted(projectId, ideaId, commentId, updated, commentUpdate, authorIsModOpt)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Comment not found"));
    }

    @Override
    public Optional<CommentAndIndexingFuture<Void>> updateCommentIfNotDeleted(String projectId, String ideaId, String commentId, Instant updated, CommentUpdate commentUpdate) {
        return updateCommentIfNotDeleted(projectId, ideaId, commentId, updated, commentUpdate, Optional.empty());
    }

    private Optional<CommentAndIndexingFuture<Void>> updateCommentIfNotDeleted(String projectId, String ideaId, String commentId, Instant updated, CommentUpdate commentUpdate, Optional<Boolean> authorIsModOpt) {
        List<AttributeUpdate> attributeUpdates = Lists.newArrayList(
                new AttributeUpdate("edited")
                        .put(commentSchema.toDynamoValue("edited", updated)),
                new AttributeUpdate("content")
                        .put(commentSchema.toDynamoValue("content", commentUpdate.getContent())));
        authorIsModOpt.ifPresent(authorIsMod -> attributeUpdates.add(new AttributeUpdate("authorIsMod")
                .put(commentSchema.toDynamoValue("authorIsMod", authorIsMod))));
        CommentModel comment;
        try {
            comment = commentSchema.fromItem(commentSchema.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(commentSchema.primaryKey(Map.of(
                                    "projectId", projectId,
                                    "ideaId", ideaId,
                                    "commentId", commentId)))
                            .withReturnValues(ReturnValue.ALL_NEW)
                            // Deleting a comment keeps the row but removes the author
                            .withExpected(new Expected("authorUserId").exists())
                            .withAttributeUpdate(attributeUpdates))
                    .getItem());
        } catch (ConditionalCheckFailedException ex) {
            return Optional.empty();
        }

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(COMMENT_INDEX, projectId), commentId)
                            .doc(gson.toJson(ImmutableMap.of(
                                    "authorIsMod", orNull(comment.getAuthorIsMod()),
                                    "edited", comment.getEdited().getEpochSecond(),
                                    "content", comment.getContentAsText(sanitizer)
                            )), XContentType.JSON)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexComment(f, comment.getProjectId(), comment.getIdeaId(), comment.getCommentId()))
                            : ActionListeners.onFailureRetry(() -> indexComment(comment.getProjectId(), comment.getIdeaId(), comment.getCommentId())));
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().update(JooqComment.COMMENT)
                    .set(JooqComment.COMMENT.AUTHORISMOD, comment.getAuthorIsMod())
                    .set(JooqComment.COMMENT.EDITED, comment.getEdited())
                    .set(JooqComment.COMMENT.CONTENT, comment.getContentAsText(sanitizer))
                    .where(JooqComment.COMMENT.PROJECTID.eq(comment.getProjectId())
                            .and(JooqComment.COMMENT.POSTID.eq(comment.getIdeaId()))
                            .and(JooqComment.COMMENT.COMMENTID.eq(comment.getCommentId())))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return Optional.of(new CommentAndIndexingFuture<>(comment, indexingFuture));
    }

    @Override
    public void updateAuthor(String projectId, ImmutableMap<String, String> newUserIds, @Nullable String name, @Nullable String pic, @Nullable String picUrl) {
        if (newUserIds.isEmpty()) {
            return;
        }
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        List<String> setUpdates = Lists.newArrayList("#authorUserId = :newAuthorUserId");
        List<String> removeUpdates = Lists.newArrayList();
        Map<String, String> nameMap = Maps.newHashMap(Map.of("#authorUserId", "authorUserId"));
        Map<String, Object> valMap = Maps.newHashMap();
        DynamoElasticIdeaStore.setOrRemove("authorName", name, setUpdates, removeUpdates, nameMap, valMap);
        DynamoElasticIdeaStore.setOrRemove("authorPic", pic, setUpdates, removeUpdates, nameMap, valMap);
        DynamoElasticIdeaStore.setOrRemove("authorPicUrl", picUrl, setUpdates, removeUpdates, nameMap, valMap);
        String updateExpression = DynamoElasticIdeaStore.toUpdateExpression(setUpdates, removeUpdates);
        getCommentIdsWrittenBy(projectId, newUserIds.keySet()).forEach((commentId, ideaId) -> {
            // Deleting a comment removes the author
            Optional<String> authorUserIdOpt = getComment(projectId, ideaId, commentId)
                    .map(CommentModel::getAuthorUserId)
                    .filter(newUserIds::containsKey);
            if (authorUserIdOpt.isEmpty()) {
                return;
            }
            Map<String, Object> commentValMap = Maps.newHashMap(valMap);
            String newAuthorUserId = newUserIds.get(authorUserIdOpt.get());
            commentValMap.put(":authorUserId", authorUserIdOpt.get());
            commentValMap.put(":newAuthorUserId", newAuthorUserId);
            try {
                commentSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(commentSchema.primaryKey(Map.of(
                                "projectId", projectId,
                                "ideaId", ideaId,
                                "commentId", commentId)))
                        .withConditionExpression("#authorUserId = :authorUserId")
                        .withUpdateExpression(updateExpression)
                        .withNameMap(nameMap)
                        .withValueMap(commentValMap));
            } catch (ConditionalCheckFailedException ex) {
                return;
            }
            if (searchEngine.isWriteElastic()) {
                elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(COMMENT_INDEX, projectId), commentId)
                                .doc(gson.toJson(Map.of(
                                        "authorUserId", newAuthorUserId,
                                        "authorName", orNull(name))), XContentType.JSON),
                        RequestOptions.DEFAULT,
                        ActionListeners.onFailureRetry(() -> indexComment(projectId, ideaId, commentId)));
            }
        });
        if (searchEngine.isWriteMysql()) {
            newUserIds.forEach((userId, newUserId) -> mysql.get().update(JooqComment.COMMENT)
                    .set(JooqComment.COMMENT.AUTHORNAME, name)
                    .set(JooqComment.COMMENT.AUTHORUSERID, MysqlUtil.toAuthorUserId(newUserId))
                    .where(JooqComment.COMMENT.PROJECTID.eq(projectId)
                            .and(JooqComment.COMMENT.AUTHORUSERID.eq(MysqlUtil.toAuthorUserId(userId))))
                    .execute());
        }
    }

    /** @return Comment ids along with the id of their post */
    private Map<String, String> getCommentIdsWrittenBy(String projectId, ImmutableCollection<String> userIds) {
        Map<String, String> commentIdToIdeaId = Maps.newLinkedHashMap();
        if (!projectStore.getSearchEngineForProject(projectId).isReadElastic()) {
            mysql.get().select(JooqComment.COMMENT.POSTID, JooqComment.COMMENT.COMMENTID)
                    .from(JooqComment.COMMENT)
                    .where(JooqComment.COMMENT.PROJECTID.eq(projectId)
                            .and(JooqComment.COMMENT.AUTHORUSERID.in(Collections2.transform(userIds, MysqlUtil::toAuthorUserId))))
                    .forEach(hit -> commentIdToIdeaId.put(hit.component2(), hit.component1()));
            return commentIdToIdeaId;
        }
        Optional<String> cursorOpt = Optional.empty();
        boolean hasProgress;
        do {
            ElasticUtil.SearchResponseWithCursor response = elasticUtil.searchWithCursor(
                    new SearchRequest(elasticUtil.getIndexName(COMMENT_INDEX, projectId)).source(new SearchSourceBuilder()
                            .query(QueryBuilders.termsQuery("authorUserId", userIds))),
                    cursorOpt, ImmutableList.of(), Optional.empty(), true, Optional.empty(), configSearch, ImmutableSet.of("ideaId"));
            hasProgress = false;
            for (SearchHit hit : response.getSearchResponse().getHits().getHits()) {
                hasProgress |= commentIdToIdeaId.put(hit.getId(), (String) hit.getSourceAsMap().get("ideaId")) == null;
            }
            cursorOpt = response.getCursorOpt();
        } while (cursorOpt.isPresent() && hasProgress);
        return commentIdToIdeaId;
    }

    private void updateVoteBloom(CommentModel comment, String userId, VoteValue vote) {
        if (vote != VoteValue.None && !userId.equals(comment.getAuthorUserId())) {
            userStore.userCommentVoteUpdateBloom(comment.getProjectId(), userId, comment.getCommentId());
        }
    }

    @Override
    public CommentAndIndexingFuture<Void> voteComment(String projectId, String ideaId, String commentId, String userId, VoteValue vote) {
        // Votes on posts, comments and categories share the same key space,
        // ensure this is a comment before changing the vote record.
        CommentModel commentPrev = getComment(projectId, ideaId, commentId)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Comment not found"));
        if (commentPrev.isDeleted() && vote != VoteValue.None) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Cannot vote on a deleted comment");
        }

        VoteValue votePrev = voteStore.vote(projectId, userId, commentId, vote);
        if (vote == votePrev) {
            // It may have failed the first time
            updateVoteBloom(commentPrev, userId, vote);
            return new CommentAndIndexingFuture<>(commentPrev, Futures.immediateFuture(null));
        }

        ExpressionBuilder expressionBuilder = commentSchema.expressionBuilder()
                .conditionExists();
        switch (votePrev) {
            case Upvote:
                expressionBuilder.setIncrement("upvotes", -1);
                break;
            case Downvote:
                expressionBuilder.setIncrement("downvotes", -1);
                break;
            case None:
                break;
            default:
                throw new RuntimeException("Unknown vote type: " + votePrev);
        }
        switch (vote) {
            case Upvote:
                expressionBuilder.setIncrement("upvotes", 1);
                break;
            case Downvote:
                expressionBuilder.setIncrement("downvotes", 1);
                break;
            case None:
                break;
            default:
                throw new RuntimeException("Unknown vote type: " + vote);
        }
        Expression expression = expressionBuilder.build();
        CommentModel comment = updateExistingComment(new UpdateItemSpec()
                .withPrimaryKey(commentSchema.primaryKey(Map.of(
                        "projectId", projectId,
                        "ideaId", ideaId,
                        "commentId", commentId)))
                .withReturnValues(ReturnValue.ALL_NEW)
                .withUpdateExpression(expression.updateExpression().orElse(null))
                .withConditionExpression(expression.conditionExpression().orElse(null))
                .withNameMap(expression.nameMap().orElse(null))
                .withValueMap(expression.valMap().orElse(null)));

        updateVoteBloom(comment, userId, vote);

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(COMMENT_INDEX, projectId), commentId)
                            .doc(gson.toJson(ImmutableMap.of(
                                    "upvotes", comment.getUpvotes(),
                                    "downvotes", comment.getDownvotes(),
                                    "score", computeCommentScore(comment.getUpvotes(), comment.getDownvotes()))), XContentType.JSON)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexComment(f, comment.getProjectId(), comment.getIdeaId(), comment.getCommentId()))
                            : ActionListeners.onFailureRetry(() -> indexComment(comment.getProjectId(), comment.getIdeaId(), comment.getCommentId())));
        }
        if (searchEngine.isWriteMysql()) {
            JooqVoteWilson voteWilsonRoutine = new JooqVoteWilson();
            voteWilsonRoutine.setUpvotes((long) comment.getUpvotes());
            voteWilsonRoutine.setDownvotes((long) comment.getDownvotes());
            voteWilsonRoutine.setZ(wilsonScoreInterval.getZ());
            voteWilsonRoutine.setZsquared(wilsonScoreInterval.getZSquared());

            CompletionStage<Integer> completionStage = mysql.get().update(JooqComment.COMMENT)
                    .set(JooqComment.COMMENT.SCORE, voteWilsonRoutine.asField())
                    .set(JooqComment.COMMENT.UPVOTES, (long) comment.getUpvotes())
                    .set(JooqComment.COMMENT.DOWNVOTES, (long) comment.getDownvotes())
                    .where(JooqComment.COMMENT.PROJECTID.eq(comment.getProjectId())
                            .and(JooqComment.COMMENT.POSTID.eq(comment.getIdeaId()))
                            .and(JooqComment.COMMENT.COMMENTID.eq(comment.getCommentId())))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return new CommentAndIndexingFuture<>(comment, indexingFuture);
    }

    private CommentModel updateExistingComment(UpdateItemSpec updateItemSpec) {
        try {
            return commentSchema.fromItem(commentSchema.table().updateItem(updateItemSpec).getItem());
        } catch (ConditionalCheckFailedException ex) {
            throw new ApiException(Response.Status.NOT_FOUND, "Comment not found", ex);
        }
    }

    @Extern
    @Override
    public CommentAndIndexingFuture<Void> markAsDeletedComment(String projectId, String ideaId, String commentId) {
        Expression expression = commentSchema.expressionBuilder()
                .conditionExists()
                .remove("authorUserId")
                .remove("authorName")
                .remove("authorIsMod")
                .remove("authorPic")
                .remove("authorPicUrl")
                .remove("content")
                .set("edited", Instant.now())
                .build();
        CommentModel comment = commentSchema.fromItem(commentSchema.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(commentSchema.primaryKey(ImmutableMap.of(
                                "projectId", projectId,
                                "ideaId", ideaId,
                                "commentId", commentId)))
                        .withReturnValues(ReturnValue.ALL_NEW)
                        .withUpdateExpression(expression.updateExpression().orElse(null))
                        .withConditionExpression(expression.conditionExpression().orElse(null))
                        .withNameMap(expression.nameMap().orElse(null))
                        .withValueMap(expression.valMap().orElse(null)))
                .getItem());

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            elastic.get().updateAsync(new UpdateRequest(elasticUtil.getIndexName(COMMENT_INDEX, projectId), commentId)
                            .doc(gson.toJson(ImmutableMap.of(
                                    "authorUserId", ExplicitNull.get(),
                                    "authorName", ExplicitNull.get(),
                                    "authorIsMod", ExplicitNull.get(),
                                    "content", ExplicitNull.get(),
                                    "edited", comment.getEdited().getEpochSecond()
                            )), XContentType.JSON)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexComment(f, comment.getProjectId(), comment.getIdeaId(), comment.getCommentId()))
                            : ActionListeners.onFailureRetry(() -> indexComment(comment.getProjectId(), comment.getIdeaId(), comment.getCommentId())));
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().update(JooqComment.COMMENT)
                    .set(JooqComment.COMMENT.AUTHORUSERID, (String) null)
                    .set(JooqComment.COMMENT.AUTHORNAME, (String) null)
                    .set(JooqComment.COMMENT.AUTHORISMOD, (Boolean) null)
                    .set(JooqComment.COMMENT.CONTENT, (String) null)
                    .set(JooqComment.COMMENT.EDITED, comment.getEdited())
                    .where(JooqComment.COMMENT.PROJECTID.eq(comment.getProjectId())
                            .and(JooqComment.COMMENT.POSTID.eq(comment.getIdeaId()))
                            .and(JooqComment.COMMENT.COMMENTID.eq(comment.getCommentId())))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return new CommentAndIndexingFuture<>(comment, indexingFuture);
    }

    @Extern
    @Override
    public ListenableFuture<Void> deleteComment(String projectId, String ideaId, String commentId) {
        // TODO update childCommentCount for all parents
        commentSchema.table().deleteItem(new DeleteItemSpec()
                .withPrimaryKey(commentSchema.primaryKey(ImmutableMap.of(
                        "projectId", projectId,
                        "ideaId", ideaId,
                        "commentId", commentId))));

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            elastic.get().deleteAsync(new DeleteRequest(elasticUtil.getIndexName(COMMENT_INDEX, projectId), commentId)
                            .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.onFailureRetry(indexingFuture, f -> indexComment(f, projectId, ideaId, commentId))
                            : ActionListeners.onFailureRetry(() -> indexComment(projectId, ideaId, commentId)));
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().delete(JooqComment.COMMENT)
                    .where(JooqComment.COMMENT.PROJECTID.eq(projectId)
                            .and(JooqComment.COMMENT.POSTID.eq(ideaId))
                            .and(JooqComment.COMMENT.COMMENTID.eq(commentId)))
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
    public ListenableFuture<Void> deleteCommentsForIdea(String projectId, String ideaId) {
        Iterables.partition(StreamSupport.stream(commentSchema.table().query(new QuerySpec()
                                        .withHashKey(commentSchema.partitionKey(Map.of(
                                                "ideaId", ideaId,
                                                "projectId", projectId)))
                                        .withRangeKeyCondition(new RangeKeyCondition(commentSchema.rangeKeyName())
                                                .beginsWith(commentSchema.rangeValuePartial(Map.of()))))
                                .pages()
                                .spliterator(), false)
                        .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                        // Rows are not parsed as there may be some with missing properties
                        .map(item -> new PrimaryKey(
                                commentSchema.partitionKeyName(), item.get(commentSchema.partitionKeyName()),
                                commentSchema.rangeKeyName(), item.get(commentSchema.rangeKeyName())))
                        .collect(ImmutableSet.toImmutableSet()), DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(primaryKeysBatch -> {
                    TableWriteItems tableWriteItems = new TableWriteItems(commentSchema.tableName());
                    primaryKeysBatch.forEach(tableWriteItems::addPrimaryKeyToDelete);
                    singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(tableWriteItems));
                });

        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            elastic.get().deleteByQueryAsync(new DeleteByQueryRequest(elasticUtil.getIndexName(COMMENT_INDEX, projectId))
                            .setQuery(QueryBuilders.termQuery("ideaId", ideaId)),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.fromFuture(indexingFuture)
                            : ActionListeners.logFailure());
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().delete(JooqComment.COMMENT)
                    .where(JooqComment.COMMENT.PROJECTID.eq(projectId)
                            .and(JooqComment.COMMENT.POSTID.eq(ideaId)))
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
    public ListenableFuture<Void> deleteAllForProject(String projectId) {
        // Delete comments
        Iterables.partition(StreamSupport.stream(commentByProjectIdSchema.index().query(new QuerySpec()
                                        .withHashKey(commentByProjectIdSchema.partitionKey(Map.of(
                                                "projectId", projectId)))
                                        .withRangeKeyCondition(new RangeKeyCondition(commentByProjectIdSchema.rangeKeyName())
                                                .beginsWith(commentByProjectIdSchema.rangeValuePartial(Map.of()))))
                                .pages()
                                .spliterator(), false)
                        .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                        .map(commentByProjectIdSchema::fromItem)
                        .filter(comment -> projectId.equals(comment.getProjectId()))
                        .collect(ImmutableSet.toImmutableSet()), DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(commentsBatch -> {
                    TableWriteItems tableWriteItems = new TableWriteItems(commentSchema.tableName());
                    commentsBatch.stream()
                            .map(comment -> commentSchema.primaryKey(Map.of(
                                    "ideaId", comment.getIdeaId(),
                                    "projectId", projectId,
                                    "commentId", comment.getCommentId())))
                            .forEach(tableWriteItems::addPrimaryKeyToDelete);
                    singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(tableWriteItems));
                });

        // Delete idea index
        SettableFuture<Void> indexingFuture = SettableFuture.create();
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        if (searchEngine.isWriteElastic()) {
            elastic.get().indices().deleteAsync(new DeleteIndexRequest(elasticUtil.getIndexName(COMMENT_INDEX, projectId)),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic() ? ActionListeners.fromFuture(indexingFuture)
                            : ActionListeners.logFailure());
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysql.get().delete(JooqComment.COMMENT)
                    .where(JooqComment.COMMENT.PROJECTID.eq(projectId))
                    .executeAsync();
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }

        return indexingFuture;
    }

    private void indexComment(String projectId, String ideaId, String commentId) {
        indexComment(SettableFuture.create(), projectId, ideaId, commentId);
    }

    private void indexComment(SettableFuture<Void> indexingFuture, String projectId, String ideaId, String commentId) {
        Optional<CommentModel> commentOpt = getComment(projectId, ideaId, commentId);
        if (!commentOpt.isPresent()) {
            SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
            if (searchEngine.isWriteElastic()) {
                elastic.get().deleteAsync(new DeleteRequest(elasticUtil.getIndexName(COMMENT_INDEX, projectId), commentId),
                        RequestOptions.DEFAULT,
                        searchEngine.isReadElastic()
                                ? ActionListeners.fromFuture(indexingFuture)
                                : ActionListeners.logFailure());
            }
            if (searchEngine.isWriteMysql()) {
                CompletionStage<Integer> completionStage = mysql.get().deleteFrom(JooqComment.COMMENT)
                        .where(JooqComment.COMMENT.PROJECTID.eq(projectId)
                                .and(JooqComment.COMMENT.POSTID.eq(ideaId))
                                .and(JooqComment.COMMENT.COMMENTID.eq(commentId)))
                        .executeAsync();
                if (searchEngine.isReadMysql()) {
                    CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
                } else {
                    CompletionStageUtil.logFailure(completionStage);
                }
            }
        } else {
            indexComment(indexingFuture, commentOpt.get());
        }
    }

    private void indexComment(CommentModel comment) {
        indexComment(SettableFuture.create(), comment);
    }

    private void indexComment(SettableFuture<Void> indexingFuture, CommentModel comment) {
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(comment.getProjectId());
        if (searchEngine.isWriteElastic()) {
            elastic.get().indexAsync(commentToEsIndexRequest(comment),
                    RequestOptions.DEFAULT,
                    searchEngine.isReadElastic()
                            ? ActionListeners.fromFuture(indexingFuture)
                            : ActionListeners.logFailure());
        }
        if (searchEngine.isWriteMysql()) {
            CompletionStage<Integer> completionStage = mysqlUtil.sequentialBatch(commentToMysqlQuery(comment));
            if (searchEngine.isReadMysql()) {
                CompletionStageUtil.toSettableFuture(indexingFuture, completionStage);
            } else {
                CompletionStageUtil.logFailure(completionStage);
            }
        }
    }

    private Queries commentToMysqlQuery(CommentModel comment) {
        JooqCommentRecord commentRecord = JooqComment.COMMENT.newRecord().values(
                comment.getProjectId(),
                comment.getIdeaId(),
                comment.getCommentId(),
                (long) comment.getLevel(),
                comment.getChildCommentCount(),
                MysqlUtil.toAuthorUserId(comment.getAuthorUserId()),
                comment.getAuthorName(),
                comment.getAuthorIsMod(),
                comment.getCreated(),
                comment.getEdited(),
                comment.getContentAsText(sanitizer),
                (long) comment.getUpvotes(),
                (long) comment.getDownvotes(),
                computeCommentScore(comment.getUpvotes(), comment.getDownvotes()));

        Stream<JooqCommentParentIdRecord> parentCommentIdRecords = comment.getParentCommentIds().stream()
                .map(commentParentId -> JooqCommentParentId.COMMENT_PARENT_ID.newRecord().values(
                        comment.getProjectId(),
                        comment.getIdeaId(),
                        comment.getCommentId(),
                        commentParentId));

        return mysql.get().queries(Stream.concat(Stream.of(mysql.get().insertInto(JooqComment.COMMENT, JooqComment.COMMENT.fields())
                                .values(commentRecord)
                                .onDuplicateKeyUpdate()
                                .set(commentRecord)),
                        parentCommentIdRecords.map(parentCommentIdRecord -> mysql.get().insertInto(JooqCommentParentId.COMMENT_PARENT_ID, JooqCommentParentId.COMMENT_PARENT_ID.fields())
                                .values(parentCommentIdRecord)
                                .onDuplicateKeyUpdate()
                                .set(parentCommentIdRecord)))
                .collect(Collectors.toList()));
    }

    private IndexRequest commentToEsIndexRequest(CommentModel comment) {
        return new IndexRequest(elasticUtil.getIndexName(COMMENT_INDEX, comment.getProjectId()))
                .setRefreshPolicy(config.elasticForceRefresh() ? WriteRequest.RefreshPolicy.IMMEDIATE : WriteRequest.RefreshPolicy.WAIT_UNTIL)
                .id(comment.getCommentId())
                .source(gson.toJson(ImmutableMap.builder()
                        .put("ideaId", comment.getIdeaId())
                        .put("parentCommentIds", comment.getParentCommentIds())
                        .put("level", comment.getLevel())
                        .put("childCommentCount", comment.getChildCommentCount())
                        .put("authorUserId", orNull(comment.getAuthorUserId()))
                        .put("authorName", orNull(comment.getAuthorName()))
                        .put("authorIsMod", orNull(comment.getAuthorIsMod()))
                        .put("created", comment.getCreated().getEpochSecond())
                        .put("edited", orNull(comment.getEdited() == null ? null : comment.getEdited().getEpochSecond()))
                        .put("content", orNull(comment.getContentAsText(sanitizer)))
                        .put("upvotes", comment.getUpvotes())
                        .put("downvotes", comment.getDownvotes())
                        .put("score", computeCommentScore(comment.getUpvotes(), comment.getDownvotes()))
                        .build()), XContentType.JSON);
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(CommentStore.class).to(DynamoElasticCommentStore.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                install(ConfigSystem.configModule(ElasticUtil.ConfigSearch.class, Names.named("comment")));
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(DynamoElasticCommentStore.class).asEagerSingleton();
            }
        };
    }
}
