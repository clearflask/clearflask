// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.jira;

import com.google.common.collect.ImmutableList;
import com.google.gson.Gson;
import com.google.inject.Inject;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.api.model.CommentUpdate;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.IdeaStatus;
import com.smotana.clearflask.api.model.IdeaUpdate;
import com.smotana.clearflask.api.model.IdeaUpdateAdmin;
import com.smotana.clearflask.api.model.IdeaVisibility;
import com.smotana.clearflask.api.model.Jira;
import com.smotana.clearflask.api.model.JiraStatusSync;
import com.smotana.clearflask.api.model.VersionedConfigAdmin;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.push.LinkedToolNotifier;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.JiraStore;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.jira.JiraClientProvider.CreateIssueRequest;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraApiClient;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraClient;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraCloudInstance;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraIssue;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraItemInfo;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraUnauthorizedException;
import com.smotana.clearflask.store.jira.JiraClientProvider.OAuthTokens;
import com.smotana.clearflask.store.mysql.DefaultMysqlProvider;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.resource.JiraResource;
import com.smotana.clearflask.web.security.Sanitizer;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import javax.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Feeds webhook payloads through the resource into the store. */
public class JiraStoreTest extends AbstractTest {

    private static final String PROJECT_ID = "p";
    private static final String CLOUD_ID = "cloud";
    private static final String IDEA_ID = "jira-CF-1-cloud";
    private static final String COMMENT_ID = "jira-10-cloud";
    private static final String BODY = "{\"type\":\"doc\",\"version\":1,\"content\":[]}";
    private static final String SOFTWARE = "\"fields\":{\"project\":{\"projectTypeKey\":\"software\"}}";
    private static final String SERVICE_DESK = "\"fields\":{\"project\":{\"projectTypeKey\":\"service_desk\"}}";
    private static final JiraItemInfo VISIBLE = new JiraItemInfo(false, null);
    private static final JiraItemInfo RESTRICTED = new JiraItemInfo(true, null);
    private static final JiraItemInfo OURS = new JiraItemInfo(false, PROJECT_ID);

    @Inject
    private JiraStore store;
    @Inject
    private JiraClientProvider jiraClientProvider;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private IdeaStore ideaStore;
    @Inject
    private CommentStore commentStore;
    @Inject
    private UserStore userStore;
    @Inject
    private Gson gson;

    private final JiraApiClient client = mock(JiraApiClient.class);
    private final Project project = mock(Project.class);
    private final JiraResource resource = new JiraResource();

    @Override
    protected void configure() {
        super.configure();
        bindMock(JiraClientProvider.class);
        bindMock(ProjectStore.class);
        bindMock(IdeaStore.class);
        bindMock(CommentStore.class);
        bindMock(UserStore.class);
        bindMock(ContentStore.class);
        bindMock(Billing.class);
        bindMock(NotificationService.class);
        install(ConfigSystem.configModule(JiraClientProviderImpl.Config.class));
        install(ConfigSystem.configModule(JiraResource.Config.class));
        install(InMemoryDynamoDbProvider.module());
        install(SingleTableProvider.module());
        install(Sanitizer.module());
        install(AdfQuillConverter.module());
        install(JiraStoreImpl.module());
    }

    @Before
    public void setupMocks() throws Exception {
        ConfigAdmin config = ModelUtil.createEmptyConfig(PROJECT_ID).getConfig().toBuilder()
                .jira(Jira.builder().cloudId(CLOUD_ID).cloudName("site").projectKey("CF").createWithCategoryId("category")
                        .issueTypeId("1").autoCreateIssue(true).commentSync(true).build())
                .build();
        when(project.getProjectId()).thenReturn(PROJECT_ID);
        when(project.getAccountId()).thenReturn("account");
        when(project.getVersionedConfigAdmin()).thenReturn(new VersionedConfigAdmin(config, "v"));
        when(project.getCategory(anyString())).thenReturn(Optional.empty());
        when(projectStore.getProject(eq(PROJECT_ID), anyBoolean())).thenReturn(Optional.of(project));
        UserModel user = MockModelUtil.getRandomUser();
        when(userStore.getUser(anyString(), anyString())).thenReturn(Optional.of(user));
        when(ideaStore.createIdeaAndUpvote(any())).thenReturn(mock(IdeaStore.IdeaAndIndexingFuture.class));
        when(ideaStore.updateIdea(anyString(), anyString(), any(IdeaUpdateAdmin.class), any())).thenReturn(mock(IdeaStore.IdeaAndIndexingFuture.class));
        when(commentStore.createCommentAndUpvoteIfNotExists(any())).thenReturn(Optional.of(mock(CommentStore.CommentAndIndexingFuture.class)));
        when(ideaStore.isSyncedOutward(any())).thenCallRealMethod();
        when(ideaStore.isContentSyncedOutward(any(), any())).thenCallRealMethod();
        when(commentStore.updateCommentIfNotDeleted(anyString(), anyString(), anyString(), any(), any())).thenReturn(Optional.of(mock(CommentStore.CommentAndIndexingFuture.class)));
        when(commentStore.getComment(anyString(), anyString(), anyString())).thenReturn(Optional.empty());

        JiraResource.Config resourceConfig = mock(JiraResource.Config.class);
        when(resourceConfig.enabled()).thenReturn(true);
        when(resourceConfig.webhookSecret()).thenReturn("secret");
        set("config", resourceConfig);
        set("request", mock(HttpServletRequest.class));
        set("jiraStore", store);
        set("projectStore", projectStore);
        set("ideaStore", ideaStore);
        set("linkedToolNotifier", mock(LinkedToolNotifier.class));
        set("gson", gson);
    }

    @Test(timeout = 20_000L)
    public void restrictedIssueIsNotPublished() throws Exception {
        authorize();
        when(client.getIssueInfo("CF-1")).thenReturn(VISIBLE);

        issueEvent("jira:issue_created", "{\"id\":\"3\"}");
        issueEvent("jira:issue_updated", "{\"id\":\"3\"}");
        verify(ideaStore, never()).createIdeaAndUpvote(any());

        issueEvent("jira:issue_created", "null");
        verify(ideaStore).createIdeaAndUpvote(any());
        issueEvent("jira:issue_created", null);
        verify(ideaStore, times(2)).createIdeaAndUpvote(any());

        // Payload without the level
        when(client.getIssueInfo("CF-1")).thenReturn(RESTRICTED);
        issueEvent("jira:issue_created", null);
        verify(ideaStore, times(2)).createIdeaAndUpvote(any());
    }

    @Test(timeout = 20_000L)
    public void postDeletedOnPortalIsNotImportedAgain() throws Exception {
        authorize();
        when(client.getIssueInfo("CF-1")).thenReturn(VISIBLE);
        when(ideaStore.isImportedIdeaDeleted(PROJECT_ID, IDEA_ID)).thenReturn(true);
        issueEvent("jira:issue_created", null);
        issueEvent("jira:issue_updated", null);
        verify(ideaStore, never()).createIdeaAndUpvote(any());

        when(ideaStore.isImportedIdeaDeleted(PROJECT_ID, IDEA_ID)).thenReturn(false);
        issueEvent("jira:issue_updated", null);
        verify(ideaStore).createIdeaAndUpvote(any());
    }

    @Test(timeout = 20_000L)
    public void longIssueKeysFitInSearchIndex() {
        String cloudId = "11223344-a1b2-c3d4-e5f6-a1b2c3d4e5f6";
        assertEquals("jira-MARKETING-10-" + cloudId, store.genDeterministicIdeaIdForJiraIssue("MARKETING-10", cloudId));
        String ideaId = store.genDeterministicIdeaIdForJiraIssue("MARKETING-100", cloudId);
        assertTrue(ideaId, ideaId.length() <= DefaultMysqlProvider.ID_MAX_LENGTH);
        assertEquals("MARKETING-100", ((JiraStoreImpl) store).extractJiraIssueFromIdeaId(ideaId).get().getIssueKey());
        assertNotEquals(ideaId, store.genDeterministicIdeaIdForJiraIssue("MARKETING-100", "99223344-a1b2-c3d4-e5f6-a1b2c3d4e5f6"));
    }

    @Test(timeout = 20_000L)
    public void longIssueKeysImportedEarlierKeepTheirPost() {
        String issueKey = "A".repeat(50) + "-1";
        JiraStore.JiraIssueEvent deleted = JiraStore.JiraIssueEvent.builder()
                .webhookEvent("jira:issue_deleted").issueKey(issueKey).issueId("1").build();
        IdeaModel idea = MockModelUtil.getRandomIdea();
        String ideaIdEarlier = "jira-" + issueKey + "-" + CLOUD_ID;
        String ideaId = store.genDeterministicIdeaIdForJiraIssue(issueKey, CLOUD_ID);
        assertNotEquals(ideaIdEarlier, ideaId);
        when(ideaStore.getIdea(PROJECT_ID, ideaId)).thenReturn(Optional.of(idea));
        store.jiraIssueEvent(project, deleted);
        verify(ideaStore).deleteIdea(PROJECT_ID, ideaId, false);
        when(ideaStore.getIdea(PROJECT_ID, ideaIdEarlier)).thenReturn(Optional.of(idea));
        store.jiraIssueEvent(project, deleted);
        verify(ideaStore).deleteIdea(PROJECT_ID, ideaIdEarlier, false);
    }

    @Test(timeout = 20_000L)
    public void deletedIssueTakesCommentsAlong() {
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(PROJECT_ID).ideaId(IDEA_ID).build();
        when(ideaStore.getIdea(PROJECT_ID, IDEA_ID)).thenReturn(Optional.of(idea.toBuilder().mergedToPostId("parent").build()));
        issueEvent("jira:issue_deleted", null);
        verify(ideaStore, never()).deleteIdea(anyString(), anyString(), anyBoolean());
        verify(commentStore, never()).deleteCommentsForIdea(anyString(), anyString());

        when(ideaStore.getIdea(PROJECT_ID, IDEA_ID)).thenReturn(Optional.of(idea));
        issueEvent("jira:issue_deleted", null);
        verify(ideaStore).deleteIdea(PROJECT_ID, IDEA_ID, false);
        verify(commentStore).deleteCommentsForIdea(PROJECT_ID, IDEA_ID);
    }

    @Test(timeout = 20_000L)
    public void mirroredPostIsHiddenOnceIssueIsRestricted() {
        post(null);
        issueEvent("jira:issue_updated", "{\"id\":\"3\"}");
        ArgumentCaptor<IdeaUpdateAdmin> update = ArgumentCaptor.forClass(IdeaUpdateAdmin.class);
        verify(ideaStore).updateIdea(eq(PROJECT_ID), eq(IDEA_ID), update.capture(), any());
        assertEquals(IdeaUpdateAdmin.builder().visibility(IdeaVisibility.PRIVATE).build(), update.getValue());

        post(IdeaVisibility.PRIVATE);
        issueEvent("jira:issue_updated", "{\"id\":\"3\"}");
        verify(ideaStore, times(1)).updateIdea(anyString(), anyString(), any(IdeaUpdateAdmin.class), any());
        verify(ideaStore, never()).updateIdea(anyString(), anyString(), any(IdeaUpdate.class));
    }

    @Test(timeout = 20_000L)
    public void issueCreatedFromPostIsNotImportedBack() throws Exception {
        authorize();
        when(client.createIssue(any())).thenReturn(JiraIssue.builder().id("1").key("CF-1").self("self").build());
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(PROJECT_ID).ideaId("post").categoryId("category").build();
        assertTrue(store.cfPostCreatedAsync(project, idea, MockModelUtil.getRandomUser()).get(5, TimeUnit.SECONDS).isPresent());
        ArgumentCaptor<CreateIssueRequest> request = ArgumentCaptor.forClass(CreateIssueRequest.class);
        verify(client).createIssue(request.capture());
        assertEquals(PROJECT_ID, request.getValue().getOriginProjectId());

        when(client.getIssueInfo("CF-1")).thenReturn(OURS);
        issueEvent("jira:issue_created", null);
        issueEvent("jira:issue_updated", null);
        verify(ideaStore, never()).createIdeaAndUpvote(any());

        // Another ClearFlask project linked to the same Jira project does import it
        when(client.getIssueInfo("CF-1")).thenReturn(new JiraItemInfo(false, "other"));
        issueEvent("jira:issue_created", null);
        verify(ideaStore).createIdeaAndUpvote(any());
    }

    @Test(timeout = 20_000L)
    public void onlyNewIssueIsImportedWithoutAuthorization() throws Exception {
        issueEvent("jira:issue_updated", null);
        authorize();
        when(client.getIssueInfo("CF-1")).thenThrow(new JiraUnauthorizedException("revoked"));
        issueEvent("jira:issue_updated", null);
        verify(ideaStore, never()).createIdeaAndUpvote(any());

        issueEvent("jira:issue_created", null);
        verify(ideaStore).createIdeaAndUpvote(any());
        verify(client, times(2)).getIssueInfo("CF-1");
    }

    @Test(timeout = 20_000L)
    public void issueIsNotImportedIfLookupFails() throws Exception {
        authorize();
        when(client.getIssueInfo("CF-1")).thenThrow(new IOException("unavailable"));
        issueEvent("jira:issue_updated", null);
        issueEvent("jira:issue_created", null);
        verify(ideaStore, never()).createIdeaAndUpvote(any());

        // Recovers in time
        doThrow(new IOException("unavailable")).doReturn(VISIBLE).when(client).getIssueInfo("CF-1");
        issueEvent("jira:issue_created", null);
        verify(ideaStore).createIdeaAndUpvote(any());
    }

    @Test(timeout = 20_000L)
    public void commentOnRestrictedIssueHidesPost() throws Exception {
        authorize();
        post(null);
        mirroredComment();
        when(client.getCommentInfo("CF-1", "10")).thenReturn(VISIBLE);
        when(client.getIssueInfo("CF-1")).thenReturn(RESTRICTED);
        IdeaUpdateAdmin hide = IdeaUpdateAdmin.builder().visibility(IdeaVisibility.PRIVATE).build();

        // Payload without the level
        commentEvent("comment_created", "", SOFTWARE);
        verify(ideaStore).updateIdea(eq(PROJECT_ID), eq(IDEA_ID), eq(hide), any());
        verify(commentStore).deleteComment(PROJECT_ID, IDEA_ID, COMMENT_ID);
        // Payload with the level
        commentEvent("comment_updated", "", "\"fields\":{\"security\":{\"id\":\"3\"}}");
        verify(ideaStore, times(2)).updateIdea(eq(PROJECT_ID), eq(IDEA_ID), eq(hide), any());
        verify(commentStore, never()).createCommentAndUpvoteIfNotExists(any());
        verify(commentStore, never()).updateCommentIfNotDeleted(anyString(), anyString(), anyString(), any(), any());

        // Payload telling there is none needs no lookup
        when(commentStore.getComment(PROJECT_ID, IDEA_ID, COMMENT_ID)).thenReturn(Optional.empty());
        clearInvocations(client);
        commentEvent("comment_created", "", "\"fields\":{\"security\":null}");
        verify(commentStore).createCommentAndUpvoteIfNotExists(any());
        verify(client, never()).getIssueInfo(anyString());
    }

    @Test(timeout = 20_000L)
    public void commentIsNotPublishedIfIssueLookupFails() throws Exception {
        authorize();
        post(null);
        when(client.getCommentInfo("CF-1", "10")).thenReturn(VISIBLE);
        when(client.getIssueInfo("CF-1")).thenThrow(new IOException("unavailable"));
        commentEvent("comment_created", "", SOFTWARE);
        verify(commentStore, never()).createCommentAndUpvoteIfNotExists(any());
        verify(client, times(3)).getIssueInfo("CF-1");
    }

    @Test(timeout = 20_000L)
    public void commentSyncWithoutAuthorization() {
        post(null);
        commentEvent("comment_created", "", SERVICE_DESK);
        // May have been mirrored from the portal
        commentEvent("comment_updated", "", SOFTWARE);
        post(IdeaVisibility.PRIVATE);
        commentEvent("comment_created", "", SOFTWARE);
        verify(commentStore, never()).createCommentAndUpvoteIfNotExists(any());

        post(null);
        commentEvent("comment_created", "", SOFTWARE);
        verify(commentStore).createCommentAndUpvoteIfNotExists(any());
        mirroredComment();
        commentEvent("comment_updated", "", SOFTWARE);
        verify(commentStore).updateCommentIfNotDeleted(eq(PROJECT_ID), eq(IDEA_ID), eq(COMMENT_ID), any(), any(CommentUpdate.class));
    }

    @Test(timeout = 20_000L)
    public void restrictedCommentIsNotPublished() throws Exception {
        authorize();
        when(client.getIssueInfo("CF-1")).thenReturn(VISIBLE);
        post(null);
        when(client.getCommentInfo("CF-1", "10")).thenReturn(VISIBLE);
        commentEvent("comment_created", ",\"visibility\":{\"type\":\"role\",\"value\":\"Administrators\"}", SOFTWARE);
        commentEvent("comment_created", ",\"jsdPublic\":false", SERVICE_DESK);
        commentEvent("comment_updated", ",\"jsdPublic\":false", SERVICE_DESK);
        commentEvent("comment_created", "", "\"fields\":{\"security\":{\"id\":\"3\"}}");
        // The webhook claims it is public
        when(client.getCommentInfo("CF-1", "10")).thenReturn(RESTRICTED);
        commentEvent("comment_created", ",\"jsdPublic\":true", SERVICE_DESK);
        // Unknown
        when(client.getCommentInfo("CF-1", "10")).thenThrow(new IOException());
        commentEvent("comment_created", ",\"jsdPublic\":true", SOFTWARE);
        doThrow(new JiraUnauthorizedException("revoked")).when(client).getCommentInfo("CF-1", "10");
        commentEvent("comment_created", ",\"jsdPublic\":true", SERVICE_DESK);
        commentEvent("comment_created", "", "\"fields\":{}");
        verify(commentStore, never()).createCommentAndUpvoteIfNotExists(any());

        // These have no internal comments
        commentEvent("comment_created", ",\"jsdPublic\":true", SOFTWARE);
        verify(commentStore).createCommentAndUpvoteIfNotExists(any());
    }

    @Test(timeout = 20_000L)
    public void visibleCommentIsPublished() throws Exception {
        authorize();
        when(client.getIssueInfo("CF-1")).thenReturn(VISIBLE);
        post(null);
        when(client.getCommentInfo("CF-1", "10")).thenReturn(VISIBLE);
        commentEvent("comment_created", ",\"jsdPublic\":true,\"visibility\":null", SERVICE_DESK);
        verify(commentStore).createCommentAndUpvoteIfNotExists(any());
        mirroredComment();
        commentEvent("comment_updated", "", SERVICE_DESK);
        verify(commentStore).updateCommentIfNotDeleted(eq(PROJECT_ID), eq(IDEA_ID), eq(COMMENT_ID), any(), any(CommentUpdate.class));
        verify(commentStore, never()).deleteComment(anyString(), anyString(), anyString());
    }

    @Test(timeout = 20_000L)
    public void mirroredCommentIsRemovedOnceRestricted() {
        post(null);
        mirroredComment();
        commentEvent("comment_updated", ",\"jsdPublic\":false", SERVICE_DESK);
        verify(commentStore).deleteComment(PROJECT_ID, IDEA_ID, COMMENT_ID);
        verify(commentStore, never()).updateCommentIfNotDeleted(anyString(), anyString(), anyString(), any(), any());
    }

    @Test(timeout = 20_000L)
    public void commentMirroredFromPortalIsNotImportedBack() throws Exception {
        authorize();
        when(client.getIssueInfo("CF-1")).thenReturn(VISIBLE);
        post(null);
        when(client.getCommentInfo("CF-1", "10")).thenReturn(OURS);
        commentEvent("comment_created", "", SOFTWARE);
        commentEvent("comment_updated", "", SOFTWARE);
        verify(commentStore, never()).createCommentAndUpvoteIfNotExists(any());
    }

    @Test(timeout = 20_000L)
    public void commentOnHiddenPostDependsOnIssue() throws Exception {
        authorize();
        post(IdeaVisibility.PRIVATE);
        when(client.getCommentInfo("CF-1", "10")).thenReturn(VISIBLE);
        when(client.getIssueInfo("CF-1")).thenReturn(RESTRICTED);
        commentEvent("comment_created", "", SOFTWARE);
        verify(commentStore, never()).createCommentAndUpvoteIfNotExists(any());

        // Hidden by a moderator only
        when(client.getIssueInfo("CF-1")).thenReturn(VISIBLE);
        commentEvent("comment_created", "", SOFTWARE);
        verify(commentStore).createCommentAndUpvoteIfNotExists(any());
    }

    private void authorize() throws Exception {
        when(jiraClientProvider.exchangeAuthorizationCode(anyString(), anyString())).thenReturn(OAuthTokens.builder()
                .accessToken("access").refreshToken("refresh").expiresIn(3600).build());
        when(jiraClientProvider.getAccessibleResources("access")).thenReturn(ImmutableList.of(
                JiraCloudInstance.builder().id(CLOUD_ID).url("url").name("site").build()));
        when(client.getProjects()).thenReturn(ImmutableList.of());
        when(jiraClientProvider.getClient(CLOUD_ID, "access")).thenReturn(new JiraClient(client, () -> true));
        store.getProjectsForUser("account", "code");
    }

    @Test(timeout = 20_000L)
    public void statusOfAnotherCategoryIsIgnored() throws Exception {
        authorize();
        when(client.getIssueInfo("CF-1")).thenReturn(VISIBLE);
        ConfigAdmin config = project.getVersionedConfigAdmin().getConfig();
        config = config.toBuilder().jira(config.getJira().toBuilder().statusSync(JiraStatusSync.builder()
                .statusMap(Map.of("mapped", "Done")).defaultCfStatusId("default").build()).build()).build();
        when(project.getVersionedConfigAdmin()).thenReturn(new VersionedConfigAdmin(config, "v"));
        when(ideaStore.getIdea(PROJECT_ID, IDEA_ID)).thenReturn(Optional.of(MockModelUtil.getRandomIdea().toBuilder()
                .projectId(PROJECT_ID).ideaId(IDEA_ID).visibility(null).categoryId("previous").title("title").build()));
        String event = "{\"webhookEvent\":\"jira:issue_updated\",\"issue\":{\"id\":\"1\",\"key\":\"CF-1\",\"fields\":{\"summary\":\"title\""
                + ",\"reporter\":{\"accountId\":\"a\",\"displayName\":\"name\"},\"status\":{\"name\":\"Done\"}}}}";

        send(event);
        verify(ideaStore, never()).updateIdea(anyString(), anyString(), any(IdeaUpdate.class));

        when(project.getStatus("previous", "mapped")).thenReturn(Optional.of(mock(IdeaStatus.class)));
        send(event);
        verify(ideaStore).updateIdea(anyString(), anyString(), any(IdeaUpdate.class));
    }

    private void post(IdeaVisibility visibility) {
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder()
                .projectId(PROJECT_ID).ideaId(IDEA_ID).visibility(visibility).build();
        when(ideaStore.getIdea(PROJECT_ID, IDEA_ID)).thenReturn(Optional.of(idea));
    }

    private void mirroredComment() {
        CommentModel comment = MockModelUtil.getRandomComment();
        when(commentStore.getComment(PROJECT_ID, IDEA_ID, COMMENT_ID)).thenReturn(Optional.of(comment));
    }

    private void issueEvent(String type, String security) {
        send("{\"webhookEvent\":\"" + type + "\",\"issue\":{\"id\":\"1\",\"key\":\"CF-1\",\"fields\":{\"summary\":\"title\""
                + ",\"reporter\":{\"accountId\":\"a\",\"displayName\":\"name\"}"
                + (security == null ? "" : ",\"security\":" + security) + "}}}");
    }

    private void commentEvent(String type, String commentFields, String issueFields) {
        send("{\"webhookEvent\":\"" + type + "\",\"issue\":{\"id\":\"1\",\"key\":\"CF-1\"," + issueFields + "}"
                + ",\"comment\":{\"id\":\"10\",\"body\":" + BODY
                + ",\"author\":{\"accountId\":\"a\",\"displayName\":\"name\"}" + commentFields + "}}");
    }

    private void send(String payload) {
        resource.webhookProject(PROJECT_ID, CLOUD_ID, JiraResource.webhookToken("secret", PROJECT_ID, CLOUD_ID), payload);
    }

    private void set(String fieldName, Object value) throws Exception {
        Field field = JiraResource.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
