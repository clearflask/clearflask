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
import com.smotana.clearflask.store.ProjectStore.InvitationModel;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.web.Application;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Singleton
public class OnTeammateInvite {

    public interface Config {
        @DefaultValue("__invitee_name__ invited you as an admin of __project_name__")
        String subjectTemplate();

        @DefaultValue("You have been invited by __invitee_name__ to join __project_name__ project as an Administrator. Click the link below to check it out.")
        String contentTemplate();
    }

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private UserStore userStore;
    @Inject
    private EmailTemplates emailTemplates;

    public Email email(InvitationModel invitation, String link) {
        String subject = config.subjectTemplate();
        String content = config.contentTemplate();

        String projectName = emailTemplates.nameForEmail(invitation.getProjectNameNonNull());
        String inviteeName = emailTemplates.nameForEmail(invitation.getInviteeName());
        subject = emailTemplates.render(subject, ImmutableMap.of(
                "__project_name__", projectName,
                "__invitee_name__", inviteeName));

        String templateHtml = emailTemplates.render(emailTemplates.getNotificationNoUnsubTemplateHtml().replace("__CONTENT__", content), ImmutableMap.<String, String>builder()
                .put("__project_name__", emailTemplates.escapeHtml(projectName))
                .put("__invitee_name__", emailTemplates.escapeHtml(inviteeName))
                .put("__BUTTON_TEXT__", "View invitation")
                .put("__BUTTON_URL__", link)
                .build());
        String templateText = emailTemplates.render(emailTemplates.getNotificationNoUnsubTemplateText().replace("__CONTENT__", content), ImmutableMap.<String, String>builder()
                .put("__project_name__", projectName)
                .put("__invitee_name__", inviteeName)
                .put("__BUTTON_TEXT__", "View invitation")
                .put("__BUTTON_URL__", link)
                .build());

        return new Email(
                invitation.getInvitedEmail(),
                subject,
                templateHtml,
                templateText,
                invitation.getProjectId(),
                "INVITE_TEAMMATE"
        );
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(OnTeammateInvite.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
