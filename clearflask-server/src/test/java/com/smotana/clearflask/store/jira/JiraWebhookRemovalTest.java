// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.jira;

import com.amazonaws.services.dynamodbv2.document.DynamoDB;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.inject.Inject;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.Jira;
import com.smotana.clearflask.api.model.VersionedConfigAdmin;
import com.smotana.clearflask.store.JiraStore.JiraAuthorization;
import com.smotana.clearflask.store.JiraStore.JiraWebhook;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraApiClient;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraClient;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraForbiddenException;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraRejectedException;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraUnauthorizedException;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraWebhookRegistration;
import com.smotana.clearflask.store.jira.JiraClientProvider.OAuthTokens;
import com.smotana.clearflask.store.jira.JiraClientProvider.RegisterWebhookRequest;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.resource.JiraResource;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class JiraWebhookRemovalTest extends AbstractTest {

    @Inject
    private DynamoDB dynamoDoc;
    @Inject
    private SingleTable singleTable;

    private final JiraStoreImpl store = new JiraStoreImpl();
    private final JiraClientProvider clientProvider = mock(JiraClientProvider.class);
    private final JiraApiClient client = mock(JiraApiClient.class);
    private final ConfigAdmin config = mock(ConfigAdmin.class);
    private final ConfigAdmin configWithoutJira = mock(ConfigAdmin.class);
    private final ProjectStore projects = mock(ProjectStore.class);
    private TableSchema<JiraWebhook> webhookSchema;
    private TableSchema<JiraAuthorization> authorizationSchema;

    @Override
    protected void configure() {
        super.configure();

        install(InMemoryDynamoDbProvider.module());
        install(SingleTableProvider.module());
    }

    @Before
    @Override
    public void setup() throws Exception {
        super.setup();

        JiraStoreImpl.Config storeConfig = mock(JiraStoreImpl.Config.class);
        when(storeConfig.enabled()).thenReturn(true);
        when(storeConfig.authExpiry()).thenReturn(Duration.ofDays(90));
        when(config.getProjectId()).thenReturn("project");
        Jira jiraConfig = mock(Jira.class);
        when(jiraConfig.getCloudId()).thenReturn("cloud");
        when(jiraConfig.getProjectKey()).thenReturn("KEY");
        when(config.getJira()).thenReturn(jiraConfig);
        when(configWithoutJira.getProjectId()).thenReturn("project");
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getProjectId()).thenReturn("project");
        when(project.getAccountId()).thenReturn("account");
        ProjectStore.ProjectModel projectModel = mock(ProjectStore.ProjectModel.class);
        when(projectModel.getAdminsAccountIds()).thenReturn(ImmutableSet.of("teammate"));
        when(project.getModel()).thenReturn(projectModel);
        when(project.isAdmin("account")).thenReturn(true);
        when(project.isAdmin("teammate")).thenReturn(true);
        when(project.getVersionedConfigAdmin()).thenReturn(new VersionedConfigAdmin(config, "0"));
        when(projects.getProject(eq("project"), anyBoolean())).thenReturn(Optional.of(project));
        when(clientProvider.getClient(any(), any())).thenReturn(new JiraClient(client, () -> true));

        webhookSchema = singleTable.parseTableSchema(JiraWebhook.class);
        authorizationSchema = singleTable.parseTableSchema(JiraAuthorization.class);
        Application.Config appConfig = mock(Application.Config.class);
        when(appConfig.domain()).thenReturn("example.com");
        JiraResource.Config resourceConfig = mock(JiraResource.Config.class);
        when(resourceConfig.webhookSecret()).thenReturn("secret");
        inject("config", storeConfig);
        inject("configApp", appConfig);
        inject("configJiraResource", resourceConfig);
        inject("jiraClientProvider", clientProvider);
        inject("projectStore", projects);
        inject("dynamoDoc", dynamoDoc);
        inject("jiraWebhookSchema", webhookSchema);
        inject("jiraAuthorizationSchema", authorizationSchema);
        inject("executor", MoreExecutors.newDirectExecutorService());

        webhookSchema.table().putItem(webhookSchema.toItem(new JiraWebhook("project", "cloud", "123", "KEY", true, null, null, expiry(Duration.ofDays(29)))));
        authorize("account", "refresh", 3600);
    }

    @Test(timeout = 30_000L)
    public void disconnectingRemovesWebhook() throws Exception {
        store.setupConfigJiraIntegration("account", Optional.of(config), configWithoutJira);
        assertWebhookRemoved();
    }

    @Test(timeout = 30_000L)
    public void failedRemovalIsRetriedOnNextEvent() throws Exception {
        // Access token expired while the authorization is still stored, without a refresh token
        authorize("account", null, 3600);
        doThrow(new IOException("expected")).when(client).deleteWebhook(any());
        store.setupConfigJiraIntegration("account", Optional.of(config), configWithoutJira);
        verify(clientProvider, never()).refreshAccessToken(any());
        JiraWebhook kept = getWebhook().get();
        assertEquals("123", kept.getWebhookId());
        assertNotNull(kept.getTtlInEpochSec());

        reset(client);
        store.removeIntegrationWebhook("project", "cloud", null);
        assertWebhookRemoved();
    }

    @Test(timeout = 30_000L)
    public void failedRemovalIsRetriedAfterProjectIsDeleted() throws Exception {
        putWebhook(true, "teammate");
        authorize("teammate", null, 3600);
        when(projects.getProject("project", false)).thenReturn(Optional.empty());
        store.removeIntegrationWebhook("project", "cloud", null);
        assertWebhookRemoved();
    }

    @Test(timeout = 30_000L)
    public void failedRemovalIsRetriedWhenConnectingAgain() throws Exception {
        authorize("account", null, 3600);
        doThrow(new IOException("expected")).doNothing().when(client).deleteWebhook(any());
        when(client.registerWebhook(any())).thenReturn(registration("456"));
        store.setupConfigJiraIntegration("account", Optional.of(config), configWithoutJira);
        store.setupConfigJiraIntegration("account", Optional.of(configWithoutJira), config);

        verify(client, times(2)).deleteWebhook("123");
        JiraWebhook webhook = getWebhook().get();
        assertEquals(new JiraWebhook("project", "cloud", "456", "KEY", true, "account", null, webhook.getExpiryEpochSec()), webhook);
        assertTrue(webhook.getExpiryEpochSec() > expiry(Duration.ofDays(29)));
    }

    @Test(timeout = 30_000L)
    public void rejectedAccessTokenIsRefreshedOnce() throws Exception {
        doThrow(new IOException("expected")).doNothing().when(client).deleteWebhook(any());
        when(clientProvider.refreshAccessToken("refresh")).thenReturn(OAuthTokens.builder()
                .accessToken("fresh").refreshToken("refresh").expiresIn(3600).build());
        store.setupConfigJiraIntegration("account", Optional.of(config), configWithoutJira);
        verify(clientProvider).getClient("cloud", "fresh");
        verify(client, times(2)).deleteWebhook("123");
        assertTrue(getWebhook().isEmpty());
    }

    @Test(timeout = 30_000L)
    public void webhookOfTeammateIsRemovedOnDisconnectAndProjectDeletion() throws Exception {
        authorizationSchema.table().deleteItem(authorizationSchema.primaryKey(Map.of("accountId", "account", "cloudId", "cloud")));
        authorize("teammate", null, 3600);
        store.setupConfigJiraIntegration("teammate", Optional.of(config), configWithoutJira);
        assertWebhookRemoved();

        clearInvocations(client);
        putWebhook(true, null);
        store.removeIntegrationConfig("project");
        assertWebhookRemoved();
    }

    @Test(timeout = 30_000L)
    public void legacyWebhookWithoutAuthorizationDoesNotBlockSaving() throws Exception {
        authorizationSchema.table().deleteItem(authorizationSchema.primaryKey(Map.of("accountId", "account", "cloudId", "cloud")));
        putWebhook(null, null);
        store.setupConfigJiraIntegration("account", Optional.of(config), config);
        store.setupConfigJiraIntegration("account", Optional.of(config), config);
        verifyNoInteractions(client);
        assertTrue(getWebhook().isPresent());
    }

    @Test(timeout = 30_000L)
    public void legacyWebhookIsReplaced() throws Exception {
        putWebhook(null, null);
        when(client.registerWebhook(any())).thenReturn(registration("456"));
        store.setupConfigJiraIntegration("account", Optional.of(config), config);
        verify(client).deleteWebhook("123");
        assertEquals("456", getWebhook().get().getWebhookId());
        assertEquals(true, getWebhook().get().getHasToken());
    }

    @Test(timeout = 30_000L)
    public void expiredTokenIsRefreshedForRemoval() throws Exception {
        authorize("account", "refresh", -1);
        when(clientProvider.refreshAccessToken("refresh")).thenReturn(OAuthTokens.builder()
                .accessToken("fresh").refreshToken("refresh").expiresIn(3600).build());
        store.removeIntegrationConfig("project");
        verify(clientProvider).getClient("cloud", "fresh");
        assertWebhookRemoved();
    }

    @Test(timeout = 30_000L)
    public void unchangedConfigKeepsWebhook() throws Exception {
        store.setupConfigJiraIntegration("account", Optional.of(config), config);
        verifyNoInteractions(client);
    }

    @Test(timeout = 30_000L)
    public void failedRegistrationIsReported() throws Exception {
        webhookSchema.table().deleteItem(webhookSchema.primaryKey(Map.of("projectId", "project", "cloudId", "cloud")));
        when(client.registerWebhook(any())).thenThrow(new IOException("expected"));
        assertThrows(ApiException.class, () -> store.setupConfigJiraIntegration("account", Optional.of(configWithoutJira), config));
        // Unrelated change
        store.setupConfigJiraIntegration("account", Optional.of(config), config);
        assertTrue(getWebhook().isEmpty());

        reset(client);
        when(client.registerWebhook(any())).thenReturn(registration("456"));
        store.setupConfigJiraIntegration("account", Optional.of(config), config);
        assertEquals("456", getWebhook().get().getWebhookId());
        ArgumentCaptor<RegisterWebhookRequest> request = ArgumentCaptor.forClass(RegisterWebhookRequest.class);
        verify(client).registerWebhook(request.capture());
        assertEquals(ImmutableList.of("project = \"KEY\""), request.getValue().getFilters());
    }

    @Test(timeout = 30_000L)
    public void webhookIsRenewedBeforeItExpires() throws Exception {
        ProjectStore.Project project = projects.getProject("project", false).get();
        when(projects.listProjects(any(), anyInt(), anyBoolean())).thenReturn(
                new ProjectStore.ListResponse(ImmutableList.of(project), Optional.empty()));
        store.renewWebhooks();
        verifyNoInteractions(client);

        putWebhook(true, "account", expiry(Duration.ofDays(10)));
        store.renewWebhooks();
        verify(client).refreshWebhook("123");
        assertTrue(getWebhook().get().getExpiryEpochSec() > expiry(Duration.ofDays(29)));
        verify(client, never()).registerWebhook(any());

        // Dropped by Jira or not known when it will be
        when(client.registerWebhook(any())).thenReturn(registration("456"));
        for (Long expiry : new Long[]{expiry(Duration.ofDays(-1)), null}) {
            putWebhook(true, "account", expiry);
            store.renewWebhooks();
            assertEquals("456", getWebhook().get().getWebhookId());
        }
        verify(client, times(1)).refreshWebhook(any());
    }

    @Test(timeout = 30_000L)
    public void refreshedTokensAreStoredForAllSites() throws Exception {
        authorize("account", "refresh", 60);
        authorizationSchema.table().putItem(authorizationSchema.toItem(new JiraAuthorization("account", "cloud2", "access", "refresh", expiry(Duration.ofDays(1)), 1L)));
        authorizationSchema.table().putItem(authorizationSchema.toItem(new JiraAuthorization("account", "cloud3", "access3", "refresh3", expiry(Duration.ofDays(1)), 1L)));
        when(clientProvider.refreshAccessToken("refresh")).thenReturn(OAuthTokens.builder()
                .accessToken("fresh").refreshToken("refresh2").expiresIn(3600).build());
        store.removeIntegrationWebhook("project", "cloud", null);

        assertEquals("refresh2", getAuthorization("cloud").getRefreshToken());
        assertEquals("refresh2", getAuthorization("cloud2").getRefreshToken());
        assertEquals("fresh", getAuthorization("cloud2").getAccessToken());
        assertTrue(getAuthorization("cloud").getTtlInEpochSec() > expiry(Duration.ofDays(89)));
        assertEquals("refresh3", getAuthorization("cloud3").getRefreshToken());
    }

    @Test(timeout = 30_000L)
    public void rejectedRefreshKeepsTokensOfAnotherServer() throws Exception {
        for (boolean isStoredLate : new boolean[]{false, true}) {
            authorize("account", "refresh", 60);
            putWebhook(true, "account");
            doAnswer(invocation -> {
                Runnable store = () -> authorizationSchema.table().putItem(authorizationSchema.toItem(
                        new JiraAuthorization("account", "cloud", "fresh", "refresh2", expiry(Duration.ofDays(1)), expiry(Duration.ofHours(1)))));
                if (isStoredLate) {
                    CompletableFuture.delayedExecutor(700, TimeUnit.MILLISECONDS).execute(store);
                } else {
                    store.run();
                }
                throw new JiraUnauthorizedException("used");
            }).when(clientProvider).refreshAccessToken("refresh");
            store.removeIntegrationWebhook("project", "cloud", null);
            assertEquals("fresh", getAuthorization("cloud").getAccessToken());
            assertEquals("refresh2", getAuthorization("cloud").getRefreshToken());
            assertTrue(getWebhook().isEmpty());
        }
    }

    @Test(timeout = 30_000L)
    public void refreshedTokensAreStoredAfterAnotherServerWasRejected() throws Exception {
        authorize("account", "refresh", 60);
        authorizationSchema.table().putItem(authorizationSchema.toItem(new JiraAuthorization("account", "cloud2", "access", "refresh", expiry(Duration.ofDays(1)), 1L)));
        authorizationSchema.table().putItem(authorizationSchema.toItem(new JiraAuthorization("account", "cloud3", "access", "refresh", expiry(Duration.ofDays(1)), 1L)));
        when(clientProvider.refreshAccessToken("refresh")).thenAnswer(invocation -> {
            for (String cloudId : new String[]{"cloud", "cloud2"}) {
                authorizationSchema.table().putItem(authorizationSchema.toItem(getAuthorization(cloudId).toBuilder().refreshToken(null).build()));
            }
            // Authorized again
            authorizationSchema.table().putItem(authorizationSchema.toItem(getAuthorization("cloud3").toBuilder().accessToken("new").refreshToken("new").build()));
            return OAuthTokens.builder().accessToken("fresh").refreshToken("refresh2").expiresIn(3600).build();
        });
        store.removeIntegrationWebhook("project", "cloud", null);
        assertEquals("refresh2", getAuthorization("cloud").getRefreshToken());
        assertEquals("refresh2", getAuthorization("cloud2").getRefreshToken());
        assertEquals("new", getAuthorization("cloud3").getRefreshToken());
    }

    @Test(timeout = 30_000L)
    public void unverifiedLinkDoesNotUseOtherMembers() throws Exception {
        authorizationSchema.table().deleteItem(authorizationSchema.primaryKey(Map.of("accountId", "account", "cloudId", "cloud")));
        webhookSchema.table().deleteItem(webhookSchema.primaryKey(Map.of("projectId", "project", "cloudId", "cloud")));
        authorize("teammate", "refresh", 3600);
        store.setupConfigJiraIntegration("account", Optional.of(config), config);
        store.setupConfigJiraIntegration("teammate", Optional.of(config), config);
        store.renewWebhooksAsync("teammate", ImmutableSet.of("project"), Optional.empty());
        store.renewWebhooksAsync("teammate", ImmutableSet.of("project"), Optional.of("project"));
        // Known to be linked by someone, but not agreed to by the teammate
        putWebhook(true, "account", expiry(Duration.ofDays(-1)));
        store.renewWebhooksAsync("teammate", ImmutableSet.of("project"), Optional.empty());
        verifyNoInteractions(client);
    }

    @Test(timeout = 30_000L)
    public void authorizingAgainTakesOverLink() throws Exception {
        authorize("teammate", "refresh", 3600);
        when(client.registerWebhook(any())).thenReturn(registration("456"));
        for (String accountIdPrevious : new String[]{null, "account"}) {
            putWebhook(true, accountIdPrevious);
            store.renewWebhooksAsync("teammate", ImmutableSet.of("project"), Optional.of("project"));
            assertEquals("456", getWebhook().get().getWebhookId());
            assertEquals("teammate", getWebhook().get().getAccountId());
        }
        verify(client, times(2)).registerWebhook(any());

        // Not a member
        authorize("other", "refresh", 3600);
        store.renewWebhooksAsync("other", ImmutableSet.of(), Optional.of("project"));
        assertEquals("teammate", getWebhook().get().getAccountId());
    }

    @Test(timeout = 30_000L)
    public void webhookOfAnotherJiraProjectIsReplaced() throws Exception {
        webhookSchema.table().putItem(webhookSchema.toItem(new JiraWebhook("project", "cloud", "123", "OTHER", true, "teammate", null, expiry(Duration.ofDays(29)))));
        when(client.registerWebhook(any())).thenReturn(registration("456"));
        store.setupConfigJiraIntegration("account", Optional.of(config), config);
        verify(client).deleteWebhook("123");
        assertEquals("456", getWebhook().get().getWebhookId());
        assertEquals("KEY", getWebhook().get().getJiraProjectKey());
        assertEquals("account", getWebhook().get().getAccountId());
    }

    @Test(timeout = 30_000L)
    public void webhookIsRenewedByOwnerIfTeammateLostAccess() throws Exception {
        authorize("teammate", null, 3600);
        putWebhook(true, "teammate", expiry(Duration.ofDays(10)));
        doThrow(new JiraForbiddenException("expected")).when(client).refreshWebhook("123");
        when(client.registerWebhook(any())).thenThrow(new JiraForbiddenException("expected")).thenReturn(registration("456"));
        store.setupConfigJiraIntegration("account", Optional.of(config), config);
        assertEquals("456", getWebhook().get().getWebhookId());
        assertEquals("account", getWebhook().get().getAccountId());
    }

    @Test(timeout = 30_000L)
    public void replacedWebhookMakesRoom() throws Exception {
        for (String accountIdPrevious : new String[]{null, "account"}) {
            putWebhook(true, accountIdPrevious, null);
            reset(client);
            when(client.registerWebhook(any())).thenThrow(new JiraRejectedException("limit")).thenReturn(registration("456"));
            store.setupConfigJiraIntegration("account", Optional.of(config), config);
            verify(client, times(1)).deleteWebhook("123");
            assertEquals("456", getWebhook().get().getWebhookId());
        }

        // Would not help
        for (IOException ex : List.of(new IOException("timeout"), new JiraForbiddenException("forbidden"))) {
            putWebhook(true, "account");
            reset(client);
            when(client.registerWebhook(any())).thenThrow(ex);
            assertThrows(ApiException.class, () -> store.setupConfigJiraIntegration("account", Optional.of(configWithoutJira), config));
            verify(client, never()).deleteWebhook(any());
        }
        putWebhook(true, "teammate");
        reset(client);
        when(client.registerWebhook(any())).thenThrow(new JiraRejectedException("limit"));
        assertThrows(ApiException.class, () -> store.setupConfigJiraIntegration("account", Optional.of(configWithoutJira), config));
        verify(client, never()).deleteWebhook(any());
    }

    @Test(timeout = 30_000L)
    public void refusedLinkKeepsPreviousOne() throws Exception {
        JiraWebhook previous = new JiraWebhook("project", "cloud", "123", "OTHER", true, "account", null, expiry(Duration.ofDays(29)));
        webhookSchema.table().putItem(webhookSchema.toItem(previous));
        when(client.registerWebhook(any())).thenAnswer(invocation -> {
            if (invocation.<RegisterWebhookRequest>getArgument(0).getFilters().contains("project = \"KEY\"")) {
                throw new JiraRejectedException("expected");
            }
            return registration("456");
        });
        assertThrows(ApiException.class, () -> store.setupConfigJiraIntegration("account", Optional.of(configWithoutJira), config));
        assertEquals("OTHER", getWebhook().get().getJiraProjectKey());
        assertEquals("456", getWebhook().get().getWebhookId());

        // Registered again later
        webhookSchema.table().putItem(webhookSchema.toItem(previous));
        reset(client);
        when(client.registerWebhook(any())).thenThrow(new JiraRejectedException("expected"));
        assertThrows(ApiException.class, () -> store.setupConfigJiraIntegration("account", Optional.of(configWithoutJira), config));
        assertEquals("OTHER", getWebhook().get().getJiraProjectKey());
        assertEquals("account", getWebhook().get().getAccountId());
        assertEquals(Long.valueOf(0L), getWebhook().get().getExpiryEpochSec());
    }

    private JiraAuthorization getAuthorization(String cloudId) {
        return authorizationSchema.fromItem(authorizationSchema.table().getItem(
                authorizationSchema.primaryKey(Map.of("accountId", "account", "cloudId", cloudId))));
    }

    private long expiry(Duration fromNow) {
        return Instant.now().plus(fromNow).getEpochSecond();
    }

    private void assertWebhookRemoved() throws Exception {
        verify(client).deleteWebhook("123");
        assertTrue(getWebhook().isEmpty());
    }

    private Optional<JiraWebhook> getWebhook() {
        return Optional.ofNullable(webhookSchema.fromItem(webhookSchema.table().getItem(
                webhookSchema.primaryKey(Map.of("projectId", "project", "cloudId", "cloud")))));
    }

    private void putWebhook(Boolean hasToken, String accountId) {
        putWebhook(hasToken, accountId, expiry(Duration.ofDays(29)));
    }

    private void putWebhook(Boolean hasToken, String accountId, Long expiry) {
        webhookSchema.table().putItem(webhookSchema.toItem(new JiraWebhook("project", "cloud", "123", "KEY", hasToken, accountId, null, expiry)));
    }

    private JiraWebhookRegistration registration(String id) {
        return JiraWebhookRegistration.builder().id(id).url("url").events(ImmutableList.of()).name("name").enabled(true).build();
    }

    private void authorize(String accountId, String refreshToken, long expiresInSec) {
        authorizationSchema.table().putItem(authorizationSchema.toItem(new JiraAuthorization(
                accountId, "cloud", "access", refreshToken, Instant.now().getEpochSecond() + expiresInSec, Instant.now().getEpochSecond() + expiresInSec)));
    }

    private void inject(String name, Object value) throws Exception {
        Field field = JiraStoreImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(store, value);
    }
}
