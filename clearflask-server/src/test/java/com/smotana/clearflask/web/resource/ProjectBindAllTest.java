// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.VersionedConfigAdmin;
import com.smotana.clearflask.core.push.provider.BrowserPushService;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.security.AuthCookie;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import com.smotana.clearflask.web.security.Sanitizer;
import org.junit.Before;
import org.junit.Test;

import javax.ws.rs.core.HttpHeaders;
import javax.ws.rs.core.SecurityContext;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static com.smotana.clearflask.web.resource.ProjectResource.NEW_SESSIONS_PER_RESPONSE_MAX;
import static com.smotana.clearflask.web.resource.ProjectResource.USER_COOKIES_MAX;
import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class ProjectBindAllTest {

    private static final int PROJECT_COUNT = NEW_SESSIONS_PER_RESPONSE_MAX + 5;

    private final ProjectResource resource = new ProjectResource();
    private final HttpHeaders headers = mock(HttpHeaders.class);
    private final AuthCookie authCookie = mock(AuthCookie.class);

    @Before
    public void setup() throws Exception {
        ExtendedPrincipal principal = mock(ExtendedPrincipal.class);
        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.of("account"));
        resource.securityContext = mock(SecurityContext.class);
        when(resource.securityContext.getUserPrincipal()).thenReturn(principal);
        resource.sanitizer = mock(Sanitizer.class);

        ImmutableSet<String> projectIds = IntStream.range(0, PROJECT_COUNT).mapToObj(i -> "p" + i).collect(ImmutableSet.toImmutableSet());
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getAccountId()).thenReturn("account");
        when(account.getProjectIds()).thenReturn(projectIds);
        when(account.getExternalProjectIds()).thenReturn(ImmutableSet.of());
        AccountStore accountStore = mock(AccountStore.class);
        when(accountStore.getAccount(eq("account"), anyBoolean())).thenReturn(Optional.of(account));

        VersionedConfigAdmin config = ModelUtil.createEmptyConfig("project");
        ImmutableSet<ProjectStore.Project> projects = projectIds.stream().map(projectId -> {
            ProjectStore.Project project = mock(ProjectStore.Project.class);
            when(project.getProjectId()).thenReturn(projectId);
            when(project.getAccountId()).thenReturn("account");
            when(project.getVersionedConfigAdmin()).thenReturn(config);
            return project;
        }).collect(ImmutableSet.toImmutableSet());
        ProjectStore projectStore = mock(ProjectStore.class);
        when(projectStore.getProjects(any(), anyBoolean())).thenReturn(projects);

        UserModel user = MockModelUtil.getRandomUser();
        UserStore userStore = mock(UserStore.class);
        when(userStore.getSession(any())).thenReturn(Optional.empty());
        when(userStore.accountCreateOrGet(any(), any())).thenReturn(user);
        when(userStore.createSession(any(), anyLong(), anyBoolean())).thenReturn(new UserSession("session", "project", "user", 1L, null));
        when(authCookie.wireName(any())).thenAnswer(call -> "__Host-" + call.getArgument(0));
        UserResource.Config configUserResource = mock(UserResource.Config.class);
        when(configUserResource.sessionExpiry()).thenReturn(Duration.ofDays(1));

        inject(resource, "headers", headers);
        inject(resource, "authCookie", authCookie);
        inject(resource, "accountStore", accountStore);
        inject(resource, "projectStore", projectStore);
        inject(resource, "userStore", userStore);
        inject(resource, "configUserResource", configUserResource);
        inject(resource, "browserPushService", mock(BrowserPushService.class));
    }

    @Test
    public void projectsBeyondLimitAreReportedAsPending() {
        assertEquals(PROJECT_COUNT - NEW_SESSIONS_PER_RESPONSE_MAX, bindAndCountPending());
        verify(authCookie, times(NEW_SESSIONS_PER_RESPONSE_MAX)).setAuthCookie(any(), any(), any(), any(), anyLong());
    }

    @Test
    public void outdatedCookieIsReplacedEvenIfThereAreTooMany() {
        when(headers.getRequestHeader(HttpHeaders.COOKIE)).thenReturn(ImmutableList.of(IntStream.range(0, USER_COOKIES_MAX)
                .mapToObj(i -> "__Host-cf_usr_auth_" + (i == 0 ? "p7" : "other" + i) + "=outdated")
                .collect(Collectors.joining("; "))));
        assertEquals(PROJECT_COUNT - 1, bindAndCountPending());
        verify(authCookie).setAuthCookie(any(), any(), eq("cf_usr_auth_p7"), any(), anyLong());
        verify(authCookie, times(1)).setAuthCookie(any(), any(), any(), any(), anyLong());
    }

    private long bindAndCountPending() {
        return resource.configGetAllAndUserBindAllAdmin().getByProjectId().values().stream()
                .map(result -> result.getIsSignInPending())
                .filter(Objects::nonNull)
                .count();
    }
}
