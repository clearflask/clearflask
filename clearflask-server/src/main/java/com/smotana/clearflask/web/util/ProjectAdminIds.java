// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.util;

import com.google.inject.name.Named;
import com.smotana.clearflask.util.ServerSecret;

import javax.inject.Inject;
import javax.inject.Singleton;

/** Identifies an admin to the other admins, as an account id is also the license key of that account. */
@Singleton
public class ProjectAdminIds {

    private final ServerSecret serverSecret;

    @Inject
    public ProjectAdminIds(@Named("cursor") ServerSecret serverSecret) {
        this.serverSecret = serverSecret;
    }

    public String get(String projectId, String accountId) {
        return serverSecret.mac("project-admin/" + projectId + "/" + accountId);
    }
}
