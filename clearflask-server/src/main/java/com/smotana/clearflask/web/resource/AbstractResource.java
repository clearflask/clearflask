// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.smotana.clearflask.api.model.Idea;
import com.smotana.clearflask.api.model.IdeaVisibility;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.security.Sanitizer;
import lombok.extern.slf4j.Slf4j;

import javax.inject.Inject;
import javax.inject.Singleton;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.ws.rs.Path;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.SecurityContext;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider.DYNAMO_READ_BATCH_MAX_SIZE;

@Slf4j
@Singleton
@Path(Application.RESOURCE_VERSION)
@SuppressWarnings("RestResourceMethodInspection")
public abstract class AbstractResource {

    /** Largest integer represented exactly by JavaScript clients */
    @VisibleForTesting
    static final long CREDIT_AMOUNT_MAX = 1L << 53;

    @VisibleForTesting
    @Context
    HttpServletRequest request;
    @VisibleForTesting
    @Context
    HttpServletResponse response;
    @VisibleForTesting
    @Context
    SecurityContext securityContext;
    @Inject
    protected Sanitizer sanitizer;

    protected Optional<ExtendedPrincipal> getExtendedPrincipal() {
        if (securityContext.getUserPrincipal() == null) {
            return Optional.empty();
        }
        if (!(securityContext.getUserPrincipal() instanceof ExtendedPrincipal)) {
            log.warn("Request with no ExtendedPrincipal");
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR);
        }
        return Optional.of((ExtendedPrincipal) securityContext.getUserPrincipal());
    }

    /**
     * Guards endpoints that take a {@code userId} path parameter but are meant to act on the caller's own user.
     * Role checks only establish that <i>some</i> user of the project is logged in; without this, any user could
     * read or modify any other user in the same project by swapping the id in the URL.
     */
    protected void assertUserIsSelf(String userId) {
        String sessionUserId = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED, "Not logged in"));
        if (!sessionUserId.equals(userId)) {
            log.warn("User {} attempted to act on user {}", sessionUserId, userId);
            throw new ApiException(Response.Status.FORBIDDEN, "Cannot act on behalf of another user");
        }
    }

    protected void assertCreditAmountInRange(long amount) {
        if (amount > CREDIT_AMOUNT_MAX || amount < -CREDIT_AMOUNT_MAX) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Amount is too large");
        }
    }

    protected boolean isSuperAdmin() {
        return getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedSuperAccountIdOpt)
                .isPresent();
    }

    protected boolean isProjectModOrAdmin() {
        return securityContext.isUserInRole(Role.PROJECT_ADMIN)
                || securityContext.isUserInRole(Role.PROJECT_MODERATOR);
    }

    /**
     * Private posts and posts in a status hidden from public view are visible only to project admins and moderators.
     */
    protected boolean isIdeaVisible(Project project, IdeaModel idea) {
        return ideaVisibleFilter(project).test(idea);
    }

    /**
     * Same as {@link #isIdeaVisible} for checking many posts. A role check reads the user from the database, so it is
     * done at most once and only if there is a restricted post.
     */
    protected Predicate<IdeaModel> ideaVisibleFilter(Project project) {
        Supplier<Boolean> isProjectModOrAdmin = Suppliers.memoize(this::isProjectModOrAdmin);
        return idea -> !IdeaVisibility.PRIVATE.equals(idea.getVisibility())
                && !project.isStatusHidden(idea.getCategoryId(), idea.getStatusId())
                || isProjectModOrAdmin.get();
    }

    /**
     * Same as {@link #isIdeaVisible}, but authors can still read their own post while it is in a hidden status, for
     * example right after submitting it to a category where posts await approval.
     */
    protected boolean isIdeaReadable(Project project, IdeaModel idea) {
        return ideaReadableFilter(project).test(idea);
    }

    /**
     * Same as {@link #isIdeaReadable} for checking many posts.
     */
    protected Predicate<IdeaModel> ideaReadableFilter(Project project) {
        return ideaVisibleFilter(project).or(idea -> !IdeaVisibility.PRIVATE.equals(idea.getVisibility())
                && getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .filter(idea.getAuthorUserId()::equals)
                .isPresent());
    }

    /**
     * Every user-facing endpoint that acts on a post by id must call this before touching or returning the post, so
     * that posts that are not visible behave as if they do not exist.
     */
    protected IdeaModel assertIdeaVisible(Project project, IdeaModel idea) {
        if (!isIdeaVisible(project, idea)) {
            throw new ApiException(Response.Status.NOT_FOUND, "Post not found");
        }
        return idea;
    }

    /**
     * Drops ids of posts that do not exist or that the caller cannot read.
     */
    protected ImmutableSet<String> filterReadableIdeaIds(Project project, IdeaStore ideaStore, ImmutableSet<String> ideaIds) {
        if (ideaIds.isEmpty() || isProjectModOrAdmin()) {
            return ideaIds;
        }
        return StreamSupport.stream(Iterables.partition(ideaIds, DYNAMO_READ_BATCH_MAX_SIZE).spliterator(), false)
                .flatMap(batch -> ideaStore.getIdeas(project.getProjectId(), ImmutableList.copyOf(batch)).values().stream())
                .filter(ideaReadableFilter(project))
                .map(IdeaModel::getIdeaId)
                .collect(ImmutableSet.toImmutableSet());
    }

    /**
     * Post ids contain the post's title, so links and merges with posts that the caller cannot read must be removed
     * before a post is returned from a user-facing endpoint.
     */
    protected ImmutableList<IdeaModel> withReadableReferences(Project project, IdeaStore ideaStore, ImmutableCollection<IdeaModel> ideas) {
        ImmutableSet<String> referencedIds = ideas.stream()
                .flatMap(idea -> Stream.of(
                                idea.getLinkedToPostIds().stream(),
                                idea.getLinkedFromPostIds().stream(),
                                idea.getMergedPostIds().stream(),
                                Stream.ofNullable(idea.getMergedToPostId()))
                        .flatMap(Function.identity()))
                .collect(ImmutableSet.toImmutableSet());
        ImmutableSet<String> readableIds = filterReadableIdeaIds(project, ideaStore, referencedIds);
        if (readableIds.equals(referencedIds)) {
            return ideas.asList();
        }
        return ideas.stream()
                .map(idea -> {
                    boolean isMergedToReadable = idea.getMergedToPostId() != null && readableIds.contains(idea.getMergedToPostId());
                    return idea.toBuilder()
                            .linkedToPostIds(retain(idea.getLinkedToPostIds(), readableIds))
                            .linkedFromPostIds(retain(idea.getLinkedFromPostIds(), readableIds))
                            .mergedPostIds(retain(idea.getMergedPostIds(), readableIds))
                            .mergedToPostId(isMergedToReadable ? idea.getMergedToPostId() : null)
                            .mergedToPostTime(isMergedToReadable ? idea.getMergedToPostTime() : null)
                            .build();
                })
                .collect(ImmutableList.toImmutableList());
    }

    protected IdeaModel withReadableReferences(Project project, IdeaStore ideaStore, IdeaModel idea) {
        return withReadableReferences(project, ideaStore, ImmutableList.of(idea)).get(0);
    }

    /**
     * Whether the post was merged into a post that the caller cannot read, which must not be revealed to the caller.
     */
    protected boolean isMergedToUnreadable(Project project, IdeaStore ideaStore, IdeaModel idea) {
        return !Strings.isNullOrEmpty(idea.getMergedToPostId())
                && filterReadableIdeaIds(project, ideaStore, ImmutableSet.of(idea.getMergedToPostId())).isEmpty();
    }

    /**
     * Whoever is making the request may have been a moderator in the past, but not anymore.
     */
    protected boolean isCurrentUserMod(UserStore userStore, String projectId) {
        return getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .flatMap(session -> userStore.getUser(projectId, session.getUserId()))
                .map(UserStore.UserModel::getIsMod)
                .orElse(false) == Boolean.TRUE;
    }

    /**
     * Comments of a merged post are written inside the post it was merged into, so they are only readable by those who
     * can read that post. Comments from before the merge stay readable.
     *
     * @return Until when comments of the post are readable by the caller, empty if there is no limit
     */
    protected Optional<Instant> getCommentsReadableUntil(Project project, IdeaStore ideaStore, IdeaModel idea) {
        return Optional.of(idea)
                .filter(ideaModel -> isMergedToUnreadable(project, ideaStore, ideaModel))
                .map(IdeaModel::getMergedToPostTime);
    }

    /**
     * Notes are only for moderators, but the portal loads posts of moderators from the same endpoints as everyone else's.
     */
    protected Function<IdeaModel, Optional<String>> adminNotesReader() {
        Supplier<Boolean> isProjectModOrAdmin = Suppliers.memoize(this::isProjectModOrAdmin);
        return idea -> Optional.ofNullable(Strings.emptyToNull(idea.getAdminNotes()))
                .filter(adminNotes -> isProjectModOrAdmin.get());
    }

    protected Idea toIdeaWithReadableNotes(IdeaModel ideaModel) {
        Idea idea = ideaModel.toIdea(sanitizer);
        return adminNotesReader().apply(ideaModel)
                .map(adminNotes -> idea.toBuilder().adminNotes(adminNotes).build())
                .orElse(idea);
    }

    private static ImmutableSet<String> retain(ImmutableSet<String> ids, ImmutableSet<String> retainIds) {
        return ids.stream()
                .filter(retainIds::contains)
                .collect(ImmutableSet.toImmutableSet());
    }
}
