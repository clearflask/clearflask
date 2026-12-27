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
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class WebhookServiceImplTest {

    private final WebhookServiceImpl service = new WebhookServiceImpl();
    private final WebhookServiceImpl.Config config = mock(WebhookServiceImpl.Config.class);
    private final CountDownLatch unblock = new CountDownLatch(1);

    @Before
    public void setup() throws Exception {
        when(config.enabled()).thenReturn(true);
        when(config.maxThreads()).thenReturn(1);
        when(config.queueSize()).thenReturn(2);
        when(config.maxPendingEventsPerProject()).thenReturn(2);
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getWebhookListenerUrls(any(), anyString())).thenReturn(ImmutableSet.of(
                new WebhookListener(WebhookListener.ResourceType.POST, "VOTE_CHANGED", "https://example.com")));
        ProjectStore projectStore = mock(ProjectStore.class);
        when(projectStore.getProject(anyString(), anyBoolean())).thenReturn(Optional.of(project));
        OutboundUrlGuard outboundUrlGuard = mock(OutboundUrlGuard.class);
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

    private ListenableFuture<Void> vote(String projectId) {
        IdeaStore.IdeaModel idea = mock(IdeaStore.IdeaModel.class);
        when(idea.getProjectId()).thenReturn(projectId);
        return service.eventPostVoteChanged(idea, () -> {
            try {
                unblock.await();
            } catch (InterruptedException ex) {
                throw new RuntimeException(ex);
            }
            return mock(UserStore.UserModel.class);
        }, VoteOption.UPVOTE);
    }
}
