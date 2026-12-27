// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.smotana.clearflask.api.model.Category;
import com.smotana.clearflask.api.model.ImportResponse;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.security.Sanitizer;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.junit.Before;
import org.junit.Test;

import javax.annotation.security.RolesAllowed;
import javax.servlet.http.HttpServletResponse;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.StreamingOutput;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.zip.ZipInputStream;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class ProjectImportExportTest {

    private static final String PROJECT_ID = "project";
    private static final String OTHER_PROJECT_ID = "otherProject";

    private ProjectResource resource;
    private IdeaStore ideaStore;
    private UserStore userStore;
    private ProjectResource.Config config;
    private Category category;

    @Before
    public void setup() throws Exception {
        resource = new ProjectResource();
        ideaStore = mock(IdeaStore.class);
        userStore = mock(UserStore.class);
        config = mock(ProjectResource.Config.class);
        when(config.importRateLimitPerSecond()).thenReturn(1_000_000d);
        when(config.exportRateLimitPerSecond()).thenReturn(1_000_000d);
        when(config.importMaxBytes()).thenReturn(1_000L);
        when(config.importMaxCells()).thenReturn(100L);
        when(config.importMaxRows()).thenReturn(3);
        when(config.importMaxConcurrent()).thenReturn(3);
        when(config.exportMaxConcurrent()).thenReturn(3);
        when(config.importMaxClientWait()).thenReturn(Duration.ofMinutes(1));
        when(config.exportMaxClientWait()).thenReturn(Duration.ofMinutes(1));

        category = ModelUtil.createEmptyConfig(PROJECT_ID).getConfig().getContent().getCategories().get(0);
        ProjectStore projectStore = mock(ProjectStore.class);
        for (String projectId : new String[]{PROJECT_ID, OTHER_PROJECT_ID}) {
            ProjectStore.Project project = mock(ProjectStore.Project.class);
            when(project.getAccountId()).thenReturn("owner");
            when(project.isAdmin("owner")).thenReturn(true);
            when(project.isAdmin("teammate")).thenReturn(true);
            when(project.getCategory(category.getCategoryId())).thenReturn(Optional.of(category));
            when(projectStore.getProject(eq(projectId), anyBoolean())).thenReturn(Optional.of(project));
        }
        UserStore.UserModel author = mock(UserStore.UserModel.class);
        when(author.getUserId()).thenReturn("author");
        when(userStore.getUser(anyString(), eq("author"))).thenReturn(Optional.of(author));
        when(ideaStore.genIdeaId(anyString())).thenReturn("idea");
        when(ideaStore.createIdeas(anyString(), any())).thenReturn(Futures.immediateFuture(ImmutableList.of()));

        Sanitizer sanitizer = mock(Sanitizer.class, CALLS_REAL_METHODS);
        doAnswer(call -> call.getArgument(0)).when(sanitizer).richHtml(any(), any(), any(), any(), anyBoolean());
        doAnswer(call -> call.getArgument(0)).when(sanitizer).richHtmlToStore(any(), any(), any(), any(), anyBoolean());
        resource.sanitizer = sanitizer;
        inject(resource, "response", mock(HttpServletResponse.class));
        inject(resource, "config", config);
        inject(resource, "ideaStore", ideaStore);
        inject(resource, "userStore", userStore);
        inject(resource, "projectStore", projectStore);
    }

    @Test
    public void importsPosts() {
        ImportResponse response = importCsv("First,<b>desc</b>\n'=Second,'=desc\n'Third',\n");
        assertNull(response.getIsError());
        List<IdeaModel> ideas = importedIdeas();
        assertEquals(3, ideas.size());
        assertEquals("First", ideas.get(0).getTitle());
        assertEquals("=Second", ideas.get(1).getTitle());
        assertEquals("'Third'", ideas.get(2).getTitle());
    }

    @Test
    public void importedImagesAreNotSigned() throws Exception {
        doReturn("signed").when(resource.sanitizer).richHtml(any(), any(), any(), any(), anyBoolean());
        doReturn("unsigned").when(resource.sanitizer).richHtmlToStore(any(), any(), any(), any(), anyBoolean());

        assertNull(importCsv("First,<img src='https://upload/a.jpeg'>\n").getIsError());
        assertEquals("unsigned", importedIdeas().get(0).getDescriptionAsUnsafeHtml());
    }

    @Test
    public void rejectsWithoutImportingAnything() {
        assertRejected(Response.Status.REQUEST_ENTITY_TOO_LARGE, "a,b\n".repeat(2) + "\"" + "x".repeat(2_000), "too large");
        assertRejected(Response.Status.REQUEST_ENTITY_TOO_LARGE, "a" + ",".repeat(200), "columns");
        assertRejected(Response.Status.BAD_REQUEST, "a,b\n".repeat(4), "at most 3 rows");
        assertRejected(Response.Status.BAD_REQUEST, "a,b\n" + "x".repeat(101) + ",b", "Row 2: Title is too long");
        when(config.importMaxBytes()).thenReturn(20_000L);
        assertRejected(Response.Status.BAD_REQUEST, "a," + "x".repeat(10_001), "Row 1: Content is too long");

        // Failures must not leave the account locked out
        assertNull(importCsv("a,b").getIsError());
    }

    @Test
    public void allowsOneImportAtATimePerAccount() {
        AtomicInteger rejected = new AtomicInteger();
        InputStream body = new InputStream() {
            private boolean done;

            @Override
            public int read() {
                if (done) {
                    return -1;
                }
                done = true;
                try {
                    importCsv(OTHER_PROJECT_ID, new ByteArrayInputStream("b,b".getBytes(StandardCharsets.UTF_8)));
                } catch (ApiException ex) {
                    assertEquals(Response.Status.TOO_MANY_REQUESTS, ex.getStatus());
                    rejected.incrementAndGet();
                }
                return 'a';
            }
        };
        importCsv(PROJECT_ID, body);
        assertEquals(1, rejected.get());
    }

    @Test
    public void slowClientsReleaseTheirSlot() throws Exception {
        when(config.importMaxClientWait()).thenReturn(Duration.ofNanos(1));
        assertRejected(Response.Status.BAD_REQUEST, "a,b", "too long");
        when(config.importMaxClientWait()).thenReturn(Duration.ofMinutes(1));
        assertNull(importCsv("a,b").getIsError());

        when(config.exportMaxClientWait()).thenReturn(Duration.ofNanos(1));
        StreamingOutput slow = resource.projectExportAdmin(PROJECT_ID, true, false, false);
        assertThrows(IOException.class, () -> slow.write(new ByteArrayOutputStream()));
        when(config.exportMaxClientWait()).thenReturn(Duration.ofMinutes(1));
        write(resource.projectExportAdmin(PROJECT_ID, true, false, false));
    }

    @Test
    public void importRequiresActiveSubscriptionButExportDoesNot() {
        assertArrayEquals(new String[]{Role.PROJECT_ADMIN_ACTIVE}, rolesOf("projectImportPostAdmin"));
        assertArrayEquals(new String[]{Role.PROJECT_ADMIN}, rolesOf("projectExportAdmin"));
    }

    @Test
    public void exportEscapesFormulas() throws Exception {
        doAnswer(call -> {
            call.<Consumer<IdeaModel>>getArgument(1).accept(IdeaModel.builder()
                    .projectId(PROJECT_ID)
                    .ideaId("idea")
                    .authorUserId("author")
                    .created(Instant.EPOCH)
                    .title("=HYPERLINK(\"https://example.com\")")
                    .categoryId("category")
                    .tagIds(ImmutableSet.of())
                    .linkedToPostIds(ImmutableSet.of())
                    .linkedFromPostIds(ImmutableSet.of())
                    .mergedPostIds(ImmutableSet.of())
                    .voteValue(-5L)
                    .expressions(ImmutableMap.of("=1", 1L))
                    .build());
            return null;
        }).when(ideaStore).exportAllForProject(anyString(), any());

        CSVRecord record = export(resource.projectExportAdmin(PROJECT_ID, true, false, false));
        assertEquals("'=HYPERLINK(\"https://example.com\")", record.get("title"));
        assertEquals("-5", record.get("voteValue"));
        assertTrue(record.get("expressions").startsWith("'="));
    }

    @Test
    public void exportEscapesUserFormulas() throws Exception {
        UserStore.UserModel user = mock(UserStore.UserModel.class);
        when(user.getName()).thenReturn("=name");
        when(user.getEmail()).thenReturn("+user@example.com");
        when(user.getSsoGuid()).thenReturn("@guid");
        when(user.getBalance()).thenReturn(-3L);
        doAnswer(call -> {
            call.<Consumer<UserStore.UserModel>>getArgument(1).accept(user);
            return null;
        }).when(userStore).exportAllForProject(anyString(), any());

        CSVRecord record = export(resource.projectExportAdmin(PROJECT_ID, false, true, false));
        assertEquals("'=name", record.get("name"));
        assertEquals("'+user@example.com", record.get("email"));
        assertEquals("'@guid", record.get("ssoGuid"));
        assertEquals("-3", record.get("balance"));
    }

    @Test
    public void exportOmitsAccountIds() throws Exception {
        AccountStore accountStore = mock(AccountStore.class);
        inject(resource, "accountStore", accountStore);
        when(accountStore.getAccount("untracked", true)).thenReturn(Optional.of(mock(AccountStore.Account.class)));
        UserStore.UserModel removed = user("removed", false);
        when(removed.getFormerAccountId()).thenReturn("removed");
        UserStore.UserModel untracked = user("untracked", false);
        when(untracked.getFormerModGuid()).thenReturn("untracked");
        UserStore.UserModel ssoMod = user("sso-mod", true);
        when(ssoMod.getFormerModGuid()).thenReturn("sso-mod");
        List<UserStore.UserModel> users = List.of(user("owner", true), user("teammate", true), removed, untracked,
                ssoMod, user("sso", false), user(null, false));
        doAnswer(call -> {
            users.forEach(call.<Consumer<UserStore.UserModel>>getArgument(1));
            return null;
        }).when(userStore).exportAllForProject(anyString(), any());

        assertEquals(List.of("", "", "", "", "sso-mod", "sso", ""), exportAll(resource.projectExportAdmin(PROJECT_ID, false, true, false)).stream()
                .map(record -> record.get("ssoGuid"))
                .collect(java.util.stream.Collectors.toList()));
        verify(accountStore, never()).getAccount(eq("sso"), anyBoolean());
    }

    private UserStore.UserModel user(String ssoGuid, boolean isMod) {
        UserStore.UserModel user = mock(UserStore.UserModel.class);
        when(user.getSsoGuid()).thenReturn(ssoGuid);
        when(user.getIsMod()).thenReturn(isMod);
        return user;
    }

    @Test
    public void allowsOneExportAtATimePerAccount() throws Exception {
        AtomicInteger rejected = new AtomicInteger();
        StreamingOutput prepared = resource.projectExportAdmin(OTHER_PROJECT_ID, true, false, false);
        doAnswer(call -> {
            for (Runnable attempt : new Runnable[]{
                    () -> resource.projectExportAdmin(OTHER_PROJECT_ID, true, false, false),
                    () -> write(prepared)}) {
                ApiException ex = assertThrows(ApiException.class, attempt::run);
                assertEquals(Response.Status.TOO_MANY_REQUESTS, ex.getStatus());
                rejected.incrementAndGet();
            }
            throw new IllegalStateException("interrupted");
        }).doNothing().when(ideaStore).exportAllForProject(anyString(), any());

        assertThrows(IllegalStateException.class, () -> write(resource.projectExportAdmin(PROJECT_ID, true, false, false)));
        assertEquals(2, rejected.get());

        // Released after a failure
        write(prepared);
    }

    private void write(StreamingOutput output) {
        try {
            output.write(new ByteArrayOutputStream());
        } catch (IOException ex) {
            throw new RuntimeException(ex);
        }
    }

    private CSVRecord export(StreamingOutput output) throws Exception {
        return exportAll(output).get(0);
    }

    private List<CSVRecord> exportAll(StreamingOutput output) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        output.write(out);
        ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(out.toByteArray()));
        zip.getNextEntry();
        return CSVParser.parse(new String(zip.readAllBytes(), StandardCharsets.UTF_8), CSVFormat.DEFAULT.withFirstRecordAsHeader())
                .getRecords();
    }

    private String[] rolesOf(String methodName) {
        return Arrays.stream(ProjectResource.class.getDeclaredMethods())
                .filter(method -> methodName.equals(method.getName()) && method.isAnnotationPresent(RolesAllowed.class))
                .findAny().orElseThrow()
                .getAnnotation(RolesAllowed.class).value();
    }

    @SuppressWarnings("unchecked")
    private List<IdeaModel> importedIdeas() {
        org.mockito.ArgumentCaptor<Iterable<IdeaModel>> captor = org.mockito.ArgumentCaptor.forClass(Iterable.class);
        verify(ideaStore).createIdeas(eq(PROJECT_ID), captor.capture());
        return ImmutableList.copyOf(captor.getValue());
    }

    private void assertRejected(Response.Status status, String csv, String message) {
        ApiException ex = assertThrows(ApiException.class, () -> importCsv(csv));
        assertEquals(status, ex.getStatus());
        assertTrue(ex.getMessage(), ex.getUserFacingMessageOpt().orElse("").contains(message));
        verify(ideaStore, never()).createIdeas(anyString(), any());
    }

    private ImportResponse importCsv(String csv) {
        return importCsv(PROJECT_ID, new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)));
    }

    private ImportResponse importCsv(String projectId, InputStream body) {
        return resource.projectImportPostAdmin(projectId, category.getCategoryId(), "author", 0L, body,
                false, 1L, null, null, null, null, null, null, null);
    }
}
