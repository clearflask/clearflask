// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.jira;

import com.amazonaws.services.dynamodbv2.AmazonDynamoDB;
import com.amazonaws.services.dynamodbv2.document.DynamoDB;
import com.amazonaws.services.dynamodbv2.document.spec.GetItemSpec;
import com.google.common.base.Charsets;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import java.util.Map;
import java.util.stream.Collectors;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.hash.Hashing;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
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
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraIssue;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraIssueType;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraItemInfo;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraProject;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraCloudInstance;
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
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import lombok.extern.slf4j.Slf4j;

import javax.ws.rs.core.Response;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.smotana.clearflask.store.mysql.DefaultMysqlProvider.ID_MAX_LENGTH;

@Slf4j
@Singleton
public class JiraStoreImpl extends ManagedService implements JiraStore {

    public static final String USER_GUID_JIRA_PREFIX = "jira-";
    private static final Pattern JIRA_IDEA_ID_PATTERN = Pattern.compile("^jira-([A-Z]+-\\d+)-(.+)$");
    private static final ImmutableSet<String> JIRA_PROJECT_TYPES_WITHOUT_INTERNAL_COMMENTS = ImmutableSet.of("software", "business");
    private static final int ITEM_INFO_MAX_ATTEMPTS = 3;
    private static final Duration ITEM_INFO_RETRY_DELAY = Duration.ofMillis(300L);
    private static final Pattern JIRA_COMMENT_ID_PATTERN = Pattern.compile("^jira-(\\d+)-(.+)$");

    /** Jira drops webhooks registered by an OAuth app after this time unless they are extended, which we do not do. */
    private static final Duration WEBHOOK_LIFETIME = Duration.ofDays(30);

    public interface Config {
        @DefaultValue("true")
        boolean enabled();

        @DefaultValue("P1D")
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
    private Sanitizer sanitizer;
    @Inject
    private Billing billing;
    @Inject
    private NotificationService notificationService;

    private TableSchema<JiraAuthorization> jiraAuthorizationSchema;
    private TableSchema<JiraWebhook> jiraWebhookSchema;
    private ListeningExecutorService executor;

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
    }

    @Override
    protected void serviceStop() throws Exception {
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
            String redirectUri = "https://" + configApp.domain() + "/dashboard/settings/project/jira";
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

        Optional<JiraAuthorization> authOpt = getAuthorizationWithRefresh(accountId, cloudId);
        if (authOpt.isEmpty()) {
            throw new ApiException(Response.Status.UNAUTHORIZED, "No Jira authorization found for this account");
        }

        try {
            JiraClient client = jiraClientProvider.getClient(cloudId, authOpt.get().getAccessToken());
            ImmutableList<JiraIssueType> issueTypes = client.getApiClient().getIssueTypes(projectKey);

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

        Optional<JiraAuthorization> authOpt = getAuthorizationWithRefresh(accountId, cloudId);
        if (authOpt.isEmpty()) {
            throw new ApiException(Response.Status.UNAUTHORIZED, "No Jira authorization found for this account");
        }

        try {
            JiraClient client = jiraClientProvider.getClient(cloudId, authOpt.get().getAccessToken());
            ImmutableList<JiraClientProvider.JiraStatus> statuses = client.getApiClient().getStatuses(projectKey);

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
        JiraAuthorization auth = JiraAuthorization.builder()
                .accountId(accountId)
                .cloudId(cloudId)
                .accessToken(tokens.getAccessToken())
                .refreshToken(tokens.getRefreshToken())
                .ttlInEpochSec(Instant.now().plus(config.authExpiry()).getEpochSecond())
                .build();

        dynamoDoc.getTable(jiraAuthorizationSchema.tableName())
                .putItem(jiraAuthorizationSchema.toItem(auth));
    }

    private Optional<JiraAuthorization> getAuthorization(String accountId, String cloudId) {
        return Optional.ofNullable(dynamoDoc.getTable(jiraAuthorizationSchema.tableName())
                        .getItem(new GetItemSpec().withPrimaryKey(jiraAuthorizationSchema.primaryKey(ImmutableMap.of(
                                "accountId", accountId,
                                "cloudId", cloudId)))))
                .map(jiraAuthorizationSchema::fromItem);
    }

    /**
     * Get authorization with automatic token refresh if needed.
     * Refreshes the token if it will expire within the next 5 minutes.
     */
    private Optional<JiraAuthorization> getAuthorizationWithRefresh(String accountId, String cloudId) {
        Optional<JiraAuthorization> authOpt = getAuthorization(accountId, cloudId);
        if (authOpt.isEmpty()) {
            return authOpt;
        }

        JiraAuthorization auth = authOpt.get();
        long now = System.currentTimeMillis() / 1000;
        long expiresIn = auth.getTtlInEpochSec() - now;

        // Refresh if token will expire within 5 minutes (300 seconds)
        if (expiresIn < 300) {
            try {
                log.info("Refreshing Jira access token for account {} cloudId {} (expires in {} seconds)",
                        accountId, cloudId, expiresIn);
                return Optional.of(refreshAuthorization(auth));
            } catch (IOException e) {
                log.error("Failed to refresh Jira access token for account {} cloudId {}", accountId, cloudId, e);
                // Return expired auth anyway - API call might still work or will fail gracefully
                return authOpt;
            }
        }

        return authOpt;
    }

    private JiraAuthorization refreshAuthorization(JiraAuthorization auth) throws IOException {
        OAuthTokens refreshedTokens = jiraClientProvider.refreshAccessToken(auth.getRefreshToken());

        // Update authorization with new tokens
        JiraAuthorization updatedAuth = JiraAuthorization.builder()
                .accountId(auth.getAccountId())
                .cloudId(auth.getCloudId())
                .accessToken(refreshedTokens.getAccessToken())
                .refreshToken(refreshedTokens.getRefreshToken())
                .ttlInEpochSec(Instant.now().getEpochSecond() + refreshedTokens.getExpiresIn())
                .build();

        jiraAuthorizationSchema.table().putItem(jiraAuthorizationSchema.toItem(updatedAuth));
        return updatedAuth;
    }

    @Extern
    @Override
    public void setupConfigJiraIntegration(String accountId, Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin) {
        if (!config.enabled()) {
            log.debug("Jira integration not enabled, skipping");
            return;
        }

        // Remove previous webhook if configuration changed or was removed
        if (configPrevious.isPresent()
                && configPrevious.get().getJira() != null
                && (configAdmin.getJira() == null
                    || !configPrevious.get().getJira().getCloudId().equals(configAdmin.getJira().getCloudId())
                    || !configPrevious.get().getJira().getProjectKey().equals(configAdmin.getJira().getProjectKey()))) {
            try {
                removeWebhook(
                        configAdmin.getProjectId(),
                        configPrevious.get().getJira().getCloudId(),
                        Optional.of(accountId));
            } catch (Exception e) {
                log.warn("Failed to remove previous Jira webhook for project {}", configAdmin.getProjectId(), e);
            }
        }

        // Set up new webhook only if Jira configuration is new or changed
        boolean needsWebhookSetup = configAdmin.getJira() != null
                && (configPrevious.isEmpty()
                    || configPrevious.get().getJira() == null
                    || !configPrevious.get().getJira().getCloudId().equals(configAdmin.getJira().getCloudId())
                    || !configPrevious.get().getJira().getProjectKey().equals(configAdmin.getJira().getProjectKey()));

        // Webhooks registered before per-project tokens existed have no token in their callback URL, so events
        // for them arrive unauthenticated. Re-register them with a token the next time the project's config is
        // saved; a failure here must not block the unrelated settings save that triggered it.
        if (!needsWebhookSetup && configAdmin.getJira() != null) {
            Optional<JiraWebhook> existingWebhookOpt = getWebhook(configAdmin.getProjectId(), configAdmin.getJira().getCloudId());
            if (existingWebhookOpt.isPresent() && existingWebhookOpt.get().getHasToken() != Boolean.TRUE) {
                if (getAuthorization(accountId, configAdmin.getJira().getCloudId()).isPresent()) {
                    needsWebhookSetup = true;
                    log.info("Re-registering Jira webhook with a per-project token for project {} cloudId {}",
                            configAdmin.getProjectId(), configAdmin.getJira().getCloudId());
                } else {
                    log.warn("No Jira authorization to replace legacy webhook for project {}, leaving it in place",
                            configAdmin.getProjectId());
                }
            }
        }

        if (needsWebhookSetup) {
            Optional<JiraAuthorization> authOpt = getAuthorization(accountId, configAdmin.getJira().getCloudId());
            if (authOpt.isEmpty()) {
                log.warn("No Jira authorization found for cloudId {}", configAdmin.getJira().getCloudId());
                throw new ApiException(Response.Status.BAD_REQUEST, "Jira authorization expired, please re-authenticate");
            }

            // A webhook that could not be removed earlier would otherwise deliver every event a second time
            removeWebhook(configAdmin.getProjectId(), configAdmin.getJira().getCloudId(), Optional.of(accountId));

            try {
                JiraClient client = jiraClientProvider.getClient(
                        configAdmin.getJira().getCloudId(),
                        authOpt.get().getAccessToken());

                // Register webhook. Jira Cloud does not sign REST-registered webhooks, so the per-project token in
                // the callback URL is the only thing authenticating inbound events (see JiraResource.checkToken).
                if (Strings.isNullOrEmpty(configJiraResource.webhookSecret())) {
                    throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "Jira integration is not configured: webhook secret is missing");
                }
                String webhookUrl = "https://" + configApp.domain() + "/api/v1/webhook/jira/project/"
                        + configAdmin.getProjectId() + "/cloud/" + configAdmin.getJira().getCloudId()
                        + "?token=" + JiraResource.webhookToken(configJiraResource.webhookSecret(), configAdmin.getProjectId(), configAdmin.getJira().getCloudId());

                RegisterWebhookRequest request = RegisterWebhookRequest.builder()
                        .url(webhookUrl)
                        .events(ImmutableList.of(
                                "jira:issue_created",
                                "jira:issue_updated",
                                "jira:issue_deleted",
                                "comment_created",
                                "comment_updated",
                                "comment_deleted"))
                        .filters(ImmutableList.of("project = " + configAdmin.getJira().getProjectKey()))
                        .name("ClearFlask-" + configAdmin.getProjectId())
                        .build();

                var registration = client.getApiClient().registerWebhook(request);

                // Store webhook info
                JiraWebhook webhook = JiraWebhook.builder()
                        .projectId(configAdmin.getProjectId())
                        .cloudId(configAdmin.getJira().getCloudId())
                        .webhookId(registration.getId())
                        .jiraProjectKey(configAdmin.getJira().getProjectKey())
                        .hasToken(true)
                        .accountId(accountId)
                        .build();

                dynamoDoc.getTable(jiraWebhookSchema.tableName())
                        .putItem(jiraWebhookSchema.toItem(webhook));

                log.info("Registered Jira webhook for project {} with cloudId {} projectKey {}",
                        configAdmin.getProjectId(), configAdmin.getJira().getCloudId(),
                        configAdmin.getJira().getProjectKey());

            } catch (IOException e) {
                log.error("Failed to set up Jira webhook for project {} with cloudId {} and projectKey {}. Error: {}",
                        configAdmin.getProjectId(),
                        configAdmin.getJira().getCloudId(),
                        configAdmin.getJira().getProjectKey(),
                        e.getMessage(), e);
                // Don't fail the entire config save just because webhook setup failed
                // The integration can still work for manual syncs
                log.warn("Jira webhook setup failed but allowing config save to proceed - manual sync will still work");
            }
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

        // Any admin of the project may have connected Jira, not only its owner
        Optional<Project> projectOpt = projectStore.getProject(projectId, false);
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
            Optional<JiraAuthorization> authOpt = getAuthorizationWithRefresh(accountId, cloudId);
            if (authOpt.isPresent()) {
                removed |= deleteRemoteWebhook(webhook, authOpt.get());
            }
        }

        if (removed) {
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
            log.warn("Skipping unknown Jira issue {}, Jira needs to be re-authorized to look it up", event.getIssueKey());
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

        // Convert ADF description to Quill
        String descriptionQuill = null;
        if (!Strings.isNullOrEmpty(event.getDescription())) {
            try {
                descriptionQuill = adfQuillConverter.adfToQuill(event.getDescription());
            } catch (Exception e) {
                log.warn("Failed to convert ADF to Quill for issue {}", event.getIssueKey(), e);
                descriptionQuill = adfQuillConverter.plainTextToQuill(
                        "Description conversion failed. View in Jira: " + event.getIssueUrl());
            }
        }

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
        IdeaModel.IdeaModelBuilder builder = idea.toBuilder();
        boolean changed = false;

        // Update title if changed
        if (!Strings.isNullOrEmpty(event.getSummary()) && !event.getSummary().equals(idea.getTitle())) {
            builder.title(event.getSummary());
            changed = true;
        }

        // Update description if changed
        if (!Strings.isNullOrEmpty(event.getDescription())) {
            try {
                String newDesc = adfQuillConverter.adfToQuill(event.getDescription());
                if (!newDesc.equals(idea.getDescriptionAsUnsafeHtml())) {
                    builder.description(newDesc);
                    changed = true;
                }
            } catch (Exception e) {
                log.warn("Failed to convert ADF description for issue {}", event.getIssueKey(), e);
            }
        }

        // Sync status from Jira to ClearFlask
        if (!Strings.isNullOrEmpty(event.getStatus())) {
            if (jiraConfig.getStatusSync() != null
                    && jiraConfig.getStatusSync().getStatusMap() != null) {

                // Create reverse map (Jira status name → CF status ID)
                Map<String, String> reversedMap = jiraConfig.getStatusSync().getStatusMap().entrySet().stream()
                        // Post may be in another category than the one configured now
                        .filter(entry -> project.getStatus(idea.getCategoryId(), entry.getKey()).isPresent())
                        .collect(ImmutableMap.toImmutableMap(Map.Entry::getValue, Map.Entry::getKey, (v1, v2) -> v1));

                String mappedCfStatusId = reversedMap.get(event.getStatus());

                // Fall back to default if no mapping found
                if (mappedCfStatusId == null && jiraConfig.getStatusSync().getDefaultCfStatusId() != null
                        && project.getStatus(idea.getCategoryId(), jiraConfig.getStatusSync().getDefaultCfStatusId()).isPresent()) {
                    mappedCfStatusId = jiraConfig.getStatusSync().getDefaultCfStatusId();
                }

                if (mappedCfStatusId != null
                        && !mappedCfStatusId.equals(idea.getStatusId())
                        && project.getStatus(idea.getCategoryId(), mappedCfStatusId).isPresent()) {
                    builder.statusId(mappedCfStatusId);
                    changed = true;
                    log.info("Synced Jira status '{}' to ClearFlask status '{}' for idea {}",
                            event.getStatus(), mappedCfStatusId, ideaId);
                }
            }
        }

        if (!changed) {
            return Optional.empty();
        }

        IdeaModel updated = builder.build();
        return Optional.of(ideaStore.updateIdea(project.getProjectId(), ideaId,
                IdeaUpdate.builder()
                        .title(updated.getTitle())
                        .description(updated.getDescriptionAsUnsafeHtml())
                        .build()));
    }

    private Optional<IdeaAndIndexingFuture> handleIssueDeleted(Project project, String ideaId) {
        Optional<IdeaModel> ideaOpt = ideaStore.getIdea(project.getProjectId(), ideaId);
        if (ideaOpt.isEmpty()) {
            return Optional.empty();
        }

        if (!Strings.isNullOrEmpty(ideaOpt.get().getMergedToPostId())) {
            log.info("Keeping idea {} for deleted Jira issue, it is merged into another", ideaId);
            return Optional.empty();
        }

        ideaStore.deleteIdea(project.getProjectId(), ideaId, false);
        commentStore.deleteCommentsForIdea(project.getProjectId(), ideaId);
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
                if (!isCommentSyncable(project, jiraConfig, event, ideaOpt.get(), commentId)) {
                    return Optional.empty();
                }
                return handleCommentCreated(project, jiraConfig, event, ideaId, commentId);
            case "comment_updated":
                if (!isCommentSyncable(project, jiraConfig, event, ideaOpt.get(), commentId)) {
                    return Optional.empty();
                }
                return handleCommentUpdated(project, jiraConfig, event, ideaId, commentId);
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
     */
    private boolean isCommentSyncable(Project project,
            com.smotana.clearflask.api.model.Jira jiraConfig,
            JiraCommentEvent event, IdeaModel idea, String commentId) {
        if (Boolean.TRUE.equals(event.getIssueRestricted())) {
            handleIssueRestricted(project, event.getIssueKey(), idea.getIdeaId());
            removeRestrictedComment(project, idea.getIdeaId(), commentId);
            return false;
        }
        if (event.isRestricted()) {
            removeRestrictedComment(project, idea.getIdeaId(), commentId);
            return false;
        }

        // Webhooks may omit the security level of the issue and are not a reliable source for whether a comment is
        // internal, so ask the API
        boolean isKnown = true;
        try {
            if (event.getIssueRestricted() == null) {
                Optional<JiraItemInfo> issueInfoOpt = fetchItemInfo(project, jiraConfig, client -> client.getIssueInfo(event.getIssueKey()));
                if (issueInfoOpt.isPresent() && issueInfoOpt.get().isRestricted()) {
                    handleIssueRestricted(project, event.getIssueKey(), idea.getIdeaId());
                    removeRestrictedComment(project, idea.getIdeaId(), commentId);
                    return false;
                }
                isKnown = issueInfoOpt.isPresent();
            }
            Optional<JiraItemInfo> commentInfoOpt = fetchItemInfo(project, jiraConfig, client ->
                    client.getCommentInfo(event.getIssueKey(), event.getCommentId()));
            if (commentInfoOpt.isPresent()) {
                if (project.getProjectId().equals(commentInfoOpt.get().getOriginProjectId())) {
                    log.debug("Skipping Jira comment {} that was mirrored from ClearFlask", event.getCommentId());
                    return false;
                }
                if (commentInfoOpt.get().isRestricted()) {
                    removeRestrictedComment(project, idea.getIdeaId(), commentId);
                    return false;
                }
            }
            isKnown &= commentInfoOpt.isPresent();
        } catch (IOException ex) {
            log.warn("Skipping Jira comment {} on issue {}, failed to look it up", event.getCommentId(), event.getIssueKey(), ex);
            return false;
        }
        if (isKnown) {
            return true;
        }

        // Without a usable authorization, only sync what is unlikely to be internal, to belong to a post hidden because
        // of its issue, or to be a later edit of a comment that was mirrored from ClearFlask
        boolean isSyncable = JIRA_PROJECT_TYPES_WITHOUT_INTERNAL_COMMENTS.contains(Strings.nullToEmpty(event.getProjectTypeKey()))
                && !IdeaVisibility.PRIVATE.equals(idea.getVisibility())
                && ("comment_created".equals(event.getWebhookEvent())
                || commentStore.getComment(project.getProjectId(), idea.getIdeaId(), commentId).isPresent());
        if (!isSyncable) {
            log.warn("Skipping Jira comment {} on issue {}, Jira needs to be re-authorized to look it up", event.getCommentId(), event.getIssueKey());
        }
        return isSyncable;
    }

    private void removeRestrictedComment(Project project, String ideaId, String commentId) {
        if (commentStore.getComment(project.getProjectId(), ideaId, commentId).isPresent()) {
            commentStore.deleteComment(project.getProjectId(), ideaId, commentId);
            log.info("Removed comment {} of a now restricted Jira comment", commentId);
        }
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
                Optional<JiraAuthorization> authOpt = getAuthorizationWithRefresh(project.getAccountId(), jiraConfig.getCloudId());
                if (authOpt.isEmpty()) {
                    log.warn("No Jira authorization found for project {}", project.getProjectId());
                    return Optional.empty();
                }
                JiraClient client = jiraClientProvider.getClient(jiraConfig.getCloudId(), authOpt.get().getAccessToken());
                if (!client.getRateLimiter().tryAcquire()) {
                    throw new IOException("Jira rate limit hit");
                }
                return Optional.of(fetcher.fetch(client.getApiClient()));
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
            com.smotana.clearflask.api.model.Jira jiraConfig,
            JiraCommentEvent event, String ideaId, String commentId) {

        // Check if comment already exists (idempotency)
        if (commentStore.getComment(project.getProjectId(), ideaId, commentId).isPresent()) {
            log.debug("Comment {} already exists, skipping creation", commentId);
            return Optional.empty();
        }

        // Get or create user
        UserModel user = getCfUserFromJiraUser(
                project.getProjectId(),
                event.getAuthorAccountId(),
                event.getAuthorDisplayName(),
                event.getAuthorEmail());

        // Convert ADF to Quill
        String contentQuill;
        try {
            contentQuill = adfQuillConverter.adfToQuill(event.getBody());
        } catch (Exception e) {
            log.warn("Failed to convert ADF comment body for issue {}", event.getIssueKey(), e);
            contentQuill = adfQuillConverter.plainTextToQuill("(Comment content conversion failed)");
        }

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
            com.smotana.clearflask.api.model.Jira jiraConfig,
            JiraCommentEvent event, String ideaId, String commentId) {

        Optional<CommentModel> commentOpt = commentStore.getComment(project.getProjectId(), ideaId, commentId);
        if (commentOpt.isEmpty()) {
            // Comment created before we synced, create it now
            return handleCommentCreated(project, jiraConfig, event, ideaId, commentId);
        }

        String contentQuill;
        try {
            contentQuill = adfQuillConverter.adfToQuill(event.getBody());
        } catch (Exception e) {
            log.warn("Failed to convert ADF comment body for issue {}", event.getIssueKey(), e);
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
        commentStore.deleteComment(project.getProjectId(), ideaId, commentId);
        log.debug("Deleted comment {} for deleted Jira comment", commentId);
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
                Optional<JiraAuthorization> authOpt = getAuthorizationWithRefresh(
                        project.getAccountId(), jiraConfig.getCloudId());
                if (authOpt.isEmpty()) {
                    log.warn("No Jira authorization found for project {}", project.getProjectId());
                    return Optional.empty();
                }

                JiraClient client = jiraClientProvider.getClient(
                        jiraConfig.getCloudId(), authOpt.get().getAccessToken());

                if (!client.getRateLimiter().tryAcquire()) {
                    log.warn("Jira rate limit hit for project {}", project.getProjectId());
                    return Optional.empty();
                }

                // Convert Quill to ADF
                String descriptionAdf = null;
                if (!Strings.isNullOrEmpty(idea.getDescriptionAsUnsafeHtml())) {
                    descriptionAdf = adfQuillConverter.quillToAdf(idea.getDescriptionAsUnsafeHtml());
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

            } catch (IOException e) {
                log.warn("Failed to create Jira issue for post {}", idea.getIdeaId(), e);
                return Optional.empty();
            }
        });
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
        Optional<JiraIssueRef> jiraRefOpt = extractJiraIssueFromIdeaId(idea.getIdeaId());
        if (jiraRefOpt.isEmpty()) {
            // Only sync ideas created from Jira
            return Futures.immediateFuture(Optional.empty());
        }

        return executor.submit(() -> {
            try {
                Optional<JiraAuthorization> authOpt = getAuthorizationWithRefresh(
                        project.getAccountId(), jiraConfig.getCloudId());
                if (authOpt.isEmpty()) {
                    log.warn("No Jira authorization found for project {}", project.getProjectId());
                    return Optional.empty();
                }

                JiraClient client = jiraClientProvider.getClient(
                        jiraConfig.getCloudId(), authOpt.get().getAccessToken());

                if (!client.getRateLimiter().tryAcquire()) {
                    log.warn("Jira rate limit hit for project {}", project.getProjectId());
                    return Optional.empty();
                }

                // Extract issue key from Jira reference
                String issueKey = jiraRefOpt.get().getIssueKey();
                if (issueKey == null) {
                    return Optional.empty();
                }

                // Format comment with author attribution
                String authorName = user.getName() != null ? user.getName() : "ClearFlask User";
                String commentText = authorName + " wrote:\n\n" + comment.getContentAsText(sanitizer);
                String commentAdf = adfQuillConverter.plainTextToAdf(commentText);

                JiraComment jiraComment = client.getApiClient().addComment(issueKey, commentAdf, project.getProjectId());

                log.info("Created Jira comment {} on issue {} for ClearFlask comment {}",
                        jiraComment.getId(), issueKey, comment.getCommentId());
                return Optional.of(jiraComment);

            } catch (IOException e) {
                log.warn("Failed to create Jira comment for ClearFlask comment {}", comment.getCommentId(), e);
                return Optional.empty();
            }
        });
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
        Optional<JiraIssueRef> jiraRefOpt = extractJiraIssueFromIdeaId(idea.getIdeaId());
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
                Optional<JiraAuthorization> authOpt = getAuthorizationWithRefresh(
                        project.getAccountId(), jiraConfig.getCloudId());
                if (authOpt.isEmpty()) {
                    return Optional.empty();
                }

                JiraClient client = jiraClientProvider.getClient(
                        jiraConfig.getCloudId(), authOpt.get().getAccessToken());

                if (!client.getRateLimiter().tryAcquire()) {
                    return Optional.empty();
                }

                String issueKey = jiraRefOpt.get().getIssueKey();
                if (issueKey == null) {
                    return Optional.empty();
                }

                JiraIssue issue = client.getApiClient().getIssue(issueKey);
                JiraComment responseComment = null;

                // Sync status from ClearFlask to Jira via transition
                if (shouldSyncStatus && idea.getStatusId() != null) {
                    String mappedJiraStatusName = jiraConfig.getStatusSync().getStatusMap().get(idea.getStatusId());

                    // Fall back to default if no mapping found
                    if (mappedJiraStatusName == null && jiraConfig.getStatusSync().getDefaultJiraStatusName() != null) {
                        mappedJiraStatusName = jiraConfig.getStatusSync().getDefaultJiraStatusName();
                    }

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
                    String responseText = "Response from " + authorName + ":\n\n"
                            + idea.getResponseAsText(sanitizer);
                    String responseAdf = adfQuillConverter.plainTextToAdf(responseText);

                    responseComment = client.getApiClient().addComment(issueKey, responseAdf, project.getProjectId());
                    log.info("Added response comment to Jira issue {}", issueKey);
                }

                return Optional.of(new JiraStatusAndOrResponse(issue, Optional.ofNullable(responseComment)));

            } catch (IOException e) {
                log.warn("Failed to sync status/response to Jira for idea {}", idea.getIdeaId(), e);
                return Optional.empty();
            }
        });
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

    private String getIdeaIdForJiraIssue(String projectId, String issueKey, String cloudId) {
        String ideaId = genDeterministicIdeaIdForJiraIssue(issueKey, cloudId);
        String ideaIdFull = genFullIdeaIdForJiraIssue(issueKey, cloudId);
        if (!ideaId.equals(ideaIdFull)
                && (ideaStore.getIdea(projectId, ideaIdFull).isPresent()
                || ideaStore.isImportedIdeaDeleted(projectId, ideaIdFull))) {
            return ideaIdFull;
        }
        return ideaId;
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
