// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.gson.Gson;
import com.smotana.clearflask.api.model.Slack;
import com.smotana.clearflask.store.ProjectStore;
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
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class SlackResourceTest {

    private static final String SECRET = "secret";
    private static final String TEAM = "T1";

    private final SlackStore slackStore = mock(SlackStore.class);
    private final ProjectStore projectStore = mock(ProjectStore.class);
    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final SlackResource resource = new SlackResource();

    @Before
    public void setup() throws Exception {
        SlackResource.Config config = mock(SlackResource.Config.class);
        when(config.signingSecret()).thenReturn(SECRET);
        set("config", config);
        set("slackStore", slackStore);
        set("projectStore", projectStore);
        set("request", request);
        set("gson", new Gson());
        when(slackStore.getProjectIdByTeamId(TEAM)).thenReturn(Optional.empty());
    }

    @Test
    public void eventsAreOnlyRoutedToAuthorizedProject() throws Exception {
        Project unauthorized = project("unauthorized");
        Project authorized = project("authorized");
        when(slackStore.isAuthorizedForTeam(authorized, TEAM)).thenReturn(true);
        doAnswer(invocation -> {
            Consumer<Project> consumer = invocation.getArgument(0);
            consumer.accept(unauthorized);
            consumer.accept(authorized);
            return null;
        }).when(projectStore).listAllProjects(any());

        // A mapping to a project that is not authorized is replaced
        when(slackStore.getProjectIdByTeamId(TEAM)).thenReturn(Optional.of("unauthorized"));
        send("{\"type\":\"message\",\"channel\":\"C1\",\"user\":\"U1\",\"ts\":\"1.1\",\"text\":\"hi\"}");
        verify(slackStore).storeTeamMapping(authorized, TEAM);
        verify(slackStore).slackMessageCreated(eq(authorized), any());
        verify(slackStore, never()).slackMessageCreated(eq(unauthorized), any());
    }

    @Test
    public void projectsAreNotScannedForEveryUnknownEvent() throws Exception {
        String event = "{\"type\":\"message\",\"channel\":\"C1\",\"user\":\"U1\",\"ts\":\"1.1\",\"text\":\"hi\"}";
        send(event);
        send(event);
        verify(projectStore, times(1)).listAllProjects(any());
        verify(slackStore, never()).slackMessageCreated(any(), any());
    }

    @Test
    public void editAndDeleteCarryInnerAuthorAndThread() throws Exception {
        Project project = project("p");
        when(slackStore.getProjectIdByTeamId(TEAM)).thenReturn(Optional.of("p"));
        when(slackStore.isAuthorizedForTeam(project, TEAM)).thenReturn(true);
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

    private Project project(String projectId) {
        Project project = mock(Project.class, RETURNS_DEEP_STUBS);
        when(project.getProjectId()).thenReturn(projectId);
        when(project.getVersionedConfigAdmin().getConfig().getSlack())
                .thenReturn(Slack.builder().teamId(TEAM).botUserId("UBOT").build());
        when(projectStore.getProject(eq(projectId), anyBoolean())).thenReturn(Optional.of(project));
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
