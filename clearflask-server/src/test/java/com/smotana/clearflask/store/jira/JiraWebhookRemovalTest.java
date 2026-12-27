// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.jira;

import com.amazonaws.services.dynamodbv2.document.DynamoDB;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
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
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraWebhookRegistration;
import com.smotana.clearflask.store.jira.JiraClientProvider.OAuthTokens;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.resource.JiraResource;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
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
        when(config.getProjectId()).thenReturn("project");
        Jira jiraConfig = mock(Jira.class);
        when(jiraConfig.getCloudId()).thenReturn("cloud");
        when(jiraConfig.getProjectKey()).thenReturn("KEY");
        when(config.getJira()).thenReturn(jiraConfig);
        when(configWithoutJira.getProjectId()).thenReturn("project");
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getAccountId()).thenReturn("account");
        ProjectStore.ProjectModel projectModel = mock(ProjectStore.ProjectModel.class);
        when(projectModel.getAdminsAccountIds()).thenReturn(ImmutableSet.of("teammate"));
        when(project.getModel()).thenReturn(projectModel);
        when(project.getVersionedConfigAdmin()).thenReturn(new VersionedConfigAdmin(config, "0"));
        when(projects.getProject("project", false)).thenReturn(Optional.of(project));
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

        webhookSchema.table().putItem(webhookSchema.toItem(new JiraWebhook("project", "cloud", "123", "KEY", true, null, null)));
        authorize("account", "refresh", 3600);
    }

    @Test(timeout = 30_000L)
    public void disconnectingRemovesWebhook() throws Exception {
        store.setupConfigJiraIntegration("account", Optional.of(config), configWithoutJira);
        assertWebhookRemoved();
    }

    @Test(timeout = 30_000L)
    public void failedRemovalIsRetriedOnNextEvent() throws Exception {
        // Access token expired while the authorization is still stored, without a refresh token as we do not ask for one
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
        assertEquals(new JiraWebhook("project", "cloud", "456", "KEY", true, "account", null), getWebhook().get());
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

    private void assertWebhookRemoved() throws Exception {
        verify(client).deleteWebhook("123");
        assertTrue(getWebhook().isEmpty());
    }

    private Optional<JiraWebhook> getWebhook() {
        return Optional.ofNullable(webhookSchema.fromItem(webhookSchema.table().getItem(
                webhookSchema.primaryKey(Map.of("projectId", "project", "cloudId", "cloud")))));
    }

    private void putWebhook(Boolean hasToken, String accountId) {
        webhookSchema.table().putItem(webhookSchema.toItem(new JiraWebhook("project", "cloud", "123", "KEY", hasToken, accountId, null)));
    }

    private JiraWebhookRegistration registration(String id) {
        return JiraWebhookRegistration.builder().id(id).url("url").events(ImmutableList.of()).name("name").enabled(true).build();
    }

    private void authorize(String accountId, String refreshToken, long expiresInSec) {
        authorizationSchema.table().putItem(authorizationSchema.toItem(new JiraAuthorization(
                accountId, "cloud", "access", refreshToken, Instant.now().getEpochSecond() + expiresInSec)));
    }

    private void inject(String name, Object value) throws Exception {
        Field field = JiraStoreImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(store, value);
    }
}
