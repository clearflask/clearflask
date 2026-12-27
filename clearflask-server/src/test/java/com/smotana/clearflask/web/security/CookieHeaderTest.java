// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Maps;
import org.glassfish.jersey.internal.MapPropertiesDelegate;
import org.glassfish.jersey.server.ContainerRequest;
import org.junit.Test;

import javax.ws.rs.core.Cookie;
import javax.ws.rs.core.HttpHeaders;
import java.net.URI;

import static org.junit.Assert.assertEquals;

public class CookieHeaderTest {

    @Test
    public void readsCookies() {
        assertEquals(ImmutableMap.of("a", "1", "b", "x=y", "c", "", "d", "4"), parse("a=1; b=x=y;c=;\td=4 ; novalue", ""));
        assertEquals(ImmutableMap.of("a", "1", "b", "2"), parse("a=1", "b=2"));
        assertEquals(ImmutableMap.of(), ImmutableMap.copyOf(CookieHeader.parse(null)));
    }

    @Test
    public void commaDoesNotEndACookie() {
        String header = "x=a,__Host-s=planted; __Host-s=real";
        assertEquals(ImmutableMap.of("x", "a,__Host-s=planted", "__Host-s", "real"), parse(header));
        assertEquals(ImmutableMap.of("$Version", "1", "x", "a,__Host-s=planted"), parse("$Version=1; x=a,__Host-s=planted"));

        ContainerRequest request = new ContainerRequest(URI.create("http://a/"), URI.create("http://a/b"), "GET", null, new MapPropertiesDelegate(), null);
        request.header("cookie", header);
        assertEquals("Jersey no longer needs a workaround", "planted", request.getCookies().get("__Host-s").getValue());
        assertEquals("real", CookieHeader.parse(request.getHeaders().get(HttpHeaders.COOKIE)).get("__Host-s").getValue());
    }

    @Test
    public void repeatedHostCookieIsAbsent() {
        assertEquals(ImmutableMap.of("a", "1"), parse("a=1; __Host-s=1; __Host-s=2; a=2; __Host-s=3"));
        assertEquals(ImmutableMap.of(), parse("__Host-s=1", "__Host-s=2"));
    }

    @Test
    public void unusualWhitespaceIsPartOfTheName() {
        for (String prefix : new String[]{"\u2000", "\u0085", "\u00a0", "\u000b"}) {
            assertEquals(ImmutableMap.of(prefix + "__Host-s", "1"), parse(prefix + "__Host-s=1"));
        }
    }

    private static ImmutableMap<String, String> parse(String... headers) {
        return ImmutableMap.copyOf(Maps.transformValues(CookieHeader.parse(ImmutableList.copyOf(headers)), Cookie::getValue));
    }
}
