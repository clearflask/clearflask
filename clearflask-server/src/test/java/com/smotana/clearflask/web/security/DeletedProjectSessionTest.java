// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.ModelUtil;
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
import java.util.Map;
import java.util.Optional;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

public class DeletedProjectSessionTest {

    private static final String PROJECT_ID = "project";
    private static final String SESSION_ID = "11111111111111111111111111111111";

    private final AuthenticationFilter filter = new AuthenticationFilter();
    private final ProjectStore projectStore = mock(ProjectStore.class);
    private final ProjectStore.Project project = mock(ProjectStore.Project.class);

    @Before
    public void setup() throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");
        AuthCookie authCookie = mock(AuthCookie.class);
        when(authCookie.wireName(anyString())).thenAnswer(call -> call.getArgument(0));
        UserStore userStore = mock(UserStore.class);
        UserStore.UserSession session = mock(UserStore.UserSession.class);
        when(session.getProjectId()).thenReturn(PROJECT_ID);
        when(session.getUserId()).thenReturn("user");
        when(userStore.getSession(SESSION_ID)).thenReturn(Optional.of(session));
        when(userStore.getUser(PROJECT_ID, "user")).thenReturn(Optional.of(mock(UserStore.UserModel.class)));
        when(project.getVersionedConfigAdmin()).thenReturn(ModelUtil.createEmptyConfig(PROJECT_ID));
        inject(filter, "request", request);
        inject(filter, "env", Environment.TEST);
        inject(filter, "accountStore", mock(AccountStore.class));
        inject(filter, "projectStore", projectStore);
        inject(filter, "userStore", userStore);
        inject(filter, "authCookie", authCookie);
        inject(filter, "superAdminPredicate", mock(SuperAdminPredicate.class));
        inject(filter, "adminEmailVerification", mock(AdminEmailVerification.class));
    }

    @Test
    public void sessionWorksWhileProjectExists() throws Exception {
        when(projectStore.getProject(PROJECT_ID, true)).thenReturn(Optional.of(project));
        assertPortalAccess(true, authenticate());
    }

    @Test
    public void sessionWorksWhenOnlyTheCacheMissesTheProject() throws Exception {
        when(projectStore.getProject(PROJECT_ID, true)).thenReturn(Optional.empty());
        when(projectStore.getProject(PROJECT_ID, false)).thenReturn(Optional.of(project));
        SecurityContext context = authenticate();
        assertTrue(context.isUserInRole(Role.PROJECT_USER));
        assertTrue(context.isUserInRole(Role.PROJECT_ANON));
    }

    @Test
    public void sessionIsRefusedOnceProjectIsDeleted() throws Exception {
        when(projectStore.getProject(anyString(), anyBoolean())).thenReturn(Optional.empty());
        assertPortalAccess(false, authenticate());
    }

    @Test
    public void portalIsRefusedWhileProjectIsBeingDeleted() throws Exception {
        when(project.isDeleting()).thenReturn(true);
        when(projectStore.getProject(anyString(), anyBoolean())).thenReturn(Optional.of(project));
        assertPortalAccess(false, authenticate());
    }

    private void assertPortalAccess(boolean expected, SecurityContext context) {
        assertEquals(expected, context.isUserInRole(Role.PROJECT_USER));
        assertEquals(expected, context.isUserInRole(Role.PROJECT_ANON));
    }

    private SecurityContext authenticate() throws Exception {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        UriInfo uri = mock(UriInfo.class);
        MultivaluedHashMap<String, String> path = new MultivaluedHashMap<>();
        path.putSingle("projectId", PROJECT_ID);
        when(uri.getPathParameters()).thenReturn(path);
        when(request.getUriInfo()).thenReturn(uri);
        String cookieName = UserResource.USER_AUTH_COOKIE_NAME_PREFIX + PROJECT_ID;
        MultivaluedHashMap<String, String> headers = new MultivaluedHashMap<>();
        headers.putSingle("Cookie", cookieName + "=" + SESSION_ID);
        when(request.getHeaders()).thenReturn(headers);
        filter.filter(request);
        ArgumentCaptor<SecurityContext> context = ArgumentCaptor.forClass(SecurityContext.class);
        verify(request).setSecurityContext(context.capture());
        return context.getValue();
    }
}
