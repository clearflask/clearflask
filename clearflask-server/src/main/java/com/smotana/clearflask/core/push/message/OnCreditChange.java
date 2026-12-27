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
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.core.push.provider.BrowserPushService.BrowserPush;
import com.smotana.clearflask.core.push.provider.EmailService.Email;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.VoteStore.TransactionModel;
import com.smotana.clearflask.util.CreditViewUtil;
import com.smotana.clearflask.util.ProjectUtil;
import com.smotana.clearflask.web.Application;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.StringUtils;

import static com.google.common.base.Preconditions.checkArgument;
import static com.smotana.clearflask.core.push.NotificationServiceImpl.AUTH_TOKEN_PARAM_NAME;

@Slf4j
@Singleton
public class OnCreditChange {

    private static final int SUMMARY_MAX_LENGTH = 200;

    public interface Config {
        @DefaultValue("You were __action_type__ __amount__'")
        String subjectTemplate();

        @DefaultValue("Your account balance was __action_type__ __amount__ with description: \"__summary__\"")
        String template();
    }

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private EmailTemplates emailTemplates;
    @Inject
    private ProjectUtil projectUtil;

    private ImmutableMap<String, String> values(ConfigAdmin configAdmin, TransactionModel transaction, boolean forHtml) {
        String amountFormatted = emailTemplates.nameForEmail(CreditViewUtil.creditView(transaction.getAmount(), configAdmin.getUsers().getCredits()));
        String summarySanitized = StringUtils.abbreviate(emailTemplates.sanitize(transaction.getSummary()), SUMMARY_MAX_LENGTH);
        return ImmutableMap.of(
                "__action_type__", transaction.getAmount() >= 0 ? "credited" : "debited",
                "__amount__", forHtml ? emailTemplates.escapeHtml(amountFormatted) : amountFormatted,
                "__summary__", forHtml ? emailTemplates.escapeHtml(summarySanitized) : summarySanitized);
    }

    public Email email(ConfigAdmin configAdmin, UserModel user, TransactionModel transaction, String link, String authToken) {
        checkArgument(!Strings.isNullOrEmpty(user.getEmail()));

        // The amount format and summary are written by the project's admins, so the email itself has to say which project it comes from
        String projectName = emailTemplates.nameForEmail(projectUtil.getProjectName(configAdmin));
        String subject = "[" + projectName + "] " + emailTemplates.render(config.subjectTemplate(), values(configAdmin, transaction, false));
        String content = config.template();
        String origin = "Update from __project_name__, sent through ClearFlask.";

        link += "?" + AUTH_TOKEN_PARAM_NAME + "=" + authToken;
        String unsubscribeLink = Application.getUrlScheme(configApp) + ProjectStore.Project.getHostname(configAdmin, configApp) + "/account?" + AUTH_TOKEN_PARAM_NAME + "=" + authToken;
        String templateHtml = emailTemplates.render(emailTemplates.getNotificationTemplateHtml().replace("__CONTENT__", content + "<br><br>" + origin), ImmutableMap.<String, String>builder()
                .putAll(values(configAdmin, transaction, true))
                .put("__project_name__", emailTemplates.escapeHtml(projectName))
                .put("__BUTTON_TEXT__", "VIEW BALANCE")
                .put("__BUTTON_URL__", link)
                .put("__UNSUBSCRIBE_URL__", unsubscribeLink)
                .build());
        String templateText = emailTemplates.render(emailTemplates.getNotificationTemplateText().replace("__CONTENT__", content + "\n\n" + origin), ImmutableMap.<String, String>builder()
                .putAll(values(configAdmin, transaction, false))
                .put("__project_name__", projectName)
                .put("__BUTTON_TEXT__", "VIEW BALANCE")
                .put("__BUTTON_URL__", link)
                .put("__UNSUBSCRIBE_URL__", unsubscribeLink)
                .build());

        return new Email(
                user.getEmail(),
                subject,
                templateHtml,
                templateText,
                configAdmin.getProjectId(),
                "CREDIT_CHANGE",
                projectName
        );
    }

    public BrowserPush browserPush(ConfigAdmin configAdmin, UserModel user, TransactionModel transaction, String link, String authToken) {
        checkArgument(!Strings.isNullOrEmpty(user.getBrowserPushToken()));

        ImmutableMap<String, String> values = values(configAdmin, transaction, false);
        String subject = emailTemplates.render(config.subjectTemplate(), values);
        String content = emailTemplates.render(config.template(), values);

        return new BrowserPush(
                user.getBrowserPushToken(),
                subject,
                content,
                transaction.getProjectId(),
                user.getUserId(),
                link + "?" + AUTH_TOKEN_PARAM_NAME + "=" + authToken
        );
    }

    public String inAppDescription(ConfigAdmin configAdmin, UserModel user, TransactionModel transaction) {
        return emailTemplates.render(config.subjectTemplate(), values(configAdmin, transaction, false));
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(OnCreditChange.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
