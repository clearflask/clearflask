// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.github;

import com.amazonaws.services.dynamodbv2.AmazonDynamoDB;
import com.amazonaws.services.dynamodbv2.document.DynamoDB;
import com.amazonaws.services.dynamodbv2.document.TableWriteItems;
import com.amazonaws.services.dynamodbv2.document.spec.GetItemSpec;
import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Charsets;
import com.google.common.base.Strings;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Iterables;
import com.google.common.util.concurrent.*;
import com.google.gson.Gson;
import com.google.gson.JsonIOException;
import com.google.gson.JsonSyntaxException;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.PathNotFoundException;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.core.ServiceInjector.Environment;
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
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.resource.GitHubResource;
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.StringUtils;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.entity.UrlEncodedFormEntity;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.message.BasicNameValuePair;
import org.apache.http.util.EntityUtils;
import org.kohsuke.github.*;
import org.kohsuke.github.GHEventPayload.Issue;
import org.kohsuke.github.GitHub;
import org.kohsuke.github.GHEventPayload.IssueComment;

import javax.annotation.Nullable;
import javax.ws.rs.core.Response;
import java.awt.*;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider.DYNAMO_WRITE_BATCH_MAX_SIZE;

@Slf4j
@Singleton
public class GitHubStoreImpl extends ManagedService implements GitHubStore {

    public final static String USER_GUID_GITHUB_PREFIX = "gh-";
    private static final String CLEARFLASK_APP_CLIENT_ID = "Iv1.4c1c98e9e6c71cae";

    public interface Config {
        @DefaultValue("true")
        boolean enabled();

        @DefaultValue(CLEARFLASK_APP_CLIENT_ID)
        String clientId();

        @DefaultValue("")
        String clientSecret();

        @DefaultValue("P1D")
        Duration authExpiry();
    }

    @Inject
    private Environment env;
    @Inject
    private Config config;
    @Inject
    private GitHubResource.Config configGitHubResource;
    @Inject
    private Application.Config configApp;
    @Inject
    private Gson gson;
    @Inject
    private GitHubClientProvider gitHubClientProvider;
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

    private final JsonPath changesNameJsonPath = JsonPath.compile("changes.name");
    private final JsonPath changesBodyJsonPath = JsonPath.compile("changes.body");
    private final JsonPath commentAppIdJsonPath = JsonPath.compile("comment.performed_via_github_app.id");
    private TableSchema<GitHubAuthorization> gitHubAuthorizationSchema;
    private ListeningExecutorService executor;
    /** One task at a time for each installation, so that a slow or busy one does not take over the threads. */
    private final LoadingCache<Long, Executor> executorByInstallationId = CacheBuilder.newBuilder()
            .weakValues()
            .build(CacheLoader.from(installationId -> MoreExecutors.newSequentialExecutor(executor)));

    @Override
    protected void serviceStart() throws Exception {
        gitHubAuthorizationSchema = singleTable.parseTableSchema(GitHubAuthorization.class);
        if (isClientIdMissing()) {
            log.warn("GitHub is enabled without the client ID of your GitHub App, repositories cannot be linked."
                    + " Set GitHubStoreImpl$Config.clientId to the same value as githubAppClientId in connect.config.json.");
        }

        executor = MoreExecutors.listeningDecorator(new ThreadPoolExecutor(
                2, Integer.MAX_VALUE, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(),
                new ThreadFactoryBuilder().setNameFormat("GitHubStoreImpl-worker-%d").build()));
    }

    @Override
    protected void serviceStop() throws Exception {
        executor.shutdownNow();
        executor.awaitTermination(30, TimeUnit.SECONDS);
    }

    /** The default belongs to an App that only our own server can use */
    @VisibleForTesting
    boolean isClientIdMissing() {
        return config.enabled() && env.isSelfHostLike() && CLEARFLASK_APP_CLIENT_ID.equals(config.clientId());
    }

    @Extern
    @Override
    public AvailableRepos getReposForUser(String accountId, String code) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "GitHub integration is disabled");
        }
        try (CloseableHttpClient client = HttpClientBuilder.create()
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectTimeout((int) Duration.ofSeconds(10L).toMillis())
                        .setSocketTimeout((int) Duration.ofSeconds(30L).toMillis())
                        .build())
                .build()) {
            HttpPost reqAuthorize = new HttpPost("https://github.com/login/oauth/access_token");
            reqAuthorize.setHeader("Accept", "application/json");
            reqAuthorize.setEntity(new UrlEncodedFormEntity(ImmutableList.of(
                    new BasicNameValuePair("grant_type", "authorization_code"),
                    new BasicNameValuePair("client_id", config.clientId()),
                    new BasicNameValuePair("client_secret", config.clientSecret()),
                    new BasicNameValuePair("redirect_uri", Application.getUrlScheme(configApp) + configApp.domain() + "/dashboard/settings/project/github"),
                    new BasicNameValuePair("code", code)),
                    Charsets.UTF_8));
            int authorizeStatus;
            String authorizeBody;
            try (CloseableHttpResponse res = client.execute(reqAuthorize)) {
                authorizeStatus = res.getStatusLine().getStatusCode();
                authorizeBody = EntityUtils.toString(res.getEntity(), StandardCharsets.UTF_8);
            }
            if (authorizeStatus < 200 || authorizeStatus > 299) {
                log.info("GitHub provider failed authorization for repos, url {} response status {}",
                        reqAuthorize.getURI(), authorizeStatus);
                throw new ApiException(Response.Status.FORBIDDEN, "Failed to authorize");
            }
            Optional<String> authorizeErrorOpt = OAuthUtil.parseError(authorizeBody);
            if (authorizeErrorOpt.isPresent()) {
                log.info("GitHub provider rejected authorization code for repos, error {}", authorizeErrorOpt.get());
                throw new ApiException(Response.Status.FORBIDDEN, "GitHub rejected the authorization: "
                        + authorizeErrorOpt.get() + " Start linking your repository again.");
            }
            DynamoElasticUserStore.OAuthAuthorizationResponse oAuthAuthorizationResponse;
            try {
                oAuthAuthorizationResponse = gson.fromJson(authorizeBody, DynamoElasticUserStore.OAuthAuthorizationResponse.class);
            } catch (JsonSyntaxException | JsonIOException | IllegalArgumentException ex) {
                log.warn("GitHub provider authorization response cannot parse, url {} response status {}",
                        reqAuthorize.getURI(), authorizeStatus, ex);
                throw new ApiException(Response.Status.BAD_GATEWAY, "GitHub returned a response we did not understand, please try again", ex);
            }
            GitHub userClient = gitHubClientProvider.getOauthClient(oAuthAuthorizationResponse.getAccessToken());
            ImmutableList<AvailableRepo> availableRepos = getAdministeredRepos(userClient);
            authorizeAccountForRepos(accountId, availableRepos.stream().collect(ImmutableMap.toImmutableMap(
                    AvailableRepo::getRepositoryId,
                    AvailableRepo::getInstallationId)));
            return new AvailableRepos(availableRepos);
        } catch (ApiException ex) {
            throw ex;
        } catch (HttpException ex) {
            log.warn("GitHub refused a repo listing call for accountId {}, response status {}",
                    accountId, ex.getResponseCode(), ex);
            throw toApiException(Response.Status.FORBIDDEN,
                    "GitHub refused the request with status " + ex.getResponseCode()
                            + ". Check the app is still installed on your repository, then link it again.", ex);
        } catch (IOException ex) {
            log.warn("GitHub repo listing could not reach GitHub for accountId {}", accountId, ex);
            throw new ApiException(Response.Status.BAD_GATEWAY,
                    "Could not reach GitHub, please try again", ex);
        } catch (Exception ex) {
            if (GitHubClientProviderImpl.isRateLimited(ex)) {
                log.warn("GitHub repo listing hit a rate limit for accountId {}", accountId, ex);
                throw rateLimitedApiException(ex);
            }
            // This endpoint is admin-only, so the detail is safe to show and saves a support round-trip
            log.error("GitHub repo listing failed unexpectedly for accountId {}", accountId, ex);
            throw new ApiException(Response.Status.INTERNAL_SERVER_ERROR,
                    "Linking GitHub failed unexpectedly (" + ex.getClass().getSimpleName()
                            + (Strings.isNullOrEmpty(ex.getMessage()) ? "" : ": " + ex.getMessage())
                            + "). Please report this to support.", ex);
        }
    }

    /**
     * An installation covers repositories the user may not even see, and linking acts with the app's own access.
     * Only repositories the user administers qualify, same as what GitHub requires for creating a webhook.
     */
    @VisibleForTesting
    ImmutableList<AvailableRepo> getAdministeredRepos(GitHub userClient) throws IOException {
        ImmutableList.Builder<AvailableRepo> availableReposBuilder = ImmutableList.builder();
        for (GHAppInstallation installation : userClient.getMyself().getAppInstallations()) {
            for (GHRepository repository : GHUserInstallationRepositories.list(userClient, installation.getId())) {
                if (!repository.hasAdminAccess()) {
                    continue;
                }
                availableReposBuilder.add(new AvailableRepo(
                        installation.getId(),
                        repository.getId(),
                        repository.getFullName()));
            }
        }
        return availableReposBuilder.build();
    }

    private void authorizeAccountForRepos(String accountId, ImmutableMap<Long, Long> repositoryAndInstallationIds) {
        if (repositoryAndInstallationIds.isEmpty()) {
            return;
        }
        Iterables.partition(repositoryAndInstallationIds.entrySet(), DYNAMO_WRITE_BATCH_MAX_SIZE).forEach(batch -> {
            singleTable.retryUnprocessed(dynamoDoc.batchWriteItem(new TableWriteItems(gitHubAuthorizationSchema.tableName())
                    .withItemsToPut(batch.stream()
                            .map(entry -> new GitHubAuthorization(
                                    accountId,
                                    entry.getValue(),
                                    entry.getKey(),
                                    Instant.now().plus(config.authExpiry()).getEpochSecond()))
                            .map(gitHubAuthorizationSchema::toItem)
                            .collect(ImmutableList.toImmutableList()))));
        });
    }

    @Override
    public void setupConfigGitHubIntegration(String accountId, Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin) {
        Optional<com.smotana.clearflask.api.model.GitHub> integrationOpt = Optional.ofNullable(configAdmin.getGithub());
        Optional<com.smotana.clearflask.api.model.GitHub> integrationPreviousOpt = configPrevious.flatMap(c -> Optional.ofNullable(c.getGithub()));

        // Skip if the same repository is still linked, how it is synced is up to us
        if (integrationOpt.isEmpty() || isSameRepository(integrationOpt, integrationPreviousOpt)) {
            return;
        }

        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "GitHub integration is disabled");
        }

        GitHubAuthorization authorization = getAccountAuthorizationForRepo(accountId,
                integrationOpt.get().getRepositoryId(),
                integrationOpt.get().getInstallationId())
                .orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED, "Your access to this repository is expired, please refresh."));

        // Remove first in case it was created previously
        removeIntegrationWebhook(
                configAdmin.getProjectId(),
                integrationOpt.get().getInstallationId(),
                integrationOpt.get().getRepositoryId());
        linkRepository(configAdmin.getProjectId(), authorization);
    }

    @Override
    public void removePreviousGitHubIntegration(Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin) {
        Optional<com.smotana.clearflask.api.model.GitHub> integrationPreviousOpt = configPrevious.flatMap(c -> Optional.ofNullable(c.getGithub()));
        if (!config.enabled()
                || integrationPreviousOpt.isEmpty()
                || isSameRepository(Optional.ofNullable(configAdmin.getGithub()), integrationPreviousOpt)) {
            return;
        }
        try {
            removeIntegrationWebhook(
                    configAdmin.getProjectId(),
                    integrationPreviousOpt.get().getInstallationId(),
                    integrationPreviousOpt.get().getRepositoryId());
        } catch (Exception ex) {
            log.warn("Failed to remove webhook of previously linked repository, it is removed with its next event. projectId {} repositoryId {}",
                    configAdmin.getProjectId(), integrationPreviousOpt.get().getRepositoryId(), ex);
        }
    }

    private boolean isSameRepository(Optional<com.smotana.clearflask.api.model.GitHub> leftOpt, Optional<com.smotana.clearflask.api.model.GitHub> rightOpt) {
        return leftOpt.isPresent() && rightOpt.isPresent()
                && leftOpt.get().getRepositoryId().equals(rightOpt.get().getRepositoryId())
                && leftOpt.get().getInstallationId().equals(rightOpt.get().getInstallationId());
    }

    @Override
    public void removeIntegrationConfig(String projectId) {
        projectStore.getProject(projectId, false)
                .map(Project::getVersionedConfigAdmin)
                .map(versionedConfigAdmin -> versionedConfigAdmin.toBuilder()
                        .config(versionedConfigAdmin.getConfig().toBuilder()
                                .github(null)
                                .build())
                        .build())
                .ifPresent(config -> projectStore.updateConfig(
                        projectId,
                        Optional.empty(),
                        config,
                        true));
    }

    @Override
    public void removeIntegrationWebhook(String projectId, long installationId, long repositoryId) {
        try {
            GHRepository repository = gitHubClientProvider.getInstallationClient(installationId)
                    .getClient()
                    .getRepositoryById(repositoryId);
            URL webhookUrl = getWebhookUrl(projectId, installationId, repositoryId);
            for (GHHook hook : repository.getHooks()) {
                if (!webhookUrl.toExternalForm().equals(hook.getConfig().get("url"))) {
                    continue;
                }
                log.info("Removing webhook with url {}", webhookUrl);
                hook.delete();
            }
        } catch (FileNotFoundException ex) {
            // How the client reports a 404
            log.info("Failed to remove webhook, app was uninstalled or repository is gone for project {} installation {} repository {}",
                    projectId, installationId, repositoryId);
        } catch (HttpException ex) {
            if (ex.getResponseCode() == 403 || ex.getResponseCode() == 404 || ex.getResponseCode() == 410) {
                log.info("Failed to remove webhook, no permission to do so for project {} installation {} repository {}",
                        projectId, installationId, repositoryId);
                return;
            }
            throw toApiException(Response.Status.INTERNAL_SERVER_ERROR, "Failed to remove webhook", ex);
        } catch (IOException ex) {
            throw toApiException(Response.Status.INTERNAL_SERVER_ERROR, "Failed to remove webhook", ex);
        }
    }

    private void linkRepository(String projectId, GitHubAuthorization authorization) {
        if (Strings.isNullOrEmpty(configGitHubResource.webhookSecret())) {
            // Without a secret every inbound event would be rejected, so refuse the link up front
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "GitHub integration is not configured: webhook secret is missing");
        }
        GitHub installationClient;
        try {
            installationClient = gitHubClientProvider.getInstallationClient(authorization.getInstallationId()).getClient();
        } catch (IOException ex) {
            throw toApiException(Response.Status.UNAUTHORIZED, "Access denied on GitHub Installation", ex);
        }
        GHRepository repository;
        try {
            repository = installationClient.getRepositoryById(authorization.getRepositoryId());
        } catch (IOException ex) {
            log.warn("Linking repo failed, could not get repository by id. projectId {}, authorization {}",
                    projectId, authorization, ex);
            throw toApiException(Response.Status.BAD_REQUEST, "Could not access GitHub repository", ex);
        }
        try {
            repository.createHook(
                    "web",
                    ImmutableMap.of(
                            "url", getWebhookUrl(
                                    projectId,
                                    authorization.getInstallationId(),
                                    authorization.getRepositoryId())
                                    .toExternalForm(),
                            "content_type", "json",
                            // You cannot retrieve a secret after it is set,
                            // it is safe to use the same secret as App webhook
                            "secret", configGitHubResource.webhookSecret()),
                    ImmutableSet.of(
                            GHEvent.ISSUES,
                            GHEvent.ISSUE_COMMENT,
                            GHEvent.RELEASE),
                    true);
        } catch (IOException ex) {
            log.warn("Linking repo failed, could not create webhook. projectId {}, authorization {}",
                    projectId, authorization, ex);
            throw toApiException(Response.Status.BAD_REQUEST, "Could not create GitHub repository webhook", ex);
        }
    }

    private ApiException toApiException(Response.Status status, String userFacingMessage, IOException ex) {
        return GitHubClientProviderImpl.isRateLimited(ex)
                ? rateLimitedApiException(ex)
                : new ApiException(status, userFacingMessage, ex);
    }

    private ApiException rateLimitedApiException(Exception ex) {
        return new ApiException(Response.Status.SERVICE_UNAVAILABLE, "GitHub is limiting requests to your repository, please try again later", ex);
    }

    private URL getWebhookUrl(String projectId, long installationId, long repositoryId) throws MalformedURLException {
        return new URL(Application.getUrlScheme(configApp) + configApp.domain() + "/api" + Application.RESOURCE_VERSION + GitHubResource.REPO_WEBHOOK_PATH
                .replace("{projectId}", projectId)
                .replace("{installationId}", String.valueOf(installationId))
                .replace("{repositoryId}", String.valueOf(repositoryId)));
    }

    private Optional<GitHubAuthorization> getAccountAuthorizationForRepo(String accountId, long repositoryId, long installationId) {
        return Optional.ofNullable(gitHubAuthorizationSchema.fromItem(gitHubAuthorizationSchema.table().getItem(new GetItemSpec()
                        .withPrimaryKey(gitHubAuthorizationSchema.primaryKey(Map.of(
                                "accountId", accountId,
                                "repositoryId", repositoryId))))))
                .filter(auth -> auth.getInstallationId() == installationId)
                .filter(auth -> {
                    if (auth.getTtlInEpochSec() < Instant.now().getEpochSecond()) {
                        log.debug("DynamoDB has an expired auth session with expiry {}", auth.getTtlInEpochSec());
                        return false;
                    }
                    return true;
                });
    }

    @Override
    public Optional<IdeaAndIndexingFuture> ghIssueEvent(Project project, Issue ghIssue) throws IOException {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return Optional.empty();
        }
        com.smotana.clearflask.api.model.GitHub integration = project.getGitHubIntegration().get();
        String ideaId = ideaStore.genDeterministicIdeaIdForGithubIssue(ghIssue.getIssue().getNumber(), ghIssue.getIssue().getId(), ghIssue.getRepository().getId());
        switch (ghIssue.getAction()) {
            case "opened":
                // Same event may be delivered again, long after the post was changed or deleted on the portal
                if (ideaStore.getIdea(project.getProjectId(), ideaId).isPresent()
                        || ideaStore.isImportedIdeaDeleted(project.getProjectId(), ideaId)) {
                    break;
                }
                UserModel user = getCfUserFromGhUser(project.getProjectId(), ghIssue.getIssue().getUser());
                return Optional.of(ideaStore.createIdeaAndUpvote(new IdeaModel(
                        project.getProjectId(),
                        ideaId,
                        user.getUserId(),
                        user.getName(),
                        user.getIsMod(),
                        user.getPic(),
                        user.getPicUrl(),
                        Instant.now(),
                        ghIssue.getIssue().getTitle(),
                        markdownAndQuillUtil.markdownToQuill(project.getProjectId(), "gh-new-post", ideaId, ghIssue.getIssue().getBody()),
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
                        ghIssue.getIssue().getHtmlUrl().toExternalForm(),
                        null,
                        null,  // visibility
                        null, // adminNotes
                        null))); // externalUrl
            case "reopened":
            case "closed":
                // Follows a change of status on the portal, which may have changed again by now
                if (isSentByOurApp(ghIssue)) {
                    break;
                }
                Optional<String> switchToStatusOpt = Optional.ofNullable(integration.getStatusSync())
                        .map("reopened".equals(ghIssue.getAction())
                                ? GitHubStatusSync::getOpenStatus
                                : GitHubStatusSync::getClosedStatus);
                if (switchToStatusOpt.isPresent()) {
                    Optional<IdeaModel> ideaOpt = ideaStore.getIdea(project.getProjectId(), ideaId);
                    if (ideaOpt.isPresent()
                            && !switchToStatusOpt.get().equals(ideaOpt.get().getStatusId())
                            && !isIssueStateOfStatus(integration.getStatusSync(), "closed".equals(ghIssue.getAction()), ideaOpt.get().getStatusId())) {
                        // Post may be from before issues were created in another category
                        if (project.getStatus(ideaOpt.get().getCategoryId(), switchToStatusOpt.get()).isEmpty()) {
                            log.info("Not syncing status of GitHub issue, category of the post doesn't have it. projectId {} ideaId {} statusId {}",
                                    project.getProjectId(), ideaId, switchToStatusOpt.get());
                            break;
                        }
                        return Optional.of(ideaStore.updateIdea(project.getProjectId(), ideaId, IdeaUpdateAdmin.builder()
                                .statusId(switchToStatusOpt.get())
                                .build(), Optional.empty()));
                    }
                }
                break;
            case "edited":
                boolean updated = false;
                IdeaUpdateAdmin.IdeaUpdateAdminBuilder updateBuilder = IdeaUpdateAdmin.builder();
                if (ghIssue.getChanges().getTitle() != null) {
                    updateBuilder.title(ghIssue.getIssue().getTitle());
                    updated = true;
                }
                if (ghIssue.getChanges().getBody() != null) {
                    updateBuilder.description(markdownAndQuillUtil.markdownToQuill(project.getProjectId(), "gh-post", ideaId, ghIssue.getIssue().getBody()));
                    updated = true;
                }
                if (updated && ideaStore.getIdea(project.getProjectId(), ideaId).isPresent()) {
                    return Optional.of(ideaStore.updateIdea(project.getProjectId(), ideaId, updateBuilder.build(), Optional.empty()));
                }
                break;
            case "deleted":
                try {
                    boolean isMerged = ideaStore.getIdea(project.getProjectId(), ideaId)
                            .map(IdeaModel::getMergedToPostId)
                            .isPresent();
                    ideaStore.deleteIdea(project.getProjectId(), ideaId, true);
                    if (!isMerged) {
                        // Otherwise comments are part of the discussion of the parent post
                        commentStore.deleteCommentsForIdea(project.getProjectId(), ideaId);
                    }
                    billing.recordUsage(Billing.UsageType.POST_DELETED, project.getAccountId(), project.getProjectId());
                } catch (ConditionalCheckFailedException ex) {
                    // Issue was probably created before integration was setup and doesn't exist
                }
                break;
        }

        return Optional.empty();
    }

    @Override
    public Optional<CommentAndIndexingFuture<?>> ghIssueCommentEvent(Project project, IssueComment ghIssueComment, String payload) throws IOException {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return Optional.empty();
        }

        com.smotana.clearflask.api.model.GitHub integration = project.getGitHubIntegration().get();
        if (integration.getCommentSync() != Boolean.TRUE) {
            return Optional.empty();
        }

        String postId = ideaStore.genDeterministicIdeaIdForGithubIssue(ghIssueComment.getIssue().getNumber(), ghIssueComment.getIssue().getId(), ghIssueComment.getRepository().getId());
        String commentId = commentStore.genDeterministicCommentIdForGithubIssueComment(ghIssueComment.getComment().getId());
        switch (ghIssueComment.getAction()) {
            case "created":
            case "edited":
                if (isPostedByOurApp(payload)) {
                    // Mirrored from ClearFlask, the original comment is already here
                    return Optional.empty();
                }
                if (ideaStore.getIdea(project.getProjectId(), postId).isEmpty()) {
                    break;
                }
                if (commentStore.getComment(project.getProjectId(), postId, commentId).isEmpty()) {
                    UserModel user = getCfUserFromGhUser(project.getProjectId(), ghIssueComment.getComment().getUser());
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
                            markdownAndQuillUtil.markdownToQuill(project.getProjectId(), "gh-new-comment", commentId, ghIssueComment.getComment().getBody()),
                            0,
                            0)).map(Function.identity());
                } else if ("edited".equals(ghIssueComment.getAction())) {
                    // GitHub client is missing "changes" parsing so we cannot do:
                    // ghIssueComment.getChanges().getBody()
                    // https://github.com/hub4j/github-api/issues/1243
                    // Need to extract it ourselves here
                    boolean bodyChanged = jsonPathExists(changesBodyJsonPath, payload);
                    if (bodyChanged) {
                        return commentStore.updateCommentIfNotDeleted(project.getProjectId(), postId, commentId, ghIssueComment.getComment().getUpdatedAt().toInstant(), CommentUpdate.builder()
                                .content(markdownAndQuillUtil.markdownToQuill(project.getProjectId(), "gh-comment", commentId, ghIssueComment.getComment().getBody())).build())
                                .map(Function.identity());
                    }
                }
                break;
            case "deleted":
                try {
                    return Optional.of(commentStore.markAsDeletedComment(project.getProjectId(), postId, commentId));
                } catch (ConditionalCheckFailedException ex) {
                    // Issue comment was probably created before integration was setup and doesn't exist
                }
                break;
        }

        return Optional.empty();
    }

    @Override
    public Optional<IdeaAndIndexingFuture> ghReleaseEvent(Project project, GHEventPayload.Release ghRelease, String payload) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return Optional.empty();
        }
        com.smotana.clearflask.api.model.GitHub integration = project.getGitHubIntegration().get();
        // Name is optional, in which case GitHub shows the tag
        String title = StringUtils.defaultIfBlank(ghRelease.getRelease().getName(), ghRelease.getRelease().getTagName());
        String ideaId = ideaStore.genDeterministicIdeaIdForGithubRelease(ghRelease.getRelease().getId(), ghRelease.getRepository().getId());
        switch (ghRelease.getAction()) {
            case "published":
            case "released":
            case "edited":
                // Changes to a draft are sent too
                if (ghRelease.getRelease().isDraft()) {
                    break;
                }
                Optional<IdeaModel> ideaOpt = ideaStore.getIdea(project.getProjectId(), ideaId);
                if (ideaOpt.isEmpty()) {
                    // Release may be from long before the repository was linked if it is only edited now
                    if ("edited".equals(ghRelease.getAction())
                            || Strings.isNullOrEmpty(integration.getCreateReleaseWithCategoryId())
                            || ideaStore.isImportedIdeaDeleted(project.getProjectId(), ideaId)) {
                        break;
                    }
                    UserModel user = getCfUserFromGhUser(project.getProjectId(), ghRelease.getSender());
                    IdeaAndIndexingFuture ideaAndIndexingFuture = ideaStore.createIdeaAndUpvote(new IdeaModel(
                            project.getProjectId(),
                            ideaId,
                            user.getUserId(),
                            user.getName(),
                            user.getIsMod(),
                            user.getPic(),
                            user.getPicUrl(),
                            Instant.now(),
                            title,
                            markdownAndQuillUtil.markdownToQuill(project.getProjectId(), "gh-new-post", ideaId, ghRelease.getRelease().getBody(), MarkdownAndQuillUtil.RELEASE_MAX_LENGTH),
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
                            ghRelease.getRelease().getHtmlUrl().toExternalForm(),
                            null,
                            null,  // visibility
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
                } else if ("edited".equals(ghRelease.getAction())) {
                    boolean updated = false;
                    IdeaUpdateAdmin.IdeaUpdateAdminBuilder updateBuilder = IdeaUpdateAdmin.builder();
                    // GitHub client is missing "changes" parsing so we cannot do:
                    // ghRelease.getChanges().getBody()
                    // https://github.com/hub4j/github-api/issues/1243
                    // Need to extract it ourselves here
                    if (jsonPathExists(changesNameJsonPath, payload)) {
                        updateBuilder.title(title);
                        updated = true;
                    }
                    String bodyQuill = markdownAndQuillUtil.markdownToQuill(project.getProjectId(), "gh-new-post", ideaId, ghRelease.getRelease().getBody(), MarkdownAndQuillUtil.RELEASE_MAX_LENGTH);
                    if (jsonPathExists(changesBodyJsonPath, payload)) {
                        updateBuilder.description(bodyQuill);
                        updated = true;
                    }
                    if (updated) {
                        return Optional.of(ideaStore.updateIdea(project.getProjectId(), ideaId, updateBuilder.build(), Optional.empty()));
                    }
                }
                break;
        }

        return Optional.empty();
    }

    @Override
    public ListenableFuture<Optional<GHIssueComment>> cfCommentCreatedAsync(Project project, IdeaModel idea, CommentModel comment, UserModel user) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return Futures.immediateFuture(Optional.empty());
        }
        if (!ideaStore.isContentSyncedOutward(project, idea)) {
            return Futures.immediateFuture(Optional.empty());
        }

        Optional<com.smotana.clearflask.api.model.GitHub> integration = project.getGitHubIntegration();
        if (integration.isEmpty() || integration.get().getCommentSync() != Boolean.TRUE) {
            return Futures.immediateFuture(Optional.empty());
        }

        Optional<IdeaStore.GitHubIssueMetadata> gitHubIssueMetadataOpt = getMetadataFromLinkedIdea(project, idea);
        if (gitHubIssueMetadataOpt.isEmpty() || gitHubIssueMetadataOpt.get().getRepositoryId() != integration.get().getRepositoryId()) {
            return Futures.immediateFuture(Optional.empty());
        }

        return submit(integration.get().getInstallationId(), () -> {
            Optional<CommentModel> parentCommentOpt = comment.getParentCommentIds().isEmpty() ? Optional.empty()
                    : commentStore.getComment(project.getProjectId(), idea.getIdeaId(),
                    comment.getParentCommentIds().get(comment.getParentCommentIds().size() - 1));

            GitHubClientProvider.GitHubInstallation installation = gitHubClientProvider.getInstallationClient(integration.get().getInstallationId());
            if (!installation.getRateLimiter().tryAcquire()) {
                return Optional.empty();
            }

            GHRepository repository;
            try {
                repository = installation.getClient().getRepositoryById(integration.get().getRepositoryId());
            } catch (HttpException ex) {
                if (ex.getResponseCode() == 403) {
                    // Turns out we don't have permission anymore, unlink this repo
                    removeIntegrationConfig(project.getProjectId());
                }
                throw ex;
            }

            String postUrl = getPostUrl(project, idea);
            String commentContent = "";
            if (parentCommentOpt.isPresent()) {
                commentContent += markdownAndQuillUtil.markdownQuote(
                        markdownAndQuillUtil.quillToIssueMarkdown(
                                parentCommentOpt.get().getContentSanitized(sanitizer), postUrl));
            }
            commentContent += markdownAndQuillUtil.markdownSign(
                    comment.getAuthorName(),
                    "wrote",
                    markdownAndQuillUtil.quillToIssueMarkdown(comment.getContentSanitized(sanitizer), postUrl));

            GHIssueComment ghIssueComment = repository.getIssue((int) gitHubIssueMetadataOpt.get().getIssueNumber())
                    .comment(commentContent);
            return Optional.of(ghIssueComment);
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

        Optional<com.smotana.clearflask.api.model.GitHub> integration = project.getGitHubIntegration();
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

        Optional<IdeaStore.GitHubIssueMetadata> gitHubIssueMetadataOpt = getMetadataFromLinkedIdea(project, idea);
        if (gitHubIssueMetadataOpt.isEmpty() || gitHubIssueMetadataOpt.get().getRepositoryId() != integration.get().getRepositoryId()) {
            return Futures.immediateFuture(Optional.empty());
        }

        return submit(integration.get().getInstallationId(), () -> {
            GitHubClientProvider.GitHubInstallation installation = gitHubClientProvider.getInstallationClient(integration.get().getInstallationId());
            if (!installation.getRateLimiter().tryAcquire()) {
                return Optional.empty();
            }

            GHRepository repository;
            try {
                repository = installation.getClient().getRepositoryById(gitHubIssueMetadataOpt.get().getRepositoryId());
            } catch (HttpException ex) {
                if (ex.getResponseCode() == 403) {
                    // Turns out we don't have permission anymore, unlink this repo
                    removeIntegrationConfig(project.getProjectId());
                }
                throw ex;
            }

            GHIssue ghIssue = repository.getIssue((int) gitHubIssueMetadataOpt.get().getIssueNumber());
            Optional<GHIssueComment> responseCommentOpt = Optional.empty();
            if (responseChanged
                    && syncResponse
                    && !Strings.isNullOrEmpty(idea.getResponseAsUnsafeHtml())
                    && !Strings.isNullOrEmpty(idea.getResponseAuthorName())) {
                GHIssueComment ghComment = ghIssue.comment(
                        markdownAndQuillUtil.markdownSign(
                                idea.getResponseAuthorName(),
                                "wrote",
                                markdownAndQuillUtil.quillToIssueMarkdown(idea.getResponseSanitized(sanitizer), getPostUrl(project, idea))));
                responseCommentOpt = Optional.of(ghComment);
            }
            if (statusChanged
                    && syncStatus
                    && !Strings.isNullOrEmpty(idea.getStatusId())) {
                IdeaStatus statusToSet = project.getStatus(idea.getCategoryId(), idea.getStatusId()).get();
                Optional<GHLabel> labelToAddOpt = Optional.empty();
                // Don't reveal a status hidden from public view, only clear the label of the previous one
                if (statusToSet.getDisablePublicDisplay() != Boolean.TRUE) {
                    labelToAddOpt = repository.listLabels().toList().stream()
                            .filter(label -> statusToSet.getName().equals(label.getName()))
                            .findAny();
                    if (labelToAddOpt.isEmpty()) {
                        labelToAddOpt = Optional.of(repository.createLabel(
                                statusToSet.getName(),
                                colorUtil.colorToHex(colorUtil.parseColor(statusToSet.getColor())
                                        .orElse(Color.BLACK)),
                                "Managed by ClearFlask"));
                    }
                }
                Collection<GHLabel> existingLabels = labelToAddOpt.isPresent()
                        ? ghIssue.addLabels(labelToAddOpt.get())
                        : ghIssue.getLabels();
                Optional<Long> labelToAddIdOpt = labelToAddOpt.map(GHLabel::getId);
                Set<String> categoryAllStatusNames = project.getCategory(idea.getCategoryId()).get().getWorkflow().getStatuses().stream()
                        .map(IdeaStatus::getName)
                        .collect(Collectors.toSet());
                Set<GHLabel> labelsToDelete = existingLabels.stream()
                        .filter(label -> !labelToAddIdOpt.equals(Optional.of(label.getId())))
                        .filter(label -> categoryAllStatusNames.contains(label.getName()))
                        .collect(Collectors.toSet());
                ghIssue.removeLabels(labelsToDelete);

                List<String> closedStatuses = Optional.ofNullable(integration.get().getStatusSync().getClosedStatuses()).orElse(ImmutableList.of());
                if (!closedStatuses.isEmpty()) {
                    boolean shouldBeClosed = closedStatuses.contains(statusToSet.getStatusId());
                    boolean isClosed = ghIssue.getState().equals(GHIssueState.CLOSED);
                    if (shouldBeClosed != isClosed) {
                        if (shouldBeClosed) {
                            ghIssue.close();
                        } else {
                            ghIssue.reopen();
                        }
                    }
                }
            }
            return Optional.of(new StatusAndOrResponse(ghIssue, responseCommentOpt));
        });
    }

    /**
     * Issue is closed and re-opened also by us following a change of the post status. The post must then keep the
     * status it was given rather than be switched to the one for issues closed and re-opened in GitHub.
     */
    private boolean isIssueStateOfStatus(GitHubStatusSync statusSync, boolean isClosed, @Nullable String statusId) {
        if (statusId == null || statusSync.getClosedStatuses() == null || statusSync.getClosedStatuses().isEmpty()) {
            return false;
        }
        boolean isClosedStatus = statusSync.getClosedStatuses().contains(statusId);
        return isClosed
                ? isClosedStatus
                : !isClosedStatus && !statusId.equals(statusSync.getClosedStatus());
    }

    private String getPostUrl(Project project, IdeaModel idea) {
        return Application.getUrlScheme(configApp) + project.getHostname() + "/post/" + idea.getIdeaId();
    }

    private Optional<IdeaStore.GitHubIssueMetadata> getMetadataFromLinkedIdea(Project project, IdeaModel idea) {
        Optional<IdeaStore.GitHubIssueMetadata> gitHubIssueMetadataOpt = ideaStore.extractGitHubIssueFromIdeaId(idea.getIdeaId());
        if (gitHubIssueMetadataOpt.isEmpty()) {
            return Optional.empty();
        }
        Optional<com.smotana.clearflask.api.model.GitHub> gitHubOpt = project.getGitHubIntegration();
        if (gitHubOpt.isEmpty() || gitHubOpt.get().getRepositoryId() != gitHubIssueMetadataOpt.get().getRepositoryId()) {
            return Optional.empty();
        }
        return gitHubIssueMetadataOpt;

    }

    private UserModel getCfUserFromGhUser(String projectId, GHUser ghUser) {
        return userStore.importCreateOrGet(
                projectId,
                USER_GUID_GITHUB_PREFIX + ghUser.getId(),
                () -> {
                    try {
                        return Optional.ofNullable(Strings.emptyToNull(ghUser.getEmail()));
                    } catch (IOException ex) {
                        log.warn("Failed to fetch email from GH user, ghUser ID {} projectId {}", ghUser.getId(), projectId);
                        return Optional.empty();
                    }
                },
                () -> {
                    try {
                        return Optional.ofNullable(Strings.emptyToNull(ghUser.getName()));
                    } catch (IOException e) {
                        log.warn("Failed to fetch name from GH user, ghUser ID {} projectId {}", ghUser.getId(), projectId);
                        return Optional.ofNullable(Strings.emptyToNull(ghUser.getLogin()));
                    }
                },
                // GitHub only lets users publish an email they verified
                true);
    }

    private <T> ListenableFuture<T> submit(long installationId, Callable<T> task) {
        return Futures.submit(() -> {
            try {
                return task.call();
            } catch (Throwable th) {
                log.warn("Failed to complete GitHub Integration task", th);
                throw th;
            }
        }, executorByInstallationId.getUnchecked(installationId));
    }

    private boolean isSentByOurApp(GHEventPayload event) {
        String login = event.getSender() == null ? null : event.getSender().getLogin();
        if (login == null || !login.endsWith(GitHubClientProvider.BOT_LOGIN_SUFFIX)) {
            return false;
        }
        try {
            return login.equalsIgnoreCase(gitHubClientProvider.getAppUserLogin());
        } catch (Exception ex) {
            log.warn("Failed to look up our GitHub app, cannot tell whether event was sent by {}", login, ex);
            return false;
        }
    }

    private boolean isPostedByOurApp(String payload) {
        try {
            Object appId = commentAppIdJsonPath.read(payload);
            return appId != null && appId.toString().equals(gitHubClientProvider.getAppId());
        } catch (PathNotFoundException ex) {
            return false;
        }
    }

    private <T> boolean jsonPathExists(JsonPath path, String payload) {
        try {
            return path.read(payload) != null;
        } catch (PathNotFoundException ex) {
            return false;
        }
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(GitHubStore.class).to(GitHubStoreImpl.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(GitHubStoreImpl.class).asEagerSingleton();
            }
        };
    }
}
