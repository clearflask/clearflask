// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.inject.AbstractModule;
import com.google.inject.Module;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.name.Names;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.core.push.LinkedToolNotifier;
import com.smotana.clearflask.store.CommentStore.CommentAndIndexingFuture;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.SlackStore;
import com.smotana.clearflask.store.SlackStore.SlackMessageEvent;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.util.SlackSignatureVerifier;
import com.smotana.clearflask.web.Application;
import lombok.extern.slf4j.Slf4j;

import javax.inject.Inject;
import javax.inject.Singleton;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.validation.Valid;
import javax.validation.constraints.NotNull;
import javax.ws.rs.*;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Handles incoming webhooks from Slack.
 * <p>
 * Slack sends events via the Events API when messages are posted in channels.
 * We verify the signature, parse the event, and route it to the appropriate handler.
 *
 * @see <a href="https://api.slack.com/apis/connections/events-api">Slack Events API</a>
 */
@Slf4j
@Singleton
@Path(Application.RESOURCE_VERSION)
public class SlackResource {

    public static final String EVENTS_WEBHOOK_PATH = "/webhook/slack/events";
    /** Posts created from a Slack message */
    private static final Pattern SLACK_POST_ID_PATTERN = Pattern.compile("slack-[A-Z0-9]+-\\d+-\\d+");

    // Slack request headers
    private static final String SLACK_SIGNATURE_HEADER = "X-Slack-Signature";
    private static final String SLACK_TIMESTAMP_HEADER = "X-Slack-Request-Timestamp";

    public interface Config {
        @DefaultValue("")
        String signingSecret();
    }

    @Context
    private HttpServletRequest request;
    @Context
    private HttpServletResponse response;
    @Inject
    private Config config;
    @Inject
    private SlackStore slackStore;
    @Inject
    private LinkedToolNotifier linkedToolNotifier;
    @Inject
    private Gson gson;

    /**
     * Handle Slack Events API webhook.
     * <p>
     * This endpoint handles:
     * - URL verification challenge (required for Slack app setup)
     * - Message events (message posted, edited, deleted)
     */
    @POST
    @Path(EVENTS_WEBHOOK_PATH)
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response webhookEvents(@Valid String payload) throws IOException {
        log.info("Received Slack webhook request, payload length: {}", payload != null ? payload.length() : 0);

        // Verify signature
        String signature = request.getHeader(SLACK_SIGNATURE_HEADER);
        String timestamp = request.getHeader(SLACK_TIMESTAMP_HEADER);

        if (Strings.isNullOrEmpty(config.signingSecret())) {
            if (LogUtil.rateLimitAllowLog("slack-resource-secret-missing")) {
                log.error("Slack signing secret not configured, rejecting webhook request");
            }
            return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                    .entity("Slack integration not properly configured")
                    .build();
        }

        SlackSignatureVerifier.verifySignature(payload, timestamp, signature, config.signingSecret());

        // Parse the event
        JsonObject json = gson.fromJson(payload, JsonObject.class);
        String type = json.has("type") ? json.get("type").getAsString() : null;

        // Handle URL verification challenge
        if ("url_verification".equals(type)) {
            log.info("Received Slack URL verification challenge");
            String challenge = json.get("challenge").getAsString();
            JsonObject responseJson = new JsonObject();
            responseJson.addProperty("challenge", challenge);
            return Response.ok(gson.toJson(responseJson)).build();
        }

        // Handle event callbacks
        if ("event_callback".equals(type)) {
            log.info("Received Slack event_callback");
            // Extract team_id to identify which project this event belongs to
            String teamId = json.has("team_id") ? json.get("team_id").getAsString() : null;
            if (Strings.isNullOrEmpty(teamId)) {
                log.warn("Received Slack event without team_id");
                return Response.ok().build();
            }

            JsonObject event = json.getAsJsonObject("event");
            if (event == null) {
                log.warn("Received event_callback without event object");
                return Response.ok().build();
            }

            String eventType = event.has("type") ? event.get("type").getAsString() : null;
            String subtype = event.has("subtype") ? event.get("subtype").getAsString() : null;

            // Several projects may be connected to the same workspace, each imports from the channels it links
            List<Project> projects = slackStore.getAuthorizedProjects(teamId);
            if (projects.isEmpty()) {
                log.warn("Received Slack event for unknown team ID: {}", teamId);
                return Response.ok().build();
            }

            RuntimeException failure = null;
            for (Project project : projects) {
                log.info("Found project {} for Slack team ID {}", project.getProjectId(), teamId);
                try {
                    // Route to appropriate handler
                    switch (Strings.nullToEmpty(eventType)) {
                        case "message":
                            handleMessageEvent(project, event, subtype, teamId);
                            break;
                        default:
                            if (LogUtil.rateLimitAllowLog("slack-resource-uninteresting-event")) {
                                log.debug("Received uninteresting Slack event type: {}", eventType);
                            }
                            break;
                    }
                } catch (RuntimeException ex) {
                    log.warn("Failed to handle Slack event for project {}", project.getProjectId(), ex);
                    failure = ex;
                }
            }
            if (failure != null) {
                // Slack delivers the event again
                throw failure;
            }
        }

        return Response.ok().build();
    }

    private void handleMessageEvent(Project project, JsonObject event, String subtype, String eventTeamId) {
        String channelId = event.has("channel") ? event.get("channel").getAsString() : null;
        String userId = getAuthorId(event);
        String messageTs = event.has("ts") ? event.get("ts").getAsString() : null;
        String threadTs = event.has("thread_ts") ? event.get("thread_ts").getAsString() : null;
        String text = event.has("text") ? event.get("text").getAsString() : null;
        String teamId = event.has("team") ? event.get("team").getAsString() : eventTeamId;

        log.info("Slack message event received: project={}, channel={}, subtype={}, threadTs={}, messageTs={}",
            project.getProjectId(), channelId, subtype, threadTs, messageTs);

        // Validate required fields
        if (Strings.isNullOrEmpty(channelId) || Strings.isNullOrEmpty(messageTs)) {
            log.warn("Missing required fields in Slack message event: channelId={}, messageTs={}", channelId, messageTs);
            return;
        }

        // Handle different subtypes
        if (subtype == null || "file_share".equals(subtype) || "thread_broadcast".equals(subtype)) {
            // Regular new message, possibly with files attached or a reply also sent to the channel
            if ("file_share".equals(subtype) && Strings.nullToEmpty(text).isBlank()) {
                log.debug("Ignoring files without a message in channel {}", channelId);
                return;
            }
            SlackMessageEvent msgEvent = new SlackMessageEvent(
                    teamId, channelId, userId, messageTs, threadTs, text, "message", null);

            if (threadTs != null && !threadTs.equals(messageTs)) {
                // It's a thread reply
                Optional<CommentAndIndexingFuture<?>> replyOpt = slackStore.slackReplyCreated(project, msgEvent);
                linkedToolNotifier.onCommentEvent(project, replyOpt, replyOpt
                        .map(reply -> SLACK_POST_ID_PATTERN.matcher(reply.getCommentModel().getIdeaId()).matches())
                        .orElse(false));
            } else {
                // It's a new top-level message
                slackStore.slackMessageCreated(project, msgEvent);
            }
        } else if ("message_changed".equals(subtype)) {
            // Message was edited
            JsonObject message = event.getAsJsonObject("message");
            if (message != null && message.has("subtype") && "tombstone".equals(message.get("subtype").getAsString())) {
                // Message with replies was deleted, Slack leaves a placeholder behind
                handleMessageDeleted(project, event, teamId, channelId,
                        message.has("ts") ? message.get("ts").getAsString() : messageTs,
                        message.has("thread_ts") ? message.get("thread_ts").getAsString() : threadTs);
            } else if (message != null) {
                String editedTs = message.has("ts") ? message.get("ts").getAsString() : messageTs;
                String editedText = message.has("text") ? message.get("text").getAsString() : text;
                String editedThreadTs = message.has("thread_ts") ? message.get("thread_ts").getAsString() : threadTs;

                SlackMessageEvent msgEvent = new SlackMessageEvent(
                        teamId, channelId, getAuthorId(message), editedTs, editedThreadTs, editedText, "message_changed", subtype);
                slackStore.slackMessageEdited(project, msgEvent);
            }
        } else if ("message_deleted".equals(subtype)) {
            // Message was deleted
            String deletedTs = event.has("deleted_ts") ? event.get("deleted_ts").getAsString() : messageTs;
            handleMessageDeleted(project, event, teamId, channelId, deletedTs, threadTs);
        } else if ("bot_message".equals(subtype)) {
            // Bot message - ignore to prevent loops
            log.debug("Ignoring bot message in channel {}", channelId);
        } else {
            if (LogUtil.rateLimitAllowLog("slack-resource-uninteresting-message-subtype")) {
                log.debug("Ignoring message subtype: {}", subtype);
            }
        }
    }

    private void handleMessageDeleted(Project project, JsonObject event, String teamId, String channelId, String deletedTs, String threadTs) {
        // The outer event does not say who wrote the message nor which thread it was in
        JsonObject previousMessage = event.has("previous_message") ? event.getAsJsonObject("previous_message") : new JsonObject();
        String deletedThreadTs = previousMessage.has("thread_ts") ? previousMessage.get("thread_ts").getAsString() : threadTs;

        SlackMessageEvent msgEvent = new SlackMessageEvent(
                teamId, channelId, getAuthorId(previousMessage), deletedTs, deletedThreadTs, null, "message_deleted", "message_deleted");
        slackStore.slackMessageDeleted(project, msgEvent);
    }

    private String getAuthorId(JsonObject message) {
        if (message.has("user")) {
            return message.get("user").getAsString();
        }
        // For bot messages, user might be in bot_id
        return message.has("bot_id") ? message.get("bot_id").getAsString() : null;
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(SlackResource.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                Multibinder.newSetBinder(binder(), Object.class, Names.named(Application.RESOURCE_NAME)).addBinding()
                        .to(SlackResource.class);
            }
        };
    }
}
