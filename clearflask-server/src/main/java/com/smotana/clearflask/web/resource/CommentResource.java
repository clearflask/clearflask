// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Charsets;
import com.google.common.base.Strings;
import com.google.common.collect.*;
import com.google.common.hash.BloomFilter;
import com.google.common.hash.Funnels;
import com.google.inject.AbstractModule;
import com.google.inject.Module;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.name.Names;
import com.smotana.clearflask.api.CommentAdminApi;
import com.smotana.clearflask.api.CommentApi;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.security.limiter.Limit;
import com.smotana.clearflask.store.*;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.ProjectStore.WebhookListener.ResourceType;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.store.VoteStore.VoteValue;
import com.smotana.clearflask.store.impl.DynamoElasticCommentStore;
import com.smotana.clearflask.util.BloomFilters;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.util.DeletedCommentIds;
import com.smotana.clearflask.web.util.WebhookService;
import lombok.extern.slf4j.Slf4j;

import javax.annotation.security.RolesAllowed;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.validation.Valid;
import javax.ws.rs.BadRequestException;
import javax.ws.rs.Path;
import javax.ws.rs.core.Response;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Slf4j
@Singleton
@Path(Application.RESOURCE_VERSION)
public class CommentResource extends AbstractResource implements CommentAdminApi, CommentApi {

    @VisibleForTesting
    static final int COMMENT_DEPTH_MAX = 50;

    @Inject
    private OutboundUrlGuard outboundUrlGuard;
    @Inject
    private DynamoElasticCommentStore.Config configCommentStore;
    @Inject
    private CommentStore commentStore;
    @Inject
    private DeletedCommentIds deletedCommentIds;
    @Inject
    private IdeaStore ideaStore;
    @Inject
    private UserStore userStore;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private VoteStore voteStore;
    @Inject
    private NotificationService notificationService;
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
    @Limit(requiredPermits = 10, challengeAfter = 50)
    @Override
    public CommentWithVote commentCreate(String projectId, String ideaId, CommentCreate create) {
        String content = sanitizer.content(create.getContent());

        String ideaIdOrMergedIdeaId = Strings.isNullOrEmpty(create.getMergedPostId()) ? ideaId : create.getMergedPostId();

        String userId = getExtendedPrincipal().flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt).map(UserStore.UserSession::getUserId).get();
        UserModel user = userStore.getUser(projectId, userId).orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED, "User not found"));
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        ConfigAdmin configAdmin = project.getVersionedConfigAdmin().getConfig();
        IdeaStore.IdeaModel idea = assertIdeaVisible(project, ideaStore.getIdea(projectId, ideaIdOrMergedIdeaId)
                .orElseThrow(() -> new BadRequestException("Cannot create comment, containing idea doesn't exist")));
        // Comments of a merged post are shown under the post it was merged into, whose settings then apply
        assertCommentingAllowed(project, Optional.ofNullable(Strings.emptyToNull(idea.getMergedToPostId()))
                .flatMap(parentIdeaId -> ideaStore.getIdea(projectId, parentIdeaId))
                .map(parentIdea -> assertIdeaVisible(project, parentIdea))
                .orElse(idea));
        Optional<CommentModel> parentCommentOpt = Optional.ofNullable(Strings.emptyToNull(create.getParentCommentId()))
                .map(deletedCommentIds::resolve)
                .map(parentCommentId -> commentStore.getComment(projectId, ideaIdOrMergedIdeaId, parentCommentId)
                        .orElseThrow(() -> new BadRequestException("Cannot create comment, parent comment doesn't exist")));
        ImmutableList<String> parentCommentIds = parentCommentOpt.map(parentComment -> ImmutableList.<String>builder()
                        .addAll(parentComment.getParentCommentIds())
                        .add(parentComment.getCommentId())
                        .build())
                .orElse(ImmutableList.of());
        assertCommentDepthAllowed(parentCommentIds);
        CommentModel commentModel = commentStore.createCommentAndUpvote(new CommentModel(
                        projectId,
                        ideaIdOrMergedIdeaId,
                        commentStore.genCommentId(),
                        parentCommentIds,
                        parentCommentIds.size(),
                        0,
                        user.getUserId(),
                        user.getName(),
                        user.getIsMod(),
                        user.getPic(),
                        user.getPicUrl(),
                        Instant.now(),
                        null,
                        content,
                        0,
                        0))
                .getCommentModel();
        notificationService.onCommentReply(
                configAdmin,
                idea,
                parentCommentOpt,
                commentModel,
                user);
        billing.recordUsage(Billing.UsageType.COMMENT, project.getAccountId(), projectId, user);
        gitHubStore.cfCommentCreatedAsync(project, idea, commentModel, user);
        jiraStore.cfCommentCreatedAsync(project, idea, commentModel, user);
        slackStore.cfCommentCreatedAsync(project, idea, commentModel, user);
        gitLabStore.cfCommentCreatedAsync(project, idea, commentModel, user);
        webhookService.eventCommentNew(idea, commentModel, user);
        return commentModel.toCommentWithVote(VoteOption.UPVOTE, sanitizer, commentModel.getCommentId(), Optional.ofNullable(Strings.emptyToNull(create.getParentCommentId())));
    }

    private void assertCommentingAllowed(Project project, IdeaStore.IdeaModel idea) {
        if (isProjectModOrAdmin()) {
            return;
        }
        boolean isDisabledByCategory = project.getCategory(idea.getCategoryId())
                .map(category -> category.getSupport().getComment() == Boolean.FALSE)
                .orElse(false);
        boolean isDisabledByStatus = Optional.ofNullable(idea.getStatusId())
                .flatMap(statusId -> project.getStatus(idea.getCategoryId(), statusId))
                .map(IdeaStatus::getDisableComments)
                .orElse(false);
        if (isDisabledByCategory || isDisabledByStatus) {
            throw new ApiException(Response.Status.FORBIDDEN, "Comments are not allowed");
        }
    }

    private void assertCommentDepthAllowed(ImmutableList<String> parentCommentIds) {
        if (parentCommentIds.size() > COMMENT_DEPTH_MAX) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Too many nested replies");
        }
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 10, challengeAfter = 50)
    @Override
    public CommentWithVote commentCreateAdmin(String projectId, String ideaId, CommentCreateAdmin create) {
        String content = sanitizer.content(create.getContent());

        // Validate authorUserId
        if (Strings.isNullOrEmpty(create.getAuthorUserId())) {
            throw new BadRequestException("Author user ID is required");
        }

        String ideaIdOrMergedIdeaId = Strings.isNullOrEmpty(create.getMergedPostId()) ? ideaId : create.getMergedPostId();

        UserModel user = userStore.getUser(projectId, create.getAuthorUserId())
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "User not found"));
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        ConfigAdmin configAdmin = project.getVersionedConfigAdmin().getConfig();
        IdeaStore.IdeaModel idea = ideaStore.getIdea(projectId, ideaIdOrMergedIdeaId)
                .orElseThrow(() -> new BadRequestException("Cannot create comment, containing idea doesn't exist"));
        Optional<CommentModel> parentCommentOpt = Optional.ofNullable(Strings.emptyToNull(create.getParentCommentId()))
                .map(deletedCommentIds::resolve)
                .map(parentCommentId -> commentStore.getComment(projectId, ideaIdOrMergedIdeaId, parentCommentId)
                        .orElseThrow(() -> new BadRequestException("Cannot create comment, parent comment doesn't exist")));
        ImmutableList<String> parentCommentIds = parentCommentOpt.map(parentComment -> ImmutableList.<String>builder()
                        .addAll(parentComment.getParentCommentIds())
                        .add(parentComment.getCommentId())
                        .build())
                .orElse(ImmutableList.of());
        assertCommentDepthAllowed(parentCommentIds);
        CommentModel commentModel = commentStore.createCommentAndUpvote(new CommentModel(
                        projectId,
                        ideaIdOrMergedIdeaId,
                        commentStore.genCommentId(),
                        parentCommentIds,
                        parentCommentIds.size(),
                        0,
                        user.getUserId(),
                        user.getName(),
                        user.getIsMod(),
                        user.getPic(),
                        user.getPicUrl(),
                        Instant.now(),
                        null,
                        content,
                        0,
                        0))
                .getCommentModel();
        notificationService.onCommentReply(
                configAdmin,
                idea,
                parentCommentOpt,
                commentModel,
                user);
        billing.recordUsage(Billing.UsageType.COMMENT, project.getAccountId(), projectId, user);
        gitHubStore.cfCommentCreatedAsync(project, idea, commentModel, user);
        jiraStore.cfCommentCreatedAsync(project, idea, commentModel, user);
        slackStore.cfCommentCreatedAsync(project, idea, commentModel, user);
        gitLabStore.cfCommentCreatedAsync(project, idea, commentModel, user);
        webhookService.eventCommentNew(idea, commentModel, user);
        // The author's vote is not the vote of whoever created the comment on their behalf
        boolean isAuthor = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .filter(user.getUserId()::equals)
                .isPresent();
        return commentModel.toCommentWithVote(isAuthor ? VoteOption.UPVOTE : null, sanitizer, commentModel.getCommentId(), Optional.ofNullable(Strings.emptyToNull(create.getParentCommentId())));
    }

    @RolesAllowed({Role.PROJECT_ANON})
    @Limit(requiredPermits = 10)
    @Override
    public IdeaCommentSearchResponse ideaCommentSearch(String projectId, String ideaId, IdeaCommentSearch ideaCommentSearch) {
        sanitizer.id(ideaCommentSearch.getParentCommentId());
        sanitizer.searchExcludeIds(ideaCommentSearch.getExcludeChildrenCommentIds());
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        IdeaStore.IdeaModel idea = ideaStore.getIdea(projectId, ideaId)
                .filter(ideaModel -> isIdeaReadable(project, ideaModel))
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Post not found"));
        Optional<String> parentCommentIdOpt = Optional.ofNullable(Strings.emptyToNull(ideaCommentSearch.getParentCommentId()));
        List<String> excludeChildrenCommentIds = ideaCommentSearch.getExcludeChildrenCommentIds() == null
                ? ImmutableList.of() : ideaCommentSearch.getExcludeChildrenCommentIds();
        ImmutableSet<String> mergedPostIds = filterReadableIdeaIds(project, ideaStore, idea.getMergedPostIds());
        ImmutableSet<CommentModel> comments = commentStore.getCommentsForPost(
                projectId,
                ideaId,
                mergedPostIds,
                parentCommentIdOpt.map(deletedCommentIds::resolve),
                excludeChildrenCommentIds.stream().map(deletedCommentIds::resolve).collect(ImmutableSet.toImmutableSet()),
                getCommentsReadableUntil(project, ideaStore, idea));
        return new IdeaCommentSearchResponse(toCommentWithVotesAndAddMergedPostsAsComments(
                projectId,
                comments,
                Optional.of(ideaId),
                // Merged posts are shown at the top level, not among the replies to a comment
                parentCommentIdOpt.isPresent() ? ImmutableSet.of() : mergedPostIds,
                configCommentStore.searchSubsequentFetchMax(),
                excludeChildrenCommentIds,
                deletedCommentIds.present(projectId, comments, Stream.concat(parentCommentIdOpt.stream(), excludeChildrenCommentIds.stream())
                        .collect(ImmutableSet.toImmutableSet()))));
    }

    @RolesAllowed({Role.COMMENT_OWNER})
    @Limit(requiredPermits = 1, challengeAfter = 100)
    @Override
    public Comment commentUpdate(String projectId, String ideaId, String commentId, CommentUpdate update) {
        update = update.toBuilder()
                .content(sanitizer.content(update.getContent()))
                .build();
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        IdeaStore.IdeaModel idea = assertIdeaVisible(project, ideaStore.getIdea(projectId, ideaId)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Post not found")));

        CommentStore.CommentAndIndexingFuture<?> commentAndFuture = commentStore.updateComment(projectId, ideaId, commentId, Instant.now(), update, Optional.of(isCurrentUserMod(userStore, projectId)));
        CommentModel commentModel = commentAndFuture.getCommentModel();

        // Propagate comment update to Slack
        UserStore.UserModel author = userStore.getUser(projectId, commentModel.getAuthorUserId())
                .orElse(null);
        slackStore.cfCommentUpdatedAsync(project, idea, commentModel, author);

        return toComment(commentModel);
    }

    @RolesAllowed({Role.COMMENT_OWNER})
    @Limit(requiredPermits = 1)
    @Override
    public Comment commentDelete(String projectId, String ideaId, String commentId) {
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        ideaStore.getIdea(projectId, ideaId).ifPresent(idea -> assertIdeaVisible(project, idea));
        return toComment(commentStore.markAsDeletedComment(projectId, ideaId, commentId)
                .getCommentModel());
    }

    @RolesAllowed({Role.PROJECT_ANON})
    @Limit(requiredPermits = 10)
    @Override
    public CommentSearchResponse commentSearch(String projectId, CommentSearch commentSearch, String cursor) {
        CommentStore.SearchCommentsResponse response = commentStore.searchComments(
                projectId,
                CommentSearchAdmin.builder()
                        .filterAuthorId(commentSearch.getFilterAuthorId())
                        .limit(commentSearch.getLimit())
                        .build(),
                false,
                Optional.ofNullable(Strings.emptyToNull(cursor)));
        ImmutableList<CommentModel> comments = filterCommentsOnUnreadablePosts(projectId, response.getComments());
        return new CommentSearchResponse(
                response.getCursorOpt().orElse(null),
                toCommentWithVotes(projectId, comments, deletedCommentIds.present(projectId, comments, ImmutableSet.of())));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 1)
    @Override
    public Comment commentDeleteAdmin(String projectId, String ideaId, String commentId) {
        return toComment(commentStore.markAsDeletedComment(projectId, ideaId, commentId)
                .getCommentModel());
    }

    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 10)
    @Override
    public HistogramResponse commentHistogramAdmin(String projectId, HistogramSearchAdmin histogramSearchAdmin) {
        return commentStore.histogram(projectId, histogramSearchAdmin);
    }

    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 1)
    @Override
    public CommentSearchResponse commentSearchAdmin(String projectId, @Valid CommentSearchAdmin commentSearchAdmin, String cursor) {
        sanitizer.searchText(commentSearchAdmin.getSearchText());

        CommentStore.SearchCommentsResponse response = commentStore.searchComments(
                projectId,
                commentSearchAdmin,
                false,
                Optional.ofNullable(Strings.emptyToNull(cursor)));
        return new CommentSearchResponse(
                response.getCursorOpt().orElse(null),
                toCommentWithVotes(projectId, response.getComments(), DeletedCommentIds.asStored()));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE})
    @Limit(requiredPermits = 100)
    @Override
    public void commentSubscribeAdmin(String projectId, SubscriptionListenerComment subscriptionListener) {
        webhookService.assertEnabled();
        outboundUrlGuard.validate(subscriptionListener.getListenerUrl(), "Listener URL");
        projectStore.addWebhookListener(projectId, new ProjectStore.WebhookListener(
                ResourceType.COMMENT,
                subscriptionListener.getEventType().name(),
                subscriptionListener.getListenerUrl()));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE})
    @Limit(requiredPermits = 1)
    @Override
    public void commentUnsubscribeAdmin(String projectId, SubscriptionListenerComment subscriptionListener) {
        projectStore.removeWebhookListener(projectId, new ProjectStore.WebhookListener(
                ResourceType.COMMENT,
                subscriptionListener.getEventType().name(),
                subscriptionListener.getListenerUrl()));
    }

    /**
     * Drops comments belonging to posts the caller cannot read.
     */
    private ImmutableList<CommentModel> filterCommentsOnUnreadablePosts(String projectId, ImmutableCollection<CommentModel> comments) {
        if (comments.isEmpty() || isProjectModOrAdmin()) {
            return ImmutableList.copyOf(comments);
        }
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        ImmutableMap<String, IdeaStore.IdeaModel> ideas = ideaStore.getIdeas(projectId, comments.stream()
                .map(CommentModel::getIdeaId)
                .collect(ImmutableSet.toImmutableSet()));
        Predicate<IdeaStore.IdeaModel> isReadable = ideaReadableFilter(project);
        Map<String, Optional<Instant>> readableUntilByIdeaId = ideas.values().stream()
                .filter(isReadable)
                .collect(Collectors.toMap(IdeaStore.IdeaModel::getIdeaId, idea -> getCommentsReadableUntil(project, ideaStore, idea)));
        return comments.stream()
                // A post that cannot be fetched is also filtered out, fail closed
                .filter(comment -> readableUntilByIdeaId.containsKey(comment.getIdeaId()))
                .filter(comment -> readableUntilByIdeaId.get(comment.getIdeaId())
                        .filter(comment.getCreated()::isAfter)
                        .isEmpty())
                .collect(ImmutableList.toImmutableList());
    }

    private Comment toComment(CommentModel comment) {
        return comment.toComment(sanitizer, deletedCommentIds.present(comment.getProjectId(), ImmutableSet.of(comment), ImmutableSet.of())
                .parentCommentId(comment));
    }

    private ImmutableList<CommentWithVote> toCommentWithVotes(String projectId, ImmutableCollection<CommentModel> comments, DeletedCommentIds.Presenter idPresenter) {
        return toCommentWithVotesAndAddMergedPostsAsComments(projectId, comments, Optional.empty(), ImmutableSet.of(), 0, ImmutableList.of(), idPresenter);
    }

    private ImmutableList<CommentWithVote> toCommentWithVotesAndAddMergedPostsAsComments(String projectId, ImmutableCollection<CommentModel> comments, Optional<String> parentIdeaIdOpt, ImmutableSet<String> mergedPostIds, int fillUntilResultSize, List<String> excludeMergedPostIds, DeletedCommentIds.Presenter idPresenter) {
        Optional<UserModel> userOpt = getExtendedPrincipal().flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserStore.UserSession::getUserId)
                .flatMap(userId -> userStore.getUser(projectId, userId));
        Map<String, VoteOption> voteResults = ImmutableMap.of();
        if (userOpt.isPresent()) {
            Optional<BloomFilter<CharSequence>> bloomFilterOpt = userOpt.map(UserModel::getCommentVoteBloom)
                    .map(bytes -> BloomFilters.fromByteArray(bytes, Funnels.stringFunnel(Charsets.UTF_8)));
            voteResults = Maps.transformValues(
                    voteStore.voteSearch(projectId, userOpt.get().getUserId(), comments.stream()
                            .filter(comment -> userOpt.get().getUserId().equals(comment.getAuthorUserId())
                                    || bloomFilterOpt.isPresent() && bloomFilterOpt.get().mightContain(comment.getCommentId()))
                            .map(CommentModel::getCommentId)
                            .collect(ImmutableSet.toImmutableSet())
                    ), v -> v == null ? null : VoteValue.fromValue(v.getVote()).toVoteOption());
        }

        Sanitizer listSanitizer = sanitizer.forList();
        Set<String> additionalMergedPostIds = Sets.newHashSet();
        Map<String, VoteOption> finalVoteResults = voteResults;
        ImmutableList<CommentWithVote> commentsWithVote = comments.stream().map(comment -> comment.toCommentWithVote(
                        finalVoteResults.get(comment.getCommentId()),
                        listSanitizer,
                        idPresenter.commentId(comment),
                        // When a post is merged into another one,
                        // top level comments for the other merged posts should be
                        // repointed to a mocked up comment representing the merged post
                        parentIdeaIdOpt
                                .filter(parentIdeaId -> comment.getLevel() == 0
                                        && !parentIdeaId.equals(comment.getIdeaId()))
                                .map(parentIdeaId -> {
                                    additionalMergedPostIds.add(comment.getIdeaId());
                                    return comment.getIdeaId();
                                })
                                .or(() -> idPresenter.parentCommentId(comment))))
                .collect(ImmutableList.toImmutableList());

        for (String mergedPostId : mergedPostIds) {
            if (excludeMergedPostIds.contains(mergedPostId)) {
                continue;
            }
            if (fillUntilResultSize <= (commentsWithVote.size() + additionalMergedPostIds.size())) {
                break;
            }
            additionalMergedPostIds.add(mergedPostId);
        }

        if (additionalMergedPostIds.isEmpty() || !parentIdeaIdOpt.isPresent()) {
            return commentsWithVote;
        } else {
            return Stream.concat(
                            commentsWithVote.stream(),
                            ideaStore.getIdeas(projectId, ImmutableSet.copyOf(additionalMergedPostIds)).values().stream()
                                    .map(mergedIdea -> mergedPostAsComment(parentIdeaIdOpt.get(), mergedIdea, listSanitizer)))
                    .collect(ImmutableList.toImmutableList());
        }
    }

    private CommentWithVote mergedPostAsComment(String parentIdeaId, IdeaStore.IdeaModel idea, Sanitizer sanitizer) {
        return new CommentWithVote(
                parentIdeaId,
                idea.getIdeaId(),
                null,
                idea.getChildCommentCount(),
                idea.getAuthorUserId(),
                idea.getAuthorName(),
                idea.getAuthorIsMod(),
                idea.getAuthorPic(),
                sanitizer.signPicUrl(idea.getProjectId(), idea.getAuthorPicUrl()),
                idea.getCreated(),
                null,
                idea.getIdeaId(),
                idea.getTitle(),
                idea.getMergedToPostTime(),
                idea.getDescriptionSanitized(sanitizer),
                idea.getVoteValue() == null ? 0L : idea.getVoteValue(),
                null);
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(CommentResource.class);
                Multibinder.newSetBinder(binder(), Object.class, Names.named(Application.RESOURCE_NAME)).addBinding()
                        .to(CommentResource.class);
            }
        };
    }
}
