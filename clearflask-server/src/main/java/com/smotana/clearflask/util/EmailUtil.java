// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

public class EmailUtil {

    private EmailUtil() {
        // Disallow ctor
    }

    /**
     * Whitespace and control characters, line breaks included, are never part of an address we accept.
     * {@link javax.mail.internet.InternetAddress} trims them before validating and a regex {@code $} matches in front
     * of a trailing line break, so an address such as {@code "admin@example.com\n"} would otherwise pass as a
     * different, already trusted one.
     */
    public static boolean hasWhitespaceOrControl(String email) {
        return email.chars().anyMatch(c -> Character.isWhitespace(c)
                || Character.isSpaceChar(c)
                || Character.isISOControl(c));
    }
}
