// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.smotana.clearflask.api.model.Onboarding.VisibilityEnum;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.resource.AccountResource;
import com.smotana.clearflask.web.resource.UserResource;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.container.ContainerRequestContext;
import javax.ws.rs.core.MultivaluedHashMap;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.SecurityContext;
import javax.ws.rs.core.UriInfo;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class AuthenticationFilterTest {

    private static final String LEGACY_SESSION = "11111111111111111111111111111111";
    private static final String SESSION = UserStore.HOST_COOKIE_SESSION_ID_PREFIX + LEGACY_SESSION;
    private static final String ACCOUNT_COOKIE = AccountResource.ACCOUNT_AUTH_COOKIE_NAME;
    private static final String USER_COOKIE = UserResource.USER_AUTH_COOKIE_NAME_PREFIX + "project";

    private final AuthenticationFilter filter = new AuthenticationFilter();
    private final AccountStore accountStore = mock(AccountStore.class);
    private final ProjectStore projectStore = mock(ProjectStore.class);
    private final UserStore userStore = mock(UserStore.class);
    private final Map<String, String> cookies = new HashMap<>();
    private final Map<String, String> headers = new HashMap<>();
    private boolean secure = true;

    @Before
    public void setup() throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");
        AuthCookie authCookie = mock(AuthCookie.class);
        when(authCookie.wireName(anyString())).thenAnswer(call -> (secure ? "__Host-" : "") + call.getArgument(0));
        Application.Config configApp = mock(Application.Config.class);
        when(configApp.domain()).thenReturn("clearflask.com");
        inject("request", request);
        inject("env", Environment.TEST);
        inject("configApp", configApp);
        inject("accountStore", accountStore);
        inject("projectStore", projectStore);
        inject("userStore", userStore);
        inject("authCookie", authCookie);
        inject("superAdminPredicate", mock(SuperAdminPredicate.class));
        inject("adminEmailVerification", mock(AdminEmailVerification.class));
        headers.put("Host", "portal.example.com");
        Project project = ProjectAccessTest.project(VisibilityEnum.PUBLIC, ProjectAccessTest.methods(null, false, null), null);
        when(projectStore.getProject("project", true)).thenReturn(Optional.of(project));
    }

    @Test
    public void refusesCrossOriginWritesCarryingAnySessionCookie() throws Exception {
        headers.put("Sec-Fetch-Site", "same-site");
        for (String name : new String[]{"__Host-" + ACCOUNT_COOKIE, "__Host-" + AccountResource.SUPER_ADMIN_AUTH_COOKIE_NAME,
                "__Host-" + USER_COOKIE, USER_COOKIE}) {
            cookies.clear();
            cookie(name, LEGACY_SESSION);
            assertRefused("POST", true);
        }
        assertRefused("GET", false);
        cookies.clear();
        cookie("unrelated", "value");
        assertRefused("POST", false);
    }

    @Test
    public void fetchSiteDecidesWhenPresent() throws Exception {
        cookie("__Host-" + ACCOUNT_COOKIE, LEGACY_SESSION);
        headers.put("Sec-Fetch-Site", "cross-site");
        assertRefused("POST", true);
        // A proxy may have rewritten the host
        headers.put("Origin", "https://elsewhere.example.com");
        for (String site : new String[]{"same-origin", "none"}) {
            headers.put("Sec-Fetch-Site", site);
            assertRefused("POST", false);
        }
    }

    @Test
    public void originIsComparedWithoutFetchSite() throws Exception {
        cookie("__Host-" + ACCOUNT_COOKIE, LEGACY_SESSION);
        assertRefused("POST", false);
        for (String origin : new String[]{"https://portal.example.com", "https://portal.example.com:8443", "https://clearflask.com"}) {
            headers.put("Origin", origin);
            assertRefused("POST", false);
        }
        for (String origin : new String[]{"https://evil.clearflask.com", "null"}) {
            headers.put("Origin", origin);
            assertRefused("POST", true);
        }
        headers.put("X-Forwarded-Host", "evil.clearflask.com");
        headers.put("Origin", "https://evil.clearflask.com");
        assertRefused("POST", false);
    }

    @Test
    public void insecureDeploymentIgnoresOrigin() throws Exception {
        secure = false;
        cookie(ACCOUNT_COOKIE, LEGACY_SESSION);
        headers.put("Origin", "http://feedback.internal");
        assertRefused("POST", false);
    }

    @Test
    public void validApiKeyIsExempt() throws Exception {
        cookie("__Host-" + ACCOUNT_COOKIE, LEGACY_SESSION);
        headers.put("Sec-Fetch-Site", "cross-site");
        headers.put(AuthenticationFilter.EXTERNAL_API_AUTH_HEADER_NAME_TOKEN, "key");
        assertRefused("POST", true);
        when(accountStore.getAccountByApiKey("key")).thenReturn(Optional.of(mock(AccountStore.Account.class, RETURNS_MOCKS)));
        assertRefused("POST", false);
    }

    @Test
    public void userSessionOnlyCountsForItsOwnProject() throws Exception {
        cookie("__Host-" + USER_COOKIE, SESSION);
        session(SESSION, "other");
        assertEquals(Optional.empty(), userSession("projectId", "project"));

        Project project = ProjectAccessTest.project(VisibilityEnum.PUBLIC, ProjectAccessTest.methods(null, false, null), null);
        when(project.getProjectId()).thenReturn("project");
        when(projectStore.getProjectBySlug("slug", true)).thenReturn(Optional.of(project));
        assertEquals(Optional.empty(), userSession("slug", "slug"));

        UserSession session = session(SESSION, "project");
        assertEquals(Optional.of(session), userSession("projectId", "project"));
        assertEquals(Optional.of(session), userSession("slug", "slug"));
    }

    @Test
    public void plainCookieIsOnlyGoodForSessionsFromBeforeThePrefix() throws Exception {
        session(SESSION, "project");
        UserSession legacy = session(LEGACY_SESSION, "project");
        cookie(USER_COOKIE, SESSION);
        assertEquals(Optional.empty(), userSession("projectId", "project"));
        cookie(USER_COOKIE, LEGACY_SESSION);
        assertEquals(Optional.of(legacy), userSession("projectId", "project"));

        // Never consulted next to a prefixed one
        cookie("__Host-" + USER_COOKIE, "invalid");
        assertEquals(Optional.empty(), userSession("projectId", "project"));

        secure = false;
        cookies.clear();
        cookie(USER_COOKIE, SESSION);
        assertEquals(Optional.of(session(SESSION, "project")), userSession("projectId", "project"));
    }

    @Test
    public void guestLosesAccessWhenProjectBecomesPrivate() throws Exception {
        cookie("__Host-" + USER_COOKIE, SESSION);
        session(SESSION, "project");
        when(userStore.getUser("project", "user")).thenReturn(Optional.of(ProjectAccessTest.user(Instant.now()).build()));
        for (VisibilityEnum visibility : VisibilityEnum.values()) {
            Project project = ProjectAccessTest.project(visibility, ProjectAccessTest.methods(null, false, null), null);
            when(projectStore.getProject("project", true)).thenReturn(Optional.of(project));
            boolean isPublic = visibility == VisibilityEnum.PUBLIC;
            SecurityContext context = authenticate("projectId", "project");
            assertEquals(isPublic, context.isUserInRole(Role.PROJECT_USER));
            assertEquals(isPublic, context.isUserInRole(Role.PROJECT_ANON));
        }
    }

    @Test
    public void adminWithoutPortalUserCanReadPrivateProject() throws Exception {
        Project project = ProjectAccessTest.project(VisibilityEnum.PRIVATE, ProjectAccessTest.methods(null, false, null), null);
        when(projectStore.getProject("project", true)).thenReturn(Optional.of(project));
        AccountStore.Account account = mock(AccountStore.Account.class, RETURNS_MOCKS);
        when(account.getAccountId()).thenReturn("account");
        when(accountStore.getAccountByApiKey("key")).thenReturn(Optional.of(account));
        headers.put(AuthenticationFilter.EXTERNAL_API_AUTH_HEADER_NAME_TOKEN, "key");

        assertFalse(authenticate("projectId", "project").isUserInRole(Role.PROJECT_ANON));
        when(project.isAdmin("account")).thenReturn(true);
        assertTrue(authenticate("projectId", "project").isUserInRole(Role.PROJECT_ANON));
    }

    @Test
    public void cookieCannotBeSmuggledInsideAnother() throws Exception {
        String planted = UserStore.HOST_COOKIE_SESSION_ID_PREFIX + "22222222222222222222222222222222";
        session(planted, "project");
        UserSession session = session(SESSION, "project");
        when(accountStore.getSession(any())).thenReturn(Optional.empty());

        cookie("x", "a,__Host-" + USER_COOKIE + "=" + planted + ",__Host-" + ACCOUNT_COOKIE + "=" + LEGACY_SESSION);
        assertEquals(Optional.empty(), userSession("projectId", "project"));
        verify(accountStore, never()).getSession(any());

        cookie("__Host-" + USER_COOKIE, SESSION);
        assertEquals(Optional.of(session), userSession("projectId", "project"));
    }

    private void cookie(String name, String value) {
        cookies.put(name, value);
    }

    private UserSession session(String sessionId, String projectId) {
        UserSession session = new UserSession(sessionId, projectId, "user", Instant.now().plusSeconds(3600).getEpochSecond(), null);
        when(userStore.getSession(sessionId)).thenReturn(Optional.of(session));
        return session;
    }

    private Optional<UserSession> userSession(String pathParam, String value) throws Exception {
        return authenticate(pathParam, value).getUserPrincipal().getAuthenticatedUserSessionOpt();
    }

    private ExtendedSecurityContext authenticate(String pathParam, String value) throws Exception {
        ContainerRequestContext request = request("GET");
        request.getUriInfo().getPathParameters().putSingle(pathParam, value);
        filter.filter(request);
        ArgumentCaptor<SecurityContext> context = ArgumentCaptor.forClass(SecurityContext.class);
        verify(request).setSecurityContext(context.capture());
        return (ExtendedSecurityContext) context.getValue();
    }

    private void assertRefused(String method, boolean expected) throws Exception {
        ContainerRequestContext request = request(method);
        filter.filter(request);
        if (expected) {
            ArgumentCaptor<Response> response = ArgumentCaptor.forClass(Response.class);
            verify(request).abortWith(response.capture());
            assertEquals(403, response.getValue().getStatus());
            verify(request, never()).setSecurityContext(any());
        } else {
            verify(request, never()).abortWith(any());
            verify(request).setSecurityContext(any());
        }
    }

    private ContainerRequestContext request(String method) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        UriInfo uri = mock(UriInfo.class);
        when(uri.getPathParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getPath()).thenReturn("v1/any");
        when(request.getUriInfo()).thenReturn(uri);
        when(request.getMethod()).thenReturn(method);
        MultivaluedHashMap<String, String> requestHeaders = new MultivaluedHashMap<>();
        requestHeaders.putSingle("Cookie", cookies.entrySet().stream()
                .map(cookie -> cookie.getKey() + "=" + cookie.getValue())
                .collect(Collectors.joining("; ")));
        when(request.getHeaders()).thenReturn(requestHeaders);
        when(request.getHeaderString(anyString())).thenAnswer(call -> headers.get(call.<String>getArgument(0)));
        return request;
    }

    private void inject(String name, Object value) throws Exception {
        Field field = AuthenticationFilter.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(filter, value);
    }
}
