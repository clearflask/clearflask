// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.amazonaws.services.dynamodbv2.document.PrimaryKey;
import com.amazonaws.services.dynamodbv2.document.spec.UpdateItemSpec;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import com.google.inject.name.Names;
import com.google.inject.util.Modules;
import com.google.inject.AbstractModule;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.api.model.CommentUpdate;
import com.smotana.clearflask.api.model.IdeaUpdateAdmin;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore.SearchEngine;
import com.smotana.clearflask.store.VoteStore.VoteValue;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.elastic.ElasticUtil;
import com.smotana.clearflask.store.impl.DynamoElasticCommentStore;
import com.smotana.clearflask.store.impl.DynamoElasticIdeaStore;
import com.smotana.clearflask.store.impl.DynamoVoteStore;
import com.smotana.clearflask.store.mysql.MysqlUtil;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.DefaultServerSecret;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.util.ServerSecretTest;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import org.elasticsearch.client.RestHighLevelClient;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.conf.Settings;
import org.jooq.conf.StatementType;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.Before;
import org.junit.Test;

import javax.ws.rs.core.Response;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Vote, expression, fund and comment records must stay consistent with the counters shown on posts. */
public class IdeaCommentIntegrityTest extends AbstractTest {

    @Inject
    private IdeaStore ideaStore;
    @Inject
    private CommentStore commentStore;
    @Inject
    private VoteStore voteStore;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private SingleTable singleTable;

    private final String projectId = IdUtil.randomId();
    private final List<String> sqlStatements = new CopyOnWriteArrayList<>();

    @Override
    protected void configure() {
        super.configure();
        bindMock(ProjectStore.class);
        bindMock(UserStore.class);
        bindMock(ElasticUtil.class);
        bindMock(ContentStore.class);
        bind(RestHighLevelClient.class).toInstance(mock(RestHighLevelClient.class));
        bind(DSLContext.class).toInstance(DSL.using(new MockConnection(ctx -> {
            sqlStatements.add(ctx.sql());
            return new MockResult[]{new MockResult(1)};
        }), SQLDialect.MYSQL, new Settings().withStatementType(StatementType.STATIC_STATEMENT)));
        install(Modules.override(
                InMemoryDynamoDbProvider.module(),
                SingleTableProvider.module(),
                DynamoElasticIdeaStore.module(),
                DynamoElasticCommentStore.module(),
                DynamoVoteStore.module(),
                MysqlUtil.module(),
                Sanitizer.module(),
                DefaultServerSecret.module(Names.named("cursor"))
        ).with(new AbstractModule() {
            @Override
            protected void configure() {
                install(ConfigSystem.overrideModule(DefaultServerSecret.Config.class, Names.named("cursor"), om ->
                        om.override(om.id().sharedKey()).withValue(ServerSecretTest.getRandomSharedKey())));
            }
        }));
    }

    @Before
    public void setupMocks() {
        when(projectStore.getSearchEngineForProject(anyString())).thenReturn(SearchEngine.READWRITE_MYSQL);
    }

    @Test(timeout = 30_000L)
    public void mergeAndUnmergeMovesVotesExpressionsAndFunds() {
        IdeaModel idea = createIdea();
        IdeaModel parent = createIdea();
        ideaStore.voteIdea(projectId, idea.getIdeaId(), "user1", VoteValue.Upvote);
        ideaStore.voteIdea(projectId, idea.getIdeaId(), "user2", VoteValue.Upvote);
        ideaStore.voteIdea(projectId, parent.getIdeaId(), "user3", VoteValue.Upvote);
        for (String user : ImmutableList.of("user1", "user2")) {
            ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), user, e -> 1d, "👀");
        }
        ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), "user1", e -> 1d, "🤪");
        ideaStore.expressIdeaAdd(projectId, parent.getIdeaId(), "user3", e -> 1d, "👀");
        ideaStore.fundIdea(projectId, idea.getIdeaId(), "user1", 10L, "vote", "summary");

        IdeaStore.MergeResponse merged = ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d);
        assertEquals(parent.getIdeaId(), merged.getIdea().getMergedToPostId());
        assertEquals(ImmutableSet.of(idea.getIdeaId()), merged.getParentIdea().getMergedPostIds());
        assertEquals(Long.valueOf(3L), merged.getParentIdea().getVoteValue());
        assertEquals(ImmutableMap.of("👀", 3L, "🤪", 1L), merged.getParentIdea().getExpressions());
        assertEquals(4d, merged.getParentIdea().getExpressionsValue(), 0.001);
        assertEquals(Long.valueOf(10L), merged.getParentIdea().getFunded());
        assertEquals(10L, fundAmount("user1", parent));

        merged = ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), true, (c, e) -> 1d);
        assertEquals(null, merged.getIdea().getMergedToPostId());
        assertEquals(Long.valueOf(1L), merged.getParentIdea().getVoteValue());
        assertEquals(ImmutableMap.of("👀", 1L), merged.getParentIdea().getExpressions());
        assertEquals(1d, merged.getParentIdea().getExpressionsValue(), 0.001);
    }

    @Test(timeout = 30_000L)
    public void mergeManyDifferentExpressions() {
        IdeaModel idea = createIdea();
        IdeaModel parent = createIdea();
        for (int i = 0; i < 120; i++) {
            ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), "user" + i / 20, e -> 1d, emoji(i));
        }
        assertEquals(120, ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d)
                .getParentIdea().getExpressions().size());
    }

    @Test(timeout = 30_000L)
    public void mergeLimitsDifferentExpressionsPerPost() {
        IdeaModel parent = createIdea();
        IdeaModel first = createIdea();
        IdeaModel second = createIdea();
        IdeaModel third = createIdea();
        for (int i = 0; i < 150; i++) {
            ideaStore.expressIdeaAdd(projectId, first.getIdeaId(), "user" + i / 20, e -> 1d, emoji(i));
            // Overlaps with first by 100
            ideaStore.expressIdeaAdd(projectId, second.getIdeaId(), "other" + i / 20, e -> 1d, emoji(i + 50));
        }
        ideaStore.expressIdeaAdd(projectId, third.getIdeaId(), "user1", e -> 1d, emoji(200));
        ideaStore.voteIdea(projectId, third.getIdeaId(), "user1", VoteValue.Upvote);
        ideaStore.mergeIdeas(projectId, first.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d);
        assertEquals(200, ideaStore.mergeIdeas(projectId, second.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d)
                .getParentIdea().getExpressions().size());

        assertStatus(Response.Status.BAD_REQUEST, () -> ideaStore.mergeIdeas(projectId, third.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d));
        assertEquals(null, ideaStore.getIdea(projectId, third.getIdeaId()).get().getMergedToPostId());
        assertEquals(VoteValue.None, voteValue("user1", parent));

        // Nothing new is added by this one
        IdeaModel fourth = createIdea();
        ideaStore.expressIdeaAdd(projectId, fourth.getIdeaId(), "user9", e -> 1d, emoji(0));
        assertEquals(Long.valueOf(2L), ideaStore.mergeIdeas(projectId, fourth.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d)
                .getParentIdea().getExpressions().get(emoji(0)));
    }

    @Test(timeout = 30_000L)
    public void mergeLimitsDifferentExpressionsPerUser() {
        IdeaModel parent = createIdea();
        ideaStore.expressIdeaAdd(projectId, parent.getIdeaId(), "user1", e -> 1d, emoji(0));
        IdeaModel lastMerged = null;
        for (int post = 0; post < 3; post++) {
            lastMerged = createIdea();
            for (int i = 0; i < 15; i++) {
                ideaStore.expressIdeaAdd(projectId, lastMerged.getIdeaId(), "user1", e -> 1d, emoji(post * 15 + i));
            }
            ideaStore.mergeIdeas(projectId, lastMerged.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d);
        }
        IdeaModel merged = ideaStore.getIdea(projectId, parent.getIdeaId()).get();
        assertEquals(IdeaStore.EXPRESSIONS_PER_USER_MAX, merged.getExpressions().size());
        assertEquals(IdeaStore.EXPRESSIONS_PER_USER_MAX, merged.getExpressionsValue(), 0.001);
        assertEquals(merged.getExpressions().keySet(), voteStore.expressSearch(projectId, "user1", ImmutableSet.of(parent.getIdeaId()))
                .get(parent.getIdeaId()).getExpressions());

        // Expressions that were not moved are not subtracted either
        assertEquals(merged.getExpressions(), ideaStore.mergeIdeas(projectId, lastMerged.getIdeaId(), parent.getIdeaId(), true, (c, e) -> 1d)
                .getParentIdea().getExpressions());
    }

    @Test(timeout = 30_000L)
    public void mergeLimitsStoredExpressions() {
        // Unused expressions do not count towards the limit but still take up space, same as those added by a concurrent merge
        ImmutableMap<String, Long> stored = IntStream.range(0, 2 * IdeaStore.EXPRESSIONS_PER_IDEA_MAX).boxed()
                .collect(ImmutableMap.toImmutableMap(IdeaCommentIntegrityTest::emoji, i -> 0L));
        IdeaModel parent = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).expressions(stored).build();
        ideaStore.createIdea(parent);
        IdeaModel idea = createIdea();
        ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), "user1", e -> 1d, emoji(1));
        ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), "user1", e -> 1d, emoji(1000));
        IdeaModel merged = ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d).getParentIdea();
        assertEquals(stored.keySet(), merged.getExpressions().keySet());
        assertEquals(Long.valueOf(1L), merged.getExpressions().get(emoji(1)));
    }

    private static String emoji(int index) {
        return new String(Character.toChars(0x1F300 + index));
    }

    @Test(timeout = 30_000L)
    public void rejectedMergeMovesNothing() {
        IdeaModel funded = createIdea();
        IdeaModel merged = createIdea();
        IdeaModel target = createIdea();
        ideaStore.voteIdea(projectId, merged.getIdeaId(), "user1", VoteValue.Upvote);
        ideaStore.mergeIdeas(projectId, merged.getIdeaId(), target.getIdeaId(), false, (c, e) -> 1d);
        ideaStore.voteIdea(projectId, funded.getIdeaId(), "user2", VoteValue.Upvote);
        ideaStore.expressIdeaAdd(projectId, funded.getIdeaId(), "user2", e -> 1d, "👀");
        ideaStore.fundIdea(projectId, funded.getIdeaId(), "user2", 10L, "vote", "summary");

        // Into a merged post
        assertStatus(Response.Status.BAD_REQUEST, () -> ideaStore.mergeIdeas(projectId, funded.getIdeaId(), merged.getIdeaId(), false, (c, e) -> 1d));
        assertEquals(10L, fundAmount("user2", funded));
        assertEquals(0L, fundAmount("user2", merged));
        assertEquals(VoteValue.None, voteValue("user2", merged));
        assertTrue(voteStore.expressSearch(projectId, "user2", ImmutableSet.of(merged.getIdeaId())).isEmpty());

        // From a merged post
        assertStatus(Response.Status.BAD_REQUEST, () -> ideaStore.mergeIdeas(projectId, merged.getIdeaId(), funded.getIdeaId(), false, (c, e) -> 1d));
        assertEquals(VoteValue.None, voteValue("user1", funded));

        // Undo of a merge that never happened
        ideaStore.voteIdea(projectId, target.getIdeaId(), "user2", VoteValue.Upvote);
        assertStatus(Response.Status.BAD_REQUEST, () -> ideaStore.mergeIdeas(projectId, funded.getIdeaId(), target.getIdeaId(), true, (c, e) -> 1d));
        assertEquals(VoteValue.Upvote, voteValue("user2", target));
    }

    @Test(timeout = 30_000L)
    public void linkAndUnlink() {
        IdeaModel idea = createIdea();
        IdeaModel parent = createIdea();
        IdeaStore.LinkResponse linked = ideaStore.linkIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d);
        assertEquals(ImmutableSet.of(parent.getIdeaId()), linked.getIdea().getLinkedToPostIds());
        assertEquals(ImmutableSet.of(idea.getIdeaId()), linked.getParentIdea().getLinkedFromPostIds());
        linked = ideaStore.linkIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), true, (c, e) -> 1d);
        assertEquals(ImmutableSet.of(), linked.getIdea().getLinkedToPostIds());
        assertEquals(ImmutableSet.of(), linked.getParentIdea().getLinkedFromPostIds());
    }

    @Test(timeout = 30_000L)
    public void unusedExpressionsAreRemoved() {
        IdeaModel idea = createIdea();
        ideaStore.expressIdeaSet(projectId, idea.getIdeaId(), "user1", e -> 1d, Optional.of("👀"));
        ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), "user2", e -> 1d, "🤪");
        assertEquals(ImmutableMap.of("🎈", 1L, "🤪", 1L),
                ideaStore.expressIdeaSet(projectId, idea.getIdeaId(), "user1", e -> 1d, Optional.of("🎈")).getIdea().getExpressions());
        assertEquals(ImmutableMap.of("🎈", 1L),
                ideaStore.expressIdeaRemove(projectId, idea.getIdeaId(), "user2", e -> 1d, "🤪").getIdea().getExpressions());
        assertEquals(ImmutableMap.of(),
                ideaStore.expressIdeaSet(projectId, idea.getIdeaId(), "user1", e -> 1d, Optional.empty()).getIdea().getExpressions());
        assertEquals(ImmutableMap.of(), ideaStore.getIdea(projectId, idea.getIdeaId()).get().getExpressions());
    }

    @Test(timeout = 30_000L)
    public void tagsAreIndexedWithOneStatement() throws Exception {
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId)
                .tagIds(IntStream.range(0, 50).mapToObj(i -> "tag" + i).collect(ImmutableSet.toImmutableSet())).build();
        ideaStore.createIdea(idea).get();
        List<String> tagStatements = sqlStatements.stream().filter(sql -> sql.contains("idea_tags")).collect(Collectors.toList());
        assertEquals(tagStatements.toString(), 1, tagStatements.size());
        assertTrue(tagStatements.get(0), tagStatements.get(0).contains("'tag0'") && tagStatements.get(0).contains("'tag49'"));
        sqlStatements.clear();
        ImmutableList<String> repeatedTagIds = IntStream.range(0, 100).mapToObj(i -> "tag" + i % 2).collect(ImmutableList.toImmutableList());
        IdeaStore.IdeaAndIndexingFuture updated = ideaStore.updateIdea(projectId, idea.getIdeaId(),
                IdeaUpdateAdmin.builder().tagIds(repeatedTagIds).build(), Optional.empty());
        updated.getIndexingFuture().get();
        assertEquals(ImmutableSet.of("tag0", "tag1"), updated.getIdea().getTagIds());
        tagStatements = sqlStatements.stream().filter(sql -> sql.contains("idea_tags")).collect(Collectors.toList());
        assertEquals(tagStatements.toString(), 2, tagStatements.size());
        tagStatements.forEach(sql -> assertEquals(sql, sql.indexOf("'tag0'"), sql.lastIndexOf("'tag0'")));
        sqlStatements.clear();
        ideaStore.updateIdea(projectId, idea.getIdeaId(), IdeaUpdateAdmin.builder().tagIds(ImmutableList.of()).build(), Optional.empty()).getIndexingFuture().get();
        assertEquals(1, sqlStatements.stream().filter(sql -> sql.contains("idea_tags")).count());
        sqlStatements.clear();
        ideaStore.createIdea(idea.toBuilder().ideaId(IdUtil.randomId()).tagIds(ImmutableSet.of()).build()).get();
        assertEquals(0, sqlStatements.stream().filter(sql -> sql.contains("idea_tags")).count());
    }

    @Test(timeout = 30_000L)
    public void deleteNoIdeas() throws Exception {
        ideaStore.deleteIdeas(projectId, ImmutableSet.of()).get();
    }

    @Test(timeout = 30_000L)
    public void commentVoteOnlyChangesExistingComments() {
        IdeaModel idea = createIdea();
        IdeaModel otherIdea = createIdea();
        CommentModel comment = createComment(idea, ImmutableList.of());
        ideaStore.voteIdea(projectId, idea.getIdeaId(), "user1", VoteValue.Upvote);
        commentStore.voteComment(projectId, idea.getIdeaId(), comment.getCommentId(), "user1", VoteValue.Upvote);

        assertStatus(Response.Status.NOT_FOUND, () -> commentStore.voteComment(projectId, idea.getIdeaId(), idea.getIdeaId(), "user1", VoteValue.None));
        assertStatus(Response.Status.NOT_FOUND, () -> commentStore.voteComment(projectId, otherIdea.getIdeaId(), comment.getCommentId(), "user1", VoteValue.None));
        assertStatus(Response.Status.NOT_FOUND, () -> commentStore.updateComment(projectId, idea.getIdeaId(), "missing", Instant.now(), new CommentUpdate("content")));
        assertEquals(VoteValue.Upvote, voteValue("user1", idea));
        assertEquals(Long.valueOf(1L), ideaStore.voteIdea(projectId, idea.getIdeaId(), "user1", VoteValue.Upvote).getIdea().getVoteValue());
        assertEquals(2, commentStore.voteComment(projectId, idea.getIdeaId(), comment.getCommentId(), "user1", VoteValue.Upvote).getCommentModel().getUpvotes());
        assertTrue(commentStore.getComments(projectId, idea.getIdeaId(), ImmutableList.of(idea.getIdeaId(), "missing")).isEmpty());

        // Deleted comments only allow vote to be taken back
        commentStore.markAsDeletedComment(projectId, idea.getIdeaId(), comment.getCommentId());
        assertStatus(Response.Status.BAD_REQUEST, () -> commentStore.voteComment(projectId, idea.getIdeaId(), comment.getCommentId(), "user2", VoteValue.Upvote));
        assertEquals(1, commentStore.voteComment(projectId, idea.getIdeaId(), comment.getCommentId(), "user1", VoteValue.None).getCommentModel().getUpvotes());
    }

    @Test(timeout = 30_000L)
    public void deleteCommentsIncludingIncompleteRows() {
        IdeaModel idea = createIdea();
        CommentModel comment = createComment(idea, ImmutableList.of());
        TableSchema<CommentModel> commentSchema = singleTable.parseTableSchema(CommentModel.class);
        PrimaryKey incompleteKey = commentSchema.primaryKey(Map.of(
                "projectId", projectId,
                "ideaId", idea.getIdeaId(),
                "commentId", "incomplete"));
        commentSchema.table().updateItem(new UpdateItemSpec()
                .withPrimaryKey(incompleteKey)
                .withUpdateExpression("SET upvotes = :one")
                .withValueMap(Map.of(":one", 1)));

        commentStore.deleteCommentsForIdea(projectId, idea.getIdeaId());

        assertEquals(null, commentSchema.table().getItem(incompleteKey));
        assertEquals(Optional.empty(), commentStore.getComment(projectId, idea.getIdeaId(), comment.getCommentId()));
    }

    @Test(timeout = 30_000L)
    public void getMoreCommentsThanFitInOneBatch() {
        IdeaModel idea = createIdea();
        ImmutableList<String> commentIds = IntStream.range(0, 120)
                .mapToObj(i -> createComment(idea, ImmutableList.of()).getCommentId())
                .collect(ImmutableList.toImmutableList());
        assertEquals(ImmutableSet.copyOf(commentIds), commentStore.getComments(projectId, idea.getIdeaId(),
                ImmutableList.<String>builder().addAll(commentIds).add(commentIds.get(0)).build()).keySet());
    }

    private IdeaModel createIdea() {
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).build();
        ideaStore.createIdea(idea);
        return idea;
    }

    private CommentModel createComment(IdeaModel idea, ImmutableList<String> parentCommentIds) {
        return commentStore.createCommentAndUpvote(MockModelUtil.getRandomComment().toBuilder()
                .projectId(projectId)
                .ideaId(idea.getIdeaId())
                .commentId(IdUtil.randomId())
                .parentCommentIds(parentCommentIds)
                .level(parentCommentIds.size())
                .upvotes(0)
                .downvotes(0)
                .build()).getCommentModel();
    }

    private long fundAmount(String userId, IdeaModel idea) {
        return Optional.ofNullable(voteStore.fundSearch(projectId, userId, ImmutableSet.of(idea.getIdeaId())).get(idea.getIdeaId()))
                .map(VoteStore.FundModel::getFundAmount)
                .orElse(0L);
    }

    private VoteValue voteValue(String userId, IdeaModel idea) {
        return Optional.ofNullable(voteStore.voteSearch(projectId, userId, ImmutableSet.of(idea.getIdeaId())).get(idea.getIdeaId()))
                .map(vote -> VoteValue.fromValue(vote.getVote()))
                .orElse(VoteValue.None);
    }

    private static void assertStatus(Response.Status status, Runnable call) {
        try {
            call.run();
        } catch (ApiException ex) {
            assertEquals(status, ex.getStatus());
            return;
        }
        fail("Expected " + status);
    }
}
