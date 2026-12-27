// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.amazonaws.services.dynamodbv2.AmazonDynamoDB;
import com.amazonaws.services.dynamodbv2.model.CancellationReason;
import com.amazonaws.services.dynamodbv2.model.TransactionCanceledException;
import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.name.Names;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.api.model.TransactionType;
import com.smotana.clearflask.store.VoteStore.*;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.impl.DynamoVoteStore;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.testutil.RetryUtil;
import com.smotana.clearflask.util.DefaultServerSecret;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.util.ServerSecretTest;
import com.smotana.clearflask.web.ApiException;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import lombok.extern.slf4j.Slf4j;
import org.junit.Test;

import javax.ws.rs.core.Response;
import java.util.*;
import java.util.function.Function;

import static com.smotana.clearflask.store.VoteStore.VoteValue.*;
import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Slf4j
public class VoteStoreTest extends AbstractTest {

    @Inject
    private VoteStore store;
    @Inject
    private SingleTable singleTable;
    @Inject
    private AmazonDynamoDB dynamo;

    @Override
    protected void configure() {
        super.configure();

        install(Modules.override(
                DynamoVoteStore.module(),
                InMemoryDynamoDbProvider.module(),
                SingleTableProvider.module(),
                DefaultServerSecret.module(Names.named("cursor"))
        ).with(new AbstractModule() {
            @Override
            protected void configure() {
                install(ConfigSystem.overrideModule(DefaultServerSecret.Config.class, Names.named("cursor"), om -> {
                    om.override(om.id().sharedKey()).withValue(ServerSecretTest.getRandomSharedKey());
                }));
                install(ConfigSystem.overrideModule(DynamoVoteStore.Config.class, om -> {
                    om.override(om.id().listFetchMax()).withValue(1);
                }));
            }
        }));
    }

    @Test(timeout = 10_000L)
    public void testVote() throws Exception {
        String projectId = IdUtil.randomId();
        String userId = IdUtil.randomId();
        String ideaId1 = IdUtil.randomAscId();
        String ideaId2 = IdUtil.randomAscId();
        String ideaId3 = IdUtil.randomAscId();

        assertEquals(None, store.vote(projectId, userId, ideaId1, Upvote));
        assertEquals(Upvote, store.vote(projectId, userId, ideaId1, Downvote));
        assertEquals(None, store.vote(projectId, userId, ideaId2, Downvote));
        assertEquals(None, store.vote(projectId, userId, ideaId3, Upvote));
        assertEquals(Upvote, store.vote(projectId, userId, ideaId3, None));

        ListResponse<VoteModel> result = store.voteListByUser(projectId, userId, Optional.empty());
        assertEquals(ImmutableList.of(ideaId2), result.getItems().stream().map(VoteModel::getTargetId).collect(ImmutableList.toImmutableList()));
        assertTrue(result.getCursorOpt().isPresent());
        result = store.voteListByUser(projectId, userId, result.getCursorOpt());
        assertEquals(ImmutableList.of(ideaId1), result.getItems().stream().map(VoteModel::getTargetId).collect(ImmutableList.toImmutableList()));
        assertTrue(result.getCursorOpt().isPresent());
        result = store.voteListByUser(projectId, userId, result.getCursorOpt());
        assertEquals(ImmutableList.of(), result.getItems().stream().map(VoteModel::getTargetId).collect(ImmutableList.toImmutableList()));
        assertFalse(result.getCursorOpt().isPresent());

        assertEquals(ImmutableSet.of(), store.voteSearch(projectId, userId, ImmutableSet.of("non-existent-id")).keySet());
        assertEquals(ImmutableSet.of(), store.voteSearch(projectId, userId, ImmutableSet.of(ideaId3)).keySet());
        assertEquals(ImmutableSet.of(ideaId1), store.voteSearch(projectId, userId, ImmutableSet.of(ideaId1)).keySet());
        assertEquals(ImmutableSet.of(ideaId2), store.voteSearch(projectId, userId, ImmutableSet.of(ideaId2, "non-existent-id")).keySet());
        assertEquals(ImmutableSet.of(ideaId1, ideaId2), store.voteSearch(projectId, userId, ImmutableSet.of(ideaId1, ideaId2)).keySet());
    }

    @Test(timeout = 10_000L)
    public void testVoteListByTarget() throws Exception {
        String projectId = IdUtil.randomId();
        String ideaId = IdUtil.randomId();
        String userId1 = IdUtil.randomId();
        String userId2 = IdUtil.randomId();
        String userId3 = IdUtil.randomId();

        assertEquals(None, store.vote(projectId, userId1, ideaId, Upvote));
        assertEquals(Upvote, store.vote(projectId, userId1, ideaId, Downvote));
        assertEquals(None, store.vote(projectId, userId2, ideaId, Downvote));
        assertEquals(None, store.vote(projectId, userId3, ideaId, Upvote));
        assertEquals(Upvote, store.vote(projectId, userId3, ideaId, None));

        // Wait to propagate to GSI
        RetryUtil.retry(() -> assertFalse(store.voteListByTarget(projectId, ideaId, Optional.empty()).getItems().isEmpty()));

        HashSet<String> expectedResults = Sets.newHashSet(userId1, userId2);
        ListResponse<VoteModel> result = store.voteListByTarget(projectId, ideaId, Optional.empty());
        ImmutableList<String> userIds = result.getItems().stream().map(VoteModel::getUserId).collect(ImmutableList.toImmutableList());
        assertTrue(expectedResults.containsAll(userIds));
        assertTrue(expectedResults.removeAll(userIds));
        assertTrue(result.getCursorOpt().isPresent());
        result = store.voteListByTarget(projectId, ideaId, result.getCursorOpt());
        userIds = result.getItems().stream().map(VoteModel::getUserId).collect(ImmutableList.toImmutableList());
        assertTrue(expectedResults.containsAll(userIds));
        assertTrue(expectedResults.removeAll(userIds));
        assertTrue(result.getCursorOpt().isPresent());
        result = store.voteListByTarget(projectId, ideaId, result.getCursorOpt());
        userIds = result.getItems().stream().map(VoteModel::getUserId).collect(ImmutableList.toImmutableList());
        assertTrue(userIds.isEmpty());
        assertFalse(result.getCursorOpt().isPresent());
    }

    @Test(timeout = 10_000L)
    public void testFundMinValueRejected() throws Exception {
        String projectId = IdUtil.randomId();
        store.fund(projectId, "user", "idea", 1L, "vote", "summary");
        try {
            store.fund(projectId, "user", "idea", Long.MIN_VALUE, "vote", "summary");
            fail();
        } catch (ApiException ex) {
            assertEquals(Response.Status.BAD_REQUEST, ex.getStatus());
        }
        assertEquals(1L, store.fundSearch(projectId, "user", ImmutableSet.of("idea")).get("idea").getFundAmount());
    }

    @Test(timeout = 10_000L)
    public void testExpress() throws Exception {
        String projectId = IdUtil.randomId();
        String userId = IdUtil.randomId();
        String ideaId1 = IdUtil.randomAscId();
        String ideaId2 = IdUtil.randomAscId();
        String ideaId3 = IdUtil.randomAscId();

        assertEquals(ImmutableSet.of(), store.express(projectId, userId, ideaId1, Optional.of("🎈")));
        assertEquals(ImmutableSet.of("🎈"), store.express(projectId, userId, ideaId1, Optional.empty()));
        assertEquals(ImmutableSet.of(), store.express(projectId, userId, ideaId1, Optional.of("❤️")));
        assertEquals(ImmutableSet.of("❤️"), store.expressMultiAdd(projectId, userId, ideaId1, ImmutableSet.of("💚", "💜", "🀄︎", "🇲🇳")));
        assertEquals(ImmutableSet.of("❤️", "💚", "💜", "🀄︎", "🇲🇳"), store.expressMultiAdd(projectId, userId, ideaId1, ImmutableSet.of("🇲🇳")));
        assertEquals(ImmutableSet.of("❤️", "💚", "💜", "🀄︎", "🇲🇳"), store.expressMultiRemove(projectId, userId, ideaId1, ImmutableSet.of("💚", "💜")));
        assertEquals(ImmutableSet.of("❤️", "🀄︎", "🇲🇳"), store.expressMultiRemove(projectId, userId, ideaId1, ImmutableSet.of("💚")));
        assertEquals(ImmutableSet.of("❤️", "🇲🇳", "🀄︎"), store.express(projectId, userId, ideaId1, Optional.of("🚾")));
        assertEquals(ImmutableSet.of("🚾"), store.expressMultiRemove(projectId, userId, ideaId1, ImmutableSet.of("❤️")));
        assertEquals(ImmutableSet.of(), store.express(projectId, userId, ideaId2, Optional.of("❔")));
        assertEquals(ImmutableSet.of(), store.expressMultiRemove(projectId, userId, ideaId3, ImmutableSet.of("💜")));
        assertEquals(ImmutableSet.of(), store.expressMultiAdd(projectId, userId, ideaId3, ImmutableSet.of("💜")));
        assertEquals(ImmutableSet.of("💜"), store.express(projectId, userId, ideaId3, Optional.empty()));

        ListResponse<ExpressModel> result = store.expressListByUser(projectId, userId, Optional.empty());
        assertEquals(ImmutableList.of(ideaId2), result.getItems().stream().map(ExpressModel::getTargetId).collect(ImmutableList.toImmutableList()));
        assertTrue(result.getCursorOpt().isPresent());
        result = store.expressListByUser(projectId, userId, result.getCursorOpt());
        assertEquals(ImmutableList.of(ideaId1), result.getItems().stream().map(ExpressModel::getTargetId).collect(ImmutableList.toImmutableList()));
        assertTrue(result.getCursorOpt().isPresent());
        result = store.expressListByUser(projectId, userId, result.getCursorOpt());
        assertEquals(ImmutableList.of(), result.getItems().stream().map(ExpressModel::getTargetId).collect(ImmutableList.toImmutableList()));
        assertFalse(result.getCursorOpt().isPresent());

        assertEquals(ImmutableSet.of(), store.expressSearch(projectId, userId, ImmutableSet.of("non-existent-id")).keySet());
        assertEquals(ImmutableSet.of(), store.expressSearch(projectId, userId, ImmutableSet.of(ideaId3)).keySet());
        assertEquals(ImmutableSet.of(ideaId1), store.expressSearch(projectId, userId, ImmutableSet.of(ideaId1)).keySet());
        assertEquals(ImmutableSet.of(ideaId2), store.expressSearch(projectId, userId, ImmutableSet.of(ideaId2, "non-existent-id")).keySet());
        assertEquals(ImmutableSet.of(ideaId1, ideaId2), store.expressSearch(projectId, userId, ImmutableSet.of(ideaId1, ideaId2)).keySet());
    }

    @Test(timeout = 10_000L)
    public void testExpressListByTarget() throws Exception {
        String projectId = IdUtil.randomId();
        String ideaId = IdUtil.randomId();
        String userId1 = IdUtil.randomId();
        String userId2 = IdUtil.randomId();
        String userId3 = IdUtil.randomId();

        store.express(projectId, userId1, ideaId, Optional.of("🎈"));
        store.expressMultiAdd(projectId, userId2, ideaId, ImmutableSet.of("💚", "💜", "🀄︎", "🇲🇳"));
        store.expressMultiRemove(projectId, userId2, ideaId, ImmutableSet.of("💚", "💜"));
        store.express(projectId, userId3, ideaId, Optional.of("🚾"));
        store.express(projectId, userId3, ideaId, Optional.empty());

        // When a user takes away all expressions (userId3 in this case), the target still remains and is iterable.
        // Therefore we cannot predict the order and need to continuously get new items until there are no more.
        HashSet<String> expectedResults = Sets.newHashSet(userId1, userId2);
        ListResponse<ExpressModel> result = null;
        do {
            result = store.expressListByTarget(projectId, ideaId, Optional.ofNullable(result).flatMap(ListResponse::getCursorOpt));
            ImmutableList<String> userIds = result.getItems().stream().map(ExpressModel::getUserId).collect(ImmutableList.toImmutableList());
            log.info("Expected remaining: {} given: {}", expectedResults, userIds);
            assertTrue(expectedResults.containsAll(userIds));
            expectedResults.removeAll(userIds);
        } while (result.getCursorOpt().isPresent());
        assertTrue(expectedResults.isEmpty());
    }

    @Test(timeout = 10_000L)
    public void testFund() throws Exception {
        String projectId = IdUtil.randomId();
        String userId = IdUtil.randomId();
        String ideaId1 = IdUtil.randomAscId();
        String ideaId2 = IdUtil.randomAscId();
        String ideaId3 = IdUtil.randomAscId();

        assertEquals(4L, store.fund(projectId, userId, ideaId1, 4L, "transaction-type1", "summary1").getTransaction().getAmount());
        assertEquals(-2L, store.fund(projectId, userId, ideaId1, -2L, "transaction-type2", "summary2").getTransaction().getAmount());
        try {
            store.fund(projectId, userId, ideaId1, -3L, "transaction-type-fail", "summary-fail");
            fail();
        } catch (ConditionalCheckFailedException ex) {
            // Expected
        }
        assertEquals(3L, store.fund(projectId, userId, ideaId2, 3L, "transaction-type3", "summary3").getTransaction().getAmount());

        ListResponse<FundModel> result = store.fundListByUser(projectId, userId, Optional.empty());
        assertEquals(ImmutableList.of(ideaId2), result.getItems().stream().map(FundModel::getTargetId).collect(ImmutableList.toImmutableList()));
        assertTrue(result.getCursorOpt().isPresent());
        result = store.fundListByUser(projectId, userId, result.getCursorOpt());
        assertEquals(ImmutableList.of(ideaId1), result.getItems().stream().map(FundModel::getTargetId).collect(ImmutableList.toImmutableList()));
        assertTrue(result.getCursorOpt().isPresent());
        result = store.fundListByUser(projectId, userId, result.getCursorOpt());
        assertEquals(ImmutableList.of(), result.getItems().stream().map(FundModel::getTargetId).collect(ImmutableList.toImmutableList()));
        assertFalse(result.getCursorOpt().isPresent());

        assertEquals(5L, store.fund(projectId, userId, ideaId3, 5L, "transaction-type4", "summary4").getTransaction().getAmount());
        assertEquals(-5L, store.fund(projectId, userId, ideaId3, -5L, "transaction-type5", "summary5").getTransaction().getAmount());

        assertEquals(ImmutableSet.of(), store.fundSearch(projectId, userId, ImmutableSet.of("non-existent-id")).keySet());
        assertEquals(ImmutableSet.of(), store.fundSearch(projectId, userId, ImmutableSet.of(ideaId3)).keySet());
        assertEquals(ImmutableSet.of(ideaId1), store.fundSearch(projectId, userId, ImmutableSet.of(ideaId1)).keySet());
        assertEquals(ImmutableSet.of(ideaId2), store.fundSearch(projectId, userId, ImmutableSet.of(ideaId2, "non-existent-id")).keySet());
        assertEquals(ImmutableSet.of(ideaId1, ideaId2), store.fundSearch(projectId, userId, ImmutableSet.of(ideaId1, ideaId2)).keySet());
    }

    @Test(timeout = 10_000L)
    public void testFundListByTarget() throws Exception {
        String projectId = IdUtil.randomId();
        String ideaId = IdUtil.randomId();
        String userId1 = IdUtil.randomId();
        String userId2 = IdUtil.randomId();
        String userId3 = IdUtil.randomId();

        assertEquals(3L, store.fund(projectId, userId3, ideaId, 3L, "transaction-type4", "summary4").getTransaction().getAmount());
        assertEquals(-3L, store.fund(projectId, userId3, ideaId, -3L, "transaction-type5", "summary5").getTransaction().getAmount());
        assertEquals(4L, store.fund(projectId, userId1, ideaId, 4L, "transaction-type1", "summary1").getTransaction().getAmount());
        assertEquals(-2L, store.fund(projectId, userId1, ideaId, -2L, "transaction-type2", "summary2").getTransaction().getAmount());
        assertEquals(8L, store.fund(projectId, userId2, ideaId, 8L, "transaction-type3", "summary3").getTransaction().getAmount());

        // When a user takes away funding (userId3 in this case), the target still remains and is iterable.
        // Therefore we cannot predict the order and need to continuously get new items until there are no more.
        HashSet<String> expectedResults = Sets.newHashSet(userId1, userId2);
        ListResponse<FundModel> result = null;
        do {
            result = store.fundListByTarget(projectId, ideaId, Optional.ofNullable(result).flatMap(ListResponse::getCursorOpt));
            ImmutableList<String> userIds = result.getItems().stream().map(FundModel::getUserId).collect(ImmutableList.toImmutableList());
            log.info("Expected remaining: {} given: {}", expectedResults, userIds);
            assertTrue(expectedResults.containsAll(userIds));
            expectedResults.removeAll(userIds);
        } while (result.getCursorOpt().isPresent());
        assertTrue(expectedResults.isEmpty());
    }

    @Test(timeout = 10_000L)
    public void testTransactionListForProject() throws Exception {
        String projectId = IdUtil.randomId();
        String userId1 = IdUtil.randomId();
        String userId2 = IdUtil.randomId();
        store.balanceAdjustTransaction(projectId, userId1, 10L, TransactionType.INCOME, "income", Optional.of("id1"));
        store.fund(projectId, userId1, "post", 4L, "vote", "summary");
        store.balanceAdjustTransaction(projectId, userId2, 20L, "adjustment", Optional.of("id2"));
        store.balanceAdjustTransaction(IdUtil.randomId(), userId2, 30L, "other project", Optional.of("id3"));

        assertEquals(ImmutableSet.of(10L, 4L, 20L), amounts(cursorOpt -> store.transactionListForProject(projectId, transaction -> true, cursorOpt)));
        // Skips pages without a match
        assertEquals(ImmutableSet.of(4L), amounts(cursorOpt -> store.transactionListForProject(projectId,
                transaction -> transaction.toTransaction().getTransactionType() == TransactionType.VOTE, cursorOpt)));
        assertEquals(ImmutableSet.of(10L), amounts(cursorOpt -> store.transactionList(projectId, userId1,
                transaction -> transaction.toTransaction().getTransactionType() == TransactionType.INCOME, cursorOpt)));
    }

    private static ImmutableSet<Long> amounts(Function<Optional<String>, ListResponse<TransactionModel>> list) {
        ImmutableSet.Builder<Long> amounts = ImmutableSet.builder();
        Optional<String> cursorOpt = Optional.empty();
        do {
            ListResponse<TransactionModel> response = list.apply(cursorOpt);
            response.getItems().forEach(transaction -> amounts.add(transaction.getAmount()));
            cursorOpt = response.getCursorOpt();
        } while (cursorOpt.isPresent());
        return amounts.build();
    }

    @Test(timeout = 10_000L)
    public void testTransaction() throws Exception {
        String projectId = IdUtil.randomId();
        String userId = IdUtil.randomId();
        String ideaId1 = IdUtil.randomAscId();
        String ideaId2 = IdUtil.randomAscId();
        String ideaId3 = IdUtil.randomAscId();

        List<TransactionModel> expectedTransactions = Lists.newArrayList();

        assertMakeTransaction(expectedTransactions, projectId, userId, ideaId1, 4L);
        assertMakeTransaction(expectedTransactions, projectId, userId, ideaId1, 16L);
        assertMakeTransaction(expectedTransactions, projectId, userId, ideaId1, 3L);
        assertMakeTransaction(expectedTransactions, projectId, userId, ideaId2, 8L);
        assertMakeTransaction(expectedTransactions, projectId, userId, ideaId2, 8L);
        assertMakeTransaction(expectedTransactions, projectId, userId, ideaId1, 0L);
        assertMakeTransaction(expectedTransactions, projectId, userId, ideaId3, 5L);
        assertMakeTransaction(expectedTransactions, projectId, userId, ideaId3, 0L);
    }

    private void assertMakeTransaction(List<TransactionModel> expectedTransactions, String projectId, String userId, String ideaId, long fundAmount) {
        String transactionType = UUID.randomUUID().toString();
        String summary = UUID.randomUUID().toString();
        TransactionAndFundPrevious fundResult = store.fund(projectId, userId, ideaId, fundAmount, transactionType, summary);
        assertEquals(new TransactionModel(
                        userId,
                        projectId,
                        fundResult.getTransaction().getTransactionId(),
                        fundResult.getTransaction().getCreated(),
                        fundResult.getTransaction().getAmount(),
                        transactionType,
                        ideaId,
                        summary,
                        fundResult.getTransaction().getTtlInEpochSec()),
                fundResult.getTransaction());
        expectedTransactions.add(fundResult.getTransaction());

        ListIterator<TransactionModel> expectedTransactionIterator = expectedTransactions.listIterator(expectedTransactions.size());
        long pages = 0;
        Optional<String> cursor = Optional.empty();
        do {
            ListResponse<TransactionModel> listResult = store.transactionList(projectId, userId, cursor);
            pages++;
            cursor = listResult.getCursorOpt();
            listResult.getItems().forEach(actualTransaction -> {
                assertTrue(expectedTransactionIterator.hasPrevious());
                assertEquals(expectedTransactionIterator.previous(), actualTransaction);
            });
        } while (cursor.isPresent());
        assertFalse(expectedTransactionIterator.hasPrevious());
        assertEquals(expectedTransactions.size() + 1, pages);
    }

    @Test(timeout = 10_000L)
    public void testBalanceAdjustIsAllOrNothing() throws Exception {
        String projectId = IdUtil.randomId();
        TableSchema<UserStore.UserModel> userSchema = singleTable.parseTableSchema(UserStore.UserModel.class);
        assertStatus(Response.Status.NOT_FOUND, () -> store.balanceAdjust(projectId, "user", 5L, "summary", Optional.of("key")));
        userSchema.table().putItem(userSchema.toItem(MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId).userId("user").balance(10L).build()));

        assertEquals(5L, store.balanceAdjust(projectId, "user", 5L, "summary", Optional.of("key")).getAmount());
        assertStatus(Response.Status.CONFLICT, () -> store.balanceAdjust(projectId, "user", 5L, "summary", Optional.of("key")));
        assertStatus(Response.Status.BAD_REQUEST, () -> store.balanceAdjust(projectId, "user", -16L, "summary", Optional.empty()));
        store.balanceAdjust(projectId, "user", -15L, "summary", Optional.empty());

        assertEquals(0L, userSchema.fromItem(userSchema.table().getItem(userSchema.primaryKey(Map.of(
                "projectId", projectId, "userId", "user")))).getBalance());
        List<Long> amounts = Lists.newArrayList();
        Optional<String> cursorOpt = Optional.empty();
        do {
            ListResponse<TransactionModel> page = store.transactionList(projectId, "user", cursorOpt);
            page.getItems().forEach(transaction -> amounts.add(transaction.getAmount()));
            cursorOpt = page.getCursorOpt();
        } while (cursorOpt.isPresent());
        Collections.sort(amounts);
        assertEquals(ImmutableList.of(-15L, 5L), amounts);
    }

    @Test(timeout = 20_000L)
    public void testBalanceAdjustIsRepeatedOnConflict() throws Exception {
        String projectId = IdUtil.randomId();
        TableSchema<UserStore.UserModel> userSchema = singleTable.parseTableSchema(UserStore.UserModel.class);
        userSchema.table().putItem(userSchema.toItem(MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId).userId("user").balance(10L).build()));
        TransactionCanceledException conflict = new TransactionCanceledException("expected").withCancellationReasons(
                new CancellationReason().withCode("None"), new CancellationReason().withCode("TransactionConflict"));
        AmazonDynamoDB conflicting = mock(AmazonDynamoDB.class);
        when(conflicting.transactWriteItems(any())).thenThrow(conflict).thenThrow(conflict)
                .thenAnswer(call -> dynamo.transactWriteItems(call.getArgument(0)));
        inject(store, "dynamo", conflicting);

        store.balanceAdjust(projectId, "user", 5L, "summary", Optional.of("key"));
        assertEquals(15L, userSchema.fromItem(userSchema.table().getItem(userSchema.primaryKey(Map.of(
                "projectId", projectId, "userId", "user")))).getBalance());
        verify(conflicting, times(3)).transactWriteItems(any());

        doThrow(conflict).when(conflicting).transactWriteItems(any());
        assertStatus(Response.Status.SERVICE_UNAVAILABLE, () -> store.balanceAdjust(projectId, "user", 5L, "summary", Optional.of("key2")));
        inject(store, "dynamo", dynamo);
        store.balanceAdjust(projectId, "user", 5L, "summary", Optional.of("key2"));
    }

    private static void assertStatus(Response.Status status, Runnable call) {
        assertEquals(status, assertThrows(ApiException.class, call::run).getStatus());
    }

    @Test(timeout = 10_000L)
    public void testTransactionTypeOfVoteInAnyCase() {
        VoteStore.TransactionModel transaction = MockModelUtil.getRandomTransaction();
        for (String type : new String[]{"vote", "VOTE"}) {
            assertEquals(TransactionType.VOTE,
                    transaction.toBuilder().transactionType(type).build().toTransaction().getTransactionType());
        }
        assertEquals(TransactionType.ADJUSTMENT,
                transaction.toBuilder().transactionType("unknown").build().toTransaction().getTransactionType());
    }
}
