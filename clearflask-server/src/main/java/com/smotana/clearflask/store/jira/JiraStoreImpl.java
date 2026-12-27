// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.jira;

import com.amazonaws.services.dynamodbv2.AmazonDynamoDB;
import com.amazonaws.services.dynamodbv2.document.DynamoDB;
import com.amazonaws.services.dynamodbv2.document.RangeKeyCondition;
import com.amazonaws.services.dynamodbv2.document.spec.GetItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.PutItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.QuerySpec;
import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.google.common.base.Charsets;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.hash.Hashing;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.Striped;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.gson.Gson;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.AvailableJiraProject;
import com.smotana.clearflask.api.model.AvailableJiraProjects;
import com.smotana.clearflask.api.model.CommentUpdate;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.IdeaStatus;
import com.smotana.clearflask.api.model.IdeaUpdate;
import com.smotana.clearflask.api.model.IdeaUpdateAdmin;
import com.smotana.clearflask.api.model.IdeaVisibility;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.CommentStore.CommentAndIndexingFuture;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaAndIndexingFuture;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ImportedIdeaDefaults;
import com.smotana.clearflask.store.JiraStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraApiClient;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraClient;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraComment;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraForbiddenException;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraIssue;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraIssueType;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraItemInfo;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraProject;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraCloudInstance;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraRejectedException;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraTransition;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraUnauthorizedException;
import com.smotana.clearflask.store.jira.JiraClientProvider.OAuthTokens;
import com.smotana.clearflask.store.jira.JiraClientProvider.CreateIssueRequest;
import com.smotana.clearflask.store.jira.JiraClientProvider.UpdateIssueRequest;
import com.smotana.clearflask.store.jira.JiraClientProvider.RegisterWebhookRequest;
import com.smotana.clearflask.util.Extern;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.resource.JiraResource;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import javax.ws.rs.core.Response;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.StreamSupport;

import static com.smotana.clearflask.store.jira.JiraClientProvider.WEBHOOK_LIFETIME;
import static com.smotana.clearflask.store.mysql.DefaultMysqlProvider.ID_MAX_LENGTH;


@Slf4j
@Singleton
public class JiraStoreImpl extends ManagedService implements JiraStore {

    public static final String USER_GUID_JIRA_PREFIX = "jira-";
    private static final Pattern JIRA_IDEA_ID_PATTERN = Pattern.compile("^jira-([A-Z][A-Z0-9_]*-\\d+)-(.+)$");
    private static final ImmutableSet<String> JIRA_PROJECT_TYPES_WITHOUT_INTERNAL_COMMENTS = ImmutableSet.of("software", "business");
    private static final int ITEM_INFO_MAX_ATTEMPTS = 3;
    private static final Duration ITEM_INFO_RETRY_DELAY = Duration.ofMillis(300L);
    private static final Pattern JIRA_COMMENT_ID_PATTERN = Pattern.compile("^jira-(\\d+)-(.+)$");

    private static final Duration WEBHOOK_RENEW_BEFORE_EXPIRY = Duration.ofDays(15);
    private static final Duration WEBHOOK_RENEW_INTERVAL = Duration.ofDays(1);
    private static final long ACCESS_TOKEN_REFRESH_BEFORE_EXPIRY_SEC = 300;
    private static final int REFRESHED_ELSEWHERE_MAX_ATTEMPTS = 4;
    private static final Duration REFRESHED_ELSEWHERE_RETRY_DELAY = Duration.ofMillis(500L);

    public interface Config {
        @DefaultValue("true")
        boolean enabled();

        /**
         * How long to keep an authorization since it was last given or refreshed. Atlassian drops refresh tokens that
         * were not used for this long.
         */
        @DefaultValue("P90D")
        Duration authExpiry();

        @DefaultValue("")
        String webhookSecret();
    }

    @Inject
    private Config config;
    @Inject
    private JiraClientProviderImpl.Config configJiraClient;
    @Inject
    private Application.Config configApp;
    @Inject
    private JiraResource.Config configJiraResource;
    @Inject
    private Gson gson;
    @Inject
    private JiraClientProvider jiraClientProvider;
    @Inject
    private AdfQuillConverter adfQuillConverter;
    @Inject
    private AmazonDynamoDB dynamo;
    @Inject
    private DynamoDB dynamoDoc;
    @Inject
    private SingleTable singleTable;
    @Inject
    private IdeaStore ideaStore;
    @Inject
    private CommentStore commentStore;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private UserStore userStore;
    @Inject
    private Billing billing;
    @Inject
    private NotificationService notificationService;

    private TableSchema<JiraAuthorization> jiraAuthorizationSchema;
    private TableSchema<JiraWebhook> jiraWebhookSchema;
    private ListeningExecutorService executor;
    private ScheduledExecutorService renewExecutor;
    private final Striped<Lock> refreshLocks = Striped.lock(32);

    @Override
    protected void serviceStart() throws Exception {
        jiraAuthorizationSchema = singleTable.parseTableSchema(JiraAuthorization.class);
        jiraWebhookSchema = singleTable.parseTableSchema(JiraWebhook.class);

        // Pool only grows past its core size once the queue is full, so the core size is the limit
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                20, 20, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                new ThreadFactoryBuilder().setNameFormat("JiraStoreImpl-worker-%d").build());
        pool.allowCoreThreadTimeOut(true);
        executor = MoreExecutors.listeningDecorator(pool);

        if (config.enabled()) {
            renewExecutor = Executors.newSingleThreadScheduledExecutor(
                    new ThreadFactoryBuilder().setNameFormat("JiraStoreImpl-renew-%d").build());
            // Spread out, as every server does this
            renewExecutor.scheduleWithFixedDelay(this::renewWebhooksSafely,
                    ThreadLocalRandom.current().nextLong(Duration.ofMinutes(5L).getSeconds(), Duration.ofHours(1L).getSeconds()),
                    WEBHOOK_RENEW_INTERVAL.getSeconds(), TimeUnit.SECONDS);
        }
    }

    @Override
    protected void serviceStop() throws Exception {
        if (renewExecutor != null) {
            renewExecutor.shutdownNow();
        }
        executor.shutdownNow();
        executor.awaitTermination(30, TimeUnit.SECONDS);
    }

    @Extern
    @Override
    public AvailableJiraProjects getProjectsForUser(String accountId, String code) {
        if (!config.enabled()) {
            log.debug("Jira integration not enabled, skipping");
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "Jira integration is disabled");
        }

        log.info("Attempting to exchange Jira OAuth code for account {}", accountId);

        try {
            String redirectUri = Application.getUrlScheme(configApp) + configApp.domain() + "/dashboard/settings/project/jira";
            OAuthTokens tokens = jiraClientProvider.exchangeAuthorizationCode(code, redirectUri);

            log.info("Successfully exchanged Jira OAuth code for account {}: hasRefreshToken={}",
                    accountId, tokens.getRefreshToken() != null);

            ImmutableList<JiraCloudInstance> instances = jiraClientProvider.getAccessibleResources(tokens.getAccessToken());

            ImmutableList.Builder<AvailableJiraProject> availableProjectsBuilder = ImmutableList.builder();

            for (JiraCloudInstance instance : instances) {
                // Store authorization for this cloud instance
                storeAuthorization(accountId, instance.getId(), tokens);

                // Get projects for this instance
                JiraClient client = jiraClientProvider.getClient(instance.getId(), tokens.getAccessToken());
                try {
                    ImmutableList<JiraProject> projects = client.getApiClient().getProjects();
                    log.info("Fetched {} projects from Jira cloud instance {} ({})",
                            projects.size(), instance.getId(), instance.getName());
                    for (JiraProject project : projects) {
                        availableProjectsBuilder.add(AvailableJiraProject.builder()
                                .cloudId(instance.getId())
                                .cloudName(instance.getName())
                                .cloudUrl(instance.getUrl())
                                .projectId(project.getId())
                                .projectKey(project.getKey())
                                .projectName(project.getName())
                                .build());
                    }
                } catch (IOException e) {
                    log.error("Failed to fetch projects for Jira cloud instance {} ({}): {}",
                            instance.getId(), instance.getName(), e.getMessage(), e);
                }
            }

            ImmutableList<AvailableJiraProject> allProjects = availableProjectsBuilder.build();
            log.info("Successfully fetched {} total Jira projects for account {} across {} cloud instances",
                    allProjects.size(), accountId, instances.size());

            return AvailableJiraProjects.builder()
                    .projects(allProjects)
                    .build();
        } catch (IOException e) {
            log.error("IOException during Jira OAuth token exchange for account {}: {}", accountId, e.getMessage(), e);
            throw new ApiException(Response.Status.BAD_REQUEST, "Failed to authenticate with Jira: " + e.getMessage(), e);
        }
    }

    @Extern
    @Override
    public com.smotana.clearflask.api.model.JiraIssueTypesResponse getIssueTypesForProject(String accountId, String cloudId, String projectKey) {
        if (!config.enabled()) {
            log.debug("Jira integration not enabled, skipping");
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "Jira integration is disabled");
        }

        try {
            ImmutableList<JiraIssueType> issueTypes = callAuthorized(accountId, cloudId, client -> client.getApiClient().getIssueTypes(projectKey))
                    .orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED, "Jira needs to be authorized again"));

            java.util.List<com.smotana.clearflask.api.model.JiraIssueTypeInfo> issueTypeInfoList = issueTypes.stream()
                    .map(it -> com.smotana.clearflask.api.model.JiraIssueTypeInfo.builder()
                            .id(it.getId())
                            .name(it.getName())
                            .description(it.getDescription())
                            .iconUrl(it.getIconUrl())
                            .build())
                    .collect(Collectors.toList());

            return com.smotana.clearflask.api.model.JiraIssueTypesResponse.builder()
                    .issueTypes(issueTypeInfoList)
                    .build();
        } catch (IOException e) {
            log.error("Failed to fetch issue types for Jira project {}: {}", projectKey, e.getMessage(), e);
            throw new ApiException(Response.Status.BAD_REQUEST, "Failed to fetch Jira issue types: " + e.getMessage(), e);
        }
    }

    @Extern
    @Override
    public com.smotana.clearflask.api.model.JiraStatusesResponse getStatusesForProject(String accountId, String cloudId, String projectKey) {
        if (!config.enabled()) {
            log.debug("Jira integration not enabled, skipping");
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "Jira integration is disabled");
        }

        try {
            ImmutableList<JiraClientProvider.JiraStatus> statuses = callAuthorized(accountId, cloudId, client -> client.getApiClient().getStatuses(projectKey))
                    .orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED, "Jira needs to be authorized again"));

            java.util.List<com.smotana.clearflask.api.model.JiraStatusInfo> statusInfoList = statuses.stream()
                    .map(st -> com.smotana.clearflask.api.model.JiraStatusInfo.builder()
                            .id(st.getId())
                            .name(st.getName())
                            .description(st.getDescription())
                            .statusCategory(st.getStatusCategory())
                            .build())
                    .collect(Collectors.toList());

            return com.smotana.clearflask.api.model.JiraStatusesResponse.builder()
                    .statuses(statusInfoList)
                    .build();
        } catch (IOException e) {
            log.error("Failed to fetch statuses for Jira project {}: {}", projectKey, e.getMessage(), e);
            throw new ApiException(Response.Status.BAD_REQUEST, "Failed to fetch Jira statuses: " + e.getMessage(), e);
        }
    }

    private void storeAuthorization(String accountId, String cloudId, OAuthTokens tokens) {
        long now = Instant.now().getEpochSecond();
        long accessTokenExpiry = now + tokens.getExpiresIn();
        JiraAuthorization auth = JiraAuthorization.builder()
                .accountId(accountId)
                .cloudId(cloudId)
                .accessToken(tokens.getAccessToken())
                .refreshToken(tokens.getRefreshToken())
                .ttlInEpochSec(Strings.isNullOrEmpty(tokens.getRefreshToken())
                        ? accessTokenExpiry : now + config.authExpiry().getSeconds())
                .accessTokenExpiryEpochSec(accessTokenExpiry)
                .build();

        dynamoDoc.getTable(jiraAuthorizationSchema.tableName())
                .putItem(jiraAuthorizationSchema.toItem(auth));
    }

    private Optional<JiraAuthorization> getAuthorization(String accountId, String cloudId) {
        return Optional.ofNullable(dynamoDoc.getTable(jiraAuthorizationSchema.tableName())
                        .getItem(new GetItemSpec()
                                .withPrimaryKey(jiraAuthorizationSchema.primaryKey(ImmutableMap.of(
                                        "accountId", accountId,
                                        "cloudId", cloudId)))
                                .withConsistentRead(true)))
                .map(jiraAuthorizationSchema::fromItem);
    }

    /**
     * Get authorization with automatic token refresh if needed.
     * Refreshes the token if it will expire within the next 5 minutes.
     *
     * @return Empty if the user has to authorize again
     */
    private Optional<JiraAuthorization> getAuthorizationWithRefresh(String accountId, String cloudId) {
        Optional<JiraAuthorization> authOpt = getAuthorization(accountId, cloudId);
        if (authOpt.isEmpty()) {
            return authOpt;
        }

        JiraAuthorization auth = authOpt.get();
        Optional<Long> expiresInOpt = Optional.ofNullable(auth.getAccessTokenExpiryEpochSec())
                .map(expiry -> expiry - Instant.now().getEpochSecond());
        if (expiresInOpt.filter(expiresIn -> expiresIn >= ACCESS_TOKEN_REFRESH_BEFORE_EXPIRY_SEC).isPresent()) {
            return authOpt;
        }

        // Whether it is still worth trying if it cannot be refreshed
        boolean isUsable = expiresInOpt.isEmpty() || expiresInOpt.get() > 0L;
        if (!Strings.isNullOrEmpty(auth.getRefreshToken())) {
            try {
                return Optional.of(refreshAuthorization(auth));
            } catch (JiraUnauthorizedException ex) {
                log.warn("Jira needs to be authorized again by account {} for cloudId {}", accountId, cloudId, ex);
            } catch (IOException ex) {
                log.warn("Failed to refresh Jira access token for account {} cloudId {}", accountId, cloudId, ex);
                return authOpt;
            }
        }
        return isUsable ? authOpt : Optional.empty();
    }

    /**
     * @throws JiraUnauthorizedException If the refresh token was rejected and the user has to authorize again
     */
    private JiraAuthorization refreshAuthorization(JiraAuthorization auth) throws IOException {
        // A refresh token can only be used once
        Lock lock = refreshLocks.get(auth.getAccountId());
        lock.lock();
        try {
            Optional<JiraAuthorization> currentOpt = getAuthorization(auth.getAccountId(), auth.getCloudId());
            if (currentOpt.isPresent() && !currentOpt.get().getAccessToken().equals(auth.getAccessToken())) {
                return currentOpt.get();
            }

            log.info("Refreshing Jira access token for account {} cloudId {}", auth.getAccountId(), auth.getCloudId());
            OAuthTokens refreshedTokens;
            try {
                refreshedTokens = jiraClientProvider.refreshAccessToken(auth.getRefreshToken());
            } catch (JiraUnauthorizedException ex) {
                // May have been used by another server, which is about to store the new tokens
                for (int attempt = 1; ; attempt++) {
                    currentOpt = getAuthorization(auth.getAccountId(), auth.getCloudId());
                    if (currentOpt.isPresent() && !currentOpt.get().getAccessToken().equals(auth.getAccessToken())) {
                        return currentOpt.get();
                    }
                    if (attempt >= REFRESHED_ELSEWHERE_MAX_ATTEMPTS) {
                        break;
                    }
                    Uninterruptibles.sleepUninterruptibly(REFRESHED_ELSEWHERE_RETRY_DELAY);
                }
                getAuthorizationsOfSameGrant(auth).forEach(other -> replaceAuthorization(auth,
                        other.toBuilder().refreshToken(null).build()));
                throw ex;
            }

            long now = Instant.now().getEpochSecond();
            ImmutableMap<String, JiraAuthorization> updated = Stream.concat(Stream.of(auth), getAuthorizationsOfSameGrant(auth).stream())
                    .map(other -> other.toBuilder()
                            .accessToken(refreshedTokens.getAccessToken())
                            .refreshToken(refreshedTokens.getRefreshToken())
                            .ttlInEpochSec(now + config.authExpiry().getSeconds())
                            .accessTokenExpiryEpochSec(now + refreshedTokens.getExpiresIn())
                            .build())
                    .collect(ImmutableMap.toImmutableMap(JiraAuthorization::getCloudId, Function.identity(), (a, b) -> a));
            updated.values().forEach(other -> replaceAuthorization(auth, other));
            return updated.get(auth.getCloudId());
        } finally {
            lock.unlock();
        }
    }

    /** Does nothing if the stored tokens were replaced in the meantime, by another server or by authorizing again */
    private void replaceAuthorization(JiraAuthorization previous, JiraAuthorization auth) {
        try {
            jiraAuthorizationSchema.table().putItem(new PutItemSpec()
                    .withItem(jiraAuthorizationSchema.toItem(auth))
                    .withConditionExpression("#accessToken = :accessToken")
                    .withNameMap(Map.of("#accessToken", "accessToken"))
                    .withValueMap(Map.of(":accessToken", previous.getAccessToken())));
        } catch (ConditionalCheckFailedException ex) {
            log.debug("Jira authorization of account {} cloudId {} was replaced in the meantime", auth.getAccountId(), auth.getCloudId());
        }
    }

    /** One authorization is stored once for every Jira site it gives access to */
    private ImmutableList<JiraAuthorization> getAuthorizationsOfSameGrant(JiraAuthorization auth) {
        return StreamSupport.stream(jiraAuthorizationSchema.table().query(new QuerySpec()
                                .withHashKey(jiraAuthorizationSchema.partitionKey(Map.of(
                                        "accountId", auth.getAccountId())))
                                .withRangeKeyCondition(new RangeKeyCondition(jiraAuthorizationSchema.rangeKeyName())
                                        .beginsWith(jiraAuthorizationSchema.rangeValuePartial(Map.of())))
                                .withConsistentRead(true))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(jiraAuthorizationSchema::fromItem)
                .filter(other -> auth.getAccessToken().equals(other.getAccessToken()))
                .collect(ImmutableList.toImmutableList());
    }

    private interface JiraCall<T> {
        T call(JiraClient client) throws IOException;
    }

    /** The access token was rejected and could not be refreshed for now, so nothing was changed */
    private static class RefreshFailedException extends IOException {
        RefreshFailedException(IOException cause) {
            super("Failed to refresh Jira authorization", cause);
        }
    }

    /**
     * Any admin of the project may have connected Jira, not only its owner.
     *
     * @param call May be called again if the authorization is found to be unusable or to lack access
     * @return Empty if no one has a usable authorization
     */
    private <T> Optional<T> callAuthorized(Project project, com.smotana.clearflask.api.model.Jira jira, JiraCall<T> call) throws IOException {
        IOException failure = null;
        for (String accountId : getAuthorizingAccountIds(project, jira, getWebhook(project.getProjectId(), jira.getCloudId()))) {
            try {
                Optional<T> resultOpt = callAuthorized(accountId, jira.getCloudId(), call);
                if (resultOpt.isPresent()) {
                    return resultOpt;
                }
            } catch (JiraRejectedException | RefreshFailedException ex) {
                log.info("Jira authorization of account {} did not work for project {}: {}", accountId, project.getProjectId(), ex.getMessage());
                // Missing access is reported only if it is the reason for every account
                if (failure == null || !(ex instanceof JiraUnauthorizedException)) {
                    failure = ex;
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
        log.warn("No usable Jira authorization found for project {}", project.getProjectId());
        return Optional.empty();
    }

    /**
     * Whoever connected this link to Jira, unless no longer a member of the project, and the owner. Never other members,
     * as the link may have been chosen by someone without access to this Jira project.
     */
    private ImmutableSet<String> getAuthorizingAccountIds(Project project, com.smotana.clearflask.api.model.Jira jira, Optional<JiraWebhook> webhookOpt) {
        return ImmutableSet.<String>builder()
                .addAll(webhookOpt
                        .filter(webhook -> webhook.getJiraProjectKey().equals(jira.getProjectKey()))
                        .map(JiraWebhook::getAccountId)
                        .filter(project::isAdmin)
                        .stream().iterator())
                .add(project.getAccountId())
                .build();
    }

    /**
     * @return Empty if the account has no usable authorization
     * @throws JiraRejectedException If the account has no access or the request is not acceptable
     */
    private <T> Optional<T> callAuthorized(String accountId, String cloudId, JiraCall<T> call) throws IOException {
        Optional<JiraAuthorization> authOpt = getAuthorizationWithRefresh(accountId, cloudId);
        if (authOpt.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(call.call(jiraClientProvider.getClient(cloudId, authOpt.get().getAccessToken())));
        } catch (JiraForbiddenException ex) {
            throw ex;
        } catch (JiraUnauthorizedException ex) {
            if (Strings.isNullOrEmpty(authOpt.get().getRefreshToken())) {
                log.warn("Jira needs to be authorized again by account {} for cloudId {}", accountId, cloudId, ex);
                return Optional.empty();
            }
        }
        try {
            JiraAuthorization auth;
            try {
                auth = refreshAuthorization(authOpt.get());
            } catch (JiraUnauthorizedException ex) {
                throw ex;
            } catch (IOException ex) {
                throw new RefreshFailedException(ex);
            }
            return Optional.of(call.call(jiraClientProvider.getClient(cloudId, auth.getAccessToken())));
        } catch (JiraForbiddenException ex) {
            throw ex;
        } catch (JiraUnauthorizedException ex) {
            log.warn("Jira needs to be authorized again by account {} for cloudId {}", accountId, cloudId, ex);
            return Optional.empty();
        }
    }

    @Extern
    @Override
    public void setupConfigJiraIntegration(String accountId, Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin) {
        if (!config.enabled()) {
            log.debug("Jira integration not enabled, skipping");
            return;
        }

        com.smotana.clearflask.api.model.Jira jiraPrevious = configPrevious.map(ConfigAdmin::getJira).orElse(null);
        com.smotana.clearflask.api.model.Jira jira = configAdmin.getJira();
        boolean isLinkChanged = jira != null
                && (jiraPrevious == null
                || !jiraPrevious.getCloudId().equals(jira.getCloudId())
                || !jiraPrevious.getProjectKey().equals(jira.getProjectKey()));

        if (isLinkChanged) {
            boolean isRegistered;
            try {
                isRegistered = registerWebhook(configAdmin.getProjectId(), jira, ImmutableSet.of(accountId));
            } catch (IOException ex) {
                log.warn("Failed to set up Jira webhook for project {} with cloudId {} and projectKey {}",
                        configAdmin.getProjectId(), jira.getCloudId(), jira.getProjectKey(), ex);
                throw new ApiException(Response.Status.BAD_REQUEST, "Failed to connect to Jira, please try again: " + ex.getMessage(), ex);
            }
            if (!isRegistered) {
                log.warn("No Jira authorization found for cloudId {}", jira.getCloudId());
                throw new ApiException(Response.Status.BAD_REQUEST, "Jira authorization expired, please re-authenticate");
            }
        } else if (jira != null) {
            // A failure must not block the unrelated settings save that triggered it
            try {
                projectStore.getProject(configAdmin.getProjectId(), false)
                        .ifPresent(project -> renewWebhook(project, jira));
            } catch (Exception ex) {
                log.warn("Failed to renew Jira webhook for project {}", configAdmin.getProjectId(), ex);
            }
        }

        // Remove webhook of the previous site, one of the same site is already replaced
        if (jiraPrevious != null && (jira == null || !jiraPrevious.getCloudId().equals(jira.getCloudId()))) {
            try {
                removeWebhook(configAdmin.getProjectId(), jiraPrevious.getCloudId(), Optional.of(accountId));
            } catch (Exception e) {
                log.warn("Failed to remove previous Jira webhook for project {}", configAdmin.getProjectId(), e);
            }
        }
    }

    /**
     * Registers a webhook and removes the one it replaces, if any.
     *
     * @return False if none of the accounts has a usable authorization
     */
    private boolean registerWebhook(String projectId, com.smotana.clearflask.api.model.Jira jira, ImmutableSet<String> accountIds) throws IOException {
        // Jira Cloud does not sign REST-registered webhooks, so the per-project token in the callback URL is the only
        // thing authenticating inbound events (see JiraResource.checkToken).
        if (Strings.isNullOrEmpty(configJiraResource.webhookSecret())) {
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "Jira integration is not configured: webhook secret is missing");
        }
        Optional<JiraWebhook> previousOpt = getWebhook(projectId, jira.getCloudId());
        boolean isPreviousRemoved = false;
        IOException failure = null;
        for (String accountId : accountIds) {
            try {
                Optional<JiraWebhook> webhookOpt;
                try {
                    webhookOpt = registerRemoteWebhook(projectId, jira.getCloudId(), jira.getProjectKey(), accountId);
                } catch (JiraUnauthorizedException ex) {
                    throw ex;
                } catch (JiraRejectedException ex) {
                    // Jira limits how many webhooks a user can have, the replaced one may have to make room first
                    if (isPreviousRemoved
                            || previousOpt.isEmpty()
                            || (previousOpt.get().getAccountId() != null && !previousOpt.get().getAccountId().equals(accountId))
                            || !removeRemoteWebhook(previousOpt.get(), Optional.of(accountId))) {
                        throw ex;
                    }
                    isPreviousRemoved = true;
                    webhookOpt = registerRemoteWebhook(projectId, jira.getCloudId(), jira.getProjectKey(), accountId);
                }
                if (webhookOpt.isEmpty()) {
                    continue;
                }
                putWebhook(webhookOpt.get());
                log.info("Registered Jira webhook for project {} with cloudId {} projectKey {}",
                        projectId, jira.getCloudId(), jira.getProjectKey());

                // Otherwise it would deliver every event a second time
                if (previousOpt.isPresent() && !isPreviousRemoved && !removeRemoteWebhook(previousOpt.get(), Optional.of(accountId))) {
                    log.warn("Replaced Jira webhook {} of project {} cloudId {} could not be removed, it stays in Jira for now",
                            previousOpt.get().getWebhookId(), projectId, jira.getCloudId());
                }
                return true;
            } catch (JiraRejectedException | RefreshFailedException ex) {
                failure = ex;
            } catch (IOException ex) {
                failure = ex;
                break;
            }
        }
        if (isPreviousRemoved) {
            restoreWebhook(previousOpt.get());
        }
        if (failure != null) {
            throw failure;
        }
        return false;
    }

    /** The link stays as it was if replacing its webhook failed */
    private void restoreWebhook(JiraWebhook webhook) {
        try {
            if (webhook.getTtlInEpochSec() != null) {
                // Belongs to a link that was removed before
                dynamoDoc.getTable(jiraWebhookSchema.tableName())
                        .deleteItem(jiraWebhookSchema.primaryKey(ImmutableMap.of(
                                "projectId", webhook.getProjectId(),
                                "cloudId", webhook.getCloudId())));
                return;
            }
            if (webhook.getAccountId() != null) {
                Optional<JiraWebhook> restoredOpt = registerRemoteWebhook(webhook.getProjectId(), webhook.getCloudId(),
                        webhook.getJiraProjectKey(), webhook.getAccountId());
                if (restoredOpt.isPresent()) {
                    putWebhook(restoredOpt.get());
                    return;
                }
            }
        } catch (IOException ex) {
            log.warn("Failed to restore Jira webhook of project {} cloudId {}", webhook.getProjectId(), webhook.getCloudId(), ex);
        }
        // Registered again with the next renewal
        putWebhook(webhook.toBuilder().expiryEpochSec(0L).build());
    }

    private void putWebhook(JiraWebhook webhook) {
        dynamoDoc.getTable(jiraWebhookSchema.tableName()).putItem(jiraWebhookSchema.toItem(webhook));
    }

    /**
     * @return Empty if the account has no usable authorization
     */
    private Optional<JiraWebhook> registerRemoteWebhook(String projectId, String cloudId, String jiraProjectKey, String accountId) throws IOException {
        RegisterWebhookRequest request = RegisterWebhookRequest.builder()
                .url(Application.getUrlScheme(configApp) + configApp.domain() + "/api/v1/webhook/jira/project/"
                        + projectId + "/cloud/" + cloudId
                        + "?token=" + JiraResource.webhookToken(configJiraResource.webhookSecret(), projectId, cloudId))
                .events(ImmutableList.of(
                        "jira:issue_created",
                        "jira:issue_updated",
                        "jira:issue_deleted",
                        "comment_created",
                        "comment_updated",
                        "comment_deleted"))
                // Quoted as the key may be a reserved word
                .filters(ImmutableList.of("project = \"" + jiraProjectKey.replace("\\", "\\\\").replace("\"", "\\\"") + "\""))
                .name("ClearFlask-" + projectId)
                .build();

        return callAuthorized(accountId, cloudId, client -> client.getApiClient().registerWebhook(request).getId())
                .map(webhookId -> JiraWebhook.builder()
                        .projectId(projectId)
                        .cloudId(cloudId)
                        .webhookId(webhookId)
                        .jiraProjectKey(jiraProjectKey)
                        .hasToken(true)
                        .accountId(accountId)
                        .expiryEpochSec(Instant.now().plus(WEBHOOK_LIFETIME).getEpochSecond())
                        .build());
    }

    private void renewWebhooksSafely() {
        try {
            renewWebhooks();
        } catch (Exception ex) {
            // An exception would cancel all later runs
            log.error("Failed to renew Jira webhooks", ex);
        }
    }

    @Extern
    public void renewWebhooks() {
        Optional<String> cursorOpt = Optional.empty();
        do {
            ProjectStore.ListResponse response = projectStore.listProjects(cursorOpt, 100, false);
            response.getProjects().forEach(this::renewWebhookSafely);
            cursorOpt = response.getCursorOpt();
        } while (cursorOpt.isPresent());
    }

    @Override
    public void renewWebhooksAsync(String accountId, ImmutableSet<String> projectIds, Optional<String> chosenProjectIdOpt) {
        executor.submit(() -> {
            chosenProjectIdOpt.ifPresent(projectId -> takeOverWebhookSafely(accountId, projectId));
            projectIds.forEach(projectId ->
                    projectStore.getProject(projectId, true).ifPresent(this::renewWebhookSafely));
        });
    }

    private void takeOverWebhookSafely(String accountId, String projectId) {
        try {
            Optional<Project> projectOpt = projectStore.getProject(projectId, false)
                    .filter(project -> project.isAdmin(accountId));
            com.smotana.clearflask.api.model.Jira jira = projectOpt
                    .map(project -> project.getVersionedConfigAdmin().getConfig().getJira())
                    .orElse(null);
            if (jira == null) {
                return;
            }
            // Without a webhook, it is not known whether whoever chose this link had access to the Jira project
            Optional<JiraWebhook> webhookOpt = getWebhook(projectId, jira.getCloudId())
                    .filter(webhook -> webhook.getJiraProjectKey().equals(jira.getProjectKey()));
            if (webhookOpt.isPresent() && !accountId.equals(webhookOpt.get().getAccountId())) {
                registerWebhook(projectId, jira, ImmutableSet.of(accountId));
            }
        } catch (Exception ex) {
            log.warn("Failed to use Jira authorization of account {} for project {}", accountId, projectId, ex);
        }
    }

    private void renewWebhookSafely(Project project) {
        com.smotana.clearflask.api.model.Jira jira = project.getVersionedConfigAdmin().getConfig().getJira();
        if (jira == null) {
            return;
        }
        try {
            renewWebhook(project, jira);
        } catch (Exception ex) {
            log.warn("Failed to renew Jira webhook for project {}", project.getProjectId(), ex);
        }
    }

    /**
     * Extends the webhook before Jira drops it. Registers another one if it is missing, was dropped already, is for
     * another Jira project or was registered before per-project tokens existed, as its events would arrive
     * unauthenticated.
     */
    @SneakyThrows(IOException.class)
    private void renewWebhook(Project project, com.smotana.clearflask.api.model.Jira jira) {
        Optional<JiraWebhook> webhookOpt = getWebhook(project.getProjectId(), jira.getCloudId());
        long expiresIn = webhookOpt
                .filter(webhook -> webhook.getJiraProjectKey().equals(jira.getProjectKey()))
                .filter(webhook -> Boolean.TRUE.equals(webhook.getHasToken()))
                .filter(webhook -> webhook.getTtlInEpochSec() == null)
                .map(JiraWebhook::getExpiryEpochSec)
                .map(expiry -> expiry - Instant.now().getEpochSecond())
                .orElse(0L);
        if (expiresIn > WEBHOOK_RENEW_BEFORE_EXPIRY.getSeconds()) {
            return;
        }

        ImmutableSet<String> accountIds = getAuthorizingAccountIds(project, jira, webhookOpt);
        // Jira ignores webhooks registered by someone else
        if (expiresIn > 0L && webhookOpt.map(JiraWebhook::getAccountId).filter(accountIds::contains).isPresent()) {
            boolean isExtended = false;
            try {
                isExtended = callAuthorized(webhookOpt.get().getAccountId(), jira.getCloudId(), client -> {
                    client.getApiClient().refreshWebhook(webhookOpt.get().getWebhookId());
                    return true;
                }).isPresent();
            } catch (JiraRejectedException ex) {
                log.info("Jira webhook of project {} cannot be extended, registering another", project.getProjectId(), ex);
            }
            if (isExtended) {
                putWebhook(webhookOpt.get().toBuilder()
                        .expiryEpochSec(Instant.now().plus(WEBHOOK_LIFETIME).getEpochSecond())
                        .build());
                return;
            }
        }
        if (!registerWebhook(project.getProjectId(), jira, accountIds)) {
            log.warn("No Jira authorization to renew webhook for project {}, Jira needs to be authorized again",
                    project.getProjectId());
        }
    }

    @Override
    public void removeIntegrationConfig(String projectId) {
        // Get project config to find cloud ID
        Optional<Project> projectOpt = projectStore.getProject(projectId, false);
        if (projectOpt.isPresent() && projectOpt.get().getVersionedConfigAdmin().getConfig().getJira() != null) {
            var jiraConfig = projectOpt.get().getVersionedConfigAdmin().getConfig().getJira();
            removeIntegrationWebhook(projectId, jiraConfig.getCloudId(), jiraConfig.getProjectKey());
        }
    }

    private Optional<JiraWebhook> getWebhook(String projectId, String cloudId) {
        return Optional.ofNullable(
                dynamoDoc.getTable(jiraWebhookSchema.tableName())
                        .getItem(new GetItemSpec().withPrimaryKey(jiraWebhookSchema.primaryKey(ImmutableMap.of(
                                "projectId", projectId,
                                "cloudId", cloudId)))))
                .map(jiraWebhookSchema::fromItem);
    }

    @Override
    public void removeIntegrationWebhook(String projectId, String cloudId, String jiraProjectKey) {
        removeWebhook(projectId, cloudId, Optional.empty());
    }

    private void removeWebhook(String projectId, String cloudId, Optional<String> callerAccountIdOpt) {
        Optional<JiraWebhook> webhookOpt = getWebhook(projectId, cloudId);
        if (webhookOpt.isEmpty()) {
            return;
        }
        JiraWebhook webhook = webhookOpt.get();

        if (removeRemoteWebhook(webhook, callerAccountIdOpt)) {
            dynamoDoc.getTable(jiraWebhookSchema.tableName())
                    .deleteItem(jiraWebhookSchema.primaryKey(ImmutableMap.of(
                            "projectId", projectId,
                            "cloudId", cloudId)));
            return;
        }

        if (LogUtil.rateLimitAllowLog("jirastore-webhook-not-removed")) {
            log.warn("Jira webhook {} of project {} cloudId {} could not be removed, it stays in Jira for now",
                    webhook.getWebhookId(), projectId, cloudId);
        }
        if (webhook.getTtlInEpochSec() == null) {
            dynamoDoc.getTable(jiraWebhookSchema.tableName())
                    .putItem(jiraWebhookSchema.toItem(webhook.toBuilder()
                            .ttlInEpochSec(Instant.now().plus(WEBHOOK_LIFETIME).getEpochSecond())
                            .build()));
        }
    }

    private boolean removeRemoteWebhook(JiraWebhook webhook, Optional<String> callerAccountIdOpt) {
        // Any admin of the project may have connected Jira, not only its owner
        Optional<Project> projectOpt = projectStore.getProject(webhook.getProjectId(), false);
        ImmutableSet.Builder<String> accountIds = ImmutableSet.builder();
        Optional.ofNullable(webhook.getAccountId()).ifPresent(accountIds::add);
        callerAccountIdOpt.ifPresent(accountIds::add);
        projectOpt.ifPresent(project -> accountIds
                .add(project.getAccountId())
                .addAll(project.getModel().getAdminsAccountIds()));

        boolean removed = false;
        for (String accountId : accountIds.build()) {
            // Jira accepts but ignores the removal of a webhook registered by someone else, so a success
            // is only conclusive for the account that registered it
            if (removed && webhook.getAccountId() != null) {
                break;
            }
            Optional<JiraAuthorization> authOpt = getAuthorizationWithRefresh(accountId, webhook.getCloudId());
            if (authOpt.isPresent()) {
                removed |= deleteRemoteWebhook(webhook, authOpt.get());
            }
        }

        return removed;
    }

    private boolean deleteRemoteWebhook(JiraWebhook webhook, JiraAuthorization auth) {
        try {
            jiraClientProvider.getClient(auth.getCloudId(), auth.getAccessToken())
                    .getApiClient().deleteWebhook(webhook.getWebhookId());
            return true;
        } catch (Exception e) {
            log.warn("Failed to delete Jira webhook {} for project {}",
                    webhook.getWebhookId(), webhook.getProjectId(), e);
        }
        if (Strings.isNullOrEmpty(auth.getRefreshToken())) {
            return false;
        }
        // The access token expires well before the stored authorization does
        try {
            jiraClientProvider.getClient(auth.getCloudId(), refreshAuthorization(auth).getAccessToken())
                    .getApiClient().deleteWebhook(webhook.getWebhookId());
            return true;
        } catch (Exception e) {
            log.warn("Failed to delete Jira webhook {} for project {} with refreshed authorization",
                    webhook.getWebhookId(), webhook.getProjectId(), e);
            return false;
        }
    }

    // ==================== Jira → ClearFlask (webhook handlers) ====================

    @Override
    public Optional<IdeaAndIndexingFuture> jiraIssueEvent(Project project, JiraIssueEvent event) {
        log.info("jiraIssueEvent received: {} for issue {} in project {}",
            event.getWebhookEvent(), event.getIssueKey(), project.getProjectId());

        if (!config.enabled()) {
            log.debug("Jira integration not enabled in config");
            return Optional.empty();
        }

        var jiraConfig = project.getVersionedConfigAdmin().getConfig().getJira();
        if (jiraConfig == null) {
            log.warn("Received Jira webhook for project {} but no Jira config found", project.getProjectId());
            return Optional.empty();
        }

        String ideaId = getIdeaIdForJiraIssue(project.getProjectId(), event.getIssueKey(), jiraConfig.getCloudId());
        log.info("Processing Jira event {} for issue {} → CF idea {}", event.getWebhookEvent(), event.getIssueKey(), ideaId);

        if (event.isRestricted() && !"jira:issue_deleted".equals(event.getWebhookEvent())) {
            return handleIssueRestricted(project, event.getIssueKey(), ideaId);
        }

        switch (event.getWebhookEvent()) {
            case "jira:issue_created":
                return handleIssueCreated(project, jiraConfig, event, ideaId);
            case "jira:issue_updated":
                return handleIssueUpdated(project, jiraConfig, event, ideaId);
            case "jira:issue_deleted":
                return handleIssueDeleted(project, ideaId);
            default:
                log.debug("Unhandled Jira issue event: {}", event.getWebhookEvent());
                return Optional.empty();
        }
    }

    /**
     * Issues with a security level are not mirrored. If the level was added later, the post is hidden and kept as it was.
     * It is not published again if the level is removed.
     */
    private Optional<IdeaAndIndexingFuture> handleIssueRestricted(Project project, String issueKey, String ideaId) {
        Optional<IdeaModel> ideaOpt = ideaStore.getIdea(project.getProjectId(), ideaId);
        if (ideaOpt.isEmpty() || IdeaVisibility.PRIVATE.equals(ideaOpt.get().getVisibility())) {
            log.debug("Skipping sync of restricted Jira issue {}", issueKey);
            return Optional.empty();
        }
        log.info("Hiding idea {} of a now restricted Jira issue", ideaId);
        return Optional.of(ideaStore.updateIdea(project.getProjectId(), ideaId,
                IdeaUpdateAdmin.builder()
                        .visibility(IdeaVisibility.PRIVATE)
                        .build(),
                Optional.empty()));
    }

    private Optional<IdeaAndIndexingFuture> handleIssueCreated(Project project,
            com.smotana.clearflask.api.model.Jira jiraConfig,
            JiraIssueEvent event, String ideaId) {

        // Check if idea already exists (idempotency)
        if (ideaStore.getIdea(project.getProjectId(), ideaId).isPresent()) {
            log.debug("Idea {} already exists, skipping creation", ideaId);
            return Optional.empty();
        }
        if (ideaStore.isImportedIdeaDeleted(project.getProjectId(), ideaId)) {
            log.debug("Idea {} was deleted on the portal, skipping creation", ideaId);
            return Optional.empty();
        }

        Optional<JiraItemInfo> issueInfoOpt;
        try {
            issueInfoOpt = fetchItemInfo(project, jiraConfig, client -> client.getIssueInfo(event.getIssueKey()));
        } catch (IOException ex) {
            log.warn("Skipping Jira issue {}, failed to look it up", event.getIssueKey(), ex);
            return Optional.empty();
        }
        // Without a usable authorization a new issue cannot be ours, but one that was only updated may be
        if (issueInfoOpt.isEmpty() && !"jira:issue_created".equals(event.getWebhookEvent())) {
            log.warn("Skipping unknown Jira issue {}, Jira needs to be authorized again to look it up", event.getIssueKey());
            return Optional.empty();
        }
        if (issueInfoOpt.isPresent()
                && (issueInfoOpt.get().isRestricted() || project.getProjectId().equals(issueInfoOpt.get().getOriginProjectId()))) {
            log.debug("Skipping Jira issue {} that is restricted or was created from an existing post", event.getIssueKey());
            return Optional.empty();
        }

        // Get or create user for the reporter
        UserModel user = getCfUserFromJiraUser(
                project.getProjectId(),
                event.getReporterAccountId(),
                event.getReporterDisplayName(),
                event.getReporterEmail());

        String descriptionQuill = Strings.emptyToNull(toDescription(project, ideaId, event, issueInfoOpt)
                .orElseGet(() -> adfQuillConverter.plainTextToQuill(project.getProjectId(), ideaId,
                        "Description conversion failed. View in Jira: " + event.getIssueUrl())));

        // Determine initial status
        String statusId = ImportedIdeaDefaults.statusId(project, jiraConfig.getCreateWithCategoryId(), jiraConfig.getInitialStatusId()).orElse(null);
        if (statusId == null) {
            // Use workflow default
            var category = project.getCategory(jiraConfig.getCreateWithCategoryId());
            if (category.isPresent() && category.get().getWorkflow() != null
                    && !category.get().getWorkflow().getStatuses().isEmpty()) {
                statusId = category.get().getWorkflow().getStatuses().get(0).getStatusId();
            }
        }

        // Build tags
        ImmutableSet<String> tagIds = ImportedIdeaDefaults.tagIds(project, jiraConfig.getCreateWithCategoryId(), jiraConfig.getCreateWithTags());

        IdeaModel idea = new IdeaModel(
                project.getProjectId(),
                ideaId,
                user.getUserId(),
                user.getName(),
                user.getIsMod(),
                user.getPic(),
                user.getPicUrl(),
                Instant.now(),
                event.getSummary(),  // title
                descriptionQuill,    // description
                null, // response
                null, // responseAuthorUserId
                null, // responseAuthorName
                null, // responseAuthorPic
                null, // responseAuthorPicUrl
                null, // responseEdited
                jiraConfig.getCreateWithCategoryId(),
                statusId,
                tagIds,
                0L, // commentCount
                0L, // childCommentCount
                null, // funded
                null, // fundGoal
                null, // fundersCount
                null, // voteValue
                null, // votersCount
                null, // expressionsValue
                ImmutableMap.of(), // expressions
                null, // trendScore
                ImmutableSet.of(), // linkedToPostIds
                ImmutableSet.of(), // linkedFromPostIds
                null, // mergedToPostId
                null, // mergedToPostTime
                ImmutableSet.of(), // mergedPostIds
                null, // order
                null, // linkedGitHubUrl
                null, // coverImg
                null, // visibility
                null, // adminNotes
                null); // externalUrl

        return Optional.of(ideaStore.createIdeaAndUpvote(idea));
    }

    private Optional<IdeaAndIndexingFuture> handleIssueUpdated(Project project,
            com.smotana.clearflask.api.model.Jira jiraConfig,
            JiraIssueEvent event, String ideaId) {

        Optional<IdeaModel> ideaOpt = ideaStore.getIdea(project.getProjectId(), ideaId);
        if (ideaOpt.isEmpty()) {
            // Issue was created in Jira but we haven't synced it yet
            // Create it now
            return handleIssueCreated(project, jiraConfig, event, ideaId);
        }

        IdeaModel idea = ideaOpt.get();
        // Every event has all fields. Those that did not change now must not undo changes made on the portal.
        ImmutableSet<String> changedFields = event.getChangedFields() == null ? ImmutableSet.of() : event.getChangedFields();
        IdeaUpdateAdmin.IdeaUpdateAdminBuilder updateBuilder = IdeaUpdateAdmin.builder();
        boolean changed = false;

        if (changedFields.contains("summary")
                && !Strings.isNullOrEmpty(event.getSummary()) && !event.getSummary().equals(idea.getTitle())) {
            updateBuilder.title(event.getSummary());
            changed = true;
        }

        if (changedFields.contains("description") && event.getDescription() != null) {
            Optional<JiraItemInfo> issueInfoOpt = Optional.empty();
            try {
                issueInfoOpt = fetchItemInfo(project, jiraConfig, client -> client.getIssueInfo(event.getIssueKey()));
            } catch (IOException ex) {
                log.warn("Failed to look up Jira issue {}, using description of the event", event.getIssueKey(), ex);
            }
            if (issueInfoOpt.filter(JiraItemInfo::isRestricted).isPresent()) {
                return handleIssueRestricted(project, event.getIssueKey(), ideaId);
            }
            Optional<String> descriptionOpt = toDescription(project, ideaId, event, issueInfoOpt);
            if (descriptionOpt.isPresent() && !descriptionOpt.get().equals(Strings.nullToEmpty(idea.getDescriptionAsUnsafeHtml()))) {
                updateBuilder.description(descriptionOpt.get());
                changed = true;
            }
        }

        if (changedFields.contains("status")) {
            Optional<String> statusIdOpt = toStatusId(project, jiraConfig, event, idea);
            if (statusIdOpt.isPresent()) {
                updateBuilder.statusId(statusIdOpt.get());
                changed = true;
                log.info("Syncing Jira status '{}' to ClearFlask status '{}' for idea {}",
                        event.getStatus(), statusIdOpt.get(), ideaId);
            }
        }

        if (!changed) {
            return Optional.empty();
        }
        return Optional.of(ideaStore.updateIdea(project.getProjectId(), ideaId, updateBuilder.build(), Optional.empty()));
    }

    /**
     * @return Empty if it could not be converted, blank if there is no description
     */
    private Optional<String> toDescription(Project project, String ideaId, JiraIssueEvent event, Optional<JiraItemInfo> issueInfoOpt) {
        try {
            // Events have a string in the markup of Jira instead of a document
            return Optional.of(adfQuillConverter.adfToQuill(project.getProjectId(), ideaId,
                    issueInfoOpt.map(JiraItemInfo::getContent).orElse(event.getDescription())));
        } catch (RuntimeException ex) {
            log.warn("Failed to convert description of Jira issue {}", event.getIssueKey(), ex);
            return Optional.empty();
        }
    }

    /**
     * @return Status to change the post to, empty if it is to be kept
     */
    private Optional<String> toStatusId(Project project, com.smotana.clearflask.api.model.Jira jiraConfig, JiraIssueEvent event, IdeaModel idea) {
        if (Strings.isNullOrEmpty(event.getStatus())
                || jiraConfig.getStatusSync() == null
                || jiraConfig.getStatusSync().getStatusMap() == null) {
            return Optional.empty();
        }
        // Several statuses may be mapped to the same one in Jira
        if (event.getStatus().equalsIgnoreCase(toJiraStatusName(jiraConfig, idea.getStatusId()).orElse(null))) {
            return Optional.empty();
        }
        return jiraConfig.getStatusSync().getStatusMap().entrySet().stream()
                .filter(entry -> event.getStatus().equalsIgnoreCase(entry.getValue()))
                .map(Map.Entry::getKey)
                // Mapping may include deleted statuses and the post may be in another category
                .filter(statusId -> project.getStatus(idea.getCategoryId(), statusId).isPresent())
                .findFirst()
                .or(() -> Optional.ofNullable(jiraConfig.getStatusSync().getDefaultCfStatusId())
                        .filter(statusId -> project.getStatus(idea.getCategoryId(), statusId).isPresent()))
                .filter(statusId -> !statusId.equals(idea.getStatusId()));
    }

    private Optional<String> toJiraStatusName(com.smotana.clearflask.api.model.Jira jiraConfig, String statusId) {
        return Optional.ofNullable(statusId)
                .map(jiraConfig.getStatusSync().getStatusMap()::get)
                .or(() -> Optional.ofNullable(jiraConfig.getStatusSync().getDefaultJiraStatusName()));
    }

    private Optional<IdeaAndIndexingFuture> handleIssueDeleted(Project project, String ideaId) {
        Optional<IdeaModel> ideaOpt = ideaStore.getIdea(project.getProjectId(), ideaId);
        if (ideaOpt.isEmpty()) {
            return Optional.empty();
        }

        ideaStore.deleteIdea(project.getProjectId(), ideaId, true);
        if (ideaOpt.get().getMergedToPostId() == null) {
            // Otherwise comments are part of the discussion of the parent post
            commentStore.deleteCommentsForIdea(project.getProjectId(), ideaId);
        }
        log.info("Deleted idea {} for deleted Jira issue", ideaId);
        return Optional.empty();
    }

    @Override
    public Optional<CommentAndIndexingFuture<?>> jiraCommentEvent(Project project, JiraCommentEvent event) {
        if (!config.enabled()) {
            return Optional.empty();
        }

        var jiraConfig = project.getVersionedConfigAdmin().getConfig().getJira();
        if (jiraConfig == null || !Boolean.TRUE.equals(jiraConfig.getCommentSync())) {
            return Optional.empty();
        }

        String ideaId = getIdeaIdForJiraIssue(project.getProjectId(), event.getIssueKey(), jiraConfig.getCloudId());
        String commentId = genDeterministicCommentIdForJiraComment(event.getCommentId(), jiraConfig.getCloudId());

        // Check if linked idea exists
        Optional<IdeaModel> ideaOpt = ideaStore.getIdea(project.getProjectId(), ideaId);
        if (ideaOpt.isEmpty()) {
            log.debug("No linked idea found for Jira issue {}, skipping comment sync", event.getIssueKey());
            return Optional.empty();
        }

        switch (event.getWebhookEvent()) {
            case "comment_created":
                return toSyncableComment(project, jiraConfig, event, ideaOpt.get(), commentId)
                        .flatMap(syncable -> handleCommentCreated(project, syncable, ideaId, commentId));
            case "comment_updated":
                return toSyncableComment(project, jiraConfig, event, ideaOpt.get(), commentId)
                        .flatMap(syncable -> handleCommentUpdated(project, syncable, ideaId, commentId));
            case "comment_deleted":
                return handleCommentDeleted(project, ideaId, commentId);
            default:
                log.debug("Unhandled Jira comment event: {}", event.getWebhookEvent());
                return Optional.empty();
        }
    }

    /**
     * Whether a Jira comment may be mirrored into the given post. If the comment or its issue turns out to be
     * restricted, a copy mirrored earlier is removed and, for an issue, the post is hidden.
     *
     * @return Event with the body as found in Jira, or empty if it must not be mirrored
     */
    private Optional<JiraCommentEvent> toSyncableComment(Project project,
            com.smotana.clearflask.api.model.Jira jiraConfig,
            JiraCommentEvent event, IdeaModel idea, String commentId) {
        if (Boolean.TRUE.equals(event.getIssueRestricted())) {
            handleIssueRestricted(project, event.getIssueKey(), idea.getIdeaId());
            removeRestrictedComment(project, idea.getIdeaId(), commentId);
            return Optional.empty();
        }
        if (event.isRestricted()) {
            removeRestrictedComment(project, idea.getIdeaId(), commentId);
            return Optional.empty();
        }

        // Webhooks may omit the security level of the issue and are not a reliable source for whether a comment is
        // internal, so ask the API
        try {
            if (event.getIssueRestricted() == null) {
                Optional<JiraItemInfo> issueInfoOpt = fetchItemInfo(project, jiraConfig, client -> client.getIssueInfo(event.getIssueKey()));
                if (issueInfoOpt.isPresent() && issueInfoOpt.get().isRestricted()) {
                    handleIssueRestricted(project, event.getIssueKey(), idea.getIdeaId());
                    removeRestrictedComment(project, idea.getIdeaId(), commentId);
                    return Optional.empty();
                }
                if (issueInfoOpt.isEmpty()) {
                    log.warn("Skipping Jira comment {} on issue {}, Jira needs to be authorized again to look it up", event.getCommentId(), event.getIssueKey());
                    return Optional.empty();
                }
            }
            Optional<JiraItemInfo> commentInfoOpt = fetchItemInfo(project, jiraConfig, client ->
                    client.getCommentInfo(event.getIssueKey(), event.getCommentId()));
            if (commentInfoOpt.isPresent()) {
                if (project.getProjectId().equals(commentInfoOpt.get().getOriginProjectId())) {
                    log.debug("Skipping Jira comment {} that was mirrored from ClearFlask", event.getCommentId());
                    return Optional.empty();
                }
                if (commentInfoOpt.get().isRestricted()) {
                    removeRestrictedComment(project, idea.getIdeaId(), commentId);
                    return Optional.empty();
                }
                return Optional.of(commentInfoOpt.get().getContent() == null ? event
                        : event.toBuilder().body(commentInfoOpt.get().getContent()).build());
            }
        } catch (IOException ex) {
            log.warn("Skipping Jira comment {} on issue {}, failed to look it up", event.getCommentId(), event.getIssueKey(), ex);
            return Optional.empty();
        }

        // Without a usable authorization, only sync what is unlikely to be internal, to belong to a post hidden because
        // of its issue, or to be a later edit of a comment that was mirrored from ClearFlask
        boolean isSyncable = JIRA_PROJECT_TYPES_WITHOUT_INTERNAL_COMMENTS.contains(Strings.nullToEmpty(event.getProjectTypeKey()))
                && !IdeaVisibility.PRIVATE.equals(idea.getVisibility())
                && ("comment_created".equals(event.getWebhookEvent())
                || commentStore.getComment(project.getProjectId(), idea.getIdeaId(), commentId).isPresent());
        if (!isSyncable) {
            log.warn("Skipping Jira comment {} on issue {}, Jira needs to be authorized again to look it up", event.getCommentId(), event.getIssueKey());
        }
        return isSyncable ? Optional.of(event) : Optional.empty();
    }

    private void removeRestrictedComment(Project project, String ideaId, String commentId) {
        if (markAsDeletedComment(project, ideaId, commentId)) {
            log.info("Removed comment {} of a now restricted Jira comment", commentId);
        }
    }

    /** Replies stay visible under the placeholder that is left */
    private boolean markAsDeletedComment(Project project, String ideaId, String commentId) {
        if (commentStore.getComment(project.getProjectId(), ideaId, commentId).filter(comment -> !comment.isDeleted()).isEmpty()) {
            return false;
        }
        commentStore.markAsDeletedComment(project.getProjectId(), ideaId, commentId);
        return true;
    }

    private interface ItemInfoFetcher {
        JiraItemInfo fetch(JiraApiClient client) throws IOException;
    }

    /**
     * @return Empty if there is no usable authorization
     * @throws IOException If it failed for another reason, even after retrying
     */
    private Optional<JiraItemInfo> fetchItemInfo(Project project,
            com.smotana.clearflask.api.model.Jira jiraConfig,
            ItemInfoFetcher fetcher) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                return callAuthorized(project, jiraConfig, client -> {
                    if (!client.getRateLimiter().tryAcquire()) {
                        throw new IOException("Jira rate limit hit");
                    }
                    return fetcher.fetch(client.getApiClient());
                });
            } catch (JiraUnauthorizedException ex) {
                log.warn("Jira authorization is not usable for project {}", project.getProjectId(), ex);
                return Optional.empty();
            } catch (IOException | RuntimeException ex) {
                if (attempt >= ITEM_INFO_MAX_ATTEMPTS) {
                    throw new IOException("Failed to fetch details from Jira for project " + project.getProjectId(), ex);
                }
                try {
                    Thread.sleep(ITEM_INFO_RETRY_DELAY.toMillis() * attempt);
                } catch (InterruptedException interruptedEx) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while fetching details from Jira", interruptedEx);
                }
            }
        }
    }

    private Optional<CommentAndIndexingFuture<?>> handleCommentCreated(Project project,
            JiraCommentEvent event, String ideaId, String commentId) {

        // Check if comment already exists (idempotency)
        if (commentStore.getComment(project.getProjectId(), ideaId, commentId).isPresent()) {
            log.debug("Comment {} already exists, skipping creation", commentId);
            return Optional.empty();
        }

        String contentQuill;
        try {
            contentQuill = adfQuillConverter.adfToQuill(project.getProjectId(), ideaId, event.getBody());
        } catch (RuntimeException ex) {
            log.warn("Failed to convert comment {} on Jira issue {}", event.getCommentId(), event.getIssueKey(), ex);
            contentQuill = adfQuillConverter.plainTextToQuill(project.getProjectId(), ideaId, "(Comment content conversion failed)");
        }
        if (contentQuill.isEmpty()) {
            log.debug("Skipping empty Jira comment {} on issue {}", event.getCommentId(), event.getIssueKey());
            return Optional.empty();
        }

        // Get or create user
        UserModel user = getCfUserFromJiraUser(
                project.getProjectId(),
                event.getAuthorAccountId(),
                event.getAuthorDisplayName(),
                event.getAuthorEmail());

        CommentModel comment = new CommentModel(
                project.getProjectId(),
                ideaId,
                commentId,
                ImmutableList.of(), // parentCommentIds - Jira doesn't have threaded comments by default
                0, // level
                0L, // childCommentCount
                user.getUserId(),
                user.getName(),
                user.getIsMod(),
                user.getPic(),
                user.getPicUrl(),
                Instant.now(),
                null, // edited
                contentQuill,
                0, // upvotes
                0); // downvotes

        return commentStore.createCommentAndUpvoteIfNotExists(comment).map(Function.identity());
    }

    private Optional<CommentAndIndexingFuture<?>> handleCommentUpdated(Project project,
            JiraCommentEvent event, String ideaId, String commentId) {

        Optional<CommentModel> commentOpt = commentStore.getComment(project.getProjectId(), ideaId, commentId);
        if (commentOpt.isEmpty()) {
            // Comment created before we synced, create it now
            return handleCommentCreated(project, event, ideaId, commentId);
        }

        String contentQuill;
        try {
            contentQuill = adfQuillConverter.adfToQuill(project.getProjectId(), ideaId, event.getBody());
        } catch (RuntimeException ex) {
            log.warn("Failed to convert comment {} on Jira issue {}", event.getCommentId(), event.getIssueKey(), ex);
            return Optional.empty();
        }
        if (contentQuill.isEmpty()) {
            return Optional.empty();
        }

        return commentStore.updateCommentIfNotDeleted(
                project.getProjectId(),
                ideaId,
                commentId,
                Instant.now(), // updated
                CommentUpdate.builder()
                        .content(contentQuill)
                        .build()).map(Function.identity());
    }

    private Optional<CommentAndIndexingFuture<?>> handleCommentDeleted(Project project, String ideaId, String commentId) {
        if (markAsDeletedComment(project, ideaId, commentId)) {
            log.debug("Deleted comment {} for deleted Jira comment", commentId);
        }
        return Optional.empty();
    }

    // ==================== ClearFlask → Jira ====================

    @Override
    public ListenableFuture<Optional<JiraIssue>> cfPostCreatedAsync(Project project, IdeaModel idea, UserModel user) {
        log.info("cfPostCreatedAsync called for idea {} in project {}", idea.getIdeaId(), project.getProjectId());

        if (!config.enabled()) {
            log.debug("Jira integration not enabled in config");
            return Futures.immediateFuture(Optional.empty());
        }
        if (!ideaStore.isContentSyncedOutward(project, idea)) {
            return Futures.immediateFuture(Optional.empty());
        }

        var jiraConfig = project.getVersionedConfigAdmin().getConfig().getJira();
        if (jiraConfig == null) {
            log.debug("No Jira config found for project {}", project.getProjectId());
            return Futures.immediateFuture(Optional.empty());
        }

        if (!Boolean.TRUE.equals(jiraConfig.getAutoCreateIssue())) {
            log.info("Auto-create Jira issues is disabled for project {}. Enable it in settings to sync CF→Jira.", project.getProjectId());
            return Futures.immediateFuture(Optional.empty());
        }

        // Don't sync ideas that came from Jira (avoid loop)
        if (idea.getIdeaId().startsWith("jira-")) {
            log.debug("Skipping Jira sync for idea {} - it originated from Jira", idea.getIdeaId());
            return Futures.immediateFuture(Optional.empty());
        }

        // Only sync ideas in configured category
        if (!idea.getCategoryId().equals(jiraConfig.getCreateWithCategoryId())) {
            log.debug("Idea {} category {} doesn't match configured category {}",
                idea.getIdeaId(), idea.getCategoryId(), jiraConfig.getCreateWithCategoryId());
            return Futures.immediateFuture(Optional.empty());
        }

        log.info("Syncing ClearFlask idea {} to Jira for project {}", idea.getIdeaId(), project.getProjectId());

        return executor.submit(() -> {
            try {
                return callAuthorized(project, jiraConfig, client ->
                        createIssue(client, project, jiraConfig, idea)).orElse(Optional.empty());
            } catch (IOException e) {
                log.warn("Failed to create Jira issue for post {}", idea.getIdeaId(), e);
                return Optional.empty();
            }
        });
    }

    private Optional<JiraIssue> createIssue(JiraClient client, Project project,
            com.smotana.clearflask.api.model.Jira jiraConfig, IdeaModel idea) throws IOException {
        if (!client.getRateLimiter().tryAcquire()) {
            log.warn("Jira rate limit hit for project {}", project.getProjectId());
            return Optional.empty();
        }

        String descriptionAdf = null;
        if (!Strings.isNullOrEmpty(idea.getDescriptionAsUnsafeHtml())) {
            descriptionAdf = adfQuillConverter.quillToAdf(project.getProjectId(), idea.getIdeaId(), Optional.empty(), idea.getDescriptionAsUnsafeHtml());
        }

        // Determine issue type ID - fetch available types if not configured
        String issueTypeId = jiraConfig.getIssueTypeId();
        if (Strings.isNullOrEmpty(issueTypeId)) {
            try {
                ImmutableList<JiraIssueType> issueTypes = client.getApiClient().getIssueTypes(jiraConfig.getProjectKey());
                if (!issueTypes.isEmpty()) {
                    issueTypeId = issueTypes.get(0).getId();
                    log.info("Using first available issue type '{}' for project '{}'",
                            issueTypes.get(0).getName(), jiraConfig.getProjectKey());
                } else {
                    log.warn("No issue types found for project '{}'", jiraConfig.getProjectKey());
                    issueTypeId = "10001"; // Fallback to common default
                }
            } catch (IOException e) {
                log.warn("Failed to fetch issue types for project '{}', using default", jiraConfig.getProjectKey(), e);
                issueTypeId = "10001"; // Fallback
            }
        }

        CreateIssueRequest request = CreateIssueRequest.builder()
                .projectKey(jiraConfig.getProjectKey())
                .issueTypeId(issueTypeId)
                .summary(idea.getTitle())
                .originProjectId(project.getProjectId())
                .description(descriptionAdf)
                .build();

        JiraIssue jiraIssue = client.getApiClient().createIssue(request);

        // Store Jira URL in idea
        String jiraUrl = "https://" + jiraConfig.getCloudName() + ".atlassian.net/browse/" + jiraIssue.getKey();
        ideaStore.updateIdea(project.getProjectId(), idea.getIdeaId(),
                IdeaUpdate.builder()
                        .externalUrl(jiraUrl)
                        .build());

        log.info("Created Jira issue {} for ClearFlask post {}", jiraIssue.getKey(), idea.getIdeaId());
        return Optional.of(jiraIssue);
    }

    @Override
    public ListenableFuture<Optional<JiraComment>> cfCommentCreatedAsync(Project project, IdeaModel idea,
            CommentModel comment, UserModel user) {
        if (!config.enabled()) {
            return Futures.immediateFuture(Optional.empty());
        }
        if (!ideaStore.isContentSyncedOutward(project, idea)) {
            return Futures.immediateFuture(Optional.empty());
        }

        var jiraConfig = project.getVersionedConfigAdmin().getConfig().getJira();
        if (jiraConfig == null || !Boolean.TRUE.equals(jiraConfig.getCommentSync())) {
            return Futures.immediateFuture(Optional.empty());
        }

        // Don't sync comments that came from Jira (avoid loop)
        if (comment.getCommentId().startsWith("jira-")) {
            return Futures.immediateFuture(Optional.empty());
        }

        // Only sync comments on Jira-linked ideas
        Optional<JiraIssueRef> jiraRefOpt = extractLinkedJiraIssue(jiraConfig, idea);
        if (jiraRefOpt.isEmpty()) {
            // Only sync ideas created from Jira
            return Futures.immediateFuture(Optional.empty());
        }

        return executor.submit(() -> {
            try {
                return callAuthorized(project, jiraConfig, client ->
                        createComment(client, project, jiraRefOpt.get(), idea, comment, user)).orElse(Optional.empty());
            } catch (IOException e) {
                log.warn("Failed to create Jira comment for ClearFlask comment {}", comment.getCommentId(), e);
                return Optional.empty();
            }
        });
    }

    private Optional<JiraComment> createComment(JiraClient client, Project project, JiraIssueRef jiraRef,
            IdeaModel idea, CommentModel comment, UserModel user) throws IOException {
        if (!client.getRateLimiter().tryAcquire()) {
            log.warn("Jira rate limit hit for project {}", project.getProjectId());
            return Optional.empty();
        }

        // Extract issue key from Jira reference
        String issueKey = jiraRef.getIssueKey();
        // Format comment with author attribution
        String authorName = user.getName() != null ? user.getName() : "ClearFlask User";
        String commentAdf = adfQuillConverter.quillToAdf(project.getProjectId(), idea.getIdeaId(),
                Optional.of(authorName + " wrote:"), comment.getContentAsUnsafeHtml());

        JiraComment jiraComment = client.getApiClient().addComment(issueKey, commentAdf, project.getProjectId());

        log.info("Created Jira comment {} on issue {} for ClearFlask comment {}",
                jiraComment.getId(), issueKey, comment.getCommentId());
        return Optional.of(jiraComment);
    }

    @Override
    public ListenableFuture<Optional<JiraStatusAndOrResponse>> cfStatusAndOrResponseChangedAsync(
            Project project, IdeaModel idea, boolean statusChanged, boolean responseChanged) {
        if (!config.enabled()) {
            return Futures.immediateFuture(Optional.empty());
        }
        if (!ideaStore.isSyncedOutward(idea)) {
            return Futures.immediateFuture(Optional.empty());
        }

        var jiraConfig = project.getVersionedConfigAdmin().getConfig().getJira();
        if (jiraConfig == null) {
            return Futures.immediateFuture(Optional.empty());
        }

        // Only sync for Jira-linked ideas
        Optional<JiraIssueRef> jiraRefOpt = extractLinkedJiraIssue(jiraConfig, idea);
        if (jiraRefOpt.isEmpty()) {
            // Only sync ideas created from Jira
            return Futures.immediateFuture(Optional.empty());
        }

        // Check if status sync is enabled and has mappings configured
        boolean shouldSyncStatus = statusChanged
                && jiraConfig.getStatusSync() != null
                && jiraConfig.getStatusSync().getStatusMap() != null
                && !jiraConfig.getStatusSync().getStatusMap().isEmpty();
        boolean shouldSyncResponse = responseChanged
                && Boolean.TRUE.equals(jiraConfig.getResponseSync())
                && ideaStore.isContentSyncedOutward(project, idea);

        if (!shouldSyncStatus && !shouldSyncResponse) {
            return Futures.immediateFuture(Optional.empty());
        }

        return executor.submit(() -> {
            try {
                return callAuthorized(project, jiraConfig, client ->
                        syncStatusAndOrResponse(client, project, jiraConfig, jiraRefOpt.get(), idea, shouldSyncStatus, shouldSyncResponse)).orElse(Optional.empty());
            } catch (IOException e) {
                log.warn("Failed to sync status/response to Jira for idea {}", idea.getIdeaId(), e);
                return Optional.empty();
            }
        });
    }

    private Optional<JiraStatusAndOrResponse> syncStatusAndOrResponse(JiraClient client, Project project,
            com.smotana.clearflask.api.model.Jira jiraConfig, JiraIssueRef jiraRef, IdeaModel idea,
            boolean shouldSyncStatus, boolean shouldSyncResponse) throws IOException {
        if (!client.getRateLimiter().tryAcquire()) {
            return Optional.empty();
        }

        String issueKey = jiraRef.getIssueKey();
        JiraIssue issue = client.getApiClient().getIssue(issueKey);
        JiraComment responseComment = null;

        // Sync status from ClearFlask to Jira via transition
        if (shouldSyncStatus && idea.getStatusId() != null) {
            String mappedJiraStatusName = toJiraStatusName(jiraConfig, idea.getStatusId()).orElse(null);

            if (mappedJiraStatusName != null) {
                final String finalMappedJiraStatusName = mappedJiraStatusName;
                try {
                    // Get available transitions for this issue
                    ImmutableList<JiraTransition> transitions = client.getApiClient().getTransitions(issueKey);

                    // Find transition that leads to the desired status (by name)
                    Optional<JiraTransition> matchingTransition = transitions.stream()
                            .filter(t -> t.getTo() != null && finalMappedJiraStatusName.equalsIgnoreCase(t.getTo().getName()))
                            .findFirst();

                    if (matchingTransition.isPresent()) {
                        client.getApiClient().transitionIssue(issueKey, matchingTransition.get().getId());
                        log.info("Transitioned Jira issue {} to status '{}' (transition ID: {}) for ClearFlask status '{}'",
                                issueKey, mappedJiraStatusName, matchingTransition.get().getId(), idea.getStatusId());

                        // Refresh issue to get updated status
                        issue = client.getApiClient().getIssue(issueKey);
                    } else {
                        log.warn("No transition found to status '{}' for Jira issue {}. Available transitions: {}",
                                mappedJiraStatusName, issueKey,
                                transitions.stream().map(JiraTransition::getName).collect(ImmutableList.toImmutableList()));
                    }
                } catch (IOException e) {
                    log.warn("Failed to transition Jira issue {} to status '{}'", issueKey, mappedJiraStatusName, e);
                }
            }
        }

        // Sync response as comment
        if (shouldSyncResponse && !Strings.isNullOrEmpty(idea.getResponseAsUnsafeHtml())) {
            String authorName = idea.getResponseAuthorName() != null
                    ? idea.getResponseAuthorName() : "ClearFlask Team";
            String responseAdf = adfQuillConverter.quillToAdf(project.getProjectId(), idea.getIdeaId(),
                    Optional.of("Response from " + authorName + ":"), idea.getResponseAsUnsafeHtml());

            responseComment = client.getApiClient().addComment(issueKey, responseAdf, project.getProjectId());
            log.info("Added response comment to Jira issue {}", issueKey);
        }

        return Optional.of(new JiraStatusAndOrResponse(issue, Optional.ofNullable(responseComment)));
    }

    // ==================== Helper methods ====================

    private UserModel getCfUserFromJiraUser(String projectId, String accountId,
            String displayName, String email) {
        String cfUserId = USER_GUID_JIRA_PREFIX + accountId;

        Optional<UserModel> existingUser = userStore.getUser(projectId, cfUserId);
        if (existingUser.isEmpty() && cfUserId.length() > ID_MAX_LENGTH) {
            // Would not fit in the search index
            cfUserId = USER_GUID_JIRA_PREFIX + Hashing.sha256().hashString(accountId, Charsets.UTF_8).toString().substring(0, 24);
            existingUser = userStore.getUser(projectId, cfUserId);
        }
        if (existingUser.isPresent()) {
            return existingUser.get();
        }

        // Create new user
        UserModel user = new UserModel(
                projectId,
                cfUserId,
                null, // ssoGuid
                false, // isMod
                displayName, // name
                email,
                null, // emailVerified
                null, // emailLastUpdated
                null, // password
                null, // authTokenValidityStart
                false, // emailNotify
                0L, // balance
                null, // iosPushToken
                null, // androidPushToken
                null, // browserPushToken
                Instant.now(), // created
                null, // pic
                null, // picUrl
                null, // expressBloom
                null, // fundBloom
                null, // voteBloom
                null, // commentVoteBloom
                null, // isTracked
                ImmutableSet.of(), // subscribedCategoryIds
                null, // formerModGuid
                true); // importedOnly

        return userStore.createIntegrationUser(user);
    }

    @Override
    public String getIdeaIdForJiraIssue(String projectId, String issueKey, String cloudId) {
        String ideaId = genDeterministicIdeaIdForJiraIssue(issueKey, cloudId);
        String ideaIdFull = genFullIdeaIdForJiraIssue(issueKey, cloudId);
        if (!ideaId.equals(ideaIdFull)
                && (ideaStore.getIdea(projectId, ideaIdFull).isPresent()
                || ideaStore.isImportedIdeaDeleted(projectId, ideaIdFull))) {
            return ideaIdFull;
        }
        return ideaId;
    }

    /**
     * The same issue key belongs to another issue on a Jira site that the project was linked to previously.
     */
    private Optional<JiraIssueRef> extractLinkedJiraIssue(com.smotana.clearflask.api.model.Jira jiraConfig, IdeaModel idea) {
        return extractJiraIssueFromIdeaId(idea.getIdeaId())
                .filter(ref -> jiraConfig.getCloudId().equals(ref.getCloudId())
                        || genDeterministicIdeaIdForJiraIssue(ref.getIssueKey(), jiraConfig.getCloudId()).equals(idea.getIdeaId()));
    }

    public Optional<JiraIssueRef> extractJiraIssueFromIdeaId(String ideaId) {
        Matcher matcher = JIRA_IDEA_ID_PATTERN.matcher(ideaId);
        if (matcher.matches()) {
            return Optional.of(new JiraIssueRef(matcher.group(1), matcher.group(2)));
        }
        return Optional.empty();
    }

    private String extractIssueKeyFromUrl(String url) {
        if (url == null) {
            return null;
        }
        // URL format: https://xxx.atlassian.net/browse/PROJ-123
        int browseIndex = url.indexOf("/browse/");
        if (browseIndex >= 0) {
            return url.substring(browseIndex + 8);
        }
        return null;
    }

    @lombok.Value
    public static class JiraIssueRef {
        String issueKey;
        String cloudId;
    }


    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(JiraStore.class).to(JiraStoreImpl.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(JiraStoreImpl.class);
            }
        };
    }
}
