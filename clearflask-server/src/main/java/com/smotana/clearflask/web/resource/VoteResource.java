// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.CharMatcher;
import com.google.common.base.Charsets;
import com.google.common.base.Strings;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Maps;
import com.google.common.hash.BloomFilter;
import com.google.common.hash.Funnels;
import com.google.inject.AbstractModule;
import com.google.inject.Module;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.name.Names;
import com.smotana.clearflask.api.VoteAdminApi;
import com.smotana.clearflask.api.VoteApi;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.security.limiter.Limit;
import com.smotana.clearflask.store.*;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore.IdeaAndExpressionsAndIndexingFuture;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.IdeaStore.IdeaTransactionAndIndexingFuture;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.store.VoteStore.FundModel;
import com.smotana.clearflask.store.VoteStore.VoteValue;
import com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider;
import com.smotana.clearflask.util.BloomFilters;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.util.DeletedCommentIds;
import com.smotana.clearflask.web.util.WebhookService;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.StringUtils;

import javax.annotation.Nullable;
import javax.annotation.security.RolesAllowed;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.ws.rs.BadRequestException;
import javax.ws.rs.Path;
import javax.ws.rs.core.Response;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

@Slf4j
@Singleton
@Path(Application.RESOURCE_VERSION)
public class VoteResource extends AbstractResource implements VoteApi, VoteAdminApi {

    /** Longest emoji sequences have around 15 chars */
    @VisibleForTesting
    static final int EXPRESSION_LENGTH_MAX = 32;
    /** The only emoji classified as a letter */
    private static final int INFORMATION_EMOJI = 0x2139;

    @Inject
    private ProjectStore projectStore;
    @Inject
    private VoteStore voteStore;
    @Inject
    private IdeaStore ideaStore;
    @Inject
    private UserStore userStore;
    @Inject
    private CommentStore commentStore;
    @Inject
    private DeletedCommentIds deletedCommentIds;
    @Inject
    private Billing billing;
    @Inject
    private WebhookService webhookService;

    @RolesAllowed({Role.PROJECT_USER})
    @Limit(requiredPermits = 1)
    @Override
    public UserMe categorySubscribe(String projectId, String categoryId, Boolean subscribe) {
        String userId = getExtendedPrincipal().flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .get();

        // Ensure subscriptions are allowed for this category
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST, "Project does not exist"));
        Category category = project.getCategory(categoryId)
                .orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST, "Category does not exist"));
        Subscription subscription = Optional.ofNullable(category.getSubscription())
                .orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST, "Subscriptions not allowed"));

        VoteValue newVote = subscribe == Boolean.TRUE ? VoteValue.Upvote : VoteValue.None;
        VoteValue prevVote = voteStore.vote(projectId, userId, categoryId, newVote);

        UserModel user = newVote.equals(prevVote)
                ? userStore.getUser(projectId, userId).get()
                : userStore.updateSubscription(projectId, userId, categoryId, subscribe == Boolean.TRUE);

        return user.toUserMe(project.getIntercomEmailToIdentityFun(), sanitizer);
    }

    @RolesAllowed({Role.PROJECT_USER})
    @Limit(requiredPermits = 5)
    @Override
    public CommentVoteGetOwnResponse commentVoteGetOwn(String projectId, List<String> commentIds, List<String> myOwnCommentIds) {
        UserModel user = getExtendedPrincipal().flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .flatMap(userId -> userStore.getUser(projectId, userId))
                .get();

        Optional<BloomFilter<CharSequence>> bloomFilterOpt = Optional.ofNullable(user.getCommentVoteBloom())
                .map(bytes -> BloomFilters.fromByteArray(bytes, Funnels.stringFunnel(Charsets.UTF_8)));
        Map<String, VoteOption> votesByCommentId = Maps.transformValues(
                voteStore.voteSearch(projectId, user.getUserId(), commentIds.stream()
                        .filter(commentId -> myOwnCommentIds.contains(commentId)
                                || bloomFilterOpt.isPresent() && bloomFilterOpt.get().mightContain(commentId))
                        .collect(ImmutableSet.toImmutableSet())), voteModel -> VoteValue.fromValue(voteModel.getVote()).toVoteOption());
        return new CommentVoteGetOwnResponse(votesByCommentId);
    }

    @RolesAllowed({Role.PROJECT_USER})
    @Limit(requiredPermits = 10, challengeAfter = 50)
    @Override
    public CommentVoteUpdateResponse commentVoteUpdate(String projectId, String ideaId, String commentId, CommentVoteUpdate commentVoteUpdate) {
        String userId = getExtendedPrincipal().flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId).orElseThrow(BadRequestException::new);
        Project project = projectStore.getProject(projectId, true).orElseThrow(BadRequestException::new);
        IdeaModel idea = assertIdeaVisible(project, ideaStore.getIdea(projectId, ideaId).orElseThrow(BadRequestException::new));
        Optional<Instant> readableUntilOpt = getCommentsReadableUntil(project, ideaStore, idea);
        if (readableUntilOpt.isPresent() && commentStore.getComment(projectId, ideaId, commentId)
                .filter(comment -> !comment.getCreated().isAfter(readableUntilOpt.get()))
                .isEmpty()) {
            throw new ApiException(Response.Status.NOT_FOUND, "Comment not found");
        }

        VoteValue vote = VoteValue.fromVoteOption(commentVoteUpdate.getVote());
        CommentModel comment = commentStore.voteComment(projectId, ideaId, commentId, userId, vote)
                .getCommentModel();

        return new CommentVoteUpdateResponse(comment.toCommentWithVote(
                vote.toVoteOption(),
                sanitizer,
                comment.getCommentId(),
                deletedCommentIds.present(projectId, ImmutableSet.of(comment), ImmutableSet.of(commentId)).parentCommentId(comment)));
    }

    @RolesAllowed({Role.PROJECT_USER})
    @Limit(requiredPermits = 5)
    @Override
    public IdeaVoteGetOwnResponse ideaVoteGetOwn(String projectId, List<String> ideaIds, List<String> myOwnIdeaIds) {
        UserModel user = getExtendedPrincipal().flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .flatMap(userId -> userStore.getUser(projectId, userId))
                .get();

        // Bloom filters of the user are not consulted, they miss support moved here by merges in the past
        ImmutableSet<String> ideaIdsUnique = ImmutableSet.copyOf(ideaIds);
        Map<String, VoteOption> votesByIdeaId = Maps.transformValues(
                searchInBatches(ideaIdsUnique, batch -> voteStore.voteSearch(projectId, user.getUserId(), batch)),
                voteModel -> VoteValue.fromValue(voteModel.getVote()).toVoteOption());
        Map<String, List<String>> expressionByIdeaId = Maps.transformValues(
                searchInBatches(ideaIdsUnique, batch -> voteStore.expressSearch(projectId, user.getUserId(), batch)),
                expressModel -> expressModel.getExpressions().asList());
        Map<String, Long> fundAmountByIdeaId = Maps.transformValues(
                searchInBatches(ideaIdsUnique, batch -> voteStore.fundSearch(projectId, user.getUserId(), batch)),
                FundModel::getFundAmount);

        return new IdeaVoteGetOwnResponse(
                votesByIdeaId,
                expressionByIdeaId,
                fundAmountByIdeaId);
    }

    private static <T> ImmutableMap<String, T> searchInBatches(ImmutableSet<String> ideaIds, Function<ImmutableSet<String>, ImmutableMap<String, T>> search) {
        ImmutableMap.Builder<String, T> results = ImmutableMap.builder();
        Iterables.partition(ideaIds, DefaultDynamoDbProvider.DYNAMO_READ_BATCH_MAX_SIZE)
                .forEach(batch -> results.putAll(search.apply(ImmutableSet.copyOf(batch))));
        return results.build();
    }

    @RolesAllowed({Role.PROJECT_USER})
    @Limit(requiredPermits = 10, challengeAfter = 50)
    @Override
    public IdeaVoteUpdateResponse ideaVoteUpdate(String projectId, String ideaId, IdeaVoteUpdate voteUpdate) {
        String userId = getExtendedPrincipal().flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId).orElseThrow(BadRequestException::new);
        Project project = projectStore.getProject(projectId, true).orElseThrow(BadRequestException::new);
        IdeaModel idea = assertIdeaVisible(project, ideaStore.getIdea(projectId, ideaId).orElseThrow(BadRequestException::new));

        if (!Strings.isNullOrEmpty(idea.getMergedToPostId())) {
            throw new ApiException(Response.Status.BAD_REQUEST, isMergedToUnreadable(project, ideaStore, idea)
                    ? "Voting not allowed" : "Cannot change a merged post");
        }

        // Validate before applying anything to avoid a partial update
        if (voteUpdate.getFundDiff() != null) {
            assertCreditAmountInRange(voteUpdate.getFundDiff());
        }
        assertExpressionAllowed(project, idea, userId, voteUpdate.getExpressions());

        Optional<VoteOption> voteOptionOpt = Optional.empty();
        if (voteUpdate.getVote() != null) {
            VoteValue voteValue = VoteValue.fromVoteOption(voteUpdate.getVote());
            if (!project.isVotingAllowed(voteValue, idea.getCategoryId(), Optional.ofNullable(idea.getStatusId()))) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Voting not allowed");
            }
            idea = ideaStore.voteIdea(projectId, ideaId, userId, voteValue)
                    .getIdea();
            voteOptionOpt = Optional.of(voteUpdate.getVote());
        }

        Optional<ImmutableSet<String>> expressionOpt = Optional.empty();
        if (voteUpdate.getExpressions() != null) {
            if (!project.isExpressingAllowed(idea.getCategoryId(), Optional.ofNullable(idea.getStatusId()))) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Expressions not allowed");
            }

            String categoryId = idea.getCategoryId();
            Expressing expressing = project.getCategory(categoryId)
                    .orElseThrow(BadRequestException::new)
                    .getSupport()
                    .getExpress();
            if (expressing == null) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Expressions not allowed");
            }
            if (expressing.getLimitEmojiSet() != null && expressing.getLimitEmojiSet().stream().noneMatch(e -> e.getDisplay().equals(voteUpdate.getExpressions().getExpression()))) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Expression not allowed");
            }

            IdeaAndExpressionsAndIndexingFuture result;
            boolean actionIsSetOrUnset = (voteUpdate.getExpressions().getAction() == IdeaVoteUpdateExpressions.ActionEnum.SET
                    || voteUpdate.getExpressions().getAction() == IdeaVoteUpdateExpressions.ActionEnum.UNSET);
            boolean actionIsSetOrAdd = (voteUpdate.getExpressions().getAction() == IdeaVoteUpdateExpressions.ActionEnum.SET
                    || voteUpdate.getExpressions().getAction() == IdeaVoteUpdateExpressions.ActionEnum.ADD);
            if (actionIsSetOrUnset || expressing.getLimitEmojiPerIdea() == Boolean.TRUE) {
                result = ideaStore.expressIdeaSet(projectId, ideaId, userId,
                        e -> project.getCategoryExpressionWeight(categoryId, e),
                        actionIsSetOrAdd ? Optional.of(voteUpdate.getExpressions().getExpression()) : Optional.empty());
            } else if (actionIsSetOrAdd) {
                result = ideaStore.expressIdeaAdd(projectId, ideaId, userId,
                        e -> project.getCategoryExpressionWeight(categoryId, e),
                        voteUpdate.getExpressions().getExpression());
            } else {
                result = ideaStore.expressIdeaRemove(projectId, ideaId, userId,
                        e -> project.getCategoryExpressionWeight(categoryId, e),
                        voteUpdate.getExpressions().getExpression());
            }
            idea = result.getIdea();
            expressionOpt = Optional.of(result.getExpressions());
        }

        Optional<Long> fundAmountOpt = Optional.empty();
        Optional<Transaction> transactionOpt = Optional.empty();
        Optional<Balance> balanceOpt = Optional.empty();
        if (voteUpdate.getFundDiff() != null && voteUpdate.getFundDiff() != 0L) {
            if (!project.isFundingAllowed(idea.getCategoryId(), Optional.ofNullable(idea.getStatusId()))
                    && !(voteUpdate.getFundDiff() < 0 && isRefundAllowed(project, idea))) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Funding not allowed");
            }
            boolean isIdeaAuthor = userId.equals(idea.getAuthorUserId());
            Optional<String> updateBloomWithIdeaIdOpt = isIdeaAuthor ? Optional.empty() : Optional.of(ideaId);
            String transactionType = TransactionType.VOTE.name().toLowerCase();
            String summary = "Funding for " + StringUtils.abbreviate(idea.getTitle(), 40);
            UserStore.UserAndIndexingFuture updateUserBalanceResponse;
            IdeaTransactionAndIndexingFuture fundIdeaResponse;
            if (voteUpdate.getFundDiff() > 0) {
                // For funding, first take from user, then give to idea
                updateUserBalanceResponse = userStore.updateUserBalance(projectId, userId, -voteUpdate.getFundDiff(), updateBloomWithIdeaIdOpt);
                // Note: here is a critical time when funds have been taken but not yet given
                fundIdeaResponse = ideaStore.fundIdea(projectId, ideaId, userId, voteUpdate.getFundDiff(), transactionType, summary);
            } else {
                // For *RE*funding, first take from idea, then give to user
                fundIdeaResponse = ideaStore.fundIdea(projectId, ideaId, userId, voteUpdate.getFundDiff(), transactionType, summary);
                // Note: here is a critical time when funds have been taken but not yet given
                updateUserBalanceResponse = userStore.updateUserBalance(projectId, userId, -voteUpdate.getFundDiff(), updateBloomWithIdeaIdOpt);
            }
            balanceOpt = Optional.of(updateUserBalanceResponse.getUser().toBalance());
            transactionOpt = Optional.of(fundIdeaResponse.getTransaction().toTransaction());
            fundAmountOpt = Optional.of(fundIdeaResponse.getIdeaFundAmount());
            idea = fundIdeaResponse.getIdea();
        }

        billing.recordUsage(Billing.UsageType.VOTE, project.getAccountId(), project.getProjectId(), userId);
        IdeaModel ideaModel = idea;
        Supplier<UserModel> userSupplier = Suppliers.memoize(() -> userStore.getUser(projectId, userId).get());
        voteOptionOpt.ifPresent(voteOption -> webhookService.eventPostVoteChanged(ideaModel, userSupplier, voteOption));
        expressionOpt.ifPresent(expressions -> webhookService.eventPostExpressionsChanged(ideaModel, userSupplier, expressions));
        fundAmountOpt.ifPresent(fund -> webhookService.eventPostFundingChanged(ideaModel, userSupplier, voteUpdate.getFundDiff()));

        return new IdeaVoteUpdateResponse(
                new IdeaVote(
                        voteOptionOpt.orElse(null),
                        expressionOpt.map(ImmutableList::copyOf).orElse(null),
                        fundAmountOpt.orElse(null)),
                toIdeaWithReadableNotes(withReadableReferences(project, ideaStore, idea)),
                balanceOpt.orElse(null),
                transactionOpt.orElse(null));
    }

    /**
     * Credits can be taken back even if posts of the category cannot be funded anymore, unless the status keeps them.
     */
    private boolean isRefundAllowed(Project project, IdeaModel idea) {
        return Optional.ofNullable(idea.getStatusId())
                .flatMap(statusId -> project.getStatus(idea.getCategoryId(), statusId))
                .map(IdeaStatus::getDisableFunding)
                .orElse(false) != Boolean.TRUE;
    }

    /**
     * Without a configured set of allowed emoji, limits what can be added to a post. Removal is always allowed.
     */
    private void assertExpressionAllowed(Project project, IdeaModel idea, String userId, @Nullable IdeaVoteUpdateExpressions expressions) {
        if (expressions == null
                || (expressions.getAction() != IdeaVoteUpdateExpressions.ActionEnum.SET
                && expressions.getAction() != IdeaVoteUpdateExpressions.ActionEnum.ADD)) {
            return;
        }
        Optional<Expressing> expressingOpt = project.getCategory(idea.getCategoryId())
                .map(Category::getSupport)
                .map(Support::getExpress);
        if (expressingOpt.map(Expressing::getLimitEmojiSet).isPresent()) {
            return;
        }
        String expression = expressions.getExpression();
        if (Strings.isNullOrEmpty(expression)
                || expression.length() > EXPRESSION_LENGTH_MAX
                || CharMatcher.ascii().matchesAllOf(expression)
                || expression.codePoints().anyMatch(VoteResource::isText)) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Expression not allowed");
        }
        if (idea.getExpressions() != null
                && idea.getExpressions().getOrDefault(expression, 0L) <= 0L
                && idea.getExpressions().values().stream().filter(count -> count > 0L).count() >= IdeaStore.EXPRESSIONS_PER_IDEA_MAX) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Too many different expressions");
        }
        // Otherwise a single user could use up the limit of the entire post
        boolean replacesPrevious = expressions.getAction() == IdeaVoteUpdateExpressions.ActionEnum.SET
                || expressingOpt.map(Expressing::getLimitEmojiPerIdea).orElse(false);
        if (!replacesPrevious) {
            ImmutableSet<String> userExpressions = Optional.ofNullable(voteStore.expressSearch(idea.getProjectId(), userId, ImmutableSet.of(idea.getIdeaId())).get(idea.getIdeaId()))
                    .map(VoteStore.ExpressModel::getExpressions)
                    .orElse(ImmutableSet.of());
            if (userExpressions.size() >= IdeaStore.EXPRESSIONS_PER_USER_MAX && !userExpressions.contains(expression)) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Too many different expressions");
            }
        }
    }

    private static boolean isText(int codePoint) {
        return codePoint != INFORMATION_EMOJI
                && (Character.isLetter(codePoint)
                || Character.isWhitespace(codePoint)
                || Character.isSpaceChar(codePoint)
                || Character.isISOControl(codePoint));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 10)
    @Override
    public IdeaVoteUpdateAdminResponse ideaVoteUpdateAdmin(String projectId, String ideaId, IdeaVoteUpdateAdmin voteUpdateAdmin) {
        Project project = projectStore.getProject(projectId, true).orElseThrow(BadRequestException::new);
        IdeaModel idea = ideaStore.getIdea(projectId, ideaId).orElseThrow(BadRequestException::new);

        // Validate voterUserId is not empty
        if (Strings.isNullOrEmpty(voteUpdateAdmin.getVoterUserId())) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Voter user ID is required");
        }

        UserModel voter = userStore.getUser(projectId, voteUpdateAdmin.getVoterUserId())
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "User not found"));

        if (!Strings.isNullOrEmpty(idea.getMergedToPostId())) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Cannot change a merged post");
        }

        VoteValue voteValue = VoteValue.fromVoteOption(voteUpdateAdmin.getVote());

        // Validate voting is allowed for this category and status
        if (!project.isVotingAllowed(voteValue, idea.getCategoryId(), Optional.ofNullable(idea.getStatusId()))) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Voting not allowed");
        }

        idea = ideaStore.voteIdea(projectId, ideaId, voter.getUserId(), voteValue)
                .getIdea();

        billing.recordUsage(Billing.UsageType.VOTE, project.getAccountId(), project.getProjectId(), voter.getUserId());
        webhookService.eventPostVoteChanged(idea, () -> voter, voteUpdateAdmin.getVote());

        return new IdeaVoteUpdateAdminResponse(
                idea.toIdeaAdmin(sanitizer),
                voter.toUserAdmin(sanitizer));
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(VoteResource.class);
                Multibinder.newSetBinder(binder(), Object.class, Names.named(Application.RESOURCE_NAME)).addBinding()
                        .to(VoteResource.class);
            }
        };
    }
}
