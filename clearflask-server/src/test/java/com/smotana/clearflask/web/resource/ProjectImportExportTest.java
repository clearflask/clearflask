// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.smotana.clearflask.api.model.Category;
import com.smotana.clearflask.api.model.Workflow;
import com.smotana.clearflask.api.model.Tagging;
import com.smotana.clearflask.api.model.Tag;
import com.smotana.clearflask.api.model.IdeaVisibility;
import com.smotana.clearflask.api.model.IdeaStatus;
import com.smotana.clearflask.api.model.ImportResponse;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.util.DateUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.filter.ApiExceptionMapperFilter;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.security.Sanitizer;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.junit.Before;
import org.junit.Test;

import javax.annotation.security.RolesAllowed;
import javax.servlet.http.HttpServletRequest;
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
import java.util.stream.Collectors;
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
    private final ProjectStore.Project project = mock(ProjectStore.Project.class);
    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final ContentStore contentStore = mock(ContentStore.class);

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
            ProjectStore.Project project = PROJECT_ID.equals(projectId) ? this.project : mock(ProjectStore.Project.class);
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
        resource.request = request;
        inject(resource, "contentStore", contentStore);
        inject(resource, "dateUtil", new DateUtil() {
        });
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
        ByteArrayOutputStream incomplete = new ByteArrayOutputStream();
        assertThrows(IOException.class, () -> slow.write(incomplete));
        // Must not open as an archive with some of the data missing
        assertFalse(new String(incomplete.toByteArray(), StandardCharsets.ISO_8859_1).contains("PK\005\006"));
        verify(request).setAttribute(ApiExceptionMapperFilter.ABORT_RESPONSE_ATTRIBUTE, true);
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
    public void exportsImagesAndAllFields() throws Exception {
        String url = "https://upload/a.jpeg";
        ContentStore.ContentUrl contentUrl = new ContentStore.ContentUrl(url, "key", "a.jpeg", null, PROJECT_ID, "user", ContentStore.ContentType.JPEG);
        when(contentStore.parseContentUrl(any())).thenReturn(Optional.empty());
        when(contentStore.parseContentUrl(url)).thenReturn(Optional.of(contentUrl));
        when(contentStore.read(contentUrl)).thenReturn(Optional.of(new ByteArrayInputStream("image".getBytes(StandardCharsets.UTF_8))));
        Field field = Sanitizer.class.getDeclaredField("contentStore");
        field.setAccessible(true);
        field.set(resource.sanitizer, contentStore);
        doAnswer(call -> {
            call.<Consumer<IdeaModel>>getArgument(1).accept(IdeaModel.builder()
                    .projectId(PROJECT_ID)
                    .ideaId("idea")
                    .authorUserId("author")
                    .created(Instant.EPOCH)
                    .title("P\u0159\u00edli\u0161")
                    .description("<img src=\"" + url + "?signature\"><img src=\"https://other/b.png\">")
                    .categoryId("category")
                    .tagIds(ImmutableSet.of())
                    .linkedToPostIds(ImmutableSet.of("linked"))
                    .linkedFromPostIds(ImmutableSet.of())
                    .mergedPostIds(ImmutableSet.of())
                    .mergedToPostId("merged")
                    .adminNotes("notes")
                    .coverImg(url)
                    .visibility(IdeaVisibility.PRIVATE)
                    .build());
            return null;
        }).when(ideaStore).exportAllForProject(anyString(), any());

        StreamingOutput output = resource.projectExportAdmin(PROJECT_ID, true, false, false);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        output.write(out);
        CSVRecord record = export(stream -> stream.write(out.toByteArray()));
        assertEquals("P\u0159\u00edli\u0161", record.get("title"));
        assertEquals("<img src=\"images/user/a.jpeg\"><img src=\"https://other/b.png\">", record.get("description"));
        assertEquals("merged", record.get("mergedToPostId"));
        assertEquals("Private", record.get("visibility"));
        assertEquals("notes", record.get("adminNotes"));
        assertEquals("linked", record.get("linkedToPostIds"));
        assertTrue(record.get("coverImg").endsWith("/a.jpeg"));

        ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(out.toByteArray()));
        zip.getNextEntry();
        assertEquals(record.get("coverImg"), zip.getNextEntry().getName());
        assertEquals("image", new String(zip.readAllBytes(), StandardCharsets.UTF_8));
        assertNull(zip.getNextEntry());
    }

    @Test
    public void unreadableImagesDoNotFailExport() throws Exception {
        ContentStore.ContentUrl tooLong = contentUrl("user", "a".repeat(300) + ".jpeg");
        ContentStore.ContentUrl traversal = contentUrl("..", "a.jpeg");
        ContentStore.ContentUrl failing = contentUrl("user", "failing.jpeg");
        ContentStore.ContentUrl missing = contentUrl("user", "missing.jpeg");
        ContentStore.ContentUrl existing = contentUrl("user", "existing.jpeg");
        List<ContentStore.ContentUrl> contentUrls = List.of(tooLong, traversal, failing, missing, existing);
        for (ContentStore.ContentUrl contentUrl : contentUrls) {
            when(contentStore.parseContentUrl(contentUrl.getUrl())).thenReturn(Optional.of(contentUrl));
        }
        when(contentStore.read(any())).thenThrow(new RuntimeException("Must not be read"));
        doThrow(new RuntimeException("Unavailable")).when(contentStore).read(failing);
        doReturn(Optional.empty()).when(contentStore).read(missing);
        doReturn(Optional.of(new ByteArrayInputStream("image".getBytes(StandardCharsets.UTF_8)))).when(contentStore).read(existing);
        Field field = Sanitizer.class.getDeclaredField("contentStore");
        field.setAccessible(true);
        field.set(resource.sanitizer, contentStore);
        doAnswer(call -> {
            call.<Consumer<IdeaModel>>getArgument(1).accept(IdeaModel.builder()
                    .projectId(PROJECT_ID)
                    .ideaId("idea")
                    .authorUserId("author")
                    .created(Instant.EPOCH)
                    .title("title")
                    .description(contentUrls.stream().map(url -> "<img src=\"" + url.getUrl() + "\">").collect(Collectors.joining()))
                    .categoryId("category")
                    .tagIds(ImmutableSet.of())
                    .linkedToPostIds(ImmutableSet.of())
                    .linkedFromPostIds(ImmutableSet.of())
                    .mergedPostIds(ImmutableSet.of())
                    .build());
            return null;
        }).when(ideaStore).exportAllForProject(anyString(), any());

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        resource.projectExportAdmin(PROJECT_ID, true, false, false).write(out);
        String description = export(stream -> stream.write(out.toByteArray())).get("description");
        assertTrue(description, description.contains(tooLong.getUrl()));
        assertTrue(description, description.contains(traversal.getUrl()));
        assertTrue(description, description.contains("\"images/user/existing.jpeg\""));

        ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(out.toByteArray()));
        zip.getNextEntry();
        assertEquals("images/user/existing.jpeg", zip.getNextEntry().getName());
        assertEquals("images-not-exported.txt", zip.getNextEntry().getName());
        String notExported = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(notExported, notExported.endsWith(":\nimages/user/failing.jpeg\n"));
        assertNull(zip.getNextEntry());
        verify(request, never()).setAttribute(eq(ApiExceptionMapperFilter.ABORT_RESPONSE_ATTRIBUTE), any());
    }

    private static ContentStore.ContentUrl contentUrl(String userId, String fileName) {
        String key = "img/ugc/" + PROJECT_ID + "/" + userId + "/" + fileName;
        return new ContentStore.ContentUrl("https://upload/" + key, key, fileName, null, PROJECT_ID, userId, ContentStore.ContentType.JPEG);
    }

    @Test
    public void importResolvesStatusesTagsAndDates() {
        category = category.toBuilder()
                .workflow(new Workflow("entry", ImmutableList.of(
                        status("entry", "New"), status("done", "Done"), status("dup1", "Twice"), status("dup2", "Twice"))))
                .tagging(new Tagging(ImmutableList.of(tag("bug", "Bug"), tag("idea", "Idea"), tag("t1", "Same"), tag("t2", "Same")), ImmutableList.of()))
                .build();
        when(project.getCategory(category.getCategoryId())).thenReturn(Optional.of(category));
        when(project.getEntryStatusId(category.getCategoryId())).thenReturn(Optional.of("entry"));

        String rows = "\uFEFFFirst,,\"[bug, idea]\",,,2020-01-02T03:04:05Z\n"
                + "Second,Done,,\"Bug, Idea\",5,\n"
                + "Third,,[],,,2020-01-02\n";
        ImportResponse response = importMapped(rows);
        assertNull(response.getUserFacingMessage(), response.getIsError());
        List<IdeaModel> ideas = importedIdeas();
        assertEquals("First", ideas.get(0).getTitle());
        assertEquals("entry", ideas.get(0).getStatusId());
        assertEquals(ImmutableSet.of("bug", "idea"), ideas.get(0).getTagIds());
        assertEquals(Instant.parse("2020-01-02T03:04:05Z"), ideas.get(0).getCreated());
        assertEquals("done", ideas.get(1).getStatusId());
        assertEquals(ImmutableSet.of("bug", "idea"), ideas.get(1).getTagIds());
        assertEquals(ImmutableSet.of(), ideas.get(2).getTagIds());

        for (String ambiguous : new String[]{"Post,Twice,,,,\n", "Post,,,Same,,\n"}) {
            ApiException ex = assertThrows(ApiException.class, () -> importMapped(ambiguous));
            assertTrue(ex.getUserFacingMessageOpt().get(), ex.getUserFacingMessageOpt().get().contains("more than once"));
        }
        assertThrows(ApiException.class, () -> importMapped("Post,,,,many,\n"));
    }

    private ImportResponse importMapped(String csv) {
        return resource.projectImportPostAdmin(PROJECT_ID, category.getCategoryId(), "author", 0L,
                new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8)),
                false, null, null, 1L, 2L, 3L, 4L, 5L, 0L);
    }

    private static IdeaStatus status(String statusId, String name) {
        return new IdeaStatus(statusId, name, null, "#bbddaa", false, false, false, false, false, false);
    }

    private static Tag tag(String tagId, String name) {
        return Tag.builder().tagId(tagId).name(name).build();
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
        String csv = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
        assertEquals('\uFEFF', csv.charAt(0));
        return CSVParser.parse(csv.substring(1), CSVFormat.DEFAULT.withFirstRecordAsHeader())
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
