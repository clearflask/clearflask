// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.ListenableFuture;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.store.VoteStore.VoteValue;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.util.QuillDeltaUtil;
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.DynamoTable;
import lombok.*;

import javax.annotation.Nullable;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import static io.dataspray.singletable.TableType.Gsi;
import static io.dataspray.singletable.TableType.Primary;

public interface CommentStore {

    /** Remains visible after the comment is deleted, so it must not contain any of the content. */
    default String genCommentId() {
        return IdUtil.randomId();
    }

    default String genDeterministicCommentIdForGithubIssueComment(long commentId) {
        return "github-" + commentId;
    }

    default String genDeterministicCommentIdForGitlabNote(long noteId) {
        return "gitlab-" + noteId;
    }

    /**
     * Returns optional empty if index already exists
     */
    ListenableFuture<Void> createIndex(String projectId);

    void repopulateIndex(String projectId, boolean deleteExistingIndex, boolean repopulateElasticSearch, boolean repopulateMysql) throws Exception;

    double computeCommentScore(int upvotes, int downvotes);

    CommentAndIndexingFuture<List<Void>> createCommentAndUpvote(CommentModel comment);

    /**
     * For comments imported under a deterministic id. Returns empty, without any side effect, if the comment was
     * already imported, including when it has since been deleted by {@link #markAsDeletedComment}.
     */
    Optional<CommentAndIndexingFuture<List<Void>>> createCommentAndUpvoteIfNotExists(CommentModel comment);

    Optional<CommentModel> getComment(String projectId, String ideaId, String commentId);

    ImmutableMap<String, CommentModel> getComments(String projectId, String ideaId, Collection<String> commentIds);

    HistogramResponse histogram(String projectId, HistogramSearchAdmin searchAdmin);

    SearchCommentsResponse searchComments(String projectId, CommentSearchAdmin commentSearchAdmin, boolean useAccurateCursor, Optional<String> cursorOpt);

    default ImmutableSet<CommentModel> getCommentsForPost(String projectId, String ideaId, ImmutableSet<String> mergedPostIds, Optional<String> parentCommentIdOpt, ImmutableSet<String> excludeChildrenCommentIds) {
        return getCommentsForPost(projectId, ideaId, mergedPostIds, parentCommentIdOpt, excludeChildrenCommentIds, Optional.empty());
    }

    /**
     * @param excludeChildrenCommentIds Comments to leave out, along with all replies to them
     * @param createdUntilOpt           If present, comments created later are left out
     */
    ImmutableSet<CommentModel> getCommentsForPost(String projectId, String ideaId, ImmutableSet<String> mergedPostIds, Optional<String> parentCommentIdOpt, ImmutableSet<String> excludeChildrenCommentIds, Optional<Instant> createdUntilOpt);

    void exportAllForProject(String projectId, Consumer<CommentModel> consumer);

    default CommentAndIndexingFuture<Void> updateComment(String projectId, String ideaId, String commentId, Instant updated, CommentUpdate commentUpdate) {
        return updateComment(projectId, ideaId, commentId, updated, commentUpdate, Optional.empty());
    }

    /**
     * Throws not found if the comment doesn't exist or is deleted.
     *
     * @param authorIsModOpt If present, whether the author, who is making the update, is currently a moderator
     */
    CommentAndIndexingFuture<Void> updateComment(String projectId, String ideaId, String commentId, Instant updated, CommentUpdate commentUpdate, Optional<Boolean> authorIsModOpt);

    /** Same as {@link IdeaStore#updateAuthor} for comments. */
    void updateAuthor(String projectId, ImmutableMap<String, String> newUserIds, @Nullable String name, @Nullable String pic, @Nullable String picUrl);

    /** Returns empty if the comment doesn't exist or is deleted. */
    Optional<CommentAndIndexingFuture<Void>> updateCommentIfNotDeleted(String projectId, String ideaId, String commentId, Instant updated, CommentUpdate commentUpdate);

    CommentAndIndexingFuture<Void> voteComment(String projectId, String ideaId, String commentId, String userId, VoteValue vote);

    CommentAndIndexingFuture<Void> markAsDeletedComment(String projectId, String ideaId, String commentId);

    ListenableFuture<Void> deleteComment(String projectId, String ideaId, String commentId);

    ListenableFuture<Void> deleteCommentsForIdea(String projectId, String ideaId);

    ListenableFuture<Void> deleteAllForProject(String projectId);

    @Value
    class CommentAndIndexingFuture<T> {
        CommentModel commentModel;
        ListenableFuture<T> indexingFuture;
    }

    @Value
    class SearchCommentsResponse {
        ImmutableList<CommentModel> comments;
        Optional<String> cursorOpt;
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = {"ideaId", "projectId"}, rangePrefix = "comment", rangeKeys = "commentId")
    @DynamoTable(type = Gsi, indexNumber = 2, partitionKeys = {"projectId"}, rangePrefix = "commentByProjectId", rangeKeys = "created")
    class CommentModel {

        @NonNull
        String projectId;

        @NonNull
        String ideaId;

        @NonNull
        String commentId;

        /**
         * Comment tree path to get to this comment excluding self.
         */
        @NonNull
        ImmutableList<String> parentCommentIds;

        /**
         * Must be equal to parentCommentIds.size()
         */
        @NonNull
        int level;

        @NonNull
        long childCommentCount;

        /**
         * Author of the comment. If null, comment is deleted.
         */
        String authorUserId;

        /**
         * Author name of the comment. If null, the author has no name or either the author or the comment is deleted.
         */
        String authorName;

        Boolean authorIsMod;

        String authorPic;

        String authorPicUrl;

        @NonNull
        Instant created;

        /**
         * If set, comment was last edited at this time.
         */
        Instant edited;

        /**
         * WARNING:Unsanitized HTML.
         * <p>
         * If null, comment is deleted.
         */
        String content;

        @NonNull
        int upvotes;

        @NonNull
        int downvotes;

        public boolean isDeleted() {
            return getAuthorUserId() == null || getContent() == null;
        }

        private String getContent() {
            return QuillDeltaUtil.toHtml(content);
        }

        public String getAuthorName() {
            return Sanitizer.limitStoredName(authorName);
        }

        public String getContentSanitized(Sanitizer sanitizer) {
            return sanitizer.richHtml(getContent(), "comment", getCommentId(), getProjectId(), false);
        }

        public String getContentAsText(Sanitizer sanitizer) {
            return sanitizer.richHtmlToPlaintext(getContent());
        }

        public String getContentAsUnsafeHtml() {
            return getContent();
        }

        /**
         * @param presentedParentCommentIdOpt see {@link com.smotana.clearflask.web.util.DeletedCommentIds}
         */
        public Comment toComment(Sanitizer sanitizer, Optional<String> presentedParentCommentIdOpt) {
            return new Comment(
                    getIdeaId(),
                    getCommentId(),
                    presentedParentCommentIdOpt.orElse(null),
                    getChildCommentCount(),
                    getAuthorUserId(),
                    getAuthorName(),
                    isDeleted() ? null : getAuthorIsMod(),
                    isDeleted() || !Sanitizer.isPicValid(getAuthorPic()) ? null : getAuthorPic(),
                    isDeleted() ? null : sanitizer.signPicUrl(getProjectId(), getAuthorPicUrl()),
                    getCreated(),
                    getEdited(),
                    null,
                    null,
                    null,
                    getContentSanitized(sanitizer),
                    (long) (getUpvotes() - getDownvotes()));
        }

        /**
         * @param presentedCommentId see {@link com.smotana.clearflask.web.util.DeletedCommentIds}
         */
        public CommentWithVote toCommentWithVote(@Nullable VoteOption vote, Sanitizer sanitizer, String presentedCommentId, Optional<String> presentedParentCommentIdOpt) {
            return new CommentWithVote(
                    getIdeaId(),
                    presentedCommentId,
                    presentedParentCommentIdOpt.orElse(null),
                    getChildCommentCount(),
                    getAuthorUserId(),
                    getAuthorName(),
                    isDeleted() ? null : getAuthorIsMod(),
                    isDeleted() || !Sanitizer.isPicValid(getAuthorPic()) ? null : getAuthorPic(),
                    isDeleted() ? null : sanitizer.signPicUrl(getProjectId(), getAuthorPicUrl()),
                    getCreated(),
                    getEdited(),
                    null,
                    null,
                    null,
                    sanitizer.richHtml(getContent(), "comment", getCommentId(), getProjectId(), false),
                    (long) (getUpvotes() - getDownvotes()),
                    vote);
        }
    }
}
