// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.message;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.billing.PlanStore;
import com.smotana.clearflask.core.push.provider.EmailService.Email;
import com.smotana.clearflask.store.AccountStore.Account;
import lombok.extern.slf4j.Slf4j;

import static com.google.common.base.Preconditions.checkArgument;

@Slf4j
@Singleton
public class OnAccountSignup {

    public interface Config {
        @DefaultValue("__NAME__ welcome to ClearFlask")
        String subject();

        @DefaultValue("<p>Hello __NAME__,</p>"
                + "<p>Thank you for signing up for the __PLAN_NAME__!</p>"
                + "<p>Here’s some helpful tips to help you get the most out of ClearFlask:</p>"
                + "<ul>"
                + "<li>Share a link to ClearFlask with your users and watch the new ideas roll in!</li>"
                + "<li>Start setting up your Product Roadmap and let your users see what you're up to.</li>"
                + "<li>Turn on email notifications so you don’t miss important feedback, or wait for the weekly summary digest email.</li>"
                + "</ul>"
                + "<p>If you have any questions or need assistance at any time, simply reply to this email to get in touch.</p>")
        String contentHtml();

        @DefaultValue("Hello __NAME__,\n\n"
                + "Thank you for signing up for the __PLAN_NAME__!\n"
                + "Here’s some helpful tips to help you get the most out of ClearFlask:\n\n"
                + " - Share a link to ClearFlask with your users and watch the new ideas roll in!\n"
                + " - Start setting up your Product Roadmap and let your users see what you're up to.\n"
                + " - Turn on email notifications so you don’t miss important feedback, or wait for the weekly summary digest email.\n"
                + "\nIf you have any questions or need assistance at any time, simply reply to this email to get in touch.")
        String contentText();
    }

    @Inject
    private Config config;
    @Inject
    private EmailTemplates emailTemplates;
    @Inject
    private PlanStore planStore;

    public Email email(Account account, String link) {
        checkArgument(!Strings.isNullOrEmpty(account.getEmail()));

        String subject = config.subject();
        String contentHtml = config.contentHtml();
        String contentText = config.contentText();
        String nameSanitized = emailTemplates.nameForEmail(account.getName());
        String planName = planStore.prettifyPlanName(account.getPlanid());
        subject = emailTemplates.render(subject, ImmutableMap.of("__NAME__", nameSanitized));

        String templateHtml = emailTemplates.render(emailTemplates.getNotificationNoUnsubLargeTemplateHtml().replace("__CONTENT__", contentHtml), ImmutableMap.<String, String>builder()
                .put("__NAME__", emailTemplates.escapeHtml(nameSanitized))
                .put("__PLAN_NAME__", emailTemplates.escapeHtml(planName))
                .put("__BUTTON_TEXT__", "Dashboard")
                .put("__BUTTON_URL__", link)
                .build());
        String templateText = emailTemplates.render(emailTemplates.getNotificationNoUnsubTemplateText().replace("__CONTENT__", contentText), ImmutableMap.<String, String>builder()
                .put("__NAME__", nameSanitized)
                .put("__PLAN_NAME__", planName)
                .put("__BUTTON_TEXT__", "Dashboard")
                .put("__BUTTON_URL__", link)
                .build());

        return new Email(
                account.getEmail(),
                subject,
                templateHtml,
                templateText,
                account.getAccountId(),
                "ACCOUNT_SIGNUP"
        );
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(OnAccountSignup.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
