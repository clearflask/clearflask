// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.name.Names;
import com.google.inject.util.Modules;
import com.smotana.clearflask.api.model.CommentSearchAdmin;
import com.smotana.clearflask.api.model.IdeaSearch;
import com.smotana.clearflask.api.model.IdeaSearchAdmin;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.ProjectStore.SearchEngine;
import com.smotana.clearflask.store.VoteStore.VoteValue;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.elastic.ElasticUtil;
import com.smotana.clearflask.store.impl.DynamoElasticCommentStore;
import com.smotana.clearflask.store.impl.DynamoElasticIdeaStore;
import com.smotana.clearflask.store.impl.DynamoVoteStore;
import com.smotana.clearflask.store.mysql.DefaultMysqlProvider;
import com.smotana.clearflask.store.mysql.MysqlUtil;
import com.smotana.clearflask.store.mysql.model.tables.JooqComment;
import com.smotana.clearflask.store.mysql.model.tables.JooqCommentParentId;
import com.smotana.clearflask.store.mysql.model.tables.JooqIdea;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.util.WebhookService;
import org.elasticsearch.client.RestHighLevelClient;
import org.jooq.DSLContext;
import org.jooq.Record1;
import org.jooq.Record3;
import org.jooq.Result;
import org.jooq.SQLDialect;
import org.jooq.conf.Settings;
import org.jooq.conf.StatementType;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.Before;
import org.junit.Test;

import javax.ws.rs.core.Response;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Posts and comments of all projects share the same MySQL tables and votes of all targets share the same key space.
 */
public class MysqlProjectScopeTest extends AbstractTest {

    @Inject
    private IdeaStore ideaStore;
    @Inject
    private CommentStore commentStore;
    @Inject
    private VoteStore voteStore;
    @Inject
    private ProjectStore projectStore;

    private final String projectId = "project-" + IdUtil.randomId();
    private final String userId = IdUtil.randomId();
    private final List<String> selects = new CopyOnWriteArrayList<>();
    private final List<String> updates = new CopyOnWriteArrayList<>();
    private final List<String> foundIdeaIds = new CopyOnWriteArrayList<>();
    private final List<CommentModel> foundComments = new CopyOnWriteArrayList<>();

    @Override
    protected void configure() {
        super.configure();
        bindMock(ProjectStore.class);
        bindMock(ContentStore.class);
        bindMock(UserStore.class);
        bindMock(WebhookService.class);
        bindMock(ElasticUtil.class);
        bind(ServerSecret.class).annotatedWith(Names.named("cursor")).toInstance(mock(ServerSecret.class));
        bind(RestHighLevelClient.class).toInstance(mock(RestHighLevelClient.class));
        bind(DSLContext.class).toInstance(DSL.using(new MockConnection(ctx -> {
            if (!ctx.sql().startsWith("select")) {
                if (ctx.sql().startsWith("update")) {
                    updates.add(DSL.using(SQLDialect.MYSQL).query(ctx.sql(), ctx.bindings()).toString());
                }
                return new MockResult[]{new MockResult(1, null)};
            }
            selects.add(DSL.using(SQLDialect.MYSQL).query(ctx.sql(), ctx.bindings()).toString());
            if (!foundIdeaIds.isEmpty() && ctx.sql().contains("from `idea`")) {
                Result<Record1<String>> ideas = DSL.using(SQLDialect.MYSQL).newResult(JooqIdea.IDEA.POSTID);
                foundIdeaIds.forEach(ideaId -> ideas.add(DSL.using(SQLDialect.MYSQL).newRecord(JooqIdea.IDEA.POSTID).values(ideaId)));
                return new MockResult[]{new MockResult(ideas.size(), ideas)};
            }
            if (foundComments.isEmpty()) {
                return new MockResult[]{new MockResult(0, DSL.using(SQLDialect.MYSQL).newResult())};
            }
            Result<Record3<String, String, String>> result = DSL.using(SQLDialect.MYSQL).newResult(
                    JooqComment.COMMENT.POSTID, JooqComment.COMMENT.COMMENTID, JooqCommentParentId.COMMENT_PARENT_ID.PARENTCOMMENTID);
            foundComments.forEach(comment -> result.add(DSL.using(SQLDialect.MYSQL)
                    .newRecord(JooqComment.COMMENT.POSTID, JooqComment.COMMENT.COMMENTID, JooqCommentParentId.COMMENT_PARENT_ID.PARENTCOMMENTID)
                    .values(comment.getIdeaId(), comment.getCommentId(), comment.getParentCommentIds().stream().findFirst().orElse(null))));
            return new MockResult[]{new MockResult(result.size(), result)};
        }), SQLDialect.MYSQL, new Settings().withStatementType(StatementType.STATIC_STATEMENT)));
        install(Modules.override(
                InMemoryDynamoDbProvider.module(),
                SingleTableProvider.module(),
                MysqlUtil.module(),
                Sanitizer.module(),
                DynamoVoteStore.module(),
                DynamoElasticIdeaStore.module(),
                DynamoElasticCommentStore.module()
        ).with(new AbstractModule() {
            @Override
            protected void configure() {
            }
        }));
    }

    @Before
    public void setupMocks() {
        when(projectStore.getSearchEngineForProject(anyString())).thenReturn(SearchEngine.READWRITE_MYSQL);
        selects.clear();
    }

    @Test(timeout = 30_000L)
    public void ideaSearchIsLimitedToProject() {
        ideaStore.searchIdeas(projectId, IdeaSearchAdmin.builder()
                .searchText("acquisition")
                .filterCategoryIds(ImmutableList.of("category"))
                .invertCategory(true)
                .filterTagIds(ImmutableList.of("tag"))
                .build(), false, Optional.empty());
        ideaStore.searchIdeas(projectId, IdeaSearch.builder()
                .fundedByMeAndActive(true)
                .build(), Optional.of(userId), ImmutableSet.of("hidden"), Optional.empty());
        assertSelectsLimitedToProject("idea", 2);
        assertTrue(selects.get(1), selects.get(1).contains("'hidden'"));
    }

    @Test(timeout = 30_000L)
    public void ideaSearchFiltersAndOrder() {
        ideaStore.searchIdeas(projectId, IdeaSearchAdmin.builder()
                .filterTagIds(ImmutableList.of("tag1", "tag2"))
                .invertTag(true)
                .filterStatusIds(ImmutableList.of("status"))
                .invertStatus(true)
                .build(), false, Optional.empty());
        // Posts without a status or with other tags too
        assertTrue(selects.get(0), selects.get(0).contains("`idea`.`statusId` is null"));
        assertTrue(selects.get(0), selects.get(0).replaceAll("\\s+", " ").contains("not (exists ("));
        assertFalse(selects.get(0), selects.get(0).contains("distinct"));

        ideaStore.searchIdeas(projectId, IdeaSearchAdmin.builder().searchText("100%").build(), false, Optional.empty());
        ideaStore.searchIdeas(projectId, IdeaSearchAdmin.builder().sortBy(IdeaSearchAdmin.SortByEnum.RANDOM).build(), false, Optional.of("seed1.next"));
        assertTrue(selects.get(2), selects.get(2).contains("'seed1'"));
        selects.forEach(sql -> assertTrue(sql, sql.replaceAll("(?s).*order by", "").contains("`idea`.`postId`")));
    }

    @Test(timeout = 30_000L)
    public void ideaSearchRestrictedTagsHoldTogetherWithFilterTags() {
        ideaStore.searchIdeas(projectId, IdeaSearch.builder()
                .filterTagIds(ImmutableList.of("windows"))
                .restrictTagIds(ImmutableList.of("bug"))
                .build(), Optional.empty(), ImmutableSet.of(), Optional.empty());
        assertSelectsLimitedToProject("idea", 1);
        String sql = selects.get(0);
        assertTrue(sql, sql.contains("`idea_tags`.`tagId` in ('windows')"));
        assertTrue(sql, sql.contains("`idea`.`postId` in (select `idea_tags`.`postId` from `idea_tags` where (`idea_tags`.`projectId` = '"
                + projectId + "' and `idea_tags`.`tagId` in ('bug')))"));
    }

    @Test(timeout = 30_000L)
    public void commentsForPostAreLimitedToProject() {
        commentStore.getCommentsForPost(projectId, "post", ImmutableSet.of(), Optional.empty(), ImmutableSet.of());
        commentStore.getCommentsForPost(projectId, "post", ImmutableSet.of("merged"), Optional.of("merged"), ImmutableSet.of());
        commentStore.getCommentsForPost(projectId, "post", ImmutableSet.of("merged"), Optional.of("comment"), ImmutableSet.of());
        assertSelectsLimitedToProject("comment", 3);
        assertTrue(selects.get(2), selects.get(2).contains("`comment_parent_id`.`projectId` = `comment`.`projectId`"));
    }

    @Test(timeout = 30_000L)
    public void commentPageLeavesOutListedCommentsWithReplies() {
        Instant createdUntil = Instant.parse("2026-01-02T03:04:05.678Z");
        commentStore.getCommentsForPost(projectId, "post", ImmutableSet.of("merged"), Optional.empty(), ImmutableSet.of("listed", "merged"), Optional.of(createdUntil));
        String select = selects.get(0);
        assertTrue(select, select.contains("`comment`.`commentId` not in ('listed')"));
        assertTrue(select, select.contains("`comment`.`postId` not in ('merged')"));
        assertTrue(select, select.contains("not (exists") || select.contains("not exists"));
        assertTrue(select, select.contains("`excluded_parent`.`parentCommentId` in ('listed')"));
        assertTrue(select, select.contains("`comment`.`created` <= "));
    }

    @Test(timeout = 30_000L)
    public void replyIsReturnedWithItsParents() {
        String ideaId = createIdea();
        CommentModel root = createComment(ideaId, ImmutableList.of());
        CommentModel child = createComment(ideaId, ImmutableList.of(root.getCommentId()));
        CommentModel reply = createComment(ideaId, ImmutableList.of(root.getCommentId(), child.getCommentId()));
        foundComments.add(reply);
        assertEquals(ids(root, child, reply), ids(commentStore.getCommentsForPost(projectId, ideaId, ImmutableSet.of(), Optional.empty(), ImmutableSet.of())
                .toArray(new CommentModel[0])));
        assertEquals(ids(root, child, reply), ids(commentStore.getCommentsForPost(projectId, ideaId, ImmutableSet.of(), Optional.of(root.getCommentId()), ImmutableSet.of())
                .toArray(new CommentModel[0])));
    }

    @Test(timeout = 30_000L)
    public void commentSearchKeepsOrderAndSkipsDeleted() {
        String ideaId = createIdea();
        for (int i = 0; i < 10; i++) {
            foundComments.add(createComment(ideaId, ImmutableList.of()));
        }
        CommentModel deleted = foundComments.get(3);
        commentStore.markAsDeletedComment(projectId, ideaId, deleted.getCommentId());
        assertEquals(foundComments.stream().map(CommentModel::getCommentId).collect(ImmutableList.toImmutableList()),
                commentStore.searchComments(projectId, CommentSearchAdmin.builder().build(), false, Optional.empty())
                        .getComments().stream().map(CommentModel::getCommentId).collect(ImmutableList.toImmutableList()));
        assertEquals(9, commentStore.searchComments(projectId, CommentSearchAdmin.builder().filterAuthorId("author").build(), false, Optional.empty())
                .getComments().size());
    }

    private String createIdea() {
        IdeaStore.IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).build();
        ideaStore.createIdea(idea);
        return idea.getIdeaId();
    }

    private CommentModel createComment(String ideaId, ImmutableList<String> parentCommentIds) {
        return commentStore.createCommentAndUpvote(MockModelUtil.getRandomComment().toBuilder()
                .projectId(projectId)
                .ideaId(ideaId)
                .commentId(IdUtil.randomId())
                .parentCommentIds(parentCommentIds)
                .level(parentCommentIds.size())
                .build()).getCommentModel();
    }

    private static ImmutableSet<String> ids(CommentModel... comments) {
        return Arrays.stream(comments).map(CommentModel::getCommentId).collect(ImmutableSet.toImmutableSet());
    }

    @Test(timeout = 30_000L)
    public void commentSearchFollowsLimitAndDefaultsOrder() {
        commentStore.searchComments(projectId, CommentSearchAdmin.builder()
                .sortBy(CommentSearchAdmin.SortByEnum.CREATED)
                .limit(7L)
                .build(), false, Optional.empty());
        String select = selects.get(0);
        assertTrue(select, select.contains("`comment`.`created` desc"));
        assertTrue(select, select.contains("limit 7"));
        assertEquals(Optional.empty(), commentStore.searchComments(projectId, CommentSearchAdmin.builder()
                .searchText("missing").build(), false, Optional.empty()).getCursorOpt());
    }

    @Test(timeout = 30_000L)
    public void voteOnMissingCommentIsNotRecorded() {
        for (VoteValue vote : VoteValue.values()) {
            ApiException ex = assertThrows(ApiException.class, () -> commentStore.voteComment(projectId, "public-post", "private-post", userId, vote));
            assertEquals(Response.Status.NOT_FOUND, ex.getStatus());
        }
        assertTrue(voteStore.voteListByTarget(projectId, "private-post", Optional.empty()).getItems().isEmpty());
        assertFalse(commentStore.getComment(projectId, "public-post", "private-post").isPresent());
    }

    @Test(timeout = 30_000L)
    public void voteOnCommentIsCounted() {
        IdeaStore.IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).build();
        ideaStore.createIdea(idea);
        CommentModel comment = commentStore.createCommentAndUpvote(MockModelUtil.getRandomComment().toBuilder()
                .projectId(projectId)
                .ideaId(idea.getIdeaId())
                .build()).getCommentModel();
        assertVotes(comment, VoteValue.Upvote, 2, 0);
        assertVotes(comment, VoteValue.Upvote, 2, 0);
        assertVotes(comment, VoteValue.Downvote, 1, 1);
        assertVotes(comment, VoteValue.None, 1, 0);
    }

    @Test(timeout = 30_000L)
    public void longAuthorIdFitsColumn() throws Exception {
        String authorId = "jira-qm:" + UUID.randomUUID() + ":" + UUID.randomUUID();
        String authorIdIndexed = MysqlUtil.toAuthorUserId(authorId);
        assertEquals(DefaultMysqlProvider.ID_MAX_LENGTH, authorIdIndexed.length());
        assertEquals(userId, MysqlUtil.toAuthorUserId(userId));

        Method ideaToMysqlRecords = DynamoElasticIdeaStore.class.getDeclaredMethod("ideaToMysqlRecords", IdeaStore.IdeaModel.class, ImmutableSet.class);
        ideaToMysqlRecords.setAccessible(true);
        Method commentToMysqlQuery = DynamoElasticCommentStore.class.getDeclaredMethod("commentToMysqlQuery", CommentModel.class);
        commentToMysqlQuery.setAccessible(true);
        for (Object queries : new Object[]{
                ideaToMysqlRecords.invoke(ideaStore, MockModelUtil.getRandomIdea().toBuilder().authorUserId(authorId).build(), ImmutableSet.of()),
                commentToMysqlQuery.invoke(commentStore, MockModelUtil.getRandomComment().toBuilder().authorUserId(authorId).build())}) {
            assertTrue(queries.toString(), queries.toString().contains("'" + authorIdIndexed + "'"));
            assertFalse(queries.toString(), queries.toString().contains(authorId));
        }

        ideaStore.searchIdeas(projectId, IdeaSearchAdmin.builder().filterAuthorId(authorId).build(), false, Optional.empty());
        commentStore.searchComments(projectId, CommentSearchAdmin.builder().filterAuthorId(authorId).build(), false, Optional.empty());
        assertEquals(2, selects.size());
        selects.forEach(sql -> assertTrue(sql, sql.contains("`authorUserId` = '" + authorIdIndexed + "'")));
    }

    private void assertVotes(CommentModel comment, VoteValue vote, int upvotes, int downvotes) {
        CommentModel expected = comment.toBuilder().upvotes(upvotes).downvotes(downvotes).build();
        assertEquals(expected, commentStore.voteComment(projectId, comment.getIdeaId(), comment.getCommentId(), userId, vote).getCommentModel());
        assertEquals(Optional.of(expected), commentStore.getComment(projectId, comment.getIdeaId(), comment.getCommentId()));
    }

    private void assertSelectsLimitedToProject(String table, int expectedCount) {
        assertEquals(selects.toString(), expectedCount, selects.size());
        selects.forEach(sql -> assertTrue(sql, sql.contains("`" + table + "`.`projectId` = '" + projectId + "'")));
    }

    @Test(timeout = 30_000L)
    public void authorWithLongIdIsUpdated() {
        String authorId = "jira-qm:" + UUID.randomUUID() + ":" + UUID.randomUUID();
        String authorIdIndexed = MysqlUtil.toAuthorUserId(authorId);
        IdeaStore.IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId)
                .authorUserId(authorId).authorName("before").responseAuthorUserId(authorId).responseAuthorName("before").build();
        ideaStore.createIdea(idea);
        CommentModel comment = commentStore.createCommentAndUpvote(MockModelUtil.getRandomComment().toBuilder()
                .projectId(projectId).ideaId(idea.getIdeaId()).authorUserId(authorId).authorName("before").build()).getCommentModel();
        foundIdeaIds.add(idea.getIdeaId());
        foundComments.add(comment);

        for (String name : new String[]{"after", null}) {
            selects.clear();
            updates.clear();
            ideaStore.updateAuthor(projectId, ImmutableMap.of(authorId, authorId), name, null, null);
            commentStore.updateAuthor(projectId, ImmutableMap.of(authorId, authorId), name, null, null);
            assertEquals(name, ideaStore.getIdea(projectId, idea.getIdeaId()).get().getAuthorName());
            assertEquals(name, ideaStore.getIdea(projectId, idea.getIdeaId()).get().getResponseAuthorName());
            assertEquals(name, commentStore.getComment(projectId, idea.getIdeaId(), comment.getCommentId()).get().getAuthorName());
            assertEquals(authorId, ideaStore.getIdea(projectId, idea.getIdeaId()).get().getAuthorUserId());

            assertEquals(2, selects.size());
            selects.forEach(sql -> assertTrue(sql, sql.contains("`authorUserId` in ('" + authorIdIndexed + "')")));
            assertTrue(selects.get(0), selects.get(0).contains("`responseAuthorUserId` in ('" + authorId + "')"));
            List<String> authorUpdates = updates.stream().filter(sql -> sql.contains("`authorUserId`")).collect(Collectors.toList());
            assertEquals(updates.toString(), 2, authorUpdates.size());
            authorUpdates.forEach(sql -> {
                assertEquals(sql, 3, sql.split("'" + authorIdIndexed + "'", -1).length);
                assertFalse(sql, sql.contains(authorId));
            });
            assertTrue(updates.toString(), updates.stream().anyMatch(sql -> sql.contains("`responseAuthorUserId` = '" + authorId + "'")));
        }
    }
}
