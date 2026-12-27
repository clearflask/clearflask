// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.base.Charsets;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.io.BaseEncoding;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.CommentStore.SearchCommentsResponse;
import com.smotana.clearflask.store.GitHubStore;
import com.smotana.clearflask.store.GitLabStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.IdeaStore.SearchResponse;
import com.smotana.clearflask.store.JiraStore;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.SlackStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.VoteStore;
import com.smotana.clearflask.store.impl.DynamoElasticCommentStore;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.util.DeletedCommentIds;
import com.smotana.clearflask.web.util.WebhookService;
import org.junit.Before;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
        when(ideaStore.updateIdeaByAuthor(any(), any(), any(IdeaUpdate.class), any()))
                .thenReturn(new IdeaStore.IdeaAndIndexingFuture(ideas.get("public"), null));
        // Author of a post in a hidden status can still read it
        assertEquals(ImmutableList.of("hidden", "linked"), resource.ideaUpdate(PROJECT_ID, "public", IdeaUpdate.builder().title("title").build()).getMergedPostIds());
        assertNotFound(() -> resource.ideaUpdate(PROJECT_ID, "hidden", IdeaUpdate.builder().title("title").build()));
    }

    @Test
    public void repeatedStatusIsNotAnnouncedAgain() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        NotificationService notificationService = mock(NotificationService.class);
        inject(resource, "notificationService", notificationService);
        List<Object> integrations = new ArrayList<>();
        for (Class<?> service : ImmutableList.of(GitHubStore.class, GitLabStore.class, JiraStore.class, WebhookService.class)) {
            String name = service.getSimpleName();
            Object integration = mock(service);
            integrations.add(integration);
            inject(resource, Character.toLowerCase(name.charAt(0)) + name.substring(1), integration);
        }
        SlackStore slackStore = mock(SlackStore.class);
        inject(resource, "slackStore", slackStore);
        when(projectStore.getProject(PROJECT_ID, true).get().getVersionedConfigAdmin()).thenReturn(mock(VersionedConfigAdmin.class));
        logIn(USER_ID, Role.PROJECT_ADMIN);
        when(ideaStore.updateIdea(any(), any(), any(IdeaUpdateAdmin.class), any()))
                .thenReturn(new IdeaStore.IdeaAndIndexingFuture(ideas.get("hidden"), null));

        resource.ideaUpdateAdmin(PROJECT_ID, "hidden", IdeaUpdateAdmin.builder().statusId(HIDDEN_STATUS_ID).build());
        verifyNoInteractions(notificationService);
        verifyNoInteractions(integrations.toArray());
        resource.ideaUpdateAdmin(PROJECT_ID, "hidden", IdeaUpdateAdmin.builder().statusId(HIDDEN_STATUS_ID).response("response").build());
        verify(notificationService).onStatusOrResponseChanged(any(), any(), eq(false), eq(true), any());
        verify(slackStore, never()).cfPostStatusChangedAsync(any(), any(), anyBoolean());
        resource.ideaUpdateAdmin(PROJECT_ID, "hidden", IdeaUpdateAdmin.builder().statusId(VISIBLE_STATUS_ID).build());
        verify(notificationService).onStatusOrResponseChanged(any(), any(), eq(true), eq(false), any());
        verify(slackStore).cfPostStatusChangedAsync(any(), any(), eq(false));
        integrations.forEach(integration -> assertFalse(mockingDetails(integration).getInvocations().isEmpty()));
        resource.ideaUpdateAdmin(PROJECT_ID, "hidden", IdeaUpdateAdmin.builder().statusId(VISIBLE_STATUS_ID).suppressNotifications(true).build());
        verify(slackStore).cfPostStatusChangedAsync(any(), any(), eq(true));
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
    public void ideaSearchPagesDoNotRevealUnreadablePosts() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        // Same status id as the hidden status, but public in this category
        add(post("other-category").categoryId("other").statusId(HIDDEN_STATUS_ID).build());
        List<String> visible = new ArrayList<>(ImmutableList.of("other-category"));
        IntStream.range(0, 7).forEach(i -> visible.add("visible-" + i));
        visible.stream().skip(1).forEach(id -> add(post(id).build()));
        List<String> restricted = IntStream.range(0, 130).mapToObj(i -> "restricted-" + i).collect(Collectors.toList());
        restricted.forEach(id -> add(id.endsWith("0")
                ? post(id).statusId(HIDDEN_STATUS_ID).build()
                : post(id).visibility(IdeaVisibility.PRIVATE).build()));

        for (int visibleCount : new int[]{0, 1, 2, 3, 8}) {
            List<String> matches = visible.subList(0, visibleCount);
            for (int restrictedCount : new int[]{1, 2, 130}) {
                for (int position = 0; position <= visibleCount; position++) {
                    List<String> index = new ArrayList<>(matches);
                    index.addAll(position, restricted.subList(0, restrictedCount));
                    for (long limit : new long[]{1, 2, 3, 100}) {
                        assertEquals("visible " + visibleCount + " restricted " + restrictedCount + " at " + position + " limit " + limit,
                                searchAllPages(resource, matches, limit), searchAllPages(resource, index, limit));
                    }
                }
            }
        }
    }

    private List<List<Object>> searchAllPages(IdeaResource resource, List<String> index, long limit) {
        when(ideaStore.searchIdeas(any(), any(IdeaSearch.class), any(), any(), any())).thenAnswer(i -> {
            int from = i.<Optional<String>>getArgument(4).map(Integer::parseInt).orElse(0);
            int size = i.<IdeaSearch>getArgument(1).getLimit().intValue();
            List<String> page = index.subList(Math.min(from, index.size()), Math.min(from + size, index.size()));
            return new SearchResponse(ImmutableList.copyOf(page),
                    page.size() < size ? Optional.empty() : Optional.of(String.valueOf(from + size)),
                    page.isEmpty() ? 0L : index.size(), false);
        });
        List<List<Object>> pages = new ArrayList<>();
        String cursor = null;
        do {
            IdeaWithVoteSearchResponse response = resource.ideaSearch(PROJECT_ID, IdeaSearch.builder().limit(limit).build(), cursor);
            cursor = response.getCursor();
            pages.add(ImmutableList.of(ids(response.getResults()), cursor != null, Optional.ofNullable(response.getHits())));
        } while (cursor != null);
        return pages;
    }

    @Test
    public void roleIsNotCheckedForEveryPost() throws Exception {
        IdeaResource ideaResource = init(new IdeaResource());
        CommentResource commentResource = init(new CommentResource());
        ImmutableList<String> publicIds = IntStream.range(0, 100).mapToObj(i -> "public-" + i).collect(ImmutableList.toImmutableList());
        publicIds.forEach(id -> add(post(id).build()));
        ImmutableList<String> privateIds = IntStream.range(0, 100).mapToObj(i -> "private-" + i).collect(ImmutableList.toImmutableList());
        privateIds.forEach(id -> add(post(id).visibility(IdeaVisibility.PRIVATE).build()));
        ImmutableList<String> linkingIds = IntStream.range(0, 100).mapToObj(i -> "linking-" + i).collect(ImmutableList.toImmutableList());
        linkingIds.forEach(id -> add(post(id).linkedToPostIds(ImmutableSet.copyOf(privateIds)).build()));

        for (ImmutableList<String> ids : ImmutableList.of(publicIds, privateIds, linkingIds)) {
            int maxChecks = ids == publicIds ? 0 : 2;
            logIn(USER_ID);
            ideaResource.ideaGetAll(PROJECT_ID, new IdeaGetAll(ids));
            verify(securityContext, atMost(maxChecks)).isUserInRole(Role.PROJECT_MODERATOR);

            logIn(USER_ID);
            when(ideaStore.searchIdeas(any(), any(IdeaSearch.class), any(), any(), any()))
                    .thenReturn(new SearchResponse(ids, Optional.empty(), 100L, false));
            ideaResource.ideaSearch(PROJECT_ID, IdeaSearch.builder().build(), null);
            verify(securityContext, atMost(maxChecks + 1)).isUserInRole(Role.PROJECT_MODERATOR);

            logIn(USER_ID);
            when(commentStore.searchComments(any(), any(), anyBoolean(), any())).thenReturn(new SearchCommentsResponse(
                    ids.stream().map(PostVisibilityTest::comment).collect(ImmutableList.toImmutableList()), Optional.empty()));
            commentResource.commentSearch(PROJECT_ID, CommentSearch.builder().filterAuthorId(AUTHOR_ID).build(), null);
            verify(securityContext, atMost(3)).isUserInRole(Role.PROJECT_MODERATOR);
        }
    }

    @Test
    public void writesToMergedPostDoNotRevealUnreadableTarget() throws Exception {
        VoteResource voteResource = init(new VoteResource());
        IdeaResource ideaResource = init(new IdeaResource());
        IdeaVoteUpdate update = new IdeaVoteUpdate(null, VoteOption.UPVOTE, null);
        logIn(USER_ID);
        assertBadRequest("Voting not allowed", () -> voteResource.ideaVoteUpdate(PROJECT_ID, "merged-to-private", update));
        assertBadRequest("Cannot change a merged post", () -> voteResource.ideaVoteUpdate(PROJECT_ID, "merged-to-public", update));
        assertBadRequest("Merging not allowed", () -> ideaResource.ideaMerge(PROJECT_ID, "merged-to-private", "public"));
        assertBadRequest("Merging not allowed", () -> ideaResource.ideaMerge(PROJECT_ID, "public", "merged-to-private"));
        logIn(USER_ID, Role.PROJECT_MODERATOR);
        assertBadRequest("Cannot change a merged post", () -> voteResource.ideaVoteUpdate(PROJECT_ID, "merged-to-private", update));
        verify(ideaStore, never()).voteIdea(any(), any(), any(), any());
    }

    private static void assertBadRequest(String message, ThrowingRunnable call) {
        ApiException ex = assertThrows(ApiException.class, call);
        assertEquals(Response.Status.BAD_REQUEST, ex.getStatus());
        assertEquals(Optional.of(message), ex.getUserFacingMessageOpt());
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
        when(commentStore.getCommentsForPost(any(), any(), any(), any(), any(), any())).thenReturn(ImmutableSet.of());

        for (IdeaCommentSearch search : ImmutableList.of(
                new IdeaCommentSearch(null, null),
                new IdeaCommentSearch(null, ImmutableList.of("comment")))) {
            assertEquals(ImmutableList.of("linked"), resource.ideaCommentSearch(PROJECT_ID, "public", search).getResults().stream()
                    .map(CommentWithVote::getCommentId).collect(Collectors.toList()));
        }
        // Merged posts are not replies to a comment
        assertEquals(ImmutableList.of(), resource.ideaCommentSearch(PROJECT_ID, "public", new IdeaCommentSearch("comment", null)).getResults());
        verify(commentStore, never()).getCommentsForPost(any(), any(), eq(ideas.get("public").getMergedPostIds()), any(), any(), any());

        logIn(USER_ID, Role.PROJECT_MODERATOR);
        assertEquals(ImmutableList.of("private", "hidden", "linked"), resource.ideaCommentSearch(PROJECT_ID, "public", new IdeaCommentSearch(null, null)).getResults().stream()
                .map(CommentWithVote::getCommentId).collect(Collectors.toList()));
        verify(commentStore).getCommentsForPost(any(), any(), eq(ideas.get("public").getMergedPostIds()), any(), any(), any());
    }

    @Test
    public void commentsWrittenAfterMergeFollowParent() throws Exception {
        CommentResource resource = init(new CommentResource());
        when(commentStore.getCommentsForPost(any(), any(), any(), any(), any(), any())).thenReturn(ImmutableSet.of());
        IdeaCommentSearch search = new IdeaCommentSearch(null, null);
        for (String ideaId : ImmutableList.of("merged-to-private", "merged-to-public")) {
            Instant mergedAt = ideas.get(ideaId).getMergedToPostTime();
            CommentModel before = comment(ideaId).toBuilder().created(mergedAt.minusSeconds(1)).build();
            CommentModel after = comment(ideaId).toBuilder().created(mergedAt.plusSeconds(1)).build();
            when(commentStore.searchComments(any(), any(), anyBoolean(), any())).thenReturn(new SearchCommentsResponse(ImmutableList.of(before, after), Optional.empty()));
            boolean isReadable = "merged-to-public".equals(ideaId);

            logIn(USER_ID);
            resource.ideaCommentSearch(PROJECT_ID, ideaId, search);
            verify(commentStore).getCommentsForPost(any(), eq(ideaId), any(), any(), any(), eq(isReadable ? Optional.empty() : Optional.of(mergedAt)));
            assertEquals(isReadable ? 2 : 1, resource.commentSearch(PROJECT_ID, CommentSearch.builder().filterAuthorId(AUTHOR_ID).build(), null).getResults().size());
            assertVoteOnComment(before, true);
            assertVoteOnComment(after, isReadable);

            logIn(USER_ID, Role.PROJECT_MODERATOR);
            clearInvocations(commentStore);
            resource.ideaCommentSearch(PROJECT_ID, ideaId, search);
            verify(commentStore).getCommentsForPost(any(), eq(ideaId), any(), any(), any(), eq(Optional.empty()));
            assertEquals(2, resource.commentSearch(PROJECT_ID, CommentSearch.builder().filterAuthorId(AUTHOR_ID).build(), null).getResults().size());
            assertVoteOnComment(after, true);
        }
    }

    private void assertVoteOnComment(CommentModel comment, boolean isAllowed) throws Exception {
        VoteResource resource = init(new VoteResource());
        clearInvocations(commentStore);
        when(commentStore.getComment(PROJECT_ID, comment.getIdeaId(), comment.getCommentId())).thenReturn(Optional.of(comment));
        when(commentStore.voteComment(any(), any(), any(), any(), any())).thenReturn(new CommentStore.CommentAndIndexingFuture<>(comment, null));
        ThrowingRunnable vote = () -> resource.commentVoteUpdate(PROJECT_ID, comment.getIdeaId(), comment.getCommentId(), new CommentVoteUpdate(VoteOption.UPVOTE));
        if (isAllowed) {
            try {
                vote.run();
            } catch (Throwable th) {
                throw new AssertionError(th);
            }
        } else {
            assertNotFound(vote);
            verify(commentStore, never()).voteComment(any(), any(), any(), any(), any());
        }
    }

    @Test
    public void adminNotesAreShownToModeratorsOnly() throws Exception {
        add(post("noted").adminNotes("note").build());
        for (String userId : new String[]{null, USER_ID, AUTHOR_ID}) {
            logIn(userId);
            assertAdminNotes(null);
        }
        logIn(USER_ID, Role.PROJECT_MODERATOR);
        assertAdminNotes("note");
        // Project admin without a user
        logIn(null, Role.PROJECT_ADMIN);
        assertAdminNotes("note");
    }

    private void assertAdminNotes(String expected) throws Exception {
        IdeaResource resource = init(new IdeaResource());
        when(ideaStore.searchIdeas(any(), any(IdeaSearch.class), any(), any(), any()))
                .thenReturn(new SearchResponse(ImmutableList.of("noted"), Optional.empty(), 1L, false));
        assertEquals(expected, resource.ideaGet(PROJECT_ID, "noted").getAdminNotes());
        assertEquals(expected, resource.ideaGetAll(PROJECT_ID, new IdeaGetAll(ImmutableList.of("noted"))).getResults().get(0).getAdminNotes());
        assertEquals(expected, resource.ideaSearch(PROJECT_ID, IdeaSearch.builder().build(), null).getResults().get(0).getAdminNotes());
        if (securityContext.getUserPrincipal() instanceof ExtendedSecurityContext.ExtendedPrincipal
                && ((ExtendedSecurityContext.ExtendedPrincipal) securityContext.getUserPrincipal()).getAuthenticatedUserSessionOpt().isPresent()) {
            VoteResource voteResource = init(new VoteResource());
            inject(voteResource, "billing", mock(Billing.class));
            inject(voteResource, "webhookService", mock(WebhookService.class));
            assertEquals(expected, voteResource.ideaVoteUpdate(PROJECT_ID, "noted", new IdeaVoteUpdate(null, null, null)).getIdea().getAdminNotes());
        }
    }

    @Test
    public void ownPostSupportIsShownWithoutBloom() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        logIn(AUTHOR_ID);
        when(voteStore.fundSearch(eq(PROJECT_ID), eq(AUTHOR_ID), any())).thenReturn(ImmutableMap.of(
                "public", new VoteStore.FundModel(AUTHOR_ID, PROJECT_ID, "public", 200L)));
        when(ideaStore.searchIdeas(any(), any(IdeaSearch.class), any(), any(), any()))
                .thenReturn(new SearchResponse(ImmutableList.of("public"), Optional.empty(), 1L, false));
        assertEquals(Long.valueOf(200L), resource.ideaSearch(PROJECT_ID, IdeaSearch.builder().fundedByMeAndActive(true).build(), null)
                .getResults().get(0).getVote().getFundAmount());
    }

    /** Until recently the id of a comment was made from its content */
    @Test
    public void deletedCommentsAreFoundWithoutRevealingTheirContent() throws Exception {
        String deletedId = "call-jane-roe-at-5550134-x7k";
        String githubId = "github-123";
        CommentModel deleted = comment("public").toBuilder().commentId(deletedId).parentCommentIds(ImmutableList.of()).level(0)
                .content(null).authorUserId(null).authorName(null).build();
        CommentModel deletedOnGithub = deleted.toBuilder().commentId(githubId).build();
        CommentModel reply = comment("public").toBuilder().commentId("reply-abc").parentCommentIds(ImmutableList.of(deletedId)).level(1).build();
        CommentModel replyToReply = comment("public").toBuilder().commentId("nested-abc").parentCommentIds(ImmutableList.of(deletedId, "reply-abc")).level(2).build();
        when(commentStore.getCommentsForPost(any(), any(), any(), any(), any(), any())).thenReturn(ImmutableSet.of(deleted, deletedOnGithub, reply, replyToReply));
        when(commentStore.getComments(PROJECT_ID, "public", ImmutableSet.of(deletedId))).thenReturn(ImmutableMap.of(deletedId, deleted));
        CommentResource resource = init(new CommentResource());

        List<CommentWithVote> comments = ownComments(resource, new IdeaCommentSearch(null, null));
        String presentedId = comments.get(0).getCommentId();
        assertTrue(presentedId, presentedId.startsWith("deleted-") && !presentedId.contains("jane"));
        assertEquals(ImmutableList.of(presentedId, githubId, "reply-abc", "nested-abc"), comments.stream().map(CommentWithVote::getCommentId).collect(Collectors.toList()));
        assertEquals(presentedId, comments.get(2).getParentCommentId());
        assertEquals("reply-abc", comments.get(3).getParentCommentId());

        // Presented id can be used to load more
        comments = ownComments(resource, new IdeaCommentSearch(presentedId, ImmutableList.of(presentedId, "reply-abc", "deleted-my-comment-abc")));
        verify(commentStore).getCommentsForPost(any(), any(), any(), eq(Optional.of(deletedId)), eq(ImmutableSet.of(deletedId, "reply-abc", "deleted-my-comment-abc")), any());
        assertEquals(presentedId, comments.get(2).getParentCommentId());

        // Page opened before the comment was deleted
        comments = ownComments(resource, new IdeaCommentSearch(deletedId, null));
        assertEquals(deletedId, comments.get(0).getCommentId());
        assertEquals(deletedId, comments.get(2).getParentCommentId());

        when(commentStore.searchComments(any(), any(), anyBoolean(), any())).thenReturn(new CommentStore.SearchCommentsResponse(ImmutableList.of(reply), Optional.empty()));
        assertEquals(presentedId, resource.commentSearch(PROJECT_ID, CommentSearch.builder().filterAuthorId(AUTHOR_ID).build(), null).getResults().get(0).getParentCommentId());
        logIn(USER_ID);
        when(commentStore.voteComment(any(), any(), any(), any(), any())).thenReturn(new CommentStore.CommentAndIndexingFuture<>(reply, null));
        assertEquals(presentedId, init(new VoteResource()).commentVoteUpdate(PROJECT_ID, "public", "reply-abc", new CommentVoteUpdate(VoteOption.UPVOTE)).getComment().getParentCommentId());
        when(commentStore.updateComment(any(), any(), any(), any(), any(), any())).thenReturn(new CommentStore.CommentAndIndexingFuture<>(reply, null));
        inject(resource, "slackStore", mock(SlackStore.class));
        assertEquals(presentedId, resource.commentUpdate(PROJECT_ID, "public", "reply-abc", new CommentUpdate("edited")).getParentCommentId());
        // Admins find the comment as it is stored
        assertEquals(deletedId, resource.commentSearchAdmin(PROJECT_ID, CommentSearchAdmin.builder().build(), null).getResults().get(0).getParentCommentId());
    }

    /** Without comments representing merged posts */
    private List<CommentWithVote> ownComments(CommentResource resource, IdeaCommentSearch search) {
        return resource.ideaCommentSearch(PROJECT_ID, "public", search).getResults().stream()
                .filter(comment -> comment.getMergedPostId() == null)
                .collect(Collectors.toList());
    }

    @Test
    public void ideaCommentSearchWithManyMergedPosts() throws Exception {
        CommentResource resource = init(new CommentResource());
        when(commentStore.getCommentsForPost(any(), any(), any(), any(), any(), any())).thenReturn(ImmutableSet.of());
        ImmutableSet<String> mergedPostIds = IntStream.range(0, 250).mapToObj(i -> "merged-" + i).collect(ImmutableSet.toImmutableSet());
        mergedPostIds.forEach(id -> add(post(id).build()));
        add(post("popular").mergedPostIds(mergedPostIds).build());
        resource.ideaCommentSearch(PROJECT_ID, "popular", new IdeaCommentSearch(null, null));
        verify(commentStore).getCommentsForPost(any(), any(), eq(mergedPostIds), any(), any(), any());
    }

    @Test
    public void commentsOfUnreadablePosts() throws Exception {
        CommentResource resource = init(new CommentResource());
        when(commentStore.getCommentsForPost(any(), any(), any(), any(), any(), any())).thenReturn(ImmutableSet.of());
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

    @Test
    public void authorCannotDeleteMergedPosts() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        inject(resource, "billing", mock(Billing.class));
        logIn(AUTHOR_ID);
        add(post("merged").mergedToPostId("parent").build());
        add(post("parent").mergedPostIds(ImmutableSet.of("merged", "missing")).build());
        for (String ideaId : ImmutableList.of("merged", "parent")) {
            assertEquals(Response.Status.BAD_REQUEST, assertThrows(ApiException.class, () -> resource.ideaDelete(PROJECT_ID, ideaId)).getStatus());
        }
        verify(ideaStore, never()).markImportedIdeasDeleted(any(), any());
        verify(ideaStore, never()).deleteIdea(any(), any(), anyBoolean());
        verify(commentStore, never()).deleteCommentsForIdea(any(), any());

        // Merged post no longer exists
        ideas.remove("merged");
        resource.ideaDelete(PROJECT_ID, "parent");
        verify(ideaStore).deleteIdea(PROJECT_ID, "parent", false);
        verify(commentStore).deleteCommentsForIdea(PROJECT_ID, "parent");
    }

    @Test
    public void supportMovedByMergeIsShown() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        // Bloom filter of this user is empty
        logIn(USER_ID);
        when(voteStore.fundSearch(PROJECT_ID, USER_ID, ImmutableSet.of("public"))).thenReturn(ImmutableMap.of(
                "public", new VoteStore.FundModel(USER_ID, PROJECT_ID, "public", 500L)));
        assertEquals(Long.valueOf(500L), resource.ideaGet(PROJECT_ID, "public").getVote().getFundAmount());
        assertEquals(Long.valueOf(500L), resource.ideaGetAll(PROJECT_ID, new IdeaGetAll(ImmutableList.of("public", "linked")))
                .getResults().get(0).getVote().getFundAmount());
    }

    @Test
    public void ownVotesIncludeSupportMovedByMerge() throws Exception {
        VoteResource resource = init(new VoteResource());
        // Bloom filter of this user is empty
        logIn(USER_ID);
        ImmutableSet<String> ideaIds = IntStream.range(0, 150).mapToObj(i -> "post" + i).collect(ImmutableSet.toImmutableSet());
        when(voteStore.voteSearch(eq(PROJECT_ID), eq(USER_ID), any())).thenAnswer(i -> own(i.getArgument(2),
                new VoteStore.VoteModel(USER_ID, PROJECT_ID, "post149", 1)));
        when(voteStore.expressSearch(eq(PROJECT_ID), eq(USER_ID), any())).thenAnswer(i -> own(i.getArgument(2),
                new VoteStore.ExpressModel(USER_ID, PROJECT_ID, "post149", ImmutableSet.of("a"))));
        when(voteStore.fundSearch(eq(PROJECT_ID), eq(USER_ID), any())).thenAnswer(i -> own(i.getArgument(2),
                new VoteStore.FundModel(USER_ID, PROJECT_ID, "post149", 500L)));
        IdeaVoteGetOwnResponse response = resource.ideaVoteGetOwn(PROJECT_ID, ideaIds.asList(), ImmutableList.of());
        assertEquals(ImmutableMap.of("post149", VoteOption.UPVOTE), response.getVotesByIdeaId());
        assertEquals(ImmutableMap.of("post149", ImmutableList.of("a")), response.getExpressionByIdeaId());
        assertEquals(ImmutableMap.of("post149", 500L), response.getFundAmountByIdeaId());
    }

    private static <T> ImmutableMap<String, T> own(ImmutableSet<String> ideaIds, T model) {
        assertTrue("Exceeds batch size", ideaIds.size() <= 100);
        return ideaIds.contains("post149") ? ImmutableMap.of("post149", model) : ImmutableMap.of();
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

    private static ServerSecret serverSecret() {
        ServerSecret serverSecret = mock(ServerSecret.class);
        when(serverSecret.encryptStringDeterministic(any())).thenAnswer(i -> BaseEncoding.base64().encode(("secret:" + i.getArgument(0)).getBytes(Charsets.UTF_8)));
        when(serverSecret.decryptString(any())).thenAnswer(i -> {
            String plainText = new String(BaseEncoding.base64().decode(i.getArgument(0)), Charsets.UTF_8);
            if (!plainText.startsWith("secret:")) throw new ApiException(Response.Status.BAD_REQUEST, "Invalid cursor");
            return plainText.substring("secret:".length());
        });
        return serverSecret;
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
        when(resource.sanitizer.forList()).thenReturn(resource.sanitizer);
        when(resource.sanitizer.content(any())).thenAnswer(i -> i.getArgument(0));
        when(resource.sanitizer.content(any(), anyLong())).thenAnswer(i -> i.getArgument(0));
        DynamoElasticCommentStore.Config configCommentStore = mock(DynamoElasticCommentStore.Config.class);
        when(configCommentStore.searchInitialFetchMax()).thenReturn(20);
        when(configCommentStore.searchSubsequentFetchMax()).thenReturn(50);
        inject(resource, "configCommentStore", configCommentStore);
        inject(resource, "ideaStore", ideaStore);
        inject(resource, "commentStore", commentStore);
        inject(resource, "deletedCommentIds", new DeletedCommentIds(commentStore, serverSecret()));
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
