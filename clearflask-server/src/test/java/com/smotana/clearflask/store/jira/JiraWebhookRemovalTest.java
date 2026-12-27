// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.jira;

import com.amazonaws.services.dynamodbv2.document.DynamoDB;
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
import com.smotana.clearflask.store.jira.JiraClientProvider.OAuthTokens;
import com.smotana.clearflask.testutil.AbstractTest;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.assertNull;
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
        ProjectStore projects = mock(ProjectStore.class);
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getAccountId()).thenReturn("account");
        when(project.getVersionedConfigAdmin()).thenReturn(new VersionedConfigAdmin(config, "0"));
        when(projects.getProject("project", false)).thenReturn(Optional.of(project));
        when(clientProvider.getClient(any(), any())).thenReturn(new JiraClient(client, () -> true));

        webhookSchema = singleTable.parseTableSchema(JiraWebhook.class);
        authorizationSchema = singleTable.parseTableSchema(JiraAuthorization.class);
        inject("config", storeConfig);
        inject("jiraClientProvider", clientProvider);
        inject("projectStore", projects);
        inject("dynamoDoc", dynamoDoc);
        inject("jiraWebhookSchema", webhookSchema);
        inject("jiraAuthorizationSchema", authorizationSchema);

        webhookSchema.table().putItem(webhookSchema.toItem(new JiraWebhook("project", "cloud", "123", "KEY", true)));
        authorize(3600);
    }

    @Test(timeout = 30_000L)
    public void disconnectingRemovesWebhook() throws Exception {
        store.setupConfigJiraIntegration("account", Optional.of(config), configWithoutJira);
        assertWebhookRemoved();
    }

    @Test(timeout = 30_000L)
    public void disconnectingSucceedsWhenJiraFails() throws Exception {
        doThrow(new IOException("expected")).when(client).deleteWebhook(any());
        store.setupConfigJiraIntegration("account", Optional.of(config), configWithoutJira);
        assertWebhookRemoved();
    }

    @Test(timeout = 30_000L)
    public void expiredTokenIsRefreshedForRemoval() throws Exception {
        authorize(-1);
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
        assertNull(webhookSchema.table().getItem(webhookSchema.primaryKey(Map.of("projectId", "project", "cloudId", "cloud"))));
    }

    private void authorize(long expiresInSec) {
        authorizationSchema.table().putItem(authorizationSchema.toItem(new JiraAuthorization(
                "account", "cloud", "access", "refresh", Instant.now().getEpochSecond() + expiresInSec)));
    }

    private void inject(String name, Object value) throws Exception {
        Field field = JiraStoreImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(store, value);
    }
}
