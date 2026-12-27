// SPDX-FileCopyrightText: 2026 Matus Faro
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import com.google.inject.name.Names;
import com.smotana.clearflask.api.model.CommentUpdate;
import com.smotana.clearflask.api.model.IdeaUpdate;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore.SearchEngine;
import com.smotana.clearflask.store.VoteStore.VoteValue;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.elastic.ElasticUtil;
import com.smotana.clearflask.store.impl.DynamoElasticCommentStore;
import com.smotana.clearflask.store.impl.DynamoElasticIdeaStore;
import com.smotana.clearflask.store.mysql.MysqlUtil;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Sanitizer;
import org.elasticsearch.client.RestHighLevelClient;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.Before;
import org.junit.Test;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Repeated and late events of an integration must not undo what happened on the portal in the meantime. */
public class ImportedContentStoreTest extends AbstractTest {

    @Inject
    private CommentStore commentStore;
    @Inject
    private IdeaStore ideaStore;
    @Inject
    private VoteStore voteStore;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private MysqlUtil mysqlUtil;

    private final String projectId = IdUtil.randomId();
    private final String ideaId = "github-1-2-3";

    @Override
    protected void configure() {
        super.configure();
        bindMock(ProjectStore.class);
        bindMock(ContentStore.class);
        bindMock(UserStore.class);
        bindMock(VoteStore.class);
        bindMock(MysqlUtil.class);
        bindMock(ElasticUtil.class);
        bind(ServerSecret.class).annotatedWith(Names.named("cursor")).toInstance(mock(ServerSecret.class));
        bind(DSLContext.class).toInstance(DSL.using(
                new MockConnection(context -> new MockResult[]{new MockResult(0)}), SQLDialect.MYSQL));
        bind(RestHighLevelClient.class).toInstance(mock(RestHighLevelClient.class));
        install(InMemoryDynamoDbProvider.module());
        install(SingleTableProvider.module());
        install(DynamoElasticCommentStore.module());
        install(DynamoElasticIdeaStore.module());
        install(Sanitizer.module());
    }

    @Before
    public void setupMocks() {
        when(projectStore.getSearchEngineForProject(anyString())).thenReturn(SearchEngine.READWRITE_MYSQL);
        when(voteStore.vote(any(), any(), any(), any())).thenReturn(VoteValue.None);
        when(mysqlUtil.sequentialBatch(any())).thenReturn(CompletableFuture.completedFuture(0));
    }

    @Test(timeout = 20_000L)
    public void importedCommentIsCreatedOnce() {
        ideaStore.createIdea(idea());
        CommentModel comment = comment();
        assertTrue(commentStore.createCommentAndUpvoteIfNotExists(comment).isPresent());
        CommentModel voted = commentStore.voteComment(projectId, ideaId, comment.getCommentId(), "voter", VoteValue.Upvote).getCommentModel();
        assertEquals(2, voted.getUpvotes());

        assertEquals(Optional.empty(), commentStore.createCommentAndUpvoteIfNotExists(comment.toBuilder().content("again").build()));
        assertEquals(Optional.of(voted), commentStore.getComment(projectId, ideaId, comment.getCommentId()));
        assertEquals(1, ideaStore.getIdea(projectId, ideaId).get().getCommentCount());

        CommentModel edited = commentStore.updateComment(projectId, ideaId, comment.getCommentId(), Instant.now(), new CommentUpdate("edited")).getCommentModel();
        assertEquals(voted.toBuilder().content("edited").edited(edited.getEdited()).build(), edited);
        assertEquals(1, ideaStore.getIdea(projectId, ideaId).get().getCommentCount());
    }

    @Test(timeout = 20_000L)
    public void deletedCommentStaysDeleted() {
        ideaStore.createIdea(idea());
        CommentModel comment = comment();
        commentStore.createCommentAndUpvoteIfNotExists(comment);
        CommentModel deleted = commentStore.markAsDeletedComment(projectId, ideaId, comment.getCommentId()).getCommentModel();
        assertNull(deleted.getAuthorUserId());

        assertEquals(Optional.empty(), commentStore.createCommentAndUpvoteIfNotExists(comment));
        assertEquals(Optional.empty(), commentStore.updateCommentIfNotDeleted(projectId, ideaId, comment.getCommentId(), Instant.now(), new CommentUpdate("edited")));
        assertNotFound(() -> commentStore.updateComment(projectId, ideaId, comment.getCommentId(), Instant.now(), new CommentUpdate("edited")));
        assertEquals(Optional.of(deleted), commentStore.getComment(projectId, ideaId, comment.getCommentId()));
    }

    @Test(timeout = 20_000L)
    public void updateDoesNotCreateMissingRows() {
        assertEquals(Optional.empty(), commentStore.updateCommentIfNotDeleted(projectId, ideaId, "github-9", Instant.now(), new CommentUpdate("edited")));
        assertEquals(Optional.empty(), commentStore.getComment(projectId, ideaId, "github-9"));

        assertNotFound(() -> ideaStore.updateIdea(projectId, ideaId, IdeaUpdate.builder().title("new").build()));
        assertEquals(Optional.empty(), ideaStore.getIdea(projectId, ideaId));

        ideaStore.createIdea(idea());
        assertEquals("new", ideaStore.updateIdea(projectId, ideaId, IdeaUpdate.builder().title("new").build()).getIdea().getTitle());
        assertEquals("new", ideaStore.updateIdea(projectId, ideaId, IdeaUpdate.builder().build()).getIdea().getTitle());
    }

    @Test(timeout = 20_000L)
    public void deletedImportedPostsAreRemembered() {
        ideaStore.markImportedIdeasDeleted(projectId, ImmutableSet.of(ideaId, "jira-AB-1-cloud", "slack-C1-1-1", "my-idea-abc"));
        assertTrue(ideaStore.isImportedIdeaDeleted(projectId, ideaId));
        assertTrue(ideaStore.isImportedIdeaDeleted(projectId, "jira-AB-1-cloud"));
        assertTrue(ideaStore.isImportedIdeaDeleted(projectId, "slack-C1-1-1"));
        assertFalse(ideaStore.isImportedIdeaDeleted(projectId, "my-idea-abc"));
        assertFalse(ideaStore.isImportedIdeaDeleted(projectId, "jira-AB-2-cloud"));
        assertFalse(ideaStore.isImportedIdeaDeleted("other", ideaId));

        ideaStore.deleteAllForProject(projectId);
        assertFalse(ideaStore.isImportedIdeaDeleted(projectId, ideaId));
    }

    private void assertNotFound(Runnable runnable) {
        assertEquals(404, assertThrows(ApiException.class, runnable::run).getStatus().getStatusCode());
    }

    private IdeaModel idea() {
        return MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).ideaId(ideaId).build();
    }

    private CommentModel comment() {
        return MockModelUtil.getRandomComment().toBuilder().projectId(projectId).ideaId(ideaId).commentId("github-5").build();
    }
}
