// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.smotana.clearflask.api.model.AccountDeleteSuperAdmin;
import com.smotana.clearflask.api.model.ProjectAdmin;
import com.smotana.clearflask.api.model.ProjectOwnerSwapSuperAdmin;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.api.model.UserUpdateAdmin;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.billing.PlanVerifyStore;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.billing.SelfHostBilling;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.web.util.ProjectAdminIds;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import com.smotana.clearflask.web.security.Sanitizer;
import org.junit.Test;
import org.mockito.InOrder;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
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
    public void adminsAreListedAndRemovedWithoutTheirAccountId() throws Exception {
        ProjectResource resource = new ProjectResource();
        ProjectStore projectStore = mock(ProjectStore.class);
        AccountStore accounts = mock(AccountStore.class);
        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        when(project.getAccountId()).thenReturn("owner");
        when(project.getModel().getAdminsAccountIds()).thenReturn(ImmutableSet.of("target"));
        when(projectStore.getProject(eq("shared"), anyBoolean())).thenReturn(Optional.of(project));
        when(projectStore.getInvitations("shared")).thenReturn(ImmutableList.of());
        for (String accountId : List.of("owner", "target")) {
            AccountStore.Account account = AccountStore.Account.builder().accountId(accountId).email(accountId + "@x.com").name(accountId)
                    .status(SubscriptionStatus.ACTIVE).planid("plan").created(Instant.EPOCH).projectIds(ImmutableSet.of())
                    .externalProjectIds(ImmutableSet.of()).digestOptOutForProjectIds(ImmutableSet.of()).build();
            when(accounts.getAccount(eq(accountId), anyBoolean())).thenReturn(Optional.of(account));
        }
        ServerSecret secret = mock(ServerSecret.class);
        when(secret.mac(any())).thenAnswer(call -> "id" + call.getArgument(0).hashCode());
        inject(resource, "projectAdminIds", new ProjectAdminIds(secret));
        inject(resource, "projectStore", projectStore);
        inject(resource, "accountStore", accounts);
        inject(resource, "userStore", mock(UserStore.class));

        List<ProjectAdmin> admins = resource.projectAdminsListAdmin("shared").getAdmins();
        assertEquals(2, admins.size());
        assertTrue(admins.stream().map(ProjectAdmin::getAccountId).noneMatch(List.of("owner", "target")::contains));

        for (String owner : List.of(admins.get(0).getAccountId(), "owner")) {
            assertThrows(ApiException.class, () -> resource.projectAdminsRemoveAdmin("shared", owner, null));
        }
        verify(projectStore, never()).removeAdmin(any(), any());
        resource.projectAdminsRemoveAdmin("shared", admins.get(1).getAccountId(), null);
        resource.projectAdminsRemoveAdmin("shared", "target", null);
        verify(projectStore, times(2)).removeAdmin("shared", "target");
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
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getEmail()).thenReturn("Bob@x.com");
        when(accounts.getAccount("target", false)).thenReturn(Optional.of(account));
        when(projectStore.getInvitations("shared")).thenReturn(ImmutableList.of(
                invitation("toTarget", " bob@x.com", null, "owner"),
                invitation("byTarget", "second@x.com", null, "target"),
                invitation("accepted", "bob@x.com", "target", "owner"),
                invitation("toOther", "carol@x.com", null, "owner"),
                invitation("legacy", "dave@x.com", null, null)));
        doThrow(new ConditionalCheckFailedException("gone")).when(projectStore).revokeInvitation("shared", "toTarget");
        inject(resource, "projectStore", projectStore);
        inject(resource, "accountStore", accounts);
        inject(resource, "userStore", users);

        resource.removeTeammate("shared", "target");

        verify(projectStore, times(2)).revokeInvitation(any(), any());
        InOrder order = inOrder(projectStore, users, accounts);
        order.verify(projectStore).removeAdmin("shared", "target");
        order.verify(projectStore).revokeInvitation("shared", "toTarget");
        order.verify(projectStore).revokeInvitation("shared", "byTarget");
        order.verify(users).setFormerTeammate(user, "target");
        order.verify(users).updateUser("shared", "user", UserUpdateAdmin.builder().isMod(false).build());
        order.verify(users).revokeSessions("shared", "user", Optional.empty());
        order.verify(accounts).removeExternalProject("target", "shared");
    }

    @Test
    public void invitationIsForNormalizedEmailAndOnlyCountsOnce() throws Exception {
        ExtendedPrincipal principal = mock(ExtendedPrincipal.class);
        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.of("owner"));
        ProjectResource resource = new ProjectResource() {
            @Override
            protected Optional<ExtendedPrincipal> getExtendedPrincipal() {
                return Optional.of(principal);
            }
        };
        ProjectStore projectStore = mock(ProjectStore.class);
        AccountStore accounts = mock(AccountStore.class);
        PlanVerifyStore plans = mock(PlanVerifyStore.class);
        AccountStore.Account owner = mock(AccountStore.Account.class);
        when(owner.getAccountId()).thenReturn("owner");
        when(owner.getEmail()).thenReturn("owner@x.com");
        when(owner.getName()).thenReturn("Owner");
        when(accounts.getAccount("owner", true)).thenReturn(Optional.of(owner));
        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        when(project.getAccountId()).thenReturn("owner");
        when(project.isAdmin("owner")).thenReturn(true);
        when(project.getModel().getAccountId()).thenReturn("owner");
        when(project.getModel().getAdminsAccountIds()).thenReturn(ImmutableSet.of());
        when(projectStore.getProject(eq("shared"), anyBoolean())).thenReturn(Optional.of(project));
        when(projectStore.getInvitations("shared")).thenReturn(ImmutableList.of(), ImmutableList.of(invitation("id", "bob@x.com", null, "owner")));
        when(projectStore.createInvitation(any(), any(), any(), any())).thenReturn(invitation("id", "bob@x.com", null, "owner"));
        inject(resource, "projectStore", projectStore);
        inject(resource, "accountStore", accounts);
        inject(resource, "planVerifyStore", plans);
        inject(resource, "notificationService", mock(NotificationService.class));
        resource.sanitizer = mock(Sanitizer.class);

        assertThrows(ApiException.class, () -> resource.projectAdminsInviteAdmin("shared", " Owner@x.com"));
        resource.projectAdminsInviteAdmin("shared", " bob@x.com");
        resource.projectAdminsInviteAdmin("shared", "Bob@x.com");

        verify(projectStore).createInvitation("shared", "bob@x.com", "Owner", "owner");
        verify(projectStore).createInvitation("shared", "Bob@x.com", "Owner", "owner");

        // Removed just now, the cache still lists them
        ProjectStore.Project projectCurrent = mock(ProjectStore.Project.class);
        when(projectStore.getProject("shared", false)).thenReturn(Optional.of(projectCurrent));
        assertEquals(Response.Status.FORBIDDEN, assertThrows(ApiException.class, () ->
                resource.projectAdminsInviteAdmin("shared", "second@x.com")).getStatus());
        verify(projectStore, times(2)).createInvitation(any(), any(), any(), any());
        verify(plans, times(1)).verifyTeammateInviteMeetsPlanRestrictions(any(), any(), eq(true));
    }

    @Test
    public void removingTeammateToleratesMissingPortalUser() throws Exception {
        ProjectResource resource = new ProjectResource();
        AccountStore accounts = mock(AccountStore.class);
        UserStore users = mock(UserStore.class);
        when(users.getUserByIdentifier(any(), any(), any())).thenThrow(new IllegalStateException("dangling"));
        ProjectStore projectStore = mock(ProjectStore.class);
        when(projectStore.getInvitations("shared")).thenReturn(ImmutableList.of());
        inject(resource, "projectStore", projectStore);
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

        InOrder order = inOrder(accounts, projects, projectStore);
        order.verify(accounts).addProject("next", "project");
        order.verify(accounts).removeProject("previous", "project");
        order.verify(projects).revokeInvitations("project", "previous");
        order.verify(projects).removePortalModerator("project", "previous");
        order.verify(projectStore).changeOwner("project", "next");
        order.verify(projects).restorePortalModerator("project", next);
        verifyNoMoreInteractions(projects);

        // Repeating it must not take the project away
        when(project.getAccountId()).thenReturn("next");
        resource.projectOwnerSwapSuperAdmin(ProjectOwnerSwapSuperAdmin.builder()
                .projectId("project").newOwnerAccountId("next").build());
        verify(accounts, times(2)).addProject("next", "project");
        verify(accounts, never()).removeProject("next", "project");
        verify(projectStore, times(1)).changeOwner(any(), any());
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
        when(projectStore.acceptInvitation("invitation", "target", Optional.empty())).thenReturn("shared");
        inject(resource, "accountStore", accounts);
        inject(resource, "projectStore", projectStore);
        inject(resource, "projectResource", projects);

        assertEquals("shared", resource.accountAcceptInvitationAdmin("invitation").getProjectId());

        InOrder order = inOrder(accounts, projects);
        order.verify(accounts).addExternalProject("target", "shared");
        order.verify(projects).restorePortalModerator("shared", account);
    }

    private static ProjectStore.InvitationModel invitation(String id, String email, String acceptedBy, String inviter) {
        return new ProjectStore.InvitationModel(id, "shared", email, "name", null, acceptedBy, Long.MAX_VALUE, inviter);
    }

    private static void inject(Object resource, String name, Object value) throws Exception {
        Class<?> clazz = resource.getClass().isAnonymousClass() ? resource.getClass().getSuperclass() : resource.getClass();
        Field field = clazz.getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
