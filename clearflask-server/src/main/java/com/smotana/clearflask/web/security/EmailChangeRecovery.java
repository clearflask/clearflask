// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.smotana.clearflask.store.TokenVerifyStore;

import java.time.Duration;
import java.util.Optional;

/**
 * Single-use login token sent to the previous address when a portal user's email changes. It travels as a regular auth
 * token, but outlives the email and password changes that invalidate those.
 */
public class EmailChangeRecovery {

    private static final String PREFIX = "emailchange.";
    private static final String PURPOSE = "userEmailChangeRecovery";

    private EmailChangeRecovery() {
    }

    public static String createAuthToken(TokenVerifyStore tokenVerifyStore, String projectId, String userId, Duration expiry) {
        return PREFIX + userId + "." + tokenVerifyStore.createTokenWithExpiry(expiry, targetId(projectId, userId)).getToken();
    }

    public static boolean isRecovery(String authToken) {
        return authToken.startsWith(PREFIX);
    }

    /** Ids contain dashes, which token store joins parts with; an unambiguous separator keeps a token to its own user. */
    private static String targetId(String projectId, String userId) {
        return String.join("/", PURPOSE, projectId, userId);
    }

    /** Consumes the token and returns the id of the user it signs in to. */
    public static Optional<String> use(TokenVerifyStore tokenVerifyStore, String projectId, String authToken) {
        int tokenIndex = authToken.lastIndexOf('.');
        if (!isRecovery(authToken) || tokenIndex < PREFIX.length()) {
            return Optional.empty();
        }
        String userId = authToken.substring(PREFIX.length(), tokenIndex);
        return tokenVerifyStore.useToken(authToken.substring(tokenIndex + 1), targetId(projectId, userId))
                ? Optional.of(userId) : Optional.empty();
    }
}
