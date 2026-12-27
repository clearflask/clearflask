// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.AuthorUpdater;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.DraftStore;
import com.smotana.clearflask.store.GitLabStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.store.JiraStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.SlackStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.VoteStore;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.util.DeletedCommentIds;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import javax.annotation.security.RolesAllowed;
import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Limits on what users can write into a project, and bulk deletion. */
public class ContentIntegrityTest {

    private static final String PROJECT_ID = "project";
    private static final String USER_ID = "user";
    private static final String IDEA_ID = "idea";

    private final Map<Class<?>, Object> mocks = new HashMap<>();
    private IdeaStore ideaStore;
    private CommentStore commentStore;
    private UserStore userStore;
    private VoteStore voteStore;
    private ProjectStore.Project project;
    private ExtendedSecurityContext securityContext;

    @Before
    public void setup() {
        ideaStore = mockFor(IdeaStore.class);
        commentStore = mockFor(CommentStore.class);
        userStore = mockFor(UserStore.class);
        voteStore = mockFor(VoteStore.class);
        mocks.put(DeletedCommentIds.class, new DeletedCommentIds(commentStore, mock(ServerSecret.class)));
        ProjectStore projectStore = mockFor(ProjectStore.class);
        mockFor(Billing.class);
        mockFor(NotificationService.class);
        mockFor(AuthorUpdater.class);
        securityContext = mock(ExtendedSecurityContext.class);

        ExtendedSecurityContext.ExtendedPrincipal principal = mock(ExtendedSecurityContext.ExtendedPrincipal.class);
        UserStore.UserSession session = mock(UserStore.UserSession.class);
        when(securityContext.getUserPrincipal()).thenReturn(principal);
        when(principal.getAuthenticatedUserSessionOpt()).thenReturn(Optional.of(session));
        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.of("account"));
        when(session.getUserId()).thenReturn(USER_ID);

        project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        when(projectStore.getProject(anyString(), anyBoolean())).thenReturn(Optional.of(project));
        when(project.isExpressingAllowed(anyString(), any())).thenReturn(true);
        when(project.isFundingAllowed(anyString(), any())).thenReturn(true);
        when(project.getCategory(anyString())).thenReturn(Optional.empty());
        when(project.getStatus(anyString(), anyString())).thenReturn(Optional.empty());
        category("open", true, true, null);
        category("closed", false, false, ImmutableList.of(new Expression("custom text", "custom text", 1d)));

        UserStore.UserModel user = MockModelUtil.getRandomUser().toBuilder().projectId(PROJECT_ID).userId(USER_ID).build();
        when(userStore.getUser(anyString(), anyString())).thenReturn(Optional.of(user));
        when(ideaStore.genIdeaId(anyString())).thenReturn("new-idea");
        when(ideaStore.createIdea(any())).thenReturn(Futures.immediateFuture(null));
        when(ideaStore.updateIdeaByAuthor(anyString(), anyString(), any(IdeaUpdate.class), any())).thenReturn(new IdeaStore.IdeaAndIndexingFuture(idea("open", null), null));
        when(ideaStore.updateIdea(anyString(), anyString(), any(), any())).thenReturn(new IdeaStore.IdeaAndIndexingFuture(idea("open", null), null));
        when(commentStore.genCommentId()).thenReturn("new-comment");
        when(commentStore.createCommentAndUpvote(any())).thenAnswer(i -> new CommentStore.CommentAndIndexingFuture<>(i.getArgument(0), null));
        when(voteStore.expressSearch(anyString(), anyString(), any())).thenReturn(ImmutableMap.of());
        givenIdea("open", null);
    }

    // ---- Bulk delete

    @Test(timeout = 10_000L)
    public void ideaDeleteBulkAdmin_deletesAllMatches() throws Exception {
        for (int count : new int[]{0, 1, 25, 26, 60}) {
            assertEquals(ids(count), deleteIdeas(count, IdeaSearchAdmin.builder().build()));
        }
    }

    @Test(timeout = 10_000L)
    public void ideaDeleteBulkAdmin_limitIsMaximumDeleted() throws Exception {
        assertEquals(ids(3), deleteIdeas(60, IdeaSearchAdmin.builder().limit(3L).build()));
        assertEquals(ids(30), deleteIdeas(60, IdeaSearchAdmin.builder().limit(30L).build()));
        assertEquals(ids(2), deleteIdeas(2, IdeaSearchAdmin.builder().limit(50L).build()));
    }

    @Test(timeout = 10_000L)
    public void userDeleteBulkAdmin_deletesAllMatches() throws Exception {
        for (int count : new int[]{0, 1, 25, 26, 60}) {
            clearInvocations(userStore);
            doAnswer(i -> {
                int offset = i.<Optional<String>>getArgument(3).map(Integer::parseInt).orElse(0);
                ImmutableList<String> page = page(count, offset);
                return new UserStore.SearchUsersResponse(page, nextCursor(page, offset), count, false);
            }).when(userStore).searchUsers(anyString(), any(), anyBoolean(), any(), any());
            init(new UserResource()).userDeleteBulkAdmin(PROJECT_ID, UserSearchAdmin.builder().build());
            assertEquals(ids(count), captureBatches(captor -> verify(userStore, atLeast(0)).deleteUsers(eq(PROJECT_ID), captor.capture())));
        }
    }

    private List<String> deleteIdeas(int count, IdeaSearchAdmin search) throws Exception {
        clearInvocations(ideaStore);
        when(ideaStore.searchIdeas(anyString(), any(IdeaSearchAdmin.class), anyBoolean(), any())).thenAnswer(i -> {
            int offset = i.<Optional<String>>getArgument(3).map(Integer::parseInt).orElse(0);
            ImmutableList<String> page = page(count, offset);
            return new IdeaStore.SearchResponse(page, nextCursor(page, offset), count, false);
        });
        init(new IdeaResource()).ideaDeleteBulkAdmin(PROJECT_ID, search);
        return captureBatches(captor -> verify(ideaStore, atLeast(0)).deleteIdeas(eq(PROJECT_ID), captor.capture()));
    }

    @SuppressWarnings("unchecked")
    private static List<String> captureBatches(Consumer<ArgumentCaptor<ImmutableCollection<String>>> verify) {
        ArgumentCaptor<ImmutableCollection<String>> captor = ArgumentCaptor.forClass(ImmutableCollection.class);
        verify.accept(captor);
        List<String> ids = new ArrayList<>();
        captor.getAllValues().forEach(batch -> {
            assertEquals(true, !batch.isEmpty() && batch.size() <= 25);
            ids.addAll(batch);
        });
        return ids;
    }

    private static List<String> ids(int count) {
        return IntStream.range(0, count).mapToObj(i -> "id" + i).collect(Collectors.toList());
    }

    private static ImmutableList<String> page(int count, int offset) {
        return ImmutableList.copyOf(ids(count).subList(Math.min(offset, count), Math.min(offset + 25, count)));
    }

    private static Optional<String> nextCursor(List<String> page, int offset) {
        return page.size() < 25 ? Optional.empty() : Optional.of(String.valueOf(offset + 25));
    }

    // ---- Funding

    @Test
    public void ideaVoteUpdate_fundDiffOutOfRange_nothingApplied() throws Exception {
        VoteResource resource = init(new VoteResource());
        for (long fundDiff : new long[]{Long.MIN_VALUE, Long.MIN_VALUE + 1, Long.MAX_VALUE, AbstractResource.CREDIT_AMOUNT_MAX + 1, -AbstractResource.CREDIT_AMOUNT_MAX - 1}) {
            assertStatus(Response.Status.BAD_REQUEST, () -> resource.ideaVoteUpdate(PROJECT_ID, IDEA_ID, IdeaVoteUpdate.builder()
                    .vote(VoteOption.UPVOTE).fundDiff(fundDiff).build()));
        }
        assertNothingVoted();
    }

    @Test
    public void adminCreditAdjustmentOutOfRange_nothingApplied() throws Exception {
        UserResource userResource = init(new UserResource());
        assertStatus(Response.Status.BAD_REQUEST, () -> userResource.userUpdateAdmin(PROJECT_ID, USER_ID, UserUpdateAdmin.builder()
                .transactionCreate(new TransactionCreateAdmin(Long.MIN_VALUE, null)).build()));
        CreditResource creditResource = init(new CreditResource());
        assertStatus(Response.Status.BAD_REQUEST, () -> creditResource.creditIncome(PROJECT_ID, CreditIncome.builder()
                .transactionId("id").guid("guid").amount(Long.MIN_VALUE).build()));
        verifyNoInteractions(voteStore);
    }

    // ---- Expressions

    @Test
    public void ideaVoteUpdate_textExpression_nothingApplied() throws Exception {
        for (IdeaVoteUpdateExpressions.ActionEnum action : new IdeaVoteUpdateExpressions.ActionEnum[]{
                IdeaVoteUpdateExpressions.ActionEnum.SET, IdeaVoteUpdateExpressions.ActionEnum.ADD}) {
            for (String expression : new String[]{null, "", "text", "1", "!!1", "👀 text", "текст", Strings.repeat("👀", 17)}) {
                assertStatus(Response.Status.BAD_REQUEST, () -> express(action, expression));
            }
        }
        assertNothingVoted();
    }

    @Test
    public void ideaVoteUpdate_emojiExpressionAllowed() throws Exception {
        for (String expression : new String[]{
                "👀", "❤️", "ℹ️", "Ⓜ️", "㊗️", "©️", "1️⃣", "#️⃣", "🇲🇳", "👍🏿",
                "👩🏿‍❤️‍💋‍👨🏿", "👨‍👩‍👧‍👦", "🏴󠁧󠁢󠁥󠁮󠁧󠁿"}) {
            assertAllowed(() -> express(IdeaVoteUpdateExpressions.ActionEnum.ADD, expression));
            verify(ideaStore).expressIdeaAdd(eq(PROJECT_ID), eq(IDEA_ID), eq(USER_ID), any(), eq(expression));
        }
        // Text from the past can still be removed
        assertAllowed(() -> express(IdeaVoteUpdateExpressions.ActionEnum.REMOVE, "text"));
        verify(ideaStore).expressIdeaRemove(eq(PROJECT_ID), eq(IDEA_ID), eq(USER_ID), any(), eq("text"));
        // Configured by admin
        givenIdea("closed", null);
        assertAllowed(() -> express(IdeaVoteUpdateExpressions.ActionEnum.ADD, "custom text"));
        verify(ideaStore).expressIdeaAdd(eq(PROJECT_ID), eq(IDEA_ID), eq(USER_ID), any(), eq("custom text"));
    }

    @Test
    public void ideaVoteUpdate_tooManyExpressions() throws Exception {
        ImmutableMap.Builder<String, Long> expressions = ImmutableMap.builder();
        IntStream.range(0, IdeaStore.EXPRESSIONS_PER_IDEA_MAX).forEach(i -> expressions.put("e" + i, 1L));
        IdeaModel full = idea("open", null).toBuilder().expressions(expressions.put("👍", 1L).put("👎", 0L).build()).build();
        when(ideaStore.getIdea(PROJECT_ID, IDEA_ID)).thenReturn(Optional.of(full));
        assertStatus(Response.Status.BAD_REQUEST, () -> express(IdeaVoteUpdateExpressions.ActionEnum.ADD, "👀"));
        assertNothingVoted();
        assertAllowed(() -> express(IdeaVoteUpdateExpressions.ActionEnum.ADD, "👍"));
        verify(ideaStore).expressIdeaAdd(anyString(), anyString(), anyString(), any(), eq("👍"));
    }

    @Test
    public void ideaVoteUpdate_tooManyExpressionsByUser() throws Exception {
        ImmutableSet<String> own = IntStream.range(0, IdeaStore.EXPRESSIONS_PER_USER_MAX)
                .mapToObj(i -> new String(Character.toChars(0x1F300 + i))).collect(ImmutableSet.toImmutableSet());
        when(voteStore.expressSearch(PROJECT_ID, USER_ID, ImmutableSet.of(IDEA_ID))).thenReturn(ImmutableMap.of(
                IDEA_ID, new VoteStore.ExpressModel(USER_ID, PROJECT_ID, IDEA_ID, own)));
        assertStatus(Response.Status.BAD_REQUEST, () -> express(IdeaVoteUpdateExpressions.ActionEnum.ADD, "👀"));
        assertNothingVoted();
        String existing = own.iterator().next();
        assertAllowed(() -> express(IdeaVoteUpdateExpressions.ActionEnum.ADD, existing));
        verify(ideaStore).expressIdeaAdd(anyString(), anyString(), anyString(), any(), eq(existing));
        // Replaces all of the previous ones
        assertAllowed(() -> express(IdeaVoteUpdateExpressions.ActionEnum.SET, "👀"));
        verify(ideaStore).expressIdeaSet(anyString(), anyString(), anyString(), any(), eq(Optional.of("👀")));
    }

    private void express(IdeaVoteUpdateExpressions.ActionEnum action, String expression) {
        init(new VoteResource()).ideaVoteUpdate(PROJECT_ID, IDEA_ID, IdeaVoteUpdate.builder()
                .expressions(new IdeaVoteUpdateExpressions(action, expression)).build());
    }

    private void assertNothingVoted() {
        verify(ideaStore, never()).voteIdea(anyString(), anyString(), anyString(), any());
        verify(ideaStore, never()).expressIdeaSet(anyString(), anyString(), anyString(), any(), any());
        verify(ideaStore, never()).expressIdeaAdd(anyString(), anyString(), anyString(), any(), anyString());
        verify(ideaStore, never()).fundIdea(anyString(), anyString(), anyString(), anyLong(), any(), any());
    }

    // ---- Post creation

    @Test
    public void ideaCreate_onlyInUserCreatableCategories() throws Exception {
        assertStatus(Response.Status.FORBIDDEN, () -> createIdea("closed"));
        assertStatus(Response.Status.BAD_REQUEST, () -> createIdea("missing"));
        verify(ideaStore, never()).createIdea(any());
        createIdea("open", "tag1");
        verify(ideaStore).createIdea(any());
        givenModerator();
        createIdea("closed");
        verify(ideaStore, times(2)).createIdea(any());
    }

    @Test
    public void ideaCreate_unknownTags() throws Exception {
        assertStatus(Response.Status.BAD_REQUEST, () -> createIdea("open", "tag1", "unknown"));
        assertStatus(Response.Status.BAD_REQUEST, () -> init(new IdeaResource()).ideaCreateAdmin(PROJECT_ID, IdeaCreateAdmin.builder()
                .authorUserId(USER_ID).title("title").categoryId("open").tagIds(ImmutableList.of("unknown")).build(), null));
        verify(ideaStore, never()).createIdea(any());
    }

    @Test
    public void ideaUpdateAdmin_keepsDeletedTagsButRejectsNewUnknownTags() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.ideaUpdateAdmin(PROJECT_ID, IDEA_ID, IdeaUpdateAdmin.builder()
                .suppressNotifications(true).tagIds(ImmutableList.of("unknown")).build()));
        verify(ideaStore, never()).updateIdea(anyString(), anyString(), any(), any());
        resource.ideaUpdateAdmin(PROJECT_ID, IDEA_ID, IdeaUpdateAdmin.builder()
                .suppressNotifications(true).tagIds(ImmutableList.of("deleted-tag", "tag1")).build());
        verify(ideaStore).updateIdea(anyString(), anyString(), any(), any());
    }

    @Test
    public void adminPostFields_sizeIsLimited() throws Exception {
        mocks.put(Sanitizer.class, new Sanitizer());
        IdeaResource resource = init(new IdeaResource());
        IdeaCreateAdmin valid = IdeaCreateAdmin.builder()
                .authorUserId(USER_ID).title("title").categoryId("open").tagIds(ImmutableList.of()).build();
        for (IdeaCreateAdmin create : ImmutableList.of(
                valid.toBuilder().response("'".repeat(10_001)).build(),
                valid.toBuilder().coverImg("c".repeat(4_097)).build(),
                valid.toBuilder().statusId("s".repeat(256)).build(),
                valid.toBuilder().tagIds(ids(201)).build(),
                valid.toBuilder().linkedFromPostIds(Collections.nCopies(51, "post")).build())) {
            assertStatus(Response.Status.BAD_REQUEST, () -> resource.ideaCreateAdmin(PROJECT_ID, create, null));
            assertStatus(Response.Status.BAD_REQUEST, () -> resource.ideaDraftCreateAdmin(PROJECT_ID, create));
            assertStatus(Response.Status.BAD_REQUEST, () -> resource.ideaDraftUpdateAdmin(PROJECT_ID, "draft", create));
        }
        for (IdeaUpdateAdmin update : ImmutableList.of(
                IdeaUpdateAdmin.builder().response("'".repeat(10_001)).build(),
                IdeaUpdateAdmin.builder().description("'".repeat(60_001)).build(),
                IdeaUpdateAdmin.builder().coverImg("c".repeat(4_097)).build(),
                IdeaUpdateAdmin.builder().statusId("s".repeat(256)).build(),
                IdeaUpdateAdmin.builder().tagIds(ids(201)).build())) {
            assertStatus(Response.Status.BAD_REQUEST, () -> resource.ideaUpdateAdmin(PROJECT_ID, IDEA_ID, update));
        }
        assertStatus(Response.Status.BAD_REQUEST, () -> createIdea("open", Collections.nCopies(201, "tag1").toArray(String[]::new)));
        verify(ideaStore, never()).createIdea(any());
        verify(ideaStore, never()).updateIdea(anyString(), anyString(), any(), any());
    }

    @Test
    public void contentIsStoredAsReturnedBySanitizer() throws Exception {
        Sanitizer sanitizer = mockFor(Sanitizer.class);
        when(sanitizer.content(any())).thenAnswer(i -> i.getArgument(0) == null ? null : i.getArgument(0) + "-stored");
        when(sanitizer.content(any(), anyLong())).thenAnswer(i -> i.getArgument(0) == null ? null : i.getArgument(0) + "-stored");
        when(sanitizer.signCoverImg(any(), any())).thenReturn(Optional.empty());
        DraftStore draftStore = mockFor(DraftStore.class);
        IdeaResource ideaResource = init(new IdeaResource());
        CommentResource commentResource = init(new CommentResource());
        IdeaCreateAdmin create = IdeaCreateAdmin.builder()
                .authorUserId(USER_ID).title("title").categoryId("open").tagIds(ImmutableList.of())
                .description("d").response("r").build();
        IdeaCreateAdmin stored = create.toBuilder().description("d-stored").response("r-stored").build();

        ideaResource.ideaCreateAdmin(PROJECT_ID, create, null);
        verify(ideaStore).createIdea(argThat(idea -> "d-stored".equals(idea.getDescriptionAsUnsafeHtml()) && "r-stored".equals(idea.getResponseAsUnsafeHtml())));
        ideaResource.ideaCreate(PROJECT_ID, IdeaCreate.builder()
                .authorUserId(USER_ID).title("title").categoryId("open").tagIds(ImmutableList.of()).description("user").build());
        verify(ideaStore).createIdea(argThat(idea -> "user-stored".equals(idea.getDescriptionAsUnsafeHtml())));

        ideaResource.ideaUpdateAdmin(PROJECT_ID, IDEA_ID, IdeaUpdateAdmin.builder().suppressNotifications(true).response("r").build());
        verify(ideaStore).updateIdea(eq(PROJECT_ID), eq(IDEA_ID), eq(IdeaUpdateAdmin.builder().suppressNotifications(true).response("r-stored").build()), any());
        ideaResource.ideaUpdate(PROJECT_ID, IDEA_ID, IdeaUpdate.builder().description("d").build());
        verify(ideaStore).updateIdeaByAuthor(eq(PROJECT_ID), eq(IDEA_ID), eq(IdeaUpdate.builder().description("d-stored").build()), any());

        assertAllowed(() -> ideaResource.ideaDraftCreateAdmin(PROJECT_ID, create));
        verify(draftStore).setDraft(PROJECT_ID, USER_ID, Optional.empty(), stored);
        assertAllowed(() -> ideaResource.ideaDraftUpdateAdmin(PROJECT_ID, "draft", create));
        verify(draftStore).setDraft(PROJECT_ID, USER_ID, Optional.of("draft"), stored);

        assertAllowed(() -> commentResource.commentUpdate(PROJECT_ID, IDEA_ID, "comment", new CommentUpdate("c")));
        verify(commentStore).updateComment(eq(PROJECT_ID), eq(IDEA_ID), eq("comment"), any(), eq(new CommentUpdate("c-stored")), any());
        assertAllowed(() -> commentResource.commentCreateAdmin(PROJECT_ID, IDEA_ID, CommentCreateAdmin.builder().authorUserId(USER_ID).content("c").build()));
        verify(commentStore).createCommentAndUpvote(argThat(comment -> "c-stored".equals(comment.getContentAsUnsafeHtml())));
    }

    @Test
    public void editedContentFollowsWhetherAuthorIsStillModerator() throws Exception {
        IdeaResource ideaResource = init(new IdeaResource());
        CommentResource commentResource = init(new CommentResource());
        for (Boolean isMod : new Boolean[]{true, false, null}) {
            clearInvocations(ideaStore, commentStore);
            UserStore.UserModel user = MockModelUtil.getRandomUser().toBuilder().projectId(PROJECT_ID).userId(USER_ID).isMod(isMod).build();
            when(userStore.getUser(anyString(), anyString())).thenReturn(Optional.of(user));
            ideaResource.ideaUpdate(PROJECT_ID, IDEA_ID, IdeaUpdate.builder().description("d").build());
            verify(ideaStore).updateIdeaByAuthor(any(), any(), any(), eq(Optional.of(isMod == Boolean.TRUE)));
            assertAllowed(() -> commentResource.commentUpdate(PROJECT_ID, IDEA_ID, "comment", new CommentUpdate("c")));
            verify(commentStore).updateComment(any(), any(), any(), any(), any(), eq(Optional.of(isMod == Boolean.TRUE)));
        }
    }

    @Test
    public void adminCreatedContentIsSentToIntegrations() throws Exception {
        JiraStore jiraStore = mockFor(JiraStore.class);
        SlackStore slackStore = mockFor(SlackStore.class);
        GitLabStore gitLabStore = mockFor(GitLabStore.class);
        when(mockFor(Sanitizer.class).content(any())).thenAnswer(i -> i.getArgument(0));
        init(new IdeaResource()).ideaCreateAdmin(PROJECT_ID, IdeaCreateAdmin.builder()
                .authorUserId(USER_ID).title("title").categoryId("open").tagIds(ImmutableList.of()).build(), null);
        verify(jiraStore).cfPostCreatedAsync(any(), any(), any());
        verify(slackStore).cfPostCreatedAsync(any(), any(), any());

        assertAllowed(() -> init(new CommentResource()).commentCreateAdmin(PROJECT_ID, IDEA_ID, CommentCreateAdmin.builder().authorUserId(USER_ID).content("c").build()));
        verify(jiraStore).cfCommentCreatedAsync(any(), any(), any(), any());
        verify(slackStore).cfCommentCreatedAsync(any(), any(), any(), any());
        verify(gitLabStore).cfCommentCreatedAsync(any(), any(), any(), any());
        comment(null);
        verify(gitLabStore, times(2)).cfCommentCreatedAsync(any(), any(), any(), any());

        init(new IdeaResource()).ideaUpdateAdmin(PROJECT_ID, IDEA_ID, IdeaUpdateAdmin.builder().suppressNotifications(true).response("r").build());
        verify(gitLabStore).cfStatusAndOrResponseChangedAsync(any(), any(), eq(false), eq(true));
    }

    @Test
    public void documentedEndpointsAreAllowedWithApiKey() {
        // API key has the role of an admin, but not the one of a project owner
        for (Method method : Stream.of(IdeaResource.class, VoteResource.class).flatMap(c -> Arrays.stream(c.getDeclaredMethods())).collect(Collectors.toList())) {
            if (ImmutableSet.of("ideaLinkAdmin", "ideaUnLinkAdmin", "ideaMergeAdmin", "ideaUnMergeAdmin", "ideaVotersGetAdmin", "ideaVoteUpdateAdmin").contains(method.getName())) {
                RolesAllowed roles = method.getAnnotation(RolesAllowed.class);
                assertTrue(method.getName(), Arrays.stream(roles.value()).anyMatch(role -> role.equals(Role.PROJECT_ADMIN) || role.equals(Role.PROJECT_ADMIN_ACTIVE)));
            }
        }
    }

    @Test
    public void refundIsAllowedUnlessStatusKeepsFunds() throws Exception {
        when(project.isFundingAllowed(anyString(), any())).thenReturn(false);
        when(userStore.updateUserBalance(any(), any(), anyLong(), any())).thenReturn(new UserStore.UserAndIndexingFuture(MockModelUtil.getRandomUser(), null));
        when(ideaStore.fundIdea(any(), any(), any(), anyLong(), any(), any())).thenReturn(new IdeaStore.IdeaTransactionAndIndexingFuture(
                0L, idea("open", null), MockModelUtil.getRandomTransaction(), null));
        VoteResource resource = init(new VoteResource());
        givenIdea("missing", "missing");
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.ideaVoteUpdate(PROJECT_ID, IDEA_ID, IdeaVoteUpdate.builder().fundDiff(5L).build()));
        assertAllowed(() -> resource.ideaVoteUpdate(PROJECT_ID, IDEA_ID, IdeaVoteUpdate.builder().fundDiff(-5L).build()));

        IdeaStatus status = mock(IdeaStatus.class);
        when(status.getDisableFunding()).thenReturn(true);
        when(project.getStatus("open", "completed")).thenReturn(Optional.of(status));
        givenIdea("open", "completed");
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.ideaVoteUpdate(PROJECT_ID, IDEA_ID, IdeaVoteUpdate.builder().fundDiff(-5L).build()));
        verify(ideaStore, times(1)).fundIdea(any(), any(), any(), anyLong(), any(), any());
    }

    @Test
    public void draftWithoutTitleIsAllowed() throws Exception {
        mocks.put(Sanitizer.class, new Sanitizer());
        DraftStore draftStore = mockFor(DraftStore.class);
        assertAllowed(() -> init(new IdeaResource()).ideaDraftUpdateAdmin(PROJECT_ID, "draft", IdeaCreateAdmin.builder()
                .authorUserId(USER_ID).title("").categoryId("open").tagIds(ImmutableList.of()).build()));
        verify(draftStore).setDraft(any(), any(), any(), any());
    }

    @Test
    public void ideaCreateAdmin_linksEachPostOnce() throws Exception {
        init(new IdeaResource()).ideaCreateAdmin(PROJECT_ID, IdeaCreateAdmin.builder()
                .authorUserId(USER_ID).title("title").categoryId("open").tagIds(ImmutableList.of())
                .linkedFromPostIds(ImmutableList.of("a", "b", "a", "", "a")).build(), null);
        verify(ideaStore, times(2)).linkIdeas(anyString(), anyString(), anyString(), anyBoolean(), any());
        verify(ideaStore).linkIdeas(eq(PROJECT_ID), eq("a"), eq("new-idea"), eq(false), any());
        verify(ideaStore).linkIdeas(eq(PROJECT_ID), eq("b"), eq("new-idea"), eq(false), any());
    }

    @Test
    public void unknownStatusIsRejected() throws Exception {
        IdeaResource resource = init(new IdeaResource());
        IdeaCreateAdmin create = IdeaCreateAdmin.builder()
                .authorUserId(USER_ID).title("title").categoryId("open").tagIds(ImmutableList.of()).build();
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.ideaCreateAdmin(PROJECT_ID, create.toBuilder().statusId("unknown").build(), null));
        verify(ideaStore, never()).createIdea(any());
        givenStatus("known", false, false);
        resource.ideaCreateAdmin(PROJECT_ID, create.toBuilder().statusId("known").build(), null);
        verify(ideaStore).createIdea(any());

        givenIdea("open", "deleted-status");
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.ideaUpdateAdmin(PROJECT_ID, IDEA_ID, IdeaUpdateAdmin.builder()
                .suppressNotifications(true).statusId("unknown").build()));
        verify(ideaStore, never()).updateIdea(anyString(), anyString(), any(), any());
        for (String statusId : new String[]{"known", "deleted-status"}) {
            resource.ideaUpdateAdmin(PROJECT_ID, IDEA_ID, IdeaUpdateAdmin.builder()
                    .suppressNotifications(true).statusId(statusId).build());
        }
        verify(ideaStore, times(2)).updateIdea(anyString(), anyString(), any(), any());
    }

    @Test
    public void searchLists_sizeIsLimited() throws Exception {
        mocks.put(Sanitizer.class, new Sanitizer());
        IdeaResource ideaResource = init(new IdeaResource());
        List<String> many = Collections.nCopies(501, "");
        for (IdeaSearch search : ImmutableList.of(
                IdeaSearch.builder().filterCategoryIds(many).build(),
                IdeaSearch.builder().filterStatusIds(many).build(),
                IdeaSearch.builder().filterTagIds(many).build(),
                IdeaSearch.builder().restrictTagIds(many).build(),
                IdeaSearch.builder().filterAuthorId("a".repeat(256)).build())) {
            assertStatus(Response.Status.BAD_REQUEST, () -> ideaResource.ideaSearch(PROJECT_ID, search, null));
        }
        for (IdeaSearchAdmin search : ImmutableList.of(
                IdeaSearchAdmin.builder().filterCategoryIds(many).build(),
                IdeaSearchAdmin.builder().filterStatusIds(many).build(),
                IdeaSearchAdmin.builder().filterTagIds(many).build(),
                IdeaSearchAdmin.builder().restrictTagIds(many).build())) {
            assertStatus(Response.Status.BAD_REQUEST, () -> ideaResource.ideaSearchAdmin(PROJECT_ID, search, null));
            assertStatus(Response.Status.BAD_REQUEST, () -> ideaResource.ideaDeleteBulkAdmin(PROJECT_ID, search));
        }
        assertStatus(Response.Status.BAD_REQUEST, () -> ideaResource.ideaHistogramAdmin(PROJECT_ID, IdeaHistogramSearchAdmin.builder().filterTagIds(many).build()));
        assertStatus(Response.Status.BAD_REQUEST, () -> ideaResource.ideaDraftSearchAdmin(PROJECT_ID, IdeaDraftSearch.builder().filterCategoryIds(many).build(), null));
        assertStatus(Response.Status.BAD_REQUEST, () -> ideaResource.ideaGetAll(PROJECT_ID, new IdeaGetAll(ids(101))));
        verify(ideaStore, never()).getIdeas(any(), any());
        CommentResource commentResource = init(new CommentResource());
        assertStatus(Response.Status.BAD_REQUEST, () -> commentResource.ideaCommentSearch(PROJECT_ID, IDEA_ID, new IdeaCommentSearch(null, ids(5_001))));
        verifyNoInteractions(commentStore);
    }

    private void createIdea(String categoryId, String... tagIds) {
        init(new IdeaResource()).ideaCreate(PROJECT_ID, IdeaCreate.builder()
                .authorUserId(USER_ID).title("title").categoryId(categoryId).tagIds(ImmutableList.copyOf(tagIds)).build());
    }

    // ---- External URL

    @Test
    public void ideaUpdate_externalUrlOnlyByModerators() throws Exception {
        givenStatus("active", false, false);
        givenIdea("open", "active");
        IdeaResource resource = init(new IdeaResource());
        IdeaUpdate update = IdeaUpdate.builder().externalUrl("https://example.com").build();
        assertStatus(Response.Status.FORBIDDEN, () -> resource.ideaUpdate(PROJECT_ID, IDEA_ID, update));
        verify(ideaStore, never()).updateIdeaByAuthor(anyString(), anyString(), any(IdeaUpdate.class), any());
        resource.ideaUpdate(PROJECT_ID, IDEA_ID, IdeaUpdate.builder().title("title").externalUrl("").build());
        givenModerator();
        resource.ideaUpdate(PROJECT_ID, IDEA_ID, update);
        verify(ideaStore, times(2)).updateIdeaByAuthor(anyString(), anyString(), any(IdeaUpdate.class), any());
    }

    @Test
    public void ideaDeleteBulkAdmin_blankSearchText() throws Exception {
        mocks.put(Sanitizer.class, new Sanitizer());
        IdeaResource resource = init(new IdeaResource());
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.ideaDeleteBulkAdmin(PROJECT_ID, IdeaSearchAdmin.builder().searchText(" ").build()));
        verifyNoInteractions(ideaStore);
    }

    // ---- Frozen statuses

    @Test
    public void ideaUpdate_frozenByStatus() throws Exception {
        givenStatus("frozen", true, true);
        givenStatus("active", false, false);
        IdeaResource resource = init(new IdeaResource());
        givenIdea("open", "frozen");
        assertStatus(Response.Status.FORBIDDEN, () -> resource.ideaUpdate(PROJECT_ID, IDEA_ID, IdeaUpdate.builder().title("title").build()));
        verify(ideaStore, never()).updateIdeaByAuthor(anyString(), anyString(), any(IdeaUpdate.class), any());
        givenIdea("open", "active");
        resource.ideaUpdate(PROJECT_ID, IDEA_ID, IdeaUpdate.builder().title("title").build());
        givenIdea("missing", "missing");
        resource.ideaUpdate(PROJECT_ID, IDEA_ID, IdeaUpdate.builder().title("title").build());
        givenIdea("open", "frozen");
        givenModerator();
        resource.ideaUpdate(PROJECT_ID, IDEA_ID, IdeaUpdate.builder().title("title").build());
        verify(ideaStore, times(3)).updateIdeaByAuthor(anyString(), anyString(), any(IdeaUpdate.class), any());
    }

    @Test
    public void commentCreate_frozenByStatusOrCategory() throws Exception {
        givenStatus("frozen", true, true);
        givenIdea("open", "frozen");
        assertStatus(Response.Status.FORBIDDEN, () -> comment(null));
        givenIdea("closed", null);
        assertStatus(Response.Status.FORBIDDEN, () -> comment(null));
        verify(commentStore, never()).createCommentAndUpvote(any());
        givenModerator();
        comment(null);
        verify(commentStore).createCommentAndUpvote(any());
    }

    @Test
    public void commentCreate_mergedPostFollowsParent() throws Exception {
        givenStatus("frozen", true, true);
        // Merged post is open, parent is frozen, regardless of which ids are sent
        givenMergedIdea("open", null);
        when(ideaStore.getIdea(PROJECT_ID, "unrelated")).thenReturn(Optional.of(idea("open", null)));
        for (String[] ids : new String[][]{{IDEA_ID, "merged"}, {"merged", null}, {"merged", "merged"}, {"missing", "merged"}, {"unrelated", "merged"}}) {
            givenIdea("open", "frozen");
            assertStatus(Response.Status.FORBIDDEN, () -> commentOn(ids[0], ids[1], null));
            givenIdea("closed", null);
            assertStatus(Response.Status.FORBIDDEN, () -> commentOn(ids[0], ids[1], null));
        }
        when(ideaStore.getIdea(PROJECT_ID, IDEA_ID)).thenReturn(Optional.of(idea("open", null).toBuilder().visibility(IdeaVisibility.PRIVATE).build()));
        assertStatus(Response.Status.NOT_FOUND, () -> commentOn("merged", null, null));
        verify(commentStore, never()).createCommentAndUpvote(any());

        // Merged post is frozen, parent is open
        givenIdea("open", null);
        givenMergedIdea("open", "frozen");
        commentOn(IDEA_ID, "merged", null);
        givenMergedIdea("closed", null);
        commentOn(IDEA_ID, "merged", null);
        verify(commentStore, times(2)).createCommentAndUpvote(any());
    }

    private void givenMergedIdea(String categoryId, String statusId) {
        when(ideaStore.getIdea(PROJECT_ID, "merged")).thenReturn(Optional.of(idea(categoryId, statusId).toBuilder()
                .ideaId("merged").mergedToPostId(IDEA_ID).build()));
    }

    @Test
    public void commentCreate_depthLimited() throws Exception {
        givenParentCommentAtLevel(CommentResource.COMMENT_DEPTH_MAX);
        assertStatus(Response.Status.BAD_REQUEST, () -> comment(null, "parent"));
        assertStatus(Response.Status.BAD_REQUEST, () -> init(new CommentResource()).commentCreateAdmin(PROJECT_ID, IDEA_ID, CommentCreateAdmin.builder()
                .authorUserId(USER_ID).content("content").parentCommentId("parent").build()));
        verify(commentStore, never()).createCommentAndUpvote(any());
        givenParentCommentAtLevel(CommentResource.COMMENT_DEPTH_MAX - 1);
        comment(null, "parent");
        verify(commentStore).createCommentAndUpvote(any());
    }

    private void givenParentCommentAtLevel(int level) {
        CommentModel parent = MockModelUtil.getRandomComment().toBuilder()
                .commentId("parent").level(level).parentCommentIds(ImmutableList.copyOf(ids(level))).build();
        when(commentStore.getComment(PROJECT_ID, IDEA_ID, "parent")).thenReturn(Optional.of(parent));
    }

    private void comment(String mergedPostId) {
        comment(mergedPostId, null);
    }

    private void comment(String mergedPostId, String parentCommentId) {
        commentOn(IDEA_ID, mergedPostId, parentCommentId);
    }

    private void commentOn(String ideaId, String mergedPostId, String parentCommentId) {
        init(new CommentResource()).commentCreate(PROJECT_ID, ideaId, CommentCreate.builder()
                .content("content").mergedPostId(mergedPostId).parentCommentId(parentCommentId).build());
    }

    // ---- Fixtures

    private void category(String categoryId, boolean userCreatable, boolean comment, List<Expression> limitEmojiSet) {
        Category category = mock(Category.class, RETURNS_DEEP_STUBS);
        when(category.getUserCreatable()).thenReturn(userCreatable);
        when(category.getSupport().getComment()).thenReturn(comment);
        when(category.getSupport().getExpress()).thenReturn(new Expressing(false, limitEmojiSet));
        when(category.getWorkflow().getEntryStatus()).thenReturn(null);
        Tag tag = mock(Tag.class);
        when(tag.getTagId()).thenReturn("tag1");
        when(category.getTagging().getTags()).thenReturn(ImmutableList.of(tag));
        when(project.getCategory(categoryId)).thenReturn(Optional.of(category));
    }

    private void givenStatus(String statusId, boolean disableIdeaEdits, boolean disableComments) {
        IdeaStatus status = mock(IdeaStatus.class);
        when(status.getDisableIdeaEdits()).thenReturn(disableIdeaEdits);
        when(status.getDisableComments()).thenReturn(disableComments);
        when(project.getStatus("open", statusId)).thenReturn(Optional.of(status));
    }

    private void givenModerator() {
        when(securityContext.isUserInRole(Role.PROJECT_MODERATOR)).thenReturn(true);
    }

    private void givenIdea(String categoryId, String statusId) {
        IdeaModel idea = idea(categoryId, statusId);
        when(ideaStore.getIdea(PROJECT_ID, IDEA_ID)).thenReturn(Optional.of(idea));
    }

    private static IdeaModel idea(String categoryId, String statusId) {
        return MockModelUtil.getRandomIdea().toBuilder()
                .projectId(PROJECT_ID)
                .ideaId(IDEA_ID)
                .categoryId(categoryId)
                .statusId(statusId)
                .tagIds(ImmutableSet.of("deleted-tag"))
                .build();
    }

    private <T> T mockFor(Class<T> clazz) {
        T mock = mock(clazz);
        mocks.put(clazz, mock);
        return mock;
    }

    private <T extends AbstractResource> T init(T resource) {
        resource.securityContext = securityContext;
        try {
            for (Class<?> c = resource.getClass(); c != Object.class; c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    field.setAccessible(true);
                    if (!Modifier.isStatic(field.getModifiers()) && field.isAnnotationPresent(javax.inject.Inject.class)) {
                        field.set(resource, mocks.computeIfAbsent(field.getType(), type -> mock(type)));
                    }
                }
            }
        } catch (IllegalAccessException ex) {
            throw new RuntimeException(ex);
        }
        return resource;
    }

    /** Stores are mocked, passing validation is all that matters */
    private static void assertAllowed(Runnable call) {
        try {
            call.run();
        } catch (NullPointerException ex) {
            // Expected
        }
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
