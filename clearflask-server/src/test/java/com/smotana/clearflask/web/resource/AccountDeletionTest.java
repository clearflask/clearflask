// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.smotana.clearflask.api.model.AccountDeleteSuperAdmin;
import com.smotana.clearflask.api.model.ProjectOwnerSwapSuperAdmin;
import com.smotana.clearflask.api.model.UserUpdateAdmin;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.billing.SelfHostBilling;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import org.junit.Test;
import org.mockito.InOrder;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.*;

public class AccountDeletionTest {

    @Test
    public void closesBillingBeforeDeletingAnything() throws Exception {
        AccountResource resource = new AccountResource();
        AccountStore accounts = mock(AccountStore.class);
        Billing billing = mock(Billing.class);
        ProjectResource projects = mock(ProjectResource.class);
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getAccountId()).thenReturn("target");
        when(account.getProjectIds()).thenReturn(ImmutableSet.of("owned"));
        when(account.getExternalProjectIds()).thenReturn(ImmutableSet.of("gone", "shared"));
        doThrow(new ConditionalCheckFailedException("missing")).when(projects).removeTeammate("gone", "target");
        when(accounts.getAccount("target", true)).thenReturn(Optional.of(account));
        inject(resource, "accountStore", accounts);
        inject(resource, "billing", billing);
        inject(resource, "projectResource", projects);

        resource.accountDeleteSuperAdmin(new AccountDeleteSuperAdmin(List.of("target")));

        InOrder order = inOrder(projects, billing, accounts);
        order.verify(billing).closeAccount("target");
        order.verify(projects).projectDeleteAdmin(account, "owned");
        order.verify(projects).removeTeammate("shared", "target");
        order.verify(accounts).deleteAccount("target");
    }

    @Test
    public void failureToCancelSubscriptionKeepsEverything() throws Exception {
        AccountResource resource = new AccountResource();
        AccountStore accounts = mock(AccountStore.class);
        Billing billing = mock(Billing.class);
        ProjectResource projects = mock(ProjectResource.class);
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getAccountId()).thenReturn("target");
        when(account.getProjectIds()).thenReturn(ImmutableSet.of("owned"));
        when(account.getExternalProjectIds()).thenReturn(ImmutableSet.of("shared"));
        when(accounts.getAccount("target", true)).thenReturn(Optional.of(account));
        doThrow(new RuntimeException("unavailable")).when(billing).closeAccount("target");
        inject(resource, "accountStore", accounts);
        inject(resource, "billing", billing);
        inject(resource, "projectResource", projects);

        assertThrows(RuntimeException.class, () ->
                resource.accountDeleteSuperAdmin(new AccountDeleteSuperAdmin(List.of("target"))));
        verifyNoInteractions(projects);
        verify(accounts, never()).deleteAccount(any());
    }

    @Test
    public void selfHostAccountCanBeClosed() {
        new SelfHostBilling().closeAccount("target");
    }

    @Test
    public void failureToRemoveTeammateAccessKeepsAccount() throws Exception {
        AccountResource resource = new AccountResource();
        AccountStore accounts = mock(AccountStore.class);
        ProjectResource projects = mock(ProjectResource.class);
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getAccountId()).thenReturn("target");
        when(account.getProjectIds()).thenReturn(ImmutableSet.of());
        when(account.getExternalProjectIds()).thenReturn(ImmutableSet.of("shared"));
        when(accounts.getAccount("target", true)).thenReturn(Optional.of(account));
        doThrow(new RuntimeException("unavailable")).when(projects).removeTeammate("shared", "target");
        inject(resource, "accountStore", accounts);
        inject(resource, "billing", mock(Billing.class));
        inject(resource, "projectResource", projects);

        assertThrows(RuntimeException.class, () ->
                resource.accountDeleteSuperAdmin(new AccountDeleteSuperAdmin(List.of("target"))));
        verify(accounts, never()).deleteAccount(any());
    }

    @Test
    public void removingTeammateDemotesPortalUserAndEndsItsSessions() throws Exception {
        ProjectResource resource = new ProjectResource();
        ProjectStore projectStore = mock(ProjectStore.class);
        AccountStore accounts = mock(AccountStore.class);
        UserStore users = mock(UserStore.class);
        UserStore.UserModel user = mock(UserStore.UserModel.class);
        when(user.getUserId()).thenReturn("user");
        when(user.getIsMod()).thenReturn(true);
        when(users.getUserByIdentifier("shared", UserStore.IdentifierType.GUID, "target")).thenReturn(Optional.of(user));
        inject(resource, "projectStore", projectStore);
        inject(resource, "accountStore", accounts);
        inject(resource, "userStore", users);

        resource.removeTeammate("shared", "target");

        InOrder order = inOrder(projectStore, users, accounts);
        order.verify(projectStore).removeAdmin("shared", "target");
        order.verify(users).updateUser("shared", "user", UserUpdateAdmin.builder().isMod(false).build());
        order.verify(users).revokeSessions("shared", "user", Optional.empty());
        order.verify(accounts).removeExternalProject("target", "shared");
    }

    @Test
    public void removingTeammateToleratesMissingPortalUser() throws Exception {
        ProjectResource resource = new ProjectResource();
        AccountStore accounts = mock(AccountStore.class);
        UserStore users = mock(UserStore.class);
        when(users.getUserByIdentifier(any(), any(), any())).thenThrow(new IllegalStateException("dangling"));
        inject(resource, "projectStore", mock(ProjectStore.class));
        inject(resource, "accountStore", accounts);
        inject(resource, "userStore", users);

        resource.removeTeammate("shared", "target");

        verify(accounts).removeExternalProject("target", "shared");
    }

    @Test
    public void ownerSwapDemotesPreviousOwner() throws Exception {
        AccountResource resource = new AccountResource();
        AccountStore accounts = mock(AccountStore.class);
        ProjectStore projectStore = mock(ProjectStore.class);
        ProjectResource projects = mock(ProjectResource.class);
        AccountStore.Account previous = mock(AccountStore.Account.class);
        AccountStore.Account next = mock(AccountStore.Account.class);
        when(previous.getAccountId()).thenReturn("previous");
        when(previous.getProjectIds()).thenReturn(ImmutableSet.of("project"));
        when(next.getAccountId()).thenReturn("next");
        when(next.getExternalProjectIds()).thenReturn(ImmutableSet.of());
        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        when(project.getProjectId()).thenReturn("project");
        when(project.getAccountId()).thenReturn("previous");
        when(project.getModel().getAdminsAccountIds()).thenReturn(ImmutableSet.of());
        when(projectStore.getProject("project", false)).thenReturn(Optional.of(project));
        when(projectStore.changeOwner("project", "next")).thenReturn(project);
        when(accounts.getAccount("previous", false)).thenReturn(Optional.of(previous));
        when(accounts.getAccount("next", false)).thenReturn(Optional.of(next));
        when(accounts.removeProject("previous", "project")).thenReturn(
                new AccountStore.AccountAndIndexingFuture(previous, Futures.immediateFuture(null)));
        when(accounts.addProject("next", "project")).thenReturn(
                new AccountStore.AccountAndIndexingFuture(next, Futures.immediateFuture(null)));
        inject(resource, "accountStore", accounts);
        inject(resource, "projectStore", projectStore);
        inject(resource, "projectResource", projects);

        resource.projectOwnerSwapSuperAdmin(ProjectOwnerSwapSuperAdmin.builder()
                .projectId("project").newOwnerAccountId("next").build());

        InOrder order = inOrder(projects);
        order.verify(projects).removePortalModerator("project", "previous");
        order.verify(projects).restorePortalModerator("project", next);
        verifyNoMoreInteractions(projects);
    }

    @Test
    public void acceptingInvitationRestoresPortalModerator() throws Exception {
        AccountStore accounts = mock(AccountStore.class);
        ProjectStore projectStore = mock(ProjectStore.class);
        ProjectResource projects = mock(ProjectResource.class);
        AccountStore.Account account = mock(AccountStore.Account.class);
        ExtendedPrincipal principal = mock(ExtendedPrincipal.class);
        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.of("target"));
        AccountResource resource = new AccountResource() {
            @Override
            protected Optional<ExtendedPrincipal> getExtendedPrincipal() {
                return Optional.of(principal);
            }
        };
        when(accounts.getAccount("target", false)).thenReturn(Optional.of(account));
        when(projectStore.acceptInvitation("invitation", "target")).thenReturn("shared");
        inject(resource, "accountStore", accounts);
        inject(resource, "projectStore", projectStore);
        inject(resource, "projectResource", projects);

        assertEquals("shared", resource.accountAcceptInvitationAdmin("invitation").getProjectId());

        InOrder order = inOrder(accounts, projects);
        order.verify(accounts).addExternalProject("target", "shared");
        order.verify(projects).restorePortalModerator("shared", account);
    }

    private static void inject(Object resource, String name, Object value) throws Exception {
        Class<?> clazz = resource.getClass().isAnonymousClass() ? resource.getClass().getSuperclass() : resource.getClass();
        Field field = clazz.getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
