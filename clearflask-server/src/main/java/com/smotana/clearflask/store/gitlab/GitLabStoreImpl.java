// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.gitlab;

import com.amazonaws.services.dynamodbv2.AmazonDynamoDB;
import com.amazonaws.services.dynamodbv2.document.DynamoDB;
import com.amazonaws.services.dynamodbv2.document.RangeKeyCondition;
import com.amazonaws.services.dynamodbv2.document.TableWriteItems;
import com.amazonaws.services.dynamodbv2.document.spec.GetItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.PutItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.QuerySpec;
import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Charsets;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.util.concurrent.*;
import com.google.gson.Gson;
import com.google.gson.JsonIOException;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.*;
import com.smotana.clearflask.store.CommentStore.CommentAndIndexingFuture;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore.IdeaAndIndexingFuture;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.impl.DynamoElasticUserStore;
import com.smotana.clearflask.util.ColorUtil;
import com.smotana.clearflask.util.Extern;
import com.smotana.clearflask.util.MarkdownAndQuillUtil;
import com.smotana.clearflask.util.OAuthUtil;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.resource.GitLabResource;
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.StringUtils;
import org.apache.http.client.entity.UrlEncodedFormEntity;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.message.BasicNameValuePair;
import org.gitlab4j.api.GitLabApi;
import org.gitlab4j.api.GitLabApiException;
import org.gitlab4j.api.models.AccessLevel;
import org.gitlab4j.api.models.Issue;
import org.gitlab4j.api.models.Label;
import org.gitlab4j.api.models.Note;
import org.gitlab4j.api.models.ProjectFilter;
import org.gitlab4j.api.models.ProjectHook;
import org.gitlab4j.api.models.User;
import org.gitlab4j.api.webhook.IssueEvent;
import org.gitlab4j.api.webhook.NoteEvent;
import org.gitlab4j.api.webhook.ReleaseEvent;

import javax.annotation.Nullable;
import javax.ws.rs.core.Response;
import java.awt.*;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider.DYNAMO_WRITE_BATCH_MAX_SIZE;

@Slf4j
@Singleton
public class GitLabStoreImpl extends ManagedService implements GitLabStore {

    public static final String USER_GUID_GITLAB_PREFIX = "gl-";
    /** Not visible in GitLab. Notes are written as whoever connected GitLab, so the author does not tell them apart. */
    private static final String NOTE_MARKER = "<!-- clearflask -->";
    private static final int REFRESHED_ELSEWHERE_MAX_ATTEMPTS = 4;
    private static final Duration REFRESHED_ELSEWHERE_RETRY_DELAY = Duration.ofMillis(500L);

    public interface Config {
        @DefaultValue("true")
        boolean enabled();

        /**
         * Default OAuth client ID for gitlab.com.
         * Users can configure their own for self-hosted instances.
         */
        @DefaultValue("")
        String clientId();

        @DefaultValue("")
        String clientSecret();

        /** The administrator-configured provider to which these OAuth credentials belong. */
        @DefaultValue("https://gitlab.com")
        String oauthInstanceUrl();

        /**
         * How long to keep an authorization since it was last given or refreshed. Refresh tokens of GitLab do not expire
         * and are only used when there is something to sync.
         */
        @DefaultValue("P365D")
        Duration authExpiry();
    }

    @Inject
    private Config config;
    @Inject
    private GitLabResource.Config configGitLabResource;
    @Inject
    private OutboundUrlGuard outboundUrlGuard;
    @Inject
    private Application.Config configApp;
    @Inject
    private Gson gson;
    @Inject
    private GitLabClientProvider gitLabClientProvider;
    @Inject
    private MarkdownAndQuillUtil markdownAndQuillUtil;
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
    private ColorUtil colorUtil;
    @Inject
    private Billing billing;
    @Inject
    private NotificationService notificationService;

    private TableSchema<GitLabAuthorization> gitLabAuthorizationSchema;
    private ListeningExecutorService executor;
    private final Striped<Lock> refreshLocks = Striped.lock(32);

    @Override
    protected void serviceStart() throws Exception {
        gitLabAuthorizationSchema = singleTable.parseTableSchema(GitLabAuthorization.class);

        // Pool only grows past its core size once the queue is full, so the core size is the limit
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                20, 20, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                new ThreadFactoryBuilder().setNameFormat("GitLabStoreImpl-worker-%d").build());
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
    public GitLabAvailableProjects getProjectsForUser(String accountId, String code, String gitlabInstanceUrl) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "GitLab integration is disabled");
        }

        // Validate instance URL to prevent SSRF attacks
        String instanceUrl = validateGitLabInstanceUrl(gitlabInstanceUrl);

        try (CloseableHttpClient client = outboundUrlGuard.newClientBuilder().build()) {
            HttpPost reqAuthorize = new HttpPost(instanceUrl + "/oauth/token");
            reqAuthorize.setHeader("Accept", "application/json");
            reqAuthorize.setEntity(new UrlEncodedFormEntity(ImmutableList.of(
                    new BasicNameValuePair("grant_type", "authorization_code"),
                    new BasicNameValuePair("client_id", config.clientId()),
                    new BasicNameValuePair("client_secret", config.clientSecret()),
                    new BasicNameValuePair("redirect_uri", Application.getUrlScheme(configApp) + configApp.domain() + "/dashboard/settings/project/gitlab"),
                    new BasicNameValuePair("code", code)),
                    Charsets.UTF_8));

            DynamoElasticUserStore.OAuthAuthorizationResponse oAuthResponse;
            try (OutboundUrlGuard.Deadline deadline = outboundUrlGuard.startDeadline();
                 CloseableHttpResponse res = deadline.execute(client, reqAuthorize)) {
                String responseBody = outboundUrlGuard.readBodyBounded(res);

                if (res.getStatusLine().getStatusCode() < 200
                        || res.getStatusLine().getStatusCode() > 299) {
                    log.warn("GitLab OAuth token exchange failed: HTTP {} - Response length: {}",
                            res.getStatusLine().getStatusCode(), responseBody.length());

                    if (res.getStatusLine().getStatusCode() == 401) {
                        throw new ApiException(Response.Status.UNAUTHORIZED,
                                "GitLab authorization failed. The authorization code may have expired or already been used. Please try connecting again.");
                    }
                    throw new ApiException(Response.Status.FORBIDDEN, "Failed to authorize with GitLab");
                }

                log.info("GitLab OAuth token exchange successful for account {}: HTTP {} - Response length: {}",
                        accountId, res.getStatusLine().getStatusCode(), responseBody.length());

                Optional<String> authorizeErrorOpt = OAuthUtil.parseError(responseBody);
                if (authorizeErrorOpt.isPresent()) {
                    log.warn("GitLab rejected the authorization code, url {} error {}",
                            reqAuthorize.getURI(), authorizeErrorOpt.get());
                    throw new ApiException(Response.Status.UNAUTHORIZED, "GitLab rejected the authorization: "
                            + authorizeErrorOpt.get() + " Please try connecting again.");
                }

                try {
                    oAuthResponse = gson.fromJson(responseBody, DynamoElasticUserStore.OAuthAuthorizationResponse.class);
                    log.info("Parsed OAuth response - has access_token: {}, has refresh_token: {}, expires_in: {}",
                            !Strings.isNullOrEmpty(oAuthResponse.getAccessToken()),
                            !Strings.isNullOrEmpty(oAuthResponse.getRefreshToken()),
                            oAuthResponse.getExpiresIn());
                } catch (JsonSyntaxException | JsonIOException | IllegalArgumentException ex) {
                    log.warn("GitLab provider authorization response cannot parse, url {} response status {} body length {}",
                            reqAuthorize.getURI(), res.getStatusLine().getStatusCode(), responseBody.length(), ex);
                    throw new ApiException(Response.Status.BAD_GATEWAY,
                            "GitLab returned a response we did not understand, please try again", ex);
                }
            }

            // Create GitLabApi instance using OAuth2 token
            // IMPORTANT: Must specify TokenType.OAUTH2_ACCESS for OAuth tokens, not PRIVATE (PAT)
            GitLabApi gitLabApi = GitLabClientProviderImpl.withTimeouts(new GitLabApi(instanceUrl, org.gitlab4j.api.Constants.TokenType.OAUTH2_ACCESS, oAuthResponse.getAccessToken()));
            log.info("GitLab API client created successfully for account {}", accountId);

            // Test the token validity first with a simple API call
            try {
                org.gitlab4j.api.models.User currentUser = gitLabApi.getUserApi().getCurrentUser();
                log.info("GitLab token validated successfully for user: {}", currentUser.getUsername());
            } catch (org.gitlab4j.api.GitLabApiException e) {
                log.error("GitLab token validation failed for account {}: {} - {}", accountId, e.getHttpStatus(), e.getMessage());
                throw new ApiException(Response.Status.UNAUTHORIZED, "GitLab authentication failed: " + e.getMessage(), e);
            }

            ImmutableList.Builder<GitLabAvailableProject> projectsBuilder = ImmutableList.builder();
            ImmutableMap.Builder<Long, String> projectIdsBuilder = ImmutableMap.builder();

            // Get projects the user has access to (maintainer or higher for webhook creation)
            log.info("Attempting to fetch GitLab projects for account {} from instance {}", accountId, instanceUrl);
            try {
                // Use Pager to avoid hanging on large datasets
                // Filter to projects where user has at least maintainer access (for webhook creation)
                org.gitlab4j.api.Pager<org.gitlab4j.api.models.Project> pager = gitLabApi.getProjectApi().getProjects(
                        new ProjectFilter()
                                .withMembership(true)
                                .withMinAccessLevel(AccessLevel.MAINTAINER),
                        30);
                while (pager.hasNext()) {
                    for (org.gitlab4j.api.models.Project project : pager.next()) {
                    if (project == null || project.getId() == null) {
                        log.warn("Skipping null project or project with null ID for account {}", accountId);
                        continue;
                    }
                    String projectPath = project.getPathWithNamespace();
                    String projectName = project.getName();
                    if (projectPath == null || projectName == null) {
                        log.warn("Skipping GitLab project {} with null path or name for account {}", project.getId(), accountId);
                        continue;
                    }
                    projectsBuilder.add(new GitLabAvailableProject(
                            project.getId(),
                            projectPath,
                            projectName));
                    projectIdsBuilder.put(project.getId(), instanceUrl);
                    }
                }

                // Store authorization for the fetched projects
                authorizeAccountForProjects(accountId, instanceUrl, projectIdsBuilder.build(),
                        oAuthResponse.getAccessToken(),
                        oAuthResponse.getRefreshToken(),
                        oAuthResponse.getExpiresIn());

                log.info("Successfully fetched {} GitLab projects for account {}", projectsBuilder.build().size(), accountId);
                return new GitLabAvailableProjects(projectsBuilder.build());
            } catch (GitLabApiException ex) {
                int httpStatus = ex.getHttpStatus();
                log.error("GitLab API error when fetching projects: HTTP {} - {}", httpStatus, ex.getMessage(), ex);
                String errorMessage = "Failed to fetch GitLab projects";
                Response.Status status;

                if (httpStatus == 401) {
                    errorMessage = "GitLab authorization failed. Please revoke access in GitLab settings and reconnect.";
                    status = Response.Status.UNAUTHORIZED;
                } else if (httpStatus == 403) {
                    errorMessage = "Insufficient GitLab permissions. Ensure the OAuth app has 'api' and 'read_user' scopes.";
                    status = Response.Status.FORBIDDEN;
                } else {
                    status = Response.Status.BAD_REQUEST;
                }
                throw new ApiException(status, errorMessage + " (HTTP " + httpStatus + ")", ex);
            } catch (ApiException ex) {
                // Re-throw ApiException without wrapping
                throw ex;
            } catch (Exception ex) {
                log.error("Unexpected error when fetching GitLab projects for account {}", accountId, ex);
                throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Unexpected error: " + ex.getMessage(), ex);
            }
        } catch (ApiException ex) {
            // Re-throw ApiException without wrapping
            throw ex;
        } catch (IOException ex) {
            log.error("IO error when communicating with GitLab", ex);
            throw new ApiException(Response.Status.BAD_REQUEST, "Failed to communicate with GitLab: " + ex.getMessage(), ex);
        } catch (Exception ex) {
            log.error("Unexpected error in GitLab integration for account {}", accountId, ex);
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Unexpected error: " + ex.getMessage(), ex);
        }
    }

    private void authorizeAccountForProjects(String accountId, String instanceUrl,
                                              ImmutableMap<Long, String> projectIds,
                                              String accessToken, String refreshToken, Long expiresIn) {
        if (projectIds.isEmpty()) {
            return;
        }
        long expiresAt = expiresIn != null
                ? Instant.now().plusSeconds(expiresIn).getEpochSecond()
                : Instant.now().plus(Duration.ofHours(2)).getEpochSecond();

        Iterables.partition(projectIds.entrySet(), DYNAMO_WRITE_BATCH_MAX_SIZE).forEach(batch -> {
            singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(new TableWriteItems(gitLabAuthorizationSchema.tableName())
                    .withItemsToPut(batch.stream()
                            .map(entry -> new GitLabAuthorization(
                                    accountId,
                                    instanceUrl,
                                    entry.getKey(),
                                    accessToken,
                                    Strings.emptyToNull(refreshToken),
                                    expiresAt,
                                    Strings.isNullOrEmpty(refreshToken)
                                            ? expiresAt : Instant.now().plus(config.authExpiry()).getEpochSecond()))
                            .map(gitLabAuthorizationSchema::toItem)
                            .collect(ImmutableList.toImmutableList()))));
        });
    }

    /**
     * Refreshes an expired GitLab access token using the refresh token.
     * Updates all stored authorizations of the same grant with the new tokens.
     *
     * @param auth The current authorization with refresh token
     * @return A new GitLabAuthorization with refreshed access token
     * @throws ApiException if token refresh fails
     */
    private GitLabAuthorization refreshAccessToken(GitLabAuthorization auth) {
        String instanceUrl = validateGitLabInstanceUrl(auth.getGitlabInstanceUrl());
        // A refresh token can only be used once
        Lock lock = refreshLocks.get(auth.getAccountId());
        lock.lock();
        try {
            GitLabAuthorization current = getStoredAuthorization(auth.getAccountId(), auth.getGitlabInstanceUrl(), auth.getProjectId())
                    .orElse(auth);
            return current.getAccessToken().equals(auth.getAccessToken())
                    ? refreshAccessToken(current, instanceUrl)
                    : current;
        } finally {
            lock.unlock();
        }
    }

    private GitLabAuthorization refreshAccessToken(GitLabAuthorization auth, String instanceUrl) {
        if (Strings.isNullOrEmpty(auth.getRefreshToken())) {
            log.warn("Cannot refresh GitLab token: no refresh token available for account {} instance {}",
                    auth.getAccountId(), auth.getGitlabInstanceUrl());
            throw new ApiException(Response.Status.UNAUTHORIZED,
                    "GitLab authorization expired and cannot be refreshed. Please re-authorize.");
        }

        try (CloseableHttpClient client = outboundUrlGuard.newClientBuilder().build()) {
            HttpPost reqRefresh = new HttpPost(instanceUrl + "/oauth/token");
            reqRefresh.setHeader("Accept", "application/json");
            reqRefresh.setEntity(new UrlEncodedFormEntity(ImmutableList.of(
                    new BasicNameValuePair("grant_type", "refresh_token"),
                    new BasicNameValuePair("client_id", config.clientId()),
                    new BasicNameValuePair("client_secret", config.clientSecret()),
                    new BasicNameValuePair("refresh_token", auth.getRefreshToken())),
                    Charsets.UTF_8));

            DynamoElasticUserStore.OAuthAuthorizationResponse oAuthResponse;
            int refreshStatus;
            String refreshBody;
            try (OutboundUrlGuard.Deadline deadline = outboundUrlGuard.startDeadline();
                 CloseableHttpResponse res = deadline.execute(client, reqRefresh)) {
                refreshStatus = res.getStatusLine().getStatusCode();
                refreshBody = outboundUrlGuard.readBodyBounded(res);
            }
            if (isRefreshTokenRejected(refreshBody)) {
                // May have been used by another server, which is about to store the new tokens
                Optional<GitLabAuthorization> refreshedElsewhereOpt = awaitRefreshedElsewhere(auth);
                if (refreshedElsewhereOpt.isPresent()) {
                    return refreshedElsewhereOpt.get();
                }
                getAuthorizationsOfSameGrant(auth).forEach(other -> replaceAuthorization(auth,
                        other.toBuilder().refreshToken(null).build()));
            }
            if (refreshStatus < 200 || refreshStatus > 299) {
                log.info("GitLab token refresh failed, url {} response status {}",
                        reqRefresh.getURI(), refreshStatus);
                throw new ApiException(Response.Status.UNAUTHORIZED,
                        "Failed to refresh GitLab token. Please re-authorize.");
            }
            Optional<String> refreshErrorOpt = OAuthUtil.parseError(refreshBody);
            if (refreshErrorOpt.isPresent()) {
                log.info("GitLab rejected the refresh token, url {} error {}",
                        reqRefresh.getURI(), refreshErrorOpt.get());
                throw new ApiException(Response.Status.UNAUTHORIZED,
                        "GitLab rejected the stored authorization: " + refreshErrorOpt.get()
                                + " Please re-authorize.");
            }
            try {
                oAuthResponse = gson.fromJson(refreshBody, DynamoElasticUserStore.OAuthAuthorizationResponse.class);
            } catch (JsonSyntaxException | JsonIOException | IllegalArgumentException ex) {
                log.warn("GitLab token refresh response cannot parse, url {} response status {}",
                        reqRefresh.getURI(), refreshStatus, ex);
                throw new ApiException(Response.Status.BAD_GATEWAY,
                        "GitLab returned a response we did not understand, please re-authorize.", ex);
            }

            // Calculate new expiration time
            long newExpiresAt = oAuthResponse.getExpiresIn() != null
                    ? Instant.now().plusSeconds(oAuthResponse.getExpiresIn()).getEpochSecond()
                    : Instant.now().plus(Duration.ofHours(2)).getEpochSecond();

            GitLabAuthorization refreshedAuth = auth.toBuilder()
                    .accessToken(oAuthResponse.getAccessToken())
                    .refreshToken(!Strings.isNullOrEmpty(oAuthResponse.getRefreshToken()) ? oAuthResponse.getRefreshToken() : auth.getRefreshToken())
                    .expiresAt(newExpiresAt)
                    .ttlInEpochSec(Instant.now().plus(config.authExpiry()).getEpochSecond())
                    .build();

            // The previous tokens no longer work for any of them
            replaceAuthorization(auth, refreshedAuth);
            getAuthorizationsOfSameGrant(auth).forEach(other -> replaceAuthorization(auth,
                    refreshedAuth.toBuilder().projectId(other.getProjectId()).build()));

            log.info("Successfully refreshed GitLab access token for account {} instance {}",
                    auth.getAccountId(), auth.getGitlabInstanceUrl());

            return refreshedAuth;
        } catch (ApiException ex) {
            throw ex;
        } catch (IOException ex) {
            log.warn("Failed to refresh GitLab token due to network error", ex);
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "Failed to refresh GitLab token", ex);
        } catch (Exception ex) {
            log.error("Unexpected error refreshing GitLab token for account {} instance {}",
                    auth.getAccountId(), auth.getGitlabInstanceUrl(), ex);
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR,
                    "Refreshing the GitLab authorization failed unexpectedly (" + ex.getClass().getSimpleName()
                            + (Strings.isNullOrEmpty(ex.getMessage()) ? "" : ": " + ex.getMessage())
                            + "). Please re-authorize.", ex);
        }
    }

    /** Anything else, such as wrong credentials of ours, says nothing about the refresh token */
    private boolean isRefreshTokenRejected(String responseBody) {
        try {
            JsonObject response = gson.fromJson(responseBody, JsonObject.class);
            return response != null && response.has("error") && "invalid_grant".equals(response.get("error").getAsString());
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private Optional<GitLabAuthorization> awaitRefreshedElsewhere(GitLabAuthorization auth) {
        for (int attempt = 1; ; attempt++) {
            Optional<GitLabAuthorization> refreshedOpt = getStoredAuthorization(auth.getAccountId(), auth.getGitlabInstanceUrl(), auth.getProjectId())
                    .filter(current -> !current.getAccessToken().equals(auth.getAccessToken()));
            if (refreshedOpt.isPresent() || attempt >= REFRESHED_ELSEWHERE_MAX_ATTEMPTS) {
                return refreshedOpt;
            }
            Uninterruptibles.sleepUninterruptibly(REFRESHED_ELSEWHERE_RETRY_DELAY);
        }
    }

    /** Does nothing if the stored tokens were replaced in the meantime, by another server or by authorizing again */
    private void replaceAuthorization(GitLabAuthorization previous, GitLabAuthorization auth) {
        try {
            gitLabAuthorizationSchema.table().putItem(new PutItemSpec()
                    .withItem(gitLabAuthorizationSchema.toItem(auth))
                    .withConditionExpression("#accessToken = :accessToken")
                    .withNameMap(Map.of("#accessToken", "accessToken"))
                    .withValueMap(Map.of(":accessToken", previous.getAccessToken())));
        } catch (ConditionalCheckFailedException ex) {
            log.debug("GitLab authorization of account {} for GitLab project {} was replaced in the meantime",
                    auth.getAccountId(), auth.getProjectId());
        }
    }

    /** One authorization is stored once for every GitLab project it gives access to */
    private ImmutableList<GitLabAuthorization> getAuthorizationsOfSameGrant(GitLabAuthorization auth) {
        return StreamSupport.stream(gitLabAuthorizationSchema.table().query(new QuerySpec()
                                .withHashKey(gitLabAuthorizationSchema.partitionKey(Map.of(
                                        "accountId", auth.getAccountId())))
                                .withRangeKeyCondition(new RangeKeyCondition(gitLabAuthorizationSchema.rangeKeyName())
                                        .beginsWith(gitLabAuthorizationSchema.rangeValuePartial(Map.of())))
                                .withConsistentRead(true))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(gitLabAuthorizationSchema::fromItem)
                .filter(other -> auth.getGitlabInstanceUrl().equals(other.getGitlabInstanceUrl())
                        && auth.getAccessToken().equals(other.getAccessToken()))
                .collect(ImmutableList.toImmutableList());
    }

    @Override
    public void setupConfigGitLabIntegration(String accountId, Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin) {
        Optional<GitLab> integrationOpt = Optional.ofNullable(configAdmin.getGitlab());
        Optional<GitLab> integrationPreviousOpt = configPrevious.flatMap(c -> Optional.ofNullable(c.getGitlab()));

        // Skip if the same project is still linked, how it is synced is up to us
        if (integrationOpt.isEmpty() || isSameProject(integrationOpt, integrationPreviousOpt)) {
            return;
        }

        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "GitLab integration is disabled");
        }

        String instanceUrl = resolveInstanceUrl(integrationOpt.get().getGitlabInstanceUrl());
        GitLabAuthorization authorization = getAccountAuthorizationForProject(accountId,
                instanceUrl,
                integrationOpt.get().getProjectId())
                .orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED, "Your access to this project is expired, please refresh."));

        // Remove first in case it was created previously
        removeIntegrationWebhook(
                configAdmin.getProjectId(),
                instanceUrl,
                integrationOpt.get().getProjectId());
        linkProject(configAdmin.getProjectId(), authorization);
    }

    @Override
    public void removePreviousGitLabIntegration(Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin) {
        Optional<GitLab> integrationPreviousOpt = configPrevious.flatMap(c -> Optional.ofNullable(c.getGitlab()));
        if (!config.enabled()
                || integrationPreviousOpt.isEmpty()
                || isSameProject(Optional.ofNullable(configAdmin.getGitlab()), integrationPreviousOpt)) {
            return;
        }
        try {
            removeIntegrationWebhook(
                    configAdmin.getProjectId(),
                    resolveInstanceUrl(integrationPreviousOpt.get().getGitlabInstanceUrl()),
                    integrationPreviousOpt.get().getProjectId());
        } catch (Exception ex) {
            log.warn("Failed to remove webhook of previously linked GitLab project, it is removed with its next event. projectId {} gitlabProjectId {}",
                    configAdmin.getProjectId(), integrationPreviousOpt.get().getProjectId(), ex);
        }
    }

    private boolean isSameProject(Optional<GitLab> leftOpt, Optional<GitLab> rightOpt) {
        if (leftOpt.isEmpty() || rightOpt.isEmpty()
                || !leftOpt.get().getProjectId().equals(rightOpt.get().getProjectId())) {
            return false;
        }
        String leftUrl = resolveInstanceUrl(leftOpt.get().getGitlabInstanceUrl());
        String rightUrl = resolveInstanceUrl(rightOpt.get().getGitlabInstanceUrl());
        return leftUrl.equals(rightUrl) || isSameInstance(leftUrl, rightUrl);
    }

    @Override
    public void removeIntegrationConfig(String projectId) {
        projectStore.getProject(projectId, false)
                .map(Project::getVersionedConfigAdmin)
                .map(versionedConfigAdmin -> versionedConfigAdmin.toBuilder()
                        .config(versionedConfigAdmin.getConfig().toBuilder()
                                .gitlab(null)
                                .build())
                        .build())
                .ifPresent(config -> projectStore.updateConfig(
                        projectId,
                        Optional.empty(),
                        config,
                        true));
    }

    @Override
    public void removeIntegrationWebhook(String projectId, @Nullable String gitlabInstanceUrl, long gitlabProjectId) {
        String instanceUrl = resolveInstanceUrl(gitlabInstanceUrl);
        try {
            Optional<GitLabAuthorization> authOpt = getAccountAuthorizationForProjectByProjectId(projectId, instanceUrl, gitlabProjectId);
            if (authOpt.isEmpty()) {
                log.info("No authorization found for webhook removal, projectId {} gitlabProjectId {}", projectId, gitlabProjectId);
                return;
            }

            GitLabAuthorization auth = authOpt.get();

            // Refresh token if expired before making API call
            if (auth.getExpiresAt() < Instant.now().getEpochSecond()) {
                log.info("GitLab access token expired, attempting refresh for webhook removal in project {} gitlabProjectId {}",
                        projectId, gitlabProjectId);
                try {
                    auth = refreshAccessToken(auth);
                } catch (ApiException ex) {
                    log.warn("Failed to refresh expired GitLab token for webhook removal", ex);
                    throw new ApiException(Response.Status.UNAUTHORIZED,
                            "GitLab authorization expired and cannot be refreshed. Please re-authorize.", ex);
                }
            }

            GitLabApi api = GitLabClientProviderImpl.withTimeouts(new GitLabApi(instanceUrl, org.gitlab4j.api.Constants.TokenType.OAUTH2_ACCESS, auth.getAccessToken()));
            URL webhookUrl = getWebhookUrl(projectId, gitlabProjectId);

            for (org.gitlab4j.api.models.ProjectHook hook : api.getProjectApi().getHooks(gitlabProjectId)) {
                if (webhookUrl.toExternalForm().equals(hook.getUrl())) {
                    log.info("Removing GitLab webhook with url {}", webhookUrl);
                    api.getProjectApi().deleteHook(gitlabProjectId, hook.getId());
                }
            }
        } catch (GitLabApiException ex) {
            if (ex.getHttpStatus() == 401 || ex.getHttpStatus() == 403 || ex.getHttpStatus() == 404) {
                log.info("Failed to remove GitLab webhook, no permission for project {} gitlabProjectId {}",
                        projectId, gitlabProjectId);
                return;
            }
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Failed to remove GitLab webhook", ex);
        } catch (MalformedURLException ex) {
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Failed to construct webhook URL", ex);
        }
    }

    private void linkProject(String projectId, GitLabAuthorization authorization) {
        // Check if token is expired and refresh if needed
        if (authorization.getExpiresAt() < Instant.now().getEpochSecond()) {
            log.info("GitLab access token expired, attempting refresh for webhook creation in project {} gitlabProjectId {}",
                    projectId, authorization.getProjectId());
            try {
                authorization = refreshAccessToken(authorization);
            } catch (ApiException ex) {
                log.warn("Failed to refresh expired GitLab token for webhook creation", ex);
                throw new ApiException(Response.Status.UNAUTHORIZED,
                        "GitLab authorization expired and cannot be refreshed. Please re-authorize.", ex);
            }
        }

        GitLabApi api = GitLabClientProviderImpl.withTimeouts(new GitLabApi(authorization.getGitlabInstanceUrl(), org.gitlab4j.api.Constants.TokenType.OAUTH2_ACCESS, authorization.getAccessToken()));
        try {
            URL webhookUrl = getWebhookUrl(projectId, authorization.getProjectId());

            ProjectHook hook = new ProjectHook()
                    .withIssuesEvents(true)
                    .withMergeRequestsEvents(false)
                    .withPushEvents(false)
                    .withNoteEvents(true)
                    .withJobEvents(false)
                    .withPipelineEvents(false)
                    .withWikiPageEvents(false)
                    .withDeploymentEvents(false)
                    .withReleasesEvents(true);

            if (Strings.isNullOrEmpty(configGitLabResource.webhookSecret())) {
                throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "GitLab integration is not configured: webhook secret is missing");
            }
            api.getProjectApi().addHook(
                    authorization.getProjectId(),
                    webhookUrl.toExternalForm(),
                    hook,
                    true,  // enableSslVerification
                    // Per-project token: the customer's GitLab instance never sees the server-wide secret
                    GitLabResource.webhookToken(configGitLabResource.webhookSecret(), projectId, authorization.getProjectId()));
        } catch (GitLabApiException ex) {
            log.warn("Linking GitLab project failed, could not create webhook. projectId {}, authorization {}",
                    projectId, authorization, ex);
            throw new ApiException(Response.Status.BAD_REQUEST, ex.getHttpStatus() == 401 || ex.getHttpStatus() == 403 || ex.getHttpStatus() == 404
                    ? "Could not create GitLab project webhook, you need at least the Maintainer role in the GitLab project"
                    : "Could not create GitLab project webhook", ex);
        } catch (MalformedURLException ex) {
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Failed to construct webhook URL", ex);
        }
    }

    private URL getWebhookUrl(String projectId, long gitlabProjectId) throws MalformedURLException {
        return new URL(Application.getUrlScheme(configApp) + configApp.domain() + "/api" + Application.RESOURCE_VERSION + GitLabResource.WEBHOOK_PATH
                .replace("{projectId}", projectId)
                .replace("{gitlabProjectId}", String.valueOf(gitlabProjectId)));
    }

    private Optional<GitLabAuthorization> getAccountAuthorizationForProject(String accountId, String instanceUrl, long projectId) {
        // Authorizations are stored under the configured spelling of the URL, settings hold what the admin has typed
        String configuredInstanceUrl = resolveInstanceUrl(null);
        return getStoredAuthorizationForProject(accountId, instanceUrl, projectId)
                .or(() -> !configuredInstanceUrl.equals(instanceUrl) && isSameInstance(configuredInstanceUrl, instanceUrl)
                        ? getStoredAuthorizationForProject(accountId, configuredInstanceUrl, projectId)
                        : Optional.empty());
    }

    private Optional<GitLabAuthorization> getStoredAuthorization(String accountId, String instanceUrl, long projectId) {
        return Optional.ofNullable(gitLabAuthorizationSchema.fromItem(gitLabAuthorizationSchema.table().getItem(new GetItemSpec()
                .withPrimaryKey(gitLabAuthorizationSchema.primaryKey(Map.of(
                        "accountId", accountId,
                        "gitlabInstanceUrl", instanceUrl,
                        "projectId", projectId)))
                .withConsistentRead(true))));
    }

    private Optional<GitLabAuthorization> getStoredAuthorizationForProject(String accountId, String instanceUrl, long projectId) {
        return getStoredAuthorization(accountId, instanceUrl, projectId)
                .filter(auth -> {
                    if (auth.getTtlInEpochSec() < Instant.now().getEpochSecond()) {
                        log.debug("DynamoDB has an expired auth session with expiry {}", auth.getTtlInEpochSec());
                        return false;
                    }
                    return true;
                })
                .map(auth -> {
                    // Check if access token is expired and refresh if needed
                    if (auth.getExpiresAt() < Instant.now().getEpochSecond()) {
                        log.info("GitLab access token expired, attempting refresh for account {} instance {}",
                                accountId, instanceUrl);
                        try {
                            return refreshAccessToken(auth);
                        } catch (ApiException ex) {
                            log.warn("Failed to refresh expired GitLab token", ex);
                            // Return null to filter out this expired auth
                            return null;
                        }
                    }
                    return auth;
                })
                .filter(auth -> auth != null);
    }

    private Optional<GitLabAuthorization> getAccountAuthorizationForProjectByProjectId(String cfProjectId, String instanceUrl, long gitlabProjectId) {
        // Any admin of the project may have connected GitLab, not only its owner
        return projectStore.getProject(cfProjectId, false).stream()
                .flatMap(project -> Stream.concat(
                        Stream.of(project.getAccountId()),
                        project.getModel().getAdminsAccountIds().stream()))
                .distinct()
                .flatMap(accountId -> getAccountAuthorizationForProject(accountId, instanceUrl, gitlabProjectId).stream())
                .findFirst();
    }

    @Override
    public Optional<IdeaAndIndexingFuture> glIssueEvent(Project project, IssueEvent issueEvent) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return Optional.empty();
        }

        GitLab integration = project.getGitLabIntegration().get();
        String ideaId = ideaStore.genDeterministicIdeaIdForGitlabIssue(
                issueEvent.getObjectAttributes().getIid(),
                issueEvent.getObjectAttributes().getId(),
                issueEvent.getProject().getId());

        String action = issueEvent.getObjectAttributes().getAction();
        switch (action != null ? action : "") {
            case "open":
                // Same event may be delivered again, long after the post was changed or deleted on the portal
                if (ideaStore.getIdea(project.getProjectId(), ideaId).isPresent()
                        || ideaStore.isImportedIdeaDeleted(project.getProjectId(), ideaId)) {
                    break;
                }
                UserModel user = getCfUserFromGlUser(project.getProjectId(), issueEvent.getUser());
                return Optional.of(ideaStore.createIdeaAndUpvote(new IdeaModel(
                        project.getProjectId(),
                        ideaId,
                        user.getUserId(),
                        user.getName(),
                        user.getIsMod(),
                        user.getPic(),
                        user.getPicUrl(),
                        Instant.now(),
                        issueEvent.getObjectAttributes().getTitle(),
                        markdownAndQuillUtil.markdownToQuill(project.getProjectId(), "gl-new-post", ideaId, issueEvent.getObjectAttributes().getDescription()),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        integration.getCreateWithCategoryId(),
                        ImportedIdeaDefaults.statusId(project, integration.getCreateWithCategoryId(), integration.getInitialStatusId()).orElse(null),
                        ImportedIdeaDefaults.tagIds(project, integration.getCreateWithCategoryId(), integration.getCreateWithTags()),
                        0L,
                        0L,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        ImmutableMap.of(),
                        null,
                        ImmutableSet.of(),
                        ImmutableSet.of(),
                        null,
                        null,
                        ImmutableSet.of(),
                        null,
                        null, // linkedGitHubUrl
                        null, // coverImg
                        null, // visibility
                        null, // adminNotes
                        null))); // externalUrl
            case "reopen":
            case "close":
                Optional<String> switchToStatusOpt = Optional.ofNullable(integration.getStatusSync())
                        .map("reopen".equals(action)
                                ? GitLabStatusSync::getOpenStatus
                                : GitLabStatusSync::getClosedStatus);
                if (switchToStatusOpt.isPresent()) {
                    Optional<IdeaModel> ideaOpt = ideaStore.getIdea(project.getProjectId(), ideaId);
                    if (ideaOpt.isPresent()
                            && !switchToStatusOpt.get().equals(ideaOpt.get().getStatusId())
                            && !isIssueStateOfStatus(integration.getStatusSync(), "close".equals(action), ideaOpt.get().getStatusId())) {
                        // Post may be from before issues were created in another category
                        if (project.getStatus(ideaOpt.get().getCategoryId(), switchToStatusOpt.get()).isEmpty()) {
                            log.info("Not syncing status of GitLab issue, category of the post doesn't have it. projectId {} ideaId {} statusId {}",
                                    project.getProjectId(), ideaId, switchToStatusOpt.get());
                            break;
                        }
                        return Optional.of(ideaStore.updateIdea(project.getProjectId(), ideaId, IdeaUpdateAdmin.builder()
                                .statusId(switchToStatusOpt.get())
                                .build(), Optional.empty()));
                    }
                }
                break;
            case "update":
                boolean updated = false;
                IdeaUpdateAdmin.IdeaUpdateAdminBuilder updateBuilder = IdeaUpdateAdmin.builder();
                // Check if title or description changed
                if (issueEvent.getChanges() != null) {
                    if (issueEvent.getChanges().getTitle() != null) {
                        updateBuilder.title(issueEvent.getObjectAttributes().getTitle());
                        updated = true;
                    }
                    if (issueEvent.getChanges().getDescription() != null) {
                        updateBuilder.description(markdownAndQuillUtil.markdownToQuill(
                                project.getProjectId(), "gl-post", ideaId,
                                issueEvent.getObjectAttributes().getDescription()));
                        updated = true;
                    }
                }
                if (updated && ideaStore.getIdea(project.getProjectId(), ideaId).isPresent()) {
                    return Optional.of(ideaStore.updateIdea(project.getProjectId(), ideaId, updateBuilder.build(), Optional.empty()));
                }
                break;
        }

        return Optional.empty();
    }

    @Override
    public Optional<CommentAndIndexingFuture<?>> glNoteEvent(Project project, NoteEvent noteEvent) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return Optional.empty();
        }

        GitLab integration = project.getGitLabIntegration().get();
        if (integration.getCommentSync() != Boolean.TRUE) {
            return Optional.empty();
        }

        // Only handle notes on issues
        if (noteEvent.getIssue() == null) {
            return Optional.empty();
        }

        // Sent by us, it is already on the portal
        if (Strings.nullToEmpty(noteEvent.getObjectAttributes().getNote()).trim().endsWith(NOTE_MARKER)) {
            return Optional.empty();
        }

        String postId = ideaStore.genDeterministicIdeaIdForGitlabIssue(
                noteEvent.getIssue().getIid(),
                noteEvent.getIssue().getId(),
                noteEvent.getProject().getId());
        String commentId = commentStore.genDeterministicCommentIdForGitlabNote(noteEvent.getObjectAttributes().getId());

        if (ideaStore.getIdea(project.getProjectId(), postId).isEmpty()) {
            return Optional.empty();
        }
        // The event does not tell apart a new note from an edited one
        if (commentStore.getComment(project.getProjectId(), postId, commentId).isEmpty()) {
            UserModel user = getCfUserFromGlUser(project.getProjectId(), noteEvent.getUser());
            return commentStore.createCommentAndUpvoteIfNotExists(new CommentModel(
                    project.getProjectId(),
                    postId,
                    commentId,
                    ImmutableList.of(),
                    0,
                    0L,
                    user.getUserId(),
                    user.getName(),
                    user.getIsMod(),
                    user.getPic(),
                    user.getPicUrl(),
                    Instant.now(),
                    null,
                    markdownAndQuillUtil.markdownToQuill(project.getProjectId(), "gl-new-comment", commentId, noteEvent.getObjectAttributes().getNote()),
                    0,
                    0)).map(Function.identity());
        }

        return commentStore.updateCommentIfNotDeleted(project.getProjectId(), postId, commentId, Instant.now(), CommentUpdate.builder()
                .content(markdownAndQuillUtil.markdownToQuill(project.getProjectId(), "gl-comment", commentId, noteEvent.getObjectAttributes().getNote()))
                .build()).map(Function.identity());
    }

    @Override
    public Optional<IdeaAndIndexingFuture> glReleaseEvent(Project project, ReleaseEvent releaseEvent) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return Optional.empty();
        }

        GitLab integration = project.getGitLabIntegration().get();
        if (Strings.isNullOrEmpty(integration.getCreateReleaseWithCategoryId())) {
            return Optional.empty();
        }

        String ideaId = ideaStore.genDeterministicIdeaIdForGitlabRelease(
                releaseEvent.getId(),
                releaseEvent.getProject().getId());

        String action = releaseEvent.getAction();
        if ("create".equals(action)) {
            Optional<IdeaModel> ideaOpt = ideaStore.getIdea(project.getProjectId(), ideaId);
            if (ideaOpt.isEmpty() && !ideaStore.isImportedIdeaDeleted(project.getProjectId(), ideaId)) {
                UserModel user = userStore.createOrGet(
                        project.getProjectId(),
                        USER_GUID_GITLAB_PREFIX + "release",
                        Optional::empty,
                        () -> Optional.of("Release"),
                        false);

                IdeaAndIndexingFuture ideaAndIndexingFuture = ideaStore.createIdeaAndUpvote(new IdeaModel(
                        project.getProjectId(),
                        ideaId,
                        user.getUserId(),
                        user.getName(),
                        user.getIsMod(),
                        user.getPic(),
                        user.getPicUrl(),
                        Instant.now(),
                        // Name is optional, in which case GitLab shows the tag
                        StringUtils.defaultIfBlank(releaseEvent.getName(), releaseEvent.getTag()),
                        markdownAndQuillUtil.markdownToQuill(project.getProjectId(), "gl-new-release", ideaId, releaseEvent.getDescription(), MarkdownAndQuillUtil.RELEASE_MAX_LENGTH),
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        integration.getCreateReleaseWithCategoryId(),
                        null,
                        ImmutableSet.of(),
                        0L,
                        0L,
                        null,
                        null,
                        null,
                        null,
                        null,
                        null,
                        ImmutableMap.of(),
                        null,
                        ImmutableSet.of(),
                        ImmutableSet.of(),
                        null,
                        null,
                        ImmutableSet.of(),
                        null,
                        null, // linkedGitHubUrl
                        null, // coverImg
                        null, // visibility
                        null, // adminNotes
                        null)); // externalUrl

                if (Boolean.TRUE.equals(integration.getReleaseNotifyAll())) {
                    notificationService.onPostCreated(
                            project,
                            ideaAndIndexingFuture.getIdea(),
                            new NotifySubscribers(
                                    ideaAndIndexingFuture.getIdea().getTitle(),
                                    ideaAndIndexingFuture.getIdea().getDescriptionAsText(sanitizer)),
                            user);
                }
                return Optional.of(ideaAndIndexingFuture);
            }
        }

        return Optional.empty();
    }

    @Override
    public ListenableFuture<Optional<Note>> cfCommentCreatedAsync(Project project, IdeaModel idea, CommentModel comment, UserModel user) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return Futures.immediateFuture(Optional.empty());
        }
        if (!ideaStore.isContentSyncedOutward(project, idea)) {
            return Futures.immediateFuture(Optional.empty());
        }

        Optional<GitLab> integration = project.getGitLabIntegration();
        if (integration.isEmpty() || integration.get().getCommentSync() != Boolean.TRUE) {
            return Futures.immediateFuture(Optional.empty());
        }

        Optional<IdeaStore.GitLabIssueMetadata> gitLabIssueMetadataOpt = getMetadataFromLinkedIdea(project, idea);
        if (gitLabIssueMetadataOpt.isEmpty() || gitLabIssueMetadataOpt.get().getProjectId() != integration.get().getProjectId()) {
            return Futures.immediateFuture(Optional.empty());
        }

        return submit(() -> {
            Optional<CommentModel> parentCommentOpt = Optional.empty();
            if (!comment.getParentCommentIds().isEmpty()) {
                try {
                    parentCommentOpt = commentStore.getComment(project.getProjectId(), idea.getIdeaId(),
                            comment.getParentCommentIds().get(comment.getParentCommentIds().size() - 1));
                } catch (Exception ex) {
                    // Parent comment might not be indexed yet due to eventual consistency
                    log.debug("Could not fetch parent comment (might not be indexed yet): {}", ex.getMessage());
                }
            }

            String instanceUrl = resolveInstanceUrl(integration.get().getGitlabInstanceUrl());
            Optional<GitLabAuthorization> authOpt = getAccountAuthorizationForProjectByProjectId(
                    project.getProjectId(), instanceUrl, integration.get().getProjectId());
            if (authOpt.isEmpty()) {
                log.warn("No GitLab authorization found for project {}", project.getProjectId());
                return Optional.empty();
            }

            GitLabClientProvider.GitLabClient client = gitLabClientProvider.getClient(project.getProjectId(), instanceUrl, authOpt.get().getAccessToken());
            if (!client.getRateLimiter().tryAcquire()) {
                return Optional.empty();
            }

            String postUrl = getPostUrl(project, idea);
            String noteContent = "";
            if (parentCommentOpt.isPresent()) {
                noteContent += markdownAndQuillUtil.markdownQuote(
                        markdownAndQuillUtil.quillToIssueMarkdown(
                                parentCommentOpt.get().getContentSanitized(sanitizer), postUrl));
            }
            noteContent += markdownAndQuillUtil.markdownSign(
                    comment.getAuthorName(),
                    "wrote",
                    markdownAndQuillUtil.quillToIssueMarkdown(comment.getContentSanitized(sanitizer), postUrl));

            try {
                Note note = client.getApi().getNotesApi().createIssueNote(
                        integration.get().getProjectId(),
                        gitLabIssueMetadataOpt.get().getIssueIid(),
                        toNoteText(noteContent));
                return Optional.of(note);
            } catch (GitLabApiException ex) {
                if (ex.getHttpStatus() == 403) {
                    log.error("GitLab API returned 403 Forbidden for project {}. This may indicate " +
                            "insufficient permissions or expired authorization. Please check the GitLab integration settings.",
                            project.getProjectId());
                    // Don't immediately remove config - could be a temporary permission issue
                }
                throw new RuntimeException(ex);
            }
        });
    }

    @Override
    public ListenableFuture<Optional<StatusAndOrResponse>> cfStatusAndOrResponseChangedAsync(Project project, IdeaModel idea, boolean statusChanged, boolean responseChanged) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return Futures.immediateFuture(Optional.empty());
        }
        if (!ideaStore.isSyncedOutward(idea)) {
            return Futures.immediateFuture(Optional.empty());
        }

        if (!statusChanged && !responseChanged) {
            return Futures.immediateFuture(Optional.empty());
        }

        Optional<GitLab> integration = project.getGitLabIntegration();
        if (integration.isEmpty()) {
            return Futures.immediateFuture(Optional.empty());
        }
        boolean syncStatus = integration.get().getStatusSync() != null;
        // The status itself is still synced, without revealing the name of a hidden one
        boolean syncResponse = integration.get().getResponseSync() == Boolean.TRUE
                && ideaStore.isContentSyncedOutward(project, idea);
        if ((!statusChanged || !syncStatus)
                && (!responseChanged || !syncResponse)) {
            return Futures.immediateFuture(Optional.empty());
        }

        Optional<IdeaStore.GitLabIssueMetadata> gitLabIssueMetadataOpt = getMetadataFromLinkedIdea(project, idea);
        if (gitLabIssueMetadataOpt.isEmpty() || gitLabIssueMetadataOpt.get().getProjectId() != integration.get().getProjectId()) {
            return Futures.immediateFuture(Optional.empty());
        }

        return submit(() -> {
            String instanceUrl = resolveInstanceUrl(integration.get().getGitlabInstanceUrl());
            Optional<GitLabAuthorization> authOpt = getAccountAuthorizationForProjectByProjectId(
                    project.getProjectId(), instanceUrl, integration.get().getProjectId());
            if (authOpt.isEmpty()) {
                log.warn("No GitLab authorization found for project {}", project.getProjectId());
                return Optional.empty();
            }

            GitLabClientProvider.GitLabClient client = gitLabClientProvider.getClient(project.getProjectId(), instanceUrl, authOpt.get().getAccessToken());
            if (!client.getRateLimiter().tryAcquire()) {
                return Optional.empty();
            }

            try {
                Issue glIssue = client.getApi().getIssuesApi().getIssue(
                        integration.get().getProjectId(),
                        gitLabIssueMetadataOpt.get().getIssueIid());

                Optional<Note> responseNoteOpt = Optional.empty();

                if (responseChanged
                        && syncResponse
                        && !Strings.isNullOrEmpty(idea.getResponseAsUnsafeHtml())
                        && !Strings.isNullOrEmpty(idea.getResponseAuthorName())) {
                    Note note = client.getApi().getNotesApi().createIssueNote(
                            integration.get().getProjectId(),
                            gitLabIssueMetadataOpt.get().getIssueIid(),
                            toNoteText(markdownAndQuillUtil.markdownSign(
                                    idea.getResponseAuthorName(),
                                    "wrote",
                                    markdownAndQuillUtil.quillToIssueMarkdown(idea.getResponseSanitized(sanitizer), getPostUrl(project, idea)))));
                    responseNoteOpt = Optional.of(note);
                }

                if (statusChanged
                        && syncStatus
                        && !Strings.isNullOrEmpty(idea.getStatusId())) {
                    IdeaStatus statusToSet = project.getStatus(idea.getCategoryId(), idea.getStatusId()).get();

                    // Find or create label
                    Optional<Label> labelToAddOpt = Optional.empty();
                    // Don't reveal a status hidden from public view, only clear the label of the previous one
                    if (statusToSet.getDisablePublicDisplay() != Boolean.TRUE) {
                        labelToAddOpt = client.getApi().getLabelsApi().getProjectLabels(integration.get().getProjectId())
                                .stream()
                                .filter(label -> statusToSet.getName().equals(label.getName()))
                                .findAny();
                        if (labelToAddOpt.isEmpty()) {
                            labelToAddOpt = Optional.of(client.getApi().getLabelsApi().createProjectLabel(
                                    integration.get().getProjectId(),
                                    new Label()
                                            .withName(statusToSet.getName())
                                            .withColor(colorUtil.colorToHex(colorUtil.parseColor(statusToSet.getColor())
                                                    .orElse(Color.BLACK)))
                                            .withDescription("Managed by ClearFlask")));
                        }
                    }

                    // Update issue labels
                    Set<String> categoryAllStatusNames = project.getCategory(idea.getCategoryId()).get().getWorkflow().getStatuses().stream()
                            .map(IdeaStatus::getName)
                            .collect(Collectors.toSet());
                    List<String> currentLabels = glIssue.getLabels();
                    List<String> newLabels = currentLabels.stream()
                            .filter(label -> !categoryAllStatusNames.contains(label))
                            .collect(Collectors.toList());
                    labelToAddOpt.map(Label::getName).ifPresent(newLabels::add);

                    // Validate labels before sending to GitLab
                    validateLabels(newLabels);

                    // Update issue with new labels
                    client.getApi().getIssuesApi().updateIssue(
                            integration.get().getProjectId(),
                            gitLabIssueMetadataOpt.get().getIssueIid(),
                            null, null, null, null, null, String.join(",", newLabels),
                            null, null, null);

                    // Handle close/reopen
                    List<String> closedStatuses = Optional.ofNullable(integration.get().getStatusSync().getClosedStatuses()).orElse(ImmutableList.of());
                    if (!closedStatuses.isEmpty()) {
                        boolean shouldBeClosed = closedStatuses.contains(statusToSet.getStatusId());
                        boolean isClosed = "closed".equals(glIssue.getState());
                        if (shouldBeClosed != isClosed) {
                            if (shouldBeClosed) {
                                client.getApi().getIssuesApi().closeIssue(
                                        integration.get().getProjectId(),
                                        gitLabIssueMetadataOpt.get().getIssueIid());
                            } else {
                                client.getApi().getIssuesApi().updateIssue(
                                        integration.get().getProjectId(),
                                        gitLabIssueMetadataOpt.get().getIssueIid(),
                                        null, null, null, null, null, null,
                                        org.gitlab4j.api.Constants.StateEvent.REOPEN, null, null);
                            }
                        }
                    }

                    // Refresh issue after updates
                    glIssue = client.getApi().getIssuesApi().getIssue(
                            integration.get().getProjectId(),
                            gitLabIssueMetadataOpt.get().getIssueIid());
                }

                return Optional.of(new StatusAndOrResponse(glIssue, responseNoteOpt));
            } catch (GitLabApiException ex) {
                if (ex.getHttpStatus() == 403) {
                    log.error("GitLab API returned 403 Forbidden for project {}. This may indicate " +
                            "insufficient permissions or expired authorization. Please check the GitLab integration settings.",
                            project.getProjectId());
                    // Don't immediately remove config - could be a temporary permission issue
                }
                throw new RuntimeException(ex);
            }
        });
    }

    /**
     * Issue is closed and re-opened also by us following a change of the post status. The post must then keep the
     * status it was given rather than be switched to the one for issues closed and re-opened in GitLab.
     */
    private boolean isIssueStateOfStatus(GitLabStatusSync statusSync, boolean isClosed, @Nullable String statusId) {
        if (statusId == null || statusSync.getClosedStatuses() == null || statusSync.getClosedStatuses().isEmpty()) {
            return false;
        }
        boolean isClosedStatus = statusSync.getClosedStatuses().contains(statusId);
        return isClosed
                ? isClosedStatus
                : !isClosedStatus && !statusId.equals(statusSync.getClosedStatus());
    }

    /** Marks the note as ours, so that it is not taken as a new comment when GitLab reports it back. */
    @VisibleForTesting
    String toNoteText(String markdown) {
        return markdown + "\n\n" + NOTE_MARKER;
    }

    private Optional<IdeaStore.GitLabIssueMetadata> getMetadataFromLinkedIdea(Project project, IdeaModel idea) {
        Optional<IdeaStore.GitLabIssueMetadata> gitLabIssueMetadataOpt = ideaStore.extractGitLabIssueFromIdeaId(idea.getIdeaId());
        if (gitLabIssueMetadataOpt.isEmpty()) {
            return Optional.empty();
        }
        Optional<GitLab> gitLabOpt = project.getGitLabIntegration();
        if (gitLabOpt.isEmpty() || gitLabOpt.get().getProjectId() != gitLabIssueMetadataOpt.get().getProjectId()) {
            return Optional.empty();
        }
        return gitLabIssueMetadataOpt;
    }

    private UserModel getCfUserFromGlUser(String projectId, User glUser) {
        return userStore.importCreateOrGet(
                projectId,
                USER_GUID_GITLAB_PREFIX + glUser.getId(),
                // GitLab sends the text "[REDACTED]" for users without a public email
                () -> Optional.ofNullable(glUser.getEmail()).filter(email -> email.contains("@")),
                () -> Optional.ofNullable(Strings.emptyToNull(glUser.getName())),
                // The email is only as trustworthy as the sender of the webhook
                false);
    }

    /**
     * Validates label content to prevent injection issues.
     * Labels should not contain commas or special characters that could cause parsing issues.
     *
     * @param labels List of labels to validate
     */
    private void validateLabels(List<String> labels) {
        if (labels == null) {
            return;
        }

        for (String label : labels) {
            if (Strings.isNullOrEmpty(label)) {
                continue;
            }

            // Check for characters that could cause issues in comma-separated lists
            if (label.contains(",")) {
                log.warn("Label contains comma, which may cause issues: {}", label);
                // gitlab4j-api should handle this, but warn about it
            }

            // Check for other potentially problematic characters
            if (label.contains("\n") || label.contains("\r") || label.contains("\t")) {
                throw new RuntimeException("Label contains invalid characters (newlines/tabs): " + label);
            }
        }
    }

    /** Projects linked without an instance URL belong to the instance configured by the administrator. */
    private String resolveInstanceUrl(@Nullable String gitlabInstanceUrl) {
        return (Strings.isNullOrEmpty(gitlabInstanceUrl) ? config.oauthInstanceUrl() : gitlabInstanceUrl).replaceAll("/+$", "");
    }

    /**
     * Validates a customer supplied GitLab instance URL before the server talks to it. The gitlab4j client has its own
     * HTTP stack, so the hostname is resolved and checked here right before use rather than inside the client.
     *
     * @throws ApiException if the URL is invalid or points at a non-public address
     */
    private String validateGitLabInstanceUrl(String gitlabInstanceUrl) {
        // Public-address validation alone does not authorize sending our client secret
        // to a caller-supplied OAuth server. Pin both exchange and refresh to config.
        String configured = resolveInstanceUrl(null);
        String requested = resolveInstanceUrl(gitlabInstanceUrl);
        URI trusted;
        URI candidate;
        try {
            trusted = URI.create(configured);
            candidate = URI.create(requested);
        } catch (IllegalArgumentException ex) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Invalid GitLab OAuth provider URL");
        }
        if (!"https".equalsIgnoreCase(trusted.getScheme()) || trusted.getHost() == null
                || trusted.getUserInfo() != null || trusted.getRawQuery() != null || trusted.getRawFragment() != null
                || !"https".equalsIgnoreCase(candidate.getScheme()) || candidate.getHost() == null
                || candidate.getUserInfo() != null || candidate.getRawQuery() != null || candidate.getRawFragment() != null
                || !isSameInstance(configured, requested)) {
            throw new ApiException(Response.Status.BAD_REQUEST, "GitLab instance does not match the configured OAuth provider");
        }
        outboundUrlGuard.validateAndResolve(configured, "GitLab OAuth provider");
        return configured;
    }

    /** Whether two resolved URLs only differ in spelling, such as letter case of the host or an explicit default port. */
    private boolean isSameInstance(String instanceUrl, String otherInstanceUrl) {
        try {
            URI uri = URI.create(instanceUrl);
            URI other = URI.create(otherInstanceUrl);
            return uri.getScheme() != null && uri.getScheme().equalsIgnoreCase(other.getScheme())
                    && uri.getHost() != null && uri.getHost().equalsIgnoreCase(other.getHost())
                    && getEffectivePort(uri) == getEffectivePort(other)
                    && uri.getRawPath().equals(other.getRawPath());
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private int getEffectivePort(URI uri) {
        return uri.getPort() != -1 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
    }

    private String getPostUrl(Project project, IdeaModel idea) {
        return Application.getUrlScheme(configApp) + project.getHostname() + "/post/" + idea.getIdeaId();
    }

    private <T> ListenableFuture<T> submit(Callable<T> task) {
        return executor.submit(() -> {
            try {
                return task.call();
            } catch (Throwable th) {
                log.warn("Failed to complete GitLab Integration task", th);
                throw th;
            }
        });
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(GitLabStore.class).to(GitLabStoreImpl.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                install(OutboundUrlGuard.module());
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(GitLabStoreImpl.class).asEagerSingleton();
            }
        };
    }
}
