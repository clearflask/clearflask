// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.gitlab;

import com.google.common.base.Charsets;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import com.smotana.clearflask.store.GitLabStore.GitLabAuthorization;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.sun.net.httpserver.HttpServer;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class GitLabWebhookRemovalTest extends AbstractTest {

    @Inject
    private SingleTable singleTable;

    private final GitLabStoreImpl store = new GitLabStoreImpl();
    private final List<String> deletedPaths = new CopyOnWriteArrayList<>();
    private TableSchema<GitLabAuthorization> authorizationSchema;
    private HttpServer gitLab;
    private String gitLabUrl;
    private volatile int failWithStatus;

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

        Application.Config appConfig = mock(Application.Config.class);
        when(appConfig.domain()).thenReturn("example.com");
        ProjectStore.ProjectModel projectModel = mock(ProjectStore.ProjectModel.class);
        when(projectModel.getAdminsAccountIds()).thenReturn(ImmutableSet.of("teammate"));
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getAccountId()).thenReturn("owner");
        when(project.getModel()).thenReturn(projectModel);
        ProjectStore projects = mock(ProjectStore.class);
        when(projects.getProject("project", false)).thenReturn(Optional.of(project));

        authorizationSchema = singleTable.parseTableSchema(GitLabAuthorization.class);
        inject("configApp", appConfig);
        setConfiguredInstance("https://gitlab.com");
        inject("projectStore", projects);
        inject("gitLabAuthorizationSchema", authorizationSchema);

        byte[] hooks = ("[{\"id\":7,\"url\":\"" + webhookUrl() + "\"}]").getBytes(Charsets.UTF_8);
        gitLab = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        gitLab.createContext("/", exchange -> {
            if (failWithStatus != 0) {
                exchange.sendResponseHeaders(failWithStatus, -1);
            } else if ("DELETE".equals(exchange.getRequestMethod())) {
                deletedPaths.add(exchange.getRequestURI().getPath());
                exchange.sendResponseHeaders(204, -1);
            } else {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, hooks.length);
                exchange.getResponseBody().write(hooks);
            }
            exchange.close();
        });
        gitLab.start();
        gitLabUrl = "http://" + gitLab.getAddress().getAddress().getHostAddress() + ":" + gitLab.getAddress().getPort();
    }

    @After
    public void stopGitLab() {
        gitLab.stop(0);
    }

    @Test(timeout = 30_000L)
    public void webhookOfOwnerIsRemoved() {
        authorize("owner");
        store.removeIntegrationWebhook("project", gitLabUrl, 3L);
        assertEquals(List.of("/api/v4/projects/3/hooks/7"), deletedPaths);
    }

    @Test(timeout = 30_000L)
    public void webhookOfTeammateIsRemoved() {
        authorize("teammate");
        store.removeIntegrationWebhook("project", gitLabUrl, 3L);
        assertEquals(List.of("/api/v4/projects/3/hooks/7"), deletedPaths);
    }

    @Test(timeout = 30_000L)
    public void missingInstanceIsTheConfiguredOne() throws Exception {
        setConfiguredInstance(gitLabUrl + "/");
        authorize("owner");
        store.removeIntegrationWebhook("project", null, 3L);
        assertEquals(List.of("/api/v4/projects/3/hooks/7"), deletedPaths);
    }

    @Test(timeout = 30_000L)
    public void authorizationIsFoundForAnotherSpellingOfInstance() throws Exception {
        gitLabUrl = "http://localhost:" + gitLab.getAddress().getPort();
        authorize("owner");
        store.removeIntegrationWebhook("project", gitLabUrl.replace("localhost", "LocalHost"), 3L);
        assertEquals(List.of(), deletedPaths);

        setConfiguredInstance(gitLabUrl);
        store.removeIntegrationWebhook("project", gitLabUrl + "/other", 3L);
        assertEquals(List.of(), deletedPaths);
        store.removeIntegrationWebhook("project", gitLabUrl.replace("localhost", "LocalHost"), 3L);
        assertEquals(List.of("/api/v4/projects/3/hooks/7"), deletedPaths);
    }

    @Test(timeout = 30_000L)
    public void unrelatedAuthorizationIsNotUsed() {
        authorize("stranger");
        store.removeIntegrationWebhook("project", gitLabUrl, 3L);
        assertEquals(List.of(), deletedPaths);
    }

    private void setConfiguredInstance(String instanceUrl) throws Exception {
        GitLabStoreImpl.Config config = mock(GitLabStoreImpl.Config.class);
        when(config.oauthInstanceUrl()).thenReturn(instanceUrl);
        inject("config", config);
    }

    @Test(timeout = 30_000L)
    public void revokedOrMissingAccessDoesNotFail() {
        authorize("owner");
        for (int status : new int[]{401, 403, 404}) {
            failWithStatus = status;
            store.removeIntegrationWebhook("project", gitLabUrl, 3L);
        }
        failWithStatus = 500;
        assertThrows(ApiException.class, () -> store.removeIntegrationWebhook("project", gitLabUrl, 3L));
    }

    private Object webhookUrl() throws Exception {
        Method method = GitLabStoreImpl.class.getDeclaredMethod("getWebhookUrl", String.class, long.class);
        method.setAccessible(true);
        return method.invoke(store, "project", 3L);
    }

    private void authorize(String accountId) {
        long expiry = Instant.now().getEpochSecond() + 3600;
        authorizationSchema.table().putItem(authorizationSchema.toItem(new GitLabAuthorization(
                accountId, gitLabUrl, 3L, "access", "refresh", expiry, expiry)));
    }

    private void inject(String name, Object value) throws Exception {
        Field field = GitLabStoreImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(store, value);
    }
}
