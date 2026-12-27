// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.gson.Gson;
import com.smotana.clearflask.api.model.Config;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.Page;
import com.smotana.clearflask.api.model.Template;
import com.smotana.clearflask.api.model.TemplatePageFooters;
import com.smotana.clearflask.api.model.TemplatePages;
import com.smotana.clearflask.api.model.VersionedConfig;
import com.smotana.clearflask.api.model.VersionedConfigAdmin;
import com.smotana.clearflask.core.push.provider.BrowserPushService;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.util.GsonProvider;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.security.Sanitizer;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Uploaded images in the config are stored with a link that is expired or not signed, it has to be renewed on every read.
 */
public class ProjectConfigImagesTest {

    private static final ConfigAdmin EMPTY = ModelUtil.createEmptyConfig("project").getConfig();
    private static final String PROJECT_ID = EMPTY.getProjectId();

    @Test
    public void imagesAreSignedOnRead() throws Exception {
        assertSignedOnRead(
                config("https://upload/a.png", "stored", template("stored", "stored")),
                config("https://upload/a.png?signed", "signed", template("signed", "signed")));
    }

    @Test
    public void otherImagesAreUnchangedOnRead() throws Exception {
        ConfigAdmin external = config("https://example.com/a.png", "external", template("external", null));
        assertSignedOnRead(external, external);
        ConfigAdmin unset = config(null, null, null);
        assertSignedOnRead(unset, unset);
        ConfigAdmin emptyTemplate = config("", "", Template.builder()
                .pages(ImmutableList.of()).pageFooters(ImmutableList.of()).build());
        assertSignedOnRead(emptyTemplate, emptyTemplate);
    }

    private void assertSignedOnRead(ConfigAdmin configAdmin, ConfigAdmin expected) throws Exception {
        Gson gson = new GsonProvider().get();
        VersionedConfig versionedConfig = new VersionedConfig(toConfig(gson, configAdmin), "version");

        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getProjectId()).thenReturn(configAdmin.getProjectId());
        when(project.getVersionedConfigAdmin()).thenReturn(new VersionedConfigAdmin(configAdmin, "version"));
        when(project.getVersionedConfig()).thenReturn(versionedConfig);
        ProjectStore projectStore = mock(ProjectStore.class);
        when(projectStore.getProject(any(), anyBoolean())).thenReturn(Optional.of(project));
        when(projectStore.getProjectBySlug(any(), anyBoolean())).thenReturn(Optional.of(project));
        Sanitizer sanitizer = mock(Sanitizer.class);
        when(sanitizer.signImages(eq(PROJECT_ID), any())).thenAnswer(i ->
                "stored".equals(i.getArgument(1)) ? "signed" : i.getArgument(1));
        when(sanitizer.signImageUrl(eq(PROJECT_ID), any())).thenAnswer(i ->
                "https://upload/a.png".equals(i.getArgument(1)) ? "https://upload/a.png?signed" : i.getArgument(1));

        ProjectResource resource = new ProjectResource();
        set(resource, ProjectResource.class, "projectStore", projectStore);
        set(resource, AbstractResource.class, "sanitizer", sanitizer);
        BrowserPushService browserPushService = mock(BrowserPushService.class);
        when(browserPushService.getPublicKey()).thenReturn(Optional.of("push-key"));
        set(resource, ProjectResource.class, "browserPushService", browserPushService);

        assertEquals(new VersionedConfigAdmin(expected, "version"), resource.configGetAdmin(PROJECT_ID));
        assertEquals(toConfig(gson, expected), resource.configBindSlug("slug").getConfig().getConfig());
        assertEquals("push-key", resource.configBindSlug("slug").getBrowserPushPublicKey());
    }

    private static Config toConfig(Gson gson, ConfigAdmin configAdmin) {
        return gson.fromJson(gson.toJson(configAdmin), Config.class);
    }

    private static ConfigAdmin config(String logoUrl, String description, Template templates) {
        return EMPTY.toBuilder()
                .logoUrl(logoUrl)
                .layout(EMPTY.getLayout().toBuilder()
                        .pages(ImmutableList.of(page("a", description), page("b", null)))
                        .build())
                .style(EMPTY.getStyle().toBuilder()
                        .templates(templates)
                        .build())
                .build();
    }

    private static Template template(String html, String pageHtml) {
        return Template.builder()
                .header(html)
                .menu(html)
                .footer(html)
                .pages(ImmutableList.of(new TemplatePages("a", pageHtml)))
                .pageFooters(ImmutableList.of(new TemplatePageFooters("a", pageHtml)))
                .build();
    }

    private static Page page(String id, String description) {
        return Page.builder().pageId(id).name(id).slug(id).description(description).panels(ImmutableList.of()).build();
    }

    private static void set(Object target, Class<?> clazz, String name, Object value) throws Exception {
        Field field = clazz.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
