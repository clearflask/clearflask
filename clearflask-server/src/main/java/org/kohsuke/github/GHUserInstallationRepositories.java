// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package org.kohsuke.github;

/**
 * Repositories of an installation as seen by the authorizing user, including that user's permissions on each. The
 * library only offers {@link GHAppInstallation#listRepositories()}, which lists everything the app itself can access.
 *
 * @see <a href="https://docs.github.com/en/rest/apps/installations#list-repositories-accessible-to-the-user-access-token">GitHub docs</a>
 */
public class GHUserInstallationRepositories extends SearchResult<GHRepository> {

    private GHRepository[] repositories;

    @Override
    GHRepository[] getItems(GitHub root) {
        return repositories == null ? new GHRepository[0] : repositories;
    }

    public static PagedIterable<GHRepository> list(GitHub userClient, long installationId) {
        return new PagedSearchIterable<>(
                userClient,
                userClient.createRequest()
                        .withUrlPath("/user/installations/" + installationId + "/repositories")
                        .build(),
                GHUserInstallationRepositories.class)
                .withPageSize(100);
    }
}
