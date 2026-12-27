// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.CommentStore.SearchCommentsResponse;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.IdeaStore.SearchResponse;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.VoteStore;
import com.smotana.clearflask.store.impl.DynamoElasticCommentStore;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.security.Sanitizer;
import org.junit.Before;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What user-facing endpoints return about posts that are private or in a status hidden from public view.
 */
public class PostVisibilityTest {

    private static final String PROJECT_ID = "project";
    private static final String CATEGORY_ID = "category";
    private static final String HIDDEN_STATUS_ID = "status-hidden";
    private static final String VISIBLE_STATUS_ID = "status-visible";
    private static final String USER_ID = "ordinary-user";
    private static final String AUTHOR_ID = "author";

    private final Map<String, IdeaModel> ideas = new HashMap<>();
    private IdeaStore ideaStore;
    private CommentStore commentStore;
    private ProjectStore projectStore;
    private UserStore userStore;
    private VoteStore voteStore;
    private ExtendedSecurityContext securityContext;

    @Before
    public void setup() {
        ideaStore = mock(IdeaStore.class);
        commentStore = mock(CommentStore.class);
        projectStore = mock(ProjectStore.class);
        userStore = mock(UserStore.class);
        voteStore = mock(VoteStore.class);
        securityContext = mock(ExtendedSecurityContext.class);
        when(voteStore.voteSearch(any(), any(), any())).thenReturn(ImmutableMap.of());
        when(voteStore.expressSearch(any(), any(), any())).thenReturn(ImmutableMap.of());
        when(voteStore.fundSearch(any(), any(), any())).thenReturn(ImmutableMap.of());

        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(projectStore.getProject(anyString(), anyBoolean())).thenReturn(Optional.of(project));
        when(project.getProjectId()).thenReturn(PROJECT_ID);
        when(project.getHiddenStatusIds()).thenReturn(ImmutableSet.of(HIDDEN_STATUS_ID));
        when(project.isStatusHidden(any(), any())).thenCallRealMethod();
        when(project.getStatus(any(), any())).thenReturn(Optional.empty());
        IdeaStatus hiddenStatus = status(true);
        IdeaStatus visibleStatus = status(null);
        when(project.getStatus(CATEGORY_ID, HIDDEN_STATUS_ID)).thenReturn(Optional.of(hiddenStatus));
        when(project.getStatus(CATEGORY_ID, VISIBLE_STATUS_ID)).thenReturn(Optional.of(visibleStatus));

        when(ideaStore.getIdea(eq(PROJECT_ID), anyString())).thenAnswer(i -> Optional.ofNullable(ideas.get(i.<String>getArgument(1))));
        when(ideaStore.getIdeas(eq(PROJECT_ID), any())).thenAnswer(i -> {
            ImmutableCollection<String> ids = i.getArgument(1);
            assertTrue("Exceeds batch size", ids.size() <= 100);
            return ids.stream().distinct().filter(ideas::containsKey).collect(ImmutableMap.toImmutableMap(id -> id, ideas::get));
        });

        add(post("private").visibility(IdeaVisibility.PRIVATE).build());
        add(post("hidden").statusId(HIDDEN_STATUS_ID).build());
        add(post("linked").build());
        add(post("no-status").statusId(null).build());
        add(post("public")
                .linkedToPostIds(ImmutableSet.of("private", "linked"))
                .linkedFromPostIds(ImmutableSet.of("hidden", "linked", "missing"))
                .mergedPostIds(ImmutableSet.of("private", "hidden", "linked", "missing"))
                .build());
        add(post("merged-to-private").mergedToPostId("private").mergedToPostTime(Instant.now()).build());
        add(post("merged-to-public").mergedToPostId("public").mergedToPostTime(Instant.now()).build());
        logIn(null);
    }

    @Test
    public void ideaGet() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        for (String userId : new String[]{null, USER_ID}) {
            logIn(userId);
            assertNotFound(() -> resource.ideaGet(PROJECT_ID, "private"));
            assertNotFound(() -> resource.ideaGet(PROJECT_ID, "hidden"));
            assertEquals("public", resource.ideaGet(PROJECT_ID, "public").getIdeaId());
            assertEquals("no-status", resource.ideaGet(PROJECT_ID, "no-status").getIdeaId());
        }

        logIn(AUTHOR_ID);
        assertNotFound(() -> resource.ideaGet(PROJECT_ID, "private"));
        assertEquals("hidden", resource.ideaGet(PROJECT_ID, "hidden").getIdeaId());

        for (String role : ImmutableList.of(Role.PROJECT_MODERATOR, Role.PROJECT_ADMIN)) {
            logIn(USER_ID, role);
            assertEquals("private", resource.ideaGet(PROJECT_ID, "private").getIdeaId());
            assertEquals("hidden", resource.ideaGet(PROJECT_ID, "hidden").getIdeaId());
        }
    }

    @Test
    public void ideaGetAll() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        IdeaGetAll request = new IdeaGetAll(ImmutableList.of("private", "hidden", "public"));
        assertEquals(ImmutableList.of("public"), ids(resource.ideaGetAll(PROJECT_ID, request).getResults()));
        logIn(AUTHOR_ID);
        assertEquals(ImmutableList.of("hidden", "public"), ids(resource.ideaGetAll(PROJECT_ID, request).getResults()));
        logIn(USER_ID, Role.PROJECT_MODERATOR);
        assertEquals(ImmutableList.of("private", "hidden", "public"), ids(resource.ideaGetAll(PROJECT_ID, request).getResults()));
    }

    @Test
    public void referencesToUnreadablePostsAreRemoved() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        when(ideaStore.searchIdeas(any(), any(IdeaSearch.class), any(), any(), any()))
                .thenReturn(new SearchResponse(ImmutableList.of("public"), Optional.empty(), 1L, false));
        for (IdeaWithVote idea : ImmutableList.of(
                resource.ideaGet(PROJECT_ID, "public"),
                resource.ideaGetAll(PROJECT_ID, new IdeaGetAll(ImmutableList.of("public"))).getResults().get(0),
                resource.ideaSearch(PROJECT_ID, IdeaSearch.builder().build(), null).getResults().get(0))) {
            assertEquals(ImmutableList.of("linked"), idea.getLinkedToPostIds());
            assertEquals(ImmutableList.of("linked"), idea.getLinkedFromPostIds());
            assertEquals(ImmutableList.of("linked"), idea.getMergedPostIds());
        }
        assertNull(resource.ideaGet(PROJECT_ID, "merged-to-private").getMergedToPostId());
        assertNull(resource.ideaGet(PROJECT_ID, "merged-to-private").getMergedToPostTime());
        assertEquals("public", resource.ideaGet(PROJECT_ID, "merged-to-public").getMergedToPostId());

        logIn(USER_ID, Role.PROJECT_MODERATOR);
        assertEquals(ImmutableList.of("private", "linked"), resource.ideaGet(PROJECT_ID, "public").getLinkedToPostIds());
        assertEquals("private", resource.ideaGet(PROJECT_ID, "merged-to-private").getMergedToPostId());
    }

    @Test
    public void ideaUpdateRemovesReferences() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        logIn(AUTHOR_ID);
        when(ideaStore.updateIdea(any(), any(), any(IdeaUpdate.class)))
                .thenReturn(new IdeaStore.IdeaAndIndexingFuture(ideas.get("public"), null));
        // Author of a post in a hidden status can still read it
        assertEquals(ImmutableList.of("hidden", "linked"), resource.ideaUpdate(PROJECT_ID, "public", IdeaUpdate.builder().title("title").build()).getMergedPostIds());
        assertNotFound(() -> resource.ideaUpdate(PROJECT_ID, "hidden", IdeaUpdate.builder().title("title").build()));
    }

    @Test
    public void ideaSearchHidesStatusesAndHitCount() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        when(ideaStore.searchIdeas(any(), any(IdeaSearch.class), any(), any(), any()))
                .thenReturn(new SearchResponse(ImmutableList.of("private", "hidden", "public"), Optional.empty(), 3L, false));

        IdeaWithVoteSearchResponse response = resource.ideaSearch(PROJECT_ID, IdeaSearch.builder().build(), null);
        verify(ideaStore).searchIdeas(any(), any(IdeaSearch.class), any(), eq(ImmutableSet.of(HIDDEN_STATUS_ID)), any());
        assertEquals(ImmutableList.of("public"), ids(response.getResults()));
        assertEquals(1L, (long) response.getHits().getValue());

        logIn(USER_ID, Role.PROJECT_MODERATOR);
        response = resource.ideaSearch(PROJECT_ID, IdeaSearch.builder().build(), null);
        verify(ideaStore).searchIdeas(any(), any(IdeaSearch.class), any(), eq(ImmutableSet.of()), any());
        assertEquals(ImmutableList.of("hidden", "public"), ids(response.getResults()));
    }

    @Test
    public void ideaSearchMatchingOnlyPrivateLooksEmpty() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        when(ideaStore.searchIdeas(any(), any(IdeaSearch.class), any(), any(), any()))
                .thenReturn(new SearchResponse(ImmutableList.of(), Optional.empty(), 0L, false));
        IdeaWithVoteSearchResponse empty = resource.ideaSearch(PROJECT_ID, IdeaSearch.builder().build(), null);
        when(ideaStore.searchIdeas(any(), any(IdeaSearch.class), any(), any(), any()))
                .thenReturn(new SearchResponse(ImmutableList.of("private"), Optional.of("cursor"), 1L, false));
        assertEquals(empty, resource.ideaSearch(PROJECT_ID, IdeaSearch.builder().build(), null));
    }

    @Test
    public void ideaSearchSimilarToUnreadablePostLooksEmpty() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        when(ideaStore.searchIdeas(any(), any(IdeaSearch.class), any(), any(), any()))
                .thenReturn(new SearchResponse(ImmutableList.of("public"), Optional.empty(), 1L, false));
        for (String ideaId : ImmutableList.of("private", "hidden", "missing")) {
            IdeaWithVoteSearchResponse response = resource.ideaSearch(PROJECT_ID, IdeaSearch.builder().similarToIdeaId(ideaId).build(), null);
            assertEquals(new IdeaWithVoteSearchResponse(null, ImmutableList.of(), null), response);
        }
        verify(ideaStore, never()).searchIdeas(any(), any(IdeaSearch.class), any(), any(), any());

        assertEquals(1, resource.ideaSearch(PROJECT_ID, IdeaSearch.builder().similarToIdeaId("linked").build(), null).getResults().size());
        logIn(USER_ID, Role.PROJECT_MODERATOR);
        assertEquals(1, resource.ideaSearch(PROJECT_ID, IdeaSearch.builder().similarToIdeaId("private").build(), null).getResults().size());
    }

    @Test
    public void ideaCommentSearchOmitsUnreadableMergedPosts() throws Exception {
        CommentResource resource = init(new CommentResource());
        when(commentStore.getCommentsForPost(any(), any(), any(), any(), any())).thenReturn(ImmutableSet.of());

        for (IdeaCommentSearch search : ImmutableList.of(
                new IdeaCommentSearch(null, null),
                new IdeaCommentSearch("private", null),
                new IdeaCommentSearch(null, ImmutableList.of("comment")))) {
            assertEquals(ImmutableList.of("linked"), resource.ideaCommentSearch(PROJECT_ID, "public", search).getResults().stream()
                    .map(CommentWithVote::getCommentId).collect(Collectors.toList()));
        }
        verify(commentStore, never()).getCommentsForPost(any(), any(), eq(ideas.get("public").getMergedPostIds()), any(), any());

        logIn(USER_ID, Role.PROJECT_MODERATOR);
        assertEquals(ImmutableList.of("private", "hidden", "linked"), resource.ideaCommentSearch(PROJECT_ID, "public", new IdeaCommentSearch(null, null)).getResults().stream()
                .map(CommentWithVote::getCommentId).collect(Collectors.toList()));
        verify(commentStore).getCommentsForPost(any(), any(), eq(ideas.get("public").getMergedPostIds()), any(), any());
    }

    @Test
    public void ideaCommentSearchWithManyMergedPosts() throws Exception {
        CommentResource resource = init(new CommentResource());
        when(commentStore.getCommentsForPost(any(), any(), any(), any(), any())).thenReturn(ImmutableSet.of());
        ImmutableSet<String> mergedPostIds = IntStream.range(0, 250).mapToObj(i -> "merged-" + i).collect(ImmutableSet.toImmutableSet());
        mergedPostIds.forEach(id -> add(post(id).build()));
        add(post("popular").mergedPostIds(mergedPostIds).build());
        resource.ideaCommentSearch(PROJECT_ID, "popular", new IdeaCommentSearch(null, null));
        verify(commentStore).getCommentsForPost(any(), any(), eq(mergedPostIds), any(), any());
    }

    @Test
    public void commentsOfUnreadablePosts() throws Exception {
        CommentResource resource = init(new CommentResource());
        when(commentStore.getCommentsForPost(any(), any(), any(), any(), any())).thenReturn(ImmutableSet.of());
        when(commentStore.searchComments(any(), any(), anyBoolean(), any())).thenReturn(new SearchCommentsResponse(
                ImmutableList.of(comment("private"), comment("hidden"), comment("public")), Optional.empty()));
        IdeaCommentSearch search = new IdeaCommentSearch(null, null);

        assertNotFound(() -> resource.ideaCommentSearch(PROJECT_ID, "private", search));
        assertNotFound(() -> resource.ideaCommentSearch(PROJECT_ID, "hidden", search));
        assertEquals(1, resource.commentSearch(PROJECT_ID, CommentSearch.builder().filterAuthorId(AUTHOR_ID).build(), null).getResults().size());

        logIn(AUTHOR_ID);
        assertNotFound(() -> resource.ideaCommentSearch(PROJECT_ID, "private", search));
        resource.ideaCommentSearch(PROJECT_ID, "hidden", search);

        logIn(USER_ID, Role.PROJECT_ADMIN);
        resource.ideaCommentSearch(PROJECT_ID, "private", search);
        assertEquals(3, resource.commentSearch(PROJECT_ID, CommentSearch.builder().filterAuthorId(AUTHOR_ID).build(), null).getResults().size());
    }

    @Test
    public void writesToPostInHiddenStatus() throws Exception {
        logIn(USER_ID);
        VoteResource voteResource = init(new VoteResource());
        CommentResource commentResource = init(new CommentResource());
        IdeaResource ideaResource = init(new IdeaResource());
        assertNotFound(() -> voteResource.ideaVoteUpdate(PROJECT_ID, "hidden", new IdeaVoteUpdate(null, null, null)));
        assertNotFound(() -> voteResource.commentVoteUpdate(PROJECT_ID, "hidden", "comment", new CommentVoteUpdate(VoteOption.UPVOTE)));
        assertNotFound(() -> commentResource.commentUpdate(PROJECT_ID, "hidden", "comment", new CommentUpdate("edited")));
        assertNotFound(() -> commentResource.commentDelete(PROJECT_ID, "hidden", "comment"));
        assertNotFound(() -> ideaResource.ideaDelete(PROJECT_ID, "hidden"));
        assertNotFound(() -> ideaResource.ideaMerge(PROJECT_ID, "public", "hidden"));
        verify(ideaStore, never()).deleteIdea(any(), any(), anyBoolean());
    }

    private void logIn(String userId, String... roles) {
        reset(securityContext);
        for (String role : roles) {
            when(securityContext.isUserInRole(role)).thenReturn(true);
        }
        ExtendedSecurityContext.ExtendedPrincipal principal = mock(ExtendedSecurityContext.ExtendedPrincipal.class);
        when(securityContext.getUserPrincipal()).thenReturn(principal);
        if (userId == null) {
            when(principal.getAuthenticatedUserSessionOpt()).thenReturn(Optional.empty());
            return;
        }
        UserStore.UserSession session = mock(UserStore.UserSession.class);
        when(session.getUserId()).thenReturn(userId);
        when(principal.getAuthenticatedUserSessionOpt()).thenReturn(Optional.of(session));
        UserStore.UserModel user = MockModelUtil.getRandomUser().toBuilder().projectId(PROJECT_ID).userId(userId).build();
        when(userStore.getUser(PROJECT_ID, userId)).thenReturn(Optional.of(user));
    }

    private void add(IdeaModel idea) {
        ideas.put(idea.getIdeaId(), idea);
    }

    private static IdeaModel.IdeaModelBuilder post(String ideaId) {
        return MockModelUtil.getRandomIdea().toBuilder()
                .projectId(PROJECT_ID)
                .ideaId(ideaId)
                .authorUserId(AUTHOR_ID)
                .categoryId(CATEGORY_ID)
                .statusId(VISIBLE_STATUS_ID);
    }

    private static CommentModel comment(String ideaId) {
        return MockModelUtil.getRandomComment().toBuilder().projectId(PROJECT_ID).ideaId(ideaId).build();
    }

    private static IdeaStatus status(Boolean disablePublicDisplay) {
        IdeaStatus status = mock(IdeaStatus.class);
        when(status.getDisablePublicDisplay()).thenReturn(disablePublicDisplay);
        return status;
    }

    private static List<String> ids(List<IdeaWithVote> ideas) {
        return ideas.stream().map(IdeaWithVote::getIdeaId).collect(Collectors.toList());
    }

    private static void assertNotFound(ThrowingRunnable call) {
        assertEquals(Response.Status.NOT_FOUND, assertThrows(ApiException.class, call).getStatus());
    }

    private <T extends AbstractResource> T init(T resource) throws Exception {
        resource.securityContext = securityContext;
        resource.sanitizer = mock(Sanitizer.class);
        when(resource.sanitizer.signCoverImg(any(), any())).thenReturn(Optional.empty());
        DynamoElasticCommentStore.Config configCommentStore = mock(DynamoElasticCommentStore.Config.class);
        when(configCommentStore.searchInitialFetchMax()).thenReturn(20);
        when(configCommentStore.searchSubsequentFetchMax()).thenReturn(50);
        inject(resource, "configCommentStore", configCommentStore);
        inject(resource, "ideaStore", ideaStore);
        inject(resource, "commentStore", commentStore);
        inject(resource, "projectStore", projectStore);
        inject(resource, "userStore", userStore);
        inject(resource, "voteStore", voteStore);
        return resource;
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        for (Field field : target.getClass().getDeclaredFields()) {
            if (field.getName().equals(name)) {
                field.setAccessible(true);
                field.set(target, value);
            }
        }
    }
}
