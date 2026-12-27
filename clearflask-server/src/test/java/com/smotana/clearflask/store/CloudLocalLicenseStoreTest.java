// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.billing.Billing;
import org.junit.Test;

import java.time.Instant;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class CloudLocalLicenseStoreTest {

    @Test
    public void licenseIsValidWhileAccountIsActive() {
        CloudLocalLicenseStore store = new CloudLocalLicenseStore();
        store.accountStore = mock(AccountStore.class);
        store.billing = mock(Billing.class);
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getPlanid()).thenReturn("selfhost-monthly2");
        when(account.getCreated()).thenReturn(Instant.EPOCH);
        when(store.accountStore.getAccount(any(), anyBoolean())).thenReturn(Optional.of(account));

        String license = store.getLicense("account");
        for (SubscriptionStatus status : SubscriptionStatus.values()) {
            when(account.getStatus()).thenReturn(status);
            assertEquals(status.name(), Billing.SUBSCRIPTION_STATUS_ACTIVE_ENUMS.contains(status),
                    store.validateLicenseLocally(license, "127.0.0.1", Optional.empty()));
        }
    }
}
