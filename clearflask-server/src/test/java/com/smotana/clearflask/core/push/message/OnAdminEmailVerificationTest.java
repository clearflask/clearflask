// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.message;

import com.google.inject.Inject;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.core.push.provider.EmailService.Email;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.AdminEmailVerification;
import org.junit.Test;

import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Uses the real configuration system, which reports an unset string setting as null. */
public class OnAdminEmailVerificationTest extends AbstractTest {

    @Inject
    private OnAdminEmailVerification onAdminEmailVerification;
    @Inject
    private EmailTemplates emailTemplates;
    @Inject
    private AdminEmailVerification.Config config;
    @Inject
    private Application.Config configApp;

    @Override
    protected void configure() {
        super.configure();
        install(OnAdminEmailVerification.module());
        install(EmailTemplates.module());
        install(ConfigSystem.configModule(AdminEmailVerification.Config.class));
    }

    @Test(timeout = 10_000L)
    public void testUnsetOriginLinksToApplicationDomain() throws Exception {
        assertLink(config.origin(), "https://" + configApp.domain());
        assertLink("", "https://" + configApp.domain());
        assertLink(null, "https://" + configApp.domain());
    }

    @Test(timeout = 10_000L)
    public void testOriginOverride() throws Exception {
        assertLink("http://localhost:9080/", "http://localhost:9080");
    }

    private void assertLink(String originOverride, String expectedOrigin) {
        Account account = mock(Account.class);
        when(account.getAccountId()).thenReturn("owner");
        when(account.getEmail()).thenReturn("owner@example.test");
        when(account.getName()).thenReturn("Owner");
        Email email = onAdminEmailVerification.email(account, "owner:token", originOverride);
        String link = expectedOrigin + "/verify-email#token=owner%3Atoken";
        assertTrue(email.getContentText(), email.getContentText().contains(link));
        assertTrue(email.getContentHtml(), email.getContentHtml().contains(emailTemplates.escapeHtml(link)));
    }
}
