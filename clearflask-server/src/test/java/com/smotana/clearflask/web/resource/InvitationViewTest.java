// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.InvitationModel;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Field;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class InvitationViewTest {

    private final AccountStore accounts = mock(AccountStore.class);
    private final ProjectStore projects = mock(ProjectStore.class);
    private final AccountStore.Account account = mock(AccountStore.Account.class);
    private final ExtendedPrincipal principal = mock(ExtendedPrincipal.class);
    private final AccountResource resource = new AccountResource();

    @Before
    public void setup() throws Exception {
        ExtendedSecurityContext context = mock(ExtendedSecurityContext.class);
        when(context.getUserPrincipal()).thenReturn(principal);
        resource.securityContext = context;
        inject("accountStore", accounts);
        inject("projectStore", projects);
        when(account.getAccountId()).thenReturn("me");
        when(account.getEmail()).thenReturn("Me@example.com");
        when(accounts.getAccount("me", true)).thenReturn(Optional.of(account));
        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.of("me"));
    }

    @Test
    public void tellsWhenSignedInWithAnotherEmail() {
        givenInvitation("someone@example.com", null);
        assertEquals(true, resource.accountViewInvitationAdmin("invitation").getIsForOtherAccount());
        givenInvitation("me@example.com", null);
        assertNull(resource.accountViewInvitationAdmin("invitation").getIsForOtherAccount());
        // Email changed after accepting
        givenInvitation("someone@example.com", "me");
        assertNull(resource.accountViewInvitationAdmin("invitation").getIsForOtherAccount());

        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.empty());
        givenInvitation("someone@example.com", null);
        assertNull(resource.accountViewInvitationAdmin("invitation").getIsForOtherAccount());
    }

    @Test
    public void goneInvitationIsNoLongerPending() {
        when(projects.getInvitation("invitation")).thenReturn(Optional.empty());
        when(account.getPendingInvitationId()).thenReturn("another");
        assertThrows(ApiException.class, () -> resource.accountViewInvitationAdmin("invitation"));
        verify(accounts, never()).clearPendingInvitation(any());

        when(account.getPendingInvitationId()).thenReturn("invitation");
        assertThrows(ApiException.class, () -> resource.accountViewInvitationAdmin("invitation"));
        verify(accounts).clearPendingInvitation("me");
    }

    private void givenInvitation(String email, String acceptedByAccountId) {
        when(projects.getInvitation("invitation")).thenReturn(Optional.of(new InvitationModel(
                "invitation", "project", email, "Invitee", "Project", acceptedByAccountId, Long.MAX_VALUE, "owner")));
    }

    private void inject(String name, Object value) throws Exception {
        Field field = AccountResource.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
