package com.smotana.clearflask.security.limiter.challenge;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.dampcake.gson.immutable.ImmutableAdapterFactory;
import com.google.gson.GsonBuilder;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class CaptchaChallengerTest {

    private static final String SECRET = "provider-secret";

    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private HttpServer server;
    private CaptchaChallenger challenger;
    private volatile int status;
    private volatile String body;

    @Before
    public void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/verify", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        CaptchaChallenger.Config config = mock(CaptchaChallenger.Config.class);
        when(config.enabled()).thenReturn(true);
        when(config.allowOnUnavailable()).thenReturn(true);
        when(config.recaptchaV2Api()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort() + "/verify");
        when(config.secretKey()).thenReturn(SECRET);
        challenger = new CaptchaChallenger();
        inject("config", config);
        inject("gson", new GsonBuilder().registerTypeAdapterFactory(ImmutableAdapterFactory.forGuava()).create());

        logs.start();
        logger().addAppender(logs);
    }

    @After
    public void teardown() {
        logger().detachAppender(logs);
        server.stop(0);
    }

    @Test
    public void providerVerdictIsUsed() {
        assertTrue(verify("abc_DEF-123", 200, "{\"success\":true}"));
        assertEquals("POST /verify secret=" + SECRET + "&response=abc_DEF-123&remoteip=127.0.0.1", requests.get(0));
        assertFalse(verify("abc", 200, "{\"success\":false}"));
        assertFalse(verify("abc", 200, "{\"success\":false,\"error-codes\":[\"bad-request\"]}"));
    }

    @Test
    public void onlyProviderFaultsFailOpen() {
        assertFalse(verify("abc", 400, ""));
        assertFalse(verify("abc", 413, ""));
        assertFalse(verify("abc", 414, ""));
        assertTrue(verify("abc", 429, ""));
        assertTrue(verify("abc", 500, ""));
        assertTrue(verify("abc", 200, "{\"success\":false,\"error-codes\":[\"invalid-input-secret\"]}"));
        server.stop(0);
        assertTrue(verify("abc", 200, ""));
        assertFalse(challenger.verifyRegistration("127.0.0.1", "target", solution("abc")));
    }

    @Test
    public void malformedSolutionsNeverReachTheProvider() {
        assertFalse(verify("a".repeat(6001), 500, ""));
        assertFalse(verify("\u00e9", 500, ""));
        assertFalse(verify("a&secret=b", 500, ""));
        assertFalse(verify("", 500, ""));
        assertFalse(challenger.verify("127.0.0.1", "target", "{\"version\":\"RECAPTCHA_V2\"}"));
        assertTrue(requests.isEmpty());
    }

    @Test
    public void secretIsNotLogged() {
        verify("abc", 400, "");
        verify("abc", 500, "");
        server.stop(0);
        verify("abc", 200, "");
        assertEquals(3, logs.list.size());
        logs.list.forEach(event -> {
            assertFalse(event.getFormattedMessage().contains(SECRET));
            assertFalse(event.getThrowableProxy() != null && event.getThrowableProxy().getMessage().contains(SECRET));
        });
    }

    private boolean verify(String solution, int status, String body) {
        this.status = status;
        this.body = body;
        return challenger.verify("127.0.0.1", "target", solution(solution));
    }

    private static String solution(String solution) {
        return "{\"version\":\"RECAPTCHA_V2\",\"solution\":\"" + solution + "\"}";
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(CaptchaChallenger.class);
    }

    private void inject(String name, Object value) throws Exception {
        Field field = CaptchaChallenger.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(challenger, value);
    }
}
