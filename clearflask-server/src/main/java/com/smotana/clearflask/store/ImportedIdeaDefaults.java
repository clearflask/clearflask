// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.Category;
import com.smotana.clearflask.api.model.IdeaStatus;
import com.smotana.clearflask.api.model.Tag;
import com.smotana.clearflask.api.model.Tagging;
import com.smotana.clearflask.store.ProjectStore.Project;

import javax.annotation.Nullable;
import java.util.Collection;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Status and tags of posts created by integrations. Settings may still refer to a status or a tag of a category that was
 * configured before or that was deleted since, a post must not be created with those.
 */
public class ImportedIdeaDefaults {

    public static Optional<String> statusId(Project project, String categoryId, @Nullable String configuredStatusId) {
        Optional<String> configuredOpt = Optional.ofNullable(Strings.emptyToNull(configuredStatusId));
        Optional<Category> categoryOpt = project.getCategory(categoryId);
        if (categoryOpt.isEmpty()) {
            return configuredOpt;
        }
        return configuredOpt
                .filter(statusId -> categoryOpt.get().getWorkflow().getStatuses().stream()
                        .map(IdeaStatus::getStatusId)
                        .anyMatch(statusId::equals))
                .or(() -> Optional.ofNullable(Strings.emptyToNull(categoryOpt.get().getWorkflow().getEntryStatus())));
    }

    public static ImmutableSet<String> tagIds(Project project, String categoryId, @Nullable Collection<String> configuredTagIds) {
        if (configuredTagIds == null) {
            return ImmutableSet.of();
        }
        Optional<Category> categoryOpt = project.getCategory(categoryId);
        if (categoryOpt.isEmpty()) {
            return ImmutableSet.copyOf(configuredTagIds);
        }
        ImmutableSet<String> categoryTagIds = categoryOpt.map(Category::getTagging)
                .map(Tagging::getTags)
                .map(Collection::stream)
                .orElseGet(Stream::empty)
                .map(Tag::getTagId)
                .collect(ImmutableSet.toImmutableSet());
        return configuredTagIds.stream()
                .filter(categoryTagIds::contains)
                .collect(ImmutableSet.toImmutableSet());
    }

    private ImportedIdeaDefaults() {
        // disable ctor
    }
}
