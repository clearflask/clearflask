// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.smotana.clearflask.core.push.provider.EmailService;
import com.smotana.clearflask.core.push.provider.EmailService.Email;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.web.Application;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class ConfigUtilTest {

    private final ConfigUtil util = mock(ConfigUtil.class, CALLS_REAL_METHODS);

    @Before
    public void setup() {
        util.emailService = mock(EmailService.class);
        util.accountStore = mock(AccountStore.class);
        util.configApp = mock(Application.Config.class);
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getPlanid()).thenReturn("selfhost-licensed");
        when(account.getEmail()).thenReturn("admin@example.com");
        doAnswer(call -> {
            call.<Consumer<AccountStore.Account>>getArgument(0).accept(account);
            return null;
        }).when(util.accountStore).listAllAccounts(any());
        doReturn(Optional.of("license-key-value-1234")).when(util).getL();
    }

    @Test
    public void reportsWithoutPersonalInformation() {
        when(util.configApp.enableTelemetry()).thenReturn(true);
        doReturn(true).when(util).isInvalid(any());
        util.runner();
        ArgumentCaptor<Email> email = ArgumentCaptor.forClass(Email.class);
        verify(util.emailService).send(email.capture());
        assertFalse(email.getValue().getContentText(), email.getValue().getContentText().contains("admin@example.com"));
        assertFalse(email.getValue().getContentText(), email.getValue().getContentText().contains("license-key-value-1234"));
        assertTrue(email.getValue().getContentText(), email.getValue().getContentText().contains("license-"));
    }

    @Test
    public void nothingIsSentWithoutTelemetryOrWithValidLicense() {
        util.runner();
        verify(util, never()).isInvalid(any());
        when(util.configApp.enableTelemetry()).thenReturn(true);
        doReturn(false).when(util).isInvalid(any());
        util.runner();
        verifyNoInteractions(util.emailService);
    }
}
