// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.collect.ImmutableMap;
import com.smotana.clearflask.api.model.Onboarding;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.web.resource.UserResource;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.container.ContainerRequestContext;
import javax.ws.rs.core.Cookie;
import javax.ws.rs.core.MultivaluedHashMap;
import javax.ws.rs.core.SecurityContext;
import javax.ws.rs.core.UriInfo;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Optional;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** A session does not grant anything once its user is deleted, other than what anyone can do. */
public class UserSessionExistenceTest {
    private static final String SESSION = "11111111111111111111111111111111";

    private final AuthenticationFilter filter = new AuthenticationFilter();
    private final UserStore users = mock(UserStore.class);
    private final ProjectStore projects = mock(ProjectStore.class);

    @Before
    public void setup() throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");
        when(users.getSession(SESSION)).thenReturn(Optional.of(new UserStore.UserSession(
                SESSION, "project", "user", Instant.now().plusSeconds(3600).getEpochSecond(), null)));
        AuthCookie authCookie = mock(AuthCookie.class);
        when(authCookie.wireName(anyString())).thenAnswer(call -> call.getArgument(0));
        inject("request", request);
        inject("env", Environment.TEST);
        inject("accountStore", mock(AccountStore.class));
        inject("projectStore", projects);
        inject("userStore", users);
        inject("authCookie", authCookie);
    }

    @Test
    public void deletedUserLosesPrivateProject() throws Exception {
        visibility(Onboarding.VisibilityEnum.PRIVATE);
        when(users.getUser("project", "user")).thenReturn(Optional.empty());
        ExtendedSecurityContext context = authenticate();
        assertFalse(context.isUserInRole(Role.PROJECT_ANON));
        assertFalse(context.isUserInRole(Role.PROJECT_USER));
        assertFalse(context.isUserInRole(Role.PROJECT_MODERATOR));
    }

    @Test
    public void deletedUserIsAnonymousOnPublicProject() throws Exception {
        visibility(Onboarding.VisibilityEnum.PUBLIC);
        when(users.getUser("project", "user")).thenReturn(Optional.empty());
        ExtendedSecurityContext context = authenticate();
        assertTrue(context.isUserInRole(Role.PROJECT_ANON));
        verify(users, never()).getUser(any(), any());
        assertFalse(context.isUserInRole(Role.PROJECT_USER));
    }

    @Test
    public void existingUserKeepsAccess() throws Exception {
        visibility(Onboarding.VisibilityEnum.PRIVATE);
        when(users.getUser("project", "user")).thenReturn(Optional.of(mock(UserStore.UserModel.class)));
        ExtendedSecurityContext context = authenticate();
        assertTrue(context.isUserInRole(Role.PROJECT_ANON));
        assertTrue(context.isUserInRole(Role.PROJECT_USER));
        verify(users, times(1)).getUser(any(), any());
    }

    private void visibility(Onboarding.VisibilityEnum visibility) {
        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        when(project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getVisibility()).thenReturn(visibility);
        when(projects.getProject("project", true)).thenReturn(Optional.of(project));
    }

    private ExtendedSecurityContext authenticate() throws Exception {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        UriInfo uri = mock(UriInfo.class);
        MultivaluedHashMap<String, String> path = new MultivaluedHashMap<>();
        path.putSingle("projectId", "project");
        when(uri.getPathParameters()).thenReturn(path);
        when(request.getUriInfo()).thenReturn(uri);
        String cookieName = UserResource.USER_AUTH_COOKIE_NAME_PREFIX + "project";
        MultivaluedHashMap<String, String> headers = new MultivaluedHashMap<>();
        headers.putSingle("Cookie", cookieName + "=" + SESSION);
        when(request.getHeaders()).thenReturn(headers);
        when(request.getHeaderString("Cookie")).thenReturn(cookieName + "=" + SESSION);
        filter.filter(request);
        ArgumentCaptor<SecurityContext> context = ArgumentCaptor.forClass(SecurityContext.class);
        verify(request).setSecurityContext(context.capture());
        return (ExtendedSecurityContext) context.getValue();
    }

    private void inject(String name, Object value) throws Exception {
        Field field = AuthenticationFilter.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(filter, value);
    }
}
