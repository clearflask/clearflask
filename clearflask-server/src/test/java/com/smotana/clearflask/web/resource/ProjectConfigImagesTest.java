// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.gson.Gson;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.Page;
import com.smotana.clearflask.api.model.VersionedConfig;
import com.smotana.clearflask.api.model.VersionedConfigAdmin;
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
 * Uploaded images in page descriptions are stored with an expiring link, it has to be renewed whenever the config is read.
 */
public class ProjectConfigImagesTest {

    @Test
    public void pageDescriptionImagesAreSignedOnRead() throws Exception {
        VersionedConfigAdmin empty = ModelUtil.createEmptyConfig("project");
        ConfigAdmin configAdmin = empty.getConfig().toBuilder()
                .layout(empty.getConfig().getLayout().toBuilder()
                        .pages(ImmutableList.of(page("a", "stored"), page("b", null)))
                        .build())
                .build();
        Gson gson = new GsonProvider().get();
        VersionedConfig versionedConfig = new VersionedConfig(
                gson.fromJson(gson.toJson(configAdmin), com.smotana.clearflask.api.model.Config.class), "version");

        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getProjectId()).thenReturn(configAdmin.getProjectId());
        when(project.getVersionedConfigAdmin()).thenReturn(new VersionedConfigAdmin(configAdmin, "version"));
        when(project.getVersionedConfig()).thenReturn(versionedConfig);
        ProjectStore projectStore = mock(ProjectStore.class);
        when(projectStore.getProject(any(), anyBoolean())).thenReturn(Optional.of(project));
        when(projectStore.getProjectBySlug(any(), anyBoolean())).thenReturn(Optional.of(project));
        Sanitizer sanitizer = mock(Sanitizer.class);
        when(sanitizer.signImages(eq(configAdmin.getProjectId()), eq("stored"))).thenReturn("signed");

        ProjectResource resource = new ProjectResource();
        set(resource, ProjectResource.class, "projectStore", projectStore);
        set(resource, AbstractResource.class, "sanitizer", sanitizer);

        ConfigAdmin expected = configAdmin.toBuilder()
                .layout(configAdmin.getLayout().toBuilder()
                        .pages(ImmutableList.of(page("a", "signed"), page("b", null)))
                        .build())
                .build();
        assertEquals(new VersionedConfigAdmin(expected, "version"), resource.configGetAdmin(configAdmin.getProjectId()));
        assertEquals(expected.getLayout(), resource.configBindSlug("slug").getConfig().getConfig().getLayout());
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
