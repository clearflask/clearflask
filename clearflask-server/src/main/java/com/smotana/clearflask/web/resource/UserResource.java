// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.base.Ascii;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import com.google.inject.AbstractModule;
import com.google.inject.Module;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.name.Names;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.antispam.AntiSpam;
import com.smotana.clearflask.api.UserAdminApi;
import com.smotana.clearflask.api.UserApi;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.Credits;
import com.smotana.clearflask.api.model.CreditsCreditOnSignup;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.ForgotPassword;
import com.smotana.clearflask.api.model.HistogramResponse;
import com.smotana.clearflask.api.model.HistogramSearchAdmin;
import com.smotana.clearflask.api.model.Hits;
import com.smotana.clearflask.api.model.NotificationMethods;
import com.smotana.clearflask.api.model.SubscriptionListenerUser;
import com.smotana.clearflask.api.model.TransactionType;
import com.smotana.clearflask.api.model.User;
import com.smotana.clearflask.api.model.UserAdmin;
import com.smotana.clearflask.api.model.UserBind;
import com.smotana.clearflask.api.model.UserBindResponse;
import com.smotana.clearflask.api.model.UserCreate;
import com.smotana.clearflask.api.model.UserCreateAdmin;
import com.smotana.clearflask.api.model.UserCreateResponse;
import com.smotana.clearflask.api.model.UserLogin;
import com.smotana.clearflask.api.model.UserMe;
import com.smotana.clearflask.api.model.UserMeWithBalance;
import com.smotana.clearflask.api.model.UserSearchAdmin;
import com.smotana.clearflask.api.model.UserSearchResponse;
import com.smotana.clearflask.api.model.UserUpdate;
import com.smotana.clearflask.api.model.UserUpdateAdmin;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.AuthorUpdater;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.security.limiter.Limit;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.NotificationStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.ProjectStore.WebhookListener.ResourceType;
import com.smotana.clearflask.store.TokenVerifyStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.SearchUsersResponse;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.store.VoteStore;
import com.smotana.clearflask.store.VoteStore.TransactionModel;
import com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.util.PasswordUtil;
import com.smotana.clearflask.util.EmailUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.util.WebhookService;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.AuthCookie;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import com.smotana.clearflask.web.security.ProjectAccess;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.security.SignupEmailChallenge;
import com.smotana.clearflask.web.security.UserBindUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import javax.annotation.security.PermitAll;
import javax.annotation.security.RolesAllowed;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.ws.rs.Path;
import javax.ws.rs.core.Response;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;


@Slf4j
@Singleton
@Path(Application.RESOURCE_VERSION)
public class UserResource extends AbstractResource implements UserApi, UserAdminApi {

    public interface Config {
        /**
         * Must not exceed DynamoProjectStore.Config.slugReserveAfterMigration
         */
        @DefaultValue("P300D")
        Duration sessionExpiry();

        @DefaultValue("P150D")
        Duration sessionRenewIfExpiringIn();

        @DefaultValue(value = "10", innerType = Integer.class)
        Optional<Integer> searchPageSize();

        @DefaultValue("P7D")
        Duration sendOnEmailChangedEmailIfLastChangeGreaterThan();
    }

    public static final String USER_AUTH_COOKIE_NAME_PREFIX = "cf_usr_auth_";

    @Inject
    private OutboundUrlGuard outboundUrlGuard;
    @Inject
    private WebhookService webhookService;
    @Inject
    private Config config;
    @Inject
    private UserStore userStore;
    @Inject
    private NotificationStore notificationStore;
    @Inject
    private VoteStore voteStore;
    @Inject
    private IdeaStore ideaStore;
    @Inject
    private ContentStore contentStore;
    @Inject
    private AuthorUpdater authorUpdater;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private TokenVerifyStore tokenVerifyStore;
    @Inject
    private PasswordUtil passwordUtil;
    @Inject
    private NotificationService notificationService;
    @Inject
    private AuthCookie authCookie;
    @Inject
    private Billing billing;
    @Inject
    private UserBindUtil userBindUtil;
    @Inject
    private AntiSpam antiSpam;
    @Inject
    private SignupEmailChallenge signupEmailChallenge;

    @PermitAll
    @Limit(requiredPermits = 100, challengeAfter = 3)
    @Override
    public void forgotPassword(String projectId, ForgotPassword forgotPassword) {
        sanitizer.email(forgotPassword.getEmail());

        Optional<Project> projectOpt = projectStore.getProject(projectId, true);
        if (!projectOpt.isPresent()) return;

        Optional<UserModel> userOpt = userStore.getUserByIdentifier(projectId, UserStore.IdentifierType.EMAIL, forgotPassword.getEmail());
        if (!userOpt.isPresent()) {
            return;
        }

        UserModel user = userOpt.get();
        if (user.hasSingleSignOn()) {
            log.info("Forgot password for sso user {}", user.getEmail());
            return;
        }

        if (!isEmailLoginAllowed(projectOpt.get(), user)) {
            return;
        }

        if (Strings.isNullOrEmpty(user.getEmail()) || !tokenVerifyStore.tryAcquireVerificationEmail("userForgotPassword", projectId, user.getEmail())) {
            return;
        }

        notificationService.onForgotPassword(
                projectOpt.get().getVersionedConfigAdmin().getConfig(),
                user);
    }

    @PermitAll
    @Limit(requiredPermits = 10)
    @Override
    public UserBindResponse userBind(String projectId, UserBind userBind) {
        Optional<UserStore.UserModel> loggedInUserOpt = userBindUtil.userBind(
                request,
                response,
                projectId,
                getExtendedPrincipal(),
                Optional.ofNullable(Strings.emptyToNull(userBind.getSsoToken())),
                Optional.ofNullable(Strings.emptyToNull(userBind.getAuthToken())),
                Optional.ofNullable(userBind.getOauthToken()),
                Optional.ofNullable(Strings.emptyToNull(userBind.getBrowserPushToken())));

        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        return new UserBindResponse(loggedInUserOpt
                .map(loggedInUser -> loggedInUser.toUserMeWithBalance(project.getIntercomEmailToIdentityFun(), sanitizer))
                .orElse(null));
    }

    private boolean useEmailToken(String token, String purpose, String projectId, String email) {
        String target = Ascii.toLowerCase(email);
        return tokenVerifyStore.useToken(token, purpose, projectId, target)
                // Tokens issued by earlier versions are bound to the exact spelling
                || (!target.equals(email) && tokenVerifyStore.useToken(token, purpose, projectId, email));
    }

    @PermitAll
    @Limit(requiredPermits = 100, challengeAfter = 15)
    @Override
    public UserCreateResponse userCreate(String projectId, UserCreate userCreate) {
        antiSpam.onUserSignup(request, projectId, userCreate);
        if (!Strings.isNullOrEmpty(userCreate.getName())) {
            sanitizer.userName(userCreate.getName());
        }
        if (!Strings.isNullOrEmpty(userCreate.getEmail())) {
            sanitizer.email(userCreate.getEmail());
        }

        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));

        // Has to agree with the email cooldown, otherwise requesting a code for another spelling of an address would
        // withhold the code for this one
        String emailTokenTarget = Ascii.toLowerCase(Strings.nullToEmpty(userCreate.getEmail()));

        // If email already exists, ask to login via email link
        if (!Strings.isNullOrEmpty(userCreate.getEmail())) {
            Optional<UserModel> existingUserOpt = userStore.getUserByIdentifier(projectId, UserStore.IdentifierType.EMAIL, userCreate.getEmail());
            // Otherwise respond below as if the email was unknown
            if (existingUserOpt.isPresent() && isEmailLoginAllowed(project, existingUserOpt.get())) {
                signupEmailChallenge.requireForLogin(request, projectId);
                // Otherwise the email sent moments ago is still valid
                if (tokenVerifyStore.tryAcquireVerificationEmail("loginViaEmail", projectId, userCreate.getEmail())) {
                    TokenVerifyStore.Token token = tokenVerifyStore.createToken("loginViaEmail", projectId, emailTokenTarget);
                    notificationService.onEmailLogin(
                            project.getVersionedConfigAdmin().getConfig(),
                            existingUserOpt.get(),
                            token.getToken());
                }
                return new UserCreateResponse(false, true, null);
            }
        }

        NotificationMethods notificationMethods = project.getVersionedConfigAdmin()
                .getConfig()
                .getUsers()
                .getOnboarding()
                .getNotificationMethods();

        // Only ways to create an account are email, browser push and guest
        // SSO and Oauth are handled by bind.
        boolean isGuest = true;

        if (!Strings.isNullOrEmpty(userCreate.getIosPushToken())) {
            throw new ApiException(Response.Status.BAD_REQUEST, "IOS push tokens not allowed");
        }
        if (!Strings.isNullOrEmpty(userCreate.getAndroidPushToken())) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Android push tokens not allowed");
        }
        boolean emailVerified = false;
        if (!Strings.isNullOrEmpty(userCreate.getEmail())) {
            // Create by email
            isGuest = false;

            if (notificationMethods.getEmail() == null) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Email signup not allowed.");
            } else if (notificationMethods.getEmail().getMode() == EmailSignup.ModeEnum.LOGINONLY) {
                throw new ApiException(Response.Status.UNAUTHORIZED, "No account associated with email. Email signups not allowed.");
            }
            EmailSignup emailSignup = notificationMethods.getEmail();

            if (assertDomainAllowed(emailSignup, userCreate.getEmail())) {
                if (Strings.isNullOrEmpty(userCreate.getEmailVerification())) {
                    signupEmailChallenge.require(request, projectId);
                    // Otherwise the email sent moments ago is still valid
                    if (tokenVerifyStore.tryAcquireVerificationEmail("userCreateEmailVerify", projectId, userCreate.getEmail())) {
                        TokenVerifyStore.Token token = tokenVerifyStore.createToken("userCreateEmailVerify", projectId, emailTokenTarget);
                        notificationService.onEmailVerify(
                                project.getVersionedConfigAdmin().getConfig(),
                                userCreate.getEmail(),
                                token.getToken());
                    }
                    return new UserCreateResponse(true, null, null);
                } else {
                    emailVerified = useEmailToken(userCreate.getEmailVerification(), "userCreateEmailVerify", projectId, userCreate.getEmail());
                    if (!emailVerified) {
                        throw new ApiException(Response.Status.BAD_REQUEST, "Invalid code");
                    }
                }
            }
        }
        if (!Strings.isNullOrEmpty(userCreate.getBrowserPushToken())) {
            sanitizer.pushToken(userCreate.getBrowserPushToken());
            // Create by browser push
            isGuest = false;
            if (notificationMethods.getBrowserPush() != Boolean.TRUE) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Browser push not allowed");
            }
        }
        if (isGuest) {
            // Create by guest
            if (notificationMethods.getAnonymous() == null) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Guests not allowed");
            }
        }

        long balance = 0;
        Optional<CreditsCreditOnSignup> creditOnSignupOpt = Optional.ofNullable(project
                        .getVersionedConfigAdmin()
                        .getConfig()
                        .getUsers()
                        .getCredits())
                .map(Credits::getCreditOnSignup);
        if (creditOnSignupOpt.isPresent() && creditOnSignupOpt.get().getAmount() > 0L) {
            balance = creditOnSignupOpt.get().getAmount();
        }

        // Now we're ready to create the user
        String userId = userStore.genUserId(Optional.ofNullable(Strings.emptyToNull(userCreate.getName())));
        Optional<String> passwordHashed = Optional.empty();
        if (!Strings.isNullOrEmpty(userCreate.getPassword())) {
            passwordHashed = Optional.of(passwordUtil.saltHashPassword(PasswordUtil.Type.USER, userCreate.getPassword(), userId));
        }
        UserModel user = new UserModel(
                projectId,
                userId,
                null,
                null,
                userCreate.getName(),
                userCreate.getEmail(),
                emailVerified ? true : null,
                null,
                passwordHashed.orElse(null),
                null,
                userCreate.getEmail() != null,
                balance,
                userCreate.getIosPushToken(),
                userCreate.getAndroidPushToken(),
                userCreate.getBrowserPushToken(),
                Instant.now(),
                null,  // pic
                null,  // picUrl
                null,
                null,
                null,
                null,
                null,  // isTracked
                ImmutableSet.of());
        userStore.createUser(user);

        UserSession session = userStore.createSession(
                user,
                Instant.now().plus(config.sessionExpiry()).getEpochSecond(),
                authCookie.isHostCookie(USER_AUTH_COOKIE_NAME_PREFIX + projectId));
        authCookie.setAuthCookie(request, response, USER_AUTH_COOKIE_NAME_PREFIX + projectId, session.getSessionId(), session.getTtlInEpochSec());

        if (balance > 0L) {
            voteStore.balanceAdjustTransaction(
                    user.getProjectId(),
                    user.getUserId(),
                    balance,
                    creditOnSignupOpt.map(CreditsCreditOnSignup::getSummary).orElse("Sign-up credit"),
                    Optional.of("signup-credit"));
        }

        return new UserCreateResponse(null, null, user.toUserMeWithBalance(project.getIntercomEmailToIdentityFun(), sanitizer));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE})
    @Limit(requiredPermits = 1)
    @Override
    public UserAdmin userCreateAdmin(String projectId, UserCreateAdmin userCreateAdmin) {
        if (!Strings.isNullOrEmpty(userCreateAdmin.getName())) {
            sanitizer.userName(userCreateAdmin.getName());
        }
        if (!Strings.isNullOrEmpty(userCreateAdmin.getEmail())) {
            sanitizer.email(userCreateAdmin.getEmail());
        }
        sanitizer.pushToken(userCreateAdmin.getIosPushToken());
        sanitizer.pushToken(userCreateAdmin.getAndroidPushToken());
        sanitizer.pushToken(userCreateAdmin.getBrowserPushToken());

        if (!Strings.isNullOrEmpty(userCreateAdmin.getEmail())
                && Strings.isNullOrEmpty(userCreateAdmin.getSsoGuid())) {
            Optional<UserModel> importedUserOpt = userStore.getUserByIdentifier(projectId, UserStore.IdentifierType.EMAIL, userCreateAdmin.getEmail())
                    .filter(UserModel::isImportedAuthorOnly);
            if (importedUserOpt.isPresent()) {
                return admitImportedUserAdmin(projectId, importedUserOpt.get(), userCreateAdmin);
            }
        }

        Instant created = sanitizeCreated(userCreateAdmin.getCreated());
        String userId = userStore.genUserId(Optional.ofNullable(Strings.emptyToNull(userCreateAdmin.getName())));
        Optional<String> passwordHashed = Optional.empty();
        if (!Strings.isNullOrEmpty(userCreateAdmin.getPassword())) {
            if (userCreateAdmin.getSsoGuid() != null) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Cannot specify both password and ssoGuid");
            }
            passwordHashed = Optional.of(passwordUtil.saltHashPassword(PasswordUtil.Type.USER, userCreateAdmin.getPassword(), userId));
        }
        UserModel user = new UserModel(
                projectId,
                userId,
                userCreateAdmin.getSsoGuid(),
                userCreateAdmin.getIsMod() == Boolean.TRUE ? true : null,
                userCreateAdmin.getName(),
                userCreateAdmin.getEmail(),
                null,
                null,
                passwordHashed.orElse(null),
                null,
                userCreateAdmin.getEmail() != null,
                userCreateAdmin.getBalance() == null ? 0 : userCreateAdmin.getBalance(),
                userCreateAdmin.getIosPushToken(),
                userCreateAdmin.getAndroidPushToken(),
                userCreateAdmin.getBrowserPushToken(),
                created,
                null,  // pic
                null,  // picUrl
                null,
                null,
                null,
                null,
                null,  // isTracked
                ImmutableSet.of());
        if (userCreateAdmin.getCreated() != null) {
            UserModel userCreatedNow = user.toBuilder().created(Instant.now()).build();
            Project project = projectStore.getProject(projectId, true)
                    .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
            if (!ProjectAccess.isAdmitted(project, user) && ProjectAccess.isAdmitted(project, userCreatedNow)) {
                // The date also tells whether someone was let in before the sign up rules were narrowed
                user = userCreatedNow;
            }
        }
        userStore.createUser(user);
        if (user.getIsMod() == Boolean.TRUE) {
            ConfigAdmin configAdmin = projectStore.getProject(projectId, true)
                    .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"))
                    .getVersionedConfigAdmin().getConfig();
            notificationService.onModInvite(configAdmin, user);
        }
        return user.toUserAdmin(sanitizer);
    }

    private Instant sanitizeCreated(Instant created) {
        Instant now = Instant.now();
        // Some clients always send a date, one that is not set is then the earliest they know of
        return created == null || !created.isAfter(Instant.EPOCH) || created.isAfter(now) ? now : created;
    }

    /** The person already exists as an author of imported content, so there is no other way for an admin to add them. */
    private UserAdmin admitImportedUserAdmin(String projectId, UserModel importedUser, UserCreateAdmin userCreateAdmin) {
        String userId = importedUser.getUserId();
        UserModel user = userStore.updateUser(projectId, userId, UserUpdateAdmin.builder()
                        .name(Strings.emptyToNull(userCreateAdmin.getName()))
                        .password(Strings.isNullOrEmpty(userCreateAdmin.getPassword())
                                ? null : passwordUtil.saltHashPassword(PasswordUtil.Type.USER, userCreateAdmin.getPassword(), userId))
                        .isMod(userCreateAdmin.getIsMod() == Boolean.TRUE ? true : null)
                        .build())
                .getUser();
        if (userCreateAdmin.getBalance() != null && userCreateAdmin.getBalance() != 0L) {
            user = userStore.updateUserBalance(projectId, userId, userCreateAdmin.getBalance(), Optional.empty()).getUser();
        }
        userStore.admitImportedUser(projectId, userId);
        onProfileUpdated(importedUser, user);

        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        if (user.getIsMod() == Boolean.TRUE) {
            notificationService.onModInvite(project.getVersionedConfigAdmin().getConfig(), user);
        }
        return user.toUserAdmin(sanitizer);
    }

    @RolesAllowed({Role.PROJECT_USER})
    @Limit(requiredPermits = 1)
    @Override
    public void userDelete(String projectId, String userId) {
        assertUserIsSelf(userId);
        // Otherwise the user could keep voting while votes are being withdrawn. The current session is needed to try again
        // if this fails, a guest has no other way to sign in.
        userStore.revokeSessions(projectId, userId, getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getSessionId));
        withdrawIdeaSupport(projectId, userId);
        deleteUsers(projectId, ImmutableList.of(userId));
        try {
            // Again for requests that were in progress
            withdrawIdeaSupport(projectId, userId);
        } catch (Exception ex) {
            log.warn("Failed to withdraw remaining support of deleted user {} in project {}", userId, projectId, ex);
        }
        authorUpdater.onUsersDeleted(projectId, ImmutableList.of(userId));
    }

    /**
     * Take back votes, expressions and funds given to posts. Otherwise a person could sign up again and be counted twice.
     */
    private void withdrawIdeaSupport(String projectId, String userId) {
        Optional<Project> projectOpt = projectStore.getProject(projectId, true);

        Optional<String> cursorOpt = Optional.empty();
        do {
            VoteStore.ListResponse<VoteStore.VoteModel> votes = voteStore.voteListByUser(projectId, userId, cursorOpt);
            votes.getItems().forEach(vote -> withdrawFromIdea(projectId, vote.getTargetId(), idea ->
                    ideaStore.voteIdea(projectId, idea.getIdeaId(), userId, VoteStore.VoteValue.None)));
            cursorOpt = votes.getCursorOpt();
        } while (cursorOpt.isPresent());

        do {
            VoteStore.ListResponse<VoteStore.ExpressModel> expressions = voteStore.expressListByUser(projectId, userId, cursorOpt);
            expressions.getItems().forEach(express -> withdrawFromIdea(projectId, express.getTargetId(), idea ->
                    ideaStore.expressIdeaSet(projectId, idea.getIdeaId(), userId,
                            expression -> projectOpt.map(project -> project.getCategoryExpressionWeight(idea.getCategoryId(), expression)).orElse(0d),
                            Optional.empty())));
            cursorOpt = expressions.getCursorOpt();
        } while (cursorOpt.isPresent());

        do {
            VoteStore.ListResponse<VoteStore.FundModel> funds = voteStore.fundListByUser(projectId, userId, cursorOpt);
            funds.getItems().stream()
                    .filter(fund -> fund.getFundAmount() > 0L)
                    .forEach(fund -> withdrawFromIdea(projectId, fund.getTargetId(), idea ->
                            ideaStore.fundIdea(projectId, idea.getIdeaId(), userId, -fund.getFundAmount(),
                                    TransactionType.VOTE.name().toLowerCase(), "Account deleted")));
            cursorOpt = funds.getCursorOpt();
        } while (cursorOpt.isPresent());
    }

    private void withdrawFromIdea(String projectId, String targetId, Consumer<IdeaModel> withdraw) {
        try {
            // Target may also be a comment, a category or a deleted post
            ideaStore.getIdea(projectId, targetId).ifPresent(withdraw);
        } catch (RuntimeException ex) {
            // Do not prevent the user from being deleted
            log.warn("Failed to withdraw support of deleted user, projectId {} targetId {}", projectId, targetId, ex);
        }
    }

    @RolesAllowed({Role.PROJECT_ANON})
    @Limit(requiredPermits = 10)
    @Override
    public User userGet(String projectId, String userId) {
        return userStore.getUser(projectId, userId)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "User not found"))
                .toUser(sanitizer);
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 1)
    @Override
    public void userDeleteAdmin(String projectId, String userId) {
        if (!securityContext.isUserInRole(Role.PROJECT_ADMIN)) {
            assertModeratorCanDelete(projectId, userId);
        }
        if (isSelf(userId)) {
            withdrawIdeaSupport(projectId, userId);
        }
        deleteUsers(projectId, ImmutableList.of(userId));
        authorUpdater.onUsersDeleted(projectId, ImmutableList.of(userId));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE})
    @Limit(requiredPermits = 1)
    @Override
    public void userDeleteBulkAdmin(String projectId, UserSearchAdmin userSearchAdmin) {
        sanitizer.searchText(userSearchAdmin.getSearchText());
        sanitizer.searchTextForDelete(userSearchAdmin.getSearchText());

        // Find all matches before deleting, deleting between pages shifts offset-based cursors
        Set<String> userIds = Sets.newLinkedHashSet();
        Optional<String> cursorOpt = Optional.empty();
        boolean hasProgress;
        do {
            UserStore.SearchUsersResponse searchResponse = userStore.searchUsers(
                    projectId,
                    userSearchAdmin,
                    true,
                    cursorOpt,
                    Optional.empty());
            hasProgress = userIds.addAll(searchResponse.getUserIds());
            cursorOpt = searchResponse.getCursorOpt();
        } while (cursorOpt.isPresent() && hasProgress);
        boolean isFiltered = userSearchAdmin.getIsMod() != null || !Strings.isNullOrEmpty(userSearchAdmin.getSearchText());
        List<ImmutableList<String>> deletedBatches = Lists.newArrayList();
        try {
            Iterables.partition(userIds, DefaultDynamoDbProvider.DYNAMO_WRITE_BATCH_MAX_SIZE).forEach(userIdsBatch -> {
                ImmutableList<String> userIdsToDelete = isFiltered
                        // The search index may be outdated or match loosely
                        ? userStore.getUsers(projectId, ImmutableList.copyOf(userIdsBatch)).values().stream()
                        .filter(user -> isMatching(user, userSearchAdmin))
                        .map(UserModel::getUserId)
                        .collect(ImmutableList.toImmutableList())
                        : ImmutableList.copyOf(userIdsBatch);
                if (!userIdsToDelete.isEmpty()) {
                    deleteUsers(projectId, userIdsToDelete);
                    deletedBatches.add(userIdsToDelete);
                }
            });
        } finally {
            // Takes a while if they wrote a lot
            deletedBatches.forEach(userIdsBatch -> authorUpdater.onUsersDeleted(projectId, userIdsBatch));
        }
    }

    private static boolean isMatching(UserModel user, UserSearchAdmin userSearchAdmin) {
        return (userSearchAdmin.getIsMod() == null
                || userSearchAdmin.getIsMod().equals(user.getIsMod() == Boolean.TRUE))
                && (Strings.isNullOrEmpty(userSearchAdmin.getSearchText())
                || StringUtils.containsIgnoreCase(user.getName(), userSearchAdmin.getSearchText())
                || StringUtils.containsIgnoreCase(user.getEmail(), userSearchAdmin.getSearchText()));
    }

    private void deleteUsers(String projectId, ImmutableList<String> userIds) {
        try {
            userStore.getUsers(projectId, userIds).values().forEach(user -> user.getSubscribedCategoryIds().forEach(categoryId ->
                    voteStore.vote(projectId, user.getUserId(), categoryId, VoteStore.VoteValue.None)));
        } catch (Exception ex) {
            // Non-fatal, subscribers that no longer exist are skipped
            log.warn("Failed to remove category subscriptions of deleted users in project {}", projectId, ex);
        }
        userStore.deleteUsers(projectId, userIds);
        try {
            contentStore.deleteProfilePics(projectId, userIds);
        } catch (Exception ex) {
            log.warn("Failed to delete profile pictures of deleted users in project {}", projectId, ex);
        }
        userIds.forEach(userId -> {
            try {
                notificationStore.notificationClearAll(projectId, userId);
            } catch (Exception ex) {
                // Non-fatal, notifications also expire on their own
                log.warn("Failed to clear notifications of deleted user {} in project {}", userId, projectId, ex);
            }
        });
    }

    @PermitAll
    @Limit(requiredPermits = 10, challengeAfter = 15)
    @Override
    public UserMeWithBalance userLogin(String projectId, UserLogin userLogin) {
        sanitizer.email(userLogin.getEmail());

        Optional<UserModel> userOpt = userStore.getUserByIdentifier(projectId, UserStore.IdentifierType.EMAIL, userLogin.getEmail());
        if (!userOpt.isPresent()) {
            log.info("User login with non-existent email {}", userLogin.getEmail());
            throw new ApiException(Response.Status.UNAUTHORIZED, "Email or password incorrect");
        }
        UserModel user = userOpt.get();

        // A code sent by email is as good as the link in the same email
        if (user.hasSingleSignOn() && !Strings.isNullOrEmpty(userLogin.getPassword())) {
            log.info("Account password-login for sso user {}", user.getEmail());
            throw new ApiException(Response.Status.UNAUTHORIZED, "Email or password incorrect");
        }

        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        if (!isEmailLoginAllowed(project, user)) {
            log.info("Account login for user that is no longer allowed to login via email {}", user.getEmail());
            throw new ApiException(Response.Status.UNAUTHORIZED, "Email or password incorrect");
        }

        if (!Strings.isNullOrEmpty(userLogin.getPassword())) {
            if (Strings.isNullOrEmpty(user.getPassword())) {
                log.info("Account password-login for user with no password for email {}", user.getEmail());
                throw new ApiException(Response.Status.UNAUTHORIZED, "Email or password incorrect");
            } else if (!passwordUtil.verify(PasswordUtil.Type.USER, userLogin.getPassword(), user.getUserId(), user.getPassword())) {
                log.info("Account login incorrect password for email {}", user.getEmail());
                throw new ApiException(Response.Status.UNAUTHORIZED, "Email or password incorrect");
            } else if (isEmailProofRequired(project, user)) {
                log.info("Account password-login for user with unverified email {}", user.getEmail());
                throw new ApiException(Response.Status.UNAUTHORIZED, "Verify your email by signing in with a code sent to it");
            }
            if (passwordUtil.needsRehash(user.getPassword())) {
                // Upgrade legacy hashes now that we have the plaintext
                user = userStore.rehashPassword(projectId, user.getUserId(), user.getPassword(),
                                passwordUtil.saltHashPassword(PasswordUtil.Type.USER, userLogin.getPassword(), user.getUserId()))
                        .orElse(user);
            }
            log.debug("Successful user login for email {} via password", userLogin.getEmail());
        } else if (!Strings.isNullOrEmpty(userLogin.getToken())) {
            boolean loginViaEmailVerified = useEmailToken(userLogin.getToken(), "loginViaEmail", projectId, userLogin.getEmail());
            if (!loginViaEmailVerified) {
                log.info("Account login incorrect token for email {}", user.getEmail());
                throw new ApiException(Response.Status.UNAUTHORIZED, "Email or password incorrect");
            }
            if (!userBindUtil.tryAdmit(user)) {
                throw new ApiException(Response.Status.UNAUTHORIZED, "Email or password incorrect");
            }
            user = userStore.confirmEmail(user, userLogin.getEmail())
                    .orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED, "Email or password incorrect"));
            log.debug("Successful user login for email {} via token", userLogin.getEmail());
        } else {
            log.warn("Account login attempt without email or token for email {}", user.getEmail());
            throw new ApiException(Response.Status.BAD_REQUEST, "Password or token must be supplied");
        }

        if (!ProjectAccess.isAdmitted(project, user)) {
            throw new ApiException(Response.Status.UNAUTHORIZED, "This project no longer allows you to sign in this way");
        }

        UserSession session = userStore.createSession(
                user,
                Instant.now().plus(config.sessionExpiry()).getEpochSecond(),
                authCookie.isHostCookie(USER_AUTH_COOKIE_NAME_PREFIX + projectId));
        if (!isLoginCurrent(user, userLogin.getPassword())) {
            userStore.revokeSession(session);
            throw new ApiException(Response.Status.UNAUTHORIZED, "Email or password incorrect");
        }
        authCookie.setAuthCookie(request, response, USER_AUTH_COOKIE_NAME_PREFIX + projectId, session.getSessionId(), session.getTtlInEpochSec());

        return user.toUserMeWithBalance(project.getIntercomEmailToIdentityFun(), sanitizer);
    }

    /**
     * The email or password may have been changed since it was verified. Must be called after creating a session, as only
     * the sessions that exist at the time of the change are revoked.
     */
    private boolean isLoginCurrent(UserModel userVerified, String password) {
        return userStore.getUser(userVerified.getProjectId(), userVerified.getUserId(), true)
                .filter(user -> Objects.equals(user.getEmail(), userVerified.getEmail()))
                .filter(user -> Strings.isNullOrEmpty(password)
                        || (!Strings.isNullOrEmpty(user.getPassword())
                        && (user.getPassword().equals(userVerified.getPassword())
                        || passwordUtil.verify(PasswordUtil.Type.USER, password, user.getUserId(), user.getPassword()))))
                .isPresent();
    }

    /**
     * Whether an existing user may still sign in by email or password. Moderators always may: they are invited by email
     * even if the portal itself does not offer it.
     */
    private boolean isEmailLoginAllowed(Project project, UserModel user) {
        if (user.getIsMod() == Boolean.TRUE) {
            return true;
        }
        EmailSignup emailSignup = getEmailSignup(project);
        return emailSignup != null
                && ProjectAccess.isDomainAllowed(emailSignup, user.getEmail())
                && ProjectAccess.check(project, user) != ProjectAccess.Admission.REFUSED
                && userBindUtil.canSignIn(user);
    }

    /** The domain only means something if the user has access to the mailbox, a password does not show that. */
    private boolean isEmailProofRequired(Project project, UserModel user) {
        EmailSignup emailSignup = getEmailSignup(project);
        return user.getIsMod() != Boolean.TRUE
                && emailSignup != null
                && !user.hasProvenEmail()
                && (emailSignup.getAllowedDomains() != null
                || ProjectAccess.check(project, user) == ProjectAccess.Admission.EMAIL_UNVERIFIED);
    }

    private EmailSignup getEmailSignup(Project project) {
        return project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods().getEmail();
    }

    @PermitAll
    @Limit(requiredPermits = 1)
    @Override
    public void userLogout(String projectId) {
        Optional<ExtendedPrincipal> extendedPrincipal = getExtendedPrincipal();
        if (!extendedPrincipal.isPresent() || !extendedPrincipal.get().getAuthenticatedUserSessionOpt().isPresent()) {
            log.trace("Cannot logout user, already not logged in");
            return;
        }
        UserSession session = extendedPrincipal.get().getAuthenticatedUserSessionOpt().get();

        log.debug("Logout session for user {}", session.getUserId());
        userStore.revokeSession(session);

        authCookie.unsetAuthCookie(request, response, USER_AUTH_COOKIE_NAME_PREFIX + projectId);
    }

    @RolesAllowed({Role.PROJECT_USER})
    @Limit(requiredPermits = 1, challengeAfter = 20)
    @Override
    public UserMe userUpdate(String projectId, String userId, UserUpdate userUpdate) {
        assertUserIsSelf(userId);
        sanitizer.userName(userUpdate.getName());
        sanitizer.email(userUpdate.getEmail());
        sanitizer.userPic(projectId, userId, userUpdate.getPic(), userUpdate.getPicUrl());
        sanitizer.pushToken(userUpdate.getIosPushToken());
        sanitizer.pushToken(userUpdate.getAndroidPushToken());
        sanitizer.pushToken(userUpdate.getBrowserPushToken());

        UserModel user = userStore.getUser(projectId, userId)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "User not found"));

        if (user.hasSingleSignOn()) {
            if (!Strings.isNullOrEmpty(userUpdate.getEmail())) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Cannot change email when using Single Sign-On");
            }
            if (!Strings.isNullOrEmpty(userUpdate.getName())) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Cannot change name when using Single Sign-On");
            }
            if (!Strings.isNullOrEmpty(userUpdate.getPassword())) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Cannot set a password when using Single Sign-On");
            }
        }

        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));

        boolean newEmailVerified = false;
        if (isEmailChanged(user, userUpdate.getEmail())
                && assertEmailChangeAllowed(project, user, userUpdate.getEmail())) {
            if (Strings.isNullOrEmpty(userUpdate.getEmailVerification())) {
                if (userStore.getUserByIdentifier(projectId, UserStore.IdentifierType.EMAIL, userUpdate.getEmail()).isPresent()) {
                    throw new ApiException(Response.Status.CONFLICT, "User with your sign in details already exists, please choose another.");
                }
                signupEmailChallenge.require(request, projectId);
                if (tokenVerifyStore.tryAcquireVerificationEmail("userUpdateEmailVerify", projectId, userUpdate.getEmail())) {
                    TokenVerifyStore.Token token = tokenVerifyStore.createToken(emailUpdateTargetId(projectId, userId, userUpdate.getEmail()));
                    notificationService.onEmailVerify(
                            project.getVersionedConfigAdmin().getConfig(),
                            userUpdate.getEmail(),
                            token.getToken());
                }
                // Everything but the email is applied, client repeats the request with the code
                userUpdate = userUpdate.toBuilder().email(null).build();
            } else {
                newEmailVerified = tokenVerifyStore.useToken(userUpdate.getEmailVerification(), emailUpdateTargetId(projectId, userId, userUpdate.getEmail()));
                if (!newEmailVerified) {
                    throw new ApiException(Response.Status.BAD_REQUEST, "Invalid code");
                }
            }
        }

        UserModel userUpdated = userStore.updateUser(
                user,
                userUpdate.toBuilder().password(hashPassword(userUpdate.getPassword(), userId)).build(),
                newEmailVerified).getUser();
        onCredentialsUpdated(project, user, userUpdate.getEmail(), userUpdate.getPassword(), newEmailVerified);
        onProfileUpdated(user, userUpdated);

        return userUpdated.toUserMe(project.getIntercomEmailToIdentityFun(), sanitizer);
    }

    private static String emailUpdateTargetId(String projectId, String userId, String email) {
        return String.join("/", "userUpdateEmailVerify", projectId, userId, Ascii.toLowerCase(email));
    }

    private boolean isEmailChanged(UserModel user, String email) {
        // Another spelling is the same mailbox
        return email != null && !EmailUtil.isSameAddress(email, user.getEmail());
    }

    /**
     * Signup rules apply to an email added or changed later too.
     *
     * @return Whether the user must prove to own the new email
     */
    private boolean assertEmailChangeAllowed(Project project, UserModel user, String email) {
        EmailSignup emailSignup = project.getVersionedConfigAdmin()
                .getConfig()
                .getUsers()
                .getOnboarding()
                .getNotificationMethods()
                .getEmail();
        if (Strings.isNullOrEmpty(user.getEmail())
                && (emailSignup == null || emailSignup.getMode() == EmailSignup.ModeEnum.LOGINONLY)) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Email signup not allowed.");
        }
        if (emailSignup == null || !isEmailVerificationRequired(emailSignup)) {
            return false;
        }
        if (Strings.isNullOrEmpty(email)) {
            // The previous email could be used to sign up again while the user keeps its votes and credits
            throw new ApiException(Response.Status.BAD_REQUEST, "Email cannot be removed");
        }
        // Moderators are invited by email regardless of the domain
        return user.getIsMod() == Boolean.TRUE || assertDomainAllowed(emailSignup, email);
    }

    /** @return Whether the user must prove to own the email */
    private boolean assertDomainAllowed(EmailSignup emailSignup, String email) {
        if (!ProjectAccess.isDomainAllowed(emailSignup, email)) {
            throw new ApiException(
                    Response.Status.BAD_REQUEST,
                    "Allowed domains are " + String.join(", ", emailSignup.getAllowedDomains()));
        }
        return isEmailVerificationRequired(emailSignup);
    }

    private boolean isEmailVerificationRequired(EmailSignup emailSignup) {
        return EmailSignup.VerificationEnum.REQUIRED.equals(emailSignup.getVerification())
                || emailSignup.getAllowedDomains() != null;
    }

    /** Null leaves the password unchanged and empty removes it */
    private String hashPassword(String password, String userId) {
        return Strings.isNullOrEmpty(password)
                ? password : passwordUtil.saltHashPassword(PasswordUtil.Type.USER, password, userId);
    }

    /**
     * @param user  User prior to the update
     * @param email Updated email if any
     * @param newEmailVerified Whether the user proved to own the updated email
     */
    private void onCredentialsUpdated(Project project, UserModel user, String email, String password, boolean newEmailVerified) {
        boolean emailChanged = isEmailChanged(user, email);
        Optional<UserSession> ownSessionOpt = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .filter(session -> user.getUserId().equals(session.getUserId()));
        if (emailChanged || password != null) {
            userStore.revokeSessions(user.getProjectId(), user.getUserId(), ownSessionOpt.map(UserSession::getSessionId));
        }
        if (emailChanged
                && !Strings.isNullOrEmpty(user.getEmail())
                && !isWithinEmailChangeCooldown(user.getEmailLastUpdated())) {
            // An admin may be moving the user off a mailbox that is no longer theirs, don't let it back in
            boolean canRecover = ownSessionOpt.isPresent()
                    && !user.hasSingleSignOn()
                    // The owner may be undoing someone else's change, don't let that person back in
                    && !isWithinEmailChangeCooldown(user.getEmailChangedAt());
            notificationService.onEmailChanged(project.getVersionedConfigAdmin().getConfig(), user, user.getEmail(), canRecover, newEmailVerified);
        }
    }

    private void onProfileUpdated(UserModel user, UserModel userUpdated) {
        if (!Strings.isNullOrEmpty(user.getPicUrl()) && Strings.isNullOrEmpty(userUpdated.getPicUrl())) {
            try {
                contentStore.deleteProfilePics(user.getProjectId(), ImmutableList.of(user.getUserId()));
            } catch (Exception ex) {
                log.warn("Failed to delete removed profile picture of user {} in project {}", user.getUserId(), user.getProjectId(), ex);
            }
        }
        authorUpdater.onUserUpdated(user, userUpdated);
    }

    private boolean isWithinEmailChangeCooldown(Instant lastChange) {
        return lastChange != null
                && !lastChange.plus(config.sendOnEmailChangedEmailIfLastChangeGreaterThan()).isBefore(Instant.now());
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 1)
    @Override
    public UserAdmin userUpdateAdmin(String projectId, String userId, UserUpdateAdmin userUpdateAdmin) {
        sanitizer.userName(userUpdateAdmin.getName());
        sanitizer.email(userUpdateAdmin.getEmail());
        sanitizer.userPic(projectId, userId, userUpdateAdmin.getPic(), userUpdateAdmin.getPicUrl());

        UserModel user = userStore.getUser(projectId, userId)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "User not found"));
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        if (!securityContext.isUserInRole(Role.PROJECT_ADMIN)) {
            assertModeratorCanUpdate(project, user, userUpdateAdmin);
        }

        if (userUpdateAdmin.getTransactionCreate() != null) {
            assertCreditAmountInRange(userUpdateAdmin.getTransactionCreate().getAmount());
            TransactionModel transaction = voteStore.balanceAdjust(
                    projectId,
                    userId,
                    userUpdateAdmin.getTransactionCreate().getAmount(),
                    Optional.ofNullable(Strings.emptyToNull(userUpdateAdmin.getTransactionCreate().getSummary())).orElse("Admin adjustment"),
                    Optional.empty());
            userStore.indexUserBalance(projectId, userId);
            UserModel userWithBalance = user.toBuilder().balance(user.getBalance() + transaction.getAmount()).build();
            notificationService.onCreditChanged(project.getVersionedConfigAdmin().getConfig(), userWithBalance, transaction);
        }
        boolean isAccessRevoked = false;
        if (userUpdateAdmin.getIsMod() == Boolean.TRUE && user.getIsMod() != Boolean.TRUE) {
            // What was proven about the previous email says nothing about the new one
            UserModel userToAppoint = isEmailChanged(user, userUpdateAdmin.getEmail())
                    ? userStore.updateUser(projectId, userId, UserUpdateAdmin.builder().email(userUpdateAdmin.getEmail()).build()).getUser()
                    : user;
            // The admin means the owner of the email, who may not be the one that signed up with it
            isAccessRevoked = !Strings.isNullOrEmpty(userToAppoint.getEmail())
                    && userStore.revokeUnprovenAccess(userToAppoint).isPresent();
        }
        UserModel userUpdated = userStore.updateUser(
                projectId,
                userId,
                userUpdateAdmin.toBuilder().password(hashPassword(userUpdateAdmin.getPassword(), userId)).build()).getUser();
        if (!Strings.isNullOrEmpty(userUpdateAdmin.getEmail())
                || !Strings.isNullOrEmpty(userUpdateAdmin.getPassword())
                || userUpdateAdmin.getIsMod() == Boolean.TRUE) {
            // Setting up how someone signs in lets them in, even if so far only known as an author of imported content
            userStore.admitImportedUser(projectId, userId);
        }
        onCredentialsUpdated(project, user, userUpdateAdmin.getEmail(), userUpdateAdmin.getPassword(), false);
        onProfileUpdated(user, userUpdated);
        if (isAccessRevoked) {
            notificationService.onModInvite(project.getVersionedConfigAdmin().getConfig(), userUpdated);
        }
        return userUpdated.toUserAdmin(sanitizer);
    }

    /** Moderators manage content, only project admins decide who is a moderator and how others sign in. */
    private void assertModeratorCanUpdate(Project project, UserModel user, UserUpdateAdmin userUpdateAdmin) {
        if (userUpdateAdmin.getIsMod() != null
                && (userUpdateAdmin.getIsMod() == Boolean.TRUE) != (user.getIsMod() == Boolean.TRUE)) {
            throw new ApiException(Response.Status.FORBIDDEN, "Only project admins can change who is a moderator");
        }
        boolean emailChanged = isEmailChanged(user, userUpdateAdmin.getEmail());
        if (!emailChanged && userUpdateAdmin.getPassword() == null) {
            return;
        }
        if (!isSelf(user.getUserId()) || user.hasSingleSignOn()) {
            throw new ApiException(Response.Status.FORBIDDEN, "Only project admins can change email and password");
        }
        if (emailChanged && assertEmailChangeAllowed(project, user, userUpdateAdmin.getEmail())) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Change your email from your account page to verify it");
        }
    }

    /** Deleting a user takes away more than the role */
    private void assertModeratorCanDelete(String projectId, String userId) {
        if (isSelf(userId)) {
            return;
        }
        Optional<UserModel> userOpt = userStore.getUser(projectId, userId);
        boolean isModerator = userOpt.filter(user -> user.getIsMod() == Boolean.TRUE).isPresent();
        boolean isTeammate = userOpt.map(UserModel::getSsoGuid)
                .filter(guid -> projectStore.getProject(projectId, true).filter(project -> project.isAdmin(guid)).isPresent())
                .isPresent();
        if (isModerator || isTeammate) {
            throw new ApiException(Response.Status.FORBIDDEN, "Only project admins can delete a moderator");
        }
    }

    private boolean isSelf(String userId) {
        return getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserSession::getUserId)
                .filter(userId::equals)
                .isPresent();
    }

    @RolesAllowed({Role.PROJECT_ADMIN, Role.PROJECT_MODERATOR})
    @Limit(requiredPermits = 1)
    @Override
    public UserAdmin userGetAdmin(String projectId, String userId) {
        projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        return userStore.getUser(projectId, userId)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "User not found"))
                .toUserAdmin(sanitizer);
    }

    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 10)
    @Override
    public HistogramResponse userHistogramAdmin(String projectId, HistogramSearchAdmin histogramSearchAdmin) {
        return userStore.histogram(projectId, histogramSearchAdmin);
    }

    @RolesAllowed({Role.PROJECT_ADMIN, Role.PROJECT_MODERATOR, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 10)
    @Override
    public UserSearchResponse userSearchAdmin(String projectId, UserSearchAdmin userSearchAdmin, String cursor) {
        sanitizer.searchText(userSearchAdmin.getSearchText());

        SearchUsersResponse searchUsersResponse = userStore.searchUsers(
                projectId,
                userSearchAdmin,
                false,
                Optional.ofNullable(Strings.emptyToNull(cursor)),
                config.searchPageSize());

        final ImmutableMap<String, UserModel> usersById;
        if (searchUsersResponse.getUserIds().isEmpty()) {
            usersById = ImmutableMap.of();
        } else {
            usersById = userStore.getUsers(projectId, searchUsersResponse.getUserIds());
        }

        projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        return new UserSearchResponse(
                searchUsersResponse.getCursorOpt().orElse(null),
                searchUsersResponse.getUserIds().stream()
                        .map(usersById::get)
                        .filter(Objects::nonNull)
                        .map(loggedInUser -> loggedInUser.toUserAdmin(sanitizer))
                        .collect(ImmutableList.toImmutableList()),
                new Hits(
                        searchUsersResponse.getTotalHits(),
                        searchUsersResponse.isTotalHitsGte() ? true : null));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE})
    @Limit(requiredPermits = 100)
    @Override
    public void userSubscribeAdmin(String projectId, SubscriptionListenerUser subscriptionListener) {
        webhookService.assertEnabled();
        outboundUrlGuard.validate(subscriptionListener.getListenerUrl(), "Listener URL");
        projectStore.addWebhookListener(projectId, new ProjectStore.WebhookListener(
                ResourceType.USER,
                subscriptionListener.getEventType().name(),
                subscriptionListener.getListenerUrl()));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE})
    @Limit(requiredPermits = 1)
    @Override
    public void userUnsubscribeAdmin(String projectId, SubscriptionListenerUser subscriptionListener) {
        projectStore.removeWebhookListener(projectId, new ProjectStore.WebhookListener(
                ResourceType.USER,
                subscriptionListener.getEventType().name(),
                subscriptionListener.getListenerUrl()));
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(UserResource.class);
                install(ConfigSystem.configModule(Config.class));
                Multibinder.newSetBinder(binder(), Object.class, Names.named(Application.RESOURCE_NAME)).addBinding()
                        .to(UserResource.class);
            }
        };
    }
}
