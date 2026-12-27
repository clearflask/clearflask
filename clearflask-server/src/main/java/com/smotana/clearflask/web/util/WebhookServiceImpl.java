// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.util;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Charsets;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Maps;
import com.google.common.hash.Hashing;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.SettableFuture;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.gson.Gson;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.SubscriptionEventTypeComment;
import com.smotana.clearflask.api.model.SubscriptionEventTypeIdea;
import com.smotana.clearflask.api.model.SubscriptionEventTypeUser;
import com.smotana.clearflask.api.model.VoteOption;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.WebhookListener;
import com.smotana.clearflask.store.ProjectStore.WebhookListener.ResourceType;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Sanitizer;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.StringEntity;
import org.apache.http.impl.client.CloseableHttpClient;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Slf4j
@Singleton
public class WebhookServiceImpl extends ManagedService implements WebhookService {

    public interface Config {
        @DefaultValue("false")
        boolean enabled();

        @DefaultValue("20")
        int maxThreads();

        /** Events waiting for a free thread, further events are dropped. */
        @DefaultValue("5000")
        int queueSize();

        /** Keeps a single project from occupying the entire queue. */
        @DefaultValue("1000")
        int maxPendingEventsPerProject();

        /** Keeps a single project with slow listeners from occupying all threads. */
        @DefaultValue("2")
        int maxRunningEventsPerProject();

        /** Total time to call all listeners of one event, remaining listeners are skipped. */
        @DefaultValue("PT2M")
        Duration maxEventDuration();
    }

    @Inject
    private Config config;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private Gson gson;
    @Inject
    private Sanitizer sanitizer;
    @Inject
    private OutboundUrlGuard outboundUrlGuard;

    private ThreadPoolExecutor executor;
    private ScheduledThreadPoolExecutor abortExecutor;
    private CloseableHttpClient client;
    /** Also guards {@link #pendingEvents} */
    private final Map<String, ProjectEvents> eventsByProject = Maps.newHashMap();
    private int pendingEvents = 0;

    private static class ProjectEvents {
        private final Queue<Runnable> waiting = new ArrayDeque<>();
        private int running = 0;
    }

    @Override
    protected void serviceStart() throws Exception {
        // Pool only grows past its core size once the queue is full, so the core size is the limit.
        // The size of the queue is limited in submit, which also counts events not yet handed to the pool.
        executor = new ThreadPoolExecutor(
                config.maxThreads(), config.maxThreads(), 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                new ThreadFactoryBuilder().setNameFormat("WebhookServiceImpl-worker-%d").build());
        executor.allowCoreThreadTimeOut(true);
        abortExecutor = new ScheduledThreadPoolExecutor(1,
                new ThreadFactoryBuilder().setNameFormat("WebhookServiceImpl-abort-%d").build());
        abortExecutor.setRemoveOnCancelPolicy(true);
        client = outboundUrlGuard.newClientBuilder()
                .setMaxConnTotal(config.maxThreads())
                .build();
    }

    @Override
    protected void serviceStop() throws Exception {
        executor.shutdownNow();
        executor.awaitTermination(30, TimeUnit.SECONDS);
        abortExecutor.shutdownNow();
        client.close();
    }

    @Override
    public ListenableFuture<Void> eventUserNew(UserStore.UserModel user) {
        if (!config.enabled()) {
            return Futures.immediateFuture(null);
        }
        return handleEvent(ResourceType.USER, SubscriptionEventTypeUser.NEW.name(), user.getProjectId(), () -> {
            Map<String, Object> map = Maps.newHashMap();
            map.put("event_type", SubscriptionEventTypeUser.NEW.name());
            map.put("user", userPayload(user));
            return map;
        });
    }

    @Override
    public ListenableFuture<Void> eventCommentNew(IdeaStore.IdeaModel idea, CommentStore.CommentModel comment, UserStore.UserModel user) {
        if (!config.enabled()) {
            return Futures.immediateFuture(null);
        }
        return handleEvent(ResourceType.COMMENT, SubscriptionEventTypeComment.NEW.name(), idea.getProjectId(), () -> {
            Map<String, Object> map = Maps.newHashMap();
            map.put("event_type", SubscriptionEventTypeComment.NEW.name());
            map.put("post", ideaPayload(idea));
            map.put("comment", commentPayload(comment));
            map.put("user", userPayload(user));
            return map;
        });
    }

    @Override
    public ListenableFuture<Void> eventPostNew(IdeaStore.IdeaModel idea, UserStore.UserModel user) {
        if (!config.enabled()) {
            return Futures.immediateFuture(null);
        }
        return handleEvent(ResourceType.POST, SubscriptionEventTypeIdea.NEW.name(), idea.getProjectId(), () -> {
            Map<String, Object> map = Maps.newHashMap();
            map.put("event_type", SubscriptionEventTypeIdea.NEW.name());
            map.put("post", ideaPayload(idea));
            map.put("user", userPayload(user));
            return map;
        });
    }

    @Override
    public ListenableFuture<Void> eventPostVoteChanged(IdeaStore.IdeaModel idea, Supplier<UserStore.UserModel> userSupplier, VoteOption vote) {
        if (!config.enabled()) {
            return Futures.immediateFuture(null);
        }
        return handleEvent(ResourceType.POST, SubscriptionEventTypeIdea.VOTE_CHANGED.name(), idea.getProjectId(), () -> {
            Map<String, Object> map = Maps.newHashMap();
            map.put("event_type", SubscriptionEventTypeIdea.VOTE_CHANGED.name());
            map.put("post", ideaPayload(idea));
            map.put("user", userPayload(userSupplier.get()));
            map.put("vote", vote.name());
            return map;
        });
    }

    @Override
    public ListenableFuture<Void> eventPostFundingChanged(IdeaStore.IdeaModel idea, Supplier<UserStore.UserModel> userSupplier, long fundDiff) {
        if (!config.enabled()) {
            return Futures.immediateFuture(null);
        }
        return handleEvent(ResourceType.POST, SubscriptionEventTypeIdea.FUNDING_CHANGED.name(), idea.getProjectId(), () -> {
            Map<String, Object> map = Maps.newHashMap();
            map.put("event_type", SubscriptionEventTypeIdea.FUNDING_CHANGED.name());
            map.put("post", ideaPayload(idea));
            map.put("user", userPayload(userSupplier.get()));
            map.put("fundDiff", fundDiff);
            return map;
        });
    }

    @Override
    public ListenableFuture<Void> eventPostExpressionsChanged(IdeaStore.IdeaModel idea, Supplier<UserStore.UserModel> userSupplier, ImmutableSet<String> expressions) {
        if (!config.enabled()) {
            return Futures.immediateFuture(null);
        }
        return handleEvent(ResourceType.POST, SubscriptionEventTypeIdea.EXPRESSIONS_CHANGED.name(), idea.getProjectId(), () -> {
            Map<String, Object> map = Maps.newHashMap();
            map.put("event_type", SubscriptionEventTypeIdea.EXPRESSIONS_CHANGED.name());
            map.put("post", ideaPayload(idea));
            map.put("user", userPayload(userSupplier.get()));
            map.put("expressions", expressions);
            return map;
        });
    }

    @Override
    public ListenableFuture<Void> eventPostResponseChanged(IdeaStore.IdeaModel idea) {
        if (!config.enabled()) {
            return Futures.immediateFuture(null);
        }
        return handleEvent(ResourceType.POST, SubscriptionEventTypeIdea.RESPONSE_CHANGED.name(), idea.getProjectId(), () -> {
            Map<String, Object> map = Maps.newHashMap();
            map.put("event_type", SubscriptionEventTypeIdea.RESPONSE_CHANGED.name());
            map.put("post", ideaPayload(idea));
            return map;
        });
    }

    @Override
    public ListenableFuture<Void> eventPostStatusChanged(IdeaStore.IdeaModel idea) {
        if (!config.enabled()) {
            return Futures.immediateFuture(null);
        }
        return handleEvent(ResourceType.POST, SubscriptionEventTypeIdea.STATUS_CHANGED.name(), idea.getProjectId(), () -> {
            Map<String, Object> map = Maps.newHashMap();
            map.put("event_type", SubscriptionEventTypeIdea.STATUS_CHANGED.name());
            map.put("post", ideaPayload(idea));
            return map;
        });
    }

    @Override
    public ListenableFuture<Void> eventPostTagsChanged(IdeaStore.IdeaModel idea) {
        if (!config.enabled()) {
            return Futures.immediateFuture(null);
        }
        return handleEvent(ResourceType.POST, SubscriptionEventTypeIdea.TAG_CHANGED.name(), idea.getProjectId(), () -> {
            Map<String, Object> map = Maps.newHashMap();
            map.put("event_type", SubscriptionEventTypeIdea.TAG_CHANGED.name());
            map.put("post", ideaPayload(idea));
            return map;
        });
    }

    private Map<String, Object> ideaPayload(IdeaStore.IdeaModel idea) {
        Map<String, Object> map = Maps.newHashMap();
        map.put("projectId", idea.getProjectId());
        map.put("postId", idea.getIdeaId());
        map.put("categoryId", idea.getCategoryId());
        map.put("statusId", idea.getStatusId());
        map.put("tagIds", idea.getTagIds());
        map.put("authorUserId", idea.getAuthorUserId());
        map.put("authorIsMod", idea.getAuthorIsMod());
        map.put("created", idea.getCreated());
        map.put("title", idea.getTitle());
        map.put("descriptionText", idea.getDescriptionAsText(sanitizer));
        map.put("descriptionHtml", idea.getDescriptionSanitized(sanitizer));
        map.put("responseText", idea.getResponseAsText(sanitizer));
        map.put("responseHtml", idea.getResponseSanitized(sanitizer));
        map.put("responseAuthorUserId", idea.getResponseAuthorUserId());
        map.put("responseAuthorName", idea.getResponseAuthorName());
        return map;
    }

    private Map<String, Object> userPayload(UserStore.UserModel user) {
        Map<String, Object> map = Maps.newHashMap();
        map.put("projectId", user.getProjectId());
        map.put("userId", user.getUserId());
        map.put("isMod", user.getIsMod());
        map.put("name", user.getName());
        map.put("email", user.getEmail());
        map.put("created", user.getCreated());
        return map;
    }

    private Map<String, Object> commentPayload(CommentStore.CommentModel comment) {
        Map<String, Object> map = Maps.newHashMap();
        map.put("projectId", comment.getProjectId());
        map.put("commentId", comment.getCommentId());
        map.put("authorUserId", comment.getAuthorUserId());
        map.put("authorIsMod", comment.getAuthorIsMod());
        map.put("created", comment.getCreated());
        map.put("contentText", comment.getContentAsText(sanitizer));
        map.put("contentHtml", comment.getContentSanitized(sanitizer));
        return map;
    }

    private ListenableFuture<Void> handleEvent(ResourceType resourceType, String eventType, String projectId, Supplier<Map<String, Object>> payloadSupplier) {
        ImmutableSet<WebhookListener> listeners = projectStore.getProject(projectId, true)
                .map(project -> project.getWebhookListenerUrls(resourceType, eventType))
                .orElse(ImmutableSet.of());

        if (listeners.isEmpty()) {
            return Futures.immediateFuture(null);
        } else {
            return submit(projectId, () -> {
                String payload = gson.toJson(payloadSupplier.get());
                long deadlineNanos = System.nanoTime() + config.maxEventDuration().toNanos();
                for (WebhookListener listener : listeners) {
                    long remainingNanos = deadlineNanos - System.nanoTime();
                    if (remainingNanos <= 0) {
                        log.warn("Webhook listeners are too slow, skipping remaining listeners. projectId {} event {}",
                                projectId, eventType);
                        break;
                    }
                    URI uri;
                    try {
                        uri = outboundUrlGuard.validate(listener.getUrl(), "Webhook listener URL");
                    } catch (ApiException ex) {
                        log.warn("Skipping webhook listener with disallowed url {} for projectId {}: {}",
                                describeUrl(listener.getUrl()), projectId, ex.getMessage());
                        continue;
                    }
                    log.info("Sending webhook event {} to url {} for projectId {}", eventType, describeUrl(listener.getUrl()), projectId);
                    // Stored urls may have surrounding whitespace, only the validated one is known to parse
                    HttpPost req = new HttpPost(uri);
                    req.setEntity(new StringEntity(payload, Charsets.UTF_8));
                    // Socket timeout alone does not bound a listener that keeps sending its response slowly
                    Future<?> abortFuture = abortExecutor.schedule(req::abort, remainingNanos, TimeUnit.NANOSECONDS);
                    try (CloseableHttpResponse res = client.execute(req)) {
                        int statusCode = res.getStatusLine().getStatusCode();
                        if (statusCode == 410) {
                            log.info("Webhook returned 410 Gone, removing listener. url {} projectId {} event {}",
                                    describeUrl(listener.getUrl()), projectId, eventType);
                            projectStore.removeWebhookListener(projectId, listener);
                        } else if (statusCode >= 200 && statusCode <= 299) {
                            log.info("Webhook sent successfully with status {}. url {} projectId {} event {}",
                                    statusCode, describeUrl(listener.getUrl()), projectId, eventType);
                        } else {
                            log.warn("Webhook returned non-success status {}. url {} projectId {} event {}",
                                    statusCode, describeUrl(listener.getUrl()), projectId, eventType);
                        }
                    } catch (Exception ex) {
                        // The exception message may quote the url
                        log.warn("Failed to send webhook. url {} projectId {} event {} reason {}",
                                describeUrl(listener.getUrl()), projectId, eventType, ex.getClass().getName());
                    } finally {
                        abortFuture.cancel(false);
                    }
                }
            });
        }
    }

    /**
     * The path and query of a listener URL are often its only secret, so logs only get the origin and a short hash to
     * tell listeners on the same host apart.
     */
    @VisibleForTesting
    static String describeUrl(String url) {
        String hash = Hashing.sha256().hashString(url, Charsets.UTF_8).toString().substring(0, 8);
        try {
            URI uri = new URI(url.trim());
            return uri.getScheme() + "://" + uri.getHost() + "#" + hash;
        } catch (URISyntaxException ex) {
            return "invalid#" + hash;
        }
    }

    /**
     * Must not throw, a dropped event should not fail the user's request that caused it.
     */
    private ListenableFuture<Void> submit(String projectId, Runnable task) {
        SettableFuture<Void> future = SettableFuture.create();
        Runnable event = () -> {
            try {
                task.run();
            } catch (Throwable th) {
                if (LogUtil.rateLimitAllowLog("webhookService-submit-failed")) {
                    log.warn("Failed to complete task", th);
                }
            } finally {
                eventFinished(projectId);
                future.set(null);
            }
        };
        synchronized (eventsByProject) {
            ProjectEvents events = eventsByProject.getOrDefault(projectId, new ProjectEvents());
            if (executor.isShutdown()
                    || pendingEvents >= config.maxThreads() + config.queueSize()
                    || events.running + events.waiting.size() >= config.maxPendingEventsPerProject()) {
                return dropped(projectId);
            }
            eventsByProject.put(projectId, events);
            pendingEvents++;
            events.waiting.add(event);
            startWaiting(events);
        }
        return future;
    }

    private void eventFinished(String projectId) {
        synchronized (eventsByProject) {
            ProjectEvents events = eventsByProject.get(projectId);
            pendingEvents--;
            events.running--;
            startWaiting(events);
            if (events.running == 0 && events.waiting.isEmpty()) {
                eventsByProject.remove(projectId);
            }
        }
    }

    /**
     * Events go to the back of the shared queue one by one, so that projects take turns.
     */
    private void startWaiting(ProjectEvents events) {
        while (!events.waiting.isEmpty() && events.running < config.maxRunningEventsPerProject()) {
            try {
                executor.execute(events.waiting.peek());
            } catch (RejectedExecutionException ex) {
                return; // Shutting down
            }
            events.waiting.remove();
            events.running++;
        }
    }

    private ListenableFuture<Void> dropped(String projectId) {
        if (LogUtil.rateLimitAllowLog("webhookService-event-dropped")) {
            log.warn("Too many pending webhook events, dropping event for projectId {}", projectId);
        }
        return Futures.immediateFuture(null);
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(WebhookService.class).to(WebhookServiceImpl.class).asEagerSingleton();
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(WebhookServiceImpl.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                install(OutboundUrlGuard.module());
            }
        };
    }
}
