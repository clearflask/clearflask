// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.util;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.gson.Gson;
import com.smotana.clearflask.api.model.VoteOption;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.ProjectStore.WebhookListener.ResourceType;
import com.smotana.clearflask.store.ProjectStore.WebhookListener;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Sanitizer;
import org.apache.http.HttpVersion;
import org.apache.http.client.ClientProtocolException;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.message.BasicStatusLine;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import javax.ws.rs.core.Response;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class WebhookServiceImplTest {

    private static final String URL = "https://hooks.example/secret-path?token=secret-query";

    private final WebhookServiceImpl service = new WebhookServiceImpl();
    private final WebhookServiceImpl.Config config = mock(WebhookServiceImpl.Config.class);
    private final ProjectStore.Project project = mock(ProjectStore.Project.class);
    private final OutboundUrlGuard outboundUrlGuard = mock(OutboundUrlGuard.class);
    private final CountDownLatch unblock = new CountDownLatch(1);

    @Before
    public void setup() throws Exception {
        when(config.enabled()).thenReturn(true);
        when(config.maxThreads()).thenReturn(1);
        when(config.queueSize()).thenReturn(2);
        when(config.maxPendingEventsPerProject()).thenReturn(2);
        when(config.maxRunningEventsPerProject()).thenReturn(2);
        when(config.maxEventDuration()).thenReturn(Duration.ofMinutes(1));
        when(project.getWebhookListenerUrls(any(), anyString())).thenReturn(ImmutableSet.of(
                new WebhookListener(WebhookListener.ResourceType.POST, "VOTE_CHANGED", "https://example.com")));
        ProjectStore projectStore = mock(ProjectStore.class);
        when(projectStore.getProject(anyString(), anyBoolean())).thenReturn(Optional.of(project));
        when(outboundUrlGuard.startDeadlineWithin(any())).thenAnswer(call -> new OutboundUrlGuard().startDeadline(call.getArgument(0)));
        when(outboundUrlGuard.newClientBuilder()).thenReturn(HttpClientBuilder.create());
        // Never reaches the network
        doThrow(new ApiException(Response.Status.BAD_REQUEST)).when(outboundUrlGuard).validate(any(), any());
        inject(service, "config", config);
        inject(service, "projectStore", projectStore);
        inject(service, "gson", new Gson());
        inject(service, "sanitizer", mock(Sanitizer.class));
        inject(service, "outboundUrlGuard", outboundUrlGuard);
        service.serviceStart();
    }

    @After
    public void cleanup() throws Exception {
        unblock.countDown();
        service.serviceStop();
    }

    @Test(timeout = 10_000L)
    public void dropsEventsInsteadOfFailingWhenOverloaded() throws Exception {
        ListenableFuture<Void> running = vote("a");
        ListenableFuture<Void> queued = vote("a");
        assertFalse(running.isDone());
        assertFalse(queued.isDone());

        // Over the limit of a single project
        assertTrue(vote("a").isDone());

        // Other projects still have room until the queue is full
        ListenableFuture<Void> other = vote("b");
        assertFalse(other.isDone());
        assertTrue(vote("c").isDone());

        unblock.countDown();
        running.get(5, TimeUnit.SECONDS);
        queued.get(5, TimeUnit.SECONDS);
        other.get(5, TimeUnit.SECONDS);
    }

    @Test(timeout = 10_000L)
    public void newListenersAreRefusedWhenDisabled() {
        service.assertEnabled();
        when(config.enabled()).thenReturn(false);
        assertEquals(400, assertThrows(ApiException.class, service::assertEnabled).getStatus().getStatusCode());
    }

    @Test(timeout = 10_000L)
    public void cookiesAreNotShared() throws Exception {
        service.serviceStop();
        HttpClientBuilder builder = spy(HttpClientBuilder.create());
        when(outboundUrlGuard.newClientBuilder()).thenReturn(builder);
        service.serviceStart();
        verify(builder).disableCookieManagement();
    }

    @Test(timeout = 30_000L)
    public void slowProjectDoesNotBlockOthers() throws Exception {
        service.serviceStop();
        when(config.maxThreads()).thenReturn(3);
        when(config.queueSize()).thenReturn(100);
        when(config.maxPendingEventsPerProject()).thenReturn(50);
        service.serviceStart();

        List<ListenableFuture<Void>> slow = IntStream.range(0, 50).mapToObj(i -> vote("a")).collect(Collectors.toList());
        vote("b", () -> mock(UserStore.UserModel.class)).get(5, TimeUnit.SECONDS);
        assertTrue(slow.stream().noneMatch(ListenableFuture::isDone));

        // Waiting events are all delivered eventually
        unblock.countDown();
        for (ListenableFuture<Void> future : slow) {
            future.get(5, TimeUnit.SECONDS);
        }
        // Failures free up their thread too
        for (int i = 0; i < 5; i++) {
            vote("a", () -> {
                throw new IllegalStateException();
            }).get(5, TimeUnit.SECONDS);
        }
    }

    @Test(timeout = 30_000L)
    public void stopsCallingListenersOnceEventTakesTooLong() throws Exception {
        when(config.maxEventDuration()).thenReturn(Duration.ofMillis(500));
        AtomicInteger requests = new AtomicInteger();
        // Keeps sending a response header that never ends
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                while (!server.isClosed()) {
                    try (Socket socket = server.accept()) {
                        requests.incrementAndGet();
                        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nX-Slow: ".getBytes(StandardCharsets.US_ASCII));
                        while (true) {
                            socket.getOutputStream().write('a');
                            Thread.sleep(20);
                        }
                    } catch (Exception ex) {
                        // Client disconnected or server closed
                    }
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();
            String url = "http://" + server.getInetAddress().getHostAddress() + ":" + server.getLocalPort() + "/";
            when(project.getWebhookListenerUrls(any(), anyString())).thenReturn(ImmutableSet.of(
                    new WebhookListener(WebhookListener.ResourceType.POST, "VOTE_CHANGED", url + "1"),
                    new WebhookListener(WebhookListener.ResourceType.POST, "VOTE_CHANGED", url + "2")));
            doAnswer(call -> URI.create(call.getArgument(0))).when(outboundUrlGuard).validate(any(), any());

            vote("a", () -> mock(UserStore.UserModel.class)).get(10, TimeUnit.SECONDS);
            assertEquals(1, requests.get());
        }
    }

    @Test(timeout = 30_000L)
    public void projectsSharingAHostAreDeliveredAtOnce() throws Exception {
        int projects = 6;
        service.serviceStop();
        when(config.maxThreads()).thenReturn(projects);
        when(config.queueSize()).thenReturn(100);
        service.serviceStart();
        // Responds only once all requests are open
        CountDownLatch open = new CountDownLatch(projects);
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            Thread serverThread = new Thread(() -> {
                try {
                    while (true) {
                        Socket socket = server.accept();
                        Thread connection = new Thread(() -> {
                            try (socket) {
                                open.countDown();
                                open.await();
                                socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                                socket.shutdownOutput();
                                socket.getInputStream().readAllBytes();
                            } catch (Exception ex) {
                                // Client disconnected
                            }
                        });
                        connection.setDaemon(true);
                        connection.start();
                    }
                } catch (Exception ex) {
                    // Server closed
                }
            });
            serverThread.setDaemon(true);
            serverThread.start();
            String url = "http://" + server.getInetAddress().getHostAddress() + ":" + server.getLocalPort() + "/";
            when(project.getWebhookListenerUrls(any(), anyString())).thenReturn(ImmutableSet.of(
                    new WebhookListener(WebhookListener.ResourceType.POST, "VOTE_CHANGED", url)));
            doAnswer(call -> URI.create(call.getArgument(0))).when(outboundUrlGuard).validate(any(), any());

            List<ListenableFuture<Void>> events = IntStream.range(0, projects)
                    .mapToObj(i -> vote("project" + i, () -> mock(UserStore.UserModel.class)))
                    .collect(Collectors.toList());
            assertTrue(open.await(10, TimeUnit.SECONDS));
            for (ListenableFuture<Void> event : events) {
                event.get(10, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    public void testListenerUrlIsNotLogged() throws Exception {
        OutboundUrlGuard guard = mock(OutboundUrlGuard.class);
        when(guard.validate(anyString(), anyString())).thenReturn(URI.create(URL));
        when(guard.startDeadlineWithin(any())).thenAnswer(call -> new OutboundUrlGuard().startDeadline(call.getArgument(0)));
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
        when(guardConfig.totalTimeout()).thenReturn(Duration.ofSeconds(30));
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
        when(config.maxThreads()).thenReturn(1);
        when(config.queueSize()).thenReturn(10);
        when(config.maxPendingEventsPerProject()).thenReturn(10);
        when(config.maxRunningEventsPerProject()).thenReturn(1);
        when(config.maxEventDuration()).thenReturn(Duration.ofMinutes(1));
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
        inject(service, "executor", new ThreadPoolExecutor(1, 1, 1L, TimeUnit.SECONDS, new LinkedBlockingQueue<>()));
        inject(service, "client", client);
        return service;
    }

    private static IdeaModel idea() {
        IdeaModel idea = mock(IdeaModel.class);
        when(idea.getProjectId()).thenReturn("project");
        return idea;
    }

    private ListenableFuture<Void> vote(String projectId) {
        return vote(projectId, () -> {
            try {
                unblock.await();
            } catch (InterruptedException ex) {
                throw new RuntimeException(ex);
            }
            return mock(UserStore.UserModel.class);
        });
    }

    private ListenableFuture<Void> vote(String projectId, Supplier<UserStore.UserModel> userSupplier) {
        IdeaStore.IdeaModel idea = mock(IdeaStore.IdeaModel.class);
        when(idea.getProjectId()).thenReturn(projectId);
        return service.eventPostVoteChanged(idea, userSupplier, VoteOption.UPVOTE);
    }
}
