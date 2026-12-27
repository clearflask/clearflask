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
import com.smotana.clearflask.core.push.NotificationService.Digest;
import com.smotana.clearflask.core.push.NotificationService.DigestItem;
import com.smotana.clearflask.core.push.NotificationService.DigestProject;
import com.smotana.clearflask.core.push.NotificationService.DigestSection;
import com.smotana.clearflask.core.push.NotificationServiceImpl;
import com.smotana.clearflask.core.push.provider.EmailService.Email;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.web.Application;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.StringUtils;

import static com.smotana.clearflask.core.push.NotificationServiceImpl.AUTH_TOKEN_PARAM_NAME;

@Slf4j
@Singleton
public class OnDigest {

    public interface Config {
        @DefaultValue("Weekly Digest for __PROJECT_NAMES__: __DATE_RANGE__")
        String subjectTemplate();
    }

    @Inject
    private Config config;
    @Inject
    private NotificationServiceImpl.Config configNotificationService;
    @Inject
    private Application.Config configApp;
    @Inject
    private UserStore userStore;
    @Inject
    private EmailTemplates emailTemplates;

    public Email email(Account account, Digest digest) {
        String subject = emailTemplates.render(config.subjectTemplate(), ImmutableMap.of(
                "__PROJECT_NAMES__", digest.getProjects().stream()
                        .map(DigestProject::getName)
                        .map(emailTemplates::nameForEmail)
                        // Delimited by commas
                        .reduce((a, b) -> a + ", " + b)
                        // Max length otherwise ...
                        .map(projectNames -> StringUtils.abbreviate(
                                projectNames,
                                25))
                        .orElse("ClearFlask"),
                "__DATE_RANGE__", digest.getFrom() + " - " + digest.getTo()));

        StringBuilder projectsHtml = new StringBuilder();
        StringBuilder projectsText = new StringBuilder();
        for (DigestProject digestProject : digest.getProjects()) {
            String authToken = userStore.createToken(digestProject.getAuthor().getProjectId(), digestProject.getAuthor().getUserId(), configNotificationService.autoLoginExpiry());
            StringBuilder sectionsHtml = new StringBuilder();
            StringBuilder sectionsText = new StringBuilder();
            for (DigestSection digestSection : digestProject.getSections()) {
                StringBuilder itemsHtml = new StringBuilder();
                StringBuilder itemsText = new StringBuilder();
                for (DigestItem digestItem : digestSection.getItems()) {
                    String itemTextSanitized = emailTemplates.sanitize(digestItem.getText());
                    String itemLink = digestItem.getLink() + "?" + AUTH_TOKEN_PARAM_NAME + "=" + authToken;
                    itemsHtml.append(emailTemplates.render(emailTemplates.getDigestProjectSectionItemTemplateHtml(), ImmutableMap.of(
                            "__ITEM_TEXT__", emailTemplates.escapeHtml(itemTextSanitized),
                            "__ITEM_LINK__", itemLink)));
                    itemsText.append(emailTemplates.render(emailTemplates.getDigestProjectSectionItemTemplateText(), ImmutableMap.of(
                            "__ITEM_TEXT__", itemTextSanitized,
                            "__ITEM_LINK__", itemLink)));
                }
                String sectionNameSanitized = emailTemplates.sanitize(digestSection.getSectionName());
                sectionsHtml.append(emailTemplates.render(emailTemplates.getDigestProjectSectionTemplateHtml(), ImmutableMap.of(
                        "__SECTION_NAME__", emailTemplates.escapeHtml(sectionNameSanitized),
                        "__ITEMS__", itemsHtml.toString())));
                sectionsText.append(emailTemplates.render(emailTemplates.getDigestProjectSectionTemplateText(), ImmutableMap.of(
                        "__SECTION_NAME__", sectionNameSanitized,
                        "__ITEMS__", itemsText.toString())));
            }
            String projectName = emailTemplates.nameForEmail(digestProject.getName());
            projectsHtml.append(emailTemplates.render(emailTemplates.getDigestProjectTemplateHtml(), ImmutableMap.of(
                    "__PROJECT_NAME__", emailTemplates.escapeHtml(projectName),
                    "__PROJECT_LINK__", digestProject.getLink(),
                    "__SECTIONS__", sectionsHtml.toString())));
            projectsText.append(emailTemplates.render(emailTemplates.getDigestProjectTemplateText(), ImmutableMap.of(
                    "__PROJECT_NAME__", projectName,
                    "__PROJECT_LINK__", digestProject.getLink(),
                    "__SECTIONS__", sectionsText.toString())));
        }

        String unsubscribeLink = Application.getUrlScheme(configApp) + configApp.domain() + "/dashboard/settings/account/notifications";
        String templateHtml = emailTemplates.render(emailTemplates.getDigestTemplateHtml(), ImmutableMap.of(
                "__FROM__", digest.getFrom(),
                "__TO__", digest.getTo(),
                "__PROJECTS__", projectsHtml.toString(),
                "__UNSUBSCRIBE_LINK__", unsubscribeLink));
        String templateText = emailTemplates.render(emailTemplates.getDigestTemplateText(), ImmutableMap.of(
                "__FROM__", digest.getFrom(),
                "__TO__", digest.getTo(),
                "__PROJECTS__", projectsText.toString(),
                "__UNSUBSCRIBE_LINK__", unsubscribeLink));

        return new Email(
                account.getEmail(),
                subject,
                templateHtml,
                templateText,
                account.getAccountId(),
                "WEEKLY_DIGEST"
        );
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(OnDigest.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
