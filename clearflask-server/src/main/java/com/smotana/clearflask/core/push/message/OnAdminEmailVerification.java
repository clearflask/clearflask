// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.message;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.smotana.clearflask.core.push.provider.EmailService.Email;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.web.Application;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

@Singleton
public class OnAdminEmailVerification {
    @Inject private Application.Config app;
    @Inject private EmailTemplates templates;

    public Email email(Account account, String compoundToken, String originOverride) {
        String origin = Strings.isNullOrEmpty(originOverride) ? Application.getUrlScheme(app) + app.domain() : originOverride;
        URI uri = URI.create(origin);
        if (uri.getHost() == null || (!"https".equals(uri.getScheme()) && !"http".equals(uri.getScheme()))
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || (uri.getPath() != null && !uri.getPath().isEmpty() && !"/".equals(uri.getPath()))) {
            throw new IllegalArgumentException("Verification origin must be an absolute HTTP(S) origin");
        }
        String link = origin.replaceAll("/+$", "") + "/verify-email#token="
                + URLEncoder.encode(compoundToken, StandardCharsets.UTF_8);
        String content = "<p>Hi __NAME__,</p><p>Verify your email address for your ClearFlask admin account.</p>"
                + "<p>Sign in to the account that requested this email, then confirm verification. Verification links expire; request a new email if this link no longer works.</p>"
                + "<p>If you did not create this account, ignore this email.</p>";
        String html = templates.render(templates.getNotificationNoUnsubTemplateHtml().replace("__CONTENT__", content), ImmutableMap.of(
                "__NAME__", templates.escapeHtml(templates.nameForEmail(account.getName())),
                "__BUTTON_TEXT__", "Verify email address",
                "__BUTTON_URL__", templates.escapeHtml(link)));
        String text = "Verify your email address for your ClearFlask admin account.\n\n"
                + "Sign in to the account that requested this email, then confirm verification. Verification links expire; request a new email if this link no longer works.\n\n"
                + link + "\n\nIf you did not create this account, ignore this email.";
        return new Email(account.getEmail(), "Verify your ClearFlask email address", html, text,
                account.getAccountId(), "ADMIN_EMAIL_VERIFICATION");
    }
    public static Module module() {
        return new AbstractModule() {
            @Override protected void configure() { bind(OnAdminEmailVerification.class).asEagerSingleton(); }
        };
    }
}
