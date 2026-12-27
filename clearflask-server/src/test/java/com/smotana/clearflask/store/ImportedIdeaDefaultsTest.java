// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.gson.Gson;
import com.smotana.clearflask.api.model.Category;
import org.junit.Before;
import org.junit.Test;

import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class ImportedIdeaDefaultsTest {

    private final ProjectStore.Project project = mock(ProjectStore.Project.class);

    @Before
    public void setup() {
        when(project.getCategory("category")).thenReturn(Optional.of(new Gson().fromJson("{"
                + "\"workflow\":{\"entryStatus\":\"entry\",\"statuses\":[{\"statusId\":\"entry\"},{\"statusId\":\"other\"}]},"
                + "\"tagging\":{\"tags\":[{\"tagId\":\"tag\"}]}}", Category.class)));
    }

    @Test
    public void statusOfAnotherCategoryIsReplacedByEntryStatus() {
        assertEquals(Optional.of("other"), ImportedIdeaDefaults.statusId(project, "category", "other"));
        assertEquals(Optional.of("entry"), ImportedIdeaDefaults.statusId(project, "category", "foreign"));
        assertEquals(Optional.of("entry"), ImportedIdeaDefaults.statusId(project, "category", ""));
        assertEquals(Optional.of("entry"), ImportedIdeaDefaults.statusId(project, "category", null));
    }

    @Test
    public void tagsOfAnotherCategoryAreLeftOut() {
        assertEquals(ImmutableSet.of("tag"), ImportedIdeaDefaults.tagIds(project, "category", ImmutableList.of("tag", "foreign")));
        assertEquals(ImmutableSet.of(), ImportedIdeaDefaults.tagIds(project, "category", null));
    }
}
