// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.ListenableFuture;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.web.ApiException;
import io.dataspray.singletable.DynamoTable;
import lombok.*;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static io.dataspray.singletable.TableType.Gsi;
import static io.dataspray.singletable.TableType.Primary;

public interface UserStore {

    Pattern IMPORTED_SSO_GUID_PATTERN = Pattern.compile("g[hl]-[0-9]+");
    // Other user ids are generated in lowercase without a colon, so a user merely named "Slack ..." doesn't match
    Pattern IMPORTED_USER_ID_PATTERN = Pattern.compile("slack-[UW][A-Z0-9]+|jira-([0-9a-f]{24}|[A-Za-z0-9]+:[A-Za-z0-9:_-]+)");

    default String genUserId(Optional<String> nameOpt) {
        return nameOpt.map(IdUtil::contentUnique).orElseGet(IdUtil::randomId);
    }

    ListenableFuture<Void> createIndex(String projectId);

    void repopulateIndex(String projectId, boolean deleteExistingIndex, boolean repopulateElasticSearch, boolean repopulateMysql) throws Exception;

    UserAndIndexingFuture createUser(UserModel user);

    Optional<UserModel> getUser(String projectId, String userId);

    ImmutableMap<String, UserModel> getUsers(String projectId, ImmutableCollection<String> userIds);

    Optional<UserModel> getUserByIdentifier(String projectId, IdentifierType type, String identifier);

    HistogramResponse histogram(String projectId, HistogramSearchAdmin searchAdmin);

    SearchUsersResponse searchUsers(String projectId, UserSearchAdmin userSearchAdmin, boolean useAccurateCursor, Optional<String> cursorOpt, Optional<Integer> pageSizeOpt);

    void exportAllForProject(String projectId, Consumer<UserModel> consumer);

    long getUserCountForProject(String projectId);

    void setUserTracked(String projectId, String userId);

    void updateUserCountForProject(String projectId, long diff);

    UserAndIndexingFuture updateUser(String projectId, String userId, UserUpdateAdmin updatesAdmin);

    UserAndIndexingFuture updateUser(String projectId, String userId, UserUpdate updates);

    UserModel userVoteUpdateBloom(String projectId, String userId, String ideaId);

    /** Replaces the stored password hash without any other side effect; for upgrading the hash scheme after a successful login. */
    UserModel rehashPassword(String projectId, String userId, String passwordHash);

    UserModel userCommentVoteUpdateBloom(String projectId, String userId, String commentId);

    UserModel userExpressUpdateBloom(String projectId, String userId, String ideaId);

    UserModel updateSubscription(String projectId, String userId, String categoryId, boolean subscribe);

    UserAndIndexingFuture updateUserBalance(String projectId, String userId, long balanceDiff, Optional<String> updateBloomWithIdeaIdOpt);

    ListenableFuture<Void> deleteUsers(String projectId, ImmutableCollection<String> userIds);

    String createToken(String projectId, String userId, Duration ttl);

    String createToken(String projectId, String userId, Duration ttl, boolean revocable);

    Optional<UserModel> verifyToken(String token);

    /**
     * Create or return existing user IFF token is valid
     */
    Optional<UserModel> ssoCreateOrGet(String projectId, String secretKey, String token);

    /**
     * Create or return existing user IFF OAuth is valid
     */
    Optional<UserModel> oauthCreateOrGet(String projectId, NotificationMethodsOauth oauthProvider, String clientSecret, String redirectUrl, String code) throws ApiException;

    /**
     * Create or return existing user tied to an account
     */
    UserModel accountCreateOrGet(String projectId, AccountStore.Account account);

    /**
     * Create or return existing user.
     */
    UserModel createOrGet(String projectId, String guid, Optional<String> emailOpt, Optional<String> nameOpt, boolean isMod);

    UserModel createOrGet(String projectId, String guid, Supplier<Optional<String>> emailOptSupplier, Supplier<Optional<String>> nameOptSupplier, boolean isMod);

    /**
     * Create or return existing user that authored content imported by an integration. A newly created user is marked
     * as {@link UserModel#getImportedOnly()}.
     *
     * @param canLinkModerator Whether an existing moderator may be matched by email. If not, a separate user without an
     *                         email is created instead.
     */
    UserModel importCreateOrGet(String projectId, String guid, Supplier<Optional<String>> emailOptSupplier, Supplier<Optional<String>> nameOptSupplier, boolean canLinkModerator);

    /**
     * Call once a user created by an integration signs in under the project's own sign up rules, or is let in by an
     * admin.
     */
    void admitImportedUser(String projectId, String userId);

    /** Session ids are bearer secrets: they must be unpredictable, never time-ordered like the other ids. */
    default String genUserSessionId() {
        return IdUtil.randomId();
    }

    UserSession createSession(UserModel user, long ttlInEpochSec);

    Optional<UserSession> getSession(String sessionId);

    UserSession refreshSession(UserSession userSession, long ttlInEpochSec);

    void revokeSession(String sessionId);

    void revokeSession(UserSession userSession);

    void revokeSessions(String projectId, String userId, Optional<String> sessionToLeaveOpt);

    ListenableFuture<Void> deleteAllForProject(String projectId);

    @Value
    class SearchUsersResponse {
        ImmutableList<String> userIds;
        Optional<String> cursorOpt;
        long totalHits;
        boolean totalHitsGte;
    }

    @Value
    class UserAndIndexingFuture {
        UserModel user;
        ListenableFuture<Void> indexingFuture;
    }

    enum IdentifierType {
        EMAIL("e", false),
        IOS_PUSH("i", true),
        ANDROID_PUSH("a", true),
        BROWSER_PUSH("b", true),
        GUID("s", true);

        String type;
        boolean isHashed;

        IdentifierType(String type, boolean isHashed) {
            this.type = type;
            this.isHashed = isHashed;
        }

        public String getType() {
            return type;
        }

        public boolean isHashed() {
            return isHashed;
        }
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "sessionId", rangePrefix = "userSessionById")
    @DynamoTable(type = Gsi, indexNumber = 1, partitionKeys = "userId", rangePrefix = "userSessionByUser")
    class UserSession {
        @NonNull
        String sessionId;

        @NonNull
        String projectId;

        @NonNull
        String userId;

        @NonNull
        long ttlInEpochSec;

        Boolean isMod;
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = {"userId", "projectId"}, rangePrefix = "user")
    @DynamoTable(type = Gsi, indexNumber = 2, partitionKeys = {"projectId"}, rangePrefix = "userByProject", rangeKeys = {"created"})
    class UserModel {

        @NonNull
        String projectId;

        @NonNull
        String userId;

        /**
         * For SSO and OAuth
         */
        String ssoGuid;

        Boolean isMod;

        String name;

        String email;

        Boolean emailVerified;

        /**
         * Used for account recovery purposes
         */
        Instant emailLastUpdated;

        @ToString.Exclude
        String password;

        /**
         * All auth tokens will be invalid prior to this date
         */
        Instant authTokenValidityStart;

        @NonNull
        boolean emailNotify;

        @NonNull
        long balance;

        String iosPushToken;

        String androidPushToken;

        String browserPushToken;

        @NonNull
        Instant created;

        /**
         * Type of profile picture (e.g., "uploaded", "gravatar")
         */
        String pic;

        /**
         * URL to profile picture
         */
        String picUrl;

        byte[] expressBloom;

        byte[] fundBloom;

        byte[] voteBloom;

        byte[] commentVoteBloom;

        Boolean isTracked;

        @NonNull
        ImmutableSet<String> subscribedCategoryIds;

        /**
         * True if created by an integration as the author of imported content and not admitted since. Null for users
         * created before this was tracked, see {@link #isImportedAuthorOnly()}.
         */
        Boolean importedOnly;

        public UserModel(String projectId, String userId, String ssoGuid, Boolean isMod, String name, String email, Boolean emailVerified, Instant emailLastUpdated, String password, Instant authTokenValidityStart, boolean emailNotify, long balance, String iosPushToken, String androidPushToken, String browserPushToken, Instant created, String pic, String picUrl, byte[] expressBloom, byte[] fundBloom, byte[] voteBloom, byte[] commentVoteBloom, Boolean isTracked, ImmutableSet<String> subscribedCategoryIds) {
            this(projectId, userId, ssoGuid, isMod, name, email, emailVerified, emailLastUpdated, password, authTokenValidityStart, emailNotify, balance, iosPushToken, androidPushToken, browserPushToken, created, pic, picUrl, expressBloom, fundBloom, voteBloom, commentVoteBloom, isTracked, subscribedCategoryIds, null);
        }

        /**
         * Whether this user merely authored content elsewhere, such as a GitHub issue, and was never let into the
         * portal. Opening an issue must not be a way around the portal's sign up rules.
         */
        public boolean isImportedAuthorOnly() {
            if (isMod == Boolean.TRUE) {
                return false;
            }
            if (importedOnly != null) {
                return importedOnly;
            }
            return Strings.isNullOrEmpty(password)
                    && emailVerified != Boolean.TRUE
                    // Integrations also link existing members. Once linked only an admin can change the email, before
                    // that only a member could have.
                    && (ssoGuid != null && emailLastUpdated == null && IMPORTED_SSO_GUID_PATTERN.matcher(ssoGuid).matches()
                    || IMPORTED_USER_ID_PATTERN.matcher(userId).matches());
        }

        public String getNameOrEmailOrId() {
            return Optional.ofNullable(Strings.emptyToNull(name))
                    .or(() -> Optional.ofNullable(Strings.emptyToNull(email)))
                    .orElse(userId);
        }

        public UserMe toUserMe(Function<String, String> intercomEmailToIdentity) {
            return new UserMe(
                    getUserId(),
                    getName(),
                    getIsMod(),
                    getCreated(),
                    getPic(),
                    getPicUrl(),
                    getSsoGuid() != null ? true : null,
                    getEmail(),
                    getEmailVerified(),
                    isEmailNotify(),
                    !Strings.isNullOrEmpty(getIosPushToken()),
                    !Strings.isNullOrEmpty(getAndroidPushToken()),
                    !Strings.isNullOrEmpty(getBrowserPushToken()),
                    !Strings.isNullOrEmpty(getPassword()),
                    getIntercomIdentity(intercomEmailToIdentity),
                    getSubscribedCategoryIds().asList());
        }

        public UserMeWithBalance toUserMeWithBalance(Function<String, String> intercomEmailToIdentity) {
            return new UserMeWithBalance(
                    getUserId(),
                    getName(),
                    getIsMod(),
                    getCreated(),
                    getPic(),
                    getPicUrl(),
                    getSsoGuid() != null ? true : null,
                    getEmail(),
                    getEmailVerified(),
                    isEmailNotify(),
                    !Strings.isNullOrEmpty(getIosPushToken()),
                    !Strings.isNullOrEmpty(getAndroidPushToken()),
                    !Strings.isNullOrEmpty(getBrowserPushToken()),
                    !Strings.isNullOrEmpty(getPassword()),
                    getIntercomIdentity(intercomEmailToIdentity),
                    getSubscribedCategoryIds().asList(),
                    getBalance());
        }

        public UserAdmin toUserAdmin(Function<String, String> intercomEmailToIdentity) {
            return new UserAdmin(
                    getUserId(),
                    getName(),
                    getIsMod(),
                    getCreated(),
                    getPic(),
                    getPicUrl(),
                    getSsoGuid() != null ? true : null,
                    getEmail(),
                    getEmailVerified(),
                    isEmailNotify(),
                    !Strings.isNullOrEmpty(getIosPushToken()),
                    !Strings.isNullOrEmpty(getAndroidPushToken()),
                    !Strings.isNullOrEmpty(getBrowserPushToken()),
                    !Strings.isNullOrEmpty(getPassword()),
                    getIntercomIdentity(intercomEmailToIdentity),
                    getSubscribedCategoryIds().asList(),
                    getBalance());
        }

        public User toUser() {
            return new User(
                    getUserId(),
                    getName(),
                    getIsMod(),
                    getCreated(),
                    getPic(),
                    getPicUrl());
        }

        public Balance toBalance() {
            return new Balance(getBalance());
        }

        private String getIntercomIdentity(Function<String, String> intercomEmailToIdentity) {
            if (Strings.isNullOrEmpty(getEmail())) {
                return null;
            }
            // Don't let unverified emails be verified in Intercom, it allows impersonation
            // and snooping on existing communication with Intercom
            if (getEmailVerified() != Boolean.TRUE && Strings.isNullOrEmpty(getSsoGuid())) {
                return null;
            }

            return intercomEmailToIdentity.apply(getEmail());
        }
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = {"identifierHash", "type", "projectId"}, rangePrefix = "userByIdentifier")
    @DynamoTable(type = Gsi, indexNumber = 2, partitionKeys = {"projectId"}, rangePrefix = "identifierByProjectId")
    class IdentifierUser {
        @NonNull
        String type;

        @NonNull
        String identifierHash;

        @NonNull
        String projectId;

        @NonNull
        String userId;
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = {"projectId"}, rangePrefix = "userCounterForProject", rangeKeys = {"shardId"})
    class UserCounter {
        @NonNull
        String projectId;

        @NonNull
        long shardId;

        @NonNull
        long count;
    }
}
