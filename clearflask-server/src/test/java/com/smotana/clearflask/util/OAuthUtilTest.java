// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import org.apache.http.client.methods.HttpGet;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class OAuthUtilTest {

    @Test
    public void trustsProvidersThatVerifyEmails() {
        assertTrue(OAuthUtil.isEmailVerified("https://api.github.com/user/emails",
                "[?(@.verified == true)][?(@.primary == true)].email", "[{\"email\":\"a@example.com\"}]"));
        assertTrue(OAuthUtil.isEmailVerified("https://www.googleapis.com/oauth2/v2/userinfo", "email",
                "{\"email\":\"a@example.com\",\"verified_email\":true}"));
        assertTrue(OAuthUtil.isEmailVerified("https://sso.example.com/userinfo", "$.email",
                "{\"email\":\"a@example.com\",\"email_verified\":\"true\"}"));
        assertTrue(OAuthUtil.isEmailVerified("https://discord.com/api/users/@me", "email",
                "{\"email\":\"a@example.com\",\"verified\":true}"));
        assertTrue(OAuthUtil.isEmailVerified("https://gitlab.com/api/v4/user", "email",
                "{\"email\":\"a@example.com\",\"confirmed_at\":\"2020-01-01T00:00:00Z\"}"));
        assertTrue(OAuthUtil.isEmailVerified("https://api.twitch.tv/helix/users", "data[0].email",
                "{\"data\":[{\"email\":\"a@example.com\"}]}"));
    }

    @Test
    public void onlyTwitchIsToldTheClientId() {
        HttpGet twitch = OAuthUtil.createApiRequest("https://api.twitch.tv/helix/users", "client", "token");
        assertEquals("client", twitch.getFirstHeader("Client-Id").getValue());
        assertEquals("Bearer token", twitch.getFirstHeader("Authorization").getValue());
        assertNull(OAuthUtil.createApiRequest("https://sso.example.com/me", "client", "token").getFirstHeader("Client-Id"));
    }

    @Test
    public void everythingElseIsUnverified() {
        assertFalse(OAuthUtil.isEmailVerified("https://discord.com/api/users/@me", "email",
                "{\"email\":\"a@example.com\",\"verified\":false}"));
        assertFalse(OAuthUtil.isEmailVerified("https://www.googleapis.com/oauth2/v2/userinfo", "email",
                "{\"email\":\"a@example.com\",\"verified_email\":false}"));
        assertFalse(OAuthUtil.isEmailVerified("https://graph.microsoft.com/v1.0/me", "mail", "{\"mail\":\"a@example.com\"}"));
        assertFalse(OAuthUtil.isEmailVerified("https://graph.facebook.com/me", "email", "{\"email\":\"a@example.com\"}"));
        assertFalse(OAuthUtil.isEmailVerified("https://gitlab.com/api/v4/user", "email",
                "{\"email\":\"a@example.com\",\"confirmed_at\":null}"));
        // "verified" can mean anything on an unknown provider
        assertFalse(OAuthUtil.isEmailVerified("https://sso.example.com/me", "email",
                "{\"email\":\"a@example.com\",\"verified\":true}"));
        // The claim is about the standard email field, not the one this project reads
        assertFalse(OAuthUtil.isEmailVerified("https://sso.example.com/me", "contact",
                "{\"contact\":\"a@example.com\",\"email_verified\":true}"));
        assertFalse(OAuthUtil.isEmailVerified("https://sso.example.com/me", "[?(@.verified == false)].email", "[]"));
        assertFalse(OAuthUtil.isEmailVerified("https://sso.example.com/me", "email", "not json"));
    }
}
