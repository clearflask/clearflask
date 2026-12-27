// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.amazonaws.services.dynamodbv2.AmazonDynamoDB;
import com.amazonaws.services.dynamodbv2.document.*;
import com.amazonaws.services.dynamodbv2.document.spec.DeleteItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.GetItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.PutItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.QuerySpec;
import com.amazonaws.services.dynamodbv2.document.spec.UpdateItemSpec;
import com.amazonaws.services.dynamodbv2.document.utils.NameMap;
import com.amazonaws.services.dynamodbv2.model.AttributeValue;
import com.amazonaws.services.dynamodbv2.model.CancellationReason;
import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.amazonaws.services.dynamodbv2.model.Delete;
import com.amazonaws.services.dynamodbv2.model.Put;
import com.amazonaws.services.dynamodbv2.model.ReturnValue;
import com.amazonaws.services.dynamodbv2.model.TransactWriteItem;
import com.amazonaws.services.dynamodbv2.model.TransactWriteItemsRequest;
import com.amazonaws.services.dynamodbv2.model.TransactionCanceledException;
import com.amazonaws.services.dynamodbv2.model.Update;
import com.google.common.collect.*;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.TransactionType;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.VoteStore;
import com.smotana.clearflask.util.Extern;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.web.ApiException;
import io.dataspray.singletable.IndexSchema;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import lombok.extern.slf4j.Slf4j;

import javax.ws.rs.core.Response;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.StreamSupport;

import static com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider.DYNAMO_WRITE_BATCH_MAX_SIZE;

@Slf4j
@Singleton
public class DynamoVoteStore implements VoteStore {
    private static final int MERGE_CONFLICT_ATTEMPTS_MAX = 20;
    private static final int REFUND_ATTEMPTS_MAX = 5;
    private static final int BALANCE_ADJUST_ATTEMPTS_MAX = 10;

    private String apply(Map<String, AttributeValue> m) {
        return fundSchemaByTarget.serializeLastEvaluatedKey(m);
    }

    public interface Config {
        @DefaultValue("10")
        int listFetchMax();

        /** How many pages to look through at once for transactions that match a filter */
        @DefaultValue("20")
        int transactionFilterPagesMax();

        @DefaultValue("P30D")
        Duration transactionExpiry();
    }

    @Inject
    private Config config;
    @Inject
    private AmazonDynamoDB dynamo;
    @Inject
    private DynamoDB dynamoDoc;
    @Inject
    private SingleTable singleTable;
    @Inject
    @Named("cursor")
    private ServerSecret serverSecretCursor;

    private TableSchema<VoteModel> voteSchemaByUser;
    private IndexSchema<VoteModel> voteSchemaByTarget;
    private IndexSchema<VoteModel> voteSchemaByProjectId;
    private TableSchema<ExpressModel> expressSchemaByUser;
    private IndexSchema<ExpressModel> expressSchemaByTarget;
    private IndexSchema<ExpressModel> expressSchemaByProjectId;
    private TableSchema<FundModel> fundSchemaByUser;
    private IndexSchema<FundModel> fundSchemaByTarget;
    private IndexSchema<FundModel> fundSchemaByProjectId;
    private TableSchema<UserModel> userSchema;
    private TableSchema<TransactionModel> transactionSchema;
    private IndexSchema<TransactionModel> transactionByProjectIdSchema;

    @Inject
    private void setup() {
        voteSchemaByUser = singleTable.parseTableSchema(VoteModel.class);
        voteSchemaByTarget = singleTable.parseGlobalSecondaryIndexSchema(1, VoteModel.class);
        voteSchemaByProjectId = singleTable.parseGlobalSecondaryIndexSchema(2, VoteModel.class);
        expressSchemaByUser = singleTable.parseTableSchema(ExpressModel.class);
        expressSchemaByTarget = singleTable.parseGlobalSecondaryIndexSchema(1, ExpressModel.class);
        expressSchemaByProjectId = singleTable.parseGlobalSecondaryIndexSchema(2, ExpressModel.class);
        fundSchemaByUser = singleTable.parseTableSchema(FundModel.class);
        fundSchemaByTarget = singleTable.parseGlobalSecondaryIndexSchema(1, FundModel.class);
        fundSchemaByProjectId = singleTable.parseGlobalSecondaryIndexSchema(2, FundModel.class);
        userSchema = singleTable.parseTableSchema(UserModel.class);
        transactionSchema = singleTable.parseTableSchema(TransactionModel.class);
        transactionByProjectIdSchema = singleTable.parseGlobalSecondaryIndexSchema(2, TransactionModel.class);
    }

    @Extern
    @Override
    public VoteValue vote(String projectId, String userId, String targetId, VoteValue vote) {
        return Optional.ofNullable(voteSchemaByUser.fromItem(
                        vote != VoteValue.None
                                ? voteSchemaByUser.table().putItem(new PutItemSpec()
                                        .withItem(voteSchemaByUser.toItem(new VoteModel(userId, projectId, targetId, vote.getValue())))
                                        .withReturnValues(ReturnValue.ALL_OLD))
                                .getItem()
                                : voteSchemaByUser.table().deleteItem(new DeleteItemSpec()
                                        .withPrimaryKey(voteSchemaByUser.primaryKey(Map.of(
                                                "userId", userId,
                                                "projectId", projectId,
                                                "targetId", targetId)))
                                        .withReturnValues(ReturnValue.ALL_OLD))
                                .getItem()))
                .map(VoteModel::getVote)
                .map(VoteValue::fromValue)
                .orElse(VoteValue.None);
    }

    @Override
    public boolean voteMerge(String projectId, String userId, String fromTargetId, String toTargetId, VoteValue vote) {
        HashMap<String, String> nameMap = Maps.newHashMap();
        HashMap<String, Object> valueMap = Maps.newHashMap();
        nameMap.put("#vote", "vote");
        nameMap.put("#mergedFromPostIds", "mergedFromPostIds");
        valueMap.put(":vote", vote.getValue());
        valueMap.put(":mergedFromPostIds", ImmutableSet.of(fromTargetId));
        String updateExpression = voteSchemaByUser.upsertExpression(new VoteModel(userId, projectId, toTargetId, vote.getValue()), nameMap, valueMap,
                ImmutableSet.of("vote"), ", #vote = if_not_exists(#vote, :vote) ADD #mergedFromPostIds :mergedFromPostIds");
        try {
            return voteSchemaByUser.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(voteSchemaByUser.primaryKey(Map.of(
                                    "userId", userId,
                                    "projectId", projectId,
                                    "targetId", toTargetId)))
                            .withConditionExpression("attribute_not_exists(#vote) OR attribute_exists(#mergedFromPostIds)")
                            .withUpdateExpression(updateExpression)
                            .withNameMap(nameMap)
                            .withValueMap(valueMap)
                            .withReturnValues(ReturnValue.ALL_OLD))
                    .getItem() == null;
        } catch (ConditionalCheckFailedException ex) {
            return false;
        }
    }

    @Override
    public VoteValue voteUnmerge(String projectId, String userId, String fromTargetId, String toTargetId) {
        PrimaryKey voteKey = voteSchemaByUser.primaryKey(Map.of(
                "userId", userId,
                "projectId", projectId,
                "targetId", toTargetId));
        Map<String, String> nameMap = Map.of("#mergedFromPostIds", "mergedFromPostIds");
        String condition = "#mergedFromPostIds = :mergedFromPostIdsPrevious";
        for (int attempt = 0; attempt < MERGE_CONFLICT_ATTEMPTS_MAX; attempt++) {
            VoteModel vote = voteSchemaByUser.fromItem(voteSchemaByUser.table().getItem(new GetItemSpec()
                    .withConsistentRead(true)
                    .withPrimaryKey(voteKey)));
            if (vote == null || !vote.getMergedFromPostIds().contains(fromTargetId)) {
                return VoteValue.None;
            }
            try {
                if (vote.getMergedFromPostIds().size() > 1) {
                    voteSchemaByUser.table().updateItem(new UpdateItemSpec()
                            .withPrimaryKey(voteKey)
                            .withConditionExpression(condition)
                            .withUpdateExpression("DELETE #mergedFromPostIds :mergedFromPostIds")
                            .withNameMap(nameMap)
                            .withValueMap(Map.of(
                                    ":mergedFromPostIds", ImmutableSet.of(fromTargetId),
                                    ":mergedFromPostIdsPrevious", vote.getMergedFromPostIds())));
                    return VoteValue.None;
                }
                voteSchemaByUser.table().deleteItem(new DeleteItemSpec()
                        .withPrimaryKey(voteKey)
                        .withConditionExpression(condition)
                        .withNameMap(nameMap)
                        .withValueMap(Map.of(":mergedFromPostIdsPrevious", vote.getMergedFromPostIds())));
                return VoteValue.fromValue(vote.getVote());
            } catch (ConditionalCheckFailedException ex) {
                log.debug("Vote changed while undoing a merge, projectId {} userId {} postId {}", projectId, userId, toTargetId);
            }
        }
        log.warn("Vote keeps changing while undoing a merge, leaving it on the parent, projectId {} userId {} postId {}", projectId, userId, toTargetId);
        return VoteValue.None;
    }

    @Override
    public ImmutableMap<String, VoteModel> voteSearch(String projectId, String userId, ImmutableSet<String> targetIds) {
        if (targetIds.isEmpty()) {
            return ImmutableMap.of();
        }
        return singleTable.retryUnprocessed(dynamoDoc.batchGetItem(new TableKeysAndAttributes(voteSchemaByUser.tableName()).withPrimaryKeys(targetIds.stream()
                        .map(targetId -> voteSchemaByUser.primaryKey(Map.of(
                                "userId", userId,
                                "projectId", projectId,
                                "targetId", targetId)))
                        .toArray(PrimaryKey[]::new))))
                .map(voteSchemaByUser::fromItem)
                .filter(v -> v.getVote() != VoteValue.None.getValue())
                .collect(ImmutableMap.toImmutableMap(
                        VoteModel::getTargetId,
                        i -> i));
    }

    @Override
    public ListResponse<VoteModel> voteListByUser(String projectId, String userId, Optional<String> cursorOpt) {
        Page<Item, QueryOutcome> page = voteSchemaByUser.table().query(new QuerySpec()
                        .withHashKey(voteSchemaByUser.partitionKey(Map.of(
                                "userId", userId,
                                "projectId", projectId)))
                        .withRangeKeyCondition(new RangeKeyCondition(voteSchemaByUser.rangeKeyName())
                                .beginsWith(voteSchemaByUser.rangeValuePartial(Map.of())))
                        .withMaxPageSize(config.listFetchMax())
                        .withScanIndexForward(false)
                        .withExclusiveStartKey(cursorOpt
                                .map(serverSecretCursor::decryptString)
                                .map(lastEvaluatedKey -> new PrimaryKey(
                                        voteSchemaByUser.partitionKey(Map.of(
                                                "userId", userId,
                                                "projectId", projectId)),
                                        new KeyAttribute(voteSchemaByUser.rangeKeyName(), lastEvaluatedKey)))
                                .orElse(null)))
                .firstPage();
        return new ListResponse<>(
                page.getLowLevelResult()
                        .getItems()
                        .stream()
                        .map(item -> voteSchemaByUser.fromItem(item))
                        .filter(v -> v.getVote() != VoteValue.None.getValue())
                        .collect(ImmutableList.toImmutableList()),
                Optional.ofNullable(page.getLowLevelResult()
                                .getQueryResult()
                                .getLastEvaluatedKey())
                        .map(m -> m.get(voteSchemaByUser.rangeKeyName()))
                        .map(AttributeValue::getS)
                        .map(serverSecretCursor::encryptString));
    }

    @Override
    public ListResponse<VoteModel> voteListByTarget(String projectId, String targetId, Optional<String> cursorOpt) {
        Page<Item, QueryOutcome> page = voteSchemaByTarget.index().query(new QuerySpec()
                        .withHashKey(voteSchemaByTarget.partitionKey(Map.of(
                                "targetId", targetId,
                                "projectId", projectId)))
                        .withRangeKeyCondition(new RangeKeyCondition(voteSchemaByTarget.rangeKeyName())
                                .beginsWith(voteSchemaByTarget.rangeValuePartial(Map.of())))
                        .withMaxPageSize(config.listFetchMax())
                        .withScanIndexForward(false)
                        .withExclusiveStartKey(cursorOpt
                                .map(serverSecretCursor::decryptString)
                                .map(voteSchemaByTarget::toExclusiveStartKey)
                                .orElse(null)))
                .firstPage();
        return new ListResponse<>(
                page.getLowLevelResult()
                        .getItems()
                        .stream()
                        .map(item -> voteSchemaByTarget.fromItem(item))
                        .filter(v -> v.getVote() != VoteValue.None.getValue())
                        .collect(ImmutableList.toImmutableList()),
                Optional.ofNullable(page.getLowLevelResult()
                                .getQueryResult()
                                .getLastEvaluatedKey())
                        .map(voteSchemaByTarget::serializeLastEvaluatedKey)
                        .map(serverSecretCursor::encryptString));
    }

    @Override
    public ImmutableSet<String> express(String projectId, String userId, String targetId, Optional<String> expression) {
        return Optional.ofNullable(expressSchemaByUser.fromItem(
                        expression.isPresent()
                                ? expressSchemaByUser.table().putItem(new PutItemSpec()
                                        .withItem(expressSchemaByUser.toItem(new ExpressModel(userId, projectId, targetId, expression.map(ImmutableSet::of).orElse(ImmutableSet.of()))))
                                        .withReturnValues(ReturnValue.ALL_OLD))
                                .getItem()
                                : expressSchemaByUser.table().deleteItem(new DeleteItemSpec()
                                        .withPrimaryKey(expressSchemaByUser.primaryKey(Map.of(
                                                "userId", userId,
                                                "projectId", projectId,
                                                "targetId", targetId)))
                                        .withReturnValues(ReturnValue.ALL_OLD))
                                .getItem()))
                .map(ExpressModel::getExpressions)
                .orElse(ImmutableSet.of());
    }

    @Override
    public ImmutableSet<String> expressMultiAdd(String projectId, String userId, String targetId, ImmutableSet<String> addExpressions) {
        return expressMulti(projectId, userId, targetId, addExpressions, true);
    }

    @Override
    public ImmutableSet<String> expressMultiRemove(String projectId, String userId, String targetId, ImmutableSet<String> removeExpressions) {
        return expressMulti(projectId, userId, targetId, removeExpressions, false);
    }

    private ImmutableSet<String> expressMulti(String projectId, String userId, String targetId, ImmutableSet<String> expressions, boolean isAdd) {
        // Read only if there are any from a merge, which is rare
        ExpressModel previous = new ExpressModel(userId, projectId, targetId, ImmutableSet.of());
        for (int attempt = 0; attempt < MERGE_CONFLICT_ATTEMPTS_MAX; attempt++) {
            // From now on these are no longer controlled by a merge
            ImmutableSet<String> mergedExpressions = expressions.stream()
                    .map(previous::getMergedExpressionsOf)
                    .flatMap(ImmutableSet::stream)
                    .collect(ImmutableSet.toImmutableSet());
            try {
                return updateExpressions(previous, false,
                        isAdd ? expressions : ImmutableSet.of(),
                        isAdd ? ImmutableSet.of() : expressions,
                        ImmutableSet.of(),
                        mergedExpressions)
                        .map(ExpressModel::getExpressions)
                        .orElse(ImmutableSet.of());
            } catch (ConditionalCheckFailedException ex) {
                previous = getExpressConsistent(projectId, userId, targetId);
            }
        }
        throw new ApiException(Response.Status.CONFLICT, "Post is being changed, please try again");
    }

    /**
     * Updates expressions together with the marks of where they came from.
     *
     * @param previous Fails if marks have changed since, or if isExpressionsSame, also if expressions have changed
     */
    private Optional<ExpressModel> updateExpressions(
            ExpressModel previous,
            boolean isExpressionsSame,
            Set<String> expressionsToAdd,
            Set<String> expressionsToRemove,
            Set<String> mergedExpressionsToAdd,
            Set<String> mergedExpressionsToRemove) {
        HashMap<String, String> nameMap = Maps.newHashMap();
        HashMap<String, Object> valueMap = Maps.newHashMap();
        nameMap.put("#expressions", "expressions");
        nameMap.put("#mergedExpressions", "mergedExpressions");

        List<String> conditions = Lists.newArrayList(sameSetCondition("mergedExpressions", previous.getMergedExpressions(), valueMap));
        if (isExpressionsSame) {
            conditions.add(sameSetCondition("expressions", previous.getExpressions(), valueMap));
        }

        String updateExpression = expressSchemaByUser.upsertExpression(
                new ExpressModel(previous.getUserId(), previous.getProjectId(), previous.getTargetId(), ImmutableSet.of()),
                nameMap, valueMap, ImmutableSet.of("expressions", "mergedExpressions"),
                setChangeClause("ADD", "Add", expressionsToAdd, mergedExpressionsToAdd, valueMap)
                        + setChangeClause("DELETE", "Remove", expressionsToRemove, mergedExpressionsToRemove, valueMap));
        log.trace("Expressions update expression: {}", updateExpression);
        return Optional.ofNullable(expressSchemaByUser.fromItem(expressSchemaByUser.table().updateItem(new UpdateItemSpec()
                        .withPrimaryKey(expressSchemaByUser.primaryKey(Map.of(
                                "userId", previous.getUserId(),
                                "projectId", previous.getProjectId(),
                                "targetId", previous.getTargetId())))
                        .withConditionExpression(String.join(" AND ", conditions))
                        .withUpdateExpression(updateExpression)
                        .withNameMap(nameMap)
                        .withValueMap(valueMap)
                        .withReturnValues(ReturnValue.ALL_OLD))
                .getItem()));
    }

    private static String sameSetCondition(String attribute, Set<String> previous, Map<String, Object> valueMap) {
        if (previous.isEmpty()) {
            return "attribute_not_exists(#" + attribute + ")";
        }
        valueMap.put(":" + attribute + "Previous", previous);
        return "#" + attribute + " = :" + attribute + "Previous";
    }

    private static String setChangeClause(String action, String suffix, Set<String> expressions, Set<String> mergedExpressions, Map<String, Object> valueMap) {
        List<String> changes = Lists.newArrayList();
        if (!expressions.isEmpty()) {
            valueMap.put(":expressions" + suffix, expressions);
            changes.add("#expressions :expressions" + suffix);
        }
        if (!mergedExpressions.isEmpty()) {
            valueMap.put(":mergedExpressions" + suffix, mergedExpressions);
            changes.add("#mergedExpressions :mergedExpressions" + suffix);
        }
        return changes.isEmpty() ? "" : " " + action + " " + String.join(", ", changes);
    }

    private ExpressModel getExpressConsistent(String projectId, String userId, String targetId) {
        return Optional.ofNullable(expressSchemaByUser.fromItem(expressSchemaByUser.table().getItem(new GetItemSpec()
                        .withConsistentRead(true)
                        .withPrimaryKey(expressSchemaByUser.primaryKey(Map.of(
                                "userId", userId,
                                "projectId", projectId,
                                "targetId", targetId))))))
                .orElseGet(() -> new ExpressModel(userId, projectId, targetId, ImmutableSet.of()));
    }

    @Override
    public ImmutableSet<String> expressMerge(String projectId, String userId, String fromTargetId, String toTargetId, ImmutableSet<String> expressions, int expressionsMax) {
        for (int attempt = 0; attempt < MERGE_CONFLICT_ATTEMPTS_MAX; attempt++) {
            ExpressModel target = getExpressConsistent(projectId, userId, toTargetId);
            ImmutableSet<String> expressionsToAdd = Sets.difference(expressions, target.getExpressions()).stream()
                    .limit(Math.max(0, expressionsMax - target.getExpressions().size()))
                    .collect(ImmutableSet.toImmutableSet());
            // Includes those already there because of another merged post
            ImmutableSet<String> mergedExpressions = expressions.stream()
                    .filter(expression -> expressionsToAdd.contains(expression)
                            || !target.getMergedExpressionsOf(expression).isEmpty())
                    .map(expression -> ExpressModel.mergedExpression(fromTargetId, expression))
                    .collect(ImmutableSet.toImmutableSet());
            if (mergedExpressions.isEmpty()) {
                return ImmutableSet.of();
            }
            try {
                updateExpressions(target, true, expressionsToAdd, ImmutableSet.of(), mergedExpressions, ImmutableSet.of());
                return expressionsToAdd;
            } catch (ConditionalCheckFailedException ex) {
                log.debug("Expressions changed during a merge, projectId {} userId {} postId {}", projectId, userId, toTargetId);
            }
        }
        log.warn("Expressions keep changing during a merge, not adding any, projectId {} userId {} postId {}", projectId, userId, toTargetId);
        return ImmutableSet.of();
    }

    @Override
    public ImmutableSet<String> expressUnmerge(String projectId, String userId, String fromTargetId, String toTargetId) {
        for (int attempt = 0; attempt < MERGE_CONFLICT_ATTEMPTS_MAX; attempt++) {
            ExpressModel target = getExpressConsistent(projectId, userId, toTargetId);
            ImmutableSet<String> mergedExpressions = target.getExpressions().stream()
                    .map(expression -> ExpressModel.mergedExpression(fromTargetId, expression))
                    .filter(target.getMergedExpressions()::contains)
                    .collect(ImmutableSet.toImmutableSet());
            if (mergedExpressions.isEmpty()) {
                return ImmutableSet.of();
            }
            ImmutableSet<String> expressionsToRemove = target.getExpressions().stream()
                    .filter(expression -> target.getMergedExpressionsOf(expression)
                            .equals(ImmutableSet.of(ExpressModel.mergedExpression(fromTargetId, expression))))
                    .collect(ImmutableSet.toImmutableSet());
            try {
                updateExpressions(target, true, ImmutableSet.of(), expressionsToRemove, ImmutableSet.of(), mergedExpressions);
                return expressionsToRemove;
            } catch (ConditionalCheckFailedException ex) {
                log.debug("Expressions changed while undoing a merge, projectId {} userId {} postId {}", projectId, userId, toTargetId);
            }
        }
        log.warn("Expressions keep changing while undoing a merge, leaving them on the parent, projectId {} userId {} postId {}", projectId, userId, toTargetId);
        return ImmutableSet.of();
    }

    @Override
    public ImmutableMap<String, ExpressModel> expressSearch(String projectId, String userId, ImmutableSet<String> targetIds) {
        if (targetIds.isEmpty()) {
            return ImmutableMap.of();
        }
        return singleTable.retryUnprocessed(dynamoDoc.batchGetItem(new TableKeysAndAttributes(expressSchemaByUser.tableName()).withPrimaryKeys(targetIds.stream()
                        .map(targetId -> expressSchemaByUser.primaryKey(Map.of(
                                "userId", userId,
                                "projectId", projectId,
                                "targetId", targetId)))
                        .toArray(PrimaryKey[]::new))))
                .map(expressSchemaByUser::fromItem)
                .filter(e -> !e.getExpressions().isEmpty())
                .collect(ImmutableMap.toImmutableMap(
                        ExpressModel::getTargetId,
                        i -> i));
    }

    @Override
    public ListResponse<ExpressModel> expressListByUser(String projectId, String userId, Optional<String> cursorOpt) {
        Page<Item, QueryOutcome> page = expressSchemaByUser.table().query(new QuerySpec()
                        .withHashKey(expressSchemaByUser.partitionKey(Map.of(
                                "userId", userId,
                                "projectId", projectId)))
                        .withRangeKeyCondition(new RangeKeyCondition(expressSchemaByUser.rangeKeyName())
                                .beginsWith(expressSchemaByUser.rangeValuePartial(Map.of())))
                        .withMaxPageSize(config.listFetchMax())
                        .withScanIndexForward(false)
                        .withExclusiveStartKey(cursorOpt
                                .map(serverSecretCursor::decryptString)
                                .map(lastEvaluatedKey -> new PrimaryKey(
                                        expressSchemaByUser.partitionKey(Map.of(
                                                "userId", userId,
                                                "projectId", projectId)),
                                        new KeyAttribute(expressSchemaByUser.rangeKeyName(), lastEvaluatedKey)))
                                .orElse(null)))
                .firstPage();
        return new ListResponse<>(
                page.getLowLevelResult()
                        .getItems()
                        .stream()
                        .map(item -> expressSchemaByUser.fromItem(item))
                        .filter(e -> !e.getExpressions().isEmpty())
                        .collect(ImmutableList.toImmutableList()),
                Optional.ofNullable(page.getLowLevelResult()
                                .getQueryResult()
                                .getLastEvaluatedKey())
                        .map(m -> m.get(expressSchemaByUser.rangeKeyName()))
                        .map(AttributeValue::getS)
                        .map(serverSecretCursor::encryptString));
    }

    @Override
    public ListResponse<ExpressModel> expressListByTarget(String projectId, String targetId, Optional<String> cursorOpt) {
        Page<Item, QueryOutcome> page = expressSchemaByTarget.index().query(new QuerySpec()
                        .withHashKey(expressSchemaByTarget.partitionKey(Map.of(
                                "targetId", targetId,
                                "projectId", projectId)))
                        .withRangeKeyCondition(new RangeKeyCondition(expressSchemaByTarget.rangeKeyName())
                                .beginsWith(expressSchemaByTarget.rangeValuePartial(Map.of())))
                        .withMaxPageSize(config.listFetchMax())
                        .withScanIndexForward(false)
                        .withExclusiveStartKey(cursorOpt
                                .map(serverSecretCursor::decryptString)
                                .map(expressSchemaByTarget::toExclusiveStartKey)
                                .orElse(null)))
                .firstPage();
        return new ListResponse<>(
                page.getLowLevelResult()
                        .getItems()
                        .stream()
                        .map(item -> expressSchemaByTarget.fromItem(item))
                        .filter(e -> !e.getExpressions().isEmpty())
                        .collect(ImmutableList.toImmutableList()),
                Optional.ofNullable(page.getLowLevelResult()
                                .getQueryResult()
                                .getLastEvaluatedKey())
                        .map(expressSchemaByTarget::serializeLastEvaluatedKey)
                        .map(serverSecretCursor::encryptString));
    }

    private TransactionModel adjustmentTransaction(String projectId, String userId, long balanceDiff, TransactionType transactionType, String summary, Optional<String> idempotentKey) {
        return new TransactionModel(
                userId,
                projectId,
                idempotentKey.orElseGet(this::genTransactionId),
                Instant.now(),
                balanceDiff,
                transactionType.name(),
                null,
                summary,
                Instant.now().plus(config.transactionExpiry()).getEpochSecond());
    }

    @Override
    public TransactionModel balanceAdjust(String projectId, String userId, long balanceDiff, TransactionType transactionType, String summary, Optional<String> idempotentKey) {
        if (balanceDiff == Long.MIN_VALUE) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Amount is too large");
        }
        TransactionModel transaction = adjustmentTransaction(projectId, userId, balanceDiff, transactionType, summary, idempotentKey);
        Map<String, Object> valMap = Maps.newHashMap(Map.of(
                ":zero", 0L,
                ":balanceDiff", balanceDiff));
        if (balanceDiff < 0L) {
            valMap.put(":balanceDiffAbs", -balanceDiff);
        }
        TransactWriteItemsRequest request = new TransactWriteItemsRequest().withTransactItems(
                new TransactWriteItem().withPut(new Put()
                        .withTableName(transactionSchema.tableName())
                        .withItem(ItemUtils.toAttributeValues(transactionSchema.toItem(transaction)))
                        .withConditionExpression("attribute_not_exists(#partitionKey)")
                        .withExpressionAttributeNames(Map.of("#partitionKey", transactionSchema.partitionKeyName()))),
                new TransactWriteItem().withUpdate(new Update()
                        .withTableName(userSchema.tableName())
                        .withKey(ItemUtils.toAttributeValueMap(userSchema.primaryKey(Map.of(
                                "userId", userId,
                                "projectId", projectId))))
                        .withConditionExpression("attribute_exists(#partitionKey)"
                                + (balanceDiff < 0L ? " AND #balance >= :balanceDiffAbs" : ""))
                        .withUpdateExpression("SET #balance = if_not_exists(#balance, :zero) + :balanceDiff")
                        .withExpressionAttributeNames(Map.of(
                                "#partitionKey", userSchema.partitionKeyName(),
                                "#balance", "balance"))
                        .withExpressionAttributeValues(ItemUtils.fromSimpleMap(valMap))));
        for (int attempt = 1; ; attempt++) {
            try {
                dynamo.transactWriteItems(request);
                return transaction;
            } catch (TransactionCanceledException ex) {
                ImmutableList<Boolean> isConditionFailed = ex.getCancellationReasons().stream()
                        .map(reason -> "ConditionalCheckFailed".equals(reason.getCode()))
                        .collect(ImmutableList.toImmutableList());
                if (isConditionFailed.get(0)) {
                    throw new ApiException(Response.Status.CONFLICT, "Transaction already exists", ex);
                }
                if (isConditionFailed.get(1)) {
                    throw balanceDiff < 0L
                            ? new ApiException(Response.Status.BAD_REQUEST, "Not enough credits", ex)
                            : new ApiException(Response.Status.NOT_FOUND, "User not found", ex);
                }
                if (ex.getCancellationReasons().stream().map(CancellationReason::getCode).noneMatch("TransactionConflict"::equals)) {
                    throw ex;
                }
                if (attempt >= BALANCE_ADJUST_ATTEMPTS_MAX) {
                    throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "User was changed at the same time, please try again.", ex);
                }
                Uninterruptibles.sleepUninterruptibly(Duration.ofMillis(ThreadLocalRandom.current().nextLong(20L * attempt)));
            }
        }
    }

    @Override
    public TransactionModel balanceAdjustTransaction(String projectId, String userId, long balanceDiff, TransactionType transactionType, String summary, Optional<String> idempotentKey) {
        TransactionModel transaction = adjustmentTransaction(projectId, userId, balanceDiff, transactionType, summary, idempotentKey);
        try {
            transactionSchema.table().putItem(new PutItemSpec()
                    .withItem(transactionSchema.toItem(transaction))
                    .withConditionExpression("attribute_not_exists(#partitionKey)")
                    .withNameMap(new NameMap().with("#partitionKey", transactionSchema.partitionKeyName())));
        } catch (ConditionalCheckFailedException ex) {
            throw new ApiException(Response.Status.CONFLICT, "You found an UUID collision, it's better than winning the lottery.", ex);
        }
        return transaction;
    }

    @Override
    public FundTransfer fundTransferBetweenTargets(String projectId, String userId, String fromTargetId, String toTargetId) {
        long transferAmount = Optional.ofNullable(fundSchemaByUser.fromItem(fundSchemaByUser.table().deleteItem(new DeleteItemSpec()
                                .withPrimaryKey(fundSchemaByUser.primaryKey(Map.of(
                                        "userId", userId,
                                        "projectId", projectId,
                                        "targetId", fromTargetId)))
                                .withReturnValues(ReturnValue.ALL_OLD))
                        .getItem()))
                .map(FundModel::getFundAmount)
                .orElse(0L);

        // This is a critical time here where we have withdrawn funds from one target
        // but have not deposited to other one.

        long targetAmountPrevious = transferAmount == 0L ? 0L
                : fund(projectId, userId, toTargetId, transferAmount);

        return new FundTransfer(transferAmount, targetAmountPrevious);
    }

    @Override
    public Optional<Long> fundRefund(String projectId, String userId, String targetId, String transactionType, String summary) {
        PrimaryKey fundKey = fundSchemaByUser.primaryKey(Map.of(
                "userId", userId,
                "projectId", projectId,
                "targetId", targetId));
        for (int attempt = 1; ; attempt++) {
            long amount = Optional.ofNullable(fundSchemaByUser.fromItem(fundSchemaByUser.table().getItem(new GetItemSpec()
                            .withConsistentRead(true)
                            .withPrimaryKey(fundKey))))
                    .map(FundModel::getFundAmount)
                    .orElse(0L);
            if (amount <= 0L) {
                return Optional.of(0L);
            }
            try {
                dynamo.transactWriteItems(new TransactWriteItemsRequest().withTransactItems(
                        new TransactWriteItem().withUpdate(new Update()
                                .withTableName(userSchema.tableName())
                                .withKey(ItemUtils.toAttributeValueMap(userSchema.primaryKey(Map.of(
                                        "userId", userId,
                                        "projectId", projectId))))
                                .withConditionExpression("attribute_exists(#partitionKey)")
                                .withUpdateExpression("SET #balance = if_not_exists(#balance, :zero) + :amount")
                                .withExpressionAttributeNames(Map.of(
                                        "#partitionKey", userSchema.partitionKeyName(),
                                        "#balance", "balance"))
                                .withExpressionAttributeValues(ItemUtils.fromSimpleMap(Map.of(
                                        ":zero", 0L,
                                        ":amount", amount)))),
                        new TransactWriteItem().withDelete(new Delete()
                                .withTableName(fundSchemaByUser.tableName())
                                .withKey(ItemUtils.toAttributeValueMap(fundKey))
                                .withConditionExpression("#fundAmount = :amount")
                                .withExpressionAttributeNames(Map.of("#fundAmount", "fundAmount"))
                                .withExpressionAttributeValues(ItemUtils.fromSimpleMap(Map.of(":amount", amount)))),
                        new TransactWriteItem().withPut(new Put()
                                .withTableName(transactionSchema.tableName())
                                .withItem(ItemUtils.toAttributeValues(transactionSchema.toItem(
                                        fundTransaction(projectId, userId, targetId, -amount, transactionType, summary)))))));
                return Optional.of(amount);
            } catch (TransactionCanceledException ex) {
                if ("ConditionalCheckFailed".equals(ex.getCancellationReasons().get(0).getCode())) {
                    return Optional.empty();
                }
                boolean isChanged = ex.getCancellationReasons().stream().map(CancellationReason::getCode)
                        .anyMatch(code -> "ConditionalCheckFailed".equals(code) || "TransactionConflict".equals(code));
                if (!isChanged || attempt >= REFUND_ATTEMPTS_MAX) {
                    throw ex;
                }
                Uninterruptibles.sleepUninterruptibly(50L * attempt, TimeUnit.MILLISECONDS);
            }
        }
    }

    @Extern
    @Override
    public TransactionAndFundPrevious fund(String projectId, String userId, String targetId, long fundDiff, String transactionType, String summary) {
        long fundAmountPrevious = fund(projectId, userId, targetId, fundDiff);
        TransactionModel transaction = fundTransaction(projectId, userId, targetId, fundDiff, transactionType, summary);
        try {
            transactionSchema.table().putItem(new PutItemSpec()
                    .withItem(transactionSchema.toItem(transaction))
                    .withConditionExpression("attribute_not_exists(#partitionKey)")
                    .withNameMap(new NameMap().with("#partitionKey", transactionSchema.partitionKeyName())));
        } catch (ConditionalCheckFailedException ex) {
            throw new ApiException(Response.Status.CONFLICT, "You found an UUID collision, it's better than winning the lottery.", ex);
        }
        return new TransactionAndFundPrevious(transaction, fundAmountPrevious);
    }

    private TransactionModel fundTransaction(String projectId, String userId, String targetId, long fundDiff, String transactionType, String summary) {
        return new TransactionModel(
                userId,
                projectId,
                genTransactionId(),
                Instant.now(),
                fundDiff,
                transactionType,
                targetId,
                summary,
                Instant.now().plus(config.transactionExpiry()).getEpochSecond());
    }

    /**
     * Returns previous fund
     */
    public long fund(String projectId, String userId, String targetId, long fundDiff) {
        Optional<String> conditionExpressionOpt = Optional.empty();
        HashMap<String, String> nameMap = Maps.newHashMap();
        HashMap<String, Object> valueMap = Maps.newHashMap();
        nameMap.put("#fundAmount", "fundAmount");
        valueMap.put(":zero", 0L);
        valueMap.put(":fundDiff", fundDiff);
        if (fundDiff == Long.MIN_VALUE) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Amount is too large");
        }
        if (fundDiff < 0) {
            valueMap.put(":minFundAmount", Math.negateExact(fundDiff));
            conditionExpressionOpt = Optional.of("attribute_exists(#fundAmount) AND #fundAmount >= :minFundAmount");
        }
        String updateExpression = fundSchemaByUser.upsertExpression(new FundModel(userId, projectId, targetId, 0L), nameMap, valueMap,
                ImmutableSet.of("fundAmount"), ", #fundAmount = if_not_exists(#fundAmount, :zero) + :fundDiff");
        log.trace("Fund expression: {}", updateExpression);
        long fundAmountPrevious = Optional.ofNullable(fundSchemaByUser.fromItem(fundSchemaByUser.table().updateItem(new UpdateItemSpec()
                                .withPrimaryKey(fundSchemaByUser.primaryKey(Map.of(
                                        "userId", userId,
                                        "projectId", projectId,
                                        "targetId", targetId)))
                                .withConditionExpression(conditionExpressionOpt.orElse(null))
                                .withUpdateExpression(updateExpression)
                                .withNameMap(nameMap)
                                .withValueMap(valueMap)
                                .withReturnValues(ReturnValue.ALL_OLD))
                        .getItem()))
                .map(FundModel::getFundAmount)
                .orElse(0L);
        return fundAmountPrevious;
    }

    @Override
    public ImmutableMap<String, FundModel> fundSearch(String projectId, String userId, ImmutableSet<String> targetIds) {
        if (targetIds.isEmpty()) {
            return ImmutableMap.of();
        }
        return singleTable.retryUnprocessed(dynamoDoc.batchGetItem(new TableKeysAndAttributes(fundSchemaByUser.tableName()).withPrimaryKeys(targetIds.stream()
                        .map(targetId -> fundSchemaByUser.primaryKey(Map.of(
                                "userId", userId,
                                "projectId", projectId,
                                "targetId", targetId)))
                        .toArray(PrimaryKey[]::new))))
                .map(fundSchemaByUser::fromItem)
                .filter(f -> f.getFundAmount() != 0L)
                .collect(ImmutableMap.toImmutableMap(
                        FundModel::getTargetId,
                        i -> i));
    }

    @Override
    public ListResponse<FundModel> fundListByUser(String projectId, String userId, Optional<String> cursorOpt) {
        Page<Item, QueryOutcome> page = fundSchemaByUser.table().query(new QuerySpec()
                        .withHashKey(fundSchemaByUser.partitionKey(Map.of(
                                "userId", userId,
                                "projectId", projectId)))
                        .withRangeKeyCondition(new RangeKeyCondition(fundSchemaByUser.rangeKeyName())
                                .beginsWith(fundSchemaByUser.rangeValuePartial(Map.of())))
                        .withMaxPageSize(config.listFetchMax())
                        .withScanIndexForward(false)
                        .withExclusiveStartKey(cursorOpt
                                .map(serverSecretCursor::decryptString)
                                .map(lastEvaluatedKey -> new PrimaryKey(
                                        fundSchemaByUser.partitionKey(Map.of(
                                                "userId", userId,
                                                "projectId", projectId)),
                                        new KeyAttribute(fundSchemaByUser.rangeKeyName(), lastEvaluatedKey)))
                                .orElse(null)))
                .firstPage();
        return new ListResponse<>(
                page.getLowLevelResult()
                        .getItems()
                        .stream()
                        .map(item -> fundSchemaByUser.fromItem(item))
                        .filter(f -> f.getFundAmount() != 0L)
                        .collect(ImmutableList.toImmutableList()),
                Optional.ofNullable(page.getLowLevelResult()
                                .getQueryResult()
                                .getLastEvaluatedKey())
                        .map(m -> m.get(fundSchemaByUser.rangeKeyName()))
                        .map(AttributeValue::getS)
                        .map(serverSecretCursor::encryptString));
    }

    @Override
    public ListResponse<FundModel> fundListByTarget(String projectId, String targetId, Optional<String> cursorOpt) {
        Page<Item, QueryOutcome> page = fundSchemaByTarget.index().query(new QuerySpec()
                        .withHashKey(fundSchemaByTarget.partitionKey(Map.of(
                                "targetId", targetId,
                                "projectId", projectId)))
                        .withRangeKeyCondition(new RangeKeyCondition(fundSchemaByTarget.rangeKeyName())
                                .beginsWith(fundSchemaByTarget.rangeValuePartial(Map.of())))
                        .withMaxPageSize(config.listFetchMax())
                        .withScanIndexForward(false)
                        .withExclusiveStartKey(cursorOpt
                                .map(serverSecretCursor::decryptString)
                                .map(fundSchemaByTarget::toExclusiveStartKey)
                                .orElse(null)))
                .firstPage();
        return new ListResponse<>(
                page.getLowLevelResult()
                        .getItems()
                        .stream()
                        .map(item -> fundSchemaByTarget.fromItem(item))
                        .filter(f -> f.getFundAmount() != 0L)
                        .collect(ImmutableList.toImmutableList()),
                Optional.ofNullable(page.getLowLevelResult()
                                .getQueryResult()
                                .getLastEvaluatedKey())
                        .map(fundSchemaByTarget::serializeLastEvaluatedKey)
                        .map(serverSecretCursor::encryptString));
    }

    @Override
    public ListResponse<TransactionModel> transactionList(String projectId, String userId, Predicate<TransactionModel> filter, Optional<String> cursorOpt) {
        return transactionListFiltered(cursor -> transactionListPage(projectId, userId, cursor), filter, cursorOpt);
    }

    @Override
    public ListResponse<TransactionModel> transactionListForProject(String projectId, Predicate<TransactionModel> filter, Optional<String> cursorOpt) {
        return transactionListFiltered(cursor -> transactionListForProjectPage(projectId, cursor), filter, cursorOpt);
    }

    private ListResponse<TransactionModel> transactionListFiltered(Function<Optional<String>, ListResponse<TransactionModel>> fetchPage, Predicate<TransactionModel> filter, Optional<String> cursorOpt) {
        ImmutableList<TransactionModel> transactions = ImmutableList.of();
        for (int page = 0; page < config.transactionFilterPagesMax() && transactions.isEmpty(); page++) {
            ListResponse<TransactionModel> response = fetchPage.apply(cursorOpt);
            transactions = response.getItems().stream().filter(filter).collect(ImmutableList.toImmutableList());
            cursorOpt = response.getCursorOpt();
            if (cursorOpt.isEmpty()) {
                break;
            }
        }
        return new ListResponse<>(transactions, cursorOpt);
    }

    private ListResponse<TransactionModel> transactionListForProjectPage(String projectId, Optional<String> cursorOpt) {
        Page<Item, QueryOutcome> page = transactionByProjectIdSchema.index().query(new QuerySpec()
                        .withHashKey(transactionByProjectIdSchema.partitionKey(Map.of(
                                "projectId", projectId)))
                        .withRangeKeyCondition(new RangeKeyCondition(transactionByProjectIdSchema.rangeKeyName())
                                .beginsWith(transactionByProjectIdSchema.rangeValuePartial(Map.of())))
                        .withMaxPageSize(config.listFetchMax())
                        .withScanIndexForward(false)
                        .withExclusiveStartKey(cursorOpt
                                .map(serverSecretCursor::decryptString)
                                .map(transactionByProjectIdSchema::toExclusiveStartKey)
                                .orElse(null)))
                .firstPage();
        return new ListResponse<>(
                page.getLowLevelResult()
                        .getItems()
                        .stream()
                        .map(item -> transactionByProjectIdSchema.fromItem(item))
                        .collect(ImmutableList.toImmutableList()),
                Optional.ofNullable(page.getLowLevelResult()
                                .getQueryResult()
                                .getLastEvaluatedKey())
                        .map(transactionByProjectIdSchema::serializeLastEvaluatedKey)
                        .map(serverSecretCursor::encryptString));
    }

    private ListResponse<TransactionModel> transactionListPage(String projectId, String userId, Optional<String> cursorOpt) {
        Page<Item, QueryOutcome> page = transactionSchema.table().query(new QuerySpec()
                        .withHashKey(transactionSchema.partitionKey(Map.of(
                                "userId", userId,
                                "projectId", projectId)))
                        .withRangeKeyCondition(new RangeKeyCondition(transactionSchema.rangeKeyName())
                                .beginsWith(transactionSchema.rangeValuePartial(Map.of())))
                        .withMaxPageSize(config.listFetchMax())
                        .withScanIndexForward(false)
                        .withExclusiveStartKey(cursorOpt
                                .map(serverSecretCursor::decryptString)
                                .map(lastEvaluatedKey -> new PrimaryKey(
                                        transactionSchema.partitionKey(Map.of(
                                                "userId", userId,
                                                "projectId", projectId)),
                                        new KeyAttribute(transactionSchema.rangeKeyName(), lastEvaluatedKey)))
                                .orElse(null)))
                .firstPage();
        return new ListResponse<>(
                page.getLowLevelResult()
                        .getItems()
                        .stream()
                        .map(item -> transactionSchema.fromItem(item))
                        .collect(ImmutableList.toImmutableList()),
                Optional.ofNullable(page.getLowLevelResult()
                                .getQueryResult()
                                .getLastEvaluatedKey())
                        .map(m -> m.get(transactionSchema.rangeKeyName()))
                        .map(AttributeValue::getS)
                        .map(serverSecretCursor::encryptString));
    }

    @Extern
    @Override
    public void deleteAllForProject(String projectId) {
        // Delete votes
        Iterables.partition(StreamSupport.stream(voteSchemaByProjectId.index().query(new QuerySpec()
                                        .withHashKey(voteSchemaByProjectId.partitionKey(Map.of(
                                                "projectId", projectId)))
                                        .withRangeKeyCondition(new RangeKeyCondition(voteSchemaByProjectId.rangeKeyName())
                                                .beginsWith(voteSchemaByProjectId.rangeValuePartial(Map.of()))))
                                .pages()
                                .spliterator(), false)
                        .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                        .map(voteSchemaByProjectId::fromItem)
                        .filter(vote -> projectId.equals(vote.getProjectId()))
                        .collect(ImmutableSet.toImmutableSet()), DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(votesBatch -> {
                    TableWriteItems tableWriteItems = new TableWriteItems(voteSchemaByUser.tableName());
                    votesBatch.stream()
                            .map(vote -> voteSchemaByUser.primaryKey(Map.of(
                                    "userId", vote.getUserId(),
                                    "projectId", projectId,
                                    "targetId", vote.getTargetId())))
                            .forEach(tableWriteItems::addPrimaryKeyToDelete);
                    singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(tableWriteItems));
                });

        // Delete express
        Iterables.partition(StreamSupport.stream(expressSchemaByProjectId.index().query(new QuerySpec()
                                        .withHashKey(expressSchemaByProjectId.partitionKey(Map.of(
                                                "projectId", projectId)))
                                        .withRangeKeyCondition(new RangeKeyCondition(expressSchemaByProjectId.rangeKeyName())
                                                .beginsWith(expressSchemaByProjectId.rangeValuePartial(Map.of()))))
                                .pages()
                                .spliterator(), false)
                        .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                        .map(expressSchemaByProjectId::fromItem)
                        .filter(express -> projectId.equals(express.getProjectId()))
                        .collect(ImmutableSet.toImmutableSet()), DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(expressesBatch -> {
                    TableWriteItems tableWriteItems = new TableWriteItems(expressSchemaByUser.tableName());
                    expressesBatch.stream()
                            .map(express -> expressSchemaByUser.primaryKey(Map.of(
                                    "userId", express.getUserId(),
                                    "projectId", projectId,
                                    "targetId", express.getTargetId())))
                            .forEach(tableWriteItems::addPrimaryKeyToDelete);
                    singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(tableWriteItems));
                });

        // Delete fund
        Iterables.partition(StreamSupport.stream(fundSchemaByProjectId.index().query(new QuerySpec()
                                        .withHashKey(fundSchemaByProjectId.partitionKey(Map.of(
                                                "projectId", projectId)))
                                        .withRangeKeyCondition(new RangeKeyCondition(fundSchemaByProjectId.rangeKeyName())
                                                .beginsWith(fundSchemaByProjectId.rangeValuePartial(Map.of()))))
                                .pages()
                                .spliterator(), false)
                        .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                        .map(fundSchemaByProjectId::fromItem)
                        .filter(fund -> projectId.equals(fund.getProjectId()))
                        .collect(ImmutableSet.toImmutableSet()), DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(fundsBatch -> {
                    TableWriteItems tableWriteItems = new TableWriteItems(fundSchemaByUser.tableName());
                    fundsBatch.stream()
                            .map(fund -> fundSchemaByUser.primaryKey(Map.of(
                                    "userId", fund.getUserId(),
                                    "projectId", projectId,
                                    "targetId", fund.getTargetId())))
                            .forEach(tableWriteItems::addPrimaryKeyToDelete);
                    singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(tableWriteItems));
                });

        // Delete transactions
        Iterables.partition(StreamSupport.stream(transactionByProjectIdSchema.index().query(new QuerySpec()
                                        .withHashKey(transactionByProjectIdSchema.partitionKey(Map.of(
                                                "projectId", projectId)))
                                        .withRangeKeyCondition(new RangeKeyCondition(transactionByProjectIdSchema.rangeKeyName())
                                                .beginsWith(transactionByProjectIdSchema.rangeValuePartial(Map.of()))))
                                .pages()
                                .spliterator(), false)
                        .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                        .map(transactionByProjectIdSchema::fromItem)
                        .filter(transaction -> projectId.equals(transaction.getProjectId()))
                        .collect(ImmutableSet.toImmutableSet()), DYNAMO_WRITE_BATCH_MAX_SIZE)
                .forEach(transactionsBatch -> {
                    TableWriteItems tableWriteItems = new TableWriteItems(transactionSchema.tableName());
                    transactionsBatch.stream()
                            .map(transaction -> transactionSchema.primaryKey(Map.of(
                                    "userId", transaction.getUserId(),
                                    "projectId", projectId,
                                    "transactionId", transaction.getTransactionId())))
                            .forEach(tableWriteItems::addPrimaryKeyToDelete);
                    singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(tableWriteItems));
                });
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(VoteStore.class).to(DynamoVoteStore.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
