// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;


import com.google.common.base.Enums;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.Transaction;
import com.smotana.clearflask.api.model.TransactionType;
import com.smotana.clearflask.api.model.VoteOption;
import com.smotana.clearflask.util.IdUtil;
import io.dataspray.singletable.DynamoTable;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NonNull;
import lombok.Value;

import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;

import static io.dataspray.singletable.TableType.Gsi;
import static io.dataspray.singletable.TableType.Primary;

public interface VoteStore {

    /**
     * @param targetId refers to
     *                 - ideaId for idea voting
     *                 - commentId for comment voting
     *                 - categoryId for subscriptions
     * @return Returns previous vote.
     */
    VoteValue vote(String projectId, String userId, String targetId, VoteValue vote);

    ImmutableMap<String, VoteModel> voteSearch(String projectId, String userId, ImmutableSet<String> targetIds);

    /**
     * Ordered by targetId desc.
     */
    ListResponse<VoteModel> voteListByUser(String projectId, String userId, Optional<String> cursorOpt);

    ListResponse<VoteModel> voteListByTarget(String projectId, String targetId, Optional<String> cursorOpt);


    /**
     * Returns all previous expressions.
     */
    ImmutableSet<String> express(String projectId, String userId, String targetId, Optional<String> expression);

    /**
     * Returns all previous expressions.
     */
    ImmutableSet<String> expressMultiAdd(String projectId, String userId, String targetId, ImmutableSet<String> addExpressions);

    /**
     * Returns all previous expressions.
     */
    ImmutableSet<String> expressMultiRemove(String projectId, String userId, String targetId, ImmutableSet<String> removeExpressions);

    /**
     * Carries a vote over to the post it is merged into. A vote the user gave there directly takes precedence.
     *
     * @return Whether the vote was added
     */
    boolean voteMerge(String projectId, String userId, String fromTargetId, String toTargetId, VoteValue vote);

    /**
     * Takes back a vote carried over by a merge, unless the user has voted directly since or another merged post still
     * accounts for it.
     *
     * @return Vote removed
     */
    VoteValue voteUnmerge(String projectId, String userId, String fromTargetId, String toTargetId);

    /**
     * Same as votes, expressions given directly take precedence.
     *
     * @param expressionsMax Limit of expressions the user may have on the target
     * @return Expressions added
     */
    ImmutableSet<String> expressMerge(String projectId, String userId, String fromTargetId, String toTargetId, ImmutableSet<String> expressions, int expressionsMax);

    /**
     * @return Expressions removed
     */
    ImmutableSet<String> expressUnmerge(String projectId, String userId, String fromTargetId, String toTargetId);

    ImmutableMap<String, ExpressModel> expressSearch(String projectId, String userId, ImmutableSet<String> targetIds);

    /**
     * Ordered by targetId desc.
     */
    ListResponse<ExpressModel> expressListByUser(String projectId, String userId, Optional<String> cursorOpt);

    ListResponse<ExpressModel> expressListByTarget(String projectId, String targetId, Optional<String> cursorOpt);


    default String genTransactionId() {
        return IdUtil.randomAscId();
    }

    default TransactionModel balanceAdjust(String projectId, String userId, long balanceDiff, String summary, Optional<String> idempotentKey) {
        return balanceAdjust(projectId, userId, balanceDiff, TransactionType.ADJUSTMENT, summary, idempotentKey);
    }

    /**
     * Changes the balance of the user and records the transaction, all or nothing. Follow up with
     * {@link UserStore#indexUserBalance}.
     */
    TransactionModel balanceAdjust(String projectId, String userId, long balanceDiff, TransactionType transactionType, String summary, Optional<String> idempotentKey);

    default TransactionModel balanceAdjustTransaction(String projectId, String userId, long balanceDiff, String summary, Optional<String> idempotentKey) {
        return balanceAdjustTransaction(projectId, userId, balanceDiff, TransactionType.ADJUSTMENT, summary, idempotentKey);
    }

    /**
     * Records a balance change that was already made, such as the starting balance of a new user.
     */
    TransactionModel balanceAdjustTransaction(String projectId, String userId, long balanceDiff, TransactionType transactionType, String summary, Optional<String> idempotentKey);

    FundTransfer fundTransferBetweenTargets(String projectId, String userId, String fromTargetId, String toTargetId);

    /**
     * Gives the entire fund back to the balance of the user, all or nothing. If called concurrently, only one of the
     * calls gives the refund.
     *
     * @return Amount refunded, or empty if user does not exist and the fund was left alone
     */
    Optional<Long> fundRefund(String projectId, String userId, String targetId, String transactionType, String summary);

    TransactionAndFundPrevious fund(String projectId, String userId, String targetId, long fundDiff, String transactionType, String summary);

    ImmutableMap<String, FundModel> fundSearch(String projectId, String userId, ImmutableSet<String> targetIds);

    /**
     * Ordered by targetId desc.
     */
    ListResponse<FundModel> fundListByUser(String projectId, String userId, Optional<String> cursorOpt);

    ListResponse<FundModel> fundListByTarget(String projectId, String targetId, Optional<String> cursorOpt);

    /**
     * Ordered by created desc.
     */
    default ListResponse<TransactionModel> transactionList(String projectId, String userId, Optional<String> cursorOpt) {
        return transactionList(projectId, userId, transaction -> true, cursorOpt);
    }

    /**
     * May return fewer results than there are, even none, as long as a cursor is present.
     */
    ListResponse<TransactionModel> transactionList(String projectId, String userId, Predicate<TransactionModel> filter, Optional<String> cursorOpt);

    /** Same as transactionList, across all users of the project. */
    ListResponse<TransactionModel> transactionListForProject(String projectId, Predicate<TransactionModel> filter, Optional<String> cursorOpt);

    void deleteAllForProject(String projectId);

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    class TransactionAndFundPrevious {
        TransactionModel transaction;
        long fundAmountPrevious;
    }

    @Value
    class FundTransfer {
        long amountTransferred;
        /** What the user had on the target before */
        long targetAmountPrevious;
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    class ListResponse<T> {
        ImmutableList<T> items;
        Optional<String> cursorOpt;
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = {"userId", "projectId"}, rangePrefix = "vote", rangeKeys = "targetId")
    @DynamoTable(type = Gsi, indexNumber = 1, partitionKeys = {"targetId", "projectId"}, rangePrefix = "voteByTarget", rangeKeys = "userId")
    @DynamoTable(type = Gsi, indexNumber = 2, partitionKeys = {"projectId"}, rangePrefix = "voteByProjectId")
    class VoteModel {
        @NonNull
        String userId;

        @NonNull
        String projectId;

        @NonNull
        String targetId;

        @NonNull
        int vote; // Vote enum

        /**
         * Posts merged into this one that the vote came from. Empty if the user voted here directly.
         */
        @NonNull
        ImmutableSet<String> mergedFromPostIds;

        public VoteModel(String userId, String projectId, String targetId, int vote) {
            this(userId, projectId, targetId, vote, ImmutableSet.of());
        }
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = {"userId", "projectId"}, rangePrefix = "express", rangeKeys = "targetId")
    @DynamoTable(type = Gsi, indexNumber = 1, partitionKeys = {"targetId", "projectId"}, rangePrefix = "expressByTarget", rangeKeys = "userId")
    @DynamoTable(type = Gsi, indexNumber = 2, partitionKeys = {"projectId"}, rangePrefix = "expressByProjectId")
    class ExpressModel {
        @NonNull
        String userId;

        @NonNull
        String projectId;

        @NonNull
        String targetId;

        @NonNull
        ImmutableSet<String> expressions;

        /**
         * Expressions that came from posts merged into this one, see {@link #mergedExpression}. Those not included were
         * given here directly.
         */
        @NonNull
        ImmutableSet<String> mergedExpressions;

        public ExpressModel(String userId, String projectId, String targetId, ImmutableSet<String> expressions) {
            this(userId, projectId, targetId, expressions, ImmutableSet.of());
        }

        public static String mergedExpression(String postId, String expression) {
            return postId + " " + expression;
        }

        public ImmutableSet<String> getMergedExpressionsOf(String expression) {
            return getMergedExpressions().stream()
                    .filter(mergedExpression -> mergedExpression.endsWith(" " + expression))
                    .collect(ImmutableSet.toImmutableSet());
        }
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = {"userId", "projectId"}, rangePrefix = "fund", rangeKeys = {"targetId"})
    @DynamoTable(type = Gsi, indexNumber = 1, partitionKeys = {"targetId", "projectId"}, rangePrefix = "fundByTarget", rangeKeys = {"userId"})
    @DynamoTable(type = Gsi, indexNumber = 2, partitionKeys = {"projectId"}, rangePrefix = "fundByProjectId")
    class FundModel {
        @NonNull
        String userId;

        @NonNull
        String projectId;

        @NonNull
        String targetId;

        @NonNull
        long fundAmount;
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = {"userId", "projectId"}, rangePrefix = "transaction", rangeKeys = {"transactionId"})
    @DynamoTable(type = Gsi, indexNumber = 2, partitionKeys = {"projectId"}, rangePrefix = "transactionByProjectId", rangeKeys = {"created"})
    class TransactionModel {
        @NonNull
        String userId;

        @NonNull
        String projectId;

        @NonNull
        String transactionId;

        @NonNull
        Instant created;

        @NonNull
        long amount;

        @NonNull
        String transactionType;

        /**
         * Optional resource ID involved in this transaction. Resource type depends on the transactionType. Ex, for Vote
         * type, this resource id is of the voted Idea. For Adjustment type, resource id is user id of the admin that
         * initiated the adjustment.
         */
        String targetId;

        String summary;

        @NonNull
        long ttlInEpochSec;

        public Transaction toTransaction() {
            return new Transaction(
                    getUserId(),
                    getTransactionId(),
                    getCreated(),
                    getAmount(),
                    // Stored in either case
                    Enums.getIfPresent(TransactionType.class, getTransactionType().toUpperCase(Locale.ROOT))
                            .or(TransactionType.ADJUSTMENT),
                    getTargetId(),
                    getSummary());
        }
    }

    enum VoteValue {
        Upvote(1),
        Downvote(-1),
        None(0);

        private int value;

        VoteValue(int value) {
            this.value = value;
        }

        public int getValue() {
            return value;
        }

        public VoteOption toVoteOption() {
            switch (this) {
                case Upvote:
                    return VoteOption.UPVOTE;
                case Downvote:
                    return VoteOption.DOWNVOTE;
                case None:
                    return VoteOption.NONE;
                default:
                    throw new RuntimeException("Unknown Vote: " + this);
            }
        }

        public static VoteValue fromVoteOption(VoteOption voteOption) {
            switch (voteOption) {
                case UPVOTE:
                    return VoteValue.Upvote;
                case DOWNVOTE:
                    return VoteValue.Downvote;
                case NONE:
                    return VoteValue.None;
                default:
                    throw new RuntimeException("Unknown VoteOption: " + voteOption);
            }
        }

        public static VoteValue fromValue(int value) {
            switch (value) {
                case 1:
                    return VoteValue.Upvote;
                case -1:
                    return VoteValue.Downvote;
                case 0:
                    return VoteValue.None;
                default:
                    throw new RuntimeException("Unknown value: " + value);
            }
        }
    }
}
