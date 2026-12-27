// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.message;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.NotifySubscribers;
import com.smotana.clearflask.core.push.provider.BrowserPushService.BrowserPush;
import com.smotana.clearflask.core.push.provider.EmailService.Email;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.util.ProjectUtil;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.Sanitizer;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.StringUtils;

import static com.google.common.base.Preconditions.checkArgument;
import static com.smotana.clearflask.core.push.NotificationServiceImpl.AUTH_TOKEN_PARAM_NAME;

@Slf4j
@Singleton
public class OnPostCreated {
    @Inject
    private Application.Config configApp;
    @Inject
    private EmailTemplates emailTemplates;
    @Inject
    private ProjectUtil projectUtil;

    public Email email(NotifySubscribers notifySubscribers, ConfigAdmin configAdmin, UserModel user, String link, String authToken) {
        checkArgument(!Strings.isNullOrEmpty(user.getEmail()));

        // Written by the project's admins, so the email itself has to say which project it comes from
        String projectName = emailTemplates.nameForEmail(projectUtil.getProjectName(configAdmin));
        String subject = "[" + projectName + "] " + StringUtils.abbreviate(emailTemplates.sanitize(notifySubscribers.getTitle()), (int) Sanitizer.NOTIFY_TITLE_MAX_LENGTH);
        // Integrations pass on text of any length
        String content = StringUtils.abbreviate(emailTemplates.sanitizeMultiline(notifySubscribers.getBody()), (int) Sanitizer.NOTIFY_BODY_MAX_LENGTH);
        String origin = "Update from " + projectName + ", sent through ClearFlask because you subscribed.";

        link += "?" + AUTH_TOKEN_PARAM_NAME + "=" + authToken;
        String unsubscribeLink = Application.getUrlScheme(configApp) + ProjectStore.Project.getHostname(configAdmin, configApp) + "/account?" + AUTH_TOKEN_PARAM_NAME + "=" + authToken;
        ImmutableMap<String, String> linkValues = ImmutableMap.of(
                "__BUTTON_TEXT__", "VIEW",
                "__BUTTON_URL__", link,
                "__UNSUBSCRIBE_URL__", unsubscribeLink);
        String templateHtml = emailTemplates.render(emailTemplates.getNotificationTemplateHtml(), ImmutableMap.<String, String>builder()
                .put("__CONTENT__", emailTemplates.escapeHtml(content).replace("\n", "<br>") + "<br><br>" + emailTemplates.escapeHtml(origin))
                .putAll(linkValues)
                .build());
        String templateText = emailTemplates.render(emailTemplates.getNotificationTemplateText(), ImmutableMap.<String, String>builder()
                .put("__CONTENT__", content + "\n\n" + origin)
                .putAll(linkValues)
                .build());

        return new Email(
                user.getEmail(),
                subject,
                templateHtml,
                templateText,
                configAdmin.getProjectId(),
                "POST_CREATED",
                projectName
        );
    }

    public BrowserPush browserPush(NotifySubscribers notifySubscribers, ConfigAdmin configAdmin, UserModel user, String link, String authToken) {
        checkArgument(!Strings.isNullOrEmpty(user.getBrowserPushToken()));

        String subject = emailTemplates.sanitize(notifySubscribers.getTitle());
        String content = emailTemplates.sanitizeMultiline(notifySubscribers.getBody());

        return new BrowserPush(
                user.getBrowserPushToken(),
                subject,
                content,
                configAdmin.getProjectId(),
                user.getUserId(),
                link + "?" + AUTH_TOKEN_PARAM_NAME + "=" + authToken
        );
    }

    public String inAppDescription(NotifySubscribers notifySubscribers, ConfigAdmin configAdmin, UserModel user) {
        String subject = emailTemplates.sanitize(notifySubscribers.getTitle());

        return subject;
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(OnPostCreated.class).asEagerSingleton();
            }
        };
    }
}
