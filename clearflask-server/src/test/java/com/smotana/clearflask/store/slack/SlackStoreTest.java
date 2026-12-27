// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.slack;

import com.google.common.collect.ImmutableList;
import com.google.inject.Inject;
import com.slack.api.RequestConfigurator;
import com.slack.api.methods.MethodsClient;
import com.slack.api.methods.request.auth.AuthTestRequest;
import com.slack.api.methods.request.chat.ChatPostMessageRequest;
import com.slack.api.methods.response.auth.AuthTestResponse;
import com.slack.api.methods.response.chat.ChatPostMessageResponse;
import com.slack.api.methods.response.conversations.ConversationsListResponse;
import com.slack.api.methods.response.oauth.OAuthV2AccessResponse;
import com.smotana.clearflask.api.model.CommentUpdate;
import com.smotana.clearflask.api.model.ConfigAdmin;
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
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.MarkdownAndQuillUtil;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import org.junit.Before;
import org.junit.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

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
    @Inject
    private SingleTable singleTable;

    private final MethodsClient client = mock(MethodsClient.class);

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
    public void setupMocks() {
        when(contentStore.getScheme()).thenReturn("https");
        when(ideaStore.createIdeaAndUpvote(any())).thenReturn(mock(IdeaStore.IdeaAndIndexingFuture.class));
        when(commentStore.createCommentAndUpvote(any())).thenReturn(mock(CommentStore.CommentAndIndexingFuture.class));
        when(ideaStore.isSyncedOutward(any())).thenCallRealMethod();
        when(ideaStore.isContentSyncedOutward(any(), any())).thenCallRealMethod();
        when(slackClientProvider.getOAuthClient()).thenReturn(client);
        when(slackClientProvider.getClientWithToken(anyString())).thenReturn(client);
        when(slackClientProvider.getClient(anyString())).thenReturn(Optional.of(
                new SlackClientProvider.SlackClientWithRateLimiter(client, () -> true, TEAM, BOT)));
        when(projectStore.getProject(anyString(), anyBoolean())).thenReturn(Optional.empty());
    }

    @Test(timeout = 20_000L)
    public void workspaceRequiresAuthorization() throws Exception {
        connect("victim", TEAM);
        ConfigAdmin victimConfig = config("victim", slack(TEAM));
        save(null, victimConfig);
        assertEquals(Optional.of("victim"), store.getProjectIdByTeamId(TEAM));

        // Not authorized at all, authorized for another workspace, and on project creation
        ConfigAdmin attackerConfig = config("attacker", slack(TEAM));
        assertRejected(config("attacker", null), attackerConfig);
        connect("attacker", "T2");
        assertRejected(config("attacker", slack("T2")), attackerConfig);
        assertThrows(ApiException.class, () -> store.validateConfig(Optional.empty(), attackerConfig));

        // Already saved before validation existed: saving still works, but gets no events
        save(attackerConfig, attackerConfig);
        assertEquals(Optional.of("victim"), store.getProjectIdByTeamId(TEAM));
        assertFalse(store.isAuthorizedForTeam(project(attackerConfig), TEAM));
        assertTrue(store.isAuthorizedForTeam(project(victimConfig), TEAM));

        // Neither removing nor changing it affects the other project
        save(attackerConfig, config("attacker", slack("T2")));
        save(attackerConfig, config("attacker", null));
        store.removeIntegration("attacker");
        assertEquals(Optional.of("victim"), store.getProjectIdByTeamId(TEAM));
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
        assertEquals(Optional.empty(), store.getProjectIdByTeamId(TEAM));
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
        assertEquals(Optional.of("p"), store.getProjectIdByTeamId(TEAM));
        assertEquals(Optional.of("xoxb-" + TEAM), store.getAccessTokenForProject(project(connected)));
    }

    @Test(timeout = 20_000L)
    public void projectDeletionForgetsAuthorization() throws Exception {
        connect("p", TEAM);
        ConfigAdmin connected = config("p", slack(TEAM));
        save(null, connected);
        store.removeIntegration("p");
        assertEquals(Optional.empty(), store.getProjectIdByTeamId(TEAM));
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
        assertEquals(Optional.empty(), store.getProjectIdByTeamId(TEAM));
        assertEquals(Optional.of("xoxb-legacy"), store.getAccessTokenForProject(project(legacy)));

        // Remembered for a while, so use a different token
        authTest.setTeamId(TEAM);
        legacy = config("legacy", slack(TEAM).toBuilder().accessToken("xoxb-legacy2").build());
        save(legacy, legacy);
        assertEquals(Optional.of("legacy"), store.getProjectIdByTeamId(TEAM));
        assertTrue(store.isAuthorizedForTeam(project(legacy), TEAM));
        verify(client, times(2)).authTest(anyConfigurator(AuthTestRequest.AuthTestRequestBuilder.class));

        // Cannot displace an authorized project
        ConfigAdmin other = config("other", slack(TEAM).toBuilder().accessToken("xoxb-other").build());
        save(other, other);
        assertEquals(Optional.of("legacy"), store.getProjectIdByTeamId(TEAM));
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
        verify(commentStore, never()).createCommentAndUpvote(any());

        idea("post", null);
        store.slackReplyCreated(project, event("U1", "100.2", "100.1", "reply"));
        verify(commentStore).createCommentAndUpvote(any());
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
        assertFalse(store.cfPostStatusChangedAsync(project, hidden).get().isPresent());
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
        assertFalse(store.cfPostStatusChangedAsync(project, hidden).get().isPresent());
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
        ConversationsListResponse channels = new ConversationsListResponse();
        channels.setOk(true);
        channels.setChannels(ImmutableList.of());
        when(client.conversationsList(anyConfigurator(com.slack.api.methods.request.conversations.ConversationsListRequest.ConversationsListRequestBuilder.class))).thenReturn(channels);
        assertEquals(CHANNEL, store.getWorkspaceInfoForUser("account", projectId, "code").getSelectedChannelId());
    }

    private void ageAuth(String projectId, Duration age) {
        TableSchema<SlackAuth> schema = singleTable.parseTableSchema(SlackAuth.class);
        SlackAuth auth = schema.fromItem(schema.table().getItem(schema.primaryKey(Map.of("projectId", projectId))));
        schema.table().putItem(schema.toItem(auth.toBuilder()
                .updatedEpochMs(Instant.now().minus(age).toEpochMilli()).build()));
    }

    /** Same steps as a config save. */
    private void save(ConfigAdmin previous, ConfigAdmin config) {
        if (previous != null) {
            store.validateConfig(Optional.of(previous), config);
        }
        Project project = project(config);
        when(projectStore.getProject(eq(config.getProjectId()), anyBoolean())).thenReturn(Optional.of(project));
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
        when(project.getAccountId()).thenReturn("account");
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
