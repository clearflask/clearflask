// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.slack;

import com.amazonaws.services.dynamodbv2.AmazonDynamoDB;
import com.amazonaws.services.dynamodbv2.document.DynamoDB;
import com.amazonaws.services.dynamodbv2.document.RangeKeyCondition;
import com.amazonaws.services.dynamodbv2.document.spec.DeleteItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.GetItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.PutItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.QuerySpec;
import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.slack.api.methods.MethodsClient;
import com.slack.api.methods.SlackApiException;
import com.slack.api.methods.response.auth.AuthTestResponse;
import com.slack.api.methods.response.chat.ChatPostMessageResponse;
import com.slack.api.methods.response.chat.ChatUpdateResponse;
import com.slack.api.methods.response.conversations.ConversationsInfoResponse;
import com.slack.api.methods.response.conversations.ConversationsListResponse;
import com.slack.api.methods.response.users.UsersConversationsResponse;
import com.slack.api.methods.response.users.UsersInfoResponse;
import com.slack.api.model.Conversation;
import com.slack.api.model.ConversationType;
import com.slack.api.model.ResponseMetadata;
import com.smotana.clearflask.api.model.Category;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.IdeaStatus;
import com.smotana.clearflask.api.model.SlackChannelLink;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.CommentStore.CommentAndIndexingFuture;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaAndIndexingFuture;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ImportedIdeaDefaults;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.SlackStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.util.MarkdownAndQuillUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.IndexSchema;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import lombok.extern.slf4j.Slf4j;

import javax.ws.rs.core.Response;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

@Slf4j
@Singleton
public class SlackStoreImpl extends ManagedService implements SlackStore {

    public static final String USER_GUID_SLACK_PREFIX = "slack-";
    public static final String POST_SOURCE_SLACK = "slack";

    /** How long after the OAuth step a workspace can be linked. */
    @VisibleForTesting
    static final Duration AUTH_LINK_EXPIRY = Duration.ofDays(1L);
    private static final int USER_CHANNELS_MAX_PAGES = 10;
    /** Slack requires less than 1000 and may return fewer even if there are more */
    private static final int CHANNELS_PAGE_SIZE = 999;
    private static final int CHANNELS_MAX_PAGES = 10;

    public interface Config {
        @DefaultValue("true")
        boolean enabled();
    }

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private SlackClientProvider slackClientProvider;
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
    private Billing billing;

    private TableSchema<SlackMessageMapping> messageMappingSchema;
    private IndexSchema<SlackMessageMapping> messageMappingByPostIdSchema;
    private TableSchema<SlackCommentMapping> commentMappingSchema;
    private IndexSchema<SlackCommentMapping> commentMappingByCommentIdSchema;
    private TableSchema<SlackTeamMapping> teamMappingSchema;
    private TableSchema<SlackTeamProjectMapping> teamProjectMappingSchema;
    private TableSchema<SlackAuth> authSchema;
    private TableSchema<SlackPendingAuth> pendingAuthSchema;
    private ListeningExecutorService executor;
    /** Projects whose legacy token recently failed verification, so that inbound events don't keep calling Slack. */
    private final Cache<String, Boolean> legacyTokenRejected = CacheBuilder.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(5L))
            .maximumSize(1000L)
            .build();

    /** Avoids scanning all projects on every event of a workspace no project is connected to. */
    private final Cache<String, Boolean> teamIdsScanned = CacheBuilder.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(5L))
            .maximumSize(1000L)
            .build();

    @Override
    protected void serviceStart() throws Exception {
        messageMappingSchema = singleTable.parseTableSchema(SlackMessageMapping.class);
        messageMappingByPostIdSchema = singleTable.parseGlobalSecondaryIndexSchema(1, SlackMessageMapping.class);
        commentMappingSchema = singleTable.parseTableSchema(SlackCommentMapping.class);
        commentMappingByCommentIdSchema = singleTable.parseGlobalSecondaryIndexSchema(1, SlackCommentMapping.class);
        teamMappingSchema = singleTable.parseTableSchema(SlackTeamMapping.class);
        teamProjectMappingSchema = singleTable.parseTableSchema(SlackTeamProjectMapping.class);
        authSchema = singleTable.parseTableSchema(SlackAuth.class);
        pendingAuthSchema = singleTable.parseTableSchema(SlackPendingAuth.class);

        executor = MoreExecutors.listeningDecorator(new ThreadPoolExecutor(
                2, 100, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(),
                new ThreadFactoryBuilder().setNameFormat("SlackStoreImpl-worker-%d").build(),
                new ThreadPoolExecutor.CallerRunsPolicy()));
    }

    @Override
    protected void serviceStop() throws Exception {
        if (executor != null) {
            executor.shutdown();
        }
    }

    // ===== Configuration =====

    @Override
    public SlackWorkspaceInfo getWorkspaceInfoForUser(String accountId, String projectId, String code) {
        if (!config.enabled()) {
            log.debug("Slack integration not enabled, skipping");
            throw new com.smotana.clearflask.web.ApiException(javax.ws.rs.core.Response.Status.SERVICE_UNAVAILABLE, "Slack integration is disabled");
        }

        log.info("Attempting to exchange Slack OAuth code for account {} project {}", accountId, projectId);

        try {
            // Exchange authorization code for access token
            String redirectUri = Application.getUrlScheme(configApp) + configApp.domain() + "/dashboard/settings/project/slack";

            com.slack.api.methods.response.oauth.OAuthV2AccessResponse oauthResponse = slackClientProvider
                    .getOAuthClient()
                    .oauthV2Access(r -> r
                            .clientId(slackClientProvider.getClientId())
                            .clientSecret(slackClientProvider.getClientSecret())
                            .code(code)
                            .redirectUri(redirectUri));

            if (!oauthResponse.isOk()) {
                log.error("Slack OAuth token exchange failed for account {}: error={}, warning={}",
                        accountId, oauthResponse.getError(), oauthResponse.getWarning());
                throw new com.smotana.clearflask.web.ApiException(javax.ws.rs.core.Response.Status.BAD_REQUEST,
                        "Failed to authenticate with Slack: " + oauthResponse.getError());
            }

            String accessToken = oauthResponse.getAccessToken();
            String teamId = oauthResponse.getTeam().getId();
            String teamName = oauthResponse.getTeam().getName();
            String botUserId = oauthResponse.getBotUserId();

            // Extract incoming webhook info if present (from incoming-webhook scope)
            String selectedChannelId = null;
            String selectedChannelName = null;
            if (oauthResponse.getIncomingWebhook() != null) {
                selectedChannelId = oauthResponse.getIncomingWebhook().getChannelId();
                selectedChannelName = oauthResponse.getIncomingWebhook().getChannel();
                log.info("Slack OAuth included incoming webhook for channel: id={}, name={}",
                        selectedChannelId, selectedChannelName);
            }

            // Persist the access token server-side so it never leaves the backend.
            SlackAuth auth = SlackAuth.builder()
                    .projectId(projectId)
                    .accountId(accountId)
                    .teamId(teamId)
                    .accessToken(accessToken)
                    .botUserId(botUserId)
                    .updatedEpochMs(Instant.now().toEpochMilli())
                    .authedUserId(oauthResponse.getAuthedUser() == null ? null : oauthResponse.getAuthedUser().getId())
                    .selectedChannelId(selectedChannelId)
                    .build();
            if (isConnectedToAnotherTeam(projectId, teamId)) {
                pendingAuthSchema.table().putItem(pendingAuthSchema.toItem(new SlackPendingAuth(auth)));
            } else {
                authSchema.table().putItem(authSchema.toItem(auth));
                deletePendingAuth(projectId);
                // Drop any cached client built from a stale token.
                invalidateClient(projectId);
            }

            // Get available channels using the access token
            MethodsClient client = slackClientProvider.getClientWithToken(accessToken);
            List<SlackChannel> channels = fetchChannels(client, Optional.of(auth), ImmutableSet.of());

            log.info("Successfully exchanged Slack OAuth code for account {} project {}: teamId={}, teamName={}, channelCount={}, selectedChannel={}",
                    accountId, projectId, teamId, teamName, channels.size(), selectedChannelId);

            return SlackWorkspaceInfo.builder()
                    .teamId(teamId)
                    .teamName(teamName)
                    .botUserId(botUserId)
                    .channels(channels)
                    .selectedChannelId(selectedChannelId)
                    .selectedChannelName(selectedChannelName)
                    .build();

        } catch (IOException e) {
            log.error("IOException during Slack OAuth token exchange for account {}: {}", accountId, e.getMessage(), e);
            throw new com.smotana.clearflask.web.ApiException(javax.ws.rs.core.Response.Status.BAD_REQUEST,
                    "Failed to authenticate with Slack", e);
        } catch (SlackApiException e) {
            log.error("Slack API error during OAuth token exchange for account {}: error={}, responseBody={}",
                    accountId, e.getMessage(), e.getResponseBody(), e);
            throw new com.smotana.clearflask.web.ApiException(javax.ws.rs.core.Response.Status.BAD_REQUEST,
                    "Failed to authenticate with Slack: " + e.getMessage(), e);
        }
    }

    @Override
    public List<SlackChannel> getAvailableChannels(String projectId) {
        if (!config.enabled()) {
            return ImmutableList.of();
        }

        Optional<SlackClientProvider.SlackClientWithRateLimiter> clientOpt = slackClientProvider.getClient(projectId);
        if (clientOpt.isEmpty()) {
            return ImmutableList.of();
        }

        try {
            SlackClientProvider.SlackClientWithRateLimiter client = clientOpt.get();
            if (!client.getRateLimiter().tryAcquire()) {
                log.warn("Rate limited when fetching channels for project {}", projectId);
                return ImmutableList.of();
            }

            return fetchChannels(client.getClient(), getAuth(projectId), projectStore.getProject(projectId, false)
                    .map(project -> getLinkedChannelIds(project.getVersionedConfigAdmin().getConfig()))
                    .orElse(ImmutableSet.of()));

        } catch (IOException | SlackApiException e) {
            log.warn("Error fetching Slack channels for project {}", projectId, e);
            return ImmutableList.of();
        }
    }

    /**
     * Fetch channels from Slack API.
     * <p>
     * The bot is shared by all projects connected to the workspace and may have been invited to a private channel by
     * someone else, so its own membership says nothing about what the project may see.
     */
    private List<SlackChannel> fetchChannels(MethodsClient client, Optional<SlackAuth> authOpt, Set<String> linkedChannelIds) throws IOException, SlackApiException {
        ConversationsListResponse response = fetchChannelsPage(client, null);

        if (!response.isOk()) {
            log.error("Failed to list Slack channels: error={}, warning={}, needed={}",
                    response.getError(), response.getWarning(), response.getNeeded());

            // Handle specific error cases with better messages
            if ("account_inactive".equals(response.getError())) {
                throw new ApiException(Response.Status.UNAUTHORIZED,
                        "Slack app has been uninstalled or token revoked. Please re-authorize the Slack integration.");
            } else if ("token_revoked".equals(response.getError()) || "token_expired".equals(response.getError())) {
                throw new ApiException(Response.Status.UNAUTHORIZED,
                        "Slack token is invalid. Please re-authorize the Slack integration.");
            } else if ("missing_scope".equals(response.getError())) {
                throw new ApiException(Response.Status.FORBIDDEN,
                        "Missing required Slack permissions: " + response.getNeeded() +
                        ". Please re-authorize the Slack app with updated permissions.");
            }

            // Generic error for other cases
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE,
                    "Failed to fetch Slack channels: " + response.getError());
        }

        List<Conversation> conversations = new ArrayList<>(response.getChannels());
        String cursor = getNextCursor(response.getResponseMetadata());
        for (int page = 1; !Strings.isNullOrEmpty(cursor); page++) {
            if (page >= CHANNELS_MAX_PAGES) {
                log.warn("Too many Slack channels, listing only the first {}", conversations.size());
                break;
            }
            ConversationsListResponse nextResponse;
            try {
                nextResponse = fetchChannelsPage(client, cursor);
                if (!nextResponse.isOk()) {
                    throw new IOException("Slack failed to list more channels: " + nextResponse.getError());
                }
            } catch (IOException | SlackApiException ex) {
                // Most likely rate limited
                log.warn("Failed to list all Slack channels, listing only the first {}", conversations.size(), ex);
                break;
            }
            conversations.addAll(nextResponse.getChannels());
            cursor = getNextCursor(nextResponse.getResponseMetadata());
        }

        Predicate<Conversation> isKnownToProject = conv -> !conv.isPrivate()
                || linkedChannelIds.contains(conv.getId())
                || authOpt.filter(auth -> conv.getId().equals(auth.getSelectedChannelId())).isPresent();
        Set<String> privateChannelIds = ImmutableSet.of();
        if (authOpt.isPresent() && !conversations.stream().allMatch(isKnownToProject)) {
            try {
                privateChannelIds = fetchPrivateChannelIdsOfUser(client, authOpt.get());
            } catch (IOException | SlackApiException ex) {
                log.warn("Failed to list private Slack channels of user for project {}", authOpt.get().getProjectId(), ex);
            }
        }

        List<SlackChannel> channels = new ArrayList<>();
        for (Conversation conv : conversations) {
            if (!isKnownToProject.test(conv) && !privateChannelIds.contains(conv.getId())) {
                continue;
            }
            channels.add(new SlackChannel(
                    conv.getId(),
                    conv.getName(),
                    conv.isPrivate(),
                    conv.isMember()));
        }
        return channels;
    }

    private ConversationsListResponse fetchChannelsPage(MethodsClient client, String cursor) throws IOException, SlackApiException {
        return client.conversationsList(r -> r
                .types(List.of(ConversationType.PUBLIC_CHANNEL, ConversationType.PRIVATE_CHANNEL))
                .excludeArchived(true)
                .cursor(cursor)
                .limit(CHANNELS_PAGE_SIZE));
    }

    private String getNextCursor(ResponseMetadata responseMetadata) {
        return responseMetadata == null ? null : responseMetadata.getNextCursor();
    }

    /** Private channels that both the bot and whoever authorized it are members of. */
    private Set<String> fetchPrivateChannelIdsOfUser(MethodsClient client, SlackAuth auth) throws IOException, SlackApiException {
        if (Strings.isNullOrEmpty(auth.getAuthedUserId())) {
            return ImmutableSet.of();
        }
        ImmutableSet.Builder<String> channelIdsBuilder = ImmutableSet.builder();
        String cursor = null;
        for (int page = 0; page < USER_CHANNELS_MAX_PAGES; page++) {
            String pageCursor = cursor;
            UsersConversationsResponse response = client.usersConversations(r -> r
                    .user(auth.getAuthedUserId())
                    .types(List.of(ConversationType.PRIVATE_CHANNEL))
                    .excludeArchived(true)
                    .cursor(pageCursor)
                    .limit(200));
            if (!response.isOk()) {
                throw new IOException("Slack failed to list channels of a user: " + response.getError());
            }
            response.getChannels().stream().map(Conversation::getId).forEach(channelIdsBuilder::add);
            cursor = getNextCursor(response.getResponseMetadata());
            if (Strings.isNullOrEmpty(cursor)) {
                break;
            }
        }
        return channelIdsBuilder.build();
    }

    private Set<String> getLinkedChannelIds(ConfigAdmin configAdmin) {
        if (configAdmin.getSlack() == null || configAdmin.getSlack().getChannelLinks() == null) {
            return ImmutableSet.of();
        }
        return configAdmin.getSlack().getChannelLinks().stream()
                .map(SlackChannelLink::getChannelId)
                .collect(Collectors.toSet());
    }

    @Override
    public Optional<String> getAccessTokenForProject(Project project) {
        com.smotana.clearflask.api.model.Slack slackConfig =
                project.getVersionedConfigAdmin().getConfig().getSlack();
        if (slackConfig == null) {
            return Optional.empty();
        }
        Optional<SlackAuth> authOpt = getAuth(project.getProjectId());
        if (authOpt.isPresent()) {
            return authOpt
                    .filter(auth -> auth.getTeamId().equals(slackConfig.getTeamId()))
                    .map(SlackAuth::getAccessToken)
                    .filter(t -> !Strings.isNullOrEmpty(t));
        }
        // Legacy fallback: tokens that were stored in the user-editable project config
        // before they were migrated to the server-side SlackAuth table.
        return Optional.ofNullable(slackConfig.getAccessToken())
                .filter(t -> !Strings.isNullOrEmpty(t));
    }

    private Optional<SlackAuth> getAuth(String projectId) {
        return Optional.ofNullable(authSchema.fromItem(
                authSchema.table().getItem(authSchema.primaryKey(Map.of("projectId", projectId)))));
    }

    private Optional<SlackPendingAuth> getPendingAuth(String projectId) {
        return Optional.ofNullable(pendingAuthSchema.fromItem(
                pendingAuthSchema.table().getItem(pendingAuthSchema.primaryKey(Map.of("projectId", projectId)))));
    }

    private boolean isConnectedToAnotherTeam(String projectId, String teamId) {
        return projectStore.getProject(projectId, false)
                .map(project -> project.getVersionedConfigAdmin().getConfig().getSlack())
                .map(com.smotana.clearflask.api.model.Slack::getTeamId)
                .filter(connectedTeamId -> !Strings.isNullOrEmpty(connectedTeamId) && !connectedTeamId.equals(teamId))
                .isPresent();
    }

    @Override
    public boolean isAuthorizedForTeam(Project project, String teamId) {
        com.smotana.clearflask.api.model.Slack slackConfig =
                project.getVersionedConfigAdmin().getConfig().getSlack();
        if (slackConfig == null || !teamId.equals(slackConfig.getTeamId())) {
            return false;
        }
        Optional<SlackAuth> authOpt = getAuth(project.getProjectId());
        if (authOpt.isPresent()) {
            return teamId.equals(authOpt.get().getTeamId());
        }
        return verifyLegacyToken(project, slackConfig);
    }

    /**
     * Projects connected before the SlackAuth table existed only have a token in their user-editable config. Ask Slack
     * which workspace the token belongs to and, if it matches, store it as a regular authorization.
     */
    private boolean verifyLegacyToken(Project project, com.smotana.clearflask.api.model.Slack slackConfig) {
        String projectId = project.getProjectId();
        String teamId = slackConfig.getTeamId();
        String accessToken = slackConfig.getAccessToken();
        if (Strings.isNullOrEmpty(accessToken)) {
            return false;
        }
        String cacheKey = projectId + ":" + teamId + ":" + accessToken.hashCode();
        if (legacyTokenRejected.getIfPresent(cacheKey) != null) {
            return false;
        }
        try {
            AuthTestResponse authTest = slackClientProvider.getClientWithToken(accessToken).authTest(r -> r);
            if (authTest.isOk()
                    && teamId.equals(authTest.getTeamId())
                    && !Strings.isNullOrEmpty(authTest.getBotId())
                    && !Strings.isNullOrEmpty(authTest.getUserId())) {
                if (canJoinTeam(project, teamId, authTest.getUserId())) {
                    authSchema.table().putItem(new PutItemSpec()
                            .withItem(authSchema.toItem(SlackAuth.builder()
                                    .projectId(projectId)
                                    .accountId(project.getAccountId())
                                    .teamId(teamId)
                                    .accessToken(accessToken)
                                    .botUserId(authTest.getUserId())
                                    .updatedEpochMs(Instant.now().toEpochMilli())
                                    .build()))
                            .withConditionExpression("attribute_not_exists(#partitionKey)")
                            .withNameMap(Map.of("#partitionKey", authSchema.partitionKeyName())));
                    return true;
                }
                log.warn("Slack token in config of project {} is of a different bot than other accounts use in workspace {}, re-authorization required",
                        projectId, teamId);
            } else {
                log.warn("Slack token in config of project {} does not match its workspace, re-authorization required", projectId);
            }
        } catch (ConditionalCheckFailedException ex) {
            return getAuth(projectId).filter(auth -> teamId.equals(auth.getTeamId())).isPresent();
        } catch (IOException | SlackApiException ex) {
            log.warn("Failed to verify Slack token in config of project {}", projectId, ex);
        }
        legacyTokenRejected.put(cacheKey, Boolean.TRUE);
        return false;
    }

    /**
     * Anyone can put the token of an unrelated Slack app in their config. In a workspace that another account is already
     * authorized for, the token has to be of the same bot, unless the project received its events all along.
     */
    private boolean canJoinTeam(Project project, String teamId, String botUserId) {
        if (getTeamMapping(teamId).filter(mapping -> project.getProjectId().equals(mapping.getProjectId())).isPresent()) {
            return true;
        }
        List<SlackAuth> otherAuths = getProjectIdsByTeamId(teamId).stream()
                .filter(otherProjectId -> !otherProjectId.equals(project.getProjectId()))
                .flatMap(otherProjectId -> getAuth(otherProjectId).stream())
                .filter(auth -> teamId.equals(auth.getTeamId()))
                .collect(ImmutableList.toImmutableList());
        return otherAuths.stream().allMatch(auth -> project.getAccountId().equals(auth.getAccountId()))
                || otherAuths.stream().anyMatch(auth -> botUserId.equals(auth.getBotUserId()));
    }

    @Override
    public List<Project> getAuthorizedProjects(String teamId) {
        if (getTeamMapping(teamId).map(SlackTeamMapping::getAllProjectsMapped).orElse(null) != Boolean.TRUE) {
            mapAllProjects(teamId);
        }
        return getProjectIdsByTeamId(teamId).stream()
                .flatMap(projectId -> projectStore.getProject(projectId, false).stream())
                .filter(project -> isAuthorizedForTeam(project, teamId))
                .collect(ImmutableList.toImmutableList());
    }

    private Optional<SlackTeamMapping> getTeamMapping(String teamId) {
        return Optional.ofNullable(teamMappingSchema.fromItem(
                teamMappingSchema.table().getItem(teamMappingSchema.primaryKey(Map.of("teamId", teamId)))));
    }

    private Set<String> getProjectIdsByTeamId(String teamId) {
        return Stream.concat(
                        getTeamMapping(teamId).map(SlackTeamMapping::getProjectId).stream(),
                        StreamSupport.stream(teamProjectMappingSchema.table().query(new QuerySpec()
                                        .withHashKey(teamProjectMappingSchema.partitionKey(Map.of("teamId", teamId)))
                                        .withRangeKeyCondition(new RangeKeyCondition(teamProjectMappingSchema.rangeKeyName())
                                                .beginsWith(teamProjectMappingSchema.rangeValuePartial(Map.of()))))
                                .spliterator(), false)
                                .map(teamProjectMappingSchema::fromItem)
                                .map(SlackTeamProjectMapping::getProjectId))
                .collect(ImmutableSet.toImmutableSet());
    }

    /**
     * Projects connected before {@link SlackTeamProjectMapping} existed are not in it. Search for them once, or every so
     * often as long as there are none or one of them cannot be loaded.
     */
    private void mapAllProjects(String teamId) {
        if (teamIdsScanned.asMap().putIfAbsent(teamId, Boolean.TRUE) != null) {
            return;
        }
        log.info("Searching all projects for teamId {}", teamId);
        try {
            List<Project> projects = new ArrayList<>();
            AtomicBoolean isAnySkipped = new AtomicBoolean();
            projectStore.listAllProjects(project -> {
                com.smotana.clearflask.api.model.Slack slackConfig =
                        project.getVersionedConfigAdmin().getConfig().getSlack();
                if (slackConfig != null && teamId.equals(slackConfig.getTeamId())) {
                    storeTeamMapping(project, teamId);
                    projects.add(project);
                }
            }, projectModel -> {
                if (projectModel.getConfigJson().contains(teamId)) {
                    isAnySkipped.set(true);
                }
            });
            if (!projects.isEmpty() && !isAnySkipped.get()) {
                getTeamMapping(teamId).ifPresent(mapping -> teamMappingSchema.table().putItem(teamMappingSchema.toItem(
                        mapping.toBuilder().allProjectsMapped(true).build())));
            }
        } catch (RuntimeException ex) {
            teamIdsScanned.invalidate(teamId);
            throw ex;
        }
    }

    @Override
    public void validateConfig(Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin) {
        if (configAdmin.getSlack() == null) {
            return;
        }
        String teamId = Strings.nullToEmpty(configAdmin.getSlack().getTeamId());
        String previousTeamId = configPrevious.map(ConfigAdmin::getSlack)
                .map(com.smotana.clearflask.api.model.Slack::getTeamId)
                .orElse(null);
        Optional<SlackAuth> authOpt = getAuth(configAdmin.getProjectId());
        // Unchanged values are not rejected so that projects connected before SlackAuth existed can still be saved
        if (teamId.equals(previousTeamId)) {
            Set<String> newChannelIds = Sets.difference(
                    getLinkedChannelIds(configAdmin),
                    configPrevious.map(this::getLinkedChannelIds).orElse(ImmutableSet.of()));
            if (newChannelIds.isEmpty()) {
                return;
            }
            if (authOpt.isEmpty() && projectStore.getProject(configAdmin.getProjectId(), false)
                    .filter(project -> isAuthorizedForTeam(project, teamId))
                    .isPresent()) {
                authOpt = getAuth(configAdmin.getProjectId());
            }
            validateNewChannels(teamId, authOpt, newChannelIds);
            return;
        }
        Optional<SlackPendingAuth> pendingAuthOpt = getPendingAuth(configAdmin.getProjectId());
        if (pendingAuthOpt.isPresent() && isAuthExpired(pendingAuthOpt.get().getUpdatedEpochMs())) {
            deletePendingAuth(configAdmin.getProjectId());
        } else if (pendingAuthOpt.filter(pendingAuth -> teamId.equals(pendingAuth.getTeamId())).isPresent()) {
            validateNewChannels(teamId, pendingAuthOpt.map(SlackPendingAuth::toAuth), getLinkedChannelIds(configAdmin));
            return;
        }
        // An older authorization that is not in use was left behind by a disconnect or an unfinished setup
        if (authOpt.isPresent()
                && !authOpt.get().getTeamId().equals(previousTeamId)
                && isAuthExpired(authOpt.get().getUpdatedEpochMs())) {
            deleteAuth(configAdmin.getProjectId());
            authOpt = Optional.empty();
        }
        validateNewChannels(teamId, authOpt, getLinkedChannelIds(configAdmin));
    }

    private boolean isAuthExpired(long updatedEpochMs) {
        return Instant.ofEpochMilli(updatedEpochMs).isBefore(Instant.now().minus(AUTH_LINK_EXPIRY));
    }

    private void validateNewChannels(String teamId, Optional<SlackAuth> authOpt, Set<String> channelIds) {
        SlackAuth auth = authOpt
                .filter(a -> teamId.equals(a.getTeamId()))
                .orElseThrow(() -> new ApiException(Response.Status.BAD_REQUEST, "Slack workspace is not authorized for this project, please re-authorize Slack"));
        MethodsClient client = slackClientProvider.getClientWithToken(auth.getAccessToken());
        try {
            Set<String> privateChannelIds = null;
            for (String channelId : channelIds) {
                if (channelId.equals(auth.getSelectedChannelId())) {
                    continue;
                }
                ConversationsInfoResponse response = client.conversationsInfo(r -> r.channel(channelId));
                if (response.isOk()
                        && !response.getChannel().isPrivate()
                        && !response.getChannel().isIm()
                        && !response.getChannel().isMpim()) {
                    continue;
                }
                if (!response.isOk() && !"channel_not_found".equals(response.getError())) {
                    throw new IOException("Slack failed to describe a channel: " + response.getError());
                }
                if (privateChannelIds == null) {
                    privateChannelIds = fetchPrivateChannelIdsOfUser(client, auth);
                }
                if (!privateChannelIds.contains(channelId)) {
                    throw new ApiException(Response.Status.BAD_REQUEST, "To link a private Slack channel, invite ClearFlask to it"
                            + " and connect Slack again using an account that is a member of the channel");
                }
            }
        } catch (IOException | SlackApiException ex) {
            log.warn("Failed to verify new Slack channels of project {}", auth.getProjectId(), ex);
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "Could not verify the Slack channel, please try again or re-authorize Slack", ex);
        }
    }

    @Override
    public void postConfigSaveActions(Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin) {
        String projectId = configAdmin.getProjectId();
        Optional<String> previousTeamIdOpt = configPrevious.map(ConfigAdmin::getSlack)
                .map(com.smotana.clearflask.api.model.Slack::getTeamId);
        String teamId = configAdmin.getSlack() == null ? null : configAdmin.getSlack().getTeamId();

        if (!Strings.isNullOrEmpty(teamId)) {
            getPendingAuth(projectId)
                    .filter(pendingAuth -> teamId.equals(pendingAuth.getTeamId()))
                    .ifPresent(pendingAuth -> {
                        authSchema.table().putItem(authSchema.toItem(pendingAuth.toAuth()));
                        deletePendingAuth(projectId);
                    });
        }
        if (configAdmin.getSlack() != null || configPrevious.map(ConfigAdmin::getSlack).isPresent()) {
            invalidateClient(projectId);
        }
        // The bot token is shared by all projects linked to the workspace, so it is only forgotten here, not revoked
        if (configAdmin.getSlack() == null && configPrevious.map(ConfigAdmin::getSlack).isPresent()) {
            deleteAuth(projectId);
            deletePendingAuth(projectId);
        }
        previousTeamIdOpt
                .filter(previousTeamId -> !previousTeamId.equals(teamId))
                .ifPresent(previousTeamId -> deleteTeamMapping(previousTeamId, projectId));
        if (!Strings.isNullOrEmpty(teamId)) {
            projectStore.getProject(projectId, false)
                    .ifPresent(project -> storeTeamMapping(project, teamId));
        }

        // Auto-join bot to newly linked channels AFTER config is saved
        // This ensures webhook events can be properly handled with the saved config
        autoJoinNewChannels(configPrevious, configAdmin);
    }

    private void storeTeamMapping(Project project, String teamId) {
        teamProjectMappingSchema.table().putItem(teamProjectMappingSchema.toItem(SlackTeamProjectMapping.builder()
                .teamId(teamId)
                .projectId(project.getProjectId())
                .updatedEpochMs(Instant.now().toEpochMilli())
                .build()));
        try {
            teamMappingSchema.table().putItem(new PutItemSpec()
                    .withItem(teamMappingSchema.toItem(SlackTeamMapping.builder()
                            .teamId(teamId)
                            .accountId(project.getAccountId())
                            .projectId(project.getProjectId())
                            .updatedEpochMs(Instant.now().toEpochMilli())
                            .build()))
                    .withConditionExpression("attribute_not_exists(#partitionKey)")
                    .withNameMap(Map.of("#partitionKey", teamMappingSchema.partitionKeyName())));
            log.info("Added Slack team mapping for teamId {} -> projectId {}", teamId, project.getProjectId());
        } catch (ConditionalCheckFailedException ex) {
            // Already mapped, possibly to another project linked to the same workspace
        }
    }

    private void deleteTeamMapping(String teamId, String projectId) {
        teamProjectMappingSchema.table().deleteItem(teamProjectMappingSchema.primaryKey(Map.of(
                "teamId", teamId,
                "projectId", projectId)));
        try {
            teamMappingSchema.table().deleteItem(new DeleteItemSpec()
                    .withPrimaryKey(teamMappingSchema.primaryKey(Map.of("teamId", teamId)))
                    .withConditionExpression("#projectId = :projectId")
                    .withNameMap(Map.of("#projectId", "projectId"))
                    .withValueMap(Map.of(":projectId", projectId)));
            log.info("Removed Slack team mapping for teamId {} projectId {}", teamId, projectId);
        } catch (ConditionalCheckFailedException ex) {
            // Mapping doesn't exist or belongs to another project linked to the same workspace
        }
    }

    private void deleteAuth(String projectId) {
        authSchema.table().deleteItem(authSchema.primaryKey(Map.of("projectId", projectId)));
    }

    private void deletePendingAuth(String projectId) {
        pendingAuthSchema.table().deleteItem(pendingAuthSchema.primaryKey(Map.of("projectId", projectId)));
    }

    private void invalidateClient(String projectId) {
        if (slackClientProvider instanceof SlackClientProviderImpl) {
            ((SlackClientProviderImpl) slackClientProvider).invalidateClient(projectId);
        }
    }

    /**
     * Automatically join the bot to newly linked Slack channels.
     * This is required because Slack only sends webhook events for channels the bot is a member of.
     *
     * IMPORTANT: This must be called AFTER the config is saved to the database, otherwise
     * webhook events that arrive immediately after joining won't find the channel link configuration.
     */
    private void autoJoinNewChannels(Optional<ConfigAdmin> configPrevious, ConfigAdmin configAdmin) {
        if (configAdmin.getSlack() == null
                || configAdmin.getSlack().getChannelLinks() == null) {
            return;
        }

        Optional<String> accessTokenOpt = projectStore.getProject(configAdmin.getProjectId(), false)
                .flatMap(this::getAccessTokenForProject);
        if (accessTokenOpt.isEmpty()) {
            return;
        }

        Set<String> previousChannels = configPrevious
                .map(c -> c.getSlack())
                .map(s -> s.getChannelLinks())
                .map(links -> links.stream().map(com.smotana.clearflask.api.model.SlackChannelLink::getChannelId).collect(Collectors.toSet()))
                .orElse(ImmutableSet.of());

        Set<String> newChannels = configAdmin.getSlack().getChannelLinks().stream()
                .map(com.smotana.clearflask.api.model.SlackChannelLink::getChannelId)
                .filter(channelId -> !previousChannels.contains(channelId))
                .collect(Collectors.toSet());

        if (newChannels.isEmpty()) {
            return;
        }

        // Create Slack client directly from access token instead of using getClient()
        // which requires the config to be saved to database first
        try {
            MethodsClient client = slackClientProvider.getClientWithToken(accessTokenOpt.get());

            for (String channelId : newChannels) {
                try {
                    // Check if channel is private before attempting to join
                    com.slack.api.methods.response.conversations.ConversationsInfoResponse infoResponse =
                        client.conversationsInfo(r -> r.channel(channelId));

                    if (!infoResponse.isOk()) {
                        log.warn("Failed to get info for Slack channel {} in project {}: error={}",
                                channelId, configAdmin.getProjectId(), infoResponse.getError());
                        continue;
                    }

                    boolean isPrivate = infoResponse.getChannel().isPrivate();
                    boolean isMember = infoResponse.getChannel().isMember();

                    if (isMember) {
                        log.info("Bot is already a member of Slack channel {} in project {}", channelId, configAdmin.getProjectId());
                        continue;
                    }

                    if (isPrivate) {
                        // conversationsJoin only works for public channels
                        // For private channels, bot must be invited manually via /invite @bot
                        // This is a Slack API limitation - bots can't join private channels programmatically
                        log.info("Slack channel {} is private - bot must be manually invited via /invite @ClearFlask integration in project {}",
                                channelId, configAdmin.getProjectId());
                        continue;
                    }

                    // Try to join public channel
                    com.slack.api.methods.response.conversations.ConversationsJoinResponse joinResponse =
                        client.conversationsJoin(com.slack.api.methods.request.conversations.ConversationsJoinRequest.builder()
                                .channel(channelId)
                                .build());

                    if (joinResponse.isOk()) {
                        log.info("Auto-joined bot to Slack channel {} in project {}", channelId, configAdmin.getProjectId());
                    } else {
                        log.warn("Failed to auto-join bot to Slack channel {} in project {}: error={}, needed={}, warning={}",
                                channelId, configAdmin.getProjectId(), joinResponse.getError(),
                                joinResponse.getNeeded(), joinResponse.getWarning());
                    }
                } catch (Exception e) {
                    log.warn("Failed to auto-join bot to Slack channel {} in project {}: {}",
                            channelId, configAdmin.getProjectId(), e.getMessage());
                    // Don't fail the entire config save if joining fails - user can manually invite
                }
            }
        } catch (Exception e) {
            log.warn("Failed to create Slack client for auto-joining channels in project {}: {}",
                    configAdmin.getProjectId(), e.getMessage());
        }
    }

    @Override
    public void removeIntegration(String projectId) {
        invalidateClient(projectId);
        Optional<SlackAuth> authOpt = getAuth(projectId);
        deleteAuth(projectId);
        deletePendingAuth(projectId);
        Set<String> teamIds = Stream.concat(
                        authOpt.map(SlackAuth::getTeamId).stream(),
                        projectStore.getProject(projectId, false)
                                .map(project -> project.getVersionedConfigAdmin().getConfig().getSlack())
                                .map(com.smotana.clearflask.api.model.Slack::getTeamId)
                                .stream())
                .filter(teamId -> !Strings.isNullOrEmpty(teamId))
                .collect(Collectors.toSet());
        teamIds.forEach(teamId -> deleteTeamMapping(teamId, projectId));

        // TODO: Clean up message mappings for this project
    }

    // ===== Inbound: Slack → ClearFlask =====

    @Override
    public Optional<IdeaAndIndexingFuture> slackMessageCreated(Project project, SlackMessageEvent event) {
        log.info("slackMessageCreated: project={}, channel={}, msgTs={}",
            project.getProjectId(), event.getChannelId(), event.getMessageTs());

        if (!config.enabled()) {
            log.debug("Slack integration not enabled in config");
            return Optional.empty();
        }

        com.smotana.clearflask.api.model.Slack slackConfig = project.getVersionedConfigAdmin().getConfig().getSlack();
        if (slackConfig == null) {
            log.debug("No Slack config found for project {}", project.getProjectId());
            return Optional.empty();
        }

        // Ignore messages from our bot
        if (event.getUserId() != null && event.getUserId().equals(slackConfig.getBotUserId())) {
            log.debug("Ignoring message from our bot: {}", event.getUserId());
            return Optional.empty();
        }

        // Ignore thread replies (handled by slackReplyCreated)
        if (event.getThreadTs() != null && !event.getThreadTs().equals(event.getMessageTs())) {
            log.debug("Ignoring thread reply (handled separately)");
            return Optional.empty();
        }

        // Find channel link for this channel
        Optional<SlackChannelLink> channelLinkOpt = findChannelLink(slackConfig, event.getChannelId());
        if (channelLinkOpt.isEmpty()) {
            log.info("No channel link configured for Slack channel {}. Add channel link in settings.", event.getChannelId());
            return Optional.empty();
        }

        SlackChannelLink link = channelLinkOpt.get();

        // Check if syncSlackToPosts is enabled (default: false as per user request)
        if (link.getSyncSlackToPosts() != Boolean.TRUE) {
            log.info("Slack → Posts disabled for channel {}. Enable 'Slack → Posts' in channel link settings.", event.getChannelId());
            return Optional.empty();
        }

        // Slack delivers an event again if any project failed to handle it or took too long
        if (getMessageMapping(project.getProjectId(), event.getChannelId(), event.getMessageTs()).isPresent()) {
            log.debug("Slack message {} is already imported", event.getMessageTs());
            return Optional.empty();
        }

        log.info("Creating CF post from Slack message: channel={}, category={}", event.getChannelId(), link.getCategoryId());

        // Generate deterministic post ID
        String postId = genDeterministicPostIdForSlackMessage(event.getChannelId(), event.getMessageTs());

        if (ideaStore.isImportedIdeaDeleted(project.getProjectId(), postId)) {
            log.debug("Post of Slack message {} was deleted", event.getMessageTs());
            return Optional.empty();
        }

        // Get or create user from Slack user
        UserModel user = getCfUserFromSlackUser(project.getProjectId(), event.getUserId());

        // Parse message: first line is title, rest is description
        String[] parts = SlackMessageText.toTitleAndDescription(event.getText());
        String title = parts[0];
        String description = parts[1];

        // Create the post
        IdeaModel idea = new IdeaModel(
                project.getProjectId(),
                postId,
                user.getUserId(),
                user.getName(),
                user.getIsMod(),
                user.getPic(),
                user.getPicUrl(),
                Instant.now(),
                title,
                markdownAndQuillUtil.markdownToQuill(project.getProjectId(), "slack-new-post", postId, description),
                null,
                null,
                null,
                null,
                null,
                null,
                link.getCategoryId(),
                ImportedIdeaDefaults.statusId(project, link.getCategoryId(), link.getInitialStatusId()).orElse(null),
                ImportedIdeaDefaults.tagIds(project, link.getCategoryId(), link.getCreateWithTags()),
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
                null,  // linkedGitHubUrl
                null,  // coverImg
                null,  // visibility
                null,  // adminNotes
                null   // externalUrl
        );
        Optional<IdeaAndIndexingFuture> resultOpt;
        try {
            resultOpt = Optional.of(ideaStore.createIdeaAndUpvote(idea));
        } catch (ApiException ex) {
            if (ex.getStatus() != Response.Status.CONFLICT) {
                throw ex;
            }
            // Created by an earlier delivery, which may not have got to storing the mapping
            resultOpt = Optional.empty();
        }

        // Store the mapping
        storeMessageMapping(project.getProjectId(), event, postId);

        return resultOpt;
    }

    @Override
    public Optional<CommentAndIndexingFuture<?>> slackReplyCreated(Project project, SlackMessageEvent event) {
        if (!config.enabled()) {
            return Optional.empty();
        }

        com.smotana.clearflask.api.model.Slack slackConfig = project.getVersionedConfigAdmin().getConfig().getSlack();
        if (slackConfig == null) {
            return Optional.empty();
        }

        // Ignore messages from our bot
        if (event.getUserId() != null && event.getUserId().equals(slackConfig.getBotUserId())) {
            return Optional.empty();
        }

        // This must be a thread reply
        if (event.getThreadTs() == null || event.getThreadTs().equals(event.getMessageTs())) {
            return Optional.empty();
        }

        // Find channel link
        Optional<SlackChannelLink> channelLinkOpt = findChannelLink(slackConfig, event.getChannelId());
        if (channelLinkOpt.isEmpty()) {
            return Optional.empty();
        }

        SlackChannelLink link = channelLinkOpt.get();

        // Check if syncRepliesToComments is enabled
        if (link.getSyncRepliesToComments() != Boolean.TRUE) {
            return Optional.empty();
        }

        // Find the post that corresponds to the thread
        Optional<SlackMessageMapping> mappingOpt = getMessageMapping(project.getProjectId(), event.getChannelId(), event.getThreadTs());
        if (mappingOpt.isEmpty()) {
            return Optional.empty();
        }

        // Slack delivers an event again if any project failed to handle it or took too long
        if (getCommentMapping(project.getProjectId(), event.getChannelId(), event.getThreadTs(), event.getMessageTs()).isPresent()) {
            return Optional.empty();
        }

        String postId = mappingOpt.get().getPostId();
        if (!isPostVisible(project, postId)) {
            return Optional.empty();
        }
        String commentId = genDeterministicCommentIdForSlackReply(event.getChannelId(), event.getThreadTs(), event.getMessageTs());

        // Get user
        UserModel user = getCfUserFromSlackUser(project.getProjectId(), event.getUserId());

        // Create comment
        Optional<CommentAndIndexingFuture<?>> resultOpt = commentStore.createCommentAndUpvoteIfNotExists(new CommentModel(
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
                markdownAndQuillUtil.markdownToQuill(project.getProjectId(), "slack-new-comment", commentId, SlackMessageText.toMarkdown(event.getText())),
                0,
                0)).map(Function.identity());

        // Store comment mapping
        storeCommentMapping(project.getProjectId(), event, postId, commentId);

        return resultOpt;
    }

    @Override
    public void slackMessageEdited(Project project, SlackMessageEvent event) {
        if (!config.enabled()) {
            return;
        }

        // Find existing mapping
        Optional<SlackMessageMapping> msgMappingOpt = getMessageMapping(
                project.getProjectId(), event.getChannelId(), event.getMessageTs());

        if (msgMappingOpt.isPresent()) {
            // It's a post edit
            if (!isPostSyncedFromSlack(project, event, msgMappingOpt.get())) {
                return;
            }
            String[] parts = SlackMessageText.toTitleAndDescription(event.getText());
            try {
                ideaStore.updateIdea(project.getProjectId(), msgMappingOpt.get().getPostId(),
                        com.smotana.clearflask.api.model.IdeaUpdateAdmin.builder()
                                .title(parts[0])
                                .description(markdownAndQuillUtil.markdownToQuill(
                                        project.getProjectId(), "slack-edit-post",
                                        msgMappingOpt.get().getPostId(), parts[1]))
                                .build(),
                        Optional.empty());
            } catch (Exception e) {
                log.warn("Failed to update post from Slack edit", e);
            }
            return;
        }

        // Check if it's a comment edit
        if (event.getThreadTs() != null) {
            Optional<SlackCommentMapping> commentMappingOpt = getCommentMapping(
                    project.getProjectId(), event.getChannelId(), event.getThreadTs(), event.getMessageTs());

            if (commentMappingOpt.isPresent() && isCommentSyncedFromSlack(project, event, commentMappingOpt.get())) {
                try {
                    commentStore.updateCommentIfNotDeleted(project.getProjectId(),
                            commentMappingOpt.get().getPostId(),
                            commentMappingOpt.get().getCommentId(),
                            Instant.now(),
                            com.smotana.clearflask.api.model.CommentUpdate.builder()
                                    .content(markdownAndQuillUtil.markdownToQuill(
                                            project.getProjectId(), "slack-edit-comment",
                                            commentMappingOpt.get().getCommentId(),
                                            SlackMessageText.toMarkdown(event.getText())))
                                    .build());
                } catch (Exception e) {
                    log.warn("Failed to update comment from Slack edit", e);
                }
            }
        }
    }

    @Override
    public void slackMessageDeleted(Project project, SlackMessageEvent event) {
        if (!config.enabled()) {
            return;
        }

        // Check if it's a post
        Optional<SlackMessageMapping> msgMappingOpt = getMessageMapping(
                project.getProjectId(), event.getChannelId(), event.getMessageTs());

        if (msgMappingOpt.isPresent()) {
            if (!isPostSyncedFromSlack(project, event, msgMappingOpt.get())) {
                return;
            }
            try {
                String postId = msgMappingOpt.get().getPostId();
                boolean isMerged = ideaStore.getIdea(project.getProjectId(), postId)
                        .map(IdeaModel::getMergedToPostId)
                        .isPresent();
                ideaStore.deleteIdea(project.getProjectId(), postId, true);
                if (!isMerged) {
                    // Otherwise comments are part of the discussion of the parent post
                    commentStore.deleteCommentsForIdea(project.getProjectId(), postId);
                }
                billing.recordUsage(Billing.UsageType.POST_DELETED,
                        projectStore.getProject(project.getProjectId(), false).map(p -> p.getAccountId()).orElse("unknown"),
                        project.getProjectId());
            } catch (ConditionalCheckFailedException e) {
                // Post already deleted
            }
            return;
        }

        // Check if it's a comment
        if (event.getThreadTs() != null) {
            Optional<SlackCommentMapping> commentMappingOpt = getCommentMapping(
                    project.getProjectId(), event.getChannelId(), event.getThreadTs(), event.getMessageTs());

            if (commentMappingOpt.isPresent() && isCommentSyncedFromSlack(project, event, commentMappingOpt.get())) {
                try {
                    commentStore.markAsDeletedComment(project.getProjectId(),
                            commentMappingOpt.get().getPostId(),
                            commentMappingOpt.get().getCommentId());
                } catch (ConditionalCheckFailedException e) {
                    // Comment already deleted
                }
            }
        }
    }

    // ===== Outbound: ClearFlask → Slack =====

    @Override
    public ListenableFuture<Optional<SlackMessageResult>> cfPostCreatedAsync(Project project, IdeaModel idea, UserModel author) {
        log.info("cfPostCreatedAsync: project={}, idea={}, category={}",
            project.getProjectId(), idea.getIdeaId(), idea.getCategoryId());

        if (!config.enabled()) {
            log.debug("Slack integration not enabled in config");
            return Futures.immediateFuture(Optional.empty());
        }

        if (!ideaStore.isContentSyncedOutward(project, idea)) {
            return Futures.immediateFuture(Optional.empty());
        }

        com.smotana.clearflask.api.model.Slack slackConfig = project.getVersionedConfigAdmin().getConfig().getSlack();
        if (slackConfig == null) {
            log.debug("No Slack config found for project {}", project.getProjectId());
            return Futures.immediateFuture(Optional.empty());
        }

        if (slackConfig.getChannelLinks() == null || slackConfig.getChannelLinks().isEmpty()) {
            log.info("No Slack channel links configured. Add channel links in settings to enable CF→Slack sync.");
            return Futures.immediateFuture(Optional.empty());
        }

        // Find channel link for this category
        Optional<SlackChannelLink> channelLinkOpt = slackConfig.getChannelLinks().stream()
                .filter(link -> idea.getCategoryId().equals(link.getCategoryId()))
                .findFirst();

        if (channelLinkOpt.isEmpty()) {
            log.debug("No Slack channel link found for category {}. Configure channel link for this category to enable sync.", idea.getCategoryId());
            return Futures.immediateFuture(Optional.empty());
        }

        SlackChannelLink link = channelLinkOpt.get();

        // Check if syncPostsToSlack is enabled (default: true)
        if (link.getSyncPostsToSlack() == Boolean.FALSE) {
            log.info("Posts → Slack disabled for category {}. Enable in channel link settings.", idea.getCategoryId());
            return Futures.immediateFuture(Optional.empty());
        }

        // Don't sync if post originated from Slack (prevent loop)
        Optional<SlackMessageMapping> existingMapping = getMessageMappingByPostId(project.getProjectId(), idea.getIdeaId());
        if (existingMapping.isPresent()) {
            log.debug("Post {} originated from Slack, skipping sync to prevent loop", idea.getIdeaId());
            return Futures.immediateFuture(Optional.empty());
        }

        log.info("Posting CF idea {} to Slack channel {}", idea.getIdeaId(), link.getChannelId());

        return submit(() -> {
            Optional<SlackClientProvider.SlackClientWithRateLimiter> clientOpt = slackClientProvider.getClient(project.getProjectId());
            if (clientOpt.isEmpty()) {
                return Optional.empty();
            }

            SlackClientProvider.SlackClientWithRateLimiter client = clientOpt.get();
            if (!client.getRateLimiter().tryAcquire()) {
                return Optional.empty();
            }

            // Build message
            String message = formatPostForSlack(project, idea, author);

            try {
                ChatPostMessageResponse response = client.getClient().chatPostMessage(r -> r
                        .channel(link.getChannelId())
                        .text(message)
                        .unfurlLinks(false)
                        .unfurlMedia(false));

                if (!response.isOk()) {
                    log.warn("Failed to post message to Slack for project {} post {}: {}",
                            project.getProjectId(), idea.getIdeaId(), response.getError());
                    return Optional.empty();
                }

                // Store mapping
                SlackMessageMapping mapping = SlackMessageMapping.builder()
                        .projectId(project.getProjectId())
                        .channelId(link.getChannelId())
                        .messageTs(response.getTs())
                        .postId(idea.getIdeaId())
                        .teamId(client.getTeamId())
                        .createdEpochMs(Instant.now().toEpochMilli())
                        .build();
                messageMappingSchema.table().putItem(messageMappingSchema.toItem(mapping));

                return Optional.of(new SlackMessageResult(
                        link.getChannelId(),
                        response.getTs(),
                        null));

            } catch (IOException | SlackApiException e) {
                log.warn("Error posting to Slack for project {} post {}",
                        project.getProjectId(), idea.getIdeaId(), e);
                return Optional.empty();
            }
        });
    }

    @Override
    public ListenableFuture<Optional<SlackMessageResult>> cfCommentCreatedAsync(Project project, IdeaModel idea, CommentModel comment, UserModel author) {
        if (!config.enabled()) {
            return Futures.immediateFuture(Optional.empty());
        }

        if (!ideaStore.isContentSyncedOutward(project, idea)) {
            return Futures.immediateFuture(Optional.empty());
        }

        com.smotana.clearflask.api.model.Slack slackConfig = project.getVersionedConfigAdmin().getConfig().getSlack();
        if (slackConfig == null || slackConfig.getChannelLinks() == null) {
            return Futures.immediateFuture(Optional.empty());
        }

        // Find the Slack message for this post
        Optional<SlackMessageMapping> mappingOpt = getMessageMappingByPostId(project.getProjectId(), idea.getIdeaId());
        if (mappingOpt.isEmpty()) {
            return Futures.immediateFuture(Optional.empty());
        }

        // Find link of the channel the message is in
        Optional<SlackChannelLink> channelLinkOpt = findChannelLink(slackConfig, mappingOpt.get().getChannelId(), idea.getCategoryId());

        if (channelLinkOpt.isEmpty()) {
            return Futures.immediateFuture(Optional.empty());
        }

        SlackChannelLink link = channelLinkOpt.get();

        // Check if syncCommentsToReplies is enabled
        if (link.getSyncCommentsToReplies() == Boolean.FALSE) {
            return Futures.immediateFuture(Optional.empty());
        }

        // Don't sync if comment originated from Slack
        Optional<SlackCommentMapping> existingCommentMapping = getCommentMappingByCommentId(
                project.getProjectId(), comment.getCommentId());
        if (existingCommentMapping.isPresent()) {
            return Futures.immediateFuture(Optional.empty());
        }

        SlackMessageMapping postMapping = mappingOpt.get();

        return submit(() -> {
            Optional<SlackClientProvider.SlackClientWithRateLimiter> clientOpt = slackClientProvider.getClient(project.getProjectId());
            if (clientOpt.isEmpty()) {
                return Optional.empty();
            }

            SlackClientProvider.SlackClientWithRateLimiter client = clientOpt.get();
            if (!client.getRateLimiter().tryAcquire()) {
                return Optional.empty();
            }

            String message = formatCommentForSlack(project, comment, author);

            try {
                ChatPostMessageResponse response = client.getClient().chatPostMessage(r -> r
                        .channel(postMapping.getChannelId())
                        .threadTs(postMapping.getMessageTs())
                        .text(message)
                        .unfurlLinks(false)
                        .unfurlMedia(false));

                if (!response.isOk()) {
                    log.warn("Failed to post reply to Slack for project {} comment {}: {}",
                            project.getProjectId(), comment.getCommentId(), response.getError());
                    return Optional.empty();
                }

                // Store comment mapping
                SlackCommentMapping commentMapping = SlackCommentMapping.builder()
                        .projectId(project.getProjectId())
                        .channelId(postMapping.getChannelId())
                        .threadTs(postMapping.getMessageTs())
                        .messageTs(response.getTs())
                        .postId(idea.getIdeaId())
                        .commentId(comment.getCommentId())
                        .teamId(client.getTeamId())
                        .createdEpochMs(Instant.now().toEpochMilli())
                        .build();
                commentMappingSchema.table().putItem(commentMappingSchema.toItem(commentMapping));

                return Optional.of(new SlackMessageResult(
                        postMapping.getChannelId(),
                        response.getTs(),
                        postMapping.getMessageTs()));

            } catch (IOException | SlackApiException e) {
                log.warn("Error posting reply to Slack for project {} comment {}",
                        project.getProjectId(), comment.getCommentId(), e);
                return Optional.empty();
            }
        });
    }

    @Override
    public ListenableFuture<Optional<SlackMessageResult>> cfCommentUpdatedAsync(Project project, IdeaModel idea, CommentModel comment, UserModel author) {
        if (!config.enabled()) {
            return Futures.immediateFuture(Optional.empty());
        }

        if (!ideaStore.isContentSyncedOutward(project, idea)) {
            return Futures.immediateFuture(Optional.empty());
        }

        com.smotana.clearflask.api.model.Slack slackConfig = project.getVersionedConfigAdmin().getConfig().getSlack();
        if (slackConfig == null || slackConfig.getChannelLinks() == null) {
            return Futures.immediateFuture(Optional.empty());
        }

        // Find the Slack message for this post
        Optional<SlackMessageMapping> postMappingOpt = getMessageMappingByPostId(project.getProjectId(), idea.getIdeaId());
        if (postMappingOpt.isEmpty()) {
            return Futures.immediateFuture(Optional.empty());
        }

        // Find link of the channel the message is in
        Optional<SlackChannelLink> channelLinkOpt = findChannelLink(slackConfig, postMappingOpt.get().getChannelId(), idea.getCategoryId());

        if (channelLinkOpt.isEmpty()) {
            return Futures.immediateFuture(Optional.empty());
        }

        SlackChannelLink link = channelLinkOpt.get();

        // Check if syncCommentsToReplies is enabled
        if (link.getSyncCommentsToReplies() == Boolean.FALSE) {
            return Futures.immediateFuture(Optional.empty());
        }

        // Check if we have a mapping for this comment
        Optional<SlackCommentMapping> commentMappingOpt = getCommentMappingByCommentId(
                project.getProjectId(), comment.getCommentId());

        SlackMessageMapping postMapping = postMappingOpt.get();

        return submit(() -> {
            Optional<SlackClientProvider.SlackClientWithRateLimiter> clientOpt = slackClientProvider.getClient(project.getProjectId());
            if (clientOpt.isEmpty()) {
                return Optional.empty();
            }

            SlackClientProvider.SlackClientWithRateLimiter client = clientOpt.get();
            if (!client.getRateLimiter().tryAcquire()) {
                return Optional.empty();
            }

            String message = formatCommentForSlack(project, comment, author);

            try {
                // If we have the comment mapping, update the existing Slack message
                if (commentMappingOpt.isPresent()) {
                    SlackCommentMapping commentMapping = commentMappingOpt.get();

                    ChatUpdateResponse updateResponse = client.getClient().chatUpdate(r -> r
                            .channel(commentMapping.getChannelId())
                            .ts(commentMapping.getMessageTs())
                            .text(message));

                    if (!updateResponse.isOk()) {
                        log.warn("Failed to update Slack reply for project {} comment {}: {}",
                                project.getProjectId(), comment.getCommentId(), updateResponse.getError());
                        // Fall through to post new update message
                    } else {
                        return Optional.of(new SlackMessageResult(
                                commentMapping.getChannelId(),
                                commentMapping.getMessageTs(),
                                commentMapping.getThreadTs()));
                    }
                }

                // If we don't have mapping or update failed, post a new reply saying the comment was updated
                String updateNotification = String.format("_%s updated their comment:_\n%s",
                        author != null ? SlackMrkdwn.escape(author.getName()) : "User",
                        message);

                ChatPostMessageResponse postResponse = client.getClient().chatPostMessage(r -> r
                        .channel(postMapping.getChannelId())
                        .threadTs(postMapping.getMessageTs())
                        .text(updateNotification)
                        .unfurlLinks(false)
                        .unfurlMedia(false));

                if (!postResponse.isOk()) {
                    log.warn("Failed to post comment update notification to Slack for project {} comment {}: {}",
                            project.getProjectId(), comment.getCommentId(), postResponse.getError());
                    return Optional.empty();
                }

                // Further updates change this reply instead of adding another one
                commentMappingSchema.table().putItem(commentMappingSchema.toItem(SlackCommentMapping.builder()
                        .projectId(project.getProjectId())
                        .channelId(postMapping.getChannelId())
                        .threadTs(postMapping.getMessageTs())
                        .messageTs(postResponse.getTs())
                        .postId(idea.getIdeaId())
                        .commentId(comment.getCommentId())
                        .teamId(client.getTeamId())
                        .createdEpochMs(Instant.now().toEpochMilli())
                        .build()));

                return Optional.of(new SlackMessageResult(
                        postMapping.getChannelId(),
                        postResponse.getTs(),
                        postMapping.getMessageTs()));

            } catch (IOException | SlackApiException e) {
                log.warn("Error updating comment in Slack for project {} comment {}",
                        project.getProjectId(), comment.getCommentId(), e);
                return Optional.empty();
            }
        });
    }

    @Override
    public ListenableFuture<Optional<SlackMessageResult>> cfPostStatusChangedAsync(Project project, IdeaModel idea, boolean suppressNotifications) {
        if (!config.enabled()) {
            return Futures.immediateFuture(Optional.empty());
        }

        if (!ideaStore.isContentSyncedOutward(project, idea)) {
            return Futures.immediateFuture(Optional.empty());
        }

        com.smotana.clearflask.api.model.Slack slackConfig = project.getVersionedConfigAdmin().getConfig().getSlack();
        if (slackConfig == null || slackConfig.getChannelLinks() == null) {
            return Futures.immediateFuture(Optional.empty());
        }

        // Find existing Slack message
        Optional<SlackMessageMapping> mappingOpt = getMessageMappingByPostId(project.getProjectId(), idea.getIdeaId());
        if (mappingOpt.isEmpty()) {
            return Futures.immediateFuture(Optional.empty());
        }

        // Find link of the channel the message is in
        Optional<SlackChannelLink> channelLinkOpt = findChannelLink(slackConfig, mappingOpt.get().getChannelId(), idea.getCategoryId());

        if (channelLinkOpt.isEmpty()) {
            return Futures.immediateFuture(Optional.empty());
        }

        SlackChannelLink link = channelLinkOpt.get();

        // Check if syncStatusUpdates is enabled
        if (link.getSyncStatusUpdates() == Boolean.FALSE) {
            return Futures.immediateFuture(Optional.empty());
        }

        SlackMessageMapping mapping = mappingOpt.get();
        if (suppressNotifications && isPostOfSlackMessage(mapping)) {
            return Futures.immediateFuture(Optional.empty());
        }

        return submit(() -> {
            Optional<SlackClientProvider.SlackClientWithRateLimiter> clientOpt = slackClientProvider.getClient(project.getProjectId());
            if (clientOpt.isEmpty()) {
                return Optional.empty();
            }

            SlackClientProvider.SlackClientWithRateLimiter client = clientOpt.get();
            if (!client.getRateLimiter().tryAcquire()) {
                return Optional.empty();
            }

            // Posts imported from Slack belong to a message of someone else, which cannot be edited
            if (isPostOfSlackMessage(mapping)) {
                return postStatusReply(project, idea, mapping, client);
            }

            // Get author info for the update message
            Optional<UserModel> authorOpt = userStore.getUser(project.getProjectId(), idea.getAuthorUserId());
            String message = formatPostForSlack(project, idea, authorOpt.orElse(null));

            try {
                ChatUpdateResponse response = client.getClient().chatUpdate(r -> r
                        .channel(mapping.getChannelId())
                        .ts(mapping.getMessageTs())
                        .text(message));

                if (!response.isOk()) {
                    if ("cant_update_message".equals(response.getError())) {
                        // Sent by a bot connected earlier
                        return suppressNotifications ? Optional.empty() : postStatusReply(project, idea, mapping, client);
                    }
                    log.warn("Failed to update Slack message for project {} post {}: {}",
                            project.getProjectId(), idea.getIdeaId(), response.getError());
                    return Optional.empty();
                }

                // Update last synced time
                SlackMessageMapping updatedMapping = mapping.toBuilder()
                        .lastSyncedEpochMs(Instant.now().toEpochMilli())
                        .build();
                messageMappingSchema.table().putItem(messageMappingSchema.toItem(updatedMapping));

                return Optional.of(new SlackMessageResult(
                        mapping.getChannelId(),
                        mapping.getMessageTs(),
                        null));

            } catch (IOException | SlackApiException e) {
                log.warn("Error updating Slack message for project {} post {}",
                        project.getProjectId(), idea.getIdeaId(), e);
                return Optional.empty();
            }
        });
    }

    private Optional<SlackMessageResult> postStatusReply(Project project, IdeaModel idea, SlackMessageMapping mapping,
            SlackClientProvider.SlackClientWithRateLimiter client) {
        Optional<String> statusNameOpt = getStatusName(project.getCategory(idea.getCategoryId()), idea);
        if (statusNameOpt.isEmpty()) {
            return Optional.empty();
        }
        String message = "Status changed to *" + SlackMrkdwn.escape(statusNameOpt.get()) + "*"
                + "\n" + formatPostLink(project, idea);
        try {
            ChatPostMessageResponse response = client.getClient().chatPostMessage(r -> r
                    .channel(mapping.getChannelId())
                    .threadTs(mapping.getMessageTs())
                    .text(message)
                    .unfurlLinks(false)
                    .unfurlMedia(false));

            if (!response.isOk()) {
                log.warn("Failed to post status to Slack for project {} post {}: {}",
                        project.getProjectId(), idea.getIdeaId(), response.getError());
                return Optional.empty();
            }

            return Optional.of(new SlackMessageResult(
                    mapping.getChannelId(),
                    response.getTs(),
                    mapping.getMessageTs()));

        } catch (IOException | SlackApiException e) {
            log.warn("Error posting status to Slack for project {} post {}",
                    project.getProjectId(), idea.getIdeaId(), e);
            return Optional.empty();
        }
    }

    @Override
    public ListenableFuture<Optional<SlackMessageResult>> cfResponseChangedAsync(Project project, IdeaModel idea) {
        if (!config.enabled()) {
            return Futures.immediateFuture(Optional.empty());
        }

        if (!ideaStore.isContentSyncedOutward(project, idea)) {
            return Futures.immediateFuture(Optional.empty());
        }

        if (Strings.isNullOrEmpty(idea.getResponseAsUnsafeHtml())) {
            return Futures.immediateFuture(Optional.empty());
        }

        com.smotana.clearflask.api.model.Slack slackConfig = project.getVersionedConfigAdmin().getConfig().getSlack();
        if (slackConfig == null || slackConfig.getChannelLinks() == null) {
            return Futures.immediateFuture(Optional.empty());
        }

        // Find existing Slack message
        Optional<SlackMessageMapping> mappingOpt = getMessageMappingByPostId(project.getProjectId(), idea.getIdeaId());
        if (mappingOpt.isEmpty()) {
            return Futures.immediateFuture(Optional.empty());
        }

        // Find link of the channel the message is in
        Optional<SlackChannelLink> channelLinkOpt = findChannelLink(slackConfig, mappingOpt.get().getChannelId(), idea.getCategoryId());

        if (channelLinkOpt.isEmpty()) {
            return Futures.immediateFuture(Optional.empty());
        }

        SlackChannelLink link = channelLinkOpt.get();

        // Check if syncResponseUpdates is enabled
        if (link.getSyncResponseUpdates() == Boolean.FALSE) {
            return Futures.immediateFuture(Optional.empty());
        }

        SlackMessageMapping mapping = mappingOpt.get();

        return submit(() -> {
            Optional<SlackClientProvider.SlackClientWithRateLimiter> clientOpt = slackClientProvider.getClient(project.getProjectId());
            if (clientOpt.isEmpty()) {
                return Optional.empty();
            }

            SlackClientProvider.SlackClientWithRateLimiter client = clientOpt.get();
            if (!client.getRateLimiter().tryAcquire()) {
                return Optional.empty();
            }

            String responseMessage = formatResponseForSlack(project, idea);

            try {
                ChatPostMessageResponse response = client.getClient().chatPostMessage(r -> r
                        .channel(mapping.getChannelId())
                        .threadTs(mapping.getMessageTs())
                        .text(responseMessage)
                        .unfurlLinks(false)
                        .unfurlMedia(false));

                if (!response.isOk()) {
                    log.warn("Failed to post response to Slack for project {} post {}: {}",
                            project.getProjectId(), idea.getIdeaId(), response.getError());
                    return Optional.empty();
                }

                return Optional.of(new SlackMessageResult(
                        mapping.getChannelId(),
                        response.getTs(),
                        mapping.getMessageTs()));

            } catch (IOException | SlackApiException e) {
                log.warn("Error posting response to Slack for project {} post {}",
                        project.getProjectId(), idea.getIdeaId(), e);
                return Optional.empty();
            }
        });
    }

    // ===== Helper Methods =====

    private Optional<SlackChannelLink> findChannelLink(com.smotana.clearflask.api.model.Slack slackConfig, String channelId) {
        if (slackConfig.getChannelLinks() == null) {
            return Optional.empty();
        }
        return slackConfig.getChannelLinks().stream()
                .filter(link -> channelId.equals(link.getChannelId()))
                .findFirst();
    }

    /** An earlier channel of the post may since have been unlinked, or linked to another category. */
    private Optional<SlackChannelLink> findChannelLink(com.smotana.clearflask.api.model.Slack slackConfig, String channelId, String categoryId) {
        return slackConfig.getChannelLinks().stream()
                .filter(link -> channelId.equals(link.getChannelId()))
                .filter(link -> categoryId.equals(link.getCategoryId()))
                .findFirst();
    }

    /**
     * Message mappings exist for both directions. Only posts that were created from a Slack message, in a channel that
     * still has that sync turned on, may be changed by later edits and deletes of that message.
     */
    private boolean isPostSyncedFromSlack(Project project, SlackMessageEvent event, SlackMessageMapping mapping) {
        return isPostOfSlackMessage(mapping)
                && isInboundSyncEnabled(project, event, SlackChannelLink::getSyncSlackToPosts)
                && isPostVisible(project, mapping.getPostId());
    }

    private boolean isPostOfSlackMessage(SlackMessageMapping mapping) {
        return genDeterministicPostIdForSlackMessage(mapping.getChannelId(), mapping.getMessageTs()).equals(mapping.getPostId());
    }

    private boolean isCommentSyncedFromSlack(Project project, SlackMessageEvent event, SlackCommentMapping mapping) {
        return genDeterministicCommentIdForSlackReply(event.getChannelId(), event.getThreadTs(), event.getMessageTs()).equals(mapping.getCommentId())
                && isInboundSyncEnabled(project, event, SlackChannelLink::getSyncRepliesToComments)
                && isPostVisible(project, mapping.getPostId());
    }

    private boolean isInboundSyncEnabled(Project project, SlackMessageEvent event, Function<SlackChannelLink, Boolean> syncSwitch) {
        com.smotana.clearflask.api.model.Slack slackConfig = project.getVersionedConfigAdmin().getConfig().getSlack();
        return slackConfig != null
                && (event.getUserId() == null || !event.getUserId().equals(slackConfig.getBotUserId()))
                && findChannelLink(slackConfig, event.getChannelId())
                .map(syncSwitch)
                .orElse(false);
    }

    /** Members of a linked channel are not necessarily moderators, so Private posts are not synced in either direction. */
    private boolean isPostVisible(Project project, String postId) {
        return ideaStore.getIdea(project.getProjectId(), postId)
                .filter(ideaStore::isSyncedOutward)
                .isPresent();
    }

    private String genDeterministicPostIdForSlackMessage(String channelId, String messageTs) {
        return POST_SOURCE_SLACK + "-" + channelId + "-" + messageTs.replace(".", "-");
    }

    private String genDeterministicCommentIdForSlackReply(String channelId, String threadTs, String messageTs) {
        return POST_SOURCE_SLACK + "-" + messageTs.replace(".", "-");
    }

    private UserModel getCfUserFromSlackUser(String projectId, String slackUserId) {
        String cfUserId = USER_GUID_SLACK_PREFIX + slackUserId;

        // Check if user already exists
        Optional<UserModel> existingUser = userStore.getUser(projectId, cfUserId);
        if (existingUser.isPresent()) {
            return existingUser.get();
        }

        // Try to get user info from Slack
        String userName = "Slack User";
        String email = null;

        Optional<SlackClientProvider.SlackClientWithRateLimiter> clientOpt = slackClientProvider.getClient(projectId);
        if (clientOpt.isPresent() && clientOpt.get().getRateLimiter().tryAcquire()) {
            try {
                UsersInfoResponse userInfo = clientOpt.get().getClient().usersInfo(r -> r.user(slackUserId));
                if (userInfo.isOk() && userInfo.getUser() != null) {
                    if (userInfo.getUser().getRealName() != null) {
                        userName = userInfo.getUser().getRealName();
                    } else if (userInfo.getUser().getName() != null) {
                        userName = userInfo.getUser().getName();
                    }
                    if (userInfo.getUser().getProfile() != null) {
                        email = userInfo.getUser().getProfile().getEmail();
                    }
                }
            } catch (IOException | SlackApiException e) {
                log.debug("Could not fetch Slack user info for {}", slackUserId, e);
            }
        }

        // Create the user
        return userStore.createIntegrationUser(new UserModel(
                projectId,
                cfUserId,
                null, // ssoGuid
                false, // isMod
                userName,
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
                true // importedOnly
        ));
    }

    private String formatPostForSlack(Project project, IdeaModel idea, UserModel author) {
        StringBuilder sb = new StringBuilder();

        // Title
        sb.append("*").append(SlackMrkdwn.escape(idea.getTitle())).append("*\n\n");

        // Description (convert from Quill to text)
        if (!Strings.isNullOrEmpty(idea.getDescriptionAsUnsafeHtml())) {
            String markdown = markdownAndQuillUtil.quillToMarkdown(markdownAndQuillUtil.linkImages(idea.getDescriptionSanitized(sanitizer), getPostUrl(project, idea.getIdeaId())));
            sb.append(SlackMrkdwn.fromMarkdown(markdown)).append("\n\n");
        }

        // Category and status
        Optional<Category> categoryOpt = project.getCategory(idea.getCategoryId());
        sb.append("📁 ");
        sb.append(SlackMrkdwn.escape(categoryOpt.map(Category::getName).orElse("Unknown")));

        getStatusName(categoryOpt, idea)
                .ifPresent(statusName -> sb.append(" • ").append(SlackMrkdwn.escape(statusName)));

        // Author
        if (author != null) {
            sb.append(" • 👤 ").append(SlackMrkdwn.escape(author.getName()));
        }

        // Link to post
        sb.append("\n").append(formatPostLink(project, idea));

        return sb.toString();
    }

    private String getPostUrl(Project project, String postId) {
        return Application.getUrlScheme(configApp) + project.getHostname() + "/post/" + postId;
    }

    private String formatPostLink(Project project, IdeaModel idea) {
        return "<" + getPostUrl(project, idea.getIdeaId()) + "|View in ClearFlask>";
    }

    private Optional<String> getStatusName(Optional<Category> categoryOpt, IdeaModel idea) {
        if (Strings.isNullOrEmpty(idea.getStatusId())) {
            return Optional.empty();
        }
        return categoryOpt.flatMap(category -> category.getWorkflow().getStatuses().stream()
                        .filter(status -> idea.getStatusId().equals(status.getStatusId()))
                        .findFirst())
                .map(IdeaStatus::getName);
    }

    private String formatCommentForSlack(Project project, CommentModel comment, UserModel author) {
        StringBuilder sb = new StringBuilder();

        if (author != null) {
            sb.append("💬 *").append(SlackMrkdwn.escape(author.getName())).append("* commented:\n");
        }

        String markdown = markdownAndQuillUtil.quillToMarkdown(markdownAndQuillUtil.linkImages(comment.getContentSanitized(sanitizer), getPostUrl(project, comment.getIdeaId())));
        sb.append(SlackMrkdwn.fromMarkdown(markdown));

        return sb.toString();
    }

    private String formatResponseForSlack(Project project, IdeaModel idea) {
        StringBuilder sb = new StringBuilder();

        sb.append("📢 *Official Response");
        if (!Strings.isNullOrEmpty(idea.getResponseAuthorName())) {
            sb.append(" from ").append(SlackMrkdwn.escape(idea.getResponseAuthorName()));
        }
        sb.append("*:\n");

        String markdown = markdownAndQuillUtil.quillToMarkdown(markdownAndQuillUtil.linkImages(idea.getResponseSanitized(sanitizer), getPostUrl(project, idea.getIdeaId())));
        sb.append(SlackMrkdwn.fromMarkdown(markdown));

        return sb.toString();
    }

    // ===== DynamoDB Operations =====

    private void storeMessageMapping(String projectId, SlackMessageEvent event, String postId) {
        SlackMessageMapping mapping = SlackMessageMapping.builder()
                .projectId(projectId)
                .channelId(event.getChannelId())
                .messageTs(event.getMessageTs())
                .postId(postId)
                .teamId(event.getTeamId())
                .createdEpochMs(Instant.now().toEpochMilli())
                .build();
        messageMappingSchema.table().putItem(messageMappingSchema.toItem(mapping));
    }

    private void storeCommentMapping(String projectId, SlackMessageEvent event, String postId, String commentId) {
        SlackCommentMapping mapping = SlackCommentMapping.builder()
                .projectId(projectId)
                .channelId(event.getChannelId())
                .threadTs(event.getThreadTs())
                .messageTs(event.getMessageTs())
                .postId(postId)
                .commentId(commentId)
                .teamId(event.getTeamId())
                .createdEpochMs(Instant.now().toEpochMilli())
                .build();
        commentMappingSchema.table().putItem(commentMappingSchema.toItem(mapping));
    }

    private Optional<SlackMessageMapping> getMessageMapping(String projectId, String channelId, String messageTs) {
        return Optional.ofNullable(messageMappingSchema.fromItem(
                messageMappingSchema.table().getItem(new GetItemSpec()
                        .withPrimaryKey(messageMappingSchema.primaryKey(ImmutableMap.of(
                                "projectId", projectId,
                                "channelId", channelId,
                                "messageTs", messageTs))))));
    }

    private Optional<SlackMessageMapping> getMessageMappingByPostId(String projectId, String postId) {
        return StreamSupport.stream(messageMappingByPostIdSchema.index().query(new QuerySpec()
                                .withHashKey(messageMappingByPostIdSchema.partitionKey(Map.of(
                                        "projectId", projectId)))
                                .withRangeKeyCondition(new RangeKeyCondition(messageMappingByPostIdSchema.rangeKeyName())
                                        .eq(messageMappingByPostIdSchema.rangeValuePartial(Map.of(
                                                "postId", postId)))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(messageMappingByPostIdSchema::fromItem)
                .findFirst();
    }

    private Optional<SlackCommentMapping> getCommentMapping(String projectId, String channelId, String threadTs, String messageTs) {
        return Optional.ofNullable(commentMappingSchema.fromItem(
                commentMappingSchema.table().getItem(new GetItemSpec()
                        .withPrimaryKey(commentMappingSchema.primaryKey(ImmutableMap.of(
                                "projectId", projectId,
                                "channelId", channelId,
                                "threadTs", threadTs,
                                "messageTs", messageTs))))));
    }

    private Optional<SlackCommentMapping> getCommentMappingByCommentId(String projectId, String commentId) {
        return StreamSupport.stream(commentMappingByCommentIdSchema.index().query(new QuerySpec()
                                .withHashKey(commentMappingByCommentIdSchema.partitionKey(Map.of(
                                        "projectId", projectId)))
                                .withRangeKeyCondition(new RangeKeyCondition(commentMappingByCommentIdSchema.rangeKeyName())
                                        .eq(commentMappingByCommentIdSchema.rangeValuePartial(Map.of(
                                                "commentId", commentId)))))
                        .pages()
                        .spliterator(), false)
                .flatMap(p -> StreamSupport.stream(p.spliterator(), false))
                .map(commentMappingByCommentIdSchema::fromItem)
                // Comment may have been posted again after its reply could not be updated
                .max(Comparator.comparingLong(SlackCommentMapping::getCreatedEpochMs));
    }

    private <T> ListenableFuture<T> submit(Callable<T> callable) {
        return executor.submit(callable);
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(SlackStore.class).to(SlackStoreImpl.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(SlackStoreImpl.class).asEagerSingleton();
            }
        };
    }
}
