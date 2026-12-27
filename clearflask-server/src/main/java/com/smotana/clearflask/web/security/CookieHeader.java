// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import javax.annotation.Nullable;
import javax.ws.rs.core.Cookie;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads cookies that authenticate a request the same way browsers write them.
 * <p>
 * Jersey, and Tomcat for some headers, also end a cookie at a comma, which browsers allow inside of a value. Another
 * site could then smuggle in a cookie under a {@code __Host-} name that its browser never agreed to.
 */
public class CookieHeader {

    private static final String HOST_PREFIX = "__Host-";

    private CookieHeader() {
        // disallow ctor
    }

    public static ImmutableMap<String, Cookie> parse(@Nullable List<String> cookieHeaders) {
        if (cookieHeaders == null) {
            return ImmutableMap.of();
        }
        Map<String, Cookie> cookies = Maps.newLinkedHashMap();
        Set<String> ambiguousNames = Sets.newHashSet();
        for (String cookieHeader : cookieHeaders) {
            for (String pair : cookieHeader.split(";")) {
                int separator = pair.indexOf('=');
                if (separator < 0) {
                    continue;
                }
                String name = trim(pair.substring(0, separator));
                Cookie cookie = new Cookie(name, trim(pair.substring(separator + 1)));
                if (cookies.putIfAbsent(name, cookie) != null && name.startsWith(HOST_PREFIX)) {
                    // Browsers hold at most one
                    ambiguousNames.add(name);
                }
            }
        }
        cookies.keySet().removeAll(ambiguousNames);
        return ImmutableMap.copyOf(cookies);
    }

    /** Anything other than space and tab is part of the name as far as browsers are concerned. */
    private static String trim(String str) {
        int start = 0;
        int end = str.length();
        while (start < end && isWhitespace(str.charAt(start))) {
            start++;
        }
        while (end > start && isWhitespace(str.charAt(end - 1))) {
            end--;
        }
        return str.substring(start, end);
    }

    private static boolean isWhitespace(char c) {
        return c == ' ' || c == '\t';
    }
}
