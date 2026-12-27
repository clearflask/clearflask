// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.gson.Gson;
import com.smotana.clearflask.core.push.LinkedToolNotifier;
import com.smotana.clearflask.store.CommentStore.CommentAndIndexingFuture;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.SlackStore;
import com.smotana.clearflask.store.SlackStore.SlackMessageEvent;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.servlet.http.HttpServletRequest;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class SlackResourceTest {

    private static final String SECRET = "secret";
    private static final String TEAM = "T1";
    private static final String MESSAGE = "{\"type\":\"message\",\"channel\":\"C1\",\"user\":\"U1\",\"ts\":\"1.1\",\"text\":\"hi\"}";

    private final SlackStore slackStore = mock(SlackStore.class);
    private final LinkedToolNotifier notifier = mock(LinkedToolNotifier.class);
    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final SlackResource resource = new SlackResource();

    @Before
    public void setup() throws Exception {
        SlackResource.Config config = mock(SlackResource.Config.class);
        when(config.signingSecret()).thenReturn(SECRET);
        set("config", config);
        set("slackStore", slackStore);
        set("request", request);
        set("gson", new Gson());
        set("linkedToolNotifier", notifier);
    }

    @Test
    public void eventsReachAllProjectsEvenIfOneFails() throws Exception {
        Project failing = project("failing");
        Project other = project("other");
        when(slackStore.getAuthorizedProjects(TEAM)).thenReturn(ImmutableList.of(failing, other));
        when(slackStore.slackMessageCreated(eq(failing), any())).thenThrow(new IllegalStateException());

        // Slack retries on failure
        assertThrows(IllegalStateException.class, () -> send(MESSAGE));
        verify(slackStore).slackMessageCreated(eq(other), any());
    }

    @Test
    public void unknownWorkspaceIsIgnored() throws Exception {
        when(slackStore.getAuthorizedProjects(TEAM)).thenReturn(ImmutableList.of());
        send(MESSAGE);
        verify(slackStore, never()).slackMessageCreated(any(), any());
    }

    @Test
    public void editAndDeleteCarryInnerAuthorAndThread() throws Exception {
        Project project = project("p");
        when(slackStore.getAuthorizedProjects(TEAM)).thenReturn(ImmutableList.of(project));
        ArgumentCaptor<SlackMessageEvent> event = ArgumentCaptor.forClass(SlackMessageEvent.class);

        send("{\"type\":\"message\",\"subtype\":\"message_changed\",\"channel\":\"C1\",\"ts\":\"9.9\""
                + ",\"message\":{\"user\":\"UBOT\",\"ts\":\"1.1\",\"text\":\"hi\"}}");
        verify(slackStore).slackMessageEdited(eq(project), event.capture());
        assertEquals("UBOT", event.getValue().getUserId());

        send("{\"type\":\"message\",\"subtype\":\"message_deleted\",\"channel\":\"C1\",\"ts\":\"9.9\",\"deleted_ts\":\"1.2\""
                + ",\"previous_message\":{\"user\":\"U1\",\"ts\":\"1.2\",\"thread_ts\":\"1.1\"}}");
        verify(slackStore).slackMessageDeleted(eq(project), event.capture());
        assertEquals("U1", event.getValue().getUserId());
        assertEquals("1.2", event.getValue().getMessageTs());
        assertEquals("1.1", event.getValue().getThreadTs());
    }

    @Test
    public void replyNotifiesOfPostWrittenElsewhere() throws Exception {
        Project project = project("p");
        when(slackStore.getAuthorizedProjects(TEAM)).thenReturn(ImmutableList.of(project));
        for (String postId : new String[]{"slack-how-to-abc", "slack-C1-1-1"}) {
            Optional<CommentAndIndexingFuture<?>> reply = Optional.of(new CommentAndIndexingFuture<>(
                    MockModelUtil.getRandomComment().toBuilder().ideaId(postId).build(), Futures.immediateFuture(null)));
            when(slackStore.slackReplyCreated(eq(project), any())).thenReturn(reply);
            send("{\"type\":\"message\",\"channel\":\"C1\",\"user\":\"U1\",\"ts\":\"1.2\",\"thread_ts\":\"1.1\",\"text\":\"hi\"}");
            verify(notifier).onCommentEvent(project, reply, postId.equals("slack-C1-1-1"));
        }
    }

    @Test
    public void deletedMessageWithRepliesIsDeleted() throws Exception {
        Project project = project("p");
        when(slackStore.getAuthorizedProjects(TEAM)).thenReturn(ImmutableList.of(project));
        ArgumentCaptor<SlackMessageEvent> event = ArgumentCaptor.forClass(SlackMessageEvent.class);

        send("{\"type\":\"message\",\"subtype\":\"message_changed\",\"channel\":\"C1\",\"ts\":\"9.9\""
                + ",\"message\":{\"subtype\":\"tombstone\",\"user\":\"USLACKBOT\",\"ts\":\"1.1\",\"thread_ts\":\"1.1\",\"text\":\"This message was deleted.\"}"
                + ",\"previous_message\":{\"user\":\"U1\",\"ts\":\"1.1\",\"thread_ts\":\"1.1\"}}");
        verify(slackStore, never()).slackMessageEdited(any(), any());
        verify(slackStore).slackMessageDeleted(eq(project), event.capture());
        assertEquals("U1", event.getValue().getUserId());
        assertEquals("1.1", event.getValue().getMessageTs());
    }

    @Test
    public void messagesWithFilesAndBroadcastRepliesAreImported() throws Exception {
        Project project = project("p");
        when(slackStore.getAuthorizedProjects(TEAM)).thenReturn(ImmutableList.of(project));
        ArgumentCaptor<SlackMessageEvent> event = ArgumentCaptor.forClass(SlackMessageEvent.class);

        send("{\"type\":\"message\",\"subtype\":\"file_share\",\"channel\":\"C1\",\"user\":\"U1\",\"ts\":\"1.1\",\"text\":\"broken\",\"files\":[{}]}");
        verify(slackStore).slackMessageCreated(eq(project), event.capture());
        assertEquals("broken", event.getValue().getText());
        assertEquals(TEAM, event.getValue().getTeamId());

        send("{\"type\":\"message\",\"subtype\":\"file_share\",\"channel\":\"C1\",\"user\":\"U1\",\"ts\":\"1.2\",\"text\":\"\",\"files\":[{}]}");
        verify(slackStore, times(1)).slackMessageCreated(any(), any());

        send("{\"type\":\"message\",\"subtype\":\"thread_broadcast\",\"channel\":\"C1\",\"user\":\"U1\",\"ts\":\"1.3\",\"thread_ts\":\"1.1\",\"text\":\"me too\"}");
        send("{\"type\":\"message\",\"subtype\":\"file_share\",\"channel\":\"C1\",\"user\":\"U1\",\"ts\":\"1.4\",\"thread_ts\":\"1.1\",\"text\":\"same\"}");
        verify(slackStore, times(2)).slackReplyCreated(eq(project), any());
    }

    private Project project(String projectId) {
        Project project = mock(Project.class);
        when(project.getProjectId()).thenReturn(projectId);
        return project;
    }

    private void send(String event) throws Exception {
        String payload = "{\"type\":\"event_callback\",\"team_id\":\"" + TEAM + "\",\"event\":" + event + "}";
        String timestamp = String.valueOf(Instant.now().getEpochSecond());
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        StringBuilder signature = new StringBuilder("v0=");
        for (byte b : mac.doFinal(("v0:" + timestamp + ":" + payload).getBytes(StandardCharsets.UTF_8))) {
            signature.append(String.format("%02x", b));
        }
        when(request.getHeader(anyString())).thenReturn(null);
        when(request.getHeader("X-Slack-Signature")).thenReturn(signature.toString());
        when(request.getHeader("X-Slack-Request-Timestamp")).thenReturn(timestamp);
        assertEquals(200, resource.webhookEvents(payload).getStatus());
    }

    private void set(String fieldName, Object value) throws Exception {
        Field field = SlackResource.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
