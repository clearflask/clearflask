// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.util;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.gson.Gson;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.WebhookListener;
import com.smotana.clearflask.store.ProjectStore.WebhookListener.ResourceType;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Sanitizer;
import org.apache.http.HttpVersion;
import org.apache.http.client.ClientProtocolException;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.message.BasicStatusLine;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.net.URI;
import java.util.Arrays;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class WebhookServiceImplTest {

    private static final String URL = "https://hooks.example/secret-path?token=secret-query";

    @Test
    public void testListenerUrlIsNotLogged() throws Exception {
        OutboundUrlGuard guard = mock(OutboundUrlGuard.class);
        when(guard.validate(anyString(), anyString())).thenReturn(URI.create(URL));
        CloseableHttpClient client = mock(CloseableHttpClient.class);
        WebhookServiceImpl service = service(guard, client, URL);
        Logger logger = (Logger) LoggerFactory.getLogger(WebhookServiceImpl.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (int status : new int[]{200, 410, 500}) {
                CloseableHttpResponse response = mock(CloseableHttpResponse.class);
                when(response.getStatusLine()).thenReturn(new BasicStatusLine(HttpVersion.HTTP_1_1, status, ""));
                when(client.execute(any(HttpPost.class))).thenReturn(response);
                service.eventPostNew(idea(), mock(UserModel.class)).get();
            }
            when(client.execute(any(HttpPost.class))).thenThrow(new ClientProtocolException("Bad url " + URL));
            service.eventPostNew(idea(), mock(UserModel.class)).get();
            when(guard.validate(anyString(), anyString())).thenThrow(new ApiException(Response.Status.BAD_REQUEST, "private"));
            service.eventPostNew(idea(), mock(UserModel.class)).get();
        } finally {
            logger.detachAppender(appender);
        }
        assertEquals(9, appender.list.size());
        for (ILoggingEvent event : appender.list) {
            assertTrue(event.getFormattedMessage(), event.getFormattedMessage().contains("https://hooks.example#"));
            assertFalse(event.getFormattedMessage(), event.getFormattedMessage().contains("secret"));
            assertNull(event.getThrowableProxy());
        }
    }

    @Test
    public void testListenerUrlWithSurroundingWhitespaceIsDelivered() throws Exception {
        OutboundUrlGuard.Config guardConfig = mock(OutboundUrlGuard.Config.class);
        OutboundUrlGuard guard = new OutboundUrlGuard();
        inject(guard, "config", guardConfig);
        CloseableHttpClient client = mock(CloseableHttpClient.class);
        CloseableHttpResponse response = mock(CloseableHttpResponse.class);
        when(response.getStatusLine()).thenReturn(new BasicStatusLine(HttpVersion.HTTP_1_1, 200, ""));
        when(client.execute(any(HttpPost.class))).thenReturn(response);
        WebhookServiceImpl service = service(guard, client, " " + URL + " ", "https://second.example/secret");
        Logger logger = (Logger) LoggerFactory.getLogger(WebhookServiceImpl.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            service.eventPostNew(idea(), mock(UserModel.class)).get();
        } finally {
            logger.detachAppender(appender);
        }
        ArgumentCaptor<HttpPost> requests = ArgumentCaptor.forClass(HttpPost.class);
        verify(client, times(2)).execute(requests.capture());
        assertEquals(URI.create(URL), requests.getAllValues().get(0).getURI());
        assertEquals(URI.create("https://second.example/secret"), requests.getAllValues().get(1).getURI());
        assertEquals(4, appender.list.size());
        for (ILoggingEvent event : appender.list) {
            assertFalse(event.getFormattedMessage(), event.getFormattedMessage().contains("secret"));
            assertNull(event.getThrowableProxy());
        }
    }

    @Test
    public void testDescribeUrl() {
        assertNotEquals(WebhookServiceImpl.describeUrl("https://a.example/1"), WebhookServiceImpl.describeUrl("https://a.example/2"));
        assertTrue(WebhookServiceImpl.describeUrl("not a url").startsWith("invalid#"));
    }

    private static WebhookServiceImpl service(OutboundUrlGuard guard, CloseableHttpClient client, String... urls) throws Exception {
        WebhookServiceImpl.Config config = mock(WebhookServiceImpl.Config.class);
        when(config.enabled()).thenReturn(true);
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getWebhookListenerUrls(any(), any())).thenReturn(Arrays.stream(urls)
                .map(url -> new WebhookListener(ResourceType.POST, "NEW", url))
                .collect(ImmutableSet.toImmutableSet()));
        ProjectStore projectStore = mock(ProjectStore.class);
        when(projectStore.getProject("project", true)).thenReturn(Optional.of(project));
        WebhookServiceImpl service = new WebhookServiceImpl();
        inject(service, "config", config);
        inject(service, "projectStore", projectStore);
        inject(service, "gson", new Gson());
        inject(service, "sanitizer", mock(Sanitizer.class));
        inject(service, "outboundUrlGuard", guard);
        inject(service, "executor", MoreExecutors.newDirectExecutorService());
        inject(service, "client", client);
        return service;
    }

    private static IdeaModel idea() {
        IdeaModel idea = mock(IdeaModel.class);
        when(idea.getProjectId()).thenReturn("project");
        return idea;
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
