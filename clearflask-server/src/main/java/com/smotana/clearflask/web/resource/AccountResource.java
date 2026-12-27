// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.common.primitives.Longs;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.google.inject.AbstractModule;
import com.google.inject.Module;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.name.Names;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.kik.config.ice.annotations.NoDefaultValue;
import com.smotana.clearflask.antispam.AntiSpam;
import com.smotana.clearflask.api.AccountAdminApi;
import com.smotana.clearflask.api.AccountApi;
import com.smotana.clearflask.api.AccountSuperAdminApi;
import com.smotana.clearflask.api.PlanAdminApi;
import com.smotana.clearflask.api.PlanSuperAdminApi;
import com.smotana.clearflask.api.model.AccountAcceptInvitationResponse;
import com.smotana.clearflask.api.model.AccountAdmin;
import com.smotana.clearflask.api.model.AccountVerifyEmailAdmin;
import com.smotana.clearflask.api.model.RegistrationAbuseSettings;
import com.smotana.clearflask.web.security.RegistrationAbusePolicy;
import com.smotana.clearflask.api.model.AccountAttrsUpdateAdmin;
import com.smotana.clearflask.api.model.AccountBilling;
import com.smotana.clearflask.api.model.AccountBillingPayment;
import com.smotana.clearflask.api.model.AccountBillingPaymentActionRequired;
import com.smotana.clearflask.api.model.AccountBindAdmin;
import com.smotana.clearflask.api.model.AccountBindAdminResponse;
import com.smotana.clearflask.api.model.AccountCreditAdjustment;
import com.smotana.clearflask.api.model.AccountResetToStripeTrialSuperAdmin;
import com.smotana.clearflask.api.model.AccountDeleteSuperAdmin;
import com.smotana.clearflask.api.model.AccountForgotPassword;
import com.smotana.clearflask.api.model.AccountLogin;
import com.smotana.clearflask.api.model.AccountPasswordReset;
import com.smotana.clearflask.api.model.AccountLoginAs;
import com.smotana.clearflask.api.model.AccountSearchResponse;
import com.smotana.clearflask.api.model.AccountSearchSuperAdmin;
import com.smotana.clearflask.api.model.AccountSignupAdmin;
import com.smotana.clearflask.api.model.AccountUpdateAdmin;
import com.smotana.clearflask.api.model.AccountUpdateSuperAdmin;
import com.smotana.clearflask.api.model.AllPlansGetResponse;
import com.smotana.clearflask.api.model.AvailableJiraProjects;
import com.smotana.clearflask.api.model.AvailableRepos;
import com.smotana.clearflask.api.model.CouponGenerateSuperAdmin;
import com.smotana.clearflask.api.model.JiraIssueTypesResponse;
import com.smotana.clearflask.api.model.JiraStatusesResponse;
import com.smotana.clearflask.api.model.GitLabAvailableProjects;
import com.smotana.clearflask.api.model.GitLabGetProjectsBody;
import com.smotana.clearflask.api.model.InvitationResult;
import com.smotana.clearflask.api.model.InvoiceHtmlResponse;
import com.smotana.clearflask.api.model.Invoices;
import com.smotana.clearflask.api.model.LegalResponse;
import com.smotana.clearflask.api.model.Plan;
import com.smotana.clearflask.api.model.PlanPricingAdmins;
import com.smotana.clearflask.api.model.PlansGetResponse;
import com.smotana.clearflask.api.model.ProjectOwnerSwapSuperAdmin;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.api.model.ViewCouponResponse;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.billing.Billing.Gateway;
import com.smotana.clearflask.billing.CouponStore;
import com.smotana.clearflask.billing.CouponStore.CouponModel;
import com.smotana.clearflask.billing.PlanConstants;
import com.smotana.clearflask.billing.PlanStore;
import com.smotana.clearflask.billing.PlanStore;
import com.smotana.clearflask.billing.PlanStore.PlanWithAddons;
import com.smotana.clearflask.billing.PlanVerifyStore;
import com.smotana.clearflask.billing.RequiresUpgradeException;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.security.ClearFlaskSso;
import com.smotana.clearflask.security.EmailValidator;
import com.smotana.clearflask.security.limiter.Limit;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.store.AccountStore.AccountSession;
import com.smotana.clearflask.store.AccountStore.SearchAccountsResponse;
import com.smotana.clearflask.store.GitHubStore;
import com.smotana.clearflask.store.JiraStore;
import com.smotana.clearflask.store.GitLabStore;
import com.smotana.clearflask.store.SlackStore;
import com.smotana.clearflask.store.LegalStore;
import com.smotana.clearflask.store.LocalLicenseStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.InvitationModel;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.RemoteLicenseStore;
import com.smotana.clearflask.store.TokenVerifyStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.AdminEmailIdentity;
import com.smotana.clearflask.util.ChatwootUtil;
import com.smotana.clearflask.util.Extern;
import com.smotana.clearflask.util.IntercomUtil;
import com.smotana.clearflask.util.IpUtil;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.util.OAuthUtil;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.util.PasswordUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.AuthCookie;
import com.smotana.clearflask.web.security.RegistrationCaptcha;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.security.SuperAdminPredicate;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.StringUtils;
import org.joda.time.DateTime;
import org.joda.time.DateTimeZone;
import org.joda.time.LocalDate;
import org.killbill.billing.catalog.api.PhaseType;
import org.killbill.billing.client.model.gen.EventSubscription;
import org.killbill.billing.client.model.gen.Subscription;
import org.killbill.billing.entitlement.api.SubscriptionEventType;

import javax.annotation.security.PermitAll;
import javax.annotation.security.RolesAllowed;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.ws.rs.NotFoundException;
import javax.ws.rs.Path;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.StreamingOutput;
import java.io.PrintWriter;
import java.time.Duration;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static com.google.common.base.Preconditions.checkState;

@Slf4j
@Singleton
@Path(Application.RESOURCE_VERSION)
public class AccountResource extends AbstractResource implements AccountApi, AccountAdminApi, AccountSuperAdminApi, PlanAdminApi, PlanSuperAdminApi {

    private static final int PASSWORD_MAX_LENGTH = 1000;
    private static final int API_KEY_MAX_LENGTH = 200;
    private static final int ATTRS_MAX_COUNT = 50;
    private static final int ATTRS_KEY_MAX_LENGTH = 100;
    private static final int ATTRS_VALUE_MAX_LENGTH = 1000;
    private static final int ATTRS_MAX_LENGTH = 20_000;
    private static final int ATTRS_UPDATE_ATTEMPTS = 5;

    public interface Config {
        @DefaultValue("P30D")
        Duration sessionExpiry();

        @DefaultValue("P20D")
        Duration sessionRenewIfExpiringIn();

        @DefaultValue("789180657123-biqq6mkgvrkirava961ujkacni5qebuf.apps.googleusercontent.com")
        String oauthGoogleClientId();

        @NoDefaultValue
        String oauthGoogleClientSecret();

        @DefaultValue("2c6e8437eaa489e69c38")
        String oauthGithubClientId();

        @NoDefaultValue
        String oauthGithubClientSecret();

        @DefaultValue("true")
        boolean signupEnabled();

        /**
         * For testing only, allow signup and plan changes to any plan
         */
        @DefaultValue("false")
        boolean enableNonPublicPlans();
    }

    public static final String SUPER_ADMIN_AUTH_COOKIE_NAME = "cf_sup_auth";
    public static final String ACCOUNT_AUTH_COOKIE_NAME = "cf_act_auth";
    @VisibleForTesting
    static final int LICENSE_CHECK_MAX_FAILURES_PER_HOUR = 20;

    private final Cache<String, AtomicInteger> licenseCheckFailures = CacheBuilder.newBuilder()
            .expireAfterWrite(Duration.ofHours(1))
            .maximumSize(100_000)
            .build();

    @Inject
    private OutboundUrlGuard outboundUrlGuard;
    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private Environment env;
    @Inject
    private Gson gson;
    @Inject
    private ProjectResource projectResource;
    @Inject
    private Billing billing;
    @Inject
    private AccountStore accountStore;
    @Inject
    private UserStore userStore;
    @Inject
    private PlanStore planStore;
    @Inject
    private PlanVerifyStore planVerifyStore;
    @Inject
    private LegalStore legalStore;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private TokenVerifyStore tokenVerifyStore;
    @Inject
    private GitHubStore gitHubStore;
    @Inject
    private JiraStore jiraStore;
    @Inject
    private GitLabStore gitLabStore;
    @Inject
    private SlackStore slackStore;
    @Inject
    private CouponStore couponStore;
    @Inject
    private PasswordUtil passwordUtil;
    @Inject
    private AuthCookie authCookie;
    @Inject
    private ClearFlaskSso cfSso;
    @Inject
    private SuperAdminPredicate superAdminPredicate;
    @Inject
    private NotificationService notificationService;
    @Inject
    private IntercomUtil intercomUtil;
    @Inject
    private ChatwootUtil chatwootUtil;
    @Inject
    private EmailValidator emailValidator;
    @Inject
    private RemoteLicenseStore remoteLicenseStore;
    @Inject
    private LocalLicenseStore localLicenseStore;
    @Inject
    private AntiSpam antiSpam;
    @Inject
    private RegistrationCaptcha registrationCaptcha;
    @Inject
    private RegistrationAbusePolicy registrationAbusePolicy;
    @Inject
    private com.smotana.clearflask.web.security.AdminEmailVerification adminEmailVerification;

    @PermitAll
    @Limit(requiredPermits = 10)
    @Override
    public AccountBindAdminResponse accountBindAdmin(AccountBindAdmin accountBindAdmin) {
        Optional<Account> accountOpt = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .flatMap(accountId -> accountStore.getAccount(accountId, false));
        Optional<Account> superAccountOpt = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedSuperAccountIdOpt)
                .flatMap(accountId -> accountStore.getAccount(accountId, false));

        // Token refresh
        Optional<AccountSession> accountSessionOpt = getExtendedPrincipal().flatMap(ExtendedPrincipal::getAccountSessionOpt);
        if (accountSessionOpt.isPresent() && accountSessionOpt.get().getTtlInEpochSec() < Instant.now().plus(config.sessionRenewIfExpiringIn()).getEpochSecond()) {
            accountSessionOpt = Optional.of(accountStore.refreshSession(
                    accountSessionOpt.get(),
                    Instant.now().plus(config.sessionExpiry()).getEpochSecond()));

            authCookie.setAuthCookie(request, response, ACCOUNT_AUTH_COOKIE_NAME, accountSessionOpt.get().getSessionId(), accountSessionOpt.get().getTtlInEpochSec());
        }
        Optional<AccountSession> superAccountSessionOpt = getExtendedPrincipal().flatMap(ExtendedPrincipal::getSuperAccountSessionOpt);
        if (superAccountSessionOpt.isPresent()) {
            if (superAccountSessionOpt.get().getTtlInEpochSec() < Instant.now().plus(config.sessionRenewIfExpiringIn()).getEpochSecond()) {
                superAccountSessionOpt = Optional.of(accountStore.refreshSession(
                        superAccountSessionOpt.get(),
                        Instant.now().plus(config.sessionExpiry()).getEpochSecond()));

                authCookie.setAuthCookie(request, response, SUPER_ADMIN_AUTH_COOKIE_NAME, superAccountSessionOpt.get().getSessionId(), superAccountSessionOpt.get().getTtlInEpochSec());
            }
        }

        // TODO OAuth login/signup should be refactored outside of bind into is own separate API
        boolean created = false;
        if (accountBindAdmin != null
                && accountBindAdmin.getOauthToken() != null) {
            // Whoever just signed in with a provider may not be who is signed in already
            accountOpt = Optional.empty();
            // Challenge before consuming the provider's one-use OAuth code.
            registrationCaptcha.requireCaptcha(request, getExtendedPrincipal());
            Optional<OAuthUtil.OAuthResult> oauthResult;
            boolean trustEmailVerified = false;
            String providerName = "OAuth provider";
            // Matches mock "bathtub" OAuth provider defined in oauthUtil.ts
            if (!env.isProduction() && "bathtub".equals(accountBindAdmin.getOauthToken().getId())) {
                providerName = "Bathtub";
                Map<String, String> codeParsed = gson.fromJson(accountBindAdmin.getOauthToken().getCode(), new TypeToken<Map<String, String>>() {
                }.getType());
                oauthResult = Optional.of(new OAuthUtil.OAuthResult(
                        codeParsed.get("guid"),
                        Optional.ofNullable(codeParsed.get("name")),
                        Optional.ofNullable(codeParsed.get("email")),
                        false));
            } else {
                String tokenUrl;
                String userProfileUrl;
                String clientSecret;
                String guidJsonPath;
                String nameJsonPath;
                Optional<String> emailUrlOpt = Optional.empty();
                String emailJsonPath;
                if (config.oauthGithubClientId().equals(accountBindAdmin.getOauthToken().getId())) {
                    providerName = "GitHub";
                    tokenUrl = "https://github.com/login/oauth/access_token";
                    userProfileUrl = "https://api.github.com/user";
                    guidJsonPath = "id";
                    nameJsonPath = "['name','login']";
                    emailUrlOpt = Optional.of("https://api.github.com/user/emails");
                    // IMPORTANT: If you remove the 'verified == true' predicate, set trustEmailVerified to false
                    emailJsonPath = "[?(@.verified == true)][?(@.primary == true)].email";
                    clientSecret = config.oauthGithubClientSecret();
                    trustEmailVerified = true; // Verified as only verified emails are considered
                } else if (config.oauthGoogleClientId().equals(accountBindAdmin.getOauthToken().getId())) {
                    providerName = "Google";
                    tokenUrl = "https://www.googleapis.com/oauth2/v4/token";
                    userProfileUrl = "https://www.googleapis.com/oauth2/v2/userinfo";
                    guidJsonPath = "id";
                    nameJsonPath = "name";
                    emailJsonPath = "email";
                    clientSecret = config.oauthGoogleClientSecret();
                    trustEmailVerified = true; // Only once Google asserts it in the response, see below
                } else {
                    throw new ApiException(Response.Status.BAD_REQUEST, "OAuth provider not supported");
                }
                oauthResult = OAuthUtil.fetch(
                        outboundUrlGuard,
                        gson,
                        "account",
                        Application.getUrlScheme(configApp) + configApp.domain() + "/login",
                        tokenUrl,
                        userProfileUrl,
                        guidJsonPath,
                        Optional.of(nameJsonPath),
                        emailUrlOpt,
                        Optional.of(emailJsonPath),
                        accountBindAdmin.getOauthToken().getId(),
                        clientSecret,
                        accountBindAdmin.getOauthToken().getCode());
            }
            // An email field alone does not say that the provider has verified it
            trustEmailVerified = trustEmailVerified && oauthResult.map(OAuthUtil.OAuthResult::isEmailVerified).orElse(false);
            if (oauthResult.isPresent()) {
                accountOpt = accountStore.getAccountByOauthGuid(oauthResult.get().getGuid());
                if (accountOpt.isEmpty()) {
                    String email = oauthResult.get().getEmailOpt().orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST,
                            "OAuth provider did not give us your email, please sign up using an email directly."));
                    if (trustEmailVerified) {
                        accountOpt = accountStore.getAccountByEmail(email);
                        if (accountOpt.isPresent() && !Boolean.TRUE.equals(accountOpt.get().getEmailVerified())
                                && Strings.isNullOrEmpty(accountOpt.get().getPassword())) {
                            throw new ApiException(Response.Status.CONFLICT, "This email signs in with a different provider (Google or GitHub). Sign in with that one and verify your email first.");
                        }
                        if (accountOpt.isPresent() && !Boolean.TRUE.equals(accountOpt.get().getEmailVerified())) {
                            throw new ApiException(Response.Status.CONFLICT, "Sign in with your password and verify your email before linking another sign-in method.");
                        }
                        if (accountOpt.isPresent() && accountOpt.get().getPasswordResetGeneration() != null) {
                            // The provider may still list a mailbox that has since been handed over to someone else
                            throw new ApiException(Response.Status.CONFLICT, "Sign in with your email and password. Signing in through "
                                    + providerName + " was removed from this account or its password has been reset.");
                        }
                        if (accountOpt.isPresent()) {
                            log.debug("Associating OAuth login with verified email {} with an existing account {}",
                                    email, accountOpt.get().getAccountId());
                            accountOpt = Optional.of(accountStore.updateOauthGuid(accountOpt.get().getAccountId(), Optional.of(oauthResult.get().getGuid())));
                        }
                    } else {
                        if (!accountStore.isEmailAvailable(email)) {
                            throw new ApiException(Response.Status.CONFLICT,
                                    "You need to login using your email and password, because " + providerName + " has not verified your email.");
                        }
                    }
                    if (accountOpt.isEmpty()) {
                        accountOpt = Optional.of(createAccount(
                                email,
                                oauthResult.get().getNameOpt()
                                        .or(() -> Optional.ofNullable(Strings.emptyToNull(StringUtils.capitalize(email.replaceFirst("^[^a-zA-Z]*?([a-zA-Z]+).*?$", "$1")))))
                                        .orElse("No name"),
                                Optional.empty(),
                                Optional.of(oauthResult.get().getGuid()),
                                Optional.ofNullable(Strings.emptyToNull(accountBindAdmin.getOauthToken().getInvitationId())),
                                Optional.ofNullable(Strings.emptyToNull(accountBindAdmin.getOauthToken().getCouponId())),
                                Optional.ofNullable(Strings.emptyToNull(accountBindAdmin.getOauthToken().getBasePlanId())),
                                Optional.empty()));
                        created = true;
                    }
                }
                if (accountOpt.isPresent()) {
                    // The lookup by provider may be slightly outdated, a session for an outdated account is not valid
                    Account accountFound = accountOpt.get();
                    accountOpt = accountStore.getAccount(accountFound.getAccountId(), false).or(() -> Optional.of(accountFound));
                    AccountStore.AccountSession accountSession = accountStore.createSession(
                            accountOpt.get(),
                            Instant.now().plus(config.sessionExpiry()).getEpochSecond());
                    // The link may have been removed since it was looked up, after which existing sessions were revoked
                    String oauthGuid = oauthResult.get().getGuid();
                    if (accountStore.getAccount(accountOpt.get().getAccountId(), false)
                            .filter(account -> oauthGuid.equals(account.getOauthGuid()))
                            .isEmpty()) {
                        accountStore.revokeSession(accountSession.getSessionId());
                        throw new ApiException(Response.Status.CONFLICT, "Sign in with your email and password. Signing in through "
                                + providerName + " was removed from this account or its password has been reset.");
                    }
                    authCookie.setAuthCookie(request, response, ACCOUNT_AUTH_COOKIE_NAME, accountSession.getSessionId(), accountSession.getTtlInEpochSec());
                    if (superAdminPredicate.isEmailSuperAdmin(accountOpt.get().getEmail()) && !Boolean.FALSE.equals(accountOpt.get().getEmailVerified())) {
                        authCookie.setAuthCookie(request, response, SUPER_ADMIN_AUTH_COOKIE_NAME, accountSession.getSessionId(), accountSession.getTtlInEpochSec());
                    }
                }
            }
        }

        return new AccountBindAdminResponse(
                accountOpt.or(() -> superAccountOpt)
                        .map(account -> toAccountAdmin(account))
                        .orElse(null),
                superAccountOpt.isPresent(),
                created);
    }

    @PermitAll
    @Limit(requiredPermits = 10, challengeAfter = 5)
    @Override
    public AccountAdmin accountLoginAdmin(AccountLogin credentials) {
        sanitizer.email(credentials.getEmail());

        Optional<Account> accountOpt = accountStore.getAccountByEmail(credentials.getEmail());
        if (!accountOpt.isPresent()) {
            log.info("Account login with non-existent email {}", credentials.getEmail());
            throw new ApiException(Response.Status.UNAUTHORIZED, "Email or password incorrect");
        }
        Account account = accountOpt.get();

        if (Strings.isNullOrEmpty(account.getPassword())) {
            log.info("Account login with password for OAuth account with email {}", credentials.getEmail());
            throw new ApiException(Response.Status.UNAUTHORIZED, "This email signs in with Google or GitHub, not with a password.");
        }

        if (!passwordUtil.verify(PasswordUtil.Type.ACCOUNT, credentials.getPassword(), account.getEmail(), account.getPassword())) {
            log.info("Account login incorrect password for email {}", credentials.getEmail());
            throw new ApiException(Response.Status.UNAUTHORIZED, "Email or password incorrect");
        }
        if (passwordUtil.needsRehash(account.getPassword())) {
            // Upgrade legacy hashes now that we have the plaintext
            account = accountStore.rehashPassword(account.getAccountId(), account.getPassword(),
                            passwordUtil.saltHashPassword(PasswordUtil.Type.ACCOUNT, credentials.getPassword(), account.getEmail()))
                    .orElse(account);
        }
        log.debug("Successful account login for email {}", credentials.getEmail());

        AccountStore.AccountSession accountSession = accountStore.createSession(
                account,
                Instant.now().plus(config.sessionExpiry()).getEpochSecond());
        if (!isPasswordCurrent(account, credentials.getPassword())) {
            accountStore.revokeSession(accountSession.getSessionId());
            throw new ApiException(Response.Status.UNAUTHORIZED, "Email or password incorrect");
        }
        authCookie.setAuthCookie(request, response, ACCOUNT_AUTH_COOKIE_NAME, accountSession.getSessionId(), accountSession.getTtlInEpochSec());
        if (superAdminPredicate.isEmailSuperAdmin(account.getEmail()) && !Boolean.FALSE.equals(account.getEmailVerified())) {
            authCookie.setAuthCookie(request, response, SUPER_ADMIN_AUTH_COOKIE_NAME, accountSession.getSessionId(), accountSession.getTtlInEpochSec());
        }

        return toAccountAdmin(account);
    }

    /**
     * The password may have been changed since it was verified, in which case the session created for it is not valid.
     */
    private boolean isPasswordCurrent(Account accountVerified, String password) {
        return accountStore.getAccount(accountVerified.getAccountId(), false)
                .filter(account -> Objects.equals(account.getSessionGeneration(), accountVerified.getSessionGeneration()))
                .map(Account::getPassword)
                .filter(passwordHash -> passwordHash.equals(accountVerified.getPassword())
                        || passwordUtil.verify(PasswordUtil.Type.ACCOUNT, password, accountVerified.getEmail(), passwordHash))
                .isPresent();
    }

    @PermitAll
    @Limit(requiredPermits = 10, challengeAfter = 3)
    @Override
    public void accountForgotPassword(AccountForgotPassword accountForgotPassword) {
        sanitizer.email(accountForgotPassword.getEmail());

        Optional<Account> accountOpt = accountStore.getAccountByEmail(accountForgotPassword.getEmail());
        if (!accountOpt.isPresent()) {
            // Don't reveal whether the email exists
            log.info("Forgot password request for non-existent email {}", accountForgotPassword.getEmail());
            return;
        }
        Account account = accountOpt.get();

        if (Strings.isNullOrEmpty(account.getPassword())) {
            // Account uses OAuth, no password to reset
            log.info("Forgot password request for OAuth account {}", accountForgotPassword.getEmail());
            if (tokenVerifyStore.tryAcquireRecoveryEmail(account.getEmail())) {
                notificationService.onAdminForgotPasswordOauth(account);
            }
            return;
        }

        if (!tokenVerifyStore.tryAcquireRecoveryEmail(account.getEmail())) {
            return;
        }

        TokenVerifyStore.Token token = tokenVerifyStore.createToken(passwordResetScope(account));
        // Create compound token: accountId:token for password reset
        String compoundToken = account.getAccountId() + ":" + token.getToken();
        notificationService.onAdminForgotPassword(account, compoundToken);
        log.debug("Sent password reset email to {}", account.getEmail());
    }

    @PermitAll
    @Limit(requiredPermits = 10, challengeAfter = 5)
    @Override
    public AccountAdmin accountPasswordReset(AccountPasswordReset accountPasswordReset) {
        // Validate password
        if (Strings.isNullOrEmpty(accountPasswordReset.getPassword())) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Password cannot be empty");
        }
        assertPasswordLength(accountPasswordReset.getPassword());

        // Validate token format
        if (Strings.isNullOrEmpty(accountPasswordReset.getToken())) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Invalid or expired reset link");
        }

        // Token format is: accountId:actualToken
        String[] tokenParts = accountPasswordReset.getToken().split(":", 2);
        if (tokenParts.length != 2) {
            log.info("Password reset with invalid token format");
            throw new ApiException(Response.Status.BAD_REQUEST, "Invalid or expired reset link");
        }

        String accountId = tokenParts[0];
        String tokenStr = tokenParts[1];

        // Validate accountId format (basic sanity check)
        if (Strings.isNullOrEmpty(accountId) || Strings.isNullOrEmpty(tokenStr)) {
            log.info("Password reset with empty accountId or token");
            throw new ApiException(Response.Status.BAD_REQUEST, "Invalid or expired reset link");
        }

        Account account = accountStore.getAccount(accountId, false)
                .filter(current -> !Strings.isNullOrEmpty(current.getPassword()))
                .filter(current -> tokenVerifyStore.useToken(tokenStr, passwordResetScope(current)))
                .orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST, "Invalid or expired reset link"));

        String passwordHashed = passwordUtil.saltHashPassword(PasswordUtil.Type.ACCOUNT, accountPasswordReset.getPassword(), account.getEmail());
        account = accountStore.resetPassword(account, passwordHashed)
                .orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST, "Invalid or expired reset link"));
        log.info("Password reset successful for account {}", account.getEmail());

        // Create a session for the user
        AccountStore.AccountSession accountSession = accountStore.createSession(
                account,
                Instant.now().plus(config.sessionExpiry()).getEpochSecond());
        if (!isPasswordCurrent(account, accountPasswordReset.getPassword())) {
            accountStore.revokeSession(accountSession.getSessionId());
            throw new ApiException(Response.Status.BAD_REQUEST, "Invalid or expired reset link");
        }
        authCookie.setAuthCookie(request, response, ACCOUNT_AUTH_COOKIE_NAME, accountSession.getSessionId(), accountSession.getTtlInEpochSec());
        if (superAdminPredicate.isEmailSuperAdmin(account.getEmail()) && !Boolean.FALSE.equals(account.getEmailVerified())) {
            authCookie.setAuthCookie(request, response, SUPER_ADMIN_AUTH_COOKIE_NAME, accountSession.getSessionId(), accountSession.getTtlInEpochSec());
        }

        return toAccountAdmin(account);
    }

    private static String[] passwordResetScope(Account account) {
        String generation = account.getPasswordResetGeneration();
        return generation == null
                ? new String[]{"adminPasswordReset", account.getAccountId()}
                : new String[]{"adminPasswordReset", account.getAccountId(), generation};
    }

    @PermitAll
    @Limit(requiredPermits = 1)
    @Override
    public void accountLogoutAdmin() {
        Optional<String> accountSessionIdOpt = getExtendedPrincipal().flatMap(ExtendedPrincipal::getAccountSessionOpt).map(AccountSession::getSessionId);
        Optional<String> superAdminSessionIdOpt = getExtendedPrincipal().flatMap(ExtendedPrincipal::getSuperAccountSessionOpt).map(AccountSession::getSessionId);

        log.debug("Logout session for account {} superAdminAccount {}",
                accountSessionIdOpt, superAdminSessionIdOpt);

        String userCookieWirePrefix = authCookie.wireName(UserResource.USER_AUTH_COOKIE_NAME_PREFIX);
        Optional.ofNullable(request.getCookies()).stream().flatMap(Arrays::stream)
                .filter(c -> (c.getName().startsWith(userCookieWirePrefix)
                        || c.getName().startsWith(UserResource.USER_AUTH_COOKIE_NAME_PREFIX))
                        && !Strings.isNullOrEmpty(c.getValue()))
                .forEach(c -> {
                    userStore.revokeSession(c.getValue());
                    authCookie.unsetAuthCookie(request, response,
                            c.getName().substring(c.getName().indexOf(UserResource.USER_AUTH_COOKIE_NAME_PREFIX)));
                });

        accountSessionIdOpt.ifPresent(accountStore::revokeSession);
        accountSessionIdOpt.ifPresent(accountSessionId ->
                authCookie.unsetAuthCookie(request, response, ACCOUNT_AUTH_COOKIE_NAME));

        if (!accountSessionIdOpt.equals(superAdminSessionIdOpt)) {
            superAdminSessionIdOpt.ifPresent(accountStore::revokeSession);
            superAdminSessionIdOpt.ifPresent(superAdminSessionId ->
                    authCookie.unsetAuthCookie(request, response, SUPER_ADMIN_AUTH_COOKIE_NAME));
        }
    }

    @PermitAll
    @Limit(requiredPermits = 100)
    // CAPTCHA after repeated attempts is handled by RegistrationCaptcha together with registrations through OAuth
    @Override
    public AccountAdmin accountSignupAdmin(AccountSignupAdmin signup) {
        antiSpam.onAccountSignup(request, signup);
        assertPasswordLength(signup.getPassword());
        Account account = createAccount(
                signup.getEmail(),
                signup.getName(),
                Optional.of(signup.getPassword()),
                Optional.empty(),
                Optional.ofNullable(Strings.emptyToNull(signup.getInvitationId())),
                Optional.ofNullable(Strings.emptyToNull(signup.getCouponId())),
                Optional.of(signup.getBasePlanId()),
                Optional.ofNullable(signup.getRequestedPrice())
        );

        return toAccountAdmin(account);
    }

    private Account createAccount(
            String email,
            String name,
            Optional<String> passwordOpt,
            Optional<String> guidOpt,
            Optional<String> invitationIdOpt,
            Optional<String> couponIdOpt,
            Optional<String> preferredPlanIdOpt,
            Optional<Long> preferredPriceOpt) {
        registrationCaptcha.require(request, getExtendedPrincipal());
        if (!config.signupEnabled()) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Signups are disabled");
        }

        // Platform-hosting is single-tenant: only the configured super-admin may self-register a
        // dashboard account (the owner). Everyone else participates as portal users, not admins.
        // Owner-initiated teammate invitations are still allowed through. Self-host/local/prod
        // keep normal open multi-account signup.
        if (env.isPlatform()
                && invitationIdOpt.isEmpty()
                && !superAdminPredicate.isEmailSuperAdmin(email)) {
            throw new ApiException(Response.Status.BAD_REQUEST, "This instance only allows its administrator to sign up");
        }

        checkState(guidOpt.isPresent() || passwordOpt.isPresent());
        // More robust check than sanitizer.email(email);
        emailValidator.assertValid(email);
        name = sanitizer.accountName(name);

        String accountId = accountStore.genAccountId(name);

        // Validate the intended identity now, but grant no project access until mailbox proof.
        invitationIdOpt.ifPresent(invitationId -> {
            ProjectStore.InvitationModel invitation = projectStore.getInvitation(invitationId)
                    .filter(value -> !value.isAccepted())
                    .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Invitation expired"));
            if (!com.smotana.clearflask.util.AdminEmailIdentity.canonical(invitation.getInvitedEmail())
                    .equals(com.smotana.clearflask.util.AdminEmailIdentity.canonical(email))) {
                throw new ApiException(Response.Status.FORBIDDEN, "Sign up with the invited email address.");
            }
        });
        // Accept coupon, after everything that may refuse the signup
        Optional<CouponModel> couponOpt = Optional.empty();
        Optional<CouponModel> redeemedCouponOpt = Optional.empty();
        if (couponIdOpt.isPresent()) {
            if (!accountStore.isEmailAvailable(email)) {
                throw new ApiException(Response.Status.CONFLICT, "Email already in use, please sign in or reset your password.");
            }
            couponOpt = couponStore.check(couponIdOpt.get());
            redeemedCouponOpt = couponOpt.flatMap(coupon -> couponStore.redeem(coupon.getCouponId(), accountId));
            if (redeemedCouponOpt.isEmpty()) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Coupon is expired, please contact support");
            }
        }

        ImmutableSet<String> externalProjectIds = ImmutableSet.of();
        boolean isTeammate = invitationIdOpt.isPresent();

        // Find preferred plan, otherwise find a first plan we find
        String planId;
        if (redeemedCouponOpt.isPresent()) {
            planId = redeemedCouponOpt.get().getBasePlanId();
        } else if (isTeammate) {
            planId = PlanStore.TEAMMATE_PLAN_ID;
        } else {
            planId = preferredPlanIdOpt.flatMap(pId -> (config.enableNonPublicPlans()
                            ? planStore.getAllPlans().getPlans()
                            : planStore.getPublicPlans().getPlans()).stream()
                            .filter(p -> p.getBasePlanId().equals(pId))
                            .filter(p -> p.getComingSoon() != Boolean.TRUE)
                            .findAny())
                    .orElseGet(() -> planStore.getPublicPlans().getPlans().stream()
                            .filter(p -> p.getComingSoon() != Boolean.TRUE)
                            .findFirst()
                            .orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST, "Signups are disabled")))
                    .getBasePlanId();
        }

        SubscriptionStatus initialStatus;
        if (PlanStore.SELFHOST_SERVICE_PLANS.contains(planId)) {
            // Nothing is paid yet and the account id is the license key
            initialStatus = SubscriptionStatus.NOPAYMENTMETHOD;
        } else if (PlanStore.PLANS_WITHOUT_TRIAL.contains(planId)) {
            initialStatus = SubscriptionStatus.ACTIVE;
        } else {
            initialStatus = SubscriptionStatus.ACTIVETRIAL;
        }

        // Create account locally
        Account account = new Account(
                accountId,
                email,
                initialStatus,
                null,
                planId,
                Instant.now(),
                name,
                passwordOpt.map(password -> passwordUtil.saltHashPassword(PasswordUtil.Type.ACCOUNT, password, email)).orElse(null),
                ImmutableSet.of(),
                externalProjectIds,
                guidOpt.orElse(null),
                ImmutableMap.of(),
                ImmutableMap.of(),
                preferredPriceOpt.orElse(null),
                ImmutableSet.of(),
                null,
                null,
                null,
                Instant.now(),
                null).toBuilder().emailVerified(false)
                .emailVerificationRequiredAtSignup(adminEmailVerification.mode() == com.smotana.clearflask.web.security.AdminEmailVerification.Mode.mandatory)
                .pendingInvitationId(invitationIdOpt.orElse(null)).build();
        try {
            account = accountStore.createAccount(account).getAccount();
        } catch (ApiException ex) {
            // Refused. After any other failure the account may exist, so the coupon stays redeemed.
            couponOpt.ifPresent(coupon -> couponStore.release(coupon, accountId));
            throw ex;
        }
        log.info("REGISTRATION_CREATED accountId={} ip={}", account.getAccountId(), IpUtil.getRemoteIp(request, env));

        // Create customer in KillBill asynchronously because:
        // - It takes too long
        // - Had spurious errors that prevented users from signing up
        billing.createAccountWithSubscriptionAsync(account);

        // Create auth session
        AccountStore.AccountSession accountSession = accountStore.createSession(
                account,
                Instant.now().plus(config.sessionExpiry()).getEpochSecond());
        authCookie.setAuthCookie(request, response, ACCOUNT_AUTH_COOKIE_NAME, accountSession.getSessionId(), accountSession.getTtlInEpochSec());
        if (superAdminPredicate.isEmailSuperAdmin(account.getEmail()) && !Boolean.FALSE.equals(account.getEmailVerified())) {
            authCookie.setAuthCookie(request, response, SUPER_ADMIN_AUTH_COOKIE_NAME, accountSession.getSessionId(), accountSession.getTtlInEpochSec());
        }

        Account result = adminEmailVerification.afterSignup(account);
        notificationService.onAccountSignup(account);
        return result;
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 10, challengeAfter = 5)
    @Override
    public AccountAdmin accountUpdateAdmin(AccountUpdateAdmin accountUpdateAdmin) {
        Account account = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .flatMap(accountId -> accountStore.getAccount(accountId, false))
                .orElseThrow();
        Account accountAuthenticated = account;
        if (!Strings.isNullOrEmpty(accountUpdateAdmin.getName())) {
            String accountName = sanitizer.accountName(accountUpdateAdmin.getName());
            account = accountStore.updateName(account.getAccountId(), accountName).getAccount();
        }
        if (accountUpdateAdmin.getAttrs() != null && !accountUpdateAdmin.getAttrs().isEmpty()) {
            log.info("{} using deprecated call to update attrs via accountUpdateAdmin", accountUpdateAdmin.getName());
            account = updateAttrs(account, accountUpdateAdmin.getAttrs());
        }
        if (!Strings.isNullOrEmpty(accountUpdateAdmin.getApiKey())) {
            if (accountUpdateAdmin.getApiKey().length() > API_KEY_MAX_LENGTH) {
                throw new ApiException(Response.Status.BAD_REQUEST, "API key is too long");
            }
            // Check if it already exists
            Optional<Account> accountOtherOpt = accountStore.getAccountByApiKey(accountUpdateAdmin.getApiKey());
            if (accountOtherOpt.isPresent()) {
                if (!accountOtherOpt.get().getAccountId().equals(account.getAccountId())) {
                    log.error("Account {} tried to set same API key as account {}, notify the account of compromised key",
                            account.getEmail(), accountOtherOpt.get().getEmail());
                    // Throw invalid format rather than telling them that they guessed someone else's API key
                    throw new ApiException(Response.Status.BAD_REQUEST, "API key has invalid format, create another");
                }
            }
            try {
                planVerifyStore.verifyActionMeetsPlanRestrictions(account.getPlanid(), account.getAccountId(), PlanVerifyStore.Action.API_KEY);
            } catch (RequiresUpgradeException ex) {
                if (!billing.tryAutoUpgradePlan(account, ex.getRequiredPlanId())) {
                    throw ex;
                }
            }
            account = accountStore.updateApiKey(account.getAccountId(), accountUpdateAdmin.getApiKey());
        } else if (accountUpdateAdmin.getApiKey() != null && !Strings.isNullOrEmpty(account.getApiKey())) {
            account = accountStore.removeApiKey(account.getAccountId());
        }
        if (!Strings.isNullOrEmpty(accountUpdateAdmin.getPassword())) {
            assertPasswordLength(accountUpdateAdmin.getPassword());
            String passwordHashed = passwordUtil.saltHashPassword(PasswordUtil.Type.ACCOUNT, accountUpdateAdmin.getPassword(), account.getEmail());
            account = accountStore.updatePassword(accountAuthenticated, passwordHashed, getSessionId(account.getAccountId()))
                    .orElseThrow(() -> new ApiException(Response.Status.CONFLICT, "Your password was changed at the same time, please try again"));
        }
        if (accountUpdateAdmin.getUnlinkOauth() == Boolean.TRUE && !Strings.isNullOrEmpty(account.getOauthGuid())) {
            if (Strings.isNullOrEmpty(account.getPassword())) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Set a password first, otherwise you could no longer sign in");
            }
            account = accountStore.updateOauthGuid(account.getAccountId(), Optional.empty());
            String accountId = account.getAccountId();
            getSessionId(accountId).ifPresentOrElse(
                    sessionId -> accountStore.revokeSessions(accountId, sessionId),
                    () -> accountStore.revokeSessions(accountId));
        }
        if (!Strings.isNullOrEmpty(accountUpdateAdmin.getEmail())) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Email cannot be changed, please contact support");
            // TODO Fix bug in email update requires password to be rehashed
            //            sanitizer.email(accountUpdateAdmin.getEmail());
            //            account = accountStore.updateEmail(account.getAccountId(), accountUpdateAdmin.getEmail(), accountSession.getSessionId()).getAccount();
        }
        boolean alsoResume = false;
        if (accountUpdateAdmin.getPaymentToken() != null) {
            Optional<Gateway> gatewayOpt = Arrays.stream(Gateway.values())
                    .filter(g -> g.getPluginName().equals(accountUpdateAdmin.getPaymentToken().getType()))
                    .findAny();

            if (!gatewayOpt.isPresent()
                    || (env.isProduction() && !gatewayOpt.get().isAllowedInProduction())) {
                log.warn("Account update payment token fails with invalid gateway type {}", accountUpdateAdmin.getPaymentToken().getType());
                throw new ApiException(Response.Status.BAD_REQUEST, "Invalid payment gateway");
            }
            billing.updatePaymentToken(account.getAccountId(), gatewayOpt.get(), accountUpdateAdmin.getPaymentToken().getToken());

            if (account.getStatus() == SubscriptionStatus.ACTIVENORENEWAL) {
                alsoResume = true;
            }
        }
        if (accountUpdateAdmin.getCancelEndOfTerm() == Boolean.TRUE) {
            Subscription subscription = billing.cancelSubscription(account.getAccountId());
            billing.updateAndGetEntitlementStatus(
                    account.getStatus(),
                    billing.getAccount(account.getAccountId()),
                    subscription,
                    "user requested cancel");
        }
        if (accountUpdateAdmin.getResume() == Boolean.TRUE || alsoResume) {
            Subscription subscription = billing.resumeSubscription(account.getAccountId());
            billing.updateAndGetEntitlementStatus(
                    account.getStatus(),
                    billing.getAccount(account.getAccountId()),
                    subscription,
                    alsoResume ? "user requested update payment and resume" : "user requested resume");
        }
        if (accountUpdateAdmin.getAddExtraTeammates() != null) {
            if (accountUpdateAdmin.getAddExtraTeammates() > 10) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Cannot add more than 10 teammates at one time");
            }
            if (accountUpdateAdmin.getAddExtraTeammates() <= 0) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Invalid number of teammates to add");
            }
            long extraTeammates = Optional.ofNullable(account.getAddons())
                    .flatMap(addons -> Optional.ofNullable(addons.get(PlanConstants.ADDON_EXTRA_TEAMMATE)))
                    .map(Longs::tryParse)
                    .orElse(0L);
            long adminAdditionalPrice = planStore.getPlan(account.getPlanid(), Optional.of(account.getAccountId()))
                    .flatMap(p -> Optional.ofNullable(p.getPricing()))
                    .flatMap(p -> Optional.ofNullable(p.getAdmins()))
                    .map(PlanPricingAdmins::getAdditionalPrice)
                    .orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST, "Cannot add teammates to this plan"));
            // Without a subscription, the charge would never be invoiced
            if (adminAdditionalPrice > 0 && !env.isSelfHostLike() && !billing.hasActiveStripeSubscription(account)) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Please contact support to add teammates to your plan");
            }
            billing.creditAdjustment(account.getAccountId(), -adminAdditionalPrice * accountUpdateAdmin.getAddExtraTeammates(), "Additional " + accountUpdateAdmin.getAddExtraTeammates() + " teammates");
            accountStore.updateAddons(account.getAccountId(), ImmutableMap.of(
                            PlanConstants.ADDON_EXTRA_TEAMMATE,
                            Long.toString(extraTeammates + accountUpdateAdmin.getAddExtraTeammates())),
                    false);
        }
        if (!Strings.isNullOrEmpty(accountUpdateAdmin.getBasePlanId())) {
            String newPlanid = accountUpdateAdmin.getBasePlanId();
            if (!canChangeToPlan(account, newPlanid)) {
                log.warn("Account {} not allowed to change plans to {}",
                        account.getAccountId(), newPlanid);
                throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Cannot change to this plan");
            }

            account = changePlan(account, newPlanid, ImmutableMap.of(), Optional.empty());
        }
        if (accountUpdateAdmin.getApplyLicenseKey() != null) {
            if (!env.isSelfHostLike()) {
                throw new ApiException(Response.Status.BAD_REQUEST, "License key can only be applied in self-hosted environment");
            }
            if (!canManageLicense()) {
                throw new ApiException(Response.Status.FORBIDDEN, "Only the instance super admin can manage the license");
            }
            if (accountUpdateAdmin.getApplyLicenseKey().isEmpty()) {
                remoteLicenseStore.clearLicense();
            } else {
                remoteLicenseStore.setLicense(accountUpdateAdmin.getApplyLicenseKey());
                Optional<Boolean> licenseValid = remoteLicenseStore.validateLicenseRemotely(false);
                if (licenseValid.orElse(false)) {
                    Optional<Account> accountChangedOpt = billing.tryAutoUpgradeAfterSelfhostLicenseAdded(account);
                    if (accountChangedOpt.isPresent()) {
                        account = accountChangedOpt.get();
                    }
                }
            }
        }
        if (accountUpdateAdmin.getDigestOptOutForProjectIds() != null) {
            log.info("Digest opt out for account {} {} opted out projectIds {}",
                    account.getAccountId(), account.getEmail(), accountUpdateAdmin.getDigestOptOutForProjectIds());
            Set<String> projectIds = Sets.union(account.getProjectIds(), account.getExternalProjectIds());
            account = accountStore.setWeeklyDigestOptOut(account.getAccountId(), accountUpdateAdmin.getDigestOptOutForProjectIds().stream()
                    .filter(projectIds::contains)
                    .collect(ImmutableSet.toImmutableSet()));
        }
        return toAccountAdmin(account);
    }

    /** Session of this request, unless it belongs to another account than the one the request is authenticated for. */
    private Optional<String> getSessionId(String accountId) {
        return getExtendedPrincipal().flatMap(principal -> principal.getAccountSessionOpt()
                .filter(session -> accountId.equals(session.getAccountId()))
                .or(() -> principal.getSuperAccountSessionOpt()
                        .filter(session -> accountId.equals(session.getAccountId())))
                .map(AccountSession::getSessionId));
    }

    private void assertPasswordLength(String password) {
        if (password.length() > PASSWORD_MAX_LENGTH) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Password is too long");
        }
    }

    private Account updateAttrs(Account account, Map<String, String> attrs) {
        String accountId = account.getAccountId();
        for (int attempt = 0; attempt < ATTRS_UPDATE_ATTEMPTS; attempt++) {
            Optional<Account> accountUpdatedOpt = accountStore.updateAttrs(account, mergeAttrsWithinLimits(account, attrs));
            if (accountUpdatedOpt.isPresent()) {
                return accountUpdatedOpt.get();
            }
            account = accountStore.getAccount(accountId, false)
                    .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Account does not exist"));
        }
        throw new ApiException(Response.Status.CONFLICT, "Your account was changed at the same time, please try again");
    }

    /**
     * Attributes share a database record of limited size with everything else about the account. If that is full, the
     * account can no longer be updated.
     */
    private Map<String, String> mergeAttrsWithinLimits(Account account, Map<String, String> attrs) {
        Map<String, String> attrsBefore = account.getAttrs() == null ? ImmutableMap.of() : account.getAttrs();
        Map<String, String> attrsAfter = Maps.newHashMap(attrsBefore);
        attrs.forEach((key, value) -> {
            if (Strings.isNullOrEmpty(value)) {
                attrsAfter.remove(key);
                return;
            }
            if (key.length() > ATTRS_KEY_MAX_LENGTH || value.length() > ATTRS_VALUE_MAX_LENGTH) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Attribute is too long");
            }
            attrsAfter.put(key, value);
        });
        // Accounts already above the limit may still remove or shorten attributes
        if ((attrsAfter.size() > ATTRS_MAX_COUNT && attrsAfter.size() > attrsBefore.size())
                || (attrsLength(attrsAfter) > ATTRS_MAX_LENGTH && attrsLength(attrsAfter) > attrsLength(attrsBefore))) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Too many attributes");
        }
        return attrsAfter;
    }

    /** In bytes, as counted by the database. */
    private static long attrsLength(Map<String, String> attrs) {
        return attrs.entrySet().stream()
                .mapToLong(attr -> attr.getKey().getBytes(StandardCharsets.UTF_8).length + attr.getValue().getBytes(StandardCharsets.UTF_8).length)
                .sum();
    }

    /** The license belongs to the whole instance, not to whichever account happens to be signed up on it. */
    private boolean canManageLicense() {
        return getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedSuperAccountIdOpt)
                .isPresent();
    }

    @PermitAll
    @Limit(requiredPermits = 10, challengeAfter = 10)
    @Override
    public ViewCouponResponse accountViewCouponAdmin(String couponId) {
        Optional<String> accountIdOpt = getExtendedPrincipal().flatMap(ExtendedPrincipal::getAccountSessionOpt).map(AccountSession::getAccountId);
        Optional<CouponModel> couponOpt = couponStore.check(couponId);

        boolean isRedeemedByYou = false;
        if (couponOpt.isPresent() && !Strings.isNullOrEmpty(couponOpt.get().getRedeemedAccountId())) {
            isRedeemedByYou = accountIdOpt.isPresent() && accountIdOpt.get().equals(couponOpt.get().getRedeemedAccountId());
        }

        Optional<Plan> planOpt = couponOpt
                .filter(coupon -> Strings.isNullOrEmpty(coupon.getRedeemedAccountId()))
                .flatMap(coupon -> planStore.getCouponPlan(coupon, accountIdOpt))
                .map(PlanWithAddons::getPlan);

        return new ViewCouponResponse(
                planOpt.orElse(null),
                isRedeemedByYou);
    }

    @PermitAll
    // No CAPTCHA, server-side rendering cannot solve one and loads this for all visitors from the same IP
    @Limit(requiredPermits = 10)
    @Override
    public InvitationResult accountViewInvitationAdmin(String invitationId) {
        Optional<String> accountIdOpt = getExtendedPrincipal().flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt);
        Optional<Account> accountOpt = accountIdOpt.flatMap(accountId -> accountStore.getAccount(accountId, true));
        Optional<InvitationModel> invitationOpt = projectStore.getInvitation(invitationId)
                // If accepted by someone else, pretend it's expired
                .filter(invitation -> Strings.isNullOrEmpty(invitation.getIsAcceptedByAccountId())
                        || (accountIdOpt.isPresent() && invitation.getIsAcceptedByAccountId().equals(accountIdOpt.get())));
        if (invitationOpt.isEmpty()) {
            // Otherwise signing in keeps leading back to this invitation
            accountOpt.filter(account -> invitationId.equals(account.getPendingInvitationId()))
                    .ifPresent(account -> accountStore.clearPendingInvitation(account.getAccountId()));
            throw new ApiException(Response.Status.NOT_FOUND, "Invitation expired");
        }
        InvitationModel invitation = invitationOpt.get();
        boolean isAcceptedByYou = invitation.getIsAcceptedByAccountId() != null;
        boolean isForOtherAccount = !isAcceptedByYou && accountOpt
                .filter(account -> !AdminEmailIdentity.canonical(invitation.getInvitedEmail())
                        .equals(AdminEmailIdentity.canonical(account.getEmail())))
                .isPresent();

        return new InvitationResult(
                invitation.getInviteeName(),
                invitation.getProjectNameNonNull(),
                InvitationResult.RoleEnum.ADMIN,
                isAcceptedByYou,
                isForOtherAccount ? true : null);
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 10, challengeAfter = 15)
    @Override
    public AvailableRepos gitHubGetReposAdmin(String code) {
        String accountId = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .get();

        return gitHubStore.getReposForUser(accountId, code);
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 10, challengeAfter = 15)
    @Override
    public AvailableJiraProjects jiraGetProjectsAdmin(String code, String projectId) {
        String accountId = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .get();

        AvailableJiraProjects projects = jiraStore.getProjectsForUser(accountId, code);
        // May be authorizing again as projects that are already linked stopped synchronizing
        accountStore.getAccount(accountId, true).ifPresent(account -> jiraStore.renewWebhooksAsync(
                accountId,
                Sets.union(account.getProjectIds(), account.getExternalProjectIds()).immutableCopy(),
                Optional.ofNullable(Strings.emptyToNull(projectId))));
        return projects;
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 10, challengeAfter = 15)
    @Override
    public JiraIssueTypesResponse jiraGetIssueTypesAdmin(String cloudId, String projectKey) {
        String accountId = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .get();

        return jiraStore.getIssueTypesForProject(accountId, cloudId, projectKey);
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 10, challengeAfter = 15)
    @Override
    public JiraStatusesResponse jiraGetStatusesAdmin(String cloudId, String projectKey) {
        String accountId = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .get();

        return jiraStore.getStatusesForProject(accountId, cloudId, projectKey);
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 10, challengeAfter = 15)
    @Override
    public GitLabAvailableProjects gitLabGetProjectsAdmin(GitLabGetProjectsBody body) {
        String accountId = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .get();

        return gitLabStore.getProjectsForUser(accountId, body.getCode(), body.getGitlabInstanceUrl());
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 10, challengeAfter = 15)
    @Override
    public com.smotana.clearflask.api.model.SlackWorkspaceInfo slackGetWorkspaceInfoAdmin(String projectId, String code) {
        String accountId = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .get();

        // Verify the caller administers the project the workspace will be associated with;
        // the access token is persisted server-side keyed by projectId, so a missing
        // check here would let one tenant overwrite another tenant's Slack credentials.
        if (projectStore.getProject(projectId, false).filter(project -> project.isAdmin(accountId)).isEmpty()) {
            throw new ApiException(Response.Status.FORBIDDEN, "Project does not belong to this account");
        }

        SlackStore.SlackWorkspaceInfo workspaceInfo = slackStore.getWorkspaceInfoForUser(accountId, projectId, code);

        // Convert from store model to API model
        return com.smotana.clearflask.api.model.SlackWorkspaceInfo.builder()
                .teamId(workspaceInfo.getTeamId())
                .teamName(workspaceInfo.getTeamName())
                .botUserId(workspaceInfo.getBotUserId())
                .channels(workspaceInfo.getChannels().stream()
                        .map(ch -> com.smotana.clearflask.api.model.SlackChannel.builder()
                                .channelId(ch.getChannelId())
                                .channelName(ch.getChannelName())
                                .isPrivate(ch.isPrivate())
                                .isMember(ch.isMember())
                                .build())
                        .collect(java.util.stream.Collectors.toList()))
                .selectedChannelId(workspaceInfo.getSelectedChannelId())
                .selectedChannelName(workspaceInfo.getSelectedChannelName())
                .build();
    }

    @RolesAllowed({Role.SUPER_ADMIN})
    @Limit(requiredPermits = 1)
    @Override
    public RegistrationAbuseSettings registrationAbuseGetSuperAdmin() {
        return registrationAbusePolicy.get();
    }

    @RolesAllowed({Role.SUPER_ADMIN})
    @Limit(requiredPermits = 1)
    @Override
    public RegistrationAbuseSettings registrationAbuseUpdateSuperAdmin(RegistrationAbuseSettings settings) {
        RegistrationAbuseSettings result = registrationAbusePolicy.update(settings);
        log.info("Registration abuse settings changed by superadmin {}: registrationsEnabled={} registrationCaptchaEnabled={}",
                getExtendedPrincipal().flatMap(ExtendedPrincipal::getAuthenticatedSuperAccountIdOpt).orElse("unknown"),
                result.getRegistrationsEnabled(), result.getRegistrationCaptchaEnabled());
        return result;
    }

    @RolesAllowed({Role.SUPER_ADMIN})
    @Override
    public AccountAdmin accountUpdateSuperAdmin(AccountUpdateSuperAdmin accountUpdateAdmin) {
        Account account = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .flatMap(accountId -> accountStore.getAccount(accountId, false))
                .get();

        if (accountUpdateAdmin.getChangeToFlatPlanWithYearlyPrice() != null) {
            Subscription subscription = billing.changePlanToFlatYearly(account.getAccountId(), accountUpdateAdmin.getChangeToFlatPlanWithYearlyPrice());

            // Sync entitlement status
            SubscriptionStatus status = billing.updateAndGetEntitlementStatus(
                    account.getStatus(),
                    billing.getAccount(account.getAccountId()),
                    subscription,
                    "Change to flat plan");
        }

        if (accountUpdateAdmin.getChangeToSponsorPlanWithMonthlyPrice() != null) {
            Subscription subscription = billing.changePlan(account.getAccountId(), "sponsor-monthly", Optional.of(accountUpdateAdmin.getChangeToSponsorPlanWithMonthlyPrice()));

            // Sync entitlement status
            SubscriptionStatus status = billing.updateAndGetEntitlementStatus(
                    account.getStatus(),
                    billing.getAccount(account.getAccountId()),
                    subscription,
                    "Change to sponsor plan");
        }

        if (accountUpdateAdmin.getAddons() != null && !accountUpdateAdmin.getAddons().isEmpty()) {
            accountStore.updateAddons(account.getAccountId(), accountUpdateAdmin.getAddons(), account.getAddons() == null || account.getAddons().isEmpty());
        }

        return toAccountAdmin(accountStore.getAccount(account.getAccountId(), false).get());
    }

    @RolesAllowed({Role.SUPER_ADMIN})
    @Override
    public StreamingOutput couponGenerateSuperAdmin(CouponGenerateSuperAdmin couponGenerateSuperAdmin) {
        Plan plan = planStore.getPlan(couponGenerateSuperAdmin.getBasePlanId(), Optional.empty())
                .orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST, "No plan exists with that ID"));
        if (!isCouponPlan(plan.getBasePlanId())) {
            throw new ApiException(Response.Status.BAD_REQUEST, "A coupon cannot grant this plan");
        }

        String fileName = "coupons-" + plan.getBasePlanId() + "-" + couponGenerateSuperAdmin.getAmount() + "-" + DateTime.now().toString("yyyy-MM-dd-HH-mm-ss") + ".txt";
        response.setHeader("content-disposition", "attachment; filename=" + fileName);

        return (os) -> {
            try (PrintWriter pw = new PrintWriter(os)) {
                couponStore.generate(
                        plan.getBasePlanId(),
                        couponGenerateSuperAdmin.getAmount(),
                        Optional.ofNullable(couponGenerateSuperAdmin.getExpiry()),
                        batch -> {
                            batch.forEach(pw::println);
                            pw.flush();
                        });
            }
        };
    }

    @RolesAllowed({Role.SUPER_ADMIN})
    @Override
    public void projectOwnerSwapSuperAdmin(ProjectOwnerSwapSuperAdmin projectOwnerSwapSuperAdmin) {
        Project project = projectStore.getProject(projectOwnerSwapSuperAdmin.getProjectId(), false).orElseThrow(NotFoundException::new);
        Account ownerNew = accountStore.getAccount(projectOwnerSwapSuperAdmin.getNewOwnerAccountId(), false).orElseThrow(NotFoundException::new);
        String ownerOldAccountId = project.getAccountId();

        // First remove new owner as an admin
        if (ownerNew.getExternalProjectIds().contains(project.getProjectId())) {
            ownerNew = accountStore.removeExternalProject(ownerNew.getAccountId(), project.getProjectId());
        }
        if (project.getModel().getAdminsAccountIds().contains(ownerNew.getAccountId())) {
            project = projectStore.removeAdmin(project.getProjectId(), ownerNew.getAccountId());
        }

        // Swap owner. The project is changed last, so that an interrupted swap can be repeated.
        ownerNew = accountStore.addProject(ownerNew.getAccountId(), project.getProjectId()).getAccount();
        if (!ownerOldAccountId.equals(ownerNew.getAccountId())) {
            if (accountStore.getAccount(ownerOldAccountId, false).isPresent()) {
                accountStore.removeProject(ownerOldAccountId, project.getProjectId());
            }
            if (!project.getModel().getAdminsAccountIds().contains(ownerOldAccountId)) {
                projectResource.revokeInvitations(project.getProjectId(), ownerOldAccountId);
                projectResource.removePortalModerator(project.getProjectId(), ownerOldAccountId);
            }
            projectStore.changeOwner(project.getProjectId(), ownerNew.getAccountId());
        }
        projectResource.restorePortalModerator(project.getProjectId(), ownerNew);
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 100)
    @Override
    public InvoiceHtmlResponse invoiceHtmlGetAdmin(String invoiceIdStr) {
        if (invoiceIdStr == null || !invoiceIdStr.matches("[a-zA-Z0-9_-]{1,100}")) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Invalid invoice number");
        }
        boolean isSuperAdmin = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedSuperAccountIdOpt)
                .isPresent();
        Optional<String> assertInvoiceBelongsToAccountId;
        if (isSuperAdmin) {
            assertInvoiceBelongsToAccountId = Optional.empty();
        } else {
            assertInvoiceBelongsToAccountId = getExtendedPrincipal()
                    .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                    .flatMap(accountId -> accountStore.getAccount(accountId, true))
                    .map(Account::getAccountId);
            checkState(assertInvoiceBelongsToAccountId.isPresent());
        }
        String invoiceHtml = billing.getInvoiceHtml(invoiceIdStr, assertInvoiceBelongsToAccountId);
        return new InvoiceHtmlResponse(invoiceHtml);
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 1)
    @Override
    public Invoices invoicesSearchAdmin(String cursor) {
        Account account = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .flatMap(accountId -> accountStore.getAccount(accountId, true))
                .get();
        return billing.getInvoices(
                account.getAccountId(),
                Optional.ofNullable(Strings.emptyToNull(cursor)));
    }

    // ADMINISTRATOR (not _ACTIVE): billing endpoints must be reachable when the account is in
    // a recovery state (NOPAYMENTMETHOD, BLOCKED, CANCELLED). The whole point of "Manage on
    // Stripe" / "Add payment method" / Checkout return is to let the user recover from a
    // non-active state. Gating on _ACTIVE would 403 the user out of the recovery path.
    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 5, challengeAfter = 5)
    @Override
    public com.smotana.clearflask.api.model.ContentUploadResponse accountBillingCheckoutSessionAdmin(String planId) {
        Account account = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .flatMap(accountId -> accountStore.getAccount(accountId, false))
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Account not found"));
        // Optional planId query param overrides account.planid for the Checkout session's
        // Stripe Price lookup. Used by the grandfathered->paid upgrade flow: the local
        // planid stays at the previous (free) plan until Checkout actually completes, so
        // an abandoned Checkout leaves the account on its original plan rather than in
        // a paid-but-unpaid limbo.
        Optional<String> targetPlanIdOpt = Strings.isNullOrEmpty(planId) ? Optional.empty() : Optional.of(planId);
        // The current plan is always allowed, so that a lapsed account on a retired plan can recover
        if (targetPlanIdOpt.isPresent() && !planId.equals(account.getPlanid())) {
            if (!canChangeToPlan(account, planId)) {
                log.warn("Account {} not allowed to checkout plan {}", account.getAccountId(), planId);
                throw new ApiException(Response.Status.BAD_REQUEST, "Cannot change to this plan");
            }
            planVerifyStore.verifyAccountMeetsPlanRestrictions(planId, account.getAccountId());
        }
        return new com.smotana.clearflask.api.model.ContentUploadResponse(billing.createCheckoutSession(account, targetPlanIdOpt));
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 5, challengeAfter = 5)
    @Override
    public com.smotana.clearflask.api.model.ContentUploadResponse accountBillingPortalSessionAdmin() {
        Account account = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .flatMap(accountId -> accountStore.getAccount(accountId, false))
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Account not found"));
        return new com.smotana.clearflask.api.model.ContentUploadResponse(billing.createPortalSession(account.getAccountId()));
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 5, challengeAfter = 5)
    @Override
    public void accountBillingCheckoutCompleteAdmin(String sessionId) {
        // The webhook also calls finalize, but doing it here on the success-URL callback
        // gives the user immediate feedback without waiting for webhook delivery.
        billing.finalizeCheckoutSession(sessionId);
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 10, challengeAfter = 1)
    @Override
    public void accountDeleteAdmin() {
        Account account = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .flatMap(accountId -> accountStore.getAccount(accountId, false))
                .get();
        deleteAccount(account);
    }

    @RolesAllowed({Role.SUPER_ADMIN})
    @Override
    public void accountDeleteSuperAdmin(AccountDeleteSuperAdmin accountDeleteSuperAdmin) {
        for (String accountOrEmailId : accountDeleteSuperAdmin.getAccountOrEmailIds()) {
            Account account = accountStore.getAccount(accountOrEmailId, true)
                    .or(() -> accountStore.getAccountByEmail(accountOrEmailId))
                    .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Account not found: " + accountOrEmailId));
            deleteAccount(account);
        }
    }

    private void deleteAccount(Account account) {
        // First, as a failure to cancel the subscription has to leave the account intact to be tried again.
        // Needs the account record to look up the customer.
        billing.closeAccount(account.getAccountId());
        account.getProjectIds().forEach(projectId -> projectResource.projectDeleteAdmin(account, projectId));
        account.getExternalProjectIds().forEach(projectId -> {
            try {
                projectResource.removeTeammate(projectId, account.getAccountId());
            } catch (ConditionalCheckFailedException ex) {
                log.warn("Project {} of teammate {} no longer exists, nothing to remove", projectId, account.getAccountId(), ex);
            }
        });
        accountStore.deleteAccount(account.getAccountId());
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 10, challengeAfter = 10)
    @Override
    public AccountAdmin accountAcceptCouponAdmin(String couponId) {
        Account account = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .flatMap(accountId -> accountStore.getAccount(accountId, false))
                .get();

        if (!Billing.SUBSCRIPTION_STATUS_ACTIVE_ENUMS.contains(account.getStatus())) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Account is not in good standing, please contact support.");
        }

        String accountId = account.getAccountId();
        assertCouponApplies(account, couponId);
        Optional<CouponModel> firstRedeemOpt = couponStore.redeemFirst(couponId, account.getAccountId());
        CouponModel coupon = firstRedeemOpt
                .or(() -> couponStore.check(couponId)
                        .filter(c -> accountId.equals(c.getRedeemedAccountId())))
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Coupon expired or invalid"));
        if (firstRedeemOpt.isEmpty() && coupon.getBasePlanId().equals(account.getPlanid())) {
            // Already applied, a coupon counts only once towards stacking
            return toAccountAdmin(account);
        }

        PlanWithAddons planWithAddons = planStore.getCouponPlan(coupon, Optional.of(account.getAccountId()))
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Coupon plan is not available"));

        // Redeemed before but not applied, e.g. a plan change failed. This never stacks, even if a
        // concurrent request just applied the same coupon.
        ImmutableMap<String, String> addons = firstRedeemOpt.isPresent() ? planWithAddons.getAddons() : ImmutableMap.of();
        account = changePlan(account, planWithAddons.getPlan().getBasePlanId(), addons, Optional.empty());

        return toAccountAdmin(account);
    }

    /** Must be called before redeeming, a coupon that cannot be applied would be used up. */
    private void assertCouponApplies(Account account, String couponId) {
        CouponModel coupon = couponStore.check(couponId)
                .filter(c -> Strings.isNullOrEmpty(c.getRedeemedAccountId())
                        || account.getAccountId().equals(c.getRedeemedAccountId()))
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Coupon expired or invalid"));
        boolean isSamePlan = coupon.getBasePlanId().equals(account.getPlanid());
        if (isSamePlan && !Strings.isNullOrEmpty(coupon.getRedeemedAccountId())) {
            return;
        }
        if (!isCouponPlan(coupon.getBasePlanId())) {
            throw new ApiException(Response.Status.BAD_REQUEST, "This coupon cannot be applied to your account, please contact support.");
        }
        PlanWithAddons planWithAddons = planStore.getCouponPlan(coupon, Optional.of(account.getAccountId()))
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Coupon plan is not available"));
        if (isSamePlan && planWithAddons.getAddons().isEmpty()) {
            throw new ApiException(Response.Status.BAD_REQUEST, "You already have the plan of this coupon.");
        }
        planVerifyStore.verifyAccountMeetsPlanRestrictions(coupon.getBasePlanId(), account.getAccountId());
    }

    private boolean isCouponPlan(String planId) {
        return planStore.getCouponPlans().stream()
                .anyMatch(plan -> plan.getBasePlanId().equals(planId));
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 10, challengeAfter = 15)
    @Override
    public AccountAcceptInvitationResponse accountAcceptInvitationAdmin(String invitationId) {
        String accountId = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .get();

        Account account = accountStore.getAccount(accountId, false)
                .orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED));
        // Inviting checks the limit too, but several may have been invited at the same time
        Optional<Long> teammatesMaxOpt = projectStore.getInvitation(invitationId)
                .flatMap(invitation -> projectStore.getProject(invitation.getProjectId(), false))
                .filter(project -> !project.isAdmin(accountId))
                .flatMap(project -> accountStore.getAccount(project.getAccountId(), true))
                .flatMap(owner -> planVerifyStore.verifyTeammateJoinMeetsPlanRestrictions(owner.getPlanid(), owner.getAccountId(), accountId));
        String projectId = projectStore.acceptInvitation(invitationId, accountId, teammatesMaxOpt);
        // This is a critical time, if something happens here, admin may be partially added
        accountStore.addExternalProject(accountId, projectId);
        accountStore.clearPendingInvitation(accountId);
        projectResource.restorePortalModerator(projectId, account);

        return new AccountAcceptInvitationResponse(projectId);
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 1)
    @Override
    public AccountAdmin accountAttrsUpdateAdmin(AccountAttrsUpdateAdmin accountAttrsUpdateAdmin) {
        Account account = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .flatMap(accountId -> accountStore.getAccount(accountId, false))
                .get();

        if (accountAttrsUpdateAdmin.getAttrs() != null && !accountAttrsUpdateAdmin.getAttrs().isEmpty()) {
            account = updateAttrs(account, accountAttrsUpdateAdmin.getAttrs());
        }

        return toAccountAdmin(account);
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 1)
    @Override
    public AccountBilling accountBillingAdmin(Boolean refreshPayments) {
        String accountId = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .get();

        // Reconcile with the upstream billing provider on every billing-page load so that
        // any state change (plan switch, payment update, cancel, status drift) made
        // outside our app -- e.g. via Stripe Customer Portal, or via a webhook that
        // failed to deliver -- gets reflected the next time the user opens this page.
        // refreshPayments=true was the explicit-refresh-button path; we now always
        // reconcile whether or not the flag is set.
        try {
            billing.syncActions(accountId);
        } catch (Exception ex) {
            log.warn("Billing reconcile on accountBillingAdmin failed for {} (continuing)", accountId, ex);
        }

        Account account = accountStore.getAccount(accountId, false).get();
        org.killbill.billing.client.model.gen.Account kbAccount = billing.getAccount(account.getAccountId());
        Subscription subscription = billing.getSubscription(account.getAccountId());

        // Sync entitlement status
        SubscriptionStatus status = billing.updateAndGetEntitlementStatus(
                account.getStatus(),
                kbAccount,
                subscription,
                "Get account billing");
        if (!account.getStatus().equals(status)) {
            account = accountStore.getAccount(account.getAccountId(), false).get();
        }

        // Sync plan id
        if (!subscription.getPlanName().equals(account.getPlanid())) {
            log.info("Account billing caused accountId {} plan change {} -> {}",
                    account.getAccountId(), account.getPlanid(), subscription.getPlanName());
            account = accountStore.setPlan(account.getAccountId(), subscription.getPlanName(), Optional.empty()).getAccount();
        }


        Plan plan = planStore.getPlan(account.getPlanid(), Optional.of(accountId)).get();
        ImmutableSet<Plan> availablePlans = planStore.getAccountChangePlanOptions(account.getAccountId());
        Invoices invoices = billing.getInvoices(account.getAccountId(), Optional.empty());
        Optional<Billing.PaymentMethodDetails> paymentMethodDetails = billing.getDefaultPaymentMethodDetails(account.getAccountId());

        Optional<AccountBillingPayment> accountBillingPayment = paymentMethodDetails.map(p -> new AccountBillingPayment(
                p.getCardBrand().orElse(null),
                p.getCardLast4().orElse("****"),
                p.getCardExpiryMonth().orElse(1L),
                p.getCardExpiryYear().orElse(99L)));

        Long trackedUsers = null;
        if (PlanStore.RECORD_TRACKED_USERS_FOR_PLANS.contains(plan.getBasePlanId())) {
            trackedUsers = accountStore.getUserCountForAccount(account.getAccountId());
        }

        Long postCount = null;
        if (PlanConstants.PLAN_MAX_POSTS.containsKey(plan.getBasePlanId())) {
            postCount = accountStore.getPostCountForAccount(account.getAccountId());
        }

        Long teammateCount = null;
        if (PlanStore.RECORD_TEAMMATES_FOR_PLANS.contains(plan.getBasePlanId())
                || PlanStore.LIFETIME_TEAMMATES_FOR_PLANS.contains(plan.getBasePlanId())) {
            teammateCount = accountStore.getTeammateCountForAccount(account.getAccountId());
        }

        Long teammateMax = null;
        if (PlanStore.LIFETIME_TEAMMATES_FOR_PLANS.contains(plan.getBasePlanId())) {
            teammateMax = Optional.ofNullable(account.getAddons())
                    .flatMap(addons -> Optional.ofNullable(addons.get(PlanConstants.ADDON_EXTRA_TEAMMATE)))
                    .map(Longs::tryParse)
                    .orElse(0L)
                    + Optional.ofNullable(plan.getPricing())
                    .flatMap(p -> Optional.ofNullable(p.getAdmins()))
                    .map(PlanPricingAdmins::getAmountIncluded)
                    .orElse(0L);
        }

        Instant billingPeriodEnd = null;
        if (subscription.getPhaseType() == PhaseType.EVERGREEN
                && subscription.getChargedThroughDate() != null) {
            // TODO double check this is the correct time, should it not be at end of day instead?
            billingPeriodEnd = Instant.ofEpochMilli(subscription.getChargedThroughDate()
                    .toDateTimeAtStartOfDay(DateTimeZone.UTC)
                    .toInstant()
                    .getMillis());
        } else if (subscription.getPhaseType() == PhaseType.TRIAL
                && !PlanStore.STOP_TRIAL_FOR_PLANS.contains(subscription.getPlanName())) {

            LocalDate trialEnd = subscription.getEvents()
                    .stream()
                    .filter(e -> e.getPhase() != null && e.getPhase().contains("evergreen")
                            && e.getEventType() == SubscriptionEventType.PHASE)
                    .map(EventSubscription::getEffectiveDate)
                    .findFirst()
                    // Fallback assuming all plans have 14 day trial
                    .orElseGet(() -> Optional.ofNullable(subscription.getChargedThroughDate())
                            .orElseGet(subscription::getStartDate)
                            .plusDays(14));
            billingPeriodEnd = Instant.ofEpochMilli(trialEnd
                    .toDateTimeAtStartOfDay(DateTimeZone.UTC)
                    .toInstant()
                    .getMillis());
        }

        long accountReceivable = kbAccount.getAccountBalance() == null ? 0L : kbAccount.getAccountBalance().longValue();
        long accountPayable = kbAccount.getAccountCBA() == null ? 0L : kbAccount.getAccountCBA().longValue();

        Optional<Plan> endOfTermChangeToPlan = billing.getEndOfTermChangeToPlanId(subscription)
                .flatMap(planId -> planStore.getPlan(planId, Optional.empty()));

        Optional<AccountBillingPaymentActionRequired> actions = billing.getActions(subscription.getAccountId());

        String purchasedLicenseKey = null;
        if (PlanStore.SELFHOST_SERVICE_PLANS.contains(plan.getBasePlanId())
                // Only show license if account is in good standing
                && localLicenseStore.validateLicenseLocally(
                localLicenseStore.getLicense(accountId),
                IpUtil.getRemoteIp(request, env),
                Optional.of(kbAccount))) {
            purchasedLicenseKey = localLicenseStore.getLicense(accountId);
        }

        String appliedLicenseKey = null;
        if (env.isSelfHostLike() && canManageLicense()) {
            appliedLicenseKey = remoteLicenseStore.getLicense().orElse(null);
        }

        return new AccountBilling(
                plan,
                status,
                accountBillingPayment.orElse(null),
                billingPeriodEnd,
                (trackedUsers == null || trackedUsers <= 0) ? null : trackedUsers,
                postCount,
                teammateCount,
                teammateMax,
                availablePlans.asList(),
                invoices,
                accountReceivable,
                accountPayable,
                endOfTermChangeToPlan.orElse(null),
                actions.orElse(null),
                purchasedLicenseKey,
                appliedLicenseKey,
                !com.google.common.base.Strings.isNullOrEmpty(account.getStripeCustomerId()));
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 1)
    @Override
    public void accountNoopAdmin() {
        // Noop
    }

    @RolesAllowed({Role.SUPER_ADMIN})
    @Override
    public void accountCreditAdjustmentSuperAdmin(AccountCreditAdjustment accountCreditAdjustment) {
        Account account = accountStore.getAccount(accountCreditAdjustment.getAccountId(), true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Account not found"));

        billing.creditAdjustment(account.getAccountId(), accountCreditAdjustment.getAmount(), accountCreditAdjustment.getDescription());
    }

    @RolesAllowed({Role.SUPER_ADMIN})
    @Extern
    @Override
    public AccountAdmin accountResetToStripeTrialSuperAdmin(AccountResetToStripeTrialSuperAdmin req) {
        return resetToStripeTrial(req.getAccountId(), req.getPlanId());
    }

    /**
     * Implementation of the super-admin "reset to Stripe trial" action. Exposed both as a
     * REST endpoint (above) and via the {@link Extern} JMX MBean for ops use. Returns the
     * updated AccountAdmin so callers can re-render UI immediately.
     */
    @Extern
    public AccountAdmin resetToStripeTrial(String accountId, String planId) {
        if (Strings.isNullOrEmpty(accountId)) {
            throw new ApiException(Response.Status.BAD_REQUEST, "accountId is required");
        }
        if (Strings.isNullOrEmpty(planId) || !PlanStore.AVAILABLE_PLAN_NAMES.contains(planId)) {
            throw new ApiException(Response.Status.BAD_REQUEST,
                    "planId must be one of " + PlanStore.AVAILABLE_PLAN_NAMES);
        }
        Account account = accountStore.getAccount(accountId, false)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Account not found"));

        // Block only when the account is actually on Stripe with a live subscription (the
        // "real paying customer" case). Local status alone is not sufficient -- an account
        // can be locally ACTIVETRIAL while never having made it onto Stripe at all (e.g.
        // signup-time Stripe customer creation failed for some reason). The reset is the
        // recovery path for exactly that case.
        if (billing.hasActiveStripeSubscription(account)) {
            throw new ApiException(Response.Status.BAD_REQUEST,
                    "Account already has an active Stripe subscription -- cancel it first if you really want to reset.");
        }

        // Best-effort: cancel any existing KillBill subscription. In cloud env this routes
        // through BillingRouter -> KillBilling for accounts whose stripeCustomerId is null.
        try {
            billing.cancelSubscription(accountId);
        } catch (Exception ex) {
            log.info("Reset: KB cancelSubscription failed for {} (continuing): {}",
                    accountId, ex.getMessage());
        }

        // Best-effort: cancel any existing Stripe subscription on the customer (if linked).
        try {
            billing.cancelAllSubscriptionsImmediately(accountId);
        } catch (Exception ex) {
            log.info("Reset: cancelAllSubscriptionsImmediately failed for {} (continuing): {}",
                    accountId, ex.getMessage());
        }

        // Align local plan id with the chosen target before creating the Stripe sub --
        // resetToStripeTrial reads account.getPlanid() to pick the Stripe Price.
        accountStore.setPlan(accountId, planId, Optional.empty());

        // Create the new Stripe Customer + Subscription with a 14-day trial. Idempotency
        // suffix is per-call so it doesn't collide with the original signup's keys.
        Account refreshed = accountStore.getAccount(accountId, false)
                .orElseThrow(() -> new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Account vanished mid-reset"));
        String suffix = ":reset:" + Instant.now().toEpochMilli();
        billing.resetToStripeTrial(refreshed, suffix);

        // Set local status to ACTIVETRIAL (or ACTIVE for plans without trial). The next
        // accountBillingAdmin reconcile will re-derive from Stripe sub state.
        SubscriptionStatus newStatus = PlanStore.PLANS_WITHOUT_TRIAL.contains(planId)
                ? SubscriptionStatus.ACTIVE
                : SubscriptionStatus.ACTIVETRIAL;
        accountStore.updateStatus(accountId, newStatus);

        Account out = accountStore.getAccount(accountId, false).orElse(refreshed);
        return toAccountAdmin(out);
    }

    @RolesAllowed({Role.SUPER_ADMIN})
    @Override
    public AccountAdmin accountLoginAsSuperAdmin(AccountLoginAs accountLoginAs) {
        sanitizer.email(accountLoginAs.getEmail());

        Optional<Account> accountOpt = accountStore.getAccountByEmail(accountLoginAs.getEmail());
        if (!accountOpt.isPresent()) {
            log.info("Account login with non-existent email {}", accountLoginAs.getEmail());
            throw new ApiException(Response.Status.NOT_FOUND, "Account does not exist");
        }
        Account account = accountOpt.get();

        AccountStore.AccountSession accountSession = accountStore.createSession(
                account,
                Instant.now().plus(config.sessionExpiry()).getEpochSecond());
        authCookie.setAuthCookie(request, response, ACCOUNT_AUTH_COOKIE_NAME, accountSession.getSessionId(), accountSession.getTtlInEpochSec());

        return toAccountAdmin(account);
    }

    @RolesAllowed({Role.SUPER_ADMIN})
    @Override
    public AccountSearchResponse accountSearchSuperAdmin(AccountSearchSuperAdmin accountSearchSuperAdmin, String cursor) {
        SearchAccountsResponse searchAccountsResponse = accountStore.searchAccounts(
                accountSearchSuperAdmin,
                false,
                Optional.ofNullable(Strings.emptyToNull(cursor)),
                Optional.empty());

        return new AccountSearchResponse(
                searchAccountsResponse.getCursorOpt().orElse(null),
                searchAccountsResponse.getAccounts().stream()
                        .map(Account::toAccount)
                        .collect(ImmutableList.toImmutableList()));
    }

    @PermitAll
    @Limit(requiredPermits = 1)
    @Override
    public LegalResponse legalGet() {
        return new LegalResponse(legalStore.termsOfService(), legalStore.privacyPolicy());
    }

    @PermitAll
    @Limit(requiredPermits = 1)
    @Override
    public PlansGetResponse plansGet() {
        return planStore.getPublicPlans();
    }

    @RolesAllowed({Role.SUPER_ADMIN})
    @Override
    public AllPlansGetResponse plansGetSuperAdmin() {
        // Only used to choose what a coupon grants
        return new AllPlansGetResponse(ImmutableList.copyOf(planStore.getCouponPlans()));
    }

    @PermitAll
    @Limit(requiredPermits = 100)
    @Override
    public void licenseCheck(String license) {
        String remoteIp = IpUtil.getRemoteIp(request, env);
        String source = IpUtil.getSource(remoteIp);
        AtomicInteger failures = licenseCheckFailures.getIfPresent(source);
        if (failures != null && failures.get() >= LICENSE_CHECK_MAX_FAILURES_PER_HOUR) {
            // Must not be a 401, instances treat that as a definite rejection of their license
            throw new ApiException(Response.Status.TOO_MANY_REQUESTS, "Too many failed license checks, please try again later");
        }

        if (!localLicenseStore.validateLicenseLocally(
                license,
                remoteIp,
                Optional.empty())) {
            licenseCheckFailures.asMap().computeIfAbsent(source, s -> new AtomicInteger()).incrementAndGet();
            throw new ApiException(Response.Status.UNAUTHORIZED);
        }
        // All good, return 2xx
    }

    private boolean canChangeToPlan(Account account, String newPlanid) {
        return (config.enableNonPublicPlans()
                ? planStore.getAllPlans().getPlans()
                : planStore.getAccountChangePlanOptions(account.getAccountId())).stream()
                .filter(p -> p.getBasePlanId().equals(newPlanid))
                .anyMatch(p -> p.getComingSoon() != Boolean.TRUE);
    }

    private Account changePlan(Account account, String newPlanid, ImmutableMap<String, String> addons, Optional<Long> recurringPriceOpt) {
        planVerifyStore.verifyAccountMeetsPlanRestrictions(newPlanid, account.getAccountId());

        boolean isAddonsChangeOnly = newPlanid.equals(account.getPlanid()) && recurringPriceOpt.isEmpty();

        boolean isPlanChangingNow = false;
        if (!isAddonsChangeOnly) {
            Subscription subscription = billing.changePlan(account.getAccountId(), newPlanid, recurringPriceOpt);
            // Only update account if plan was changed immediately, as oppose to end of term
            isPlanChangingNow = newPlanid.equals(subscription.getPlanName());
            if (!newPlanid.equals(subscription.getPlanName())
                    && !newPlanid.equals((billing.getEndOfTermChangeToPlanId(subscription).orElse(null)))) {
                if (LogUtil.rateLimitAllowLog("accountResource-planChangeMismatch")) {
                    log.warn("Plan change to {} doesn't seem to reflect billing, accountId {} subscriptionId {} subscription plan {}",
                            newPlanid, account.getAccountId(), subscription.getSubscriptionId(), subscription.getPlanName());
                }
            }
        }
        if (isPlanChangingNow) {
            account = accountStore.setPlan(account.getAccountId(), newPlanid, Optional.of(addons)).getAccount();
        } else if (isAddonsChangeOnly) {
            account = accountStore.updateAddons(account.getAccountId(), addons, account.getAddons() == null || account.getAddons().isEmpty());
        }

        return account;
    }

    private AccountAdmin toAccountAdmin(Account account) {
        AccountAdmin result = account.toAccountAdmin(intercomUtil, chatwootUtil, planStore, cfSso, superAdminPredicate);
        AccountAdmin.AccountAdminBuilder builder = result.toBuilder()
                .emailVerified(Boolean.TRUE.equals(account.getEmailVerified()))
                // A super admin logged in as this account is let in regardless, see AuthenticationFilter
                .emailVerificationRequired(!isSuperAdmin() && adminEmailVerification.requiresVerification(account))
                .emailVerificationMode(AccountAdmin.EmailVerificationModeEnum.valueOf(adminEmailVerification.mode().name().toUpperCase(java.util.Locale.ROOT)));
        if (Boolean.FALSE.equals(account.getEmailVerified())) {
            // These all vouch for ownership of the email address
            builder.cfJwt("").isSuperAdmin(false).intercomIdentity(null).chatwootIdentity(null);
            if (adminEmailVerification.requiresVerification(account)) builder.apiKey(null);
        }
        return builder.build();
    }

    private Account verificationAccount() {
        String accountId = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAccountSessionOpt)
                .map(AccountStore.AccountSession::getAccountId)
                .orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED, "Sign in to verify your email."));
        return accountStore.getAccount(accountId, false)
                .orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED));
    }

    @PermitAll
    @Limit(requiredPermits = 10)
    @Override
    public AccountAdmin accountResendVerificationAdmin() {
        return toAccountAdmin(adminEmailVerification.send(verificationAccount()));
    }

    @PermitAll
    @Limit(requiredPermits = 10)
    @Override
    public AccountAdmin accountVerifyEmailAdmin(AccountVerifyEmailAdmin verification) {
        if (verification == null) throw new ApiException(Response.Status.BAD_REQUEST, "Verification token is required.");
        Account accountBefore = verificationAccount();
        AccountStore.AccountSession session = getExtendedPrincipal().flatMap(ExtendedPrincipal::getAccountSessionOpt).get();
        Account account = adminEmailVerification.verify(accountBefore, verification.getToken());
        if (Boolean.FALSE.equals(accountBefore.getEmailVerified())) {
            // Other sessions predate proof of who owns the email address
            accountStore.revokeSessions(account.getAccountId(), session.getSessionId());
        }
        if (superAdminPredicate.isEmailSuperAdmin(account.getEmail())) {
            authCookie.setAuthCookie(request, response, SUPER_ADMIN_AUTH_COOKIE_NAME, session.getSessionId(), session.getTtlInEpochSec());
        }
        return toAccountAdmin(account);
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(AccountResource.class);
                install(com.smotana.clearflask.web.security.AdminEmailVerification.module());
                install(ConfigSystem.configModule(Config.class));
                Multibinder.newSetBinder(binder(), Object.class, Names.named(Application.RESOURCE_NAME)).addBinding()
                        .to(AccountResource.class);
            }
        };
    }
}
