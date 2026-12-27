// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.provider;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.common.base.Throwables;
import com.google.gson.Gson;
import com.smotana.clearflask.api.model.UserUpdate;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.web.ApiException;
import nl.martijndwars.webpush.Subscription;
import org.apache.http.HttpResponse;
import org.apache.http.HttpVersion;
import org.apache.http.message.BasicHttpResponse;
import org.apache.http.message.BasicStatusLine;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class BrowserPushServiceImplTest {

    @Test
    public void refusesInternalEndpointWithoutConnecting() throws Exception {
        String url = "https://169.254.169.254/latest/meta-data/";
        OutboundUrlGuard guard = mock(OutboundUrlGuard.class);
        when(guard.validate(eq(url), anyString())).thenThrow(new ApiException(Response.Status.BAD_REQUEST, "private"));
        UserStore userStore = mock(UserStore.class);
        BrowserPushServiceImpl.Config config = mock(BrowserPushServiceImpl.Config.class);
        when(config.enabled()).thenReturn(true);

        BrowserPushServiceImpl service = new BrowserPushServiceImpl();
        inject(service, "config", config);
        inject(service, "gson", new Gson());
        inject(service, "userStore", userStore);
        inject(service, "outboundUrlGuard", guard);

        BrowserPushService.BrowserPush push = mock(BrowserPushService.BrowserPush.class);
        when(push.getProjectId()).thenReturn("project");
        when(push.getUserId()).thenReturn("user");
        when(push.getSubscription()).thenReturn("{\"endpoint\":\"" + url + "\",\"keys\":{\"p256dh\":\"a\",\"auth\":\"b\"}}");
        service.send(push);

        verify(guard, never()).newClientBuilder();
        verify(userStore).updateUser(eq("project"), eq("user"), eq(UserUpdate.builder().browserPushToken("").build()));
        verifyNoMoreInteractions(userStore);
    }

    @Test
    public void failuresDoNotLogSubscription() throws Exception {
        String subscriptionJson = "{\"endpoint\":\"https://push.example/secret-endpoint\",\"keys\":{\"p256dh\":\"secret-key\",\"auth\":\"secret-auth\"}}";
        BrowserPushService.BrowserPush push = new BrowserPushService.BrowserPush(
                subscriptionJson, "title", "body", "project", "user", "https://portal.example/post/idea");
        assertFalse(push.toString(), push.toString().contains("secret"));

        BrowserPushServiceImpl service = new BrowserPushServiceImpl();
        Subscription subscription = new Gson().fromJson(subscriptionJson, Subscription.class);
        Method handleResponse = BrowserPushServiceImpl.class.getDeclaredMethod(
                "handleResponse", BrowserPushService.BrowserPush.class, Subscription.class, HttpResponse.class);
        handleResponse.setAccessible(true);
        Logger logger = (Logger) LoggerFactory.getLogger(BrowserPushServiceImpl.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (int status : new int[]{400, 500}) {
                handleResponse.invoke(service, push, subscription,
                        new BasicHttpResponse(new BasicStatusLine(HttpVersion.HTTP_1_1, status, "")));
            }
        } finally {
            logger.detachAppender(appender);
        }
        assertEquals(2, appender.list.size());
        for (ILoggingEvent event : appender.list) {
            assertTrue(event.getFormattedMessage(), event.getFormattedMessage().contains("push.example"));
            assertFalse(event.getFormattedMessage(), event.getFormattedMessage().contains("secret"));
        }
    }

    @Test
    public void payloadHasTheLinkToOpen() {
        BrowserPushServiceImpl.Payload payload = BrowserPushServiceImpl.payload(new BrowserPushService.BrowserPush(
                "{}", "title", "body", "project", "user", "https://portal.example/post/idea"));
        // Read by sw.js
        assertEquals("https://portal.example/post/idea", new Gson().toJsonTree(payload).getAsJsonObject()
                .getAsJsonObject("notificationOptions").getAsJsonObject("data").get("url").getAsString());
    }

    @Test
    public void payloadFitsPushServiceLimit() {
        for (String character : new String[]{"\u6f22", "\u0416", "<", "\u0001"}) {
            String json = new Gson().toJson(BrowserPushServiceImpl.payload(new BrowserPushService.BrowserPush(
                    "{}", character.repeat(5000), character.repeat(5000), "project", "user", "https://portal.example/post/idea")));
            assertTrue(json.getBytes(StandardCharsets.UTF_8).length < 3500);
        }
    }

    @Test
    public void unparsableSubscriptionIsNotInTheException() throws Exception {
        BrowserPushServiceImpl.Config config = mock(BrowserPushServiceImpl.Config.class);
        when(config.enabled()).thenReturn(true);
        BrowserPushServiceImpl service = new BrowserPushServiceImpl();
        inject(service, "config", config);
        inject(service, "gson", new Gson());
        try {
            service.send(new BrowserPushService.BrowserPush("secret-auth", "title", "body", "project", "user", "url"));
            fail("Expected failure");
        } catch (RuntimeException ex) {
            assertFalse(Throwables.getStackTraceAsString(ex).contains("secret"));
        }
    }

    @Test
    public void publicKeyIsGivenOutOnlyIfEnabled() throws Exception {
        BrowserPushServiceImpl.Config config = mock(BrowserPushServiceImpl.Config.class);
        when(config.publicKey()).thenReturn("key");
        BrowserPushServiceImpl service = new BrowserPushServiceImpl();
        inject(service, "config", config);
        assertEquals(Optional.empty(), service.getPublicKey());

        when(config.enabled()).thenReturn(true);
        assertEquals(Optional.of("key"), service.getPublicKey());

        when(config.publicKey()).thenReturn("");
        assertEquals(Optional.empty(), service.getPublicKey());
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
