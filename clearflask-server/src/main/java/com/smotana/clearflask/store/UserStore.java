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
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.DynamoTable;
import lombok.*;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.BiPredicate;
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
        // Not made of the name, ids of deleted users must never be given to someone else
        return IdUtil.randomId();
    }

    ListenableFuture<Void> createIndex(String projectId);

    void repopulateIndex(String projectId, boolean deleteExistingIndex, boolean repopulateElasticSearch, boolean repopulateMysql) throws Exception;

    UserAndIndexingFuture createUser(UserModel user);

    /**
     * Create the user standing in for a member of a third party integration, or return it if it already exists by id.
     * If the email is already taken, the user is created without it; it is never linked to the existing user since the
     * email was not verified.
     */
    UserModel createIntegrationUser(UserModel user);

    Optional<UserModel> getUser(String projectId, String userId);

    Optional<UserModel> getUser(String projectId, String userId, boolean consistentRead);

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

    /** @param newEmailVerified Whether the user proved to own the email in the update, ignored if email is unchanged */
    UserAndIndexingFuture updateUser(String projectId, String userId, UserUpdate updates, boolean newEmailVerified);

    /**
     * Same, but refuses to change the password if the way the user signs in was changed since the given user was loaded.
     */
    UserAndIndexingFuture updateUser(UserModel expectedUser, UserUpdate updates, boolean newEmailVerified);

    /**
     * Call once an account lost access to the project. Revokes links sent earlier and remembers what the account's user
     * was, see {@link UserModel#getFormerModGuid()} and {@link UserModel#getFormerAccountId()}.
     */
    void setFormerTeammate(UserModel user, String accountId);

    UserModel userVoteUpdateBloom(String projectId, String userId, String ideaId);

    /**
     * Replaces the stored password hash without any other side effect; for upgrading the hash scheme after a successful login.
     *
     * @return Empty if the password is no longer the verified one
     */
    Optional<UserModel> rehashPassword(String projectId, String userId, String verifiedPasswordHash, String passwordHash);

    UserModel userCommentVoteUpdateBloom(String projectId, String userId, String commentId);

    UserModel userExpressUpdateBloom(String projectId, String userId, String ideaId);

    /**
     * Only needed when a fund was moved between posts, otherwise updated together with the balance.
     */
    UserModel userFundUpdateBloom(String projectId, String userId, String ideaId);

    UserModel updateSubscription(String projectId, String userId, String categoryId, boolean subscribe);

    UserAndIndexingFuture updateUserBalance(String projectId, String userId, long balanceDiff, Optional<String> updateBloomWithIdeaIdOpt);

    /**
     * Only needed when the balance was changed outside of this store, see {@link VoteStore#fundRefund}.
     */
    ListenableFuture<Void> indexUserBalance(String projectId, String userId);

    ListenableFuture<Void> deleteUsers(String projectId, ImmutableCollection<String> userIds);

    String createToken(String projectId, String userId, Duration ttl);

    /**
     * Create a token that is only ever sent to the user's own mailbox in response to a sign in request. Signing in with
     * it confirms the email, see {@link #confirmEmail}.
     */
    String createEmailToken(UserModel user, Duration ttl);

    Optional<UserModel> verifyToken(String token);

    /**
     * Create or return existing user IFF token is valid
     */
    Optional<UserModel> ssoCreateOrGet(String projectId, String secretKey, String token);

    /**
     * @param isAccountEmail Whether the account with the given id has the given email. A teammate that changed it is
     *                       still recognized by it.
     */
    Optional<UserModel> ssoCreateOrGet(String projectId, String secretKey, String token, BiPredicate<String, String> isAccountEmail);

    /**
     * Create or return existing user IFF OAuth is valid
     */
    Optional<UserModel> oauthCreateOrGet(String projectId, NotificationMethodsOauth oauthProvider, String clientSecret, String redirectUrl, String code) throws ApiException;

    /**
     * Create or return existing user tied to an account
     */
    UserModel accountCreateOrGet(String projectId, AccountStore.Account account);

    /**
     * Call once a user has shown access to the mailbox. The first time, everything set up by somebody who never proved
     * to own the email is revoked: sessions, links, password, push tokens and the SSO or OAuth identity.
     *
     * @param email The email that was proven. Empty is returned if it is no longer the user's email.
     */
    Optional<UserModel> confirmEmail(UserModel user, String email);

    /**
     * Call before making an existing user a moderator. The admin only sees an email, so if neither the user nor the
     * project's SSO ever proved to own it, existing access is lost as in {@link #confirmEmail}, except for the SSO or
     * OAuth identity: not every provider tells whether an email is verified, so it could not be linked again. The email
     * remains unproven.
     *
     * @return User if access was revoked, empty if there was no need to.
     */
    Optional<UserModel> revokeUnprovenAccess(UserModel user);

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

    /**
     * Marks sessions that were issued for a cookie with the {@code __Host-} prefix. A marked session is refused when it
     * arrives in a cookie without that prefix, which a sibling subdomain could have planted.
     */
    String HOST_COOKIE_SESSION_ID_PREFIX = "h";

    /** Session ids are bearer secrets: they must be unpredictable, never time-ordered like the other ids. */
    default String genUserSessionId(boolean isHostCookie) {
        return (isHostCookie ? HOST_COOKIE_SESSION_ID_PREFIX : "") + IdUtil.randomId();
    }

    /**
     * @param isHostCookie Whether the session will be sent in a cookie with the {@code __Host-} prefix, see
     *                     {@link com.smotana.clearflask.web.security.AuthCookie#isHostCookie}
     */
    UserSession createSession(UserModel user, long ttlInEpochSec, boolean isHostCookie);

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

        /**
         * Unset also for SSO and OAuth users that did not log in since this is tracked for them
         */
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
         * The ssoGuid at the time an account lost access to the project and with it the moderator role. The role may
         * only be given back while this still matches ssoGuid, otherwise another identity has since been linked.
         */
        String formerModGuid;

        /**
         * True if created by an integration as the author of imported content and not admitted since. Null for users
         * created before this was tracked, see {@link #isImportedAuthorOnly()}.
         */
        Boolean importedOnly;

        /**
         * Time of the last email change whether or not the new email was proven, unlike emailLastUpdated. Null if it
         * never changed or did so before this was tracked.
         */
        Instant emailChangedAt;

        /**
         * The account that lost access to the project while it was the ssoGuid of this user. As long as it still is,
         * nobody vouches for this user, see {@link com.smotana.clearflask.web.security.ProjectAccess}.
         */
        String formerAccountId;

        public UserModel(
                String projectId,
                String userId,
                String ssoGuid,
                Boolean isMod,
                String name,
                String email,
                Boolean emailVerified,
                Instant emailLastUpdated,
                String password,
                Instant authTokenValidityStart,
                boolean emailNotify,
                long balance,
                String iosPushToken,
                String androidPushToken,
                String browserPushToken,
                Instant created,
                String pic,
                String picUrl,
                byte[] expressBloom,
                byte[] fundBloom,
                byte[] voteBloom,
                byte[] commentVoteBloom,
                Boolean isTracked,
                ImmutableSet<String> subscribedCategoryIds) {
            this(projectId, userId, ssoGuid, isMod, name, email,
                    emailVerified, emailLastUpdated, password, authTokenValidityStart, emailNotify, balance,
                    iosPushToken, androidPushToken, browserPushToken, created, pic, picUrl,
                    expressBloom, fundBloom, voteBloom, commentVoteBloom, isTracked, subscribedCategoryIds,
                    null, null, null, null);
        }

        public UserModel(
                String projectId,
                String userId,
                String ssoGuid,
                Boolean isMod,
                String name,
                String email,
                Boolean emailVerified,
                Instant emailLastUpdated,
                String password,
                Instant authTokenValidityStart,
                boolean emailNotify,
                long balance,
                String iosPushToken,
                String androidPushToken,
                String browserPushToken,
                Instant created,
                String pic,
                String picUrl,
                byte[] expressBloom,
                byte[] fundBloom,
                byte[] voteBloom,
                byte[] commentVoteBloom,
                Boolean isTracked,
                ImmutableSet<String> subscribedCategoryIds,
                String formerModGuid,
                Boolean importedOnly) {
            this(projectId, userId, ssoGuid, isMod, name, email,
                    emailVerified, emailLastUpdated, password, authTokenValidityStart, emailNotify, balance,
                    iosPushToken, androidPushToken, browserPushToken, created, pic, picUrl,
                    expressBloom, fundBloom, voteBloom, commentVoteBloom, isTracked, subscribedCategoryIds,
                    formerModGuid, importedOnly, null, null);
        }

        /** Whether the user signs in by SSO, OAuth or an account. Nobody signs in with a guid given by an import. */
        public boolean hasSingleSignOn() {
            return !Strings.isNullOrEmpty(ssoGuid) && !IMPORTED_SSO_GUID_PATTERN.matcher(ssoGuid).matches();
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

        /**
         * Older records keep the verified flag after an email change, so it only counts if the email never changed since.
         */
        public boolean hasProvenEmail() {
            return emailVerified == Boolean.TRUE && emailLastUpdated == null;
        }

        /** Posts and comments copy these, don't spread values stored before their length was limited */
        public String getName() {
            return Sanitizer.limitStoredName(name);
        }

        public String getPic() {
            return Sanitizer.isPicValid(pic) ? pic : null;
        }

        public String getPicUrl() {
            return Sanitizer.isPicUrlValid(picUrl) ? picUrl : null;
        }

        public String getNameOrEmailOrId() {
            return Optional.ofNullable(Strings.emptyToNull(getName()))
                    .or(() -> Optional.ofNullable(Strings.emptyToNull(email)))
                    .orElse(userId);
        }

        public UserMe toUserMe(Function<String, String> intercomEmailToIdentity, Sanitizer sanitizer) {
            return new UserMe(
                    getUserId(),
                    getName(),
                    getIsMod(),
                    getCreated(),
                    getPic(),
                    sanitizer.signPicUrl(getProjectId(), getPicUrl()),
                    hasSingleSignOn() ? true : null,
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

        public UserMeWithBalance toUserMeWithBalance(Function<String, String> intercomEmailToIdentity, Sanitizer sanitizer) {
            return new UserMeWithBalance(
                    getUserId(),
                    getName(),
                    getIsMod(),
                    getCreated(),
                    getPic(),
                    sanitizer.signPicUrl(getProjectId(), getPicUrl()),
                    hasSingleSignOn() ? true : null,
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

        public UserAdmin toUserAdmin(Sanitizer sanitizer) {
            return new UserAdmin(
                    getUserId(),
                    getName(),
                    getIsMod(),
                    getCreated(),
                    getPic(),
                    sanitizer.signPicUrl(getProjectId(), getPicUrl()),
                    hasSingleSignOn() ? true : null,
                    getEmail(),
                    getEmailVerified(),
                    isEmailNotify(),
                    !Strings.isNullOrEmpty(getIosPushToken()),
                    !Strings.isNullOrEmpty(getAndroidPushToken()),
                    !Strings.isNullOrEmpty(getBrowserPushToken()),
                    !Strings.isNullOrEmpty(getPassword()),
                    null, // Lets the holder act as the user in Intercom, only for the user themselves
                    getSubscribedCategoryIds().asList(),
                    getBalance());
        }

        public User toUser(Sanitizer sanitizer) {
            return new User(
                    getUserId(),
                    getName(),
                    getIsMod(),
                    getCreated(),
                    getPic(),
                    sanitizer.signPicUrl(getProjectId(), getPicUrl()));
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
            if (getEmailVerified() == null ? !hasSingleSignOn() : !hasProvenEmail()) {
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

        /**
         * Tells apart guids with a colliding identifierHash, which is not a cryptographic hash. Null for other types,
         * where the user itself has the value to compare with, and for guids stored before this was tracked.
         */
        String identifierDigest;

        /**
         * True for a guid attached to an existing user by an import or credit income. Whether its holder may use that
         * user is decided when they first sign in.
         */
        Boolean attachedWithoutLogin;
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
