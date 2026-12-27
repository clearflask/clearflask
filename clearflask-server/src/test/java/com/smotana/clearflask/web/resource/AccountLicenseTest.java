// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.smotana.clearflask.api.model.AccountAdmin;
import com.smotana.clearflask.api.model.AccountUpdateAdmin;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.RemoteLicenseStore;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.AdminEmailVerification;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import org.junit.Test;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.*;

/** The license belongs to the whole instance, any account may otherwise be able to sign up on it. */
public class AccountLicenseTest {

    private final RemoteLicenseStore licenses = mock(RemoteLicenseStore.class);

    @Test
    public void regularAccountCannotApplyOrRemoveLicense() throws Exception {
        AccountResource resource = create(false);
        for (String key : new String[]{"stolen-key", ""}) {
            ApiException ex = assertThrows(ApiException.class, () -> resource.accountUpdateAdmin(
                    AccountUpdateAdmin.builder().applyLicenseKey(key).build()));
            assertEquals(Response.Status.FORBIDDEN, ex.getStatus());
        }
        verifyNoInteractions(licenses);
    }

    @Test
    public void superAdminCanRemoveLicense() throws Exception {
        AccountResource resource = create(true);
        resource.accountUpdateAdmin(AccountUpdateAdmin.builder().applyLicenseKey("").build());
        verify(licenses).clearLicense();
    }

    private AccountResource create(boolean isSuperAdmin) throws Exception {
        AccountStore.Account account = mock(AccountStore.Account.class);
        AccountAdmin accountAdmin = mock(AccountAdmin.class, RETURNS_DEEP_STUBS);
        when(account.toAccountAdmin(any(), any(), any(), any(), any())).thenReturn(accountAdmin);
        AccountStore accounts = mock(AccountStore.class);
        when(accounts.getAccount("account", false)).thenReturn(Optional.of(account));
        ExtendedPrincipal principal = mock(ExtendedPrincipal.class);
        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.of("account"));
        when(principal.getAuthenticatedSuperAccountIdOpt()).thenReturn(isSuperAdmin ? Optional.of("account") : Optional.empty());
        ExtendedSecurityContext context = mock(ExtendedSecurityContext.class);
        when(context.getUserPrincipal()).thenReturn(principal);

        AccountResource resource = new AccountResource();
        resource.securityContext = context;
        inject(resource, "env", Environment.PRODUCTION_SELF_HOST);
        inject(resource, "accountStore", accounts);
        inject(resource, "billing", mock(Billing.class));
        inject(resource, "remoteLicenseStore", licenses);
        AdminEmailVerification verification = mock(AdminEmailVerification.class);
        when(verification.mode()).thenReturn(AdminEmailVerification.Mode.mandatory);
        inject(resource, "adminEmailVerification", verification);
        return resource;
    }

    private static void inject(AccountResource resource, String name, Object value) throws Exception {
        Field field = AccountResource.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
