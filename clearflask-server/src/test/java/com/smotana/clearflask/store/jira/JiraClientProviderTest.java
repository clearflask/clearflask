// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.jira;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.common.collect.ImmutableList;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.inject.Inject;
import com.smotana.clearflask.store.jira.JiraClientProvider.CreateIssueRequest;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraApiClient;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraForbiddenException;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraItemInfo;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraRejectedException;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraUnauthorizedException;
import com.smotana.clearflask.store.jira.JiraClientProvider.RegisterWebhookRequest;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.security.limiter.rate.RateLimiter;
import org.apache.http.HttpEntityEnclosingRequest;
import org.apache.http.HttpVersion;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.message.BasicStatusLine;
import org.apache.http.util.EntityUtils;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Field;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class JiraClientProviderTest extends AbstractTest {

    @Inject
    private JiraClientProvider provider;
    @Inject
    private Gson gson;

    private final CloseableHttpClient httpClient = mock(CloseableHttpClient.class);
    private JiraApiClient client;

    @Override
    protected void configure() {
        super.configure();
        bindMock(RateLimiter.class);
        install(JiraClientProviderImpl.module());
    }

    @Before
    public void setupClient() throws Exception {
        Field field = JiraClientProviderImpl.class.getDeclaredField("sharedHttpClient");
        field.setAccessible(true);
        field.set(provider, httpClient);
        client = provider.getClient("cloud", "access").getApiClient();
    }

    @Test(timeout = 20_000L)
    public void webhookTokenIsNotLogged() throws Exception {
        respond("{\"webhookRegistrationResult\":[{\"createdWebhookId\":1}]}");
        Logger logger = (Logger) LoggerFactory.getLogger(JiraClientProviderImpl.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        Level levelPrevious = logger.getLevel();
        logger.setLevel(Level.TRACE);
        logger.addAppender(appender);
        try {
            client.registerWebhook(RegisterWebhookRequest.builder()
                    .url("https://example.com/hook?token=abc")
                    .events(ImmutableList.of("comment_created"))
                    .filters(ImmutableList.of("project = CF"))
                    .build());
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(levelPrevious);
        }
        assertEquals("https://example.com/hook?token=abc", sentBody(1).get("url").getAsString());
        assertFalse(appender.list.isEmpty());
        appender.list.forEach(event -> assertFalse(event.getFormattedMessage().contains("abc")));
    }

    @Test(timeout = 20_000L)
    public void originIsStoredAndRead() throws Exception {
        String origin = "{\"key\":\"clearflask-origin\",\"value\":{\"projectId\":\"p\"}}";

        respond("{\"id\":\"1\",\"self\":\"self\"}");
        client.addComment("CF-1", "{}", "p");
        assertEquals("[" + origin + "]", gson.toJson(sentBody(1).get("properties")));

        respond("{\"id\":\"1\",\"key\":\"CF-1\",\"self\":\"self\",\"fields\":{}}");
        client.createIssue(CreateIssueRequest.builder().projectKey("CF").issueTypeId("1").summary("s").originProjectId("p").build());
        assertEquals("[" + origin + "]", gson.toJson(sentBody(2).get("properties")));

        respond("{\"id\":\"1\",\"jsdPublic\":true,\"properties\":[" + origin + "]}");
        assertEquals(new JiraItemInfo(false, "p"), client.getCommentInfo("CF-1", "1"));
        respond("{\"id\":\"1\",\"jsdPublic\":false}");
        assertEquals(new JiraItemInfo(true, null), client.getCommentInfo("CF-1", "1"));

        respond("{\"key\":\"CF-1\",\"fields\":{\"security\":null},\"properties\":{\"clearflask-origin\":{\"projectId\":\"p\"}}}");
        assertEquals(new JiraItemInfo(false, "p"), client.getIssueInfo("CF-1"));
        respond("{\"key\":\"CF-1\",\"fields\":{\"security\":{\"id\":\"1\"}},\"properties\":{}}");
        assertEquals(new JiraItemInfo(true, null), client.getIssueInfo("CF-1"));
    }

    @Test(timeout = 20_000L)
    public void unusableAuthorizationIsRecognized() throws Exception {
        for (int status : new int[]{401, 403}) {
            respond(status, "{}");
            assertEquals(status == 403, assertThrows(JiraUnauthorizedException.class, () -> client.getIssueInfo("CF-1")) instanceof JiraForbiddenException);
        }
        for (int status : new int[]{400, 404, 429, 500}) {
            respond(status, "{}");
            IOException ex = assertThrows(IOException.class, () -> client.getIssueInfo("CF-1"));
            assertFalse(ex instanceof JiraUnauthorizedException);
            assertEquals(status < 429, ex instanceof JiraRejectedException);
        }
        respond("{\"webhookRegistrationResult\":[{\"errors\":[\"limit\"]}]}");
        assertThrows(JiraRejectedException.class, () -> client.registerWebhook(RegisterWebhookRequest.builder()
                .url("url").events(ImmutableList.of()).build()));
    }

    @Test(timeout = 20_000L)
    public void deletesWebhookByIdInBody() throws Exception {
        respond(202, "{}");
        client.deleteWebhook("123");

        ArgumentCaptor<HttpUriRequest> request = ArgumentCaptor.forClass(HttpUriRequest.class);
        verify(httpClient).execute(request.capture());
        assertEquals("DELETE", request.getValue().getMethod());
        assertTrue(request.getValue().getURI().getPath().endsWith("/cloud/rest/api/3/webhook"));
        assertEquals("{\"webhookIds\":[123]}", EntityUtils.toString(((HttpEntityEnclosingRequest) request.getValue()).getEntity()));
    }

    @Test(timeout = 20_000L)
    public void createdIssueIsReturnedIfItCannotBeRead() throws Exception {
        respond("{\"id\":\"1\",\"key\":\"CF-1\",\"self\":\"self\"}");
        CloseableHttpResponse unavailable = mock(CloseableHttpResponse.class);
        when(unavailable.getStatusLine()).thenReturn(new BasicStatusLine(HttpVersion.HTTP_1_1, 401, "status"));
        when(unavailable.getEntity()).thenReturn(new StringEntity("{}"));
        doReturn(unavailable).when(httpClient).execute(any(HttpGet.class));
        assertEquals("CF-1", client.createIssue(CreateIssueRequest.builder().projectKey("CF").issueTypeId("1").summary("s").originProjectId("p").build()).getKey());
    }

    @Test(timeout = 20_000L)
    public void contentIsReadAsDocument() throws Exception {
        respond("{\"id\":\"1\",\"body\":{\"type\":\"doc\"}}");
        assertEquals("{\"type\":\"doc\"}", client.getCommentInfo("CF-1", "1").getContent());
        respond("{\"key\":\"CF-1\",\"fields\":{\"description\":{\"type\":\"doc\"}}}");
        assertEquals("{\"type\":\"doc\"}", client.getIssueInfo("CF-1").getContent());
    }

    @Test(timeout = 20_000L)
    public void rejectedRefreshTokenIsRecognized() throws Exception {
        respond(403, "{\"error\":\"invalid_grant\"}");
        assertThrows(JiraUnauthorizedException.class, () -> provider.refreshAccessToken("refresh"));
        respond(500, "{}");
        assertFalse(assertThrows(IOException.class, () -> provider.refreshAccessToken("refresh")) instanceof JiraUnauthorizedException);
    }

    private void respond(String body) throws Exception {
        respond(200, body);
    }

    private void respond(int status, String body) throws Exception {
        when(httpClient.execute(any(HttpUriRequest.class))).thenAnswer(invocation -> {
            CloseableHttpResponse response = mock(CloseableHttpResponse.class);
            when(response.getStatusLine()).thenReturn(new BasicStatusLine(HttpVersion.HTTP_1_1, status, "status"));
            when(response.getEntity()).thenReturn(new StringEntity(body));
            return response;
        });
    }

    private JsonObject sentBody(int postNumber) throws Exception {
        ArgumentCaptor<HttpUriRequest> requests = ArgumentCaptor.forClass(HttpUriRequest.class);
        verify(httpClient, atLeastOnce()).execute(requests.capture());
        HttpPost post = requests.getAllValues().stream()
                .filter(HttpPost.class::isInstance).map(HttpPost.class::cast)
                .skip(postNumber - 1).findFirst().get();
        return gson.fromJson(EntityUtils.toString(post.getEntity()), JsonObject.class);
    }
}
