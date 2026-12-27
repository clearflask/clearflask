// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.util.RealCookie;
import com.smotana.clearflask.util.RealCookie.SameSite;
import com.smotana.clearflask.web.resource.AccountResource;
import com.smotana.clearflask.web.resource.UserResource;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

import javax.inject.Singleton;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.ws.rs.core.HttpHeaders;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * Issues session cookies.
 * <p>
 * Security properties, all of which matter because customers can run arbitrary HTML/JS on their project subdomains
 * ({@code <slug>.clearflask.com}) while the dashboard lives on the parent domain:
 * <ul>
 *     <li>Cookies are host-only (no {@code Domain} attribute). A cookie set with {@code Domain=clearflask.com} is
 *     sent to every {@code *.clearflask.com} subdomain, which handed the dashboard session to any project's custom
 *     JS via same-origin {@code /api} calls.</li>
 *     <li>All auth cookies use the {@code __Host-} prefix on secure deployments so a subdomain cannot plant a
 *     same-named cookie (session fixation / login CSRF / lockout) that would shadow the real one.</li>
 *     <li>Account-level cookies are {@code SameSite=Lax}: the dashboard is never embedded cross-site, so there is no
 *     reason to send them on cross-site requests. User cookies stay {@code SameSite=None} because project portals
 *     are legitimately embedded in iframes on customers' websites.</li>
 * </ul>
 */
@Slf4j
@Singleton
public class AuthCookieImpl implements AuthCookie {

    private static final String HOST_PREFIX = "__Host-";
    private static final ImmutableSet<String> ACCOUNT_LEVEL_COOKIE_NAMES = ImmutableSet.of(
            AccountResource.ACCOUNT_AUTH_COOKIE_NAME,
            AccountResource.SUPER_ADMIN_AUTH_COOKIE_NAME);

    public interface Config {
        @DefaultValue("true")
        boolean authCookieSecure();
    }

    @Inject
    private Config config;

    @Override
    public String wireName(String cookieName) {
        if (config.authCookieSecure()
                && (ACCOUNT_LEVEL_COOKIE_NAMES.contains(cookieName) || isUserCookie(cookieName))) {
            return HOST_PREFIX + cookieName;
        }
        return cookieName;
    }

    @Override
    public void setAuthCookie(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull String cookieName, @NonNull String sessionId, long ttlInEpochSec) {
        // Never log the session id itself, it is a bearer credential
        log.trace("Setting {} auth cookie ttl {}", cookieName, ttlInEpochSec);
        // Must precede the session cookie: browsers apply Set-Cookie headers in order, and on hosts without a
        // registrable domain (localhost, IP addresses) a Domain attribute equal to the host addresses the very same
        // cookie as the host-only one whenever the wire name is unprefixed. Expiring last would delete the session.
        expireLegacyDomainCookie(request, response, cookieName);
        RealCookie.builder()
                .name(wireName(cookieName))
                .value(sessionId)
                .path("/")
                .secure(config.authCookieSecure())
                .httpOnly(true)
                .ttlInEpochSec(ttlInEpochSec)
                .sameSite(sameSiteFor(cookieName))
                .build()
                .addToResponse(response);
    }

    @Override
    public void unsetAuthCookie(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull String cookieName) {
        log.trace("Removing auth cookie for cookie name {}", cookieName);
        RealCookie.builder()
                .name(wireName(cookieName))
                .value("")
                .path("/")
                .secure(config.authCookieSecure())
                .httpOnly(true)
                .ttlInEpochSec(0L)
                .sameSite(sameSiteFor(cookieName))
                .build()
                .addToResponse(response);
        expireLegacyDomainCookie(request, response, cookieName);
    }

    private boolean isUserCookie(String cookieName) {
        return cookieName.startsWith(UserResource.USER_AUTH_COOKIE_NAME_PREFIX);
    }

    private SameSite sameSiteFor(String cookieName) {
        if (!config.authCookieSecure()) {
            // SameSite=None requires Secure, fall back to the strictest mode
            return SameSite.STRICT;
        }
        return ACCOUNT_LEVEL_COOKIE_NAMES.contains(cookieName)
                ? SameSite.LAX
                : SameSite.NONE;
    }

    /**
     * Earlier releases set every auth cookie with an explicit {@code Domain} attribute. On a registrable domain
     * browsers treat that as a different cookie than the host-only one, so clear it explicitly or the two would
     * coexist (and the domain-wide one would keep leaking to subdomains until it expires).
     * <p>
     * TODO Remove a few releases after this shipped.
     */
    private void expireLegacyDomainCookie(HttpServletRequest request, HttpServletResponse response, String cookieName) {
        // Signing in to many projects at once would otherwise exceed the limit on the size of response headers
        if (!CookieHeader.parse(cookieHeaders(request)).containsKey(cookieName)) {
            return;
        }
        RealCookie.builder()
                .name(cookieName)
                .value("")
                .path("/")
                .domain(request.getServerName())
                .secure(config.authCookieSecure())
                .httpOnly(true)
                .ttlInEpochSec(0L)
                .sameSite(config.authCookieSecure() ? SameSite.NONE : SameSite.STRICT)
                .build()
                .addToResponse(response);
        // User cookies were also issued host-only under their plain name
        if (isUserCookie(cookieName) && isHostCookie(cookieName)) {
            RealCookie.builder()
                    .name(cookieName)
                    .value("")
                    .path("/")
                    .secure(true)
                    .httpOnly(true)
                    .ttlInEpochSec(0L)
                    .sameSite(SameSite.NONE)
                    .build()
                    .addToResponse(response);
        }
    }

    private static List<String> cookieHeaders(HttpServletRequest request) {
        Enumeration<String> headers = request.getHeaders(HttpHeaders.COOKIE);
        return headers == null ? ImmutableList.of() : Collections.list(headers);
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(AuthCookie.class).to(AuthCookieImpl.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
