// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.message;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.IdeaStatus;
import com.smotana.clearflask.core.push.provider.BrowserPushService.BrowserPush;
import com.smotana.clearflask.core.push.provider.EmailService.Email;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.web.Application;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.StringUtils;

import java.util.Optional;

import static com.google.common.base.Preconditions.checkArgument;
import static com.smotana.clearflask.core.push.NotificationServiceImpl.AUTH_TOKEN_PARAM_NAME;

@Slf4j
@Singleton
public class OnStatusOrResponseChange {

    public enum SubscriptionAction {
        FUNDED("voted on"),
        VOTED("funded"),
        EXPRESSED("reacted to");

        private final String actionString;

        SubscriptionAction(String actionString) {
            this.actionString = actionString;
        }

        public String getActionString() {
            return actionString;
        }
    }

    /**
     * Statuses created from a template are named by a key which is translated by the frontend.
     */
    private static final ImmutableMap<String, String> LABEL_BY_TEMPLATE_STATUS_NAME = ImmutableMap.<String, String>builder()
            .put("new", "New")
            .put("considering", "Considering")
            .put("accepted", "Accepted")
            .put("closed", "Closed")
            .put("ideas", "Ideas")
            .put("later", "Later")
            .put("next", "Next")
            .put("now", "Now")
            .put("completed", "Completed")
            .put("cancelled", "Cancelled")
            .build();

    public interface Config {
        @DefaultValue("'__title__' marked __status__")
        String statusChangedSubjectTemplate();

        @DefaultValue("A post you __subscription_action__, __title__ is marked __status__")
        String statusChangedTemplate();

        @DefaultValue("'__title__' has a response")
        String responseSubjectTemplate();

        @DefaultValue("A post you __subscription_action__, __title__ has a new response __response__")
        String responseTemplate();

        @DefaultValue("'__title__' marked __status__ with a response")
        String statusChangeAndResponseSubjectTemplate();

        @DefaultValue("A post you __subscription_action__, __title__ is marked __status__ with a response __response__")
        String statusChangeAndResponseTemplate();
    }

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private EmailTemplates emailTemplates;

    public Email email(UserModel user, IdeaModel idea, ConfigAdmin configAdmin, SubscriptionAction subscriptionAction, String link, Optional<IdeaStatus> changedStatus, Optional<String> changedResponse, String authToken) {
        checkArgument(changedStatus.isPresent() || changedResponse.isPresent());
        checkArgument(!Strings.isNullOrEmpty(user.getEmail()));

        String type;
        String subject;
        String content;
        if (!changedStatus.isPresent()) {
            content = config.responseTemplate();
            subject = config.responseSubjectTemplate();
            type = "RESPONSE_CHANGED";
        } else if (!changedResponse.isPresent()) {
            content = config.statusChangedTemplate();
            subject = config.statusChangedSubjectTemplate();
            type = "STATUS_CHANGED";
        } else {
            content = config.statusChangeAndResponseTemplate();
            subject = config.statusChangeAndResponseSubjectTemplate();
            type = "RESPONSE_AND_STATUS_CHANGED";
        }

        ImmutableMap.Builder<String, String> subjectValues = ImmutableMap.builder();
        ImmutableMap.Builder<String, String> htmlValues = ImmutableMap.builder();
        ImmutableMap.Builder<String, String> textValues = ImmutableMap.builder();

        htmlValues.put("__subscription_action__", subscriptionAction.getActionString());
        textValues.put("__subscription_action__", subscriptionAction.getActionString());

        String title = StringUtils.abbreviate(emailTemplates.sanitize(idea.getTitle()), 50);
        htmlValues.put("__title__",
                "<span style=\"font-weight: bold\">" +
                        emailTemplates.escapeHtml(title) +
                        "</span>");
        textValues.put("__title__", title);
        subjectValues.put("__title__", StringUtils.abbreviate(title, 20));

        if (changedStatus.isPresent()) {
            String statusName = StringUtils.abbreviate(emailTemplates.sanitize(getStatusLabel(changedStatus.get())), 50);
            if (statusName.isEmpty()) {
                statusName = "unknown";
            }
            htmlValues.put("__status__",
                    "<span style=\"color: " + emailTemplates.escapeHtml(changedStatus.get().getColor()) + ";font-weight: bold\">" +
                            emailTemplates.escapeHtml(statusName) +
                            "</span>");
            textValues.put("__status__", statusName);
            subjectValues.put("__status__", StringUtils.abbreviate(statusName, 15));
        }

        if (changedResponse.isPresent()) {
            String response = StringUtils.abbreviate(emailTemplates.sanitize(changedResponse.get()), 50);
            htmlValues.put("__response__",
                    "<span style=\"font-weight: bold\">" +
                            emailTemplates.escapeHtml(response) +
                            "</span>");
            textValues.put("__response__", response);
        }

        link += "?" + AUTH_TOKEN_PARAM_NAME + "=" + authToken;
        String unsubscribeLink = "https://" + ProjectStore.Project.getHostname(configAdmin, configApp) + "/account?" + AUTH_TOKEN_PARAM_NAME + "=" + authToken;
        ImmutableMap<String, String> linkValues = ImmutableMap.of(
                "__BUTTON_TEXT__", "VIEW POST",
                "__BUTTON_URL__", link,
                "__UNSUBSCRIBE_URL__", unsubscribeLink);

        subject = emailTemplates.render(subject, subjectValues.build());
        String templateHtml = emailTemplates.render(
                emailTemplates.getNotificationTemplateHtml().replace("__CONTENT__", content),
                htmlValues.putAll(linkValues).build());
        String templateText = emailTemplates.render(
                emailTemplates.getNotificationTemplateText().replace("__CONTENT__", content),
                textValues.putAll(linkValues).build());

        return new Email(
                user.getEmail(),
                subject,
                templateHtml,
                templateText,
                configAdmin.getProjectId(),
                type
        );
    }

    public BrowserPush browserPush(UserModel user, IdeaModel idea, ConfigAdmin configAdmin, SubscriptionAction subscriptionAction, String link, Optional<IdeaStatus> changedStatus, Optional<String> changedResponse, String authToken) {
        checkArgument(changedStatus.isPresent() || changedResponse.isPresent());
        checkArgument(!Strings.isNullOrEmpty(user.getBrowserPushToken()));

        String subject;
        if (!changedStatus.isPresent()) {
            subject = config.responseSubjectTemplate();
        } else if (!changedResponse.isPresent()) {
            subject = config.statusChangedSubjectTemplate();
        } else {
            subject = config.statusChangeAndResponseSubjectTemplate();
        }

        String content = "";
        subject = renderShortSubject(subject, idea, changedStatus);

        return new BrowserPush(
                user.getBrowserPushToken(),
                subject,
                content,
                configAdmin.getProjectId(),
                user.getUserId(),
                link + "?" + AUTH_TOKEN_PARAM_NAME + "=" + authToken
        );
    }

    public String inAppDescription(UserModel user, IdeaModel idea, ConfigAdmin configAdmin, SubscriptionAction subscriptionAction, String link, Optional<IdeaStatus> changedStatus, Optional<String> changedResponse) {
        checkArgument(changedStatus.isPresent() || changedResponse.isPresent());

        String subject;
        if (!changedStatus.isPresent()) {
            subject = config.responseSubjectTemplate();
        } else if (!changedResponse.isPresent()) {
            subject = config.statusChangedSubjectTemplate();
        } else {
            subject = config.statusChangeAndResponseSubjectTemplate();
        }

        return renderShortSubject(subject, idea, changedStatus);
    }

    @VisibleForTesting
    static String getStatusLabel(IdeaStatus status) {
        return LABEL_BY_TEMPLATE_STATUS_NAME.getOrDefault(status.getName(), status.getName());
    }

    private String renderShortSubject(String subject, IdeaModel idea, Optional<IdeaStatus> changedStatus) {
        ImmutableMap.Builder<String, String> values = ImmutableMap.builder();
        values.put("__title__", StringUtils.abbreviate(emailTemplates.sanitize(idea.getTitle()), 20));
        if (changedStatus.isPresent()) {
            String statusName = StringUtils.abbreviate(emailTemplates.sanitize(getStatusLabel(changedStatus.get())), 15);
            if (statusName.isEmpty()) {
                statusName = "unknown";
            }
            values.put("__status__", statusName);
        }
        return emailTemplates.render(subject, values.build());
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(OnStatusOrResponseChange.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
