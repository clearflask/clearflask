// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.slack;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import com.slack.api.RequestConfigurator;
import com.slack.api.methods.MethodsClient;
import com.slack.api.methods.request.auth.AuthTestRequest;
import com.slack.api.methods.request.chat.ChatPostMessageRequest;
import com.slack.api.methods.request.chat.ChatUpdateRequest;
import com.slack.api.methods.request.conversations.ConversationsInfoRequest;
import com.slack.api.methods.request.conversations.ConversationsListRequest;
import com.slack.api.methods.request.users.UsersConversationsRequest;
import com.slack.api.methods.response.auth.AuthTestResponse;
import com.slack.api.methods.response.chat.ChatPostMessageResponse;
import com.slack.api.methods.response.chat.ChatUpdateResponse;
import com.slack.api.methods.response.conversations.ConversationsInfoResponse;
import com.slack.api.methods.response.conversations.ConversationsListResponse;
import com.slack.api.methods.response.oauth.OAuthV2AccessResponse;
import com.slack.api.methods.response.users.UsersConversationsResponse;
import com.slack.api.model.Conversation;
import com.slack.api.model.ResponseMetadata;
import com.smotana.clearflask.api.model.Category;
import com.smotana.clearflask.api.model.CommentUpdate;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.IdeaStatus;
import com.smotana.clearflask.api.model.IdeaUpdateAdmin;
import com.smotana.clearflask.api.model.IdeaVisibility;
import com.smotana.clearflask.api.model.Slack;
import com.smotana.clearflask.api.model.SlackChannelLink;
import com.smotana.clearflask.api.model.VersionedConfigAdmin;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.SlackStore;
import com.smotana.clearflask.store.SlackStore.SlackAuth;
import com.smotana.clearflask.store.SlackStore.SlackMessageEvent;
import com.smotana.clearflask.store.SlackStore.SlackTeamMapping;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.MarkdownAndQuillUtil;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.TableSchema;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import javax.ws.rs.core.Response;
import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class SlackStoreTest extends AbstractTest {

    private static final String TEAM = "T1";
    private static final String CHANNEL = "C1";
    private static final String BOT = "UBOT";
    private static final String CATEGORY = "category";

    @Inject
    private SlackStore store;
    @Inject
    private SlackClientProvider slackClientProvider;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private IdeaStore ideaStore;
    @Inject
    private CommentStore commentStore;
    @Inject
    private UserStore userStore;
    @Inject
    private ContentStore contentStore;

    private final MethodsClient client = mock(MethodsClient.class);
    private String accountId = "account";
    private String nextCursor;

    @Override
    protected void configure() {
        super.configure();
        bindMock(SlackClientProvider.class);
        bindMock(ProjectStore.class);
        bindMock(IdeaStore.class);
        bindMock(CommentStore.class);
        bindMock(UserStore.class);
        bindMock(ContentStore.class);
        bindMock(Billing.class);
        install(InMemoryDynamoDbProvider.module());
        install(SingleTableProvider.module());
        install(Sanitizer.module());
        install(MarkdownAndQuillUtil.module());
        install(SlackStoreImpl.module());
    }

    @Before
    public void setupMocks() throws Exception {
        when(contentStore.getScheme()).thenReturn("https");
        when(ideaStore.createIdeaAndUpvote(any())).thenReturn(mock(IdeaStore.IdeaAndIndexingFuture.class));
        when(commentStore.createCommentAndUpvoteIfNotExists(any())).thenReturn(Optional.of(mock(CommentStore.CommentAndIndexingFuture.class)));
        when(ideaStore.isSyncedOutward(any())).thenCallRealMethod();
        when(ideaStore.isContentSyncedOutward(any(), any())).thenCallRealMethod();
        when(slackClientProvider.getOAuthClient()).thenReturn(client);
        when(slackClientProvider.getClientWithToken(anyString())).thenReturn(client);
        when(slackClientProvider.getClient(anyString())).thenReturn(Optional.of(
                new SlackClientProvider.SlackClientWithRateLimiter(client, () -> true, TEAM, BOT)));
        when(projectStore.getProject(anyString(), anyBoolean())).thenReturn(Optional.empty());
        mockChannels();
    }

    @Test(timeout = 20_000L)
    public void workspaceRequiresAuthorization() throws Exception {
        connect("victim", TEAM);
        ConfigAdmin victimConfig = config("victim", slack(TEAM));
        save(null, victimConfig);
        assertProjects("victim");

        // Not authorized at all, authorized for another workspace, and on project creation
        ConfigAdmin attackerConfig = config("attacker", slack(TEAM));
        assertRejected(config("attacker", null), attackerConfig);
        connect("attacker", "T2");
        assertRejected(config("attacker", slack("T2")), attackerConfig);
        assertThrows(ApiException.class, () -> store.validateConfig(Optional.empty(), attackerConfig));

        // Already saved before validation existed: saving still works, but gets no events
        save(attackerConfig, attackerConfig);
        assertProjects("victim");
        assertFalse(store.isAuthorizedForTeam(project(attackerConfig), TEAM));
        assertTrue(store.isAuthorizedForTeam(project(victimConfig), TEAM));

        // Neither removing nor changing it affects the other project
        save(attackerConfig, config("attacker", slack("T2")));
        save(attackerConfig, config("attacker", null));
        store.removeIntegration("attacker");
        assertProjects("victim");
    }

    @Test(timeout = 20_000L)
    public void disconnectForgetsAuthorization() throws Exception {
        connect("p", TEAM);
        ConfigAdmin connected = config("p", slack(TEAM));
        save(null, connected);
        assertEquals(Optional.of("xoxb-" + TEAM), store.getAccessTokenForProject(project(connected)));

        // Validation alone, such as for a save that fails later, changes nothing
        store.validateConfig(Optional.of(connected), config("p", null));
        assertTrue(store.getAccessTokenForProject(project(connected)).isPresent());

        save(connected, config("p", null));
        assertProjects();
        assertEquals(Optional.empty(), store.getAccessTokenForProject(project(connected)));
        assertRejected(config("p", null), connected);
    }

    @Test(timeout = 20_000L)
    public void unusedAuthorizationExpires() throws Exception {
        ConfigAdmin disconnected = config("p", null);
        ConfigAdmin connected = config("p", slack(TEAM));

        // Left behind by a disconnect
        connect("p", TEAM);
        ageAuth("p", SlackStoreImpl.AUTH_LINK_EXPIRY.plusMinutes(1));
        assertRejected(disconnected, connected);
        assertEquals(Optional.empty(), store.getAccessTokenForProject(project(connected)));

        // Setup published a while after the OAuth step
        connect("p", TEAM);
        ageAuth("p", SlackStoreImpl.AUTH_LINK_EXPIRY.minusMinutes(1));
        save(disconnected, connected);

        // Does not expire while in use, even if linking another workspace is rejected
        ageAuth("p", SlackStoreImpl.AUTH_LINK_EXPIRY.multipliedBy(100));
        save(connected, connected);
        assertRejected(connected, config("p", slack("T2")));
        assertTrue(store.isAuthorizedForTeam(project(connected), TEAM));
        assertProjects("p");
        assertEquals(Optional.of("xoxb-" + TEAM), store.getAccessTokenForProject(project(connected)));
    }

    @Test(timeout = 20_000L)
    public void projectDeletionForgetsAuthorization() throws Exception {
        connect("p", TEAM);
        ConfigAdmin connected = config("p", slack(TEAM));
        save(null, connected);
        store.removeIntegration("p");
        assertProjects();
        assertEquals(Optional.empty(), store.getAccessTokenForProject(project(connected)));
    }

    @Test(timeout = 20_000L)
    public void tokenIsOnlyUsedForItsWorkspace() throws Exception {
        connect("p", "T2");
        assertEquals(Optional.empty(), store.getAccessTokenForProject(project(
                config("p", slack(TEAM).toBuilder().accessToken("xoxb-legacy").build()))));
    }

    @Test(timeout = 20_000L)
    public void legacyConfigTokenIsVerifiedWithSlack() throws Exception {
        ConfigAdmin legacy = config("legacy", slack(TEAM).toBuilder().accessToken("xoxb-legacy").build());

        // Token of some other workspace
        AuthTestResponse authTest = new AuthTestResponse();
        authTest.setOk(true);
        authTest.setTeamId("T2");
        authTest.setBotId("B1");
        authTest.setUserId(BOT);
        when(client.authTest(anyConfigurator(AuthTestRequest.AuthTestRequestBuilder.class))).thenReturn(authTest);
        save(legacy, legacy);
        assertProjects();
        assertEquals(Optional.of("xoxb-legacy"), store.getAccessTokenForProject(project(legacy)));

        // Remembered for a while, so use a different token
        authTest.setTeamId(TEAM);
        legacy = config("legacy", slack(TEAM).toBuilder().accessToken("xoxb-legacy2").build());
        save(legacy, legacy);
        assertProjects("legacy");
        assertTrue(store.isAuthorizedForTeam(project(legacy), TEAM));
        verify(client, times(2)).authTest(anyConfigurator(AuthTestRequest.AuthTestRequestBuilder.class));

        // Token of an unrelated app cannot join the workspace of another account
        authTest.setUserId("UOTHERBOT");
        ConfigAdmin other = config("other", slack(TEAM).toBuilder().accessToken("xoxb-other").build());
        accountId = "otherAccount";
        save(other, other);
        assertProjects("legacy");

        // Token of the same app can
        authTest.setUserId(BOT);
        other = config("other", slack(TEAM).toBuilder().accessToken("xoxb-other2").build());
        save(other, other);
        assertProjects("legacy", "other");
    }

    @Test(timeout = 20_000L)
    public void legacyProjectThatReceivedEventsKeepsThem() throws Exception {
        connect("b", TEAM);
        Project b = existing(config("b", slack(TEAM)));
        accountId = "otherAccount";
        Project a = existing(config("a", slack(TEAM).toBuilder().accessToken("xoxb-legacy").build()));
        TableSchema<SlackTeamMapping> schema = schema("teamMappingSchema");
        schema.table().putItem(schema.toItem(SlackTeamMapping.builder()
                .teamId(TEAM).accountId("otherAccount").projectId("a").updatedEpochMs(1L).build()));
        doAnswer(invocation -> {
            Consumer<Project> consumer = invocation.getArgument(0);
            ImmutableList.of(b, a).forEach(consumer);
            return null;
        }).when(projectStore).listAllProjects(any(), any());
        AuthTestResponse authTest = new AuthTestResponse();
        authTest.setOk(true);
        authTest.setTeamId(TEAM);
        authTest.setBotId("B1");
        authTest.setUserId("UOLDBOT");
        when(client.authTest(anyConfigurator(AuthTestRequest.AuthTestRequestBuilder.class))).thenReturn(authTest);

        assertProjects("a", "b");
    }

    @Test(timeout = 20_000L)
    public void eventsDeliveredAgainAreImportedOnce() throws Exception {
        Project project = project(config("p", slack(TEAM)));
        String postId = "slack-" + CHANNEL + "-100-1";
        mockSlackUser();
        idea(postId, null);
        SlackMessageEvent message = event("U1", "100.1", null, "hello");
        SlackMessageEvent reply = event("U1", "100.2", "100.1", "reply");

        // Post created by an earlier delivery that failed before storing the mapping
        doThrow(new ApiException(Response.Status.SERVICE_UNAVAILABLE)).when(ideaStore).createIdeaAndUpvote(any());
        assertThrows(ApiException.class, () -> store.slackMessageCreated(project, message));
        doThrow(new ApiException(Response.Status.CONFLICT)).when(ideaStore).createIdeaAndUpvote(any());
        assertFalse(store.slackMessageCreated(project, message).isPresent());
        assertFalse(store.slackMessageCreated(project, message).isPresent());
        verify(ideaStore, times(2)).createIdeaAndUpvote(any());

        assertTrue(store.slackReplyCreated(project, reply).isPresent());
        assertFalse(store.slackReplyCreated(project, reply).isPresent());
        verify(commentStore, times(1)).createCommentAndUpvoteIfNotExists(any());
        verify(commentStore, never()).createCommentAndUpvote(any());
    }

    @Test(timeout = 20_000L)
    public void postDeletedBetweenDeliveriesIsNotImportedAgain() throws Exception {
        mockSlackUser();
        when(ideaStore.isImportedIdeaDeleted("p", "slack-" + CHANNEL + "-100-1")).thenReturn(true);
        assertFalse(store.slackMessageCreated(project(config("p", slack(TEAM))), event("U1", "100.1", null, "hello")).isPresent());
        verify(ideaStore, never()).createIdeaAndUpvote(any());
    }

    @Test(timeout = 20_000L)
    public void anotherWorkspaceTakesOverOnceItIsPublished() throws Exception {
        connect("p", TEAM);
        ConfigAdmin connected = config("p", slack(TEAM));
        ConfigAdmin other = config("p", slack("T2"));
        save(config("p", null), connected);

        // Abandoned before publishing
        connect("p", "T2");
        assertProjects("p");
        assertEquals(Optional.of("xoxb-" + TEAM), store.getAccessTokenForProject(project(connected)));
        save(connected, connected);
        assertEquals(Optional.of("xoxb-" + TEAM), store.getAccessTokenForProject(project(connected)));

        // Published
        save(connected, other);
        assertEquals(Optional.of("xoxb-T2"), store.getAccessTokenForProject(project(other)));
        assertTrue(store.isAuthorizedForTeam(project(other), "T2"));
        assertEquals(Optional.empty(), store.getAccessTokenForProject(project(connected)));
        assertRejected(other, connected);

        // Reconnected, then published too late or after a disconnect
        connect("p", TEAM);
        TableSchema<SlackStore.SlackPendingAuth> schema = schema("pendingAuthSchema");
        SlackStore.SlackPendingAuth pending = schema.fromItem(schema.table().getItem(schema.primaryKey(Map.of("projectId", "p"))));
        schema.table().putItem(schema.toItem(pending.toBuilder()
                .updatedEpochMs(Instant.now().minus(SlackStoreImpl.AUTH_LINK_EXPIRY.plusMinutes(1)).toEpochMilli()).build()));
        assertRejected(other, connected);
        assertTrue(store.isAuthorizedForTeam(project(other), "T2"));
        connect("p", TEAM);
        save(other, config("p", null));
        assertRejected(config("p", null), connected);
    }

    @Test(timeout = 20_000L)
    public void allPagesOfChannelsAreListed() throws Exception {
        connect("p", TEAM);
        existing(config("p", slack(TEAM)));
        doAnswer(invocation -> {
            RequestConfigurator<ConversationsListRequest.ConversationsListRequestBuilder> configurator = invocation.getArgument(0);
            String cursor = configurator.configure(ConversationsListRequest.builder()).build().getCursor();
            ConversationsListResponse response = new ConversationsListResponse();
            response.setOk(!"3".equals(cursor));
            response.setError("ratelimited");
            response.setChannels(ImmutableList.of(conversation("C" + cursor, false)));
            ResponseMetadata metadata = new ResponseMetadata();
            metadata.setNextCursor(cursor == null ? "2" : "2".equals(cursor) ? nextCursor : "");
            response.setResponseMetadata(metadata);
            return response;
        }).when(client).conversationsList(anyConfigurator(ConversationsListRequest.ConversationsListRequestBuilder.class));
        assertEquals(ImmutableSet.of("Cnull", "C2"), availableChannels());

        // What was listed is kept if the rest fails
        nextCursor = "3";
        assertEquals(ImmutableSet.of("Cnull", "C2"), availableChannels());
        // Never ends
        nextCursor = "2";
        assertEquals(ImmutableSet.of("Cnull", "C2"), availableChannels());
    }

    @Test(timeout = 20_000L)
    public void statusOfPostFromSlackIsSentAsReply() throws Exception {
        Project project = project(config("p", slack(TEAM)));
        IdeaStatus status = mock(IdeaStatus.class);
        when(status.getStatusId()).thenReturn("done");
        when(status.getName()).thenReturn("Done & dusted");
        Category category = mock(Category.class, RETURNS_DEEP_STUBS);
        when(category.getWorkflow().getStatuses()).thenReturn(ImmutableList.of(status));
        when(project.getCategory(CATEGORY)).thenReturn(Optional.of(category));
        String postId = "slack-" + CHANNEL + "-100-1";
        mockSlackUser();
        store.slackMessageCreated(project, event("U1", "100.1", null, "hello"));
        mockPostMessage("100.2");

        IdeaModel idea = idea(postId, null).toBuilder().statusId("done").build();
        assertFalse(store.cfPostStatusChangedAsync(project, idea, true).get(5, TimeUnit.SECONDS).isPresent());
        verify(client, never()).chatPostMessage(anyConfigurator(ChatPostMessageRequest.ChatPostMessageRequestBuilder.class));
        assertEquals("100.1", store.cfPostStatusChangedAsync(project, idea, false).get(5, TimeUnit.SECONDS).get().getThreadTs());
        verify(client, never()).chatUpdate(anyConfigurator(ChatUpdateRequest.ChatUpdateRequestBuilder.class));
        ArgumentCaptor<RequestConfigurator<ChatPostMessageRequest.ChatPostMessageRequestBuilder>> request = ArgumentCaptor.forClass(RequestConfigurator.class);
        verify(client).chatPostMessage(request.capture());
        assertTrue(request.getValue().configure(ChatPostMessageRequest.builder()).build().getText().startsWith("Status changed to *Done &amp; dusted*\n"));

        // Message of our own is edited, unless it was sent by another bot
        IdeaModel portalIdea = idea("post", null).toBuilder().statusId("done").build();
        store.cfPostCreatedAsync(project, portalIdea, user()).get(5, TimeUnit.SECONDS);
        ChatUpdateResponse update = new ChatUpdateResponse();
        update.setOk(true);
        when(client.chatUpdate(anyConfigurator(ChatUpdateRequest.ChatUpdateRequestBuilder.class))).thenReturn(update);
        assertNull(store.cfPostStatusChangedAsync(project, portalIdea, false).get(5, TimeUnit.SECONDS).get().getThreadTs());
        assertNull(store.cfPostStatusChangedAsync(project, portalIdea, true).get(5, TimeUnit.SECONDS).get().getThreadTs());
        update.setOk(false);
        update.setError("cant_update_message");
        assertFalse(store.cfPostStatusChangedAsync(project, portalIdea, true).get(5, TimeUnit.SECONDS).isPresent());
        assertEquals("100.2", store.cfPostStatusChangedAsync(project, portalIdea, false).get(5, TimeUnit.SECONDS).get().getThreadTs());
    }

    @Test(timeout = 20_000L)
    public void projectsOfSameWorkspaceAllReceiveEvents() throws Exception {
        connect("a", TEAM);
        connect("b", TEAM);
        ConfigAdmin a = config("a", slack(TEAM));
        ConfigAdmin b = config("b", slack(TEAM));
        save(null, a);
        save(null, b);
        assertProjects("a", "b");
        save(a, a);
        assertProjects("a", "b");

        save(a, config("a", null));
        assertProjects("b");
    }

    @Test(timeout = 20_000L)
    public void projectsConnectedEarlierAreFoundOnce() throws Exception {
        connect("a", TEAM);
        connect("b", TEAM);
        Project a = existing(config("a", slack(TEAM)));
        Project b = existing(config("b", slack(TEAM)));
        Project unrelated = existing(config("c", null));
        // Only the last one saved used to be mapped
        TableSchema<SlackTeamMapping> schema = schema("teamMappingSchema");
        schema.table().putItem(schema.toItem(SlackTeamMapping.builder()
                .teamId(TEAM).accountId("account").projectId("b").updatedEpochMs(1L).build()));
        doAnswer(invocation -> {
            Consumer<Project> consumer = invocation.getArgument(0);
            ImmutableList.of(a, b, unrelated).forEach(consumer);
            return null;
        }).when(projectStore).listAllProjects(any(), any());

        assertProjects("a", "b");
        assertProjects("a", "b");
        assertTrue(schema.fromItem(schema.table().getItem(schema.primaryKey(Map.of("teamId", TEAM)))).getAllProjectsMapped());
        verify(projectStore, times(1)).listAllProjects(any(), any());
    }

    @Test(timeout = 20_000L)
    public void projectsAreSearchedAgainIfOneOfThemCouldNotBeLoaded() throws Exception {
        connect("a", TEAM);
        Project a = existing(config("a", slack(TEAM)));
        TableSchema<SlackTeamMapping> schema = schema("teamMappingSchema");
        for (String skippedTeam : new String[]{TEAM, "TOTHER"}) {
            schema.table().putItem(schema.toItem(SlackTeamMapping.builder()
                    .teamId(TEAM).accountId("account").projectId("a").updatedEpochMs(1L).build()));
            ProjectStore.ProjectModel skipped = new ProjectStore.ProjectModel("account", ImmutableSet.of(), "b", "version", 1L,
                    ImmutableSet.of(), "{\"slack\":{\"teamId\":\"" + skippedTeam + "\"}}", 1L, null, null, null);
            doAnswer(invocation -> {
                invocation.<Consumer<Project>>getArgument(0).accept(a);
                invocation.<Consumer<ProjectStore.ProjectModel>>getArgument(1).accept(skipped);
                return null;
            }).when(projectStore).listAllProjects(any(), any());
            Field scanned = SlackStoreImpl.class.getDeclaredField("teamIdsScanned");
            scanned.setAccessible(true);
            ((com.google.common.cache.Cache<?, ?>) scanned.get(store)).invalidateAll();

            assertProjects("a");
            assertEquals(TEAM.equals(skippedTeam) ? null : Boolean.TRUE,
                    schema.fromItem(schema.table().getItem(schema.primaryKey(Map.of("teamId", TEAM)))).getAllProjectsMapped());
        }
    }

    @Test(timeout = 20_000L)
    public void projectsAreNotScannedForEveryUnknownEvent() throws Exception {
        assertProjects();
        assertProjects();
        verify(projectStore, times(1)).listAllProjects(any(), any());
    }

    @Test(timeout = 20_000L)
    public void privateChannelRequiresMembership() throws Exception {
        mockChannels(conversation("CPUB", false), conversation("CMINE", true), conversation("CTHEIRS", true));
        mockUserChannels("CMINE");
        connect("p", TEAM);
        ConfigAdmin connected = config("p", slack(TEAM));
        save(config("p", null), connected);

        assertEquals(ImmutableSet.of("CPUB", "CMINE"), availableChannels());
        assertRejected(connected, linked("CTHEIRS"));
        assertRejected(connected, linked("CUNKNOWN"));
        assertRejected(config("p", null), linked("CTHEIRS"));
        store.validateConfig(Optional.of(connected), linked("CPUB", "CMINE"));

        // Slack is not available
        when(client.usersConversations(anyConfigurator(UsersConversationsRequest.UsersConversationsRequestBuilder.class))).thenThrow(new IOException());
        assertEquals(ImmutableSet.of("CPUB"), availableChannels());
        ApiException ex = assertThrows(ApiException.class, () -> store.validateConfig(Optional.of(connected), linked("CMINE")));
        assertEquals(503, ex.getStatus().getStatusCode());
    }

    @Test(timeout = 20_000L)
    public void linkedPrivateChannelsOfOlderAuthorizationAreKept() throws Exception {
        mockChannels(conversation("CPUB", false), conversation("COLD", true), conversation("CNEW", true));
        mockUserChannels("CNEW");
        connect("p", TEAM);
        updateAuth("p", auth -> auth.toBuilder().authedUserId(null).selectedChannelId(null).build());
        ConfigAdmin connected = linked("COLD");
        existing(connected);

        assertEquals(ImmutableSet.of("CPUB", "COLD"), availableChannels());
        store.validateConfig(Optional.of(connected), linked("COLD"));
        store.validateConfig(Optional.of(connected), linked("COLD", "CPUB"));
        assertRejected(connected, linked("COLD", "CNEW"));

        connect("p", TEAM);
        assertEquals(ImmutableSet.of("CPUB", "COLD", "CNEW"), availableChannels());
        store.validateConfig(Optional.of(connected), linked("COLD", "CNEW"));
    }

    @Test(timeout = 20_000L)
    public void outboundFollowsLinkOfMessageChannel() throws Exception {
        mockPostMessage("100.1");
        IdeaModel idea = idea("post", null).toBuilder().response("response").build();
        CommentStore.CommentModel comment = MockModelUtil.getRandomComment().toBuilder().projectId("p").ideaId("post").build();
        assertTrue(store.cfPostCreatedAsync(project(config("p", slack(TEAM))), idea, user()).get(5, TimeUnit.SECONDS).isPresent());
        clearInvocations(client);

        SlackChannelLink other = link().toBuilder().channelId("COTHER").build();
        SlackChannelLink off = link().toBuilder()
                .syncCommentsToReplies(false).syncStatusUpdates(false).syncResponseUpdates(false).build();
        for (ImmutableList<SlackChannelLink> links : ImmutableList.of(
                // Replaced by another channel
                ImmutableList.of(other),
                // Another channel of the category has sync on
                ImmutableList.of(other, off),
                // Moved to another category
                ImmutableList.of(other, link().toBuilder().categoryId("other").build()))) {
            Project project = project(config("p", slack(TEAM).toBuilder().channelLinks(links).build()));
            assertFalse(store.cfCommentCreatedAsync(project, idea, comment, user()).get().isPresent());
            assertFalse(store.cfCommentUpdatedAsync(project, idea, comment, user()).get().isPresent());
            assertFalse(store.cfPostStatusChangedAsync(project, idea, false).get().isPresent());
            assertFalse(store.cfResponseChangedAsync(project, idea).get().isPresent());
        }
        verifyNoInteractions(client);

        // Another channel of the category has sync off
        Project project = project(config("p", slack(TEAM).toBuilder()
                .channelLinks(ImmutableList.of(off.toBuilder().channelId("COTHER").build(), link())).build()));
        assertEquals(CHANNEL, store.cfCommentCreatedAsync(project, idea, comment, user()).get(5, TimeUnit.SECONDS).get().getChannelId());
        assertEquals(CHANNEL, store.cfResponseChangedAsync(project, idea).get(5, TimeUnit.SECONDS).get().getChannelId());
    }

    @Test(timeout = 20_000L)
    public void updatedCommentIsPostedOnce() throws Exception {
        Project project = project(config("p", slack(TEAM)));
        IdeaModel idea = idea("post", null);
        CommentStore.CommentModel comment = MockModelUtil.getRandomComment().toBuilder().projectId("p").ideaId("post").build();
        mockPostMessage("100.1");
        assertTrue(store.cfPostCreatedAsync(project, idea, user()).get(5, TimeUnit.SECONDS).isPresent());

        mockPostMessage("100.2");
        assertEquals("100.2", store.cfCommentUpdatedAsync(project, idea, comment, user()).get(5, TimeUnit.SECONDS).get().getMessageTs());
        clearInvocations(client);

        ChatUpdateResponse updateResponse = new ChatUpdateResponse();
        updateResponse.setOk(true);
        when(client.chatUpdate(anyConfigurator(ChatUpdateRequest.ChatUpdateRequestBuilder.class))).thenReturn(updateResponse);
        assertEquals("100.2", store.cfCommentUpdatedAsync(project, idea, comment, user()).get(5, TimeUnit.SECONDS).get().getMessageTs());
        verify(client, never()).chatPostMessage(anyConfigurator(ChatPostMessageRequest.ChatPostMessageRequestBuilder.class));
    }

    @Test(timeout = 20_000L)
    public void portalPostIsNotChangedBySlack() throws Exception {
        Project project = project(config("p", slack(TEAM)));
        IdeaModel idea = idea("slack-is-great-abc", null);
        mockPostMessage("100.1");
        assertTrue(store.cfPostCreatedAsync(project, idea, user()).get(5, TimeUnit.SECONDS).isPresent());

        store.slackMessageEdited(project, event("U1", "100.1", null, "*title*\nView in ClearFlask"));
        store.slackMessageDeleted(project, event("U1", "100.1", null, null));
        verify(ideaStore, never()).updateIdea(anyString(), anyString(), any(IdeaUpdateAdmin.class), any());
        verify(ideaStore, never()).deleteIdea(anyString(), anyString(), anyBoolean());
    }

    @Test(timeout = 20_000L)
    public void slackPostFollowsSlackWhileSynced() throws Exception {
        Project project = project(config("p", slack(TEAM)));
        String postId = "slack-" + CHANNEL + "-100-1";
        mockSlackUser();
        store.slackMessageCreated(project, event("U1", "100.1", null, "hello"));
        idea(postId, null);

        // Sync off, link removed, written by our bot, post made private
        SlackMessageEvent edit = event("U1", "100.1", null, "edited");
        SlackMessageEvent delete = event("U1", "100.1", null, null);
        for (Project notSynced : ImmutableList.of(
                project(config("p", slack(TEAM).toBuilder().channelLinks(ImmutableList.of(link().toBuilder().syncSlackToPosts(false).build())).build())),
                project(config("p", slack(TEAM).toBuilder().channelLinks(ImmutableList.of()).build())),
                project(config("p", null)))) {
            store.slackMessageEdited(notSynced, edit);
            store.slackMessageDeleted(notSynced, delete);
        }
        store.slackMessageEdited(project, event(BOT, "100.1", null, "edited"));
        idea(postId, IdeaVisibility.PRIVATE);
        store.slackMessageEdited(project, edit);
        store.slackMessageDeleted(project, delete);
        verify(ideaStore, never()).updateIdea(anyString(), anyString(), any(IdeaUpdateAdmin.class), any());
        verify(ideaStore, never()).deleteIdea(anyString(), anyString(), anyBoolean());

        idea(postId, null);
        store.slackMessageEdited(project, edit);
        verify(ideaStore).updateIdea(eq("p"), eq(postId), any(IdeaUpdateAdmin.class), any());
        store.slackMessageDeleted(project, delete);
        verify(ideaStore).deleteIdea("p", postId, true);
        verify(commentStore).deleteCommentsForIdea("p", postId);

        // Comments of a merged post are part of the parent post
        IdeaModel merged = idea(postId, null).toBuilder().mergedToPostId("parent").build();
        when(ideaStore.getIdea("p", postId)).thenReturn(Optional.of(merged));
        store.slackMessageDeleted(project, delete);
        verify(ideaStore, times(2)).deleteIdea("p", postId, true);
        verify(commentStore, times(1)).deleteCommentsForIdea(anyString(), anyString());
    }

    @Test(timeout = 20_000L)
    public void repliesFollowSlackUnlessPostIsPrivate() throws Exception {
        Project project = project(config("p", slack(TEAM)));
        mockPostMessage("100.1");
        IdeaModel idea = idea("post", null);
        store.cfPostCreatedAsync(project, idea, user()).get(5, TimeUnit.SECONDS);
        mockSlackUser();

        idea("post", IdeaVisibility.PRIVATE);
        store.slackReplyCreated(project, event("U1", "100.2", "100.1", "reply"));
        verify(commentStore, never()).createCommentAndUpvoteIfNotExists(any());

        idea("post", null);
        store.slackReplyCreated(project, event("U1", "100.2", "100.1", "reply"));
        verify(commentStore).createCommentAndUpvoteIfNotExists(any());
        store.slackMessageEdited(project, event("U1", "100.2", "100.1", "edited"));
        verify(commentStore).updateCommentIfNotDeleted(eq("p"), eq("post"), eq("slack-100-2"), any(), any(CommentUpdate.class));
        store.slackMessageDeleted(project, event("U1", "100.2", "100.1", null));
        verify(commentStore).markAsDeletedComment("p", "post", "slack-100-2");

        // Reply mirrored from a portal comment
        mockPostMessage("100.3");
        store.cfCommentCreatedAsync(project, idea, MockModelUtil.getRandomComment().toBuilder()
                .projectId("p").ideaId("post").commentId("comment").build(), user()).get(5, TimeUnit.SECONDS);
        store.slackMessageEdited(project, event("U1", "100.3", "100.1", "edited"));
        store.slackMessageDeleted(project, event("U1", "100.3", "100.1", null));
        verifyNoMoreInteractionsWithComment("comment");
    }

    @Test(timeout = 20_000L)
    public void privatePostIsNotSentToSlack() throws Exception {
        Project project = project(config("p", slack(TEAM)));
        mockPostMessage("100.1");
        IdeaModel visible = idea("post", null);
        store.cfPostCreatedAsync(project, visible, user()).get(5, TimeUnit.SECONDS);
        clearInvocations(client);

        IdeaModel hidden = visible.toBuilder().visibility(IdeaVisibility.PRIVATE).response("response").build();
        CommentStore.CommentModel comment = MockModelUtil.getRandomComment().toBuilder().projectId("p").ideaId("post").build();
        assertFalse(store.cfPostCreatedAsync(project, hidden.toBuilder().ideaId("post2").build(), user()).get().isPresent());
        assertFalse(store.cfCommentCreatedAsync(project, hidden, comment, user()).get().isPresent());
        assertFalse(store.cfCommentUpdatedAsync(project, hidden, comment, user()).get().isPresent());
        assertFalse(store.cfPostStatusChangedAsync(project, hidden, false).get().isPresent());
        assertFalse(store.cfResponseChangedAsync(project, hidden).get().isPresent());
        verifyNoInteractions(client);
    }

    @Test(timeout = 20_000L)
    public void postWithHiddenStatusIsNotSentToSlack() throws Exception {
        Project project = project(config("p", slack(TEAM)));
        when(project.isStatusHidden(CATEGORY, "hidden")).thenReturn(true);
        mockPostMessage("100.1");
        IdeaModel visible = idea("post", null);
        store.cfPostCreatedAsync(project, visible, user()).get(5, TimeUnit.SECONDS);
        clearInvocations(client);

        IdeaModel hidden = visible.toBuilder().statusId("hidden").response("response").build();
        CommentStore.CommentModel comment = MockModelUtil.getRandomComment().toBuilder().projectId("p").ideaId("post").build();
        assertFalse(store.cfPostCreatedAsync(project, hidden.toBuilder().ideaId("post2").build(), user()).get().isPresent());
        assertFalse(store.cfCommentCreatedAsync(project, hidden, comment, user()).get().isPresent());
        assertFalse(store.cfCommentUpdatedAsync(project, hidden, comment, user()).get().isPresent());
        assertFalse(store.cfPostStatusChangedAsync(project, hidden, false).get().isPresent());
        assertFalse(store.cfResponseChangedAsync(project, hidden).get().isPresent());
        verifyNoInteractions(client);

        IdeaModel shown = hidden.toBuilder().statusId("shown").build();
        assertTrue(store.cfResponseChangedAsync(project, shown).get(5, TimeUnit.SECONDS).isPresent());
    }

    private void verifyNoMoreInteractionsWithComment(String commentId) {
        verify(commentStore, never()).updateCommentIfNotDeleted(anyString(), anyString(), eq(commentId), any(), any());
        verify(commentStore, never()).markAsDeletedComment(anyString(), anyString(), eq(commentId));
    }

    private void connect(String projectId, String teamId) throws Exception {
        OAuthV2AccessResponse oauth = new OAuthV2AccessResponse();
        oauth.setOk(true);
        oauth.setAccessToken("xoxb-" + teamId);
        oauth.setBotUserId(BOT);
        OAuthV2AccessResponse.Team team = new OAuthV2AccessResponse.Team();
        team.setId(teamId);
        team.setName("team");
        oauth.setTeam(team);
        OAuthV2AccessResponse.IncomingWebhook webhook = new OAuthV2AccessResponse.IncomingWebhook();
        webhook.setChannelId(CHANNEL);
        webhook.setChannel("#general");
        oauth.setIncomingWebhook(webhook);
        when(client.oauthV2Access(anyConfigurator(com.slack.api.methods.request.oauth.OAuthV2AccessRequest.OAuthV2AccessRequestBuilder.class))).thenReturn(oauth);
        OAuthV2AccessResponse.AuthedUser authedUser = new OAuthV2AccessResponse.AuthedUser();
        authedUser.setId("U1");
        oauth.setAuthedUser(authedUser);
        assertEquals(CHANNEL, store.getWorkspaceInfoForUser("account", projectId, "code").getSelectedChannelId());
    }

    private void ageAuth(String projectId, Duration age) throws Exception {
        updateAuth(projectId, auth -> auth.toBuilder().updatedEpochMs(Instant.now().minus(age).toEpochMilli()).build());
    }

    /** Parsing it again fails if mocking has reloaded the annotations of the class meanwhile. */
    @SuppressWarnings("unchecked")
    private <T> TableSchema<T> schema(String fieldName) throws Exception {
        Field field = SlackStoreImpl.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        return (TableSchema<T>) field.get(store);
    }

    private void updateAuth(String projectId, UnaryOperator<SlackAuth> update) throws Exception {
        TableSchema<SlackAuth> schema = schema("authSchema");
        SlackAuth auth = schema.fromItem(schema.table().getItem(schema.primaryKey(Map.of("projectId", projectId))));
        schema.table().putItem(schema.toItem(update.apply(auth)));
    }

    private void mockChannels(Conversation... conversations) throws Exception {
        ConversationsListResponse channels = new ConversationsListResponse();
        channels.setOk(true);
        channels.setChannels(ImmutableList.copyOf(conversations));
        when(client.conversationsList(anyConfigurator(ConversationsListRequest.ConversationsListRequestBuilder.class))).thenReturn(channels);
        doAnswer(invocation -> {
            RequestConfigurator<ConversationsInfoRequest.ConversationsInfoRequestBuilder> configurator = invocation.getArgument(0);
            String channelId = configurator.configure(ConversationsInfoRequest.builder()).build().getChannel();
            ConversationsInfoResponse info = new ConversationsInfoResponse();
            Optional<Conversation> conversationOpt = Stream.of(conversations).filter(c -> c.getId().equals(channelId)).findAny();
            info.setOk(conversationOpt.isPresent());
            info.setError("channel_not_found");
            info.setChannel(conversationOpt.orElse(null));
            return info;
        }).when(client).conversationsInfo(anyConfigurator(ConversationsInfoRequest.ConversationsInfoRequestBuilder.class));
    }

    private void mockUserChannels(String... channelIds) throws Exception {
        UsersConversationsResponse response = new UsersConversationsResponse();
        response.setOk(true);
        response.setChannels(Stream.of(channelIds).map(channelId -> conversation(channelId, true)).collect(ImmutableList.toImmutableList()));
        when(client.usersConversations(anyConfigurator(UsersConversationsRequest.UsersConversationsRequestBuilder.class))).thenReturn(response);
    }

    private Conversation conversation(String channelId, boolean isPrivate) {
        Conversation conversation = new Conversation();
        conversation.setId(channelId);
        conversation.setPrivate(isPrivate);
        return conversation;
    }

    private ImmutableSet<String> availableChannels() {
        return store.getAvailableChannels("p").stream().map(SlackStore.SlackChannel::getChannelId).collect(ImmutableSet.toImmutableSet());
    }

    private ConfigAdmin linked(String... channelIds) {
        return config("p", slack(TEAM).toBuilder().channelLinks(Stream.of(channelIds)
                .map(channelId -> link().toBuilder().channelId(channelId).build())
                .collect(ImmutableList.toImmutableList())).build());
    }

    private void assertProjects(String... projectIds) {
        assertEquals(ImmutableSet.copyOf(projectIds), store.getAuthorizedProjects(TEAM).stream()
                .map(Project::getProjectId).collect(ImmutableSet.toImmutableSet()));
    }

    private Project existing(ConfigAdmin config) {
        Project project = project(config);
        when(projectStore.getProject(eq(config.getProjectId()), anyBoolean())).thenReturn(Optional.of(project));
        return project;
    }

    /** Same steps as a config save. */
    private void save(ConfigAdmin previous, ConfigAdmin config) {
        if (previous != null) {
            store.validateConfig(Optional.of(previous), config);
        }
        existing(config);
        // Links are the same so that no channel is joined
        store.postConfigSaveActions(Optional.of(previous != null ? previous : config), config);
    }

    private void assertRejected(ConfigAdmin previous, ConfigAdmin config) {
        ApiException ex = assertThrows(ApiException.class, () -> store.validateConfig(Optional.of(previous), config));
        assertEquals(400, ex.getStatus().getStatusCode());
    }

    private ConfigAdmin config(String projectId, Slack slack) {
        return ModelUtil.createEmptyConfig(projectId).getConfig().toBuilder().slack(slack).build();
    }

    private Slack slack(String teamId) {
        return Slack.builder().teamId(teamId).botUserId(BOT).channelLinks(ImmutableList.of(link())).build();
    }

    private SlackChannelLink link() {
        return SlackChannelLink.builder().channelId(CHANNEL).categoryId(CATEGORY)
                .syncSlackToPosts(true).syncRepliesToComments(true).build();
    }

    private Project project(ConfigAdmin config) {
        Project project = mock(Project.class);
        when(project.getProjectId()).thenReturn(config.getProjectId());
        when(project.getAccountId()).thenReturn(accountId);
        when(project.getVersionedConfigAdmin()).thenReturn(new VersionedConfigAdmin(config, "v"));
        when(project.getCategory(anyString())).thenReturn(Optional.empty());
        return project;
    }

    private IdeaModel idea(String ideaId, IdeaVisibility visibility) {
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder()
                .projectId("p").ideaId(ideaId).categoryId(CATEGORY).statusId(null).visibility(visibility).build();
        when(ideaStore.getIdea("p", ideaId)).thenReturn(Optional.of(idea));
        return idea;
    }

    private UserModel user() {
        return MockModelUtil.getRandomUser();
    }

    private void mockSlackUser() {
        UserModel user = user();
        when(userStore.getUser(eq("p"), anyString())).thenReturn(Optional.of(user));
    }

    private void mockPostMessage(String ts) throws Exception {
        ChatPostMessageResponse response = new ChatPostMessageResponse();
        response.setOk(true);
        response.setTs(ts);
        when(client.chatPostMessage(anyConfigurator(ChatPostMessageRequest.ChatPostMessageRequestBuilder.class))).thenReturn(response);
    }

    private SlackMessageEvent event(String userId, String messageTs, String threadTs, String text) {
        return new SlackMessageEvent(TEAM, CHANNEL, userId, messageTs, threadTs, text, "message", null);
    }

    private static <B> RequestConfigurator<B> anyConfigurator(Class<B> builder) {
        return any();
    }
}
