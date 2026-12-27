// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.github.rholder.retry.RetryerBuilder;
import com.github.rholder.retry.StopStrategies;
import com.github.rholder.retry.WaitStrategies;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Charsets;
import com.google.common.base.Splitter;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.ImmutableSetMultimap;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.common.primitives.Longs;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.RateLimiter;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.inject.AbstractModule;
import com.google.inject.Injector;
import com.google.inject.Module;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.name.Named;
import com.google.inject.name.Names;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.ProjectAdminApi;
import com.smotana.clearflask.api.ProjectApi;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.billing.PlanConstants;
import com.smotana.clearflask.billing.PlanStore;
import com.smotana.clearflask.billing.PlanVerifyStore;
import com.smotana.clearflask.billing.RequiresUpgradeException;
import com.smotana.clearflask.billing.SelfHostPlanStore;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.core.push.provider.BrowserPushService;
import com.smotana.clearflask.security.limiter.Limit;
import com.smotana.clearflask.store.*;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.store.CertStore.KeypairModel.KeypairType;
import com.smotana.clearflask.store.ContentStore.ContentUrl;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore.InvitationModel;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.ProjectStore.SearchEngine;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.elastic.DefaultElasticSearchProvider;
import com.smotana.clearflask.store.elastic.ElasticUtil;
import com.smotana.clearflask.store.impl.DynamoElasticAccountStore;
import com.smotana.clearflask.store.impl.DynamoElasticCommentStore;
import com.smotana.clearflask.store.impl.DynamoElasticIdeaStore;
import com.smotana.clearflask.store.impl.DynamoElasticUserStore;
import com.smotana.clearflask.store.mysql.DefaultMysqlProvider;
import com.smotana.clearflask.util.AdminEmailIdentity;
import com.smotana.clearflask.util.CsvUtil;
import com.smotana.clearflask.util.DateUtil;
import com.smotana.clearflask.util.Extern;
import com.smotana.clearflask.util.JsonPathUtil;
import com.smotana.clearflask.util.KeyedConcurrencyLimit;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.filter.ApiExceptionMapperFilter;
import com.smotana.clearflask.web.security.AuthCookie;
import com.smotana.clearflask.web.security.AuthenticationFilter;
import com.smotana.clearflask.web.security.CookieHeader;
import com.smotana.clearflask.web.security.ProjectAccess;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.security.UserBindUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.CSVRecord;
import org.apache.commons.io.input.BOMInputStream;
import org.joda.time.DateTime;

import javax.annotation.Nullable;
import javax.annotation.security.PermitAll;
import javax.annotation.security.RolesAllowed;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.ws.rs.ForbiddenException;
import javax.ws.rs.Path;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.Cookie;
import javax.ws.rs.core.HttpHeaders;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.StreamingOutput;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.text.ParseException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static com.google.common.base.Preconditions.checkArgument;
import static com.smotana.clearflask.core.push.NotificationServiceImpl.AUTH_TOKEN_PARAM_NAME;
import static com.smotana.clearflask.web.resource.UserResource.USER_AUTH_COOKIE_NAME_PREFIX;

@Slf4j
@Singleton
@Path(Application.RESOURCE_VERSION)
public class ProjectResource extends AbstractResource implements ProjectApi, ProjectAdminApi {

    /** Headers of a response and of requests that follow are both limited to 8KB by default */
    @VisibleForTesting
    static final int NEW_SESSIONS_PER_RESPONSE_MAX = 30;
    @VisibleForTesting
    static final int USER_COOKIES_MAX = 60;

    public interface Config {
        @DefaultValue("100")
        double exportRateLimitPerSecond();

        @DefaultValue("100")
        double importRateLimitPerSecond();

        @DefaultValue("10485760")
        long importMaxBytes();

        /** If changed, also change in DataSettings.tsx */
        @DefaultValue("10000")
        int importMaxRows();

        @DefaultValue("1000000")
        long importMaxCells();

        /** Imports hold a request thread for their entire duration. Each account is also limited to one at a time. */
        @DefaultValue("3")
        int importMaxConcurrent();

        /** Total time to wait for the client to upload the file, keeps slow uploads from blocking imports of others. */
        @DefaultValue("PT5M")
        Duration importMaxClientWait();

        /** Exports hold a request thread for their entire duration. Each account is also limited to one at a time. */
        @DefaultValue("3")
        int exportMaxConcurrent();

        /** Total time to wait for the client to receive data, keeps slow downloads from blocking exports of others. */
        @DefaultValue("PT30M")
        Duration exportMaxClientWait();

        /** Lifetime of the signed link that takes an account holder from the dashboard to their portal as moderator. */
        @DefaultValue("PT5M")
        Duration portalLoginLinkExpiry();

        /** How long deleting a project waits for third parties to remove its webhooks. */
        @DefaultValue("PT15S")
        Duration integrationRemovalTimeout();
    }

    private static final Splitter IMPORT_LIST_SPLITTER = Splitter.on(',').trimResults().omitEmptyStrings();

    private static final ImmutableSet<String> ADDONS_VISIBLE_TO_TEAMMATES = ImmutableSet.of(
            PlanConstants.ADDON_WHITELABEL,
            PlanConstants.ADDON_PRIVATE_PROJECTS,
            PlanConstants.ADDON_EXTRA_TEAMMATE);

    @Context
    private HttpHeaders headers;
    @Inject
    @Named("cursor")
    private ServerSecret serverSecret;
    @Inject
    private OutboundUrlGuard outboundUrlGuard;
    @Inject
    private Injector injector;
    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private UserResource.Config configUserResource;
    @Inject
    private Environment env;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private GitHubStore gitHubStore;
    @Inject
    private GitLabStore gitLabStore;
    @Inject
    private JiraStore jiraStore;
    @Inject
    private AccountStore accountStore;
    @Inject
    private UserStore userStore;
    @Inject
    private IdeaStore ideaStore;
    @Inject
    private DraftStore draftStore;
    @Inject
    private CommentStore commentStore;
    @Inject
    private VoteStore voteStore;
    @Inject
    private PlanStore planStore;
    @Inject
    private PlanVerifyStore planVerifyStore;
    @Inject
    private AuthCookie authCookie;
    @Inject
    private UserBindUtil userBindUtil;
    @Inject
    private Billing billing;
    @Inject
    private NotificationService notificationService;
    @Inject
    private BrowserPushService browserPushService;
    @Inject
    private DateUtil dateUtil;
    @Inject
    private ElasticUtil elasticUtil;
    @Inject
    private SlackStore slackStore;
    @Inject
    private ContentStore contentStore;
    @Inject
    private LlmHistoryStore llmHistoryStore;
    @Inject
    private CertStore certStore;

    private final ExecutorService integrationRemovalExecutor = Executors.newCachedThreadPool(new ThreadFactoryBuilder()
            .setDaemon(true).setNameFormat("ProjectResource-integration-removal-%d").build());
    private final KeyedConcurrencyLimit importLimit = new KeyedConcurrencyLimit();
    private final KeyedConcurrencyLimit exportLimit = new KeyedConcurrencyLimit();

    @PermitAll
    @Limit(requiredPermits = 10)
    @Override
    public ConfigBindSlugResult configBindSlug(String slug) {
        Project project = projectStore.getProjectBySlug(slug, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        if (!Onboarding.VisibilityEnum.PUBLIC.equals(project.getVersionedConfigAdmin()
                .getConfig()
                .getUsers()
                .getOnboarding()
                .getVisibility())) {
            // For private boards, force user to login first, also hide the full config until login
            return new ConfigBindSlugResult(
                    project.getProjectId(),
                    null,
                    project.getVersionedConfig().getConfig().getUsers().getOnboarding(),
                    browserPushService.getPublicKey().orElse(null));
        }

        return new ConfigBindSlugResult(
                project.getProjectId(),
                signImages(project.getVersionedConfig()),
                null,
                browserPushService.getPublicKey().orElse(null));
    }

    @PermitAll
    @Limit(requiredPermits = 10)
    @Override
    public UserBindResponse userBindSlug(String slug, UserBind userBind) {
        Optional<UserBind> userBindOpt = Optional.ofNullable(userBind);
        Project project = projectStore.getProjectBySlug(slug, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        Optional<UserStore.UserModel> loggedInUserOpt = userBindUtil.userBind(
                request,
                response,
                project.getProjectId(),
                getExtendedPrincipal(),
                userBindOpt.flatMap(ub -> Optional.ofNullable(Strings.emptyToNull(ub.getSsoToken()))),
                userBindOpt.flatMap(ub -> Optional.ofNullable(Strings.emptyToNull(ub.getAuthToken()))),
                userBindOpt.flatMap(ub -> Optional.ofNullable(ub.getOauthToken())),
                userBindOpt.flatMap(ub -> Optional.ofNullable(Strings.emptyToNull(ub.getBrowserPushToken()))));

        return new UserBindResponse(loggedInUserOpt
                .map(loggedInUser -> loggedInUser.toUserMeWithBalance(project.getIntercomEmailToIdentityFun(), sanitizer))
                .orElse(null));
    }

    @PermitAll
    @Limit(requiredPermits = 10)
    @Override
    public ConfigAndUserBindSlugResult configAndUserBindSlug(String slug, UserBind userBind) {
        Optional<UserBind> userBindOpt = Optional.ofNullable(userBind);
        Project project = projectStore.getProjectBySlug(slug, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        Optional<UserModel> loggedInUserOpt = userBindUtil.userBind(
                request,
                response,
                project.getProjectId(),
                getExtendedPrincipal(),
                userBindOpt.flatMap(ub -> Optional.ofNullable(Strings.emptyToNull(ub.getSsoToken()))),
                userBindOpt.flatMap(ub -> Optional.ofNullable(Strings.emptyToNull(ub.getAuthToken()))),
                userBindOpt.flatMap(ub -> Optional.ofNullable(ub.getOauthToken())),
                userBindOpt.flatMap(ub -> Optional.ofNullable(Strings.emptyToNull(ub.getBrowserPushToken()))));

        if (!loggedInUserOpt.isPresent() && !Onboarding.VisibilityEnum.PUBLIC.equals(project.getVersionedConfigAdmin()
                .getConfig()
                .getUsers()
                .getOnboarding()
                .getVisibility())) {
            // For private boards, force user to login first, also hide the full config until login
            return new ConfigAndUserBindSlugResult(
                    project.getProjectId(),
                    null,
                    project.getVersionedConfig().getConfig().getUsers().getOnboarding(),
                    browserPushService.getPublicKey().orElse(null),
                    null);
        }

        return new ConfigAndUserBindSlugResult(
                project.getProjectId(),
                signImages(project.getVersionedConfig()),
                null,
                browserPushService.getPublicKey().orElse(null),
                loggedInUserOpt.map(loggedInUser -> loggedInUser.toUserMeWithBalance(project.getIntercomEmailToIdentityFun(), sanitizer))
                        .orElse(null));
    }

    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 1)
    @Override
    public VersionedConfigAdmin configGetAdmin(String projectId) {
        Optional<Project> projectOpt = projectStore.getProject(projectId, false);
        if (!projectOpt.isPresent()) {
            throw new ApiException(Response.Status.NOT_FOUND, "Project not found");
        }
        return toResponse(projectOpt.get().getVersionedConfigAdmin());
    }

    @RolesAllowed({Role.ADMINISTRATOR})
    @Limit(requiredPermits = 1)
    @Override
    public ConfigAndBindAllResult configGetAllAndUserBindAllAdmin() {
        Account account = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .flatMap(accountId -> accountStore.getAccount(accountId, false))
                .get();
        ImmutableSet<String> allProjectIds = Sets.union(account.getProjectIds(), account.getExternalProjectIds()).immutableCopy();
        ImmutableSet<Project> projects = allProjectIds.isEmpty()
                ? ImmutableSet.of()
                : projectStore.getProjects(allProjectIds, false);
        if (allProjectIds.size() != projects.size()) {
            log.info("ProjectIds on account not found in project table, email {} missing projects {}",
                    account.getEmail(), Sets.difference(allProjectIds, projects.stream()
                            .map(c -> c.getVersionedConfigAdmin().getConfig().getProjectId()).collect(ImmutableSet.toImmutableSet())));
        }

        ImmutableMap<String, Cookie> cookies = CookieHeader.parse(headers.getRequestHeader(HttpHeaders.COOKIE));
        AtomicInteger newSessionsLeft = new AtomicInteger(NEW_SESSIONS_PER_RESPONSE_MAX);
        AtomicInteger newCookiesLeft = new AtomicInteger(USER_COOKIES_MAX
                - (int) cookies.keySet().stream().filter(name -> name.contains(USER_AUTH_COOKIE_NAME_PREFIX)).count());
        ImmutableMap<String, ConfigAndBindAllResultByProjectId> byProjectId = projects.stream().collect(ImmutableMap.toImmutableMap(
                Project::getProjectId,
                project -> {
                    Optional<UserModel> sessionUserOpt = AuthenticationFilter.authenticateUserCookie(userStore, authCookie, cookies, project.getProjectId())
                            .map(UserStore.UserSession::getUserId)
                            .flatMap(userId -> userStore.getUser(project.getProjectId(), userId))
                            .filter(user -> ProjectAccess.isAdmitted(project, user));
                    UserModel user = sessionUserOpt.orElseGet(() -> userStore.accountCreateOrGet(project.getProjectId(), account));
                    boolean isSignInPending = false;
                    if (sessionUserOpt.isEmpty()) {
                        String cookieName = USER_AUTH_COOKIE_NAME_PREFIX + project.getProjectId();
                        // An outdated cookie is merely replaced
                        boolean isNewCookie = !cookies.containsKey(authCookie.wireName(cookieName));
                        isSignInPending = newSessionsLeft.get() <= 0 || (isNewCookie && newCookiesLeft.get() <= 0);
                        if (!isSignInPending) {
                            newSessionsLeft.decrementAndGet();
                            if (isNewCookie) {
                                newCookiesLeft.decrementAndGet();
                            }
                            UserStore.UserSession session = userStore.createSession(user,
                                    Instant.now().plus(configUserResource.sessionExpiry()).getEpochSecond(),
                                    authCookie.isHostCookie(cookieName));
                            authCookie.setAuthCookie(request, response, cookieName, session.getSessionId(), session.getTtlInEpochSec());
                        }
                    }
                    return new ConfigAndBindAllResultByProjectId(
                            toResponse(project.getVersionedConfigAdmin()),
                            user.toUserMeWithBalance(project.getIntercomEmailToIdentityFun(), sanitizer),
                            account.getExternalProjectIds().contains(project.getProjectId()),
                            isSignInPending ? true : null,
                            getOwnerPlan(account, project),
                            browserPushService.getPublicKey().orElse(null));
                }));

        return new ConfigAndBindAllResult(byProjectId);
    }

    @VisibleForTesting
    @Nullable
    ProjectOwnerPlan getOwnerPlan(Account account, Project project) {
        if (account.getAccountId().equals(project.getAccountId())) {
            return null;
        }
        return accountStore.getAccount(project.getAccountId(), true)
                .map(owner -> new ProjectOwnerPlan(
                        planStore.getBasePlanId(getConfigPlanId(owner)),
                        owner.getStatus(),
                        ImmutableMap.copyOf(Maps.filterKeys(
                                Optional.<Map<String, String>>ofNullable(owner.getAddons()).orElse(Map.of()),
                                ADDONS_VISIBLE_TO_TEAMMATES::contains))))
                .orElse(null);
    }

    /** On self-host, moving off a lapsed license requires turning the licensed features off first */
    private String getConfigPlanId(Account owner) {
        return env.isSelfHostLike() && !Billing.SUBSCRIPTION_STATUS_ACTIVE_ENUMS.contains(owner.getStatus())
                ? SelfHostPlanStore.SELF_HOST_UNLIMITED_PLAN.getBasePlanId()
                : owner.getPlanid();
    }

    /** Not PROJECT_ADMIN_ACTIVE since an inactive owner has limited access, see below */
    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 1)
    @Override
    public VersionedConfigAdmin configSetAdmin(String projectId, ConfigAdmin configAdmin, String versionLast) {
        // Do not sanitize subdomain here, it will be sanitized in ProjectStore.
        // This allows people with restricted subdomains to continue using them.
        //
        // Amount of times I've made this mistake and rolled it back:   2
        //

        if (!projectId.equals(configAdmin.getProjectId())) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Mismatching project ID");
        }
        projectStore.validateConfig(configAdmin);
        String accountId = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .get();

        Project project = projectStore.getProject(projectId, false)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));

        Account projectAccount = accountStore.getAccount(project.getAccountId(), true).get();
        boolean isOwnerActive = Billing.SUBSCRIPTION_STATUS_ACTIVE_ENUMS.contains(projectAccount.getStatus());
        if (!isOwnerActive && !env.isSelfHostLike()) {
            throw new ForbiddenException();
        }
        configAdmin = keepStoredSlackToken(project, configAdmin);
        String planId = getConfigPlanId(projectAccount);

        validateOutboundUrls(Optional.of(project.getVersionedConfigAdmin().getConfig()), configAdmin);
        validateBrowserUrls(Optional.of(project.getVersionedConfigAdmin().getConfig()), configAdmin);

        // Plan upgrades and webhooks of integrations are not undone if saving is refused
        boolean isSuperAdmin = isSuperAdmin();
        Optional<String> versionLastOpt = Optional.ofNullable(Strings.emptyToNull(versionLast));
        projectStore.validateConfigUpdate(projectId, versionLastOpt, configAdmin, isSuperAdmin, Optional.of(accountId));

        try {
            if (isOwnerActive && env.isSelfHostLike()) {
                // Installations that used these features before they required a license keep them
                planVerifyStore.verifyConfigUpdateMeetsPlanRestrictions(planId, projectAccount.getAccountId(), project.getVersionedConfigAdmin().getConfig(), configAdmin);
            } else {
                planVerifyStore.verifyConfigMeetsPlanRestrictions(planId, projectAccount.getAccountId(), configAdmin);
            }
        } catch (RequiresUpgradeException ex) {
            if (!billing.tryAutoUpgradePlan(projectAccount, ex.getRequiredPlanId())) {
                throw ex;
            }
        }
        planVerifyStore.verifyConfigChangeMeetsRestrictions(isSuperAdmin, Optional.of(project.getVersionedConfigAdmin().getConfig()), configAdmin);
        slackStore.validateConfig(Optional.of(project.getVersionedConfigAdmin().getConfig()), configAdmin);

        gitHubStore.setupConfigGitHubIntegration(
                accountId,
                Optional.of(project.getVersionedConfigAdmin().getConfig()),
                configAdmin);
        gitLabStore.setupConfigGitLabIntegration(
                accountId,
                Optional.of(project.getVersionedConfigAdmin().getConfig()),
                configAdmin);
        jiraStore.setupConfigJiraIntegration(
                accountId,
                Optional.of(project.getVersionedConfigAdmin().getConfig()),
                configAdmin);

        VersionedConfigAdmin versionedConfigAdmin = new VersionedConfigAdmin(configAdmin, projectStore.genConfigVersion());
        projectStore.updateConfig(
                projectId,
                versionLastOpt,
                versionedConfigAdmin,
                isSuperAdmin,
                Optional.of(accountId));

        // IMPORTANT: Call post-config-save actions AFTER config is in the database
        // so webhook events can find the saved configuration
        slackStore.postConfigSaveActions(
                Optional.of(project.getVersionedConfigAdmin().getConfig()),
                configAdmin);
        gitHubStore.removePreviousGitHubIntegration(
                Optional.of(project.getVersionedConfigAdmin().getConfig()),
                configAdmin);
        gitLabStore.removePreviousGitLabIntegration(
                Optional.of(project.getVersionedConfigAdmin().getConfig()),
                configAdmin);

        return toResponse(versionedConfigAdmin);
    }

    /**
     * Projects that connected Slack in the past may have its token in their config. It is not shown to admins, so it has
     * to be carried over until it is stored as a regular authorization.
     */
    private ConfigAdmin keepStoredSlackToken(Project project, ConfigAdmin configAdmin) {
        Slack slack = configAdmin.getSlack();
        if (slack == null) {
            return configAdmin;
        }
        String accessToken = Optional.ofNullable(project.getVersionedConfigAdmin().getConfig().getSlack())
                .filter(slackPrevious -> !Strings.isNullOrEmpty(slackPrevious.getAccessToken()))
                .filter(slackPrevious -> slackPrevious.getTeamId() != null && slackPrevious.getTeamId().equals(slack.getTeamId()))
                .filter(slackPrevious -> !slackStore.isAuthorizedForTeam(project, slackPrevious.getTeamId()))
                .map(Slack::getAccessToken)
                .orElse(null);
        return withSlackToken(configAdmin, accessToken);
    }

    private static ConfigAdmin withSlackToken(ConfigAdmin configAdmin, @Nullable String accessToken) {
        return configAdmin.getSlack() == null || Objects.equals(configAdmin.getSlack().getAccessToken(), accessToken)
                ? configAdmin
                : configAdmin.toBuilder().slack(configAdmin.getSlack().toBuilder().accessToken(accessToken).build()).build();
    }

    private VersionedConfig signImages(VersionedConfig versionedConfig) {
        com.smotana.clearflask.api.model.Config config = versionedConfig.getConfig();
        return versionedConfig.toBuilder()
                .config(config.toBuilder()
                        .logoUrl(sanitizer.signImageUrl(config.getProjectId(), config.getLogoUrl()))
                        .layout(signImages(config.getProjectId(), config.getLayout()))
                        .style(signImages(config.getProjectId(), config.getStyle()))
                        .build())
                .build();
    }

    private VersionedConfigAdmin toResponse(VersionedConfigAdmin versionedConfigAdmin) {
        // The token gives access to the workspace on its own and does not end with access to the project
        ConfigAdmin configAdmin = withSlackToken(versionedConfigAdmin.getConfig(), null);
        return versionedConfigAdmin.toBuilder()
                .config(configAdmin.toBuilder()
                        .logoUrl(sanitizer.signImageUrl(configAdmin.getProjectId(), configAdmin.getLogoUrl()))
                        .layout(signImages(configAdmin.getProjectId(), configAdmin.getLayout()))
                        .style(signImages(configAdmin.getProjectId(), configAdmin.getStyle()))
                        .build())
                .build();
    }

    private Layout signImages(String projectId, Layout layout) {
        return layout.toBuilder()
                .pages(layout.getPages().stream()
                        .map(page -> page.toBuilder()
                                .description(sanitizer.signImages(projectId, page.getDescription()))
                                .build())
                        .collect(ImmutableList.toImmutableList()))
                .build();
    }

    private Style signImages(String projectId, Style style) {
        Template templates = style.getTemplates();
        if (templates == null) {
            return style;
        }
        return style.toBuilder()
                .templates(templates.toBuilder()
                        .header(sanitizer.signImages(projectId, templates.getHeader()))
                        .menu(sanitizer.signImages(projectId, templates.getMenu()))
                        .footer(sanitizer.signImages(projectId, templates.getFooter()))
                        .pages(templates.getPages().stream()
                                .map(page -> page.toBuilder()
                                        .template(sanitizer.signImages(projectId, page.getTemplate()))
                                        .build())
                                .collect(ImmutableList.toImmutableList()))
                        .pageFooters(templates.getPageFooters().stream()
                                .map(pageFooter -> pageFooter.toBuilder()
                                        .template(sanitizer.signImages(projectId, pageFooter.getTemplate()))
                                        .build())
                                .collect(ImmutableList.toImmutableList()))
                        .build())
                .build();
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE})
    @Limit(requiredPermits = 10, challengeAfter = 15)
    @Override
    public ProjectAdminsInviteResult projectAdminsInviteAdmin(String projectId, String emailUntrimmed) {
        String email = emailUntrimmed.trim();
        sanitizer.email(email);
        String emailCanonical = AdminEmailIdentity.canonical(email);
        Account account = accountStore.getAccount(getExtendedPrincipal().flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt).get(), true).get();
        // May have just been removed, which the cached project of the role check doesn't know yet
        if (projectStore.getProject(projectId, false).filter(project -> project.isAdmin(account.getAccountId())).isEmpty()) {
            throw new ApiException(Response.Status.FORBIDDEN, "Only project admins can invite teammates");
        }
        Account projectAccount = projectStore.getProject(projectId, true)
                .map(Project::getAccountId)
                .flatMap(accountId -> accountStore.getAccount(accountId, true))
                .orElseThrow();

        if (projectStore.getProject(projectId, true)
                .stream()
                .map(Project::getModel)
                .flatMap(project -> Stream.concat(
                        Stream.of(project.getAccountId()),
                        project.getAdminsAccountIds().stream()))
                // Skip dangling admin ids whose account was deleted without scrubbing the
                // project back-reference; matches projectAdminsListAdmin's tolerant handling
                // and prevents a single stale id from 500ing every invite on the project.
                .flatMap(accountId -> accountStore.getAccount(accountId, true).stream())
                .map(Account::getEmail)
                .map(AdminEmailIdentity::canonical)
                .anyMatch(emailCanonical::equals)) {
            throw new ApiException(Response.Status.CONFLICT, "An admin with the same email already exists");
        }

        // Sending a pending invitation again does not add a teammate
        boolean isPending = projectStore.getInvitations(projectId).stream()
                .filter(Predicate.not(InvitationModel::isAccepted))
                .map(InvitationModel::getInvitedEmail)
                .map(AdminEmailIdentity::canonical)
                .anyMatch(emailCanonical::equals);
        if (!isPending) {
            try {
                planVerifyStore.verifyTeammateInviteMeetsPlanRestrictions(projectAccount.getPlanid(), projectAccount.getAccountId(), true);
            } catch (RequiresUpgradeException ex) {
                if (!billing.tryAutoUpgradePlan(projectAccount, ex.getRequiredPlanId())) {
                    throw ex;
                }
            }
        }

        InvitationModel invitation = projectStore.createInvitation(projectId, email, account.getName(), account.getAccountId());

        notificationService.onTeammateInvite(invitation);

        return new ProjectAdminsInviteResult(invitation.toInvitationAdmin());
    }

    /**
     * Dashboard and portal cookies are scoped to their own hosts, so an account holder opening their portal from the
     * dashboard would arrive anonymous. This mints a short-lived signed auto-login token for the account's own
     * moderator user, the same mechanism notification emails use, and returns the portal URL carrying it.
     */
    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 1)
    @Override
    public ProjectPortalLoginLink projectPortalLoginLinkAdmin(String projectId) {
        String accountId = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED, "Not logged in"));
        Account account = accountStore.getAccount(accountId, true)
                .orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED, "Account not found"));
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        UserModel user = userStore.accountCreateOrGet(projectId, account);
        String authToken = userStore.createToken(projectId, user.getUserId(), config.portalLoginLinkExpiry());
        String url = Application.getUrlScheme(configApp) + Project.getHostname(project.getVersionedConfigAdmin().getConfig(), configApp)
                + "/?" + AUTH_TOKEN_PARAM_NAME + "=" + URLEncoder.encode(authToken, StandardCharsets.UTF_8);
        return new ProjectPortalLoginLink(url);
    }

    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 1)
    @Override
    public ProjectAdminsListResult projectAdminsListAdmin(String projectId) {
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        ImmutableList<ProjectAdmin> admins = Stream.concat(Stream.of(project.getAccountId()), project.getModel().getAdminsAccountIds().stream())
                .map(accountId -> accountStore.getAccount(accountId, true))
                .filter(Optional::isPresent)
                .map(Optional::get)
                .map(account -> account.toProjectAdmin(getProjectAdminId(projectId, account.getAccountId()), account.getAccountId().equals(project.getAccountId())
                        ? ProjectAdmin.RoleEnum.OWNER : ProjectAdmin.RoleEnum.ADMIN))
                .collect(ImmutableList.toImmutableList());
        ImmutableList<InvitationAdmin> invitations = projectStore.getInvitations(projectId).stream()
                .filter(Predicate.not(ProjectStore.InvitationModel::isAccepted))
                .map(InvitationModel::toInvitationAdmin)
                .collect(ImmutableList.toImmutableList());
        return new ProjectAdminsListResult(admins, invitations);
    }

    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 10, challengeAfter = 15)
    @Override
    public void projectAdminsRemoveAdmin(String projectId, @Nullable String accountId, @Nullable String invitationId) {
        if (!Strings.isNullOrEmpty(accountId)) {
            Project project = projectStore.getProject(projectId, false)
                    .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
            String adminAccountId = Stream.concat(Stream.of(project.getAccountId()), project.getModel().getAdminsAccountIds().stream())
                    .filter(id -> getProjectAdminId(projectId, id).equals(accountId))
                    .findAny()
                    .orElse(accountId);
            if (adminAccountId.equals(project.getAccountId())) {
                throw new ApiException(Response.Status.BAD_REQUEST, "The project owner cannot be removed");
            }
            removeTeammate(projectId, adminAccountId);
        }
        if (!Strings.isNullOrEmpty(invitationId)) {
            projectStore.revokeInvitation(projectId, invitationId);
        }
    }

    /** Identifies an admin to the other admins, as an account id is also the license key of that account. */
    private String getProjectAdminId(String projectId, String accountId) {
        return serverSecret.mac("project-admin/" + projectId + "/" + accountId);
    }

    /** Ends all access a teammate has to the project, both through the dashboard and the portal. */
    public void removeTeammate(String projectId, String accountId) {
        projectStore.removeAdmin(projectId, accountId);
        revokeInvitations(projectId, accountId);
        // This is a critical time, if something happens here, there will be inconsistent state in ownership
        removePortalModerator(projectId, accountId);
        // Last, so that deleting the account again after a failure still finds this project
        accountStore.removeExternalProject(accountId, projectId);
    }

    /** Pending invitations sent to or by an account that lost access to the project would be a way back in. */
    public void revokeInvitations(String projectId, String accountId) {
        Optional<String> emailCanonicalOpt = accountStore.getAccount(accountId, false)
                .map(Account::getEmail)
                .map(AdminEmailIdentity::canonical);
        projectStore.getInvitations(projectId).stream()
                .filter(Predicate.not(InvitationModel::isAccepted))
                .filter(invitation -> accountId.equals(invitation.getInviterAccountId())
                        || emailCanonicalOpt.equals(Optional.of(AdminEmailIdentity.canonical(invitation.getInvitedEmail()))))
                .forEach(invitation -> {
                    try {
                        projectStore.revokeInvitation(projectId, invitation.getInvitationId());
                    } catch (ConditionalCheckFailedException ex) {
                        log.debug("Invitation {} already revoked", invitation.getInvitationId());
                    }
                });
    }

    /**
     * An account's auto-created portal user is a moderator; strip that and end its sessions and links, otherwise an
     * account that lost access to the project keeps moderating or reading a private project through the portal.
     */
    public void removePortalModerator(String projectId, String accountId) {
        Optional<UserModel> userOpt;
        try {
            userOpt = userStore.getUserByIdentifier(projectId, UserStore.IdentifierType.GUID, accountId);
        } catch (IllegalStateException ex) {
            // The user was deleted but its identifier was left behind, there is nobody to demote
            log.warn("No portal user behind identifier of account {} in project {}", accountId, projectId, ex);
            return;
        }
        userOpt.ifPresent(user -> {
            userStore.setFormerTeammate(user, accountId);
            if (user.getIsMod() == Boolean.TRUE) {
                userStore.updateUser(projectId, user.getUserId(), UserUpdateAdmin.builder().isMod(false).build());
            }
            userStore.revokeSessions(projectId, user.getUserId(), Optional.empty());
        });
    }

    /**
     * Undoes {@link #removePortalModerator} for an account that was given access to the project again, possibly after
     * signing up anew with the same email. Any other existing user is left as is: someone else may have created it
     * with an email they do not own and still be able to sign in to it.
     */
    public void restorePortalModerator(String projectId, Account account) {
        Optional<UserModel> userOpt;
        try {
            userOpt = userStore.getUserByIdentifier(projectId, UserStore.IdentifierType.GUID, account.getAccountId())
                    .or(() -> userStore.getUserByIdentifier(projectId, UserStore.IdentifierType.EMAIL, account.getEmail()));
        } catch (IllegalStateException ex) {
            log.warn("No portal user behind identifier of account {} in project {}", account.getAccountId(), projectId, ex);
            return;
        }
        userOpt.filter(user -> user.getIsMod() != Boolean.TRUE)
                .filter(user -> user.getFormerModGuid() != null && user.getFormerModGuid().equals(user.getSsoGuid()))
                .ifPresent(user -> {
                    // Links the user if it was found by email
                    userStore.accountCreateOrGet(projectId, account);
                    userStore.updateUser(projectId, user.getUserId(), UserUpdateAdmin.builder().isMod(true).build());
                });
    }

    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 1)
    @Override
    public ProjectWebhooksListResult projectWebhooksListAdmin(String projectId) {
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        ImmutableList<com.smotana.clearflask.api.model.WebhookListener> webhooks = project.getAllWebhookListeners().stream()
                .map(listener -> new com.smotana.clearflask.api.model.WebhookListener(
                        com.smotana.clearflask.api.model.WebhookListener.ResourceTypeEnum.valueOf(listener.getResourceType().name()),
                        listener.getEventType(),
                        listener.getUrl()))
                .collect(ImmutableList.toImmutableList());
        return new ProjectWebhooksListResult(webhooks);
    }

    @RolesAllowed({Role.ADMINISTRATOR_ACTIVE})
    @Limit(requiredPermits = 10, challengeAfter = 3)
    @Override
    public NewProjectResult projectCreateAdmin(ConfigAdmin configAdmin) {
        boolean isSuperAdmin = isSuperAdmin();

        String projectId = projectStore.genProjectId(configAdmin.getSlug());
        configAdmin = withSlackToken(configAdmin.toBuilder().projectId(projectId).build(), null);

        projectStore.validateConfig(configAdmin);
        sanitizer.subdomain(configAdmin.getSlug(), isSuperAdmin);
        Optional.ofNullable(Strings.emptyToNull(configAdmin.getDomain())).ifPresent(domain -> sanitizer.domain(domain, isSuperAdmin));
        validateOutboundUrls(Optional.empty(), configAdmin);
        validateBrowserUrls(Optional.empty(), configAdmin);
        Account account = getExtendedPrincipal()
                .flatMap(ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                .flatMap(accountId -> accountStore.getAccount(accountId, true))
                .get();

        boolean isUpgraded = false;
        try {
            planVerifyStore.verifyActionMeetsPlanRestrictions(account.getPlanid(), account.getAccountId(), PlanVerifyStore.Action.CREATE_PROJECT);
        } catch (RequiresUpgradeException ex) {
            if (!billing.tryAutoUpgradePlan(account, ex.getRequiredPlanId())) {
                throw ex;
            }
            isUpgraded = true;
        }

        try {
            planVerifyStore.verifyConfigMeetsPlanRestrictions(account.getPlanid(), account.getAccountId(), configAdmin);
        } catch (RequiresUpgradeException ex) {
            if (!billing.tryAutoUpgradePlan(account, ex.getRequiredPlanId())) {
                throw ex;
            }
            isUpgraded = true;
        }
        planVerifyStore.verifyConfigChangeMeetsRestrictions(isSuperAdmin, Optional.empty(), configAdmin);
        slackStore.validateConfig(Optional.empty(), configAdmin);

        Project project = projectStore.createProject(account.getAccountId(), projectId, new VersionedConfigAdmin(configAdmin, "new"));
        try {
            // Without its index, the first post would create one with guessed field types that searching fails on
            RetryerBuilder.<List<Void>>newBuilder()
                    .retryIfException()
                    .withStopStrategy(StopStrategies.stopAfterDelay(30, TimeUnit.SECONDS))
                    .withWaitStrategy(WaitStrategies.exponentialWait(50, 5, TimeUnit.SECONDS))
                    .build()
                    .call(() -> Futures.allAsList(
                                    commentStore.createIndex(projectId),
                                    userStore.createIndex(projectId),
                                    ideaStore.createIndex(projectId))
                            .get(1, TimeUnit.MINUTES));
            gitHubStore.setupConfigGitHubIntegration(
                    account.getAccountId(),
                    Optional.empty(),
                    configAdmin);
            gitLabStore.setupConfigGitLabIntegration(
                    account.getAccountId(),
                    Optional.empty(),
                    configAdmin);
            jiraStore.setupConfigJiraIntegration(
                    account.getAccountId(),
                    Optional.empty(),
                    configAdmin);
            // Last, also checks the limit again in case more than one project is created at the same time
            accountStore.addProject(account.getAccountId(), projectId, isUpgraded
                    ? Optional.empty()
                    : planVerifyStore.getProjectLimit(account.getPlanid(), account.getAccountId()));
        } catch (Exception ex) {
            undoCreateProject(project);
            if (ex instanceof ApiException) {
                throw (ApiException) ex;
            }
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Failed to create project, please try again or contact support", ex);
        }

        UserModel accountUser = userStore.accountCreateOrGet(projectId, account);
        UserStore.UserSession session = userStore.createSession(
                accountUser,
                Instant.now().plus(configUserResource.sessionExpiry()).getEpochSecond(),
                authCookie.isHostCookie(USER_AUTH_COOKIE_NAME_PREFIX + projectId));
        authCookie.setAuthCookie(request, response, USER_AUTH_COOKIE_NAME_PREFIX + projectId, session.getSessionId(), session.getTtlInEpochSec());

        return new NewProjectResult(
                projectId,
                toResponse(project.getVersionedConfigAdmin()),
                accountUser.toUserMeWithBalance(project.getIntercomEmailToIdentityFun(), sanitizer),
                browserPushService.getPublicKey().orElse(null));
    }

    /** Otherwise its slug would stay taken by a project nobody can see */
    private void undoCreateProject(Project project) {
        String projectId = project.getProjectId();
        removeIntegrations(project);
        bestEffortCleanup(projectId, "account reference", () -> accountStore.removeProject(project.getAccountId(), projectId));
        bestEffortCleanup(projectId, "indexes", () -> {
            userStore.deleteAllForProject(projectId);
            ideaStore.deleteAllForProject(projectId);
            commentStore.deleteAllForProject(projectId);
        });
        bestEffortCleanup(projectId, "project", () -> projectStore.deleteProject(projectId));
    }

    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 10, challengeAfter = 3)
    @Override
    public void projectDeleteAdmin(String projectId) {
        // Caller may be a teammate, the project needs to be removed from the owner's account
        projectDeleteAdminExtern(projectId);
    }

    @Extern
    private void projectDeleteAdminExtern(String projectId) {
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        Account owner = accountStore.getAccount(project.getAccountId(), true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project owner does not exist, please contact support"));
        projectDeleteAdmin(owner, projectId);
    }

    /**
     * Can be repeated if interrupted: the project and the owner's reference to it are what a retry depends on, so they
     * are removed last.
     *
     * @param account Project owner
     */
    public void projectDeleteAdmin(Account account, String projectId) {
        // Capture the teammate admins before the project is deleted so we can scrub their
        // back-references afterwards (mirror of deleteAccount's admins scrub).
        Optional<Project> projectOpt = projectStore.getProject(projectId, false);
        ImmutableSet<String> adminsAccountIds = projectOpt
                .map(project -> project.getModel().getAdminsAccountIds())
                .orElse(ImmutableSet.of());
        // Authorization to remove webhooks can only be looked up while the project still exists
        projectOpt.ifPresent(this::removeIntegrations);
        try {
            projectStore.markProjectDeleting(projectId);
            ListenableFuture<Void> userFuture = userStore.deleteAllForProject(projectId);
            ListenableFuture<Void> ideaFuture = ideaStore.deleteAllForProject(projectId);
            draftStore.deleteAllForProject(projectId);
            ListenableFuture<Void> commentFuture = commentStore.deleteAllForProject(projectId);
            voteStore.deleteAllForProject(projectId);
            try {
                contentStore.deleteAllForProject(projectId);
            } catch (Exception ex) {
                log.warn("Failed to delete uploaded content of project {}", projectId, ex);
            }
            bestEffortCleanup(projectId, "AI conversations", () -> llmHistoryStore.deleteForProject(projectId));
            bestEffortCleanup(projectId, "invitations", () -> projectStore.getInvitations(projectId)
                    .forEach(invitation -> projectStore.revokeInvitation(projectId, invitation.getInvitationId())));
            projectStore.deleteProject(projectId);
            ListenableFuture<Void> projectFuture = accountStore.removeProject(account.getAccountId(), projectId).getIndexingFuture();
            billing.recordUsage(Billing.UsageType.POST_DELETED, account.getAccountId(), projectId);
        } catch (Throwable th) {
            log.warn("Failed to delete project {}, potentially partially deleted", projectId, th);
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Failed to delete project, please try again or contact support", th);
        }
        // Best-effort: remove the now-deleted project from every teammate's external project list
        // so it doesn't leave a dangling externalProjectId. Non-fatal and tolerant of ids whose
        // account no longer exists (removeExternalProject requires the account to still exist).
        adminsAccountIds.forEach(adminAccountId -> {
            try {
                accountStore.getAccount(adminAccountId, false)
                        .ifPresent(admin -> accountStore.removeExternalProject(adminAccountId, projectId));
            } catch (Exception ex) {
                log.warn("Failed to scrub deleted project {} from admin {} external projects", projectId, adminAccountId, ex);
            }
        });
        projectOpt.map(project -> project.getVersionedConfigAdmin().getConfig().getDomain())
                .filter(domain -> !Strings.isNullOrEmpty(domain))
                .ifPresent(domain -> bestEffortCleanup(projectId, "certificate", () -> deleteCustomDomainCert(domain)));
    }

    private void removeIntegrations(Project project) {
        String projectId = project.getProjectId();
        ConfigAdmin projectConfig = project.getVersionedConfigAdmin().getConfig();
        ImmutableList.Builder<Callable<Object>> removals = ImmutableList.builder();
        project.getGitHubIntegration().ifPresent(gitHub -> removals.add(Executors.callable(() -> bestEffortCleanup(projectId, "GitHub integration",
                () -> gitHubStore.removeIntegrationWebhook(projectId, gitHub.getInstallationId(), gitHub.getRepositoryId())))));
        project.getGitLabIntegration().ifPresent(gitLab -> removals.add(Executors.callable(() -> bestEffortCleanup(projectId, "GitLab integration",
                () -> gitLabStore.removeIntegrationWebhook(
                        projectId,
                        gitLab.getGitlabInstanceUrl(),
                        gitLab.getProjectId())))));
        if (projectConfig.getJira() != null) {
            removals.add(Executors.callable(() -> bestEffortCleanup(projectId, "Jira integration", () -> jiraStore.removeIntegrationConfig(projectId))));
        }
        // Also removes what an earlier disconnect or an unfinished setup left behind
        removals.add(Executors.callable(() -> bestEffortCleanup(projectId, "Slack integration", () -> slackStore.removeIntegration(projectId))));
        try {
            // A slow third party must not block the deletion
            integrationRemovalExecutor.invokeAll(removals.build(), config.integrationRemovalTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void deleteCustomDomainCert(String domain) {
        // Our own domains share certificates between projects
        if (!domain.contains(".")
                || domain.equals(configApp.domain())
                || domain.endsWith("." + configApp.domain())
                || projectStore.getProjectBySlug(domain, false).isPresent()) {
            return;
        }
        certStore.deleteCert(domain);
        certStore.deleteKeypair(KeypairType.CERT, domain);
        certStore.deleteKeypair(KeypairType.ACCOUNT, domain);
    }

    private void bestEffortCleanup(String projectId, String what, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (Exception ex) {
            log.warn("Failed to clean up {} of deleted project {}", what, projectId, ex);
        }
    }

    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 100, challengeAfter = 1)
    @Override
    public StreamingOutput projectExportAdmin(
            String projectId,
            @Nullable Boolean includePosts,
            @Nullable Boolean includeUsers,
            @Nullable Boolean includeComments) {
        Project project = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
        String ownerAccountId = project.getAccountId();
        if (!exportLimit.isAvailable(ownerAccountId, config.exportMaxConcurrent())) {
            throw exportBusyException();
        }

        String fileName = getExportFileName(projectId, "data", "zip");
        response.setHeader("content-disposition", "attachment; filename=" + fileName);

        return (outputStream) -> {
            // Acquired only once streaming starts, otherwise it would never be released if the response is not written
            if (!exportLimit.tryAcquire(ownerAccountId, config.exportMaxConcurrent())) {
                throw exportBusyException();
            }
            RateLimiter limiter = RateLimiter.create(config.exportRateLimitPerSecond());
            Map<String, ContentUrl> images = new LinkedHashMap<>();
            try {
                ZipOutputStream zos = new ZipOutputStream(CsvUtil.limit(outputStream, config.exportMaxClientWait()));
                if (includePosts == Boolean.TRUE) {
                    zos.putNextEntry(new ZipEntry(getExportFileName(projectId, "posts", "csv")));
                    CSVPrinter csvPrinter = newCsvPrinter(zos, 
                            "ideaId",
                            "authorUserId",
                            "created",
                            "title",
                            "description",
                            "response",
                            "categoryId",
                            "statusId",
                            "tagIds",
                            "funded",
                            "fundersCount",
                            "fundGoal",
                            "voteValue",
                            "votersCount",
                            "expressionsValue",
                            "expressions",
                            "mergedToPostId",
                            "visibility",
                            "adminNotes",
                            "coverImg",
                            "linkedToPostIds",
                            "linkedGitHubUrl",
                            "responseAuthorUserId");
                    ideaStore.exportAllForProject(projectId, idea -> {
                        try {
                            csvPrinter.printRecord(
                                    idea.getIdeaId(),
                                    idea.getAuthorUserId(),
                                    idea.getCreated(),
                                    CsvUtil.escapeFormula(idea.getTitle()),
                                    CsvUtil.escapeFormula(exportImages(projectId, idea.getDescriptionSanitized(sanitizer), images)),
                                    CsvUtil.escapeFormula(exportImages(projectId, idea.getResponseSanitized(sanitizer), images)),
                                    idea.getCategoryId(),
                                    idea.getStatusId(),
                                    String.join(",", idea.getTagIds()),
                                    idea.getFunded(),
                                    idea.getFundersCount(),
                                    idea.getFundGoal(),
                                    idea.getVoteValue(),
                                    idea.getVotersCount(),
                                    idea.getExpressionsValue(),
                                    idea.getExpressions() == null ? null : CsvUtil.escapeFormula(idea.getExpressions().entrySet().stream()
                                            .map(entry -> entry.getKey() + "=" + entry.getValue())
                                            .collect(Collectors.joining(","))),
                                    idea.getMergedToPostId(),
                                    idea.getVisibility() == IdeaVisibility.PRIVATE ? "Private" : "Public",
                                    CsvUtil.escapeFormula(exportImages(projectId, idea.getAdminNotesSanitized(sanitizer), images)),
                                    CsvUtil.escapeFormula(exportCoverImg(projectId, idea.getCoverImg(), images)),
                                    String.join(",", idea.getLinkedToPostIds()),
                                    CsvUtil.escapeFormula(idea.getLinkedGitHubUrl()),
                                    idea.getResponseAuthorUserId());
                        } catch (IOException ex) {
                            throw new RuntimeException(ex);
                        }
                        limiter.acquire();
                    });
                    csvPrinter.flush();
                    zos.closeEntry();
                }
                if (includeUsers == Boolean.TRUE) {
                    zos.putNextEntry(new ZipEntry(getExportFileName(projectId, "users", "csv")));
                    CSVPrinter csvPrinter = newCsvPrinter(zos, 
                            "userId",
                            "ssoGuid",
                            "isMod",
                            "name",
                            "email",
                            "emailVerified",
                            "emailNotify",
                            "balance",
                            "created");
                    userStore.exportAllForProject(projectId, user -> {
                        try {
                            csvPrinter.printRecord(
                                    user.getUserId(),
                                    isAccountGuid(project, user) ? null : CsvUtil.escapeFormula(user.getSsoGuid()),
                                    user.getIsMod(),
                                    CsvUtil.escapeFormula(user.getName()),
                                    CsvUtil.escapeFormula(user.getEmail()),
                                    user.getEmailVerified(),
                                    user.isEmailNotify(),
                                    user.getBalance(),
                                    user.getCreated());
                        } catch (IOException ex) {
                            throw new RuntimeException(ex);
                        }
                        limiter.acquire();
                    });
                    csvPrinter.flush();
                    zos.closeEntry();
                }
                if (includeComments == Boolean.TRUE) {
                    zos.putNextEntry(new ZipEntry(getExportFileName(projectId, "comments", "csv")));
                    CSVPrinter csvPrinter = newCsvPrinter(zos, 
                            "ideaId",
                            "commentId",
                            "parentCommentId",
                            "authorUserId",
                            "created",
                            "edited",
                            "content",
                            "upvotes",
                            "downvotes");
                    commentStore.exportAllForProject(projectId, comment -> {
                        try {
                            csvPrinter.printRecord(
                                    comment.getIdeaId(),
                                    comment.getCommentId(),
                                    comment.getParentCommentIds().isEmpty()
                                            ? null
                                            : comment.getParentCommentIds().get(comment.getParentCommentIds().size() - 1),
                                    comment.getAuthorUserId(),
                                    comment.getCreated(),
                                    comment.getEdited(),
                                    CsvUtil.escapeFormula(exportImages(projectId, comment.getContentSanitized(sanitizer), images)),
                                    comment.getUpvotes(),
                                    comment.getDownvotes());
                        } catch (IOException ex) {
                            throw new RuntimeException(ex);
                        }
                        limiter.acquire();
                    });
                    csvPrinter.flush();
                    zos.closeEntry();
                }
                List<String> unreadableImages = new ArrayList<>();
                for (Map.Entry<String, ContentUrl> image : images.entrySet()) {
                    limiter.acquire();
                    Optional<InputStream> contentOpt;
                    try {
                        contentOpt = contentStore.read(image.getValue());
                    } catch (Exception ex) {
                        // Must not prevent everything else from being exported
                        if (LogUtil.rateLimitAllowLog("export-image-unreadable")) {
                            log.warn("Failed to read image {} for export of project {}", image.getValue().getKey(), projectId, ex);
                        }
                        unreadableImages.add(image.getKey());
                        continue;
                    }
                    if (contentOpt.isEmpty()) {
                        continue;
                    }
                    try (InputStream content = contentOpt.get()) {
                        zos.putNextEntry(new ZipEntry(image.getKey()));
                        content.transferTo(zos);
                        zos.closeEntry();
                    }
                }
                if (!unreadableImages.isEmpty()) {
                    zos.putNextEntry(new ZipEntry("images-not-exported.txt"));
                    zos.write(("These images could not be read, try to export again:\n"
                            + String.join("\n", unreadableImages) + "\n").getBytes(StandardCharsets.UTF_8));
                    zos.closeEntry();
                }
                // Only if everything was written, an incomplete file must not pass for a complete one
                zos.close();
            } catch (Throwable th) {
                request.setAttribute(ApiExceptionMapperFilter.ABORT_RESPONSE_ATTRIBUTE, true);
                throw th;
            } finally {
                exportLimit.release(ownerAccountId);
            }
        };
    }

    private static CSVPrinter newCsvPrinter(OutputStream out, String... header) throws IOException {
        Writer writer = new OutputStreamWriter(out, StandardCharsets.UTF_8);
        // Byte order mark, otherwise Excel assumes a legacy encoding
        writer.write('\uFEFF');
        return new CSVPrinter(writer, CSVFormat.DEFAULT.withHeader(header));
    }

    /** Links to images expire, refer to a copy of them in the exported file instead. */
    private String exportImages(String projectId, @Nullable String html, Map<String, ContentUrl> images) {
        return sanitizer.replaceImages(projectId, html, contentUrl -> exportImage(contentUrl, images));
    }

    private String exportCoverImg(String projectId, @Nullable String coverImg, Map<String, ContentUrl> images) {
        return Optional.ofNullable(Strings.emptyToNull(coverImg))
                .flatMap(contentStore::parseContentUrl)
                .filter(contentUrl -> projectId.equals(contentUrl.getProjectId()))
                .map(contentUrl -> exportImage(contentUrl, images))
                .orElse(coverImg);
    }

    private static String exportImage(ContentUrl contentUrl, Map<String, ContentUrl> images) {
        if (!contentUrl.isValidName()) {
            return contentUrl.getUrl();
        }
        String path = "images/" + contentUrl.getUserId().replace(':', '_') + "/" + contentUrl.getFileName();
        images.putIfAbsent(path, contentUrl);
        return path;
    }

    /** Portal users of current and former teammates are identified by their account id, see {@link #getProjectAdminId}. */
    private boolean isAccountGuid(Project project, UserModel user) {
        String ssoGuid = user.getSsoGuid();
        if (Strings.isNullOrEmpty(ssoGuid)) {
            return false;
        }
        return project.isAdmin(ssoGuid)
                || ssoGuid.equals(user.getFormerAccountId())
                // Lost access before the account was recorded, the guid may also come from the project's own SSO
                || ((user.getIsMod() == Boolean.TRUE || ssoGuid.equals(user.getFormerModGuid()))
                && accountStore.getAccount(ssoGuid, true).isPresent());
    }

    private static ApiException exportBusyException() {
        return new ApiException(Response.Status.TOO_MANY_REQUESTS, "Another export is in progress, please try again later");
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE})
    @Limit(requiredPermits = 100, challengeAfter = 10)
    @Override
    public ImportResponse projectImportPostAdmin(String projectId,
            String categoryId,
            String authorUserId,
            Long indexTitle,
            InputStream body,
            @Nullable Boolean firstRowIsHeader,
            @Nullable Long indexDescription,
            @Nullable Long indexStatusId,
            @Nullable Long indexStatusName,
            @Nullable Long indexTagIds,
            @Nullable Long indexTagNames,
            @Nullable Long indexVoteValue,
            @Nullable Long indexDateTime,
            @Nullable Long tzOffInMin) {
        RateLimiter limiter = RateLimiter.create(config.importRateLimitPerSecond());

        Optional<UserModel> authorOpt = userStore.getUser(projectId, authorUserId);
        if (!authorOpt.isPresent()) {
            return new ImportResponse("Author not found", true);
        }

        Optional<Project> projectOpt = projectStore.getProject(projectId, false);
        if (!projectOpt.isPresent()) {
            return new ImportResponse("Project not found", true);
        }

        Optional<Category> categoryOpt = projectOpt.get().getCategory(categoryId);
        if (!categoryOpt.isPresent()) {
            return new ImportResponse("Category not found", true);
        }

        CSVFormat format = CSVFormat.DEFAULT;
        if (firstRowIsHeader == Boolean.TRUE) {
            format = format.withFirstRecordAsHeader();
        }

        ImmutableSet<String> allStatusIds = categoryOpt.get().getWorkflow().getStatuses().stream()
                .map(IdeaStatus::getStatusId)
                .collect(ImmutableSet.toImmutableSet());
        ImmutableSetMultimap<String, String> statusNameToIds = categoryOpt.get().getWorkflow().getStatuses().stream().collect(ImmutableSetMultimap
                .toImmutableSetMultimap(status -> status.getName().trim(), IdeaStatus::getStatusId));
        Optional<String> entryStatusIdOpt = projectOpt.get().getEntryStatusId(categoryId);

        ImmutableSet<String> allTagIds = categoryOpt.get().getTagging().getTags().stream()
                .map(Tag::getTagId)
                .collect(ImmutableSet.toImmutableSet());
        ImmutableSetMultimap<String, String> tagNameToIds = categoryOpt.get().getTagging().getTags().stream().collect(ImmutableSetMultimap
                .toImmutableSetMultimap(tag -> tag.getName().trim(), Tag::getTagId));

        AtomicLong counter = new AtomicLong(0);
        AtomicReference<DateTimeFormatter> lastDateTimeFormatter = new AtomicReference<>();
        String ownerAccountId = projectOpt.get().getAccountId();
        if (!importLimit.tryAcquire(ownerAccountId, config.importMaxConcurrent())) {
            throw new ApiException(Response.Status.TOO_MANY_REQUESTS, "Another import is in progress, please try again later");
        }
        try (CSVParser csvFileParser = CSVParser.parse(new BOMInputStream(CsvUtil.limit(body, config.importMaxBytes(), config.importMaxCells(), config.importMaxClientWait())), Charsets.UTF_8, format)) {
            ideaStore.createIdeas(projectId, StreamSupport.stream(csvFileParser.spliterator(), false).map(record -> {
                limiter.acquire();
                long row = counter.incrementAndGet();
                if (row > config.importMaxRows()) {
                    throw new ApiException(Response.Status.BAD_REQUEST, "File has too many rows, please split it into files of at most " + config.importMaxRows() + " rows");
                }

                String title = CsvUtil.unescapeFormula(record.get(indexTitle.intValue()));
                Optional<String> descriptionOpt = Optional.ofNullable(indexDescription).map(Long::intValue).map(record::get)
                        .map(CsvUtil::unescapeFormula);
                try {
                    sanitizer.postTitle(title);
                    descriptionOpt.ifPresent(sanitizer::content);
                } catch (ApiException ex) {
                    throw new ApiException(ex.getStatus(), "Row " + row + ": " + ex.getUserFacingMessageOpt().orElse("Invalid"), ex);
                }

                Optional<String> statusIdOpt = getImportCell(record, indexStatusId);
                if (statusIdOpt.isPresent() && !allStatusIds.contains(statusIdOpt.get())) {
                    throw new ApiException(Response.Status.BAD_REQUEST, "Status with ID not found: " + statusIdOpt.get());
                }
                if (!statusIdOpt.isPresent()) {
                    statusIdOpt = getImportCell(record, indexStatusName)
                            .map(statusName -> getImportIdByName("Status", statusNameToIds, statusName));
                }

                ImmutableSet<String> tagIds = getImportCell(record, indexTagIds).stream()
                        .map(tagIdsStr -> tagIdsStr.startsWith("[") && tagIdsStr.endsWith("]")
                                ? tagIdsStr.substring(1, tagIdsStr.length() - 1) : tagIdsStr)
                        .flatMap(IMPORT_LIST_SPLITTER::splitToStream)
                        .collect(ImmutableSet.toImmutableSet());
                for (String tagId : tagIds) {
                    if (!allTagIds.contains(tagId)) {
                        throw new ApiException(Response.Status.BAD_REQUEST, "Tag with ID not found: " + tagId);
                    }
                }
                if (tagIds.isEmpty()) {
                    tagIds = getImportCell(record, indexTagNames).stream()
                            .flatMap(IMPORT_LIST_SPLITTER::splitToStream)
                            .map(tagName -> getImportIdByName("Tag", tagNameToIds, tagName))
                            .collect(ImmutableSet.toImmutableSet());
                }

                Optional<Long> voteValueOpt = getImportCell(record, indexVoteValue)
                        .map(voteValueStr -> Optional.ofNullable(Longs.tryParse(voteValueStr))
                                .orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST, "Vote value is not a whole number: " + voteValueStr)));

                Optional<Instant> createdOpt = getImportCell(record, indexDateTime)
                        .map(dateTimeStr -> {
                            // As exported, contains its own time zone
                            if (dateTimeStr.contains("T")) {
                                try {
                                    return Instant.parse(dateTimeStr);
                                } catch (DateTimeParseException ex) {
                                    // Try the other formats
                                }
                            }
                            if (lastDateTimeFormatter.get() != null) {
                                try {
                                    return dateUtil.parse(dateTimeStr, lastDateTimeFormatter.get())
                                            .plus(tzOffInMin == null ? 0L : tzOffInMin, ChronoUnit.MINUTES);
                                } catch (Exception ex) {
                                    // Failed to parse using last format, continue to find new one
                                }
                            }
                            DateTimeFormatter dateTimeFormatter = dateUtil.determineDateFormat(dateTimeStr)
                                    .orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST, "Cannot parse date/time: " + dateTimeStr));
                            lastDateTimeFormatter.set(dateTimeFormatter);
                            try {
                                return dateUtil.parse(dateTimeStr, dateTimeFormatter)
                                        .plus(tzOffInMin == null ? 0L : tzOffInMin, ChronoUnit.MINUTES);
                            } catch (ParseException | DateTimeException ex) {
                                throw new ApiException(Response.Status.BAD_REQUEST, "Cannot parse date/time " + dateTimeStr + " usig format " + dateTimeFormatter, ex);
                            }
                        });

                return new IdeaModel(
                        projectId,
                        ideaStore.genIdeaId(title),
                        authorOpt.get().getUserId(),
                        authorOpt.get().getName(),
                        authorOpt.get().getIsMod(),
                        authorOpt.get().getPic(),
                        authorOpt.get().getPicUrl(),
                        createdOpt.orElseGet(Instant::now),
                        title,
                        descriptionOpt
                                .map(desc -> sanitizer.richHtmlToStore(desc, "idea", "import", projectId, true))
                                .orElse(null),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        categoryId,
                        statusIdOpt.or(() -> entryStatusIdOpt).orElse(null),
                        tagIds,
                        0L,
                        0L,
                        null,
                        null,
                        null,
                        voteValueOpt.orElse(null),
                        voteValueOpt.map(Math::abs).orElse(null),
                        null,
                        ImmutableMap.of(),
                        null,
                        ImmutableSet.of(),
                        ImmutableSet.of(),
                        null,
                        null,
                        ImmutableSet.of(),
                        null,
                        null,
                        null,
                        null,  // visibility
                        null, // adminNotes
                        null); // externalUrl
            }).collect(Collectors.toList())).get();
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("Failed to import CSV", ex);
            return new ImportResponse("Failed to import CSV", true);
        } finally {
            importLimit.release(ownerAccountId);
        }

        return new ImportResponse("Successfully imported " + counter.get() + " item(s)", null);
    }

    /** Empty if the column is not mapped or the cell is blank */
    private static Optional<String> getImportCell(CSVRecord record, @Nullable Long index) {
        return Optional.ofNullable(index)
                .filter(i -> i < record.size())
                .map(i -> record.get(i.intValue()).trim())
                .filter(cell -> !cell.isEmpty());
    }

    private static String getImportIdByName(String type, ImmutableSetMultimap<String, String> nameToIds, String name) {
        ImmutableSet<String> ids = nameToIds.get(name);
        if (ids.isEmpty()) {
            throw new ApiException(Response.Status.BAD_REQUEST, type + " with name not found: " + name);
        }
        if (ids.size() > 1) {
            throw new ApiException(Response.Status.BAD_REQUEST, type + " name '" + name + "' is used more than once, rename one of them or map IDs instead");
        }
        return ids.iterator().next();
    }

    private String getExportFileName(String projectId, String type, String extension) {
        return projectId + "-" + type + "-" + DateTime.now().toString("yyyy-MM-dd-HH-mm-ss") + "." + extension;
    }

    /**
     * One-off method to clean up projects on blocked accounts.
     */
    @Extern
    private void deleteProjectsForBlockedAccounts(boolean dryRun) {
        accountStore.listAllAccounts(account -> {
            if (!SubscriptionStatus.BLOCKED.equals(account.getStatus())) {
                return;
            }
            for (String projectId : account.getProjectIds()) {
                if (dryRun) {
                    log.info("Running in dry-run: would have deleted project for blocked account id {}, projectId {}",
                            account.getAccountId(), projectId);
                } else {
                    log.info("Deleting project for blocked account id {}, projectId {}",
                            account.getAccountId(), projectId);
                    projectDeleteAdmin(account, projectId);
                }
            }
        });
    }

    @Extern
    private void createIndexes(boolean createElasticSearch, boolean createMysql) throws Exception {
        if (createMysql) {
            injector.getInstance(DefaultMysqlProvider.class).createDatabase();
            injector.getInstance(DynamoElasticAccountStore.class).createIndexMysql();
            injector.getInstance(DynamoElasticUserStore.class).createIndexMysql();
            injector.getInstance(DynamoElasticIdeaStore.class).createIndexMysql();
            injector.getInstance(DynamoElasticCommentStore.class).createIndexMysql();
        }
        if (createElasticSearch) {
            injector.getInstance(DefaultElasticSearchProvider.class).putScripts();
            injector.getInstance(DynamoElasticAccountStore.class).createIndexElasticSearch();
            DynamoElasticUserStore dynamoElasticUserStore = injector.getInstance(DynamoElasticUserStore.class);
            DynamoElasticIdeaStore dynamoElasticIdeaStore = injector.getInstance(DynamoElasticIdeaStore.class);
            DynamoElasticCommentStore dynamoElasticCommentStore = injector.getInstance(DynamoElasticCommentStore.class);
            projectStore.listAllProjects(project -> {
                try {
                    dynamoElasticUserStore.createIndexElasticSearch(project.getProjectId());
                    dynamoElasticIdeaStore.createIndexElasticSearch(project.getProjectId());
                    dynamoElasticCommentStore.createIndexElasticSearch(project.getProjectId());
                } catch (Exception ex) {
                    throw new RuntimeException(ex);
                }
            });
        }
    }

    @Extern
    private void reindexProjects(boolean deleteExistingIndices, boolean repopulateElasticSearch, boolean repopulateMysql) throws Exception {
        projectStore.listAllProjects(project -> {
            try {
                reindexProject(project.getProjectId(), deleteExistingIndices, repopulateElasticSearch, repopulateMysql);
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Extern
    private void reindexProjectWithDefaultSource(String projectId, boolean deleteExistingIndices) throws Exception {
        SearchEngine searchEngine = projectStore.getSearchEngineForProject(projectId);
        reindexProject(projectId,
                deleteExistingIndices,
                searchEngine.isWriteElastic(),
                searchEngine.isWriteMysql());
    }

    @Extern
    private void reindexProject(String projectId, boolean deleteExistingIndices, boolean repopulateElasticSearch, boolean repopulateMysql) throws Exception {
        checkArgument(projectStore.getProject(projectId, false).isPresent(), "Project id does not exist: " + projectId);
        userStore.repopulateIndex(projectId, deleteExistingIndices, repopulateElasticSearch, repopulateMysql);
        ideaStore.repopulateIndex(projectId, deleteExistingIndices, repopulateElasticSearch, repopulateMysql);
        commentStore.repopulateIndex(projectId, deleteExistingIndices, repopulateElasticSearch, repopulateMysql);
    }

    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 5, challengeAfter = 10)
    @Override
    public SlackChannelsResponse slackGetChannelsAdmin(String projectId) {
        Optional<Project> projectOpt = projectStore.getProject(projectId, false);
        if (!projectOpt.isPresent()) {
            throw new ApiException(Response.Status.NOT_FOUND, "Project not found");
        }

        List<SlackStore.SlackChannel> channels = slackStore.getAvailableChannels(projectId);

        List<com.smotana.clearflask.api.model.SlackChannel2> apiChannels = channels.stream()
                .map(ch -> com.smotana.clearflask.api.model.SlackChannel2.builder()
                        .channelId(ch.getChannelId())
                        .channelName(ch.getChannelName())
                        .isPrivate(ch.isPrivate())
                        .isMember(ch.isMember())
                        .build())
                .collect(Collectors.toList());

        return SlackChannelsResponse.builder()
                .channels(apiChannels)
                .build();
    }

    /**
     * URLs in project config that the server itself will request later (the authorize URL is only ever visited by
     * the browser), and paths evaluated on their responses. Checked on save so admins get immediate feedback; the
     * request path enforces the same policy again at connection time.
     * <p>
     * Only providers that are new or whose URLs changed are checked. Configs saved before this validation existed
     * may hold providers that would not pass it (half-filled custom providers, placeholder URLs); failing every
     * unrelated settings save until those are cleaned up would lock admins out of their own settings. Empty URLs are
     * skipped for the same reason: a provider is commonly saved before all of its fields are filled in.
     */
    @VisibleForTesting
    void validateOutboundUrls(Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin) {
        ImmutableSet<NotificationMethodsOauth> previousOauths = configPrevious
                .map(ProjectResource::getOauthProviders)
                .orElse(ImmutableSet.of());
        for (NotificationMethodsOauth oauth : getOauthProviders(configAdmin)) {
            if (previousOauths.stream().noneMatch(previous -> sameJsonPaths(previous, oauth))) {
                validateJsonPathIfPresent(oauth.getGuidJsonPath(), "OAuth GUID path");
                validateJsonPathIfPresent(oauth.getNameJsonPath(), "OAuth name path");
                validateJsonPathIfPresent(oauth.getEmailJsonPath(), "OAuth email path");
            }
            if (previousOauths.stream().anyMatch(previous -> sameOutboundUrls(previous, oauth))) {
                continue;
            }
            validateOutboundUrlIfPresent(oauth.getTokenUrl(), "OAuth token URL");
            validateOutboundUrlIfPresent(oauth.getUserProfileUrl(), "OAuth user profile URL");
            validateOutboundUrlIfPresent(oauth.getEmailUrl(), "OAuth email URL");
        }
    }

    private void validateOutboundUrlIfPresent(String url, String what) {
        if (!Strings.isNullOrEmpty(url)) {
            outboundUrlGuard.validate(url, what);
        }
    }

    private void validateJsonPathIfPresent(String jsonPath, String what) {
        if (!Strings.isNullOrEmpty(jsonPath) && !JsonPathUtil.isSupported(jsonPath)) {
            throw new ApiException(Response.Status.BAD_REQUEST, what + " is not supported, use only property names, indexes and simple comparisons");
        }
    }

    private static boolean sameJsonPaths(NotificationMethodsOauth a, NotificationMethodsOauth b) {
        return Objects.equals(a.getGuidJsonPath(), b.getGuidJsonPath())
                && Objects.equals(a.getNameJsonPath(), b.getNameJsonPath())
                && Objects.equals(a.getEmailJsonPath(), b.getEmailJsonPath());
    }

    private static boolean sameOutboundUrls(NotificationMethodsOauth a, NotificationMethodsOauth b) {
        return Objects.equals(a.getTokenUrl(), b.getTokenUrl())
                && Objects.equals(a.getUserProfileUrl(), b.getUserProfileUrl())
                && Objects.equals(a.getEmailUrl(), b.getEmailUrl());
    }

    /**
     * URLs in project config that are only ever visited by the browser. Unlike {@link #validateOutboundUrls}, these may
     * be internal hosts, relative, without a scheme or contain placeholders such as &lt;return_uri&gt;, so only the
     * scheme is checked and the URL is not otherwise parsed. Unchanged URLs are skipped for the same reasons as above.
     */
    static void validateBrowserUrls(Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin) {
        ImmutableSetMultimap<BrowserUrlType, String> previousUrls = configPrevious
                .map(ProjectResource::getBrowserUrls)
                .orElse(ImmutableSetMultimap.of());
        getBrowserUrls(configAdmin).forEach((type, url) -> {
            if (!previousUrls.containsEntry(type, url) && !type.isAllowed(url)) {
                throw new ApiException(Response.Status.BAD_REQUEST, type.description + " must start with https:// or http://");
            }
        });
    }

    private static ImmutableSetMultimap<BrowserUrlType, String> getBrowserUrls(ConfigAdmin configAdmin) {
        ImmutableSetMultimap.Builder<BrowserUrlType, String> urls = ImmutableSetMultimap.builder();
        Optional.ofNullable(configAdmin.getWebsite())
                .ifPresent(url -> urls.put(BrowserUrlType.WEBSITE, url));
        Optional.ofNullable(configAdmin.getLayout())
                .map(Layout::getPages)
                .stream().flatMap(Collection::stream)
                .flatMap(page -> Optional.ofNullable(page.getLanding()).map(LayoutLanding::getLinks).stream())
                .flatMap(Collection::stream)
                .map(LandingLink::getUrl)
                .filter(Objects::nonNull)
                .forEach(url -> urls.put(BrowserUrlType.LANDING_LINK, url));
        Optional<Users> users = Optional.ofNullable(configAdmin.getUsers());
        users.map(Users::getCredits)
                .map(Credits::getCreditPurchase)
                .map(CreditsCreditPurchase::getRedirectUrl)
                .ifPresent(url -> urls.put(BrowserUrlType.CREDIT_PURCHASE, url));
        users.map(Users::getOnboarding)
                .map(Onboarding::getTerms)
                .map(CustomTerms::getDocuments)
                .stream().flatMap(Collection::stream)
                .map(CustomTermsDocuments::getLink)
                .filter(Objects::nonNull)
                .forEach(url -> urls.put(BrowserUrlType.TERMS, url));
        users.map(Users::getOnboarding)
                .map(Onboarding::getNotificationMethods)
                .map(NotificationMethods::getSso)
                .map(SsoSignup::getRedirectUrl)
                .ifPresent(url -> urls.put(BrowserUrlType.SSO_REDIRECT, url));
        getOauthProviders(configAdmin).stream()
                .map(NotificationMethodsOauth::getAuthorizeUrl)
                .filter(Objects::nonNull)
                .forEach(url -> urls.put(BrowserUrlType.OAUTH_AUTHORIZE, url));
        return urls.build();
    }

    /** If changed, also change in safeUrl.ts */
    private enum BrowserUrlType {
        WEBSITE("Website"),
        LANDING_LINK("Landing page link", "http", "https", "mailto", "tel"),
        CREDIT_PURCHASE("Credit purchase link", "http", "https", "mailto", "tel"),
        TERMS("Terms document link", "http", "https", "mailto", "tel"),
        SSO_REDIRECT("SSO redirect URL", "http", "https"),
        OAUTH_AUTHORIZE("OAuth authorize URL", "http", "https");

        private static final Pattern SCHEME = Pattern.compile("^([a-zA-Z][a-zA-Z0-9+.-]*):");
        private static final ImmutableSet<String> SCRIPT_SCHEMES = ImmutableSet.of("javascript", "data", "vbscript");

        private final String description;
        private final ImmutableSet<String> allowedSchemes;

        BrowserUrlType(String description, String... allowedSchemes) {
            this.description = description;
            this.allowedSchemes = ImmutableSet.copyOf(allowedSchemes);
        }

        boolean isAllowed(String url) {
            // Browsers ignore leading control characters and spaces as well as tabs and newlines anywhere
            Matcher matcher = SCHEME.matcher(url
                    .replaceAll("[\\t\\r\\n]", "")
                    .replaceAll("^[\\x00-\\x20]+", ""));
            if (!matcher.find()) {
                return true;
            }
            String scheme = matcher.group(1).toLowerCase(Locale.ROOT);
            // Website is commonly entered without a scheme, where a host with a port looks just like one
            return this == WEBSITE
                    ? !SCRIPT_SCHEMES.contains(scheme)
                    : allowedSchemes.contains(scheme);
        }
    }

    private static ImmutableSet<NotificationMethodsOauth> getOauthProviders(ConfigAdmin configAdmin) {
        if (configAdmin.getUsers() == null
                || configAdmin.getUsers().getOnboarding() == null
                || configAdmin.getUsers().getOnboarding().getNotificationMethods() == null
                || configAdmin.getUsers().getOnboarding().getNotificationMethods().getOauth() == null) {
            return ImmutableSet.of();
        }
        return ImmutableSet.copyOf(configAdmin.getUsers().getOnboarding().getNotificationMethods().getOauth());
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(ProjectResource.class);
                install(ConfigSystem.configModule(Config.class));
                Multibinder.newSetBinder(binder(), Object.class, Names.named(Application.RESOURCE_NAME)).addBinding()
                        .to(ProjectResource.class);
            }
        };
    }
}
