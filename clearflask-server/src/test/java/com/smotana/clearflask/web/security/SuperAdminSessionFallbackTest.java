// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.resource.AccountResource;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.container.ContainerRequestContext;
import javax.ws.rs.core.MultivaluedHashMap;
import javax.ws.rs.core.SecurityContext;
import javax.ws.rs.core.UriInfo;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class SuperAdminSessionFallbackTest {
    private static final String SUPER_SESSION = "11111111111111111111111111111111";
    private static final String REGULAR_SESSION = "22222222222222222222222222222222";
    private static final String SUPER_EMAIL = "owner@example.com";

    @Test
    public void verifiedSuperSessionAloneRestoresOwnAdministratorIdentity() throws Exception {
        Fixture fixture = new Fixture();
        fixture.session(AccountResource.SUPER_ADMIN_AUTH_COOKIE_NAME, SUPER_SESSION, "owner", SUPER_EMAIL);
        ExtendedSecurityContext context = fixture.authenticate(null);

        assertIdentity(context, "owner", "owner");
        assertTrue(context.isUserInRole(Role.ADMINISTRATOR));
        assertTrue(context.isUserInRole(Role.SUPER_ADMIN));
    }

    @Test
    public void revokedImpersonatedSessionFallsBackToVerifiedSuperAccount() throws Exception {
        Fixture fixture = new Fixture();
        fixture.session(AccountResource.SUPER_ADMIN_AUTH_COOKIE_NAME, SUPER_SESSION, "owner", SUPER_EMAIL);
        fixture.cookie(AccountResource.ACCOUNT_AUTH_COOKIE_NAME, REGULAR_SESSION);
        // A deleted impersonated account has no valid session in the store.
        when(fixture.accounts.getSession(REGULAR_SESSION)).thenReturn(Optional.empty());

        ExtendedSecurityContext context = fixture.authenticate(null);
        assertIdentity(context, "owner", "owner");
        assertTrue(context.isUserInRole(Role.ADMINISTRATOR));
    }

    @Test
    public void validImpersonationKeepsRegularIdentityAndProjectPermissions() throws Exception {
        Fixture fixture = new Fixture();
        fixture.session(AccountResource.SUPER_ADMIN_AUTH_COOKIE_NAME, SUPER_SESSION, "owner", SUPER_EMAIL);
        fixture.session(AccountResource.ACCOUNT_AUTH_COOKIE_NAME, REGULAR_SESSION, "customer", "customer@example.com");
        fixture.project("customer-project", "customer");
        fixture.project("owner-project", "owner");

        ExtendedSecurityContext customerProject = fixture.authenticate("customer-project");
        assertIdentity(customerProject, "customer", "owner");
        assertTrue(customerProject.isUserInRole(Role.ADMINISTRATOR));
        assertTrue(customerProject.isUserInRole(Role.SUPER_ADMIN));
        assertTrue(customerProject.isUserInRole(Role.PROJECT_ADMIN));
        assertTrue(customerProject.isUserInRole(Role.PROJECT_ADMIN_ACTIVE));
        assertFalse(fixture.authenticate("owner-project").isUserInRole(Role.PROJECT_ADMIN));
    }

    @Test
    public void ordinaryRegularSessionRemainsAuthenticatedWithoutSuperPrivileges() throws Exception {
        Fixture fixture = new Fixture();
        fixture.session(AccountResource.ACCOUNT_AUTH_COOKIE_NAME, REGULAR_SESSION, "customer", "customer@example.com");
        fixture.project("customer-project", "customer");

        ExtendedSecurityContext context = fixture.authenticate("customer-project");
        assertIdentity(context, "customer", null);
        assertTrue(context.isUserInRole(Role.ADMINISTRATOR));
        assertTrue(context.isUserInRole(Role.PROJECT_ADMIN));
        assertFalse(context.isUserInRole(Role.SUPER_ADMIN));
    }

    @Test
    public void nonSuperSessionInSuperCookieDoesNotGrantAdministratorIdentity() throws Exception {
        Fixture fixture = new Fixture();
        fixture.session(AccountResource.SUPER_ADMIN_AUTH_COOKIE_NAME, SUPER_SESSION, "customer", "customer@example.com");
        assertUnauthenticated(fixture.authenticate(null));
    }

    @Test
    public void expiredOrRevokedSuperSessionDoesNotAuthenticate() throws Exception {
        Fixture fixture = new Fixture();
        fixture.cookie(AccountResource.SUPER_ADMIN_AUTH_COOKIE_NAME, SUPER_SESSION);
        // Session lookup validates expiry/revocation; an invalid session is absent.
        when(fixture.accounts.getSession(SUPER_SESSION)).thenReturn(Optional.empty());
        assertUnauthenticated(fixture.authenticate(null));
        verify(fixture.accounts).getSession(SUPER_SESSION);
    }

    @Test
    public void malformedSuperCookieNeverReachesSessionLookup() throws Exception {
        Fixture fixture = new Fixture();
        fixture.cookie(AccountResource.SUPER_ADMIN_AUTH_COOKIE_NAME, "not-a-session");
        assertUnauthenticated(fixture.authenticate(null));
        verify(fixture.accounts, never()).getSession(anyString());
    }

    @Test
    public void superFallbackStillCannotAccessAnUnrelatedProject() throws Exception {
        Fixture fixture = new Fixture();
        fixture.session(AccountResource.SUPER_ADMIN_AUTH_COOKIE_NAME, SUPER_SESSION, "owner", SUPER_EMAIL);
        fixture.project("own-project", "owner");
        fixture.project("foreign-project", "someone-else");

        ExtendedSecurityContext own = fixture.authenticate("own-project");
        assertIdentity(own, "owner", "owner");
        assertTrue(own.isUserInRole(Role.ADMINISTRATOR));
        assertTrue(own.isUserInRole(Role.PROJECT_ADMIN));
        assertTrue(own.isUserInRole(Role.PROJECT_ADMIN_ACTIVE));
        ExtendedSecurityContext foreign = fixture.authenticate("foreign-project");
        assertTrue(foreign.isUserInRole(Role.ADMINISTRATOR));
        assertFalse(foreign.isUserInRole(Role.PROJECT_ADMIN));
        assertFalse(foreign.isUserInRole(Role.PROJECT_ADMIN_ACTIVE));
    }

    @Test public void pendingSessionIsBlockedFromAdministrativeWritesButCanVerify() throws Exception {
        Fixture f = new Fixture();
        f.session(AccountResource.ACCOUNT_AUTH_COOKIE_NAME, REGULAR_SESSION, "pending", "pending@example.com");
        when(f.verification.requiresVerification(any())).thenReturn(true);
        for (String path : new String[]{"v1/admin/account/update", "v1/project/admin", "v1/superadmin/abuse/registration"}) {
            ContainerRequestContext request = f.request(path);
            f.filter.filter(request);
            ArgumentCaptor<javax.ws.rs.core.Response> response = ArgumentCaptor.forClass(javax.ws.rs.core.Response.class);
            verify(request).abortWith(response.capture()); assertEquals(403, response.getValue().getStatus());
        }
        ContainerRequestContext verifyRequest = f.request("v1/admin/account/email/verification");
        f.filter.filter(verifyRequest); verify(verifyRequest, never()).abortWith(any());
    }

    @Test
    public void superAdminLoggedInAsPendingAccountIsNotBlocked() throws Exception {
        Fixture f = new Fixture();
        f.session(AccountResource.SUPER_ADMIN_AUTH_COOKIE_NAME, SUPER_SESSION, "owner", SUPER_EMAIL);
        f.session(AccountResource.ACCOUNT_AUTH_COOKIE_NAME, REGULAR_SESSION, "pending", "pending@example.com");
        when(f.verification.requiresVerification(any())).thenReturn(true);
        ContainerRequestContext request = f.request("v1/admin/account/superadmin/login-as");
        f.filter.filter(request);
        verify(request, never()).abortWith(any());
        // Nobody has proven the address
        verify(f.verification, never()).onAdmitted(any());
    }

    @Test public void pendingApiKeyCannotBypassMandatoryGateOrGainSuperRole() throws Exception {
        Fixture f = new Fixture();
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getAccountId()).thenReturn("pending"); when(account.getEmail()).thenReturn(SUPER_EMAIL);
        when(account.getEmailVerified()).thenReturn(false);
        when(f.accounts.getAccountByApiKey("pending-key")).thenReturn(Optional.of(account));
        when(f.accounts.getAccount("pending", false)).thenReturn(Optional.of(account));
        when(f.verification.requiresVerification(account)).thenReturn(true);
        ContainerRequestContext request = f.request("v1/admin/account/update");
        when(request.getHeaderString("x-cf-token")).thenReturn("pending-key");
        f.filter.filter(request);
        verify(request).abortWith(any());
        ArgumentCaptor<SecurityContext> context = ArgumentCaptor.forClass(SecurityContext.class);
        verify(request).setSecurityContext(context.capture()); assertFalse(context.getValue().isUserInRole(Role.SUPER_ADMIN));
    }

    @Test public void newlyUnverifiedSuperEmailCannotUseSuperCookieAlone() throws Exception {
        Fixture f = new Fixture(); f.session(AccountResource.SUPER_ADMIN_AUTH_COOKIE_NAME, SUPER_SESSION, "owner", SUPER_EMAIL);
        when(f.accounts.getAccount("owner", false).orElseThrow().getEmailVerified()).thenReturn(false);
        assertUnauthenticated(f.authenticate(null));
    }

    @Test
    public void userSessionIsOnlyAcceptedOnHostOfItsProject() throws Exception {
        Fixture f = new Fixture();
        f.userSession("mine");
        ProjectStore.Project mine = mock(ProjectStore.Project.class);
        when(mine.getProjectId()).thenReturn("mine");
        when(mine.getVersionedConfigAdmin()).thenReturn(ModelUtil.createEmptyConfig("mine"));
        when(f.projects.getProject("mine", true)).thenReturn(Optional.of(mine));
        ProjectStore.Project other = mock(ProjectStore.Project.class);
        when(other.getProjectId()).thenReturn("other");
        when(f.projects.getProjectBySlug(anyString(), anyBoolean())).thenReturn(Optional.empty());
        when(f.projects.getProjectBySlug("mine.example.com", true)).thenReturn(Optional.of(mine));
        when(f.projects.getProjectBySlug("other.example.com", true)).thenReturn(Optional.of(other));

        assertTrue(f.hasUserSession("mine", null));
        when(f.projects.getProjectBySlug("feedback.customer.com", true)).thenReturn(Optional.of(mine));
        for (String host : new String[]{"example.com", "Example.com.", "localhost", "clearflask-server", "127.0.0.1", "[::1]",
                "mine.example.com", "feedback.customer.com"}) {
            assertTrue(host, f.hasUserSession("mine", host));
        }
        // Hosts that lead nowhere are not trusted either
        for (String host : new String[]{"other.example.com", "released.example.com", "released.customer.com"}) {
            assertFalse(host, f.hasUserSession("mine", host));
        }
        inject(f.filter, "env", Environment.PRODUCTION_SELF_HOST);
        assertTrue(f.hasUserSession("mine", "other.example.com"));
    }

    private static void assertIdentity(ExtendedSecurityContext context, String accountId, String superAccountId) {
        assertEquals(Optional.ofNullable(accountId), context.getUserPrincipal().getAuthenticatedAccountIdOpt());
        assertEquals(Optional.ofNullable(superAccountId), context.getUserPrincipal().getAuthenticatedSuperAccountIdOpt());
        if (accountId != null) assertEquals(accountId, context.getUserPrincipal().getName());
    }

    private static void assertUnauthenticated(ExtendedSecurityContext context) {
        assertIdentity(context, null, null);
        assertFalse(context.isUserInRole(Role.ADMINISTRATOR));
        assertFalse(context.isUserInRole(Role.SUPER_ADMIN));
    }

    private static class Fixture {
        final AuthenticationFilter filter = new AuthenticationFilter();
        final AccountStore accounts = mock(AccountStore.class);
        final ProjectStore projects = mock(ProjectStore.class);
        final UserStore users = mock(UserStore.class);
        final HttpServletRequest request = mock(HttpServletRequest.class);
        final AdminEmailVerification verification = mock(AdminEmailVerification.class);
        final Map<String, String> cookies = new HashMap<>();

        Fixture() throws Exception {
            when(request.getRemoteAddr()).thenReturn("127.0.0.1");
            AuthCookie authCookie = mock(AuthCookie.class);
            when(authCookie.wireName(anyString())).thenAnswer(call -> "__Host-" + call.getArgument(0));
            SuperAdminPredicate superAdmin = mock(SuperAdminPredicate.class);
            when(superAdmin.isEmailSuperAdmin(SUPER_EMAIL)).thenReturn(true);
            when(accounts.getSession(anyString())).thenReturn(Optional.empty());
            inject(filter, "request", request);
            inject(filter, "env", Environment.TEST);
            Application.Config configApp = mock(Application.Config.class);
            when(configApp.domain()).thenReturn("example.com");
            inject(filter, "configApp", configApp);
            inject(filter, "accountStore", accounts);
            inject(filter, "projectStore", projects);
            inject(filter, "userStore", users);
            inject(filter, "authCookie", authCookie);
            inject(filter, "superAdminPredicate", superAdmin);
            inject(filter, "adminEmailVerification", verification);
        }

        void cookie(String name, String sessionId) {
            String wireName = "__Host-" + name;
            cookies.put(wireName, sessionId);
        }

        void session(String cookieName, String sessionId, String accountId, String email) {
            cookie(cookieName, sessionId);
            when(accounts.getSession(sessionId)).thenReturn(Optional.of(new AccountStore.AccountSession(
                    sessionId, accountId, email, Instant.now().plusSeconds(3600).getEpochSecond())));
            AccountStore.Account account = mock(AccountStore.Account.class);
            when(account.getAccountId()).thenReturn(accountId);
            when(account.getEmail()).thenReturn(email);
            when(account.getEmailVerified()).thenReturn(null); // Existing accounts retain their access.
            when(account.getStatus()).thenReturn(SubscriptionStatus.ACTIVE);
            when(accounts.getAccount(eq(accountId), anyBoolean())).thenReturn(Optional.of(account));
        }

        void userSession(String projectId) {
            cookies.put("cf_usr_auth_" + projectId, REGULAR_SESSION);
            when(users.getSession(REGULAR_SESSION)).thenReturn(Optional.of(new UserStore.UserSession(
                    REGULAR_SESSION, projectId, "user", Instant.now().plusSeconds(3600).getEpochSecond(), null)));
        }

        boolean hasUserSession(String projectId, String host) throws Exception {
            when(request.getServerName()).thenReturn(host);
            return authenticate(projectId).getUserPrincipal().getAuthenticatedUserSessionOpt().isPresent();
        }

        void project(String projectId, String accountId) {
            ProjectStore.Project project = mock(ProjectStore.Project.class);
            when(project.getAccountId()).thenReturn(accountId);
            when(project.isAdmin(anyString())).thenAnswer(call -> accountId.equals(call.getArgument(0)));
            when(projects.getProject(projectId, true)).thenReturn(Optional.of(project));
        }

        MultivaluedHashMap<String, String> headers() {
            MultivaluedHashMap<String, String> headers = new MultivaluedHashMap<>();
            headers.putSingle("Cookie", cookies.entrySet().stream()
                    .map(cookie -> cookie.getKey() + "=" + cookie.getValue())
                    .collect(java.util.stream.Collectors.joining("; ")));
            return headers;
        }

        ContainerRequestContext request(String path) {
            ContainerRequestContext request = mock(ContainerRequestContext.class);
            UriInfo uri = mock(UriInfo.class);
            when(uri.getPathParameters()).thenReturn(new MultivaluedHashMap<>());
            when(uri.getPath()).thenReturn(path); when(request.getMethod()).thenReturn("POST");
            when(request.getUriInfo()).thenReturn(uri); when(request.getHeaders()).thenReturn(headers());
            return request;
        }

        ExtendedSecurityContext authenticate(String projectId) throws Exception {
            ContainerRequestContext request = mock(ContainerRequestContext.class);
            UriInfo uri = mock(UriInfo.class);
            MultivaluedHashMap<String, String> path = new MultivaluedHashMap<>();
            if (projectId != null) path.putSingle("projectId", projectId);
            when(uri.getPathParameters()).thenReturn(path);
            when(request.getUriInfo()).thenReturn(uri);
            when(request.getHeaders()).thenReturn(headers());
            filter.filter(request);
            ArgumentCaptor<SecurityContext> context = ArgumentCaptor.forClass(SecurityContext.class);
            verify(request).setSecurityContext(context.capture());
            return (ExtendedSecurityContext) context.getValue();
        }
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
