// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.message;

import com.google.common.collect.ImmutableMap;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.core.push.provider.EmailService.Email;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.web.Application;
import lombok.extern.slf4j.Slf4j;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

@Slf4j
@Singleton
public class OnAdminForgotPassword {

    public interface Config {
        @DefaultValue("Reset your password")
        String subjectTemplate();

        @DefaultValue("<p>Hi __NAME__,</p>"
                + "<p>We received a request to reset your ClearFlask password.</p>"
                + "<p>Click the button below to reset your password. This link will expire in 15 minutes.</p>"
                + "<p>If you didn't request this, you can safely ignore this email.</p>"
                + "<p>ClearFlask Team</p>")
        String contentHtml();

        @DefaultValue("Hi __NAME__,"
                + "\n\nWe received a request to reset your ClearFlask password."
                + "\n\nClick the link below to reset your password. This link will expire in 15 minutes."
                + "\n\nIf you didn't request this, you can safely ignore this email."
                + "\n\nClearFlask Team")
        String contentText();

        @DefaultValue("How to sign in to ClearFlask")
        String oauthSubjectTemplate();

        @DefaultValue("<p>Hi __NAME__,</p>"
                + "<p>We received a request to reset your ClearFlask password, but your account does not have one. You sign in with Google or GitHub instead.</p>"
                + "<p>Click the button below and choose the one you signed up with.</p>"
                + "<p>If you didn't request this, you can safely ignore this email.</p>"
                + "<p>ClearFlask Team</p>")
        String oauthContentHtml();

        @DefaultValue("Hi __NAME__,"
                + "\n\nWe received a request to reset your ClearFlask password, but your account does not have one. You sign in with Google or GitHub instead."
                + "\n\nOpen the link below and choose the one you signed up with."
                + "\n\nIf you didn't request this, you can safely ignore this email."
                + "\n\nClearFlask Team")
        String oauthContentText();
    }

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private EmailTemplates emailTemplates;

    public Email email(Account account, String link, String resetToken) {
        // In the fragment, so the token is not sent to servers or included in referrers
        String fullLink = link + "#token=" + URLEncoder.encode(resetToken, StandardCharsets.UTF_8);
        return email(account, config.subjectTemplate(), config.contentHtml(), config.contentText(), "Reset Password", fullLink, "ADMIN_FORGOT_PASSWORD");
    }

    /** Sent instead if the account only signs in with a provider. */
    public Email emailOauth(Account account, String link) {
        return email(account, config.oauthSubjectTemplate(), config.oauthContentHtml(), config.oauthContentText(), "Sign in", link, "ADMIN_FORGOT_PASSWORD_OAUTH");
    }

    private Email email(Account account, String subject, String contentHtml, String contentText, String buttonText, String buttonUrl, String typeTag) {
        String nameSanitized = emailTemplates.nameForEmail(account.getName());
        String templateHtml = emailTemplates.render(emailTemplates.getNotificationNoUnsubTemplateHtml().replace("__CONTENT__", contentHtml), ImmutableMap.<String, String>builder()
                .put("__NAME__", emailTemplates.escapeHtml(nameSanitized))
                .put("__BUTTON_TEXT__", buttonText)
                .put("__BUTTON_URL__", buttonUrl)
                .build());
        String templateText = emailTemplates.render(emailTemplates.getNotificationNoUnsubTemplateText().replace("__CONTENT__", contentText), ImmutableMap.<String, String>builder()
                .put("__NAME__", nameSanitized)
                .put("__BUTTON_TEXT__", buttonText)
                .put("__BUTTON_URL__", buttonUrl)
                .build());

        return new Email(
                account.getEmail(),
                subject,
                templateHtml,
                templateText,
                account.getAccountId(),
                typeTag
        );
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(OnAdminForgotPassword.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
