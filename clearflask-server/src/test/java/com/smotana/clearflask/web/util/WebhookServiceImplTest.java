// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.util;

import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.gson.Gson;
import com.smotana.clearflask.api.model.VoteOption;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.WebhookListener;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Sanitizer;
import org.apache.http.impl.client.HttpClientBuilder;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import javax.ws.rs.core.Response;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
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
            doReturn(null).when(outboundUrlGuard).validate(any(), any());

            vote("a", () -> mock(UserStore.UserModel.class)).get(10, TimeUnit.SECONDS);
            assertEquals(1, requests.get());
        }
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
