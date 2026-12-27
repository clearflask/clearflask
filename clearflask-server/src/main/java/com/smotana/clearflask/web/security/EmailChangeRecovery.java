// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.base.Strings;
import com.smotana.clearflask.store.TokenVerifyStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;

import java.time.Duration;
import java.util.Optional;

/**
 * Single-use login token sent to the previous address when a portal user's email changes. It travels as a regular auth
 * token, but outlives the email and password changes that invalidate those.
 */
public class EmailChangeRecovery {

    private static final String PREFIX = "emailchange.";
    /** Marks a change to an email that was not verified, see {@link #use} */
    private static final String UNVERIFIED = "u.";
    private static final String PURPOSE = "userEmailChangeRecovery";

    private EmailChangeRecovery() {
    }

    public static String createAuthToken(TokenVerifyStore tokenVerifyStore, String projectId, String userId, boolean newEmailVerified, Duration expiry) {
        String marker = newEmailVerified ? "" : UNVERIFIED;
        return PREFIX + marker + userId + "." + tokenVerifyStore.createTokenWithExpiry(expiry, targetId(projectId, marker + userId)).getToken();
    }

    public static boolean isRecovery(String authToken) {
        return authToken.startsWith(PREFIX);
    }

    /** Ids contain dashes, which token store joins parts with; an unambiguous separator keeps a token to its own user. */
    private static String targetId(String projectId, String userId) {
        return String.join("/", PURPOSE, projectId, userId);
    }

    /** Consumes the token and returns the user it signs in to. */
    public static Optional<UserModel> use(TokenVerifyStore tokenVerifyStore, UserStore userStore, String projectId, String authToken) {
        int tokenIndex = authToken.lastIndexOf('.');
        if (!isRecovery(authToken) || tokenIndex < PREFIX.length()) {
            return Optional.empty();
        }
        String markedUserId = authToken.substring(PREFIX.length(), tokenIndex);
        if (!tokenVerifyStore.useToken(authToken.substring(tokenIndex + 1), targetId(projectId, markedUserId))) {
            return Optional.empty();
        }
        // User ids contain no dots
        boolean isUnverified = markedUserId.startsWith(UNVERIFIED);
        return userStore.getUser(projectId, isUnverified ? markedUserId.substring(UNVERIFIED.length()) : markedUserId)
                // Since signed in through a provider, which is how the owner gets back in
                .filter(user -> Strings.isNullOrEmpty(user.getSsoGuid()))
                // Since taken over by someone who proved to own the new email, the change may have been to a stranger's
                .filter(user -> !isUnverified || !user.hasProvenEmail());
    }
}
