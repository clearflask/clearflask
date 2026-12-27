// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.ListenableFuture;
import com.smotana.clearflask.api.model.AccountAdmin;
import com.smotana.clearflask.api.model.AccountSearchSuperAdmin;
import com.smotana.clearflask.api.model.ProjectAdmin;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.billing.PlanStore;
import com.smotana.clearflask.core.ServiceInjector;
import com.smotana.clearflask.security.ClearFlaskSso;
import com.smotana.clearflask.util.ChatwootUtil;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.util.IntercomUtil;
import com.smotana.clearflask.web.security.SuperAdminPredicate;
import io.dataspray.singletable.DynamoTable;
import lombok.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static io.dataspray.singletable.TableType.Gsi;
import static io.dataspray.singletable.TableType.Primary;

public interface AccountStore {

    default String genAccountId(String name) {
        // Doubles as the license key, so unlike other ids it must not be guessable from the name
        return IdUtil.contentSecret(name);
    }

    AccountAndIndexingFuture createAccount(Account account);

    Optional<Account> getAccount(String accountId, boolean useCache);

    ImmutableMap<String, Account> getAccounts(Collection<String> accountIds, boolean useCache);

    Optional<Account> getAccountByApiKey(String apiKey);

    Optional<Account> getAccountByOauthGuid(String oauthGuid);

    Optional<Account> getAccountByStripeCustomerId(String stripeCustomerId);

    Optional<Account> getAccountByEmail(String email);

    void repopulateIndex(boolean deleteExistingIndex, boolean repopulateElasticSearch, boolean repopulateMysql) throws Exception;

    boolean isEmailAvailable(String email);

    void listAllAccounts(Consumer<Account> consumer);

    SearchAccountsResponse listAccounts(Optional<String> cursorOpt, int pageSize, boolean populateCache);

    SearchAccountsResponse searchAccounts(AccountSearchSuperAdmin accountSearchSuperAdmin, boolean useAccurateCursor, Optional<String> cursorOpt, Optional<Integer> pageSizeOpt);

    long getUserCountForAccount(String accountId);

    long getTeammateCountForAccount(String accountId);

    long getPostCountForAccount(String accountId);

    AccountAndIndexingFuture setPlan(String accountId, String planid, Optional<ImmutableMap<String, String>> addons);

    boolean shouldSendTrialEndedNotification(String accountId, String planId);

    Account updateAddons(String accountId, Map<String, String> addons, boolean overwriteMap);

    AccountAndIndexingFuture addProject(String accountId, String projectId);

    /**
     * Throws if the account already has the maximum number of projects.
     */
    AccountAndIndexingFuture addProject(String accountId, String projectId, Optional<Long> projectsMax);

    AccountAndIndexingFuture removeProject(String accountId, String projectId);

    Account addExternalProject(String accountId, String projectId);

    Account removeExternalProject(String accountId, String projectId);

    /**
     * If empty, removes the link and keeps it from being linked again by a matching email. Setting it fails with a
     * conflict if the link was removed or the password was reset before.
     */
    Account updateOauthGuid(String accountId, Optional<String> oauthGuidOpt);

    Account setStripeCustomerId(String accountId, Optional<String> stripeCustomerIdOpt);

    /** Empty, and nothing changed, if the account is already linked to a customer. */
    Optional<Account> linkStripeCustomer(String accountId, String stripeCustomerId);

    AccountAndIndexingFuture updateName(String accountId, String name);

    /**
     * Changes the password and ends all other sessions.
     *
     * @return Empty if the password was changed or reset since the given account was loaded, or if the session to leave
     * is no longer valid
     */
    Optional<Account> updatePassword(Account expectedAccount, String password, Optional<String> sessionToLeaveOpt);

    /**
     * Updates the verified credentials and invalidates the account's outstanding reset links. Also drops the API key of
     * an account with an unverified email, since someone other than the owner of the mailbox may have set it.
     */
    Optional<Account> resetPassword(Account expectedAccount, String passwordHash);

    /**
     * Replaces the stored hash without touching sessions; for upgrading the hash scheme after a successful login.
     *
     * @return Empty if the password is no longer the verified one
     */
    Optional<Account> rehashPassword(String accountId, String verifiedPasswordHash, String passwordHash);

    AccountAndIndexingFuture updateEmail(String accountId, String emailNew, String sessionIdToLeave);

    Account updateApiKey(String accountId, String apiKey);

    Account removeApiKey(String accountId);

    /** Also drops an API key set while the email was unverified, since someone else may have set it. */
    Account verifyEmail(String accountId, String expectedEmail);

    Optional<Account> claimEmailVerificationSend(String accountId, String expectedEmail, long now, long next);

    /** Lets the account keep its access without a verified email. The email remains unverified. */
    void waiveEmailVerification(String accountId);

    void finishEmailVerificationSend(String accountId, long claim, boolean sent);

    Account clearPendingInvitation(String accountId);


    AccountAndIndexingFuture updateStatus(String accountId, SubscriptionStatus status);

    /**
     * Replaces all attributes.
     *
     * @return Empty if the attributes have changed since the given account was loaded
     */
    Optional<Account> updateAttrs(Account expectedAccount, Map<String, String> attrs);

    Account setWeeklyDigestOptOut(String accountId, ImmutableSet<String> digestOptOutForProjectIds);

    Account setTrialReminderSent(String accountId, Instant trialEnd);

    Account setProjectDeletionReminderSent(String accountId);

    ListenableFuture<Void> deleteAccount(String accountId);

    /** Session ids are bearer secrets: they must be unpredictable, never time-ordered like the other ids. */
    default String genSessionId() {
        return IdUtil.randomId();
    }

    AccountSession createSession(Account account, long ttlInEpochSec);

    Optional<AccountSession> getSession(String sessionId);

    AccountSession refreshSession(AccountSession accountSession, long ttlInEpochSec);

    void revokeSession(String sessionId);

    void revokeSessions(String accountId);

    void revokeSessions(String accountId, String sessionToLeave);

    @Value
    class SearchAccountsResponse {
        ImmutableList<Account> accounts;
        Optional<String> cursorOpt;
    }

    @Value
    class AccountAndIndexingFuture {
        Account account;
        ListenableFuture<Void> indexingFuture;
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "sessionId", rangePrefix = "accountSessionBySessionId")
    @DynamoTable(type = Gsi, indexNumber = 1, partitionKeys = "accountId", rangePrefix = "accountSessionByAccountId")
    class AccountSession {
        @NonNull
        String sessionId;

        @NonNull
        String accountId;

        /**
         * Used for checking for Super Admin role
         */
        @NonNull
        String email;

        @NonNull
        long ttlInEpochSec;

        /**
         * {@link Account#getSessionGeneration()} at the time of creation, the session is only valid while they match.
         * Absent for sessions from before this was recorded, those are only ended by deleting them.
         */
        String sessionGeneration;

        public AccountSession(String sessionId, String accountId, String email, long ttlInEpochSec) {
            this(sessionId, accountId, email, ttlInEpochSec, null);
        }
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "email", rangePrefix = "accountIdByEmail")
    @DynamoTable(type = Gsi, indexNumber = 2, shardKeys = "accountId", shardCount = 30, rangePrefix = "accountIdSharded", rangeKeys = "accountId")
    class AccountEmail {
        @NonNull
        String email;

        @NonNull
        String accountId;
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "accountId", rangePrefix = "account")
    @DynamoTable(type = Gsi, indexNumber = 1, partitionKeys = {"apiKey"}, rangePrefix = "accountByApiKey")
    @DynamoTable(type = Gsi, indexNumber = 2, partitionKeys = {"oauthGuid"}, rangePrefix = "accountByOauthGuid")
    @DynamoTable(type = Gsi, indexNumber = 3, partitionKeys = {"stripeCustomerId"}, rangePrefix = "accountByStripeCustomerId")
    class Account {
        @NonNull
        String accountId;

        @NonNull
        String email;

        @NonNull
        SubscriptionStatus status;

        @ToString.Exclude
        String apiKey;

        @NonNull
        String planid;

        @NonNull
        Instant created;

        @NonNull
        String name;

        /**
         * Empty if only using OAuth guid
         */
        @ToString.Exclude
        String password;

        @NonNull
        ImmutableSet<String> projectIds;

        @NonNull
        ImmutableSet<String> externalProjectIds;

        String oauthGuid;

        ImmutableMap<String, String> attrs;

        ImmutableMap<String, String> addons;

        /**
         * If set, monthly subscription should be created with this price. Only used if subscription failed to create on
         * signup and needs to be created on-demand and need to know what price to use.
         */
        Long requestedRecurringPrice;

        @NonNull
        ImmutableSet<String> digestOptOutForProjectIds;

        Boolean trialEndingReminderSent;

        Instant projectDeletionReminderSent;

        /**
         * Stripe Customer ID (cus_...). Set when this account is managed by direct Stripe Billing.
         * Null for accounts on KillBill, NoOpBilling (grandfathered $0 plans), or SelfHostBilling.
         * Once set, BillingRouter routes all billing operations for this account through StripeBilling.
         */
        String stripeCustomerId;

        /**
         * Timestamp of the last status change. Updated atomically with `status` by
         * {@link #updateStatus} (writes are no-op when the new status equals the current one,
         * so idempotent reconciles do NOT reset this clock).
         *
         * <p>Used by StripeOverdueEscalationService to measure how long an account has been in
         * NOPAYMENTMETHOD before promoting it to BLOCKED, matching the KillBill 90-day overdue
         * cancellation semantics. Nullable for legacy rows; callers fall back to {@code created}.
         */
        Instant statusChangedAt;

        /**
         * Changes on password reset and when an OAuth sign-in is unlinked. Absent for accounts using the initial
         * reset-token scope. If present, an OAuth sign-in is no longer linked just because its email matches.
         */
        String passwordResetGeneration;

        /** Null identifies a legacy account; only true represents proved mailbox ownership. */
        Boolean emailVerified;

        /** Capture signup policy so enabling mandatory mode never gates existing accounts. */
        Boolean emailVerificationRequiredAtSignup;

        String pendingInvitationId;
        Long emailVerificationResendAfter;
        Instant emailVerificationSentAt;

        /**
         * Changes whenever sessions of this account are revoked. Existing sessions are looked up in an index that may
         * not list the latest ones yet, this ends those as well. Absent until sessions are revoked for the first time.
         */
        String sessionGeneration;

        /**
         * End of the trial that {@link #trialEndingReminderSent} is about, an account can have another trial later.
         * Null if the reminder was sent before this was stored.
         */
        Instant trialEndingReminderSentFor;

        public Account(String accountId, String email, SubscriptionStatus status, String apiKey,
                String planid, Instant created, String name, String password,
                ImmutableSet<String> projectIds, ImmutableSet<String> externalProjectIds,
                String oauthGuid, ImmutableMap<String, String> attrs, ImmutableMap<String, String> addons,
                Long requestedRecurringPrice, ImmutableSet<String> digestOptOutForProjectIds,
                Boolean trialEndingReminderSent, Instant projectDeletionReminderSent,
                String stripeCustomerId, Instant statusChangedAt, String passwordResetGeneration) {
            this(accountId, email, status, apiKey, planid, created, name, password, projectIds,
                    externalProjectIds, oauthGuid, attrs, addons, requestedRecurringPrice,
                    digestOptOutForProjectIds, trialEndingReminderSent, projectDeletionReminderSent,
                    stripeCustomerId, statusChangedAt, passwordResetGeneration, null, null, null, null, null, null, null);
        }

        /**
         * Workaround for Self-Hosted ClearFlask to get the status of the subscription on-deman
         */
        public SubscriptionStatus getStatus() {
            // Ideally we would be using the injected Environment, but:
            // - This is not a Guice managed class so we can't @Inject anything here
            // - In tests: we can't use ServiceInjector.INSTANCE here, since each test has its own injector
            // - In tests: there is no env var for Environment, so we compare the optionals here as we expect it to be empty
            if (ServiceInjector.detectEnvironment().map(ServiceInjector.Environment::isSelfHostLike).orElse(false)) {
                return ServiceInjector.INSTANCE.get().getInstance(RemoteLicenseStore.class)
                        .getSelfhostEntitlementStatus(planid);
            }
            return status;
        }

        /** Whether the reminder was sent for the trial with this end. */
        public boolean isRemindedOfTrialEnd(Instant trialEnd) {
            if (!Boolean.TRUE.equals(trialEndingReminderSent)) {
                return false;
            }
            return trialEndingReminderSentFor != null
                    ? !trialEnd.isAfter(trialEndingReminderSentFor.plus(1, ChronoUnit.DAYS))
                    // Trials take 14 days, only the first one ends this soon after the signup
                    : trialEnd.isBefore(created.plus(21, ChronoUnit.DAYS));
        }

        /**
         * ClearFlask Feedback page guid
         */
        public String getClearFlaskGuid() {
            return getAccountId();
        }

        public com.smotana.clearflask.api.model.Account toAccount() {
            return new com.smotana.clearflask.api.model.Account(
                    getAccountId(),
                    getName(),
                    getEmail());
        }

        public AccountAdmin toAccountAdmin(IntercomUtil intercomUtil, ChatwootUtil chatwootUtil, PlanStore planStore, ClearFlaskSso cfSso, SuperAdminPredicate superAdminPredicate) {
            return new AccountAdmin(
                    getAccountId(),
                    planStore.getBasePlanId(getPlanid()),
                    getStatus(),
                    getName(),
                    getEmail(),
                    Boolean.TRUE.equals(getEmailVerified()),
                    null,
                    null,
                    getEmailVerificationResendAfter(),
                    getEmailVerificationSentAt() != null,
                    getPendingInvitationId(),
                    Boolean.FALSE.equals(getEmailVerified()) ? "" : cfSso.generateToken(this),
                    intercomUtil.getIdentity(getEmail()).orElse(null),
                    chatwootUtil.getIdentity(getEmail()).orElse(null),
                    getApiKey(),
                    superAdminPredicate.isEmailSuperAdmin(getEmail()),
                    getAttrs(),
                    getAddons(),
                    getDigestOptOutForProjectIds().asList(),
                    !Strings.isNullOrEmpty(getOauthGuid()));
        }

        public ProjectAdmin toProjectAdmin(String projectAdminId, ProjectAdmin.RoleEnum role) {
            return new ProjectAdmin(
                    projectAdminId,
                    getName(),
                    getEmail(),
                    role);
        }
    }
}
