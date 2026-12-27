// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.base.Charsets;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Sets;
import com.google.common.hash.BloomFilter;
import com.google.common.hash.Funnels;
import com.google.common.primitives.Ints;
import com.google.inject.AbstractModule;
import com.google.inject.Module;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.name.Names;
import com.smotana.clearflask.api.IdeaAdminApi;
import com.smotana.clearflask.api.IdeaApi;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.billing.Billing.UsageType;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.security.limiter.Limit;
import com.smotana.clearflask.store.*;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.IdeaStore.SearchResponse;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.ProjectStore.WebhookListener.ResourceType;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.store.VoteStore.VoteValue;
import com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider;
import com.smotana.clearflask.util.BloomFilters;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.util.WebhookService;
import lombok.extern.slf4j.Slf4j;

import javax.annotation.Nullable;
import javax.annotation.security.RolesAllowed;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.ws.rs.Path;
import javax.ws.rs.core.Response;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

import static com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider.DYNAMO_READ_BATCH_MAX_SIZE;

@Slf4j
@Singleton
@Path(Application.RESOURCE_VERSION)
public class IdeaResource extends AbstractResource implements IdeaApi, IdeaAdminApi {

    /**
     * Bounds the work of a single search when most of the matching posts are not visible to the caller.
     */
    private static final int SEARCH_REFILL_MAX = 10;

    @Inject
    private OutboundUrlGuard outboundUrlGuard;
    @Inject
    private NotificationService notificationService;
    @Inject
    private IdeaStore ideaStore;
    @Inject
    private DraftStore draftStore;
    @Inject
    private CommentStore commentStore;
    @Inject
    private VoteStore voteStore;
    @Inject
    private UserStore userStore;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private Billing billing;
    @Inject
    private WebhookService webhookService;
    @Inject
    private GitHubStore gitHubStore;
    @Inject
    private JiraStore jiraStore;
    @Inject
    private SlackStore slackStore;
    @Inject
    private GitLabStore gitLabStore;

    @RolesAllowed({Role.PROJECT_USER})
    @Limit(requiredPermits = 30, challengeAfter = 20)
    @Override
    public IdeaWithVote ideaCreate(String projectId, IdeaCreate ideaCreateRaw) {
        IdeaCreate ideaCreate = ideaCreateRaw.toBuilder()
                .description(sanitizer.content(ideaCreateRaw.getDescription()))
                .build();
        sanitizer.postTitle(ideaCreate.getTitle());
        sanitizer.postTagIds(ideaCreate.getTagIds());
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        Category category = project.getCategory(ideaCreate.getCategoryId())
                .orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST, "Cannot find this category"));
        if (category.getUserCreatable() != Boolean.TRUE && !isProjectModOrAdmin()) {
            throw new ApiException(Response.Status.FORBIDDEN, "Cannot create posts in this category");
        }
        assertTagsExist(category, ideaCreate.getTagIds());
        project.areTagsAllowedByUser(ideaCreate.getTagIds(), ideaCreate.getCategoryId());

        UserModel user = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .flatMap(userId -> userStore.getUser(projectId, userId))
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "User not found"));
        IdeaModel ideaModel = new IdeaModel(
                projectId,
                ideaStore.genIdeaId(ideaCreate.getTitle()),
                user.getUserId(),
                user.getName(),
                user.getIsMod(),
                user.getPic(),
                user.getPicUrl(),
                Instant.now(),
                ideaCreate.getTitle(),
                Strings.emptyToNull(ideaCreate.getDescription()),
                null,
                null,
                null,
                null,
                null,
                null,  // responseEdited
                ideaCreate.getCategoryId(),
                project.getEntryStatusId(ideaCreate.getCategoryId()).orElse(null),
                ImmutableSet.copyOf(ideaCreate.getTagIds()),
                0L,
                0L,
                null,
                null,
                null,
                null,
                null,
                null,
                ImmutableMap.of(),
                0d,
                ImmutableSet.of(),
                ImmutableSet.of(),
                null,
                null,
                ImmutableSet.of(),
                null,
                null,
                null,  // coverImg
                null,  // visibility - always public for user-created ideas
                null, // adminNotes
                null); // externalUrl
        boolean votingAllowed = project.isVotingAllowed(VoteValue.Upvote, ideaModel.getCategoryId(), Optional.ofNullable(ideaModel.getStatusId()));
        if (votingAllowed) {
            ideaModel = ideaStore.createIdeaAndUpvote(ideaModel).getIdea();
        } else {
            ideaStore.createIdea(ideaModel);
        }

        webhookService.eventPostNew(ideaModel, user);
        slackStore.cfPostCreatedAsync(project, ideaModel, user);
        billing.recordUsage(UsageType.POST, project.getAccountId(), project.getProjectId(), user);
        jiraStore.cfPostCreatedAsync(project, ideaModel, user);
        return ideaModel.toIdeaWithVote(
                IdeaVote.builder().vote(votingAllowed ? VoteOption.UPVOTE : null).build(),
                sanitizer);
    }

    private void assertTagsExist(Category category, Collection<String> tagIds) {
        ImmutableSet<String> existingTagIds = category.getTagging().getTags().stream()
                .map(Tag::getTagId)
                .collect(ImmutableSet.toImmutableSet());
        if (!existingTagIds.containsAll(tagIds)) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Cannot find this tag");
        }
    }

    private void assertStatusExists(Project project, String categoryId, String statusId) {
        if (project.getStatus(categoryId, statusId).isEmpty()) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Cannot find this status");
        }
    }

    /**
     * Title is not included, it may still be empty in a draft.
     */
    private IdeaCreateAdmin sanitizeIdeaCreateAdmin(IdeaCreateAdmin ideaCreateAdmin) {
        sanitizer.coverImg(ideaCreateAdmin.getCoverImg());
        sanitizer.id(ideaCreateAdmin.getAuthorUserId());
        sanitizer.id(ideaCreateAdmin.getCategoryId());
        sanitizer.id(ideaCreateAdmin.getStatusId());
        sanitizer.postTagIds(ideaCreateAdmin.getTagIds());
        sanitizer.postLinkIds(ideaCreateAdmin.getLinkedFromPostIds());
        if (ideaCreateAdmin.getNotifySubscribers() != null) {
            sanitizer.notifySubscribers(ideaCreateAdmin.getNotifySubscribers());
        }
        return ideaCreateAdmin.toBuilder()
                .description(sanitizer.content(ideaCreateAdmin.getDescription()))
                .response(sanitizer.content(ideaCreateAdmin.getResponse()))
                .adminNotes(sanitizer.content(ideaCreateAdmin.getAdminNotes()))
                .build();
    }

    private IdeaCreateAdmin sanitizeDraft(IdeaCreateAdmin ideaCreateAdmin) {
        if (!Strings.isNullOrEmpty(ideaCreateAdmin.getTitle())) {
            sanitizer.postTitle(ideaCreateAdmin.getTitle());
        }
        return sanitizeIdeaCreateAdmin(ideaCreateAdmin);
    }

    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 1)
    @Override
    public IdeaAggregateResponse ideaCategoryAggregateAdmin(String projectId, String categoryId) {
        return ideaStore.countIdeas(projectId, categoryId);
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 1)
    @Override
    public IdeaWithVote ideaCreateAdmin(String projectId, IdeaCreateAdmin ideaCreateAdminRaw, @Nullable String deleteDraftId) {
        sanitizer.postTitle(ideaCreateAdminRaw.getTitle());
        IdeaCreateAdmin ideaCreateAdmin = sanitizeIdeaCreateAdmin(ideaCreateAdminRaw);

        // Validate that only admins/mods can set visibility to Private
        // (method is already @RolesAllowed, but extra check for clarity)
        if (IdeaVisibility.PRIVATE.equals(ideaCreateAdmin.getVisibility())) {
            if (!securityContext.isUserInRole(Role.PROJECT_ADMIN_ACTIVE)
                    && !securityContext.isUserInRole(Role.PROJECT_ADMIN)
                    && !securityContext.isUserInRole(Role.PROJECT_MODERATOR_ACTIVE)
                    && !securityContext.isUserInRole(Role.PROJECT_MODERATOR)) {
                throw new ApiException(Response.Status.FORBIDDEN,
                        "Only admins and moderators can create private posts");
            }
        }

        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        assertTagsExist(project.getCategory(ideaCreateAdmin.getCategoryId())
                .orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST, "Cannot find this category")), ideaCreateAdmin.getTagIds());
        if (!Strings.isNullOrEmpty(ideaCreateAdmin.getStatusId())) {
            assertStatusExists(project, ideaCreateAdmin.getCategoryId(), ideaCreateAdmin.getStatusId());
        }
        UserModel author = userStore.getUser(projectId, ideaCreateAdmin.getAuthorUserId())
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "User not found"));
        String ideaId = ideaStore.genIdeaId(ideaCreateAdmin.getTitle());
        IdeaModel ideaModel = new IdeaModel(
                projectId,
                ideaId,
                author.getUserId(),
                author.getName(),
                author.getIsMod(),
                author.getPic(),
                author.getPicUrl(),
                Instant.now(),
                ideaCreateAdmin.getTitle(),
                Strings.emptyToNull(ideaCreateAdmin.getDescription()),
                Strings.emptyToNull(ideaCreateAdmin.getResponse()),
                Strings.isNullOrEmpty(ideaCreateAdmin.getResponse()) ? null : author.getUserId(),
                Strings.isNullOrEmpty(ideaCreateAdmin.getResponse()) ? null : author.getName(),
                Strings.isNullOrEmpty(ideaCreateAdmin.getResponse()) ? null : author.getPic(),
                Strings.isNullOrEmpty(ideaCreateAdmin.getResponse()) ? null : author.getPicUrl(),
                Strings.isNullOrEmpty(ideaCreateAdmin.getResponse()) ? null : Instant.now(),
                ideaCreateAdmin.getCategoryId(),
                Optional.ofNullable(Strings.emptyToNull(ideaCreateAdmin.getStatusId()))
                        .orElseGet(() -> project.getEntryStatusId(ideaCreateAdmin.getCategoryId()).orElse(null)),
                ImmutableSet.copyOf(ideaCreateAdmin.getTagIds()),
                0L,
                0L,
                null,
                ideaCreateAdmin.getFundGoal(),
                null,
                null,
                null,
                null,
                ImmutableMap.of(),
                0d,
                ImmutableSet.of(),
                ImmutableSet.of(),
                null,
                null,
                ImmutableSet.of(),
                ideaCreateAdmin.getOrder(),
                null,
                ideaCreateAdmin.getCoverImg(),
                ideaCreateAdmin.getVisibility(),
                Strings.emptyToNull(ideaCreateAdmin.getAdminNotes()),
                null); // externalUrl
        boolean votingAllowed = project.isVotingAllowed(VoteValue.Upvote, ideaModel.getCategoryId(), Optional.ofNullable(ideaModel.getStatusId()));
        try {
            if (votingAllowed) {
                IdeaStore.IdeaAndIndexingFuture ideaAndUpvote = ideaStore.createIdeaAndUpvote(ideaModel);
                ideaModel = ideaAndUpvote.getIdea();
                ideaAndUpvote.getIndexingFuture().get(10, TimeUnit.SECONDS);
            } else {
                ideaStore.createIdea(ideaModel).get(10, TimeUnit.SECONDS);
            }
        } catch (InterruptedException | ExecutionException | TimeoutException e) {
            // Let it slide
        }

        if (!Strings.isNullOrEmpty(deleteDraftId)) {
            getExtendedPrincipal()
                    .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                    .map(UserSession::getUserId)
                    .ifPresent(userId -> draftStore.deleteDraft(projectId, userId, deleteDraftId));
        }

        if (ideaCreateAdmin.getLinkedFromPostIds() != null) {
            ideaCreateAdmin.getLinkedFromPostIds().stream()
                    .filter(linkedFromPostId -> !Strings.isNullOrEmpty(linkedFromPostId))
                    .distinct()
                    .forEach(linkedFromPostId -> ideaStore.linkIdeas(
                            projectId,
                            linkedFromPostId,
                            ideaId,
                            false,
                            project::getCategoryExpressionWeight));
        }

        boolean isPrivate = IdeaVisibility.PRIVATE.equals(ideaModel.getVisibility());
        if (ideaCreateAdmin.getNotifySubscribers() != null && !isPrivate) {
            notificationService.onPostCreated(project, ideaModel, ideaCreateAdmin.getNotifySubscribers(), author);
        }
        // Notify the author if the post was created on their behalf by a different user or via API
        Optional<String> loggedInUserId = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId);
        if ((!loggedInUserId.isPresent() || !loggedInUserId.get().equals(author.getUserId()))
                // Only moderators can open a private post
                && (!isPrivate || Boolean.TRUE.equals(author.getIsMod()))) {
            notificationService.onPostCreatedOnBehalfOf(project, ideaModel, author);
        }
        webhookService.eventPostNew(ideaModel, author);
        slackStore.cfPostCreatedAsync(project, ideaModel, author);
        billing.recordUsage(UsageType.POST, project.getAccountId(), projectId, author);
        jiraStore.cfPostCreatedAsync(project, ideaModel, author);
        return ideaModel.toIdeaWithVote(
                // The author's vote is not the vote of whoever created the post on their behalf
                IdeaVote.builder().vote(votingAllowed && loggedInUserId.filter(author.getUserId()::equals).isPresent()
                        ? VoteOption.UPVOTE : null).build(),
                sanitizer);
    }

    @RolesAllowed({Role.PROJECT_ANON})
    @Limit(requiredPermits = 1)
    @Override
    public IdeaWithVote ideaGet(String projectId, String ideaId) {
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        Optional<UserModel> userOpt = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .flatMap(userId -> userStore.getUser(projectId, userId));
        Optional<IdeaModel> ideaOpt = ideaStore.getIdea(projectId, ideaId);
        return ideaOpt
                .filter(ideaModel -> isIdeaReadable(project, ideaModel))
                .map(ideaModel -> withReadableReferences(project, ideaStore, ideaModel))
                .map(ideaModel -> userOpt.map(user -> toIdeaWithVote(user, ideaModel))
                        .orElseGet(() -> withReadableNotes(ideaModel.toIdeaWithVote(
                                IdeaVote.builder().build(),
                                sanitizer), adminNotesReader().apply(ideaModel))))
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Idea not found"));
    }

    @RolesAllowed({Role.PROJECT_ANON})
    @Limit(requiredPermits = 10)
    @Override
    public IdeaGetAllResponse ideaGetAll(String projectId, IdeaGetAll ideaGetAll) {
        ImmutableSet<String> postIds = ideaGetAll.getPostIds().stream()
                .filter(Objects::nonNull)
                .collect(ImmutableSet.toImmutableSet());
        if (postIds.size() > DYNAMO_READ_BATCH_MAX_SIZE) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Too many posts requested, must be at most " + DYNAMO_READ_BATCH_MAX_SIZE);
        }
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        Optional<UserModel> userOpt = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .flatMap(userId -> userStore.getUser(projectId, userId));
        ImmutableCollection<IdeaModel> ideaModels = withReadableReferences(project, ideaStore, ideaStore.getIdeas(projectId, postIds).values().stream()
                .filter(ideaReadableFilter(project))
                .collect(ImmutableList.toImmutableList()));
        Sanitizer listSanitizer = sanitizer.forList();
        Function<IdeaModel, Optional<String>> adminNotesReader = adminNotesReader();
        return new IdeaGetAllResponse(userOpt.map(user -> toIdeasWithVotes(user, ideaModels))
                .orElseGet(() -> ideaModels.stream()
                        .map(ideaModel -> withReadableNotes(ideaModel.toIdeaWithVote(
                                new IdeaVote(null, null, null),
                                listSanitizer), adminNotesReader.apply(ideaModel)))
                        .collect(ImmutableList.toImmutableList())));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 1)
    @Override
    public Idea ideaGetAdmin(String projectId, String ideaId) {
        return ideaStore.getIdea(projectId, ideaId)
                .map(idea -> idea.toIdeaAdmin(sanitizer))
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Idea not found"));
    }

    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 10)
    @Override
    public HistogramResponse ideaHistogramAdmin(String projectId, IdeaHistogramSearchAdmin ideaHistogramSearchAdmin) {
        sanitizer.searchFilterIds(ideaHistogramSearchAdmin.getFilterCategoryIds());
        sanitizer.searchFilterIds(ideaHistogramSearchAdmin.getFilterStatusIds());
        sanitizer.searchFilterIds(ideaHistogramSearchAdmin.getFilterTagIds());

        return ideaStore.histogram(projectId, ideaHistogramSearchAdmin);
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 10)
    @Override
    public IdeaConnectResponse ideaLinkAdmin(String projectId, String ideaId, String parentIdeaId) {
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        IdeaStore.LinkResponse linkResponse = ideaStore.linkIdeas(projectId, ideaId, parentIdeaId, false, project::getCategoryExpressionWeight);
        return new IdeaConnectResponse(linkResponse.getIdea().toIdeaAdmin(sanitizer), linkResponse.getParentIdea().toIdeaAdmin(sanitizer));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 10)
    @Override
    public IdeaConnectResponse ideaUnLinkAdmin(String projectId, String ideaId, String parentIdeaId) {
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        IdeaStore.LinkResponse linkResponse = ideaStore.linkIdeas(projectId, ideaId, parentIdeaId, true, project::getCategoryExpressionWeight);
        return new IdeaConnectResponse(linkResponse.getIdea().toIdeaAdmin(sanitizer), linkResponse.getParentIdea().toIdeaAdmin(sanitizer));
    }

    @RolesAllowed({Role.IDEA_OWNER})
    @Limit(requiredPermits = 10)
    @Override
    public IdeaConnectResponse ideaMerge(String projectId, String ideaId, String parentIdeaId) {
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        ImmutableMap<String, IdeaModel> ideas = ideaStore.getIdeas(projectId, ImmutableSet.of(ideaId, parentIdeaId));
        IdeaModel idea = ideas.get(ideaId);
        IdeaModel parentIdea = ideas.get(parentIdeaId);
        if (idea == null || parentIdea == null) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Does not exist");
        }
        assertIdeaVisible(project, idea);
        assertIdeaVisible(project, parentIdea);
        if (isMergedToUnreadable(project, ideaStore, idea) || isMergedToUnreadable(project, ideaStore, parentIdea)) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Merging not allowed");
        }
        boolean isUserMergeable = project.getCategory(idea.getCategoryId())
                .flatMap(c -> Optional.ofNullable(c.getUserMergeableCategoryIds()))
                .stream()
                .flatMap(Collection::stream)
                .anyMatch(parentIdea.getCategoryId()::equals);
        if (!isUserMergeable) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Cannot merge into this category");
        }
        IdeaStore.MergeResponse mergeResponse = ideaStore.mergeIdeas(projectId, ideaId, parentIdeaId, false, project::getCategoryExpressionWeight);
        return new IdeaConnectResponse(
                toIdeaWithReadableNotes(withReadableReferences(project, ideaStore, mergeResponse.getIdea())),
                toIdeaWithReadableNotes(withReadableReferences(project, ideaStore, mergeResponse.getParentIdea())));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 10)
    @Override
    public IdeaConnectResponse ideaMergeAdmin(String projectId, String ideaId, String parentIdeaId) {
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        IdeaStore.MergeResponse mergeResponse = ideaStore.mergeIdeas(projectId, ideaId, parentIdeaId, false, project::getCategoryExpressionWeight);
        return new IdeaConnectResponse(mergeResponse.getIdea().toIdeaAdmin(sanitizer), mergeResponse.getParentIdea().toIdeaAdmin(sanitizer));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 10)
    @Override
    public IdeaConnectResponse ideaUnMergeAdmin(String projectId, String ideaId, String parentIdeaId) {
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        IdeaStore.MergeResponse mergeResponse = ideaStore.mergeIdeas(projectId, ideaId, parentIdeaId, true, project::getCategoryExpressionWeight);
        return new IdeaConnectResponse(mergeResponse.getIdea().toIdeaAdmin(sanitizer), mergeResponse.getParentIdea().toIdeaAdmin(sanitizer));
    }

    @RolesAllowed({Role.PROJECT_ANON})
    @Limit(requiredPermits = 10)
    @Override
    public IdeaWithVoteSearchResponse ideaSearch(String projectId, IdeaSearch ideaSearch, String cursor) {
        sanitizer.searchText(ideaSearch.getSearchText());
        sanitizer.id(ideaSearch.getFilterAuthorId());
        sanitizer.id(ideaSearch.getSimilarToIdeaId());
        sanitizer.searchFilterIds(ideaSearch.getFilterCategoryIds());
        sanitizer.searchFilterIds(ideaSearch.getFilterStatusIds());
        sanitizer.searchFilterIds(ideaSearch.getFilterTagIds());
        sanitizer.searchFilterIds(ideaSearch.getRestrictTagIds());

        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        Optional<UserModel> userOpt = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .flatMap(userId -> userStore.getUser(projectId, userId));
        IdeaWithVoteSearchResponse emptyResponse = new IdeaWithVoteSearchResponse(
                null,
                ImmutableList.of(),
                null);

        if (ideaSearch.getFundedByMeAndActive() == Boolean.TRUE && userOpt.isEmpty()) {
            return emptyResponse;
        }

        // Similar posts reveal the contents of the post they are compared with
        if (!Strings.isNullOrEmpty(ideaSearch.getSimilarToIdeaId())
                && !ideaStore.getIdea(projectId, ideaSearch.getSimilarToIdeaId())
                .filter(idea -> isIdeaReadable(project, idea))
                .isPresent()) {
            return emptyResponse;
        }

        ImmutableSet<String> hiddenStatusIds = project.getHiddenStatusIds();
        ImmutableSet<String> excludeStatusIds = hiddenStatusIds.isEmpty() || isProjectModOrAdmin() ? ImmutableSet.of() : hiddenStatusIds;
        BiFunction<IdeaSearch, Optional<String>, SearchResponse> search = (query, cursorOpt) -> ideaStore.searchIdeas(
                projectId,
                query,
                userOpt.map(UserModel::getUserId),
                excludeStatusIds,
                cursorOpt);
        Predicate<IdeaModel> isVisible = ideaVisibleFilter(project);
        Function<SearchResponse, ImmutableList<IdeaModel>> fetchVisible = response -> {
            ImmutableMap<String, IdeaModel> ideasById = ideaStore.getIdeas(projectId, response.getIdeaIds());
            return response.getIdeaIds().stream()
                    .map(ideasById::get)
                    .filter(Objects::nonNull)
                    .filter(idea -> !IdeaVisibility.PRIVATE.equals(idea.getVisibility()))
                    .filter(isVisible)
                    .collect(ImmutableList.toImmutableList());
        };

        Optional<String> requestCursorOpt = Optional.ofNullable(Strings.emptyToNull(cursor));
        SearchResponse searchResponse = search.apply(ideaSearch, requestCursorOpt);
        boolean isTotalHitsGte = searchResponse.isTotalHitsGte();
        Optional<String> nextCursorOpt = searchResponse.getCursorOpt();
        // A cursor is present only if the page is full
        int pageSize = searchResponse.getIdeaIds().size();
        Map<String, IdeaModel> visibleIdeas = new LinkedHashMap<>();
        fetchVisible.apply(searchResponse).forEach(idea -> visibleIdeas.put(idea.getIdeaId(), idea));

        // The search index may be missing visibility of a post. A gap in the page would reveal that a post which is not
        // visible matched the search, so fill it with the results that follow.
        for (int i = 0; i < SEARCH_REFILL_MAX && visibleIdeas.size() < pageSize && nextCursorOpt.isPresent(); i++) {
            int missing = pageSize - visibleIdeas.size();
            SearchResponse refill = search.apply(ideaSearch.toBuilder().limit((long) DYNAMO_READ_BATCH_MAX_SIZE).build(), nextCursorOpt);
            ImmutableList<IdeaModel> refillIdeas = fetchVisible.apply(refill);
            if (refillIdeas.size() >= missing) {
                // Repeat only up to the last post that fits, so that the cursor is present and continues right after it
                long limit = refill.getIdeaIds().indexOf(refillIdeas.get(missing - 1).getIdeaId()) + 1L;
                refill = search.apply(ideaSearch.toBuilder().limit(limit).build(), nextCursorOpt);
                refillIdeas = fetchVisible.apply(refill);
            }
            refillIdeas.stream().limit(missing).forEach(idea -> visibleIdeas.putIfAbsent(idea.getIdeaId(), idea));
            nextCursorOpt = refill.getCursorOpt();
        }

        if (visibleIdeas.isEmpty() && nextCursorOpt.isEmpty()) {
            return emptyResponse;
        }

        ImmutableList<IdeaModel> ideaModels = withReadableReferences(project, ideaStore, ImmutableList.copyOf(visibleIdeas.values()));
        Sanitizer listSanitizer = sanitizer.forList();
        Function<IdeaModel, Optional<String>> adminNotesReader = adminNotesReader();
        return new IdeaWithVoteSearchResponse(
                nextCursorOpt.orElse(null),
                userOpt.map(user -> toIdeasWithVotes(user, ideaModels))
                        .orElseGet(() -> ideaModels.stream()
                                .map(ideaModel -> withReadableNotes(ideaModel.toIdeaWithVote(
                                        new IdeaVote(null, null, null),
                                        listSanitizer), adminNotesReader.apply(ideaModel)))
                                .collect(ImmutableList.toImmutableList())),
                // The total of the search index may include posts that are not visible, only count what is returned
                new Hits(
                        (long) ideaModels.size(),
                        isTotalHitsGte || requestCursorOpt.isPresent() || nextCursorOpt.isPresent() ? true : null));
    }

    private void sanitizeSearch(IdeaSearchAdmin ideaSearchAdmin) {
        if (ideaSearchAdmin.getFundedByMeAndActive() == Boolean.TRUE) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Filter fundedByMeAndActive is only supported when searching as a user");
        }
        sanitizer.searchText(ideaSearchAdmin.getSearchText());
        sanitizer.id(ideaSearchAdmin.getFilterAuthorId());
        sanitizer.id(ideaSearchAdmin.getSimilarToIdeaId());
        sanitizer.searchFilterIds(ideaSearchAdmin.getFilterCategoryIds());
        sanitizer.searchFilterIds(ideaSearchAdmin.getFilterStatusIds());
        sanitizer.searchFilterIds(ideaSearchAdmin.getFilterTagIds());
        sanitizer.searchFilterIds(ideaSearchAdmin.getRestrictTagIds());
    }

    @RolesAllowed({Role.PROJECT_ADMIN, Role.PROJECT_MODERATOR})
    @Limit(requiredPermits = 10)
    @Override
    public IdeaSearchResponse ideaSearchAdmin(String projectId, IdeaSearchAdmin ideaSearchAdmin, String cursor) {
        sanitizeSearch(ideaSearchAdmin);

        SearchResponse searchResponse = ideaStore.searchIdeas(
                projectId,
                ideaSearchAdmin,
                false,
                Optional.ofNullable(Strings.emptyToNull(cursor)));

        ImmutableMap<String, IdeaModel> ideasById = ideaStore.getIdeas(projectId, searchResponse.getIdeaIds());

        Sanitizer listSanitizer = sanitizer.forList();
        return new IdeaSearchResponse(
                searchResponse.getCursorOpt().orElse(null),
                searchResponse.getIdeaIds().stream()
                        .map(ideasById::get)
                        .filter(Objects::nonNull)
                        .map(idea -> idea.toIdeaAdmin(listSanitizer))
                        .collect(ImmutableList.toImmutableList()),
                new Hits(
                        searchResponse.getTotalHits(),
                        searchResponse.isTotalHitsGte() ? true : null));
    }

    @RolesAllowed({Role.IDEA_OWNER})
    @Limit(requiredPermits = 1)
    @Override
    public Idea ideaUpdate(String projectId, String ideaId, IdeaUpdate ideaUpdate) {
        sanitizer.postTitle(ideaUpdate.getTitle());
        ideaUpdate = ideaUpdate.toBuilder()
                .description(sanitizer.content(ideaUpdate.getDescription()))
                .build();

        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        IdeaModel idea = assertIdeaVisible(project, ideaStore.getIdea(projectId, ideaId)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Idea not found")));
        boolean isEditingDisabled = Optional.ofNullable(idea.getStatusId())
                .flatMap(statusId -> project.getStatus(idea.getCategoryId(), statusId))
                .map(IdeaStatus::getDisableIdeaEdits)
                .orElse(false);
        if (isEditingDisabled && !isProjectModOrAdmin()) {
            throw new ApiException(Response.Status.FORBIDDEN, "Editing is not allowed");
        }

        if (ideaUpdate.getExternalUrl() != null
                && !ideaUpdate.getExternalUrl().equals(Strings.nullToEmpty(idea.getExternalUrl()))) {
            if (!isProjectModOrAdmin()) {
                throw new ApiException(Response.Status.FORBIDDEN, "Only admins and moderators can set an external URL");
            }
            sanitizer.externalUrl(ideaUpdate.getExternalUrl());
        }

        return toIdeaWithReadableNotes(withReadableReferences(project, ideaStore, ideaStore.updateIdeaByAuthor(projectId, ideaId, ideaUpdate, Optional.of(isCurrentUserMod(userStore, projectId))).getIdea()));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 1)
    @Override
    public Idea ideaUpdateAdmin(String projectId, String ideaId, IdeaUpdateAdmin ideaUpdateAdminRaw) {
        IdeaUpdateAdmin ideaUpdateAdmin = ideaUpdateAdminRaw.toBuilder()
                .description(sanitizer.content(ideaUpdateAdminRaw.getDescription(), Sanitizer.CONTENT_ADMIN_EDIT_MAX_LENGTH))
                .response(sanitizer.content(ideaUpdateAdminRaw.getResponse()))
                .adminNotes(sanitizer.content(ideaUpdateAdminRaw.getAdminNotes()))
                .build();
        sanitizer.postTitle(ideaUpdateAdmin.getTitle());
        sanitizer.coverImg(ideaUpdateAdmin.getCoverImg());
        sanitizer.externalUrl(ideaUpdateAdmin.getExternalUrl());
        sanitizer.id(ideaUpdateAdmin.getStatusId());
        sanitizer.postTagIds(ideaUpdateAdmin.getTagIds());

        // Validate that only admins/mods can set visibility to Private
        // (method is already @RolesAllowed, but extra check for clarity)
        if (IdeaVisibility.PRIVATE.equals(ideaUpdateAdmin.getVisibility())) {
            if (!securityContext.isUserInRole(Role.PROJECT_ADMIN_ACTIVE)
                    && !securityContext.isUserInRole(Role.PROJECT_ADMIN)
                    && !securityContext.isUserInRole(Role.PROJECT_MODERATOR_ACTIVE)
                    && !securityContext.isUserInRole(Role.PROJECT_MODERATOR)) {
                throw new ApiException(Response.Status.FORBIDDEN,
                        "Only admins and moderators can set private visibility");
            }
        }

        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        boolean hasTags = ideaUpdateAdmin.getTagIds() != null && !ideaUpdateAdmin.getTagIds().isEmpty();
        if (hasTags || !Strings.isNullOrEmpty(ideaUpdateAdmin.getStatusId())) {
            IdeaModel ideaPrevious = ideaStore.getIdea(projectId, ideaId)
                    .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Idea not found"));
            // Post may still have a status or tags that were since deleted from the project
            if (!Strings.isNullOrEmpty(ideaUpdateAdmin.getStatusId())
                    && !ideaUpdateAdmin.getStatusId().equals(ideaPrevious.getStatusId())) {
                assertStatusExists(project, ideaPrevious.getCategoryId(), ideaUpdateAdmin.getStatusId());
            }
            ImmutableList<String> tagIdsAdded = (hasTags ? ideaUpdateAdmin.getTagIds() : ImmutableList.<String>of()).stream()
                    .filter(tagId -> !ideaPrevious.getTagIds().contains(tagId))
                    .collect(ImmutableList.toImmutableList());
            if (!tagIdsAdded.isEmpty()) {
                assertTagsExist(project.getCategory(ideaPrevious.getCategoryId())
                        .orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST, "Cannot find this category")), tagIdsAdded);
            }
        }
        ConfigAdmin configAdmin = project.getVersionedConfigAdmin().getConfig();
        Optional<UserModel> authorUserOpt = Optional.ofNullable(Strings.emptyToNull(ideaUpdateAdmin.getResponseAuthorUserId()))
                .or(() -> getExtendedPrincipal()
                        .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                        .map(UserSession::getUserId))
                .flatMap(userId -> userStore.getUser(projectId, userId));
        boolean statusChanged = !Strings.isNullOrEmpty(ideaUpdateAdmin.getStatusId());
        boolean responseChanged = !Strings.isNullOrEmpty(ideaUpdateAdmin.getResponse());
        boolean isStatusDifferent = statusChanged
                && !ideaStore.getIdea(projectId, ideaId)
                .filter(ideaPrevious -> ideaUpdateAdmin.getStatusId().equals(ideaPrevious.getStatusId()))
                .isPresent();
        boolean notifyStatusChanged = isStatusDifferent && ideaUpdateAdmin.getSuppressNotifications() != Boolean.TRUE;
        IdeaModel idea = ideaStore.updateIdea(projectId, ideaId, ideaUpdateAdmin, authorUserOpt).getIdea();
        if (ideaUpdateAdmin.getSuppressNotifications() != Boolean.TRUE) {
            if (notifyStatusChanged || responseChanged) {
                notificationService.onStatusOrResponseChanged(
                        configAdmin,
                        idea,
                        notifyStatusChanged,
                        responseChanged,
                        authorUserOpt);
            }
        }
        if (statusChanged || responseChanged) {
            gitHubStore.cfStatusAndOrResponseChangedAsync(project, idea, statusChanged, responseChanged);
            jiraStore.cfStatusAndOrResponseChangedAsync(project, idea, statusChanged, responseChanged);
            gitLabStore.cfStatusAndOrResponseChangedAsync(project, idea, statusChanged, responseChanged);
        }
        if (isStatusDifferent) {
            slackStore.cfPostStatusChangedAsync(project, idea, !notifyStatusChanged);
        }
        if (responseChanged) {
            slackStore.cfResponseChangedAsync(project, idea);
        }
        if (ideaUpdateAdmin.getTagIds() != null) {
            webhookService.eventPostTagsChanged(idea);
        }
        if (statusChanged) {
            webhookService.eventPostStatusChanged(idea);
        }
        if (responseChanged) {
            webhookService.eventPostResponseChanged(idea);
        }
        return idea.toIdeaAdmin(sanitizer);
    }

    @RolesAllowed({Role.PROJECT_ADMIN, Role.PROJECT_MODERATOR})
    @Limit(requiredPermits = 1)
    @Override
    public IdeaVotersAdminResponse ideaVotersGetAdmin(String projectId, String ideaId, String cursor) {
        projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        VoteStore.ListResponse<VoteStore.VoteModel> votesBatch = voteStore.voteListByTarget(
                projectId,
                ideaId,
                Optional.ofNullable(Strings.emptyToNull(cursor)));
        ImmutableMap<String, UserModel> usersBatch = userStore.getUsers(
                projectId,
                votesBatch.getItems().stream()
                        .map(VoteStore.VoteModel::getUserId)
                        .collect(ImmutableList.toImmutableList()));
        return new IdeaVotersAdminResponse(
                votesBatch.getCursorOpt().orElse(null),
                usersBatch.values().stream()
                        .map(user -> user.toUserAdmin(sanitizer))
                        .collect(ImmutableList.toImmutableList()));
    }

    @RolesAllowed({Role.IDEA_OWNER})
    @Limit(requiredPermits = 1)
    @Override
    public void ideaDelete(String projectId, String ideaId) {
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        ideaStore.getIdea(projectId, ideaId).ifPresent(idea -> {
            assertIdeaVisible(project, idea);
            assertDeletableByAuthor(idea);
        });
        ideaStore.markImportedIdeasDeleted(projectId, ImmutableSet.of(ideaId));
        try {
            ideaStore.deleteIdea(projectId, ideaId, false);
        } catch (ApiException ex) {
            if (Response.Status.CONFLICT.equals(ex.getStatus())) {
                // Merged in the meantime and still exists
                ideaStore.unmarkImportedIdeaDeleted(projectId, ideaId);
            }
            throw ex;
        }
        commentStore.deleteCommentsForIdea(projectId, ideaId);

        String userId = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "User not found"));
        billing.recordUsage(Billing.UsageType.POST_DELETED, project.getAccountId(), project.getProjectId(), userId);
    }

    /**
     * Merging combines content and support of several users, only moderators can take it apart.
     */
    private void assertDeletableByAuthor(IdeaModel idea) {
        if (!Strings.isNullOrEmpty(idea.getMergedToPostId())) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Cannot delete a merged post");
        }
        for (List<String> mergedPostIds : Iterables.partition(idea.getMergedPostIds(), DefaultDynamoDbProvider.DYNAMO_READ_BATCH_MAX_SIZE)) {
            if (ideaStore.getIdeas(idea.getProjectId(), ImmutableList.copyOf(mergedPostIds)).values().stream()
                    .anyMatch(mergedPost -> idea.getIdeaId().equals(mergedPost.getMergedToPostId()))) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Other posts are merged into this post, please ask a moderator to delete it");
            }
        }
    }

    @RolesAllowed({Role.PROJECT_ADMIN, Role.PROJECT_MODERATOR})
    @Limit(requiredPermits = 1)
    @Override
    public void ideaDeleteAdmin(String projectId, String ideaId) {
        ideaStore.markImportedIdeasDeleted(projectId, ImmutableSet.of(ideaId));
        ideaStore.deleteIdea(projectId, ideaId, true);
        commentStore.deleteCommentsForIdea(projectId, ideaId);

        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        billing.recordUsage(Billing.UsageType.POST_DELETED, project.getAccountId(), project.getProjectId());
    }

    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 1)
    @Override
    public void ideaDeleteBulkAdmin(String projectId, IdeaSearchAdmin ideaSearchAdmin) {
        sanitizeSearch(ideaSearchAdmin);

        sanitizer.searchTextForDelete(ideaSearchAdmin.getSearchText());

        // Limit is the maximum number of posts to delete. Without a limit, all matching posts are deleted.
        long limit = ideaSearchAdmin.getLimit() == null ? Long.MAX_VALUE : Math.max(0L, ideaSearchAdmin.getLimit());
        IdeaSearchAdmin pageSearch = ideaSearchAdmin.toBuilder()
                .sortBy(ideaSearchAdmin.getSortBy() == IdeaSearchAdmin.SortByEnum.RANDOM ? null : ideaSearchAdmin.getSortBy())
                .limit((long) DefaultDynamoDbProvider.DYNAMO_WRITE_BATCH_MAX_SIZE)
                .build();
        // Find all matches before deleting, deleting between pages shifts offset-based cursors
        Set<String> ideaIds = Sets.newLinkedHashSet();
        Optional<String> cursorOpt = Optional.empty();
        boolean hasProgress;
        do {
            SearchResponse searchResponse = ideaStore.searchIdeas(projectId, pageSearch, true, cursorOpt);
            hasProgress = ideaIds.addAll(searchResponse.getIdeaIds());
            cursorOpt = searchResponse.getCursorOpt();
        } while (cursorOpt.isPresent() && hasProgress && ideaIds.size() < limit);
        Iterables.partition(Iterables.limit(ideaIds, Ints.saturatedCast(limit)), DefaultDynamoDbProvider.DYNAMO_WRITE_BATCH_MAX_SIZE).forEach(ideaIdsBatch -> {
            ideaStore.markImportedIdeasDeleted(projectId, ImmutableList.copyOf(ideaIdsBatch));
            ideaStore.deleteIdeas(projectId, ImmutableList.copyOf(ideaIdsBatch));
            ideaIdsBatch.forEach(ideaId -> commentStore.deleteCommentsForIdea(projectId, ideaId));
        });
        String accountId = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .get();
        billing.recordUsage(Billing.UsageType.POST_DELETED, accountId, projectId);
    }

    @RolesAllowed({Role.PROJECT_MODERATOR})
    @Limit(requiredPermits = 1)
    @Override
    public IdeaDraftAdmin ideaDraftCreateAdmin(String projectId, IdeaCreateAdmin ideaCreateAdmin) {
        ideaCreateAdmin = sanitizeDraft(ideaCreateAdmin);
        String userId = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .get();

        return draftStore.setDraft(
                projectId,
                userId,
                Optional.empty(),
                ideaCreateAdmin).toIdeaDraftAdmin(sanitizer);
    }

    @RolesAllowed({Role.PROJECT_MODERATOR})
    @Limit(requiredPermits = 1)
    @Override
    public void ideaDraftDeleteAdmin(String projectId, String draftId) {
        String userId = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .get();

        draftStore.deleteDraft(projectId, userId, draftId);
    }

    @RolesAllowed({Role.PROJECT_MODERATOR})
    @Limit(requiredPermits = 1)
    @Override
    public IdeaDraftAdmin ideaDraftGetAdmin(String projectId, String draftId) {
        String userId = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .get();

        return draftStore.getDraft(projectId, userId, draftId)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Draft not found"))
                .toIdeaDraftAdmin(sanitizer);
    }

    @RolesAllowed({Role.PROJECT_MODERATOR})
    @Limit(requiredPermits = 1)
    @Override
    public IdeaDraftSearchResponse ideaDraftSearchAdmin(String projectId, IdeaDraftSearch ideaDraftSearch, @Nullable String cursor) {
        sanitizer.searchFilterIds(ideaDraftSearch.getFilterCategoryIds());
        String userId = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .get();

        DraftStore.SearchResponse searchResponse = draftStore.searchDrafts(projectId, userId, ideaDraftSearch, Optional.ofNullable(cursor));

        Sanitizer listSanitizer = sanitizer.forList();
        return new IdeaDraftSearchResponse(
                searchResponse.getCursorOpt().orElse(null),
                searchResponse.getDrafts().stream()
                        .map(draftModel -> draftModel.toIdeaDraftAdmin(listSanitizer))
                        .collect(ImmutableList.toImmutableList()));
    }

    @RolesAllowed({Role.PROJECT_MODERATOR})
    @Limit(requiredPermits = 1)
    @Override
    public void ideaDraftUpdateAdmin(String projectId, String draftId, IdeaCreateAdmin ideaCreateAdmin) {
        ideaCreateAdmin = sanitizeDraft(ideaCreateAdmin);
        String userId = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .get();

        draftStore.setDraft(
                projectId,
                userId,
                Optional.of(draftId),
                ideaCreateAdmin).toIdeaDraftAdmin(sanitizer);
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE})
    @Limit(requiredPermits = 100)
    @Override
    public void ideaSubscribeAdmin(String projectId, SubscriptionListenerIdea subscriptionListener) {
        webhookService.assertEnabled();
        outboundUrlGuard.validate(subscriptionListener.getListenerUrl(), "Listener URL");
        projectStore.addWebhookListener(projectId, new ProjectStore.WebhookListener(
                ResourceType.POST,
                subscriptionListener.getEventType().name(),
                subscriptionListener.getListenerUrl()));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE})
    @Limit(requiredPermits = 1)
    @Override
    public void ideaUnsubscribeAdmin(String projectId, SubscriptionListenerIdea subscriptionListener) {
        projectStore.removeWebhookListener(projectId, new ProjectStore.WebhookListener(
                ResourceType.POST,
                subscriptionListener.getEventType().name(),
                subscriptionListener.getListenerUrl()));
    }

    /**
     * Whether it is worth looking up what the user has given to a post. Posts merged in the past did not add the parent
     * to the bloom filter.
     */
    private static Predicate<IdeaModel> mightHaveSupported(UserModel user, @Nullable byte[] bloom) {
        Optional<BloomFilter<CharSequence>> bloomFilterOpt = Optional.ofNullable(bloom)
                .map(bytes -> BloomFilters.fromByteArray(bytes, Funnels.stringFunnel(Charsets.UTF_8)));
        return idea -> user.getUserId().equals(idea.getAuthorUserId())
                || !idea.getMergedPostIds().isEmpty()
                || bloomFilterOpt.isPresent() && bloomFilterOpt.get().mightContain(idea.getIdeaId());
    }

    private static ImmutableSet<String> filterIdeaIds(ImmutableCollection<IdeaModel> ideas, Predicate<IdeaModel> filter) {
        return ideas.stream()
                .filter(filter)
                .map(IdeaModel::getIdeaId)
                .collect(ImmutableSet.toImmutableSet());
    }

    private IdeaWithVote toIdeaWithVote(UserModel user, IdeaModel idea) {
        return toIdeasWithVotes(user, ImmutableList.of(idea)).get(0);
    }

    private static IdeaWithVote withReadableNotes(IdeaWithVote idea, Optional<String> adminNotesOpt) {
        return adminNotesOpt.isEmpty() ? idea : idea.toBuilder().adminNotes(adminNotesOpt.get()).build();
    }

    private ImmutableList<IdeaWithVote> toIdeasWithVotes(UserModel user, ImmutableCollection<IdeaModel> ideas) {
        ImmutableMap<String, VoteStore.VoteModel> voteResults = voteStore.voteSearch(user.getProjectId(), user.getUserId(),
                filterIdeaIds(ideas, mightHaveSupported(user, user.getVoteBloom())));
        ImmutableMap<String, VoteStore.ExpressModel> expressResults = voteStore.expressSearch(user.getProjectId(), user.getUserId(),
                filterIdeaIds(ideas, mightHaveSupported(user, user.getExpressBloom())));
        ImmutableMap<String, VoteStore.FundModel> fundResults = voteStore.fundSearch(user.getProjectId(), user.getUserId(),
                filterIdeaIds(ideas, mightHaveSupported(user, user.getFundBloom())));

        Sanitizer listSanitizer = sanitizer.forList();
        Function<IdeaModel, Optional<String>> adminNotesReader = adminNotesReader();
        return ideas.stream()
                .map(idea -> {
                    IdeaVote.IdeaVoteBuilder voteBuilder = IdeaVote.builder();
                    VoteStore.VoteModel voteModel = voteResults.get(idea.getIdeaId());
                    if (voteModel != null) {
                        voteBuilder.vote(VoteValue.fromValue(voteModel.getVote()).toVoteOption());
                    }
                    VoteStore.ExpressModel expressModel = expressResults.get(idea.getIdeaId());
                    if (expressModel != null) {
                        voteBuilder.expression(expressModel.getExpressions().asList());
                    }
                    VoteStore.FundModel fundModel = fundResults.get(idea.getIdeaId());
                    if (fundModel != null) {
                        voteBuilder.fundAmount(fundModel.getFundAmount());
                    }
                    return withReadableNotes(idea.toIdeaWithVote(
                            voteBuilder.build(),
                            listSanitizer), adminNotesReader.apply(idea));
                })
                .collect(ImmutableList.toImmutableList());
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(IdeaResource.class);
                Multibinder.newSetBinder(binder(), Object.class, Names.named(Application.RESOURCE_NAME)).addBinding()
                        .to(IdeaResource.class);
            }
        };
    }
}
