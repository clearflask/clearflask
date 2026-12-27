// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.base.Ascii;
import com.google.common.base.CharMatcher;
import com.google.common.base.Strings;

import javax.annotation.Nullable;
import javax.mail.internet.AddressException;
import javax.mail.internet.InternetAddress;

public class EmailUtil {

    /** Quoting, comments, display names, routes, groups and address lists */
    private static final CharMatcher ADDRESS_SYNTAX = CharMatcher.anyOf("<>(),;:\"\\");

    /** Longest possible address: 64 characters, {@code @} and 255 characters */
    public static final int MAX_LENGTH = 320;

    private EmailUtil() {
        // Disallow ctor
    }

    /**
     * Whether this is nothing but a single address. Mail software reads {@code <a@evil.com>@company.com} as an address
     * at evil.com, while the text after the last {@code @} says company.com.
     */
    public static boolean isPlainAddress(String email) {
        if (email == null
                || hasWhitespaceOrControl(email)
                || ADDRESS_SYNTAX.matchesAnyOf(email)
                || CharMatcher.is('@').countIn(email) != 1) {
            return false;
        }
        try {
            InternetAddress address = new InternetAddress(email);
            address.validate();
            return email.equals(address.getAddress());
        } catch (AddressException ex) {
            return false;
        }
    }

    /**
     * Whether both are the same mailbox. Unlike {@link String#equalsIgnoreCase}, this tells a dotless i from an i, which
     * are different domains.
     */
    public static boolean isSameAddress(@Nullable String a, @Nullable String b) {
        return Ascii.equalsIgnoreCase(Strings.nullToEmpty(a), Strings.nullToEmpty(b));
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
