// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.util;

import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableSet;
import com.google.inject.name.Named;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.util.ServerSecret;
import lombok.NonNull;
import lombok.Value;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Stream;

import static java.util.stream.Collectors.*;

/**
 * Comments used to have an id made from their content, which is part of the stored keys and cannot change. Once such a
 * comment is deleted, it is presented under an encrypted id instead.
 */
@Singleton
public class DeletedCommentIds {

    private static final String PREFIX = "deleted-";

    private final CommentStore commentStore;
    private final ServerSecret serverSecret;

    @Inject
    public DeletedCommentIds(CommentStore commentStore, @Named("cursor") ServerSecret serverSecret) {
        this.commentStore = commentStore;
        this.serverSecret = serverSecret;
    }

    /** Ids under which to present comments. */
    @Value
    public static class Presenter {
        @NonNull
        Function<String, String> commentIdMapper;

        public String commentId(CommentModel comment) {
            return commentIdMapper.apply(comment.getCommentId());
        }

        public Optional<String> parentCommentId(CommentModel comment) {
            return getParentCommentId(comment).map(commentIdMapper);
        }
    }

    /** Presents ids as they are stored. */
    public static Presenter asStored() {
        return new Presenter(Function.identity());
    }

    /**
     * @param knownIds Ids as sent by the caller, kept so that the caller can match the response with what it has
     */
    public Presenter present(String projectId, ImmutableCollection<CommentModel> comments, ImmutableSet<String> knownIds) {
        Map<String, Boolean> isDeletedById = comments.stream()
                .collect(toMap(CommentModel::getCommentId, CommentModel::isDeleted, Boolean::logicalOr));
        comments.stream()
                .filter(comment -> getParentCommentId(comment)
                        .filter(DeletedCommentIds::isMadeFromContent)
                        .filter(parentId -> !knownIds.contains(parentId) && !isDeletedById.containsKey(parentId))
                        .isPresent())
                .collect(groupingBy(CommentModel::getIdeaId, mapping(comment -> getParentCommentId(comment).get(), toSet())))
                .forEach((ideaId, parentIds) -> commentStore.getComments(projectId, ideaId, parentIds).values()
                        .forEach(parent -> isDeletedById.put(parent.getCommentId(), parent.isDeleted())));
        return new Presenter(id -> !knownIds.contains(id) && isMadeFromContent(id) && isDeletedById.getOrDefault(id, false)
                ? hide(id) : id);
    }

    /** Stored id of a comment, whichever way it was presented. */
    public String resolve(String commentId) {
        if (commentId == null || !commentId.startsWith(PREFIX)) {
            return commentId;
        }
        try {
            return serverSecret.decryptString(commentId.substring(PREFIX.length()).replace('-', '+').replace('_', '/'));
        } catch (RuntimeException ex) {
            // Content may have started with the same word
            return commentId;
        }
    }

    private String hide(String commentId) {
        return PREFIX + serverSecret.encryptStringDeterministic(commentId).replace('+', '-').replace('/', '_').replace("=", "");
    }

    private static boolean isMadeFromContent(String commentId) {
        return commentId.indexOf('-') != -1
                && Stream.of("github-", "gitlab-").noneMatch(prefix -> commentId.startsWith(prefix)
                && commentId.substring(prefix.length()).chars().allMatch(c -> c >= '0' && c <= '9'));
    }

    private static Optional<String> getParentCommentId(CommentModel comment) {
        return comment.getParentCommentIds().isEmpty()
                ? Optional.empty()
                : Optional.of(comment.getParentCommentIds().get(comment.getParentCommentIds().size() - 1));
    }
}
