// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.smotana.clearflask.store.mysql.model.tables.JooqComment;
import com.smotana.clearflask.store.mysql.model.tables.JooqIdea;
import com.amazonaws.services.dynamodbv2.document.PrimaryKey;
import com.amazonaws.services.dynamodbv2.document.spec.UpdateItemSpec;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Lists;
import com.google.inject.Inject;
import com.google.inject.Provides;
import com.google.inject.Singleton;
import com.google.inject.name.Names;
import com.google.inject.util.Modules;
import com.google.inject.AbstractModule;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.api.model.Category;
import com.smotana.clearflask.api.model.CommentUpdate;
import com.smotana.clearflask.api.model.IdeaSearchAdmin;
import com.smotana.clearflask.api.model.IdeaUpdate;
import com.smotana.clearflask.api.model.IdeaUpdateAdmin;
import com.smotana.clearflask.api.model.IdeaVisibility;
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
import com.smotana.clearflask.store.mysql.model.tables.JooqIdeaTags;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.DefaultServerSecret;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.util.ServerSecretTest;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.action.update.UpdateRequest;
import org.elasticsearch.client.IndicesClient;
import org.jooq.Record1;
import org.jooq.Record2;
import org.jooq.Result;
import org.elasticsearch.client.RestHighLevelClient;
import org.elasticsearch.client.indices.GetIndexRequest;
import org.elasticsearch.index.query.BoolQueryBuilder;
import org.elasticsearch.index.query.MultiMatchQueryBuilder;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.Record1;
import org.jooq.Result;
import org.jooq.conf.Settings;
import org.jooq.conf.StatementType;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import javax.ws.rs.core.Response;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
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
    private ElasticUtil elasticUtil;
    @Inject
    private Sanitizer sanitizer;
    @Inject
    private ContentStore contentStore;
    @Inject
    private UserStore userStore;
    @Inject
    private SingleTable singleTable;
    @Inject
    private RestHighLevelClient elastic;

    private final String projectId = IdUtil.randomId();
    private final List<String> sqlStatements = new CopyOnWriteArrayList<>();
    private final AtomicInteger deadlocksLeft = new AtomicInteger();
    private volatile ImmutableList<String> storedTagIds = ImmutableList.of();
    private final List<String> writtenPostIds = new CopyOnWriteArrayList<>();
    private final Map<String, String> writtenCommentIds = new ConcurrentHashMap<>();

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
            if (ctx.sql().startsWith("insert into `idea_tags`") && deadlocksLeft.getAndUpdate(left -> Math.max(0, left - 1)) > 0) {
                throw new SQLException("Deadlock found when trying to get lock", "40001", 1213);
            }
            if (ctx.sql().startsWith("select `idea_tags`")) {
                DSLContext create = DSL.using(SQLDialect.MYSQL);
                Result<Record1<String>> result = create.newResult(JooqIdeaTags.IDEA_TAGS.TAGID);
                storedTagIds.forEach(tagId -> result.add(create.newRecord(JooqIdeaTags.IDEA_TAGS.TAGID).values(tagId)));
                return new MockResult[]{new MockResult(result.size(), result)};
            }
            if (ctx.sql().startsWith("select `idea`.`postId` from") && !writtenPostIds.isEmpty()) {
                Result<Record1<String>> result = DSL.using(SQLDialect.MYSQL).newResult(JooqIdea.IDEA.POSTID);
                writtenPostIds.forEach(id -> result.add(DSL.using(SQLDialect.MYSQL).newRecord(JooqIdea.IDEA.POSTID).values(id)));
                return new MockResult[]{new MockResult(result.size(), result)};
            }
            if (ctx.sql().startsWith("select `comment`.`postId`, `comment`.`commentId` from") && !writtenCommentIds.isEmpty()) {
                Result<Record2<String, String>> result = DSL.using(SQLDialect.MYSQL).newResult(JooqComment.COMMENT.POSTID, JooqComment.COMMENT.COMMENTID);
                writtenCommentIds.forEach((commentId, ideaId) -> result.add(DSL.using(SQLDialect.MYSQL)
                        .newRecord(JooqComment.COMMENT.POSTID, JooqComment.COMMENT.COMMENTID).values(ideaId, commentId)));
                return new MockResult[]{new MockResult(result.size(), result)};
            }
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

            @Provides
            @Singleton
            VoteStore voteStore(DynamoVoteStore voteStore) {
                return spy(voteStore);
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
    public void supportIsNotLeftOnMergedPost() {
        IdeaModel idea = createIdea();
        IdeaModel parent = createIdea();
        for (String user : ImmutableList.of("user1", "user2")) {
            ideaStore.voteIdea(projectId, idea.getIdeaId(), user, VoteValue.Upvote);
            ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), user, e -> 1d, "👀");
            ideaStore.fundIdea(projectId, idea.getIdeaId(), user, 10L, "vote", "summary");
        }
        ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d);

        // Requests that were allowed before the merge
        assertStatus(Response.Status.CONFLICT, () -> ideaStore.voteIdea(projectId, idea.getIdeaId(), "user1", VoteValue.Downvote));
        assertStatus(Response.Status.CONFLICT, () -> ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), "user1", e -> 1d, "🤪"));
        assertStatus(Response.Status.CONFLICT, () -> ideaStore.expressIdeaSet(projectId, idea.getIdeaId(), "user1", e -> 1d, Optional.of("🤪")));
        verify(userStore, never()).updateUserBalance(any(), any(), anyLong(), any());
        assertStatus(Response.Status.CONFLICT, () -> ideaStore.fundIdea(projectId, idea.getIdeaId(), "user1", 5L, "vote", "summary"));
        verify(userStore).updateUserBalance(projectId, "user1", 5L, Optional.empty());
        assertEquals(VoteValue.Upvote, voteValue("user1", idea));
        assertEquals(ImmutableSet.of("👀"), voteStore.expressSearch(projectId, "user1", ImmutableSet.of(idea.getIdeaId())).get(idea.getIdeaId()).getExpressions());
        assertEquals(0L, fundAmount("user1", idea));
        assertEquals(10L, fundAmount("user1", parent));

        // Such as when the user is deleted
        ideaStore.voteIdea(projectId, idea.getIdeaId(), "user2", VoteValue.None);
        ideaStore.expressIdeaSet(projectId, idea.getIdeaId(), "user2", e -> 1d, Optional.empty());
        assertEquals(VoteValue.None, voteValue("user2", idea));
    }

    @Test(timeout = 30_000L)
    public void mergeWaitsForSupportNotYetListed() throws Exception {
        IdeaModel idea = createIdea();
        IdeaModel parent = createIdea();
        // Counters are updated, but the records only show up later
        ideaStore.voteIdea(projectId, idea.getIdeaId(), "user1", VoteValue.Upvote);
        ideaStore.fundIdea(projectId, idea.getIdeaId(), "user1", 10L, "vote", "summary");
        ideaStore.fundIdea(projectId, idea.getIdeaId(), "user2", 5L, "vote", "summary");
        voteStore.vote(projectId, "user1", idea.getIdeaId(), VoteValue.None);
        voteStore.fund(projectId, "user1", idea.getIdeaId(), -10L, "vote", "summary");
        CompletableFuture<Void> late = CompletableFuture.runAsync(() -> {
            voteStore.vote(projectId, "user1", idea.getIdeaId(), VoteValue.Upvote);
            voteStore.fund(projectId, "user1", idea.getIdeaId(), 10L, "vote", "summary");
        }, CompletableFuture.delayedExecutor(50L, TimeUnit.MILLISECONDS));
        IdeaModel merged = ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d).getParentIdea();
        late.get();
        assertEquals(Long.valueOf(1L), merged.getVotersCount());
        assertEquals(Long.valueOf(15L), merged.getFunded());
        assertEquals(Long.valueOf(2L), merged.getFundersCount());
        assertEquals(10L, fundAmount("user1", parent));
        assertEquals(0L, fundAmount("user1", idea));
    }

    @Test(timeout = 30_000L)
    public void authorStopsAppearingAsModerator() throws Exception {
        IdeaModel idea = createIdea();
        CommentModel comment = createComment(idea, ImmutableList.of());
        for (boolean isMod : new boolean[]{true, false}) {
            sqlStatements.clear();
            assertEquals(isMod, ideaStore.updateIdeaByAuthor(projectId, idea.getIdeaId(), IdeaUpdate.builder().title("title").build(), Optional.of(isMod))
                    .getIdea().getAuthorIsMod());
            assertEquals(isMod, commentStore.updateComment(projectId, idea.getIdeaId(), comment.getCommentId(), Instant.now(), new CommentUpdate("content"), Optional.of(isMod))
                    .getCommentModel().getAuthorIsMod());
            for (String table : ImmutableList.of("idea", "comment")) {
                awaitSql(sql -> sql.startsWith("update `" + table + "`") && sql.contains("`authorIsMod` = " + isMod));
            }
        }
        assertEquals(false, ideaStore.updateIdea(projectId, idea.getIdeaId(), IdeaUpdate.builder().title("title").build()).getIdea().getAuthorIsMod());
        assertEquals(false, commentStore.updateComment(projectId, idea.getIdeaId(), comment.getCommentId(), Instant.now(), new CommentUpdate("content"))
                .getCommentModel().getAuthorIsMod());
    }

    @Test(timeout = 30_000L)
    public void deletedCommentKeepsNothingOfItsAuthor() {
        IdeaModel idea = createIdea();
        CommentModel comment = createComment(idea, ImmutableList.of());
        CommentModel deleted = commentStore.markAsDeletedComment(projectId, idea.getIdeaId(), comment.getCommentId()).getCommentModel();
        assertEquals(comment.toBuilder()
                .authorUserId(null).authorName(null).authorIsMod(null).authorPic(null).authorPicUrl(null).content(null)
                .edited(deleted.getEdited()).build(), deleted);

        // Deleted in the past, when only some of it was removed
        com.smotana.clearflask.api.model.Comment previouslyDeleted = deleted.toBuilder()
                .authorIsMod(true).authorPic("identicon").authorPicUrl("url").build().toComment(mock(Sanitizer.class), Optional.empty());
        assertNull(previouslyDeleted.getAuthorIsMod());
        assertNull(previouslyDeleted.getAuthorPic());
        assertNull(previouslyDeleted.getAuthorPicUrl());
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
    public void mergeShowsMovedSupportToUsers() throws Exception {
        IdeaModel idea = createIdea();
        IdeaModel parent = createIdea();
        for (String user : ImmutableList.of("user1", parent.getAuthorUserId())) {
            ideaStore.voteIdea(projectId, idea.getIdeaId(), user, VoteValue.Upvote);
            ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), user, e -> 1d, "👀");
            ideaStore.fundIdea(projectId, idea.getIdeaId(), user, 10L, "vote", "summary");
        }
        ideaStore.fundIdea(projectId, parent.getIdeaId(), "user2", 5L, "vote", "summary");
        when(userStore.userVoteUpdateBloom(projectId, "user1", parent.getIdeaId())).thenThrow(new RuntimeException("expected"));
        sqlStatements.clear();

        ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d);

        verify(userStore).userVoteUpdateBloom(projectId, "user1", parent.getIdeaId());
        verify(userStore).userExpressUpdateBloom(projectId, "user1", parent.getIdeaId());
        verify(userStore).userFundUpdateBloom(projectId, "user1", parent.getIdeaId());
        // Author always sees own support
        verify(userStore, never()).userFundUpdateBloom(projectId, parent.getAuthorUserId(), parent.getIdeaId());
        for (String funder : ImmutableList.of("user1", "user2", parent.getAuthorUserId())) {
            awaitSql(sql -> sql.startsWith("insert") && sql.contains("idea_funders")
                    && sql.contains("'" + parent.getIdeaId() + "'") && sql.contains("'" + funder + "'"));
        }
        awaitSql(sql -> sql.startsWith("delete") && sql.contains("idea_funders") && sql.contains("'" + idea.getIdeaId() + "'"));
    }

    private void awaitSql(Predicate<String> condition) throws InterruptedException {
        // Search index of the parent is updated in the background
        for (int i = 0; i < 100 && sqlStatements.stream().noneMatch(condition); i++) {
            Thread.sleep(50);
        }
        assertTrue(sqlStatements.toString(), sqlStatements.stream().anyMatch(condition));
    }

    @Test(timeout = 30_000L)
    public void mergedPostIsNotDeletedByAuthor() throws Exception {
        IdeaModel idea = createIdea();
        IdeaModel parent = createIdea();
        ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d);
        assertStatus(Response.Status.CONFLICT, () -> ideaStore.deleteIdea(projectId, idea.getIdeaId(), false));
        assertTrue(ideaStore.getIdea(projectId, idea.getIdeaId()).isPresent());
        assertTrue(sqlStatements.toString(), sqlStatements.stream().noneMatch(sql -> sql.startsWith("delete from `idea` ")));

        ideaStore.deleteIdea(projectId, idea.getIdeaId(), true).get();
        assertTrue(sqlStatements.toString(), sqlStatements.stream().anyMatch(sql -> sql.startsWith("delete from `idea` ")));
        assertEquals(Optional.empty(), ideaStore.getIdea(projectId, idea.getIdeaId()));
        ideaStore.deleteIdea(projectId, idea.getIdeaId(), false);
    }

    @Test(timeout = 30_000L)
    public void deletedPostGivesBackMergedPostsAndFunds() {
        for (boolean bulk : ImmutableList.of(false, true)) {
            String funder = "funder-" + bulk;
            createUser(funder);
            IdeaModel idea = createIdea();
            IdeaModel deletedIdea = createIdea();
            IdeaModel parent = createIdea();
            ideaStore.voteIdea(projectId, idea.getIdeaId(), funder, VoteValue.Upvote);
            ideaStore.fundIdea(projectId, idea.getIdeaId(), funder, 10L, "vote", "summary");
            ideaStore.fundIdea(projectId, parent.getIdeaId(), funder, 5L, "vote", "summary");
            ideaStore.fundIdea(projectId, parent.getIdeaId(), "missing-user", 5L, "vote", "summary");
            ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d);
            ideaStore.mergeIdeas(projectId, deletedIdea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d);
            ideaStore.deleteIdea(projectId, deletedIdea.getIdeaId(), true);

            // Again for a retry
            for (int i = 0; i < 2; i++) {
                if (bulk) {
                    ideaStore.deleteIdeas(projectId, ImmutableSet.of(parent.getIdeaId()));
                } else {
                    ideaStore.deleteIdea(projectId, parent.getIdeaId(), false);
                }
            }

            assertEquals(Optional.empty(), ideaStore.getIdea(projectId, parent.getIdeaId()));
            assertEquals(Optional.empty(), ideaStore.getIdea(projectId, deletedIdea.getIdeaId()));
            IdeaModel released = ideaStore.getIdea(projectId, idea.getIdeaId()).get();
            assertEquals(null, released.getMergedToPostId());
            assertEquals(null, released.getMergedToPostTime());
            assertEquals(null, released.getFunded());
            assertEquals(Long.valueOf(1L), released.getVoteValue());
            assertEquals(idea.getVisibility(), released.getVisibility());
            assertEquals(0L, fundAmount(funder, parent));
            assertEquals(15L, balance(funder));
            verify(userStore, times(1)).indexUserBalance(projectId, funder);
            assertEquals(0L, voteStore.transactionList(projectId, funder, Optional.empty()).getItems().stream()
                    .mapToLong(VoteStore.TransactionModel::getAmount).sum());
            assertEquals(null, userSchema().fromItem(userSchema().table().getItem(userKey("missing-user"))));
            assertEquals(5L, fundAmount("missing-user", parent));
        }
    }

    @Test(timeout = 30_000L)
    public void parentDeletedDuringMergeGivesBackFunds() {
        createUser("user1");
        createUser("user2");
        IdeaModel idea = createIdea();
        IdeaModel parent = createIdea();
        ideaStore.fundIdea(projectId, idea.getIdeaId(), "user1", 10L, "vote", "summary");
        ideaStore.fundIdea(projectId, idea.getIdeaId(), "user2", 5L, "vote", "summary");
        AtomicBoolean isDeleted = new AtomicBoolean();
        when(userStore.userFundUpdateBloom(any(), any(), any())).thenAnswer(i -> {
            if (!isDeleted.getAndSet(true)) {
                ideaStore.deleteIdea(projectId, parent.getIdeaId(), true);
            }
            return null;
        });

        assertStatus(Response.Status.CONFLICT, () -> ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d));

        assertTrue(isDeleted.get());
        assertEquals(Optional.empty(), ideaStore.getIdea(projectId, parent.getIdeaId()));
        assertEquals(null, ideaStore.getIdea(projectId, idea.getIdeaId()).get().getMergedToPostId());
        for (IdeaModel post : ImmutableList.of(idea, parent)) {
            assertEquals(0L, fundAmount("user1", post));
            assertEquals(0L, fundAmount("user2", post));
        }
        assertEquals(10L, balance("user1"));
        assertEquals(5L, balance("user2"));
    }

    @Test(timeout = 30_000L)
    public void refundWaitsForFundsNotYetListed() throws Exception {
        createUser("user1");
        IdeaModel idea = createIdea();
        // Counter is updated, but the fund only shows up later
        ideaStore.fundIdea(projectId, idea.getIdeaId(), "user1", 10L, "vote", "summary");
        voteStore.fund(projectId, "user1", idea.getIdeaId(), -10L, "vote", "summary");
        CompletableFuture<Void> late = CompletableFuture.runAsync(
                () -> voteStore.fund(projectId, "user1", idea.getIdeaId(), 10L, "vote", "summary"),
                CompletableFuture.delayedExecutor(100L, TimeUnit.MILLISECONDS));
        ideaStore.deleteIdea(projectId, idea.getIdeaId(), true);
        late.get();
        assertEquals(0L, fundAmount("user1", idea));
        assertEquals(10L, balance("user1"));
    }

    @Test(timeout = 30_000L)
    public void refundIsAllOrNothing() {
        voteStore.fund(projectId, "user1", "post", 10L, "vote", "summary");
        assertEquals(Optional.empty(), voteStore.fundRefund(projectId, "user1", "post", "VOTE", "refund"));
        assertEquals(10L, voteStore.fundSearch(projectId, "user1", ImmutableSet.of("post")).get("post").getFundAmount());
        assertEquals(1, voteStore.transactionList(projectId, "user1", Optional.empty()).getItems().size());

        createUser("user1");
        assertEquals(Optional.of(10L), voteStore.fundRefund(projectId, "user1", "post", "VOTE", "refund"));
        assertEquals(Optional.of(0L), voteStore.fundRefund(projectId, "user1", "post", "VOTE", "refund"));
        assertEquals(10L, balance("user1"));
        assertEquals(2, voteStore.transactionList(projectId, "user1", Optional.empty()).getItems().size());
    }

    @Test(timeout = 30_000L)
    public void unmarkImportedPost() {
        ideaStore.markImportedIdeasDeleted(projectId, ImmutableSet.of("github-1-2-3", "github-4-5-6"));
        ideaStore.unmarkImportedIdeaDeleted(projectId, "github-1-2-3");
        ideaStore.unmarkImportedIdeaDeleted(projectId, "other");
        assertEquals(false, ideaStore.isImportedIdeaDeleted(projectId, "github-1-2-3"));
        assertTrue(ideaStore.isImportedIdeaDeleted(projectId, "github-4-5-6"));
    }

    @Test(timeout = 30_000L)
    public void postsMergedIntoPrivatePostStayPrivate() {
        IdeaModel idea = createIdea();
        IdeaModel parent = createIdea();
        ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d);
        ideaStore.updateIdea(projectId, parent.getIdeaId(), IdeaUpdateAdmin.builder().visibility(IdeaVisibility.PRIVATE).build(), Optional.empty());
        ideaStore.deleteIdea(projectId, parent.getIdeaId(), true);
        IdeaModel released = ideaStore.getIdea(projectId, idea.getIdeaId()).get();
        assertEquals(null, released.getMergedToPostId());
        assertEquals(IdeaVisibility.PRIVATE, released.getVisibility());
    }

    @Test(timeout = 30_000L)
    public void unmergeFromPrivatePostKeepsCommentsPrivate() throws Exception {
        for (boolean isPrivate : new boolean[]{true, false}) {
            IdeaModel idea = createIdea();
            IdeaModel parent = createIdea();
            ideaStore.updateIdea(projectId, parent.getIdeaId(), IdeaUpdateAdmin.builder()
                    .visibility(isPrivate ? IdeaVisibility.PRIVATE : IdeaVisibility.PUBLIC).build(), Optional.empty());
            ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d);
            assertEquals(idea.getVisibility(), ideaStore.getIdea(projectId, idea.getIdeaId()).get().getVisibility());
            sqlStatements.clear();
            IdeaModel unmerged = ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), true, (c, e) -> 1d).getIdea();
            assertNull(unmerged.getMergedToPostId());
            assertEquals(isPrivate ? IdeaVisibility.PRIVATE : idea.getVisibility(), unmerged.getVisibility());
            if (isPrivate) {
                awaitSql(sql -> sql.startsWith("update `idea`") && sql.contains("`visibility` = 'PRIVATE'") && sql.contains("'" + idea.getIdeaId() + "'"));
            }
        }
    }

    @Test(timeout = 30_000L)
    public void mergeListsAgainOnlyWhatIsMissing() {
        IdeaModel idea = createIdea();
        IdeaModel parent = createIdea();
        for (String user : ImmutableList.of("user1", "user2")) {
            ideaStore.voteIdea(projectId, idea.getIdeaId(), user, VoteValue.Upvote);
            ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), user, e -> 1d, "👀");
        }
        ideaStore.fundIdea(projectId, idea.getIdeaId(), "user1", 10L, "vote", "summary");
        // Record of an expression and of a fund never shows up
        ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), "user3", e -> 1d, "👀");
        voteStore.express(projectId, "user3", idea.getIdeaId(), Optional.empty());
        voteStore.fund(projectId, "user1", idea.getIdeaId(), -10L, "vote", "summary");
        clearInvocations(voteStore);
        IdeaModel merged = ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d).getParentIdea();
        assertEquals(Long.valueOf(2L), merged.getVotersCount());
        assertEquals(ImmutableMap.of("👀", 2L), merged.getExpressions());
        verify(voteStore, times(1)).voteListByTarget(any(), any(), any());
        verify(voteStore, times(4)).expressListByTarget(any(), any(), any());
        verify(voteStore, times(4)).fundListByTarget(any(), any(), any());
        verify(voteStore, times(1)).expressMerge(any(), eq("user1"), any(), any(), any(), anyInt());
        verify(voteStore, times(1)).expressMerge(any(), eq("user2"), any(), any(), any(), anyInt());
    }

    @Test(timeout = 30_000L)
    public void unmergeFromMissingPost() {
        IdeaModel idea = createIdea();
        IdeaModel parent = createIdea();
        ideaStore.voteIdea(projectId, idea.getIdeaId(), "user1", VoteValue.Upvote);
        ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d);
        singleTable.parseTableSchema(IdeaModel.class).table().deleteItem(ideaKey(parent.getIdeaId()));

        assertStatus(Response.Status.BAD_REQUEST, () -> ideaStore.mergeIdeas(projectId, idea.getIdeaId(), "other", true, (c, e) -> 1d));
        IdeaModel released = ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), true, (c, e) -> 1d).getIdea();
        assertEquals(null, released.getMergedToPostId());
        assertEquals(IdeaVisibility.PRIVATE, released.getVisibility());
        assertEquals(Long.valueOf(1L), released.getVoteValue());

        // Only counters are left of the parent
        IdeaModel otherParent = createIdea();
        ideaStore.mergeIdeas(projectId, idea.getIdeaId(), otherParent.getIdeaId(), false, (c, e) -> 1d);
        TableSchema<IdeaModel> ideaSchema = singleTable.parseTableSchema(IdeaModel.class);
        ideaSchema.table().deleteItem(ideaKey(otherParent.getIdeaId()));
        ideaSchema.table().updateItem(new UpdateItemSpec()
                .withPrimaryKey(ideaKey(otherParent.getIdeaId()))
                .withUpdateExpression("SET voteValue = :one")
                .withValueMap(Map.of(":one", 1)));
        assertEquals(null, ideaStore.mergeIdeas(projectId, idea.getIdeaId(), otherParent.getIdeaId(), true, (c, e) -> 1d).getIdea().getMergedToPostId());
    }

    @Test(timeout = 30_000L)
    public void writesDoNotRecreateDeletedPost() {
        createUser("user1");
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).build();
        String ideaId = idea.getIdeaId();

        assertStatus(Response.Status.NOT_FOUND, () -> ideaStore.voteIdea(projectId, ideaId, "user1", VoteValue.Upvote));
        assertEquals(VoteValue.None, voteValue("user1", idea));
        assertStatus(Response.Status.NOT_FOUND, () -> ideaStore.expressIdeaSet(projectId, ideaId, "user1", e -> 1d, Optional.of("👀")));
        assertStatus(Response.Status.NOT_FOUND, () -> ideaStore.expressIdeaAdd(projectId, ideaId, "user1", e -> 1d, "👀"));
        assertTrue(voteStore.expressSearch(projectId, "user1", ImmutableSet.of(ideaId)).isEmpty());
        voteStore.expressMultiAdd(projectId, "user1", ideaId, ImmutableSet.of("👀"));
        assertStatus(Response.Status.NOT_FOUND, () -> ideaStore.expressIdeaRemove(projectId, ideaId, "user1", e -> 1d, "👀"));

        // Credits already taken from the user are returned
        assertStatus(Response.Status.NOT_FOUND, () -> ideaStore.fundIdea(projectId, ideaId, "user1", 10L, "vote", "summary"));
        assertEquals(0L, fundAmount("user1", idea));
        assertEquals(10L, balance("user1"));
        voteStore.fund(projectId, "user1", ideaId, 9L, "vote", "summary");
        assertStatus(Response.Status.NOT_FOUND, () -> ideaStore.fundIdea(projectId, ideaId, "user1", -4L, "vote", "summary"));
        assertEquals(0L, fundAmount("user1", idea));
        verify(userStore).updateUserBalance(projectId, "user1", 4L, Optional.empty());
        assertEquals(15L, balance("user1"));

        assertStatus(Response.Status.NOT_FOUND, () -> createComment(idea, ImmutableList.of()));
        commentStore.exportAllForProject(projectId, comment -> fail("Not removed: " + comment));

        assertEquals(null, singleTable.parseTableSchema(IdeaModel.class).table().getItem(ideaKey(ideaId)));
    }

    @Test(timeout = 30_000L)
    public void incompletePostCountsAsDeleted() {
        IdeaModel idea = createIdea();
        singleTable.parseTableSchema(IdeaModel.class).table().updateItem(new UpdateItemSpec()
                .withPrimaryKey(ideaKey("incomplete"))
                .withUpdateExpression("SET commentCount = :one")
                .withValueMap(Map.of(":one", 1)));
        assertEquals(Optional.empty(), ideaStore.getIdea(projectId, "incomplete"));
        assertEquals(ImmutableSet.of(idea.getIdeaId()), ideaStore.getIdeas(projectId, ImmutableSet.of("incomplete", idea.getIdeaId())).keySet());
        assertStatus(Response.Status.NOT_FOUND, () -> ideaStore.voteIdea(projectId, "incomplete", "user1", VoteValue.Upvote));
        ideaStore.deleteIdea(projectId, "incomplete", true);
        assertEquals(null, singleTable.parseTableSchema(IdeaModel.class).table().getItem(ideaKey("incomplete")));
    }

    @Test(timeout = 30_000L)
    public void replyDoesNotRecreateDeletedComment() {
        IdeaModel idea = createIdea();
        CommentModel parent = createComment(idea, ImmutableList.of());
        createComment(idea, ImmutableList.of(parent.getCommentId()));
        assertEquals(parent.getChildCommentCount() + 1, commentStore.getComment(projectId, idea.getIdeaId(), parent.getCommentId()).get().getChildCommentCount());
        commentStore.deleteComment(projectId, idea.getIdeaId(), parent.getCommentId());
        createComment(idea, ImmutableList.of(parent.getCommentId()));
        assertEquals(Optional.empty(), commentStore.getComment(projectId, idea.getIdeaId(), parent.getCommentId()));
    }

    private PrimaryKey ideaKey(String ideaId) {
        return singleTable.parseTableSchema(IdeaModel.class).primaryKey(Map.of("projectId", projectId, "ideaId", ideaId));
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
        assertEquals(tagStatements.toString(), 2, tagStatements.size());
        tagStatements.forEach(sql -> assertTrue(sql, sql.contains("'tag0'") && sql.contains("'tag49'")));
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
        assertEquals(0, sqlStatements.stream().filter(sql -> sql.startsWith("insert") && sql.contains("idea_tags")).count());
    }

    @Test(timeout = 30_000L)
    public void reindexRemovesStaleTags() throws Exception {
        IdeaModel idea = createIdea().toBuilder().tagIds(ImmutableSet.of("current")).build();
        sqlStatements.clear();
        ideaStore.createIdea(idea.toBuilder().ideaId(IdUtil.randomId()).build()).get();
        assertTrue(sqlStatements.toString(), sqlStatements.stream().anyMatch(sql -> sql.startsWith("delete")
                && sql.contains("idea_tags") && sql.contains("not in ('current')")));
    }

    @Test(timeout = 30_000L)
    public void trendScoreIsMaintainedInIndex() throws Exception {
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).trendScore(1d).build();
        ideaStore.createIdea(idea).get();
        String insert = sqlStatements.stream().filter(sql -> sql.startsWith("insert into `idea` ")).findFirst().get();
        int updateIndex = insert.indexOf("on duplicate key update");
        assertTrue(insert, insert.substring(0, updateIndex).contains("trendScore"));
        assertTrue(insert, insert.substring(updateIndex).contains("title"));
        assertFalse(insert, insert.substring(updateIndex).contains("trendScore"));

        sqlStatements.clear();
        ideaStore.voteIdea(projectId, idea.getIdeaId(), "user1", VoteValue.Upvote).getIndexingFuture().get();
        ideaStore.expressIdeaSet(projectId, idea.getIdeaId(), "user1", e -> 1d, Optional.of("a")).getIndexingFuture().get();
        ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), "user1", e -> 1d, "b").getIndexingFuture().get();
        ideaStore.expressIdeaRemove(projectId, idea.getIdeaId(), "user1", e -> 1d, "b").getIndexingFuture().get();
        ideaStore.fundIdea(projectId, idea.getIdeaId(), "user1", 1L, "vote", "summary").getIndexingFuture().get();
        List<String> updates = sqlStatements.stream().filter(sql -> sql.contains("trendScore")).collect(Collectors.toList());
        assertEquals(updates.toString(), 5, updates.size());
        updates.forEach(sql -> assertTrue(sql, sql.matches("(?s).*greatest\\(\\s*coalesce\\(\\s*`idea`\\.`trendScore`.*")));
        // The database user may not be allowed to create or replace functions
        updates.forEach(sql -> assertFalse(sql, sql.contains("exp_decay")));
    }

    @Test(timeout = 30_000L)
    public void undoMergeKeepsSupportGivenDirectly() {
        IdeaModel parent = createIdea();
        IdeaModel first = createIdea();
        IdeaModel second = createIdea();
        ideaStore.voteIdea(projectId, parent.getIdeaId(), "direct", VoteValue.Upvote);
        ideaStore.expressIdeaAdd(projectId, parent.getIdeaId(), "direct", e -> 1d, "a");
        for (IdeaModel idea : ImmutableList.of(first, second)) {
            ideaStore.voteIdea(projectId, idea.getIdeaId(), "direct", VoteValue.Downvote);
            ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), "direct", e -> 1d, "a");
            ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), "direct", e -> 1d, "b");
            ideaStore.voteIdea(projectId, idea.getIdeaId(), "both", VoteValue.Upvote);
            ideaStore.expressIdeaAdd(projectId, idea.getIdeaId(), "both", e -> 1d, "a");
        }
        ideaStore.voteIdea(projectId, first.getIdeaId(), "later", VoteValue.Upvote);
        ideaStore.expressIdeaAdd(projectId, first.getIdeaId(), "later", e -> 1d, "a");

        merge(first, parent, false);
        IdeaModel merged = merge(second, parent, false);
        assertEquals(Long.valueOf(3L), merged.getVoteValue());
        assertEquals(Long.valueOf(3L), merged.getVotersCount());
        assertEquals(ImmutableMap.of("a", 3L, "b", 1L), merged.getExpressions());
        assertEquals(VoteValue.Upvote, voteValue("direct", parent));

        // Confirmed on the parent after the merge
        ideaStore.voteIdea(projectId, parent.getIdeaId(), "later", VoteValue.Downvote);
        ideaStore.expressIdeaAdd(projectId, parent.getIdeaId(), "later", e -> 1d, "a");

        // Still accounted for by the second post
        merged = merge(first, parent, true);
        assertEquals(VoteValue.Upvote, voteValue("both", parent));
        assertEquals(Long.valueOf(1L), merged.getVoteValue());
        assertEquals(ImmutableMap.of("a", 3L, "b", 1L), merged.getExpressions());

        merged = merge(second, parent, true);
        assertEquals(VoteValue.Upvote, voteValue("direct", parent));
        assertEquals(VoteValue.Downvote, voteValue("later", parent));
        assertEquals(VoteValue.None, voteValue("both", parent));
        assertEquals(Long.valueOf(0L), merged.getVoteValue());
        assertEquals(Long.valueOf(2L), merged.getVotersCount());
        assertEquals(Long.valueOf(2L), merged.getExpressions().get("a"));
        assertEquals(2d, merged.getExpressionsValue(), 0.001);
        assertEquals(ImmutableSet.of("a"), voteStore.expressSearch(projectId, "direct", ImmutableSet.of(parent.getIdeaId()))
                .get(parent.getIdeaId()).getExpressions());
    }

    @Test(timeout = 30_000L)
    public void mergeKeepsFundCountersCorrect() {
        IdeaModel idea = createIdea();
        IdeaModel parent = createIdea();
        long parentFunders = Optional.ofNullable(parent.getFundersCount()).orElse(0L);
        for (String user : ImmutableList.of("user1", "user2")) {
            ideaStore.fundIdea(projectId, idea.getIdeaId(), user, 10L, "vote", "summary");
        }
        ideaStore.fundIdea(projectId, parent.getIdeaId(), "user1", 5L, "vote", "summary");

        IdeaStore.MergeResponse merged = ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d);
        assertEquals(Long.valueOf(parentFunders + 2), merged.getParentIdea().getFundersCount());
        assertEquals(Long.valueOf(0L), merged.getIdea().getFunded());
        assertEquals(Long.valueOf(0L), merged.getIdea().getFundersCount());

        // Merged before counters were lowered
        singleTable.parseTableSchema(IdeaModel.class).table().updateItem(new UpdateItemSpec()
                .withPrimaryKey(ideaKey(idea.getIdeaId()))
                .withUpdateExpression("SET funded = :funded, fundersCount = :fundersCount")
                .withValueMap(Map.of(":funded", 20, ":fundersCount", 2)));
        IdeaModel released = ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), true, (c, e) -> 1d).getIdea();
        assertEquals(Long.valueOf(0L), released.getFunded());
        assertEquals(Long.valueOf(0L), released.getFundersCount());
    }

    @Test(timeout = 30_000L)
    public void mergeRefundsIfParentCannotBeFunded() {
        createUser("user1");
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).categoryId("fundable").build();
        IdeaModel parent = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).categoryId("other").build();
        ideaStore.createIdea(idea);
        ideaStore.createIdea(parent);
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.isFundingAllowed(eq("fundable"), any())).thenReturn(true);
        when(projectStore.getProject(projectId, true)).thenReturn(Optional.of(project));
        ideaStore.fundIdea(projectId, idea.getIdeaId(), "user1", 10L, "vote", "summary");
        ideaStore.fundIdea(projectId, idea.getIdeaId(), "missing-user", 5L, "vote", "summary");

        IdeaStore.MergeResponse merged = ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), false, (c, e) -> 1d);

        assertEquals(10L, balance("user1"));
        assertEquals(0L, fundAmount("user1", idea));
        assertEquals(0L, fundAmount("user1", parent));
        // Nobody to give it back to
        assertEquals(5L, fundAmount("missing-user", parent));
        assertEquals(Long.valueOf(5L), merged.getParentIdea().getFunded());
        assertEquals(Long.valueOf(0L), merged.getIdea().getFunded());
    }

    private IdeaModel merge(IdeaModel idea, IdeaModel parent, boolean undo) {
        return ideaStore.mergeIdeas(projectId, idea.getIdeaId(), parent.getIdeaId(), undo, (c, e) -> 1d).getParentIdea();
    }

    @Test(timeout = 30_000L)
    public void statusChangeKeepsResponseAuthor() {
        UserStore.UserModel alice = MockModelUtil.getRandomUser().toBuilder().name("Alice").pic("a").picUrl("alice.png").build();
        UserStore.UserModel bob = MockModelUtil.getRandomUser().toBuilder().name("Bob").pic(null).picUrl(null).build();
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).response(null).build();
        ideaStore.createIdea(idea);
        IdeaUpdateAdmin status = IdeaUpdateAdmin.builder().statusId("status").build();
        assertEquals("Bob", ideaStore.updateIdea(projectId, idea.getIdeaId(), status, Optional.of(bob)).getIdea().getResponseAuthorName());

        IdeaModel responded = ideaStore.updateIdea(projectId, idea.getIdeaId(), IdeaUpdateAdmin.builder().response("text").build(), Optional.of(alice)).getIdea();
        assertEquals("Alice", responded.getResponseAuthorName());
        assertEquals("alice.png", responded.getResponseAuthorPicUrl());
        assertEquals(responded.toBuilder().statusId("status").build(),
                ideaStore.updateIdea(projectId, idea.getIdeaId(), status, Optional.of(bob)).getIdea());

        responded = ideaStore.updateIdea(projectId, idea.getIdeaId(), IdeaUpdateAdmin.builder().response("other").build(), Optional.of(bob)).getIdea();
        assertEquals("Bob", responded.getResponseAuthorName());
        assertEquals(null, responded.getResponseAuthorPic());
        assertEquals(null, responded.getResponseAuthorPicUrl());
    }

    @Test(timeout = 30_000L)
    public void unknownResponseAuthorReplacesPrevious() throws Exception {
        UserStore.UserModel alice = MockModelUtil.getRandomUser().toBuilder().name("Alice").pic("a").picUrl("alice.png").build();
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).response(null).statusId(null).build();
        ideaStore.createIdea(idea);
        IdeaUpdateAdmin text = IdeaUpdateAdmin.builder().response("text").build();
        IdeaModel responded = ideaStore.updateIdea(projectId, idea.getIdeaId(), text, Optional.of(alice)).getIdea();
        // Nothing has changed
        assertEquals(responded, ideaStore.updateIdea(projectId, idea.getIdeaId(), text, Optional.empty()).getIdea());

        sqlStatements.clear();
        IdeaStore.IdeaAndIndexingFuture updated = ideaStore.updateIdea(projectId, idea.getIdeaId(), IdeaUpdateAdmin.builder().response("other").build(), Optional.empty());
        updated.getIndexingFuture().get();
        assertNoResponseAuthor(updated.getIdea());
        assertTrue(sqlStatements.toString(), sqlStatements.stream().anyMatch(sql -> sql.startsWith("update")
                && sql.contains("`responseAuthorUserId` = null") && sql.contains("`responseAuthorName` = null")));

        // Same for the status if there is no response
        ideaStore.updateIdea(projectId, idea.getIdeaId(), IdeaUpdateAdmin.builder().response("").statusId("status1").build(), Optional.of(alice));
        assertEquals("Alice", ideaStore.updateIdea(projectId, idea.getIdeaId(), IdeaUpdateAdmin.builder().statusId("status1").build(), Optional.empty())
                .getIdea().getResponseAuthorName());
        assertNoResponseAuthor(ideaStore.updateIdea(projectId, idea.getIdeaId(), IdeaUpdateAdmin.builder().statusId("status2").build(), Optional.empty()).getIdea());
    }

    private void assertNoResponseAuthor(IdeaModel idea) {
        assertEquals(null, idea.getResponseAuthorUserId());
        assertEquals(null, idea.getResponseAuthorName());
        assertEquals(null, idea.getResponseAuthorPic());
        assertEquals(null, idea.getResponseAuthorPicUrl());
    }

    @Test(timeout = 30_000L)
    public void mergeRefundsLockedCreditsIfParentCategoryCannotBeFunded() {
        createUser("user1");
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        Category fundableCategory = mock(Category.class, RETURNS_DEEP_STUBS);
        when(fundableCategory.getSupport().getFund()).thenReturn(true);
        Category otherCategory = mock(Category.class, RETURNS_DEEP_STUBS);
        when(otherCategory.getSupport().getFund()).thenReturn(false);
        when(project.getCategory("fundable")).thenReturn(Optional.of(fundableCategory));
        when(project.getCategory("other")).thenReturn(Optional.of(otherCategory));
        // Status of both posts does not allow funding
        when(project.isFundingAllowed(anyString(), any())).thenReturn(false);
        when(projectStore.getProject(projectId, true)).thenReturn(Optional.of(project));
        for (String parentCategoryId : ImmutableList.of("fundable", "other")) {
            IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).categoryId("fundable").build();
            IdeaModel parent = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).categoryId(parentCategoryId).build();
            ideaStore.createIdea(idea);
            ideaStore.createIdea(parent);
            ideaStore.fundIdea(projectId, idea.getIdeaId(), "user1", 10L, "vote", "summary");
            merge(idea, parent, false);
            boolean isRefunded = "other".equals(parentCategoryId);
            assertEquals(isRefunded ? 10L : 0L, balance("user1"));
            assertEquals(isRefunded ? 0L : 10L, fundAmount("user1", parent));
        }
    }

    @Test(timeout = 60_000L)
    public void concurrentUndoOfMerges() throws Exception {
        for (int i = 0; i < 100; i++) {
            String target = "target" + i;
            for (String from : ImmutableList.of("a", "b")) {
                voteStore.voteMerge(projectId, "user1", from, target, VoteValue.Upvote);
                voteStore.expressMerge(projectId, "user1", from, target, ImmutableSet.of("x", "y"), 20);
            }
            CompletableFuture<Integer> votesRemoved = CompletableFuture.supplyAsync(() -> voteStore.voteUnmerge(projectId, "user1", "a", target).getValue());
            CompletableFuture<ImmutableSet<String>> expressionsRemoved = CompletableFuture.supplyAsync(() -> voteStore.expressUnmerge(projectId, "user1", "a", target));
            CompletableFuture<ImmutableSet<String>> confirmed = CompletableFuture.supplyAsync(() -> voteStore.expressMultiAdd(projectId, "user1", target, ImmutableSet.of("x")));
            assertEquals(1, voteStore.voteUnmerge(projectId, "user1", "b", target).getValue() + votesRemoved.get());
            assertTrue(voteStore.voteSearch(projectId, "user1", ImmutableSet.of(target)).isEmpty());

            List<String> removed = Lists.newArrayList(voteStore.expressUnmerge(projectId, "user1", "b", target));
            removed.addAll(expressionsRemoved.get());
            boolean isAddedAgain = !confirmed.get().contains("x");
            assertEquals(removed.toString(), 1, removed.stream().filter("y"::equals).count());
            assertEquals(removed.toString(), isAddedAgain ? 1 : 0, removed.stream().filter("x"::equals).count());
            VoteStore.ExpressModel express = voteStore.expressSearch(projectId, "user1", ImmutableSet.of(target)).get(target);
            assertEquals(ImmutableSet.of("x"), express.getExpressions());
            assertEquals(ImmutableSet.of(), express.getMergedExpressions());
        }
    }

    @Test(timeout = 30_000L)
    public void tagsAreIndexedWithoutBlockingOtherPosts() throws Exception {
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).build();
        ideaStore.createIdea(idea).get();
        sqlStatements.clear();
        storedTagIds = ImmutableList.of("stale", "kept");
        deadlocksLeft.set(2);
        IdeaUpdateAdmin update = IdeaUpdateAdmin.builder().tagIds(ImmutableList.of("kept", "new")).build();
        ideaStore.updateIdea(projectId, idea.getIdeaId(), update, Optional.empty()).getIndexingFuture().get();
        assertEquals(sqlStatements.toString(), 3, sqlStatements.stream().filter(sql -> sql.startsWith("insert into `idea_tags`")).count());
        List<String> deletes = sqlStatements.stream().filter(sql -> sql.startsWith("delete")).collect(Collectors.toList());
        assertEquals(deletes.toString(), 3, deletes.size());
        deletes.forEach(sql -> assertTrue(sql, sql.contains("'stale'") && !sql.contains("'kept'") && !sql.contains("not in")));

        // Range of a post without tags must not be locked by a delete
        storedTagIds = ImmutableList.of();
        sqlStatements.clear();
        ideaStore.updateIdea(projectId, idea.getIdeaId(), update, Optional.empty()).getIndexingFuture().get();
        assertTrue(sqlStatements.toString(), sqlStatements.stream().noneMatch(sql -> sql.startsWith("delete")));

        deadlocksLeft.set(100);
        assertThrows(ExecutionException.class, () -> ideaStore.updateIdea(projectId, idea.getIdeaId(), update, Optional.empty()).getIndexingFuture().get());
    }

    @Test(timeout = 30_000L)
    public void elasticReindexKeepsTrendScore() throws Exception {
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).trendScore(1d).build();
        ideaStore.createIdea(idea);
        when(elasticUtil.getIndexName(anyString(), anyString())).thenReturn("index");
        IndicesClient indices = mock(IndicesClient.class);
        when(indices.exists(any(GetIndexRequest.class), any())).thenReturn(true);
        when(elastic.indices()).thenReturn(indices);

        ideaStore.repopulateIndex(projectId, false, true, false);

        ArgumentCaptor<UpdateRequest> request = ArgumentCaptor.forClass(UpdateRequest.class);
        verify(elastic).update(request.capture(), any());
        verify(elastic, never()).index(any(), any());
        assertEquals(null, request.getValue().validate());
        assertTrue(request.getValue().retryOnConflict() > 0);
        assertEquals(idea.getTitle(), request.getValue().doc().sourceAsMap().get("title"));
        assertFalse(request.getValue().doc().sourceAsMap().containsKey("trendScore"));
        assertEquals(1d, request.getValue().upsertRequest().sourceAsMap().get("trendScore"));
    }

    @Test(timeout = 30_000L)
    public void externalUrlIsStored() {
        IdeaModel idea = createIdea();
        String url = "https://site.atlassian.net/browse/CF-1";
        when(contentStore.getScheme()).thenReturn("https");
        ideaStore.updateIdea(projectId, idea.getIdeaId(), IdeaUpdate.builder().externalUrl(url).build());
        IdeaModel updated = ideaStore.getIdea(projectId, idea.getIdeaId()).get();
        assertEquals(url, updated.toIdea(sanitizer).getExternalUrl());
        assertEquals(url, updated.toIdeaAdmin(sanitizer).getExternalUrl());
        assertEquals(null, ideaStore.updateIdea(projectId, idea.getIdeaId(), IdeaUpdateAdmin.builder().externalUrl("").build(), Optional.empty())
                .getIdea().getExternalUrl());
    }

    @Test(timeout = 30_000L)
    public void elasticSearchTextIsRequired() {
        when(projectStore.getSearchEngineForProject(anyString())).thenReturn(SearchEngine.READWRITE_ELASTICSEARCH);
        when(elasticUtil.getIndexName(anyString(), anyString())).thenReturn("index");
        ArgumentCaptor<SearchRequest> request = ArgumentCaptor.forClass(SearchRequest.class);
        when(elasticUtil.searchWithCursor(request.capture(), any(), any(), any(), anyBoolean(), any(), any(), any())).thenThrow(new IllegalStateException());
        IdeaSearchAdmin search = IdeaSearchAdmin.builder().searchText("spam").filterCategoryIds(ImmutableList.of("category")).build();
        for (boolean isBulk : new boolean[]{false, true}) {
            assertThrows(IllegalStateException.class, () -> ideaStore.searchIdeas(projectId, search, isBulk, Optional.empty()));
            BoolQueryBuilder query = (BoolQueryBuilder) request.getValue().source().query();
            assertTrue(query.should().isEmpty());
            assertEquals(1, query.must().size());
            assertEquals(isBulk, ((MultiMatchQueryBuilder) query.must().get(0)).fuzziness() == null);
        }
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

    private void createUser(String userId) {
        userSchema().table().putItem(userSchema().toItem(MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId)
                .userId(userId)
                .balance(0L)
                .build()));
    }

    private long balance(String userId) {
        return userSchema().fromItem(userSchema().table().getItem(userKey(userId))).getBalance();
    }

    private PrimaryKey userKey(String userId) {
        return userSchema().primaryKey(Map.of("projectId", projectId, "userId", userId));
    }

    private TableSchema<UserStore.UserModel> userSchema() {
        return singleTable.parseTableSchema(UserStore.UserModel.class);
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

    @Test(timeout = 30_000L)
    public void authorIsUpdatedOnlyWhereItIsTheUser() {
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId)
                .authorUserId("user").authorName("before").authorPic("uploaded").authorPicUrl("https://example.com/pic")
                .responseAuthorUserId("mod").responseAuthorName("moderator").build();
        ideaStore.createIdea(idea);
        CommentModel comment = commentStore.createCommentAndUpvote(MockModelUtil.getRandomComment().toBuilder()
                .projectId(projectId).ideaId(idea.getIdeaId()).authorUserId("user").authorName("before").build()).getCommentModel();
        CommentModel otherComment = commentStore.createCommentAndUpvote(MockModelUtil.getRandomComment().toBuilder()
                .projectId(projectId).ideaId(idea.getIdeaId()).authorUserId("other").authorName("other").build()).getCommentModel();
        writtenPostIds.addAll(ImmutableList.of(idea.getIdeaId(), "deleted"));
        writtenCommentIds.put(comment.getCommentId(), idea.getIdeaId());
        writtenCommentIds.put(otherComment.getCommentId(), idea.getIdeaId());
        IdeaModel ideaStored = ideaStore.getIdea(projectId, idea.getIdeaId()).get();

        ideaStore.updateAuthor(projectId, ImmutableMap.of("user", "user"), "after", null, null);
        commentStore.updateAuthor(projectId, ImmutableMap.of("user", "user"), "after", null, null);
        assertEquals(ideaStored.toBuilder().authorName("after").authorPic(null).authorPicUrl(null).build(),
                ideaStore.getIdea(projectId, idea.getIdeaId()).get());
        assertEquals("after", commentStore.getComment(projectId, idea.getIdeaId(), comment.getCommentId()).get().getAuthorName());

        ideaStore.updateAuthor(projectId, ImmutableMap.of("user", "anonymous", "mod", "mod"), null, null, null);
        commentStore.updateAuthor(projectId, ImmutableMap.of("user", "anonymous", "mod", "mod"), null, null, null);
        IdeaModel anonymous = ideaStore.getIdea(projectId, idea.getIdeaId()).get();
        assertEquals(null, anonymous.getAuthorName());
        assertEquals("anonymous", anonymous.getAuthorUserId());
        assertEquals("mod", anonymous.getResponseAuthorUserId());
        assertEquals(null, anonymous.getResponseAuthorName());
        CommentModel anonymousComment = commentStore.getComment(projectId, idea.getIdeaId(), comment.getCommentId()).get();
        assertEquals(null, anonymousComment.getAuthorName());
        assertEquals(comment.toBuilder().authorUserId("anonymous").authorName(null).authorPic(null).authorPicUrl(null).build(), anonymousComment);
        assertEquals("other", commentStore.getComment(projectId, idea.getIdeaId(), otherComment.getCommentId()).get().getAuthorName());
        assertTrue(ideaStore.getIdea(projectId, "deleted").isEmpty());
        assertTrue(sqlStatements.stream().anyMatch(sql -> sql.startsWith("update `idea` set `idea`.`authorName` = null")));
        assertTrue(sqlStatements.stream().anyMatch(sql -> sql.startsWith("update `comment` set `comment`.`authorName` = null")));
    }

    @Test(timeout = 30_000L)
    public void voteFilterIsRepairedByRepeatedVoteButNotNeededToTakeItBack() {
        String ideaId = createIdea().getIdeaId();
        when(userStore.userVoteUpdateBloom(any(), any(), any())).thenThrow(new RuntimeException("expected"));
        try {
            ideaStore.voteIdea(projectId, ideaId, "voter", VoteValue.Upvote);
            fail();
        } catch (RuntimeException ex) {
            assertEquals("expected", ex.getMessage());
        }
        ideaStore.voteIdea(projectId, ideaId, "voter", VoteValue.None);
        reset(userStore);
        ideaStore.voteIdea(projectId, ideaId, "voter", VoteValue.Upvote);
        ideaStore.voteIdea(projectId, ideaId, "voter", VoteValue.Upvote);
        verify(userStore, times(2)).userVoteUpdateBloom(projectId, "voter", ideaId);
    }
}
