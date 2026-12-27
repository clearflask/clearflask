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
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.Sanitizer;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.StringUtils;

import static com.google.common.base.Preconditions.checkArgument;
import static com.smotana.clearflask.core.push.NotificationServiceImpl.AUTH_TOKEN_PARAM_NAME;

@Slf4j
@Singleton
public class OnCommentReply {

    public enum AuthorType {
        IDEA_REPLY("commented on your post"),
        COMMENT_REPLY("replied to your comment in");

        private final String replyString;

        AuthorType(String replyString) {
            this.replyString = replyString;
        }

        public String getReplyString() {
            return replyString;
        }
    }

    public interface Config {
        @DefaultValue("__sender__ __reply_type__ '__title__'")
        String subjectTemplate();

        @DefaultValue("__sender__ __reply_type__ __title__ with __reply__")
        String template();
    }

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private EmailTemplates emailTemplates;
    @Inject
    private Sanitizer sanitizer;

    public Email email(UserModel user, AuthorType userAuthorType, UserModel sender, IdeaModel idea, CommentModel comment, ConfigAdmin configAdmin, String link, String authToken) {
        checkArgument(!Strings.isNullOrEmpty(user.getEmail()));

        String subject = config.subjectTemplate();
        String content = config.template();

        String title = StringUtils.abbreviate(emailTemplates.sanitize(idea.getTitle()), 50);
        String reply = StringUtils.abbreviate(emailTemplates.sanitize(comment.getContentAsText(sanitizer)), 50);
        String senderName = senderName(sender);
        subject = emailTemplates.render(subject, ImmutableMap.of(
                "__reply_type__", userAuthorType.getReplyString(),
                "__title__", StringUtils.abbreviate(title, 20),
                "__sender__", senderName));

        link += "?" + AUTH_TOKEN_PARAM_NAME + "=" + authToken;
        String unsubscribeLink = Application.getUrlScheme(configApp) + ProjectStore.Project.getHostname(configAdmin, configApp) + "/account?" + AUTH_TOKEN_PARAM_NAME + "=" + authToken;
        String templateHtml = emailTemplates.render(emailTemplates.getNotificationTemplateHtml().replace("__CONTENT__", content), ImmutableMap.<String, String>builder()
                .put("__title__", "<span style=\"font-weight: bold\">" + emailTemplates.escapeHtml(title) + "</span>")
                .put("__reply__", "<span style=\"font-weight: bold\">" + emailTemplates.escapeHtml(reply) + "</span>")
                .put("__sender__", "<span style=\"font-weight: bold\">" + emailTemplates.escapeHtml(senderName) + "</span>")
                .put("__reply_type__", userAuthorType.getReplyString())
                .put("__BUTTON_TEXT__", "VIEW REPLY")
                .put("__BUTTON_URL__", link)
                .put("__UNSUBSCRIBE_URL__", unsubscribeLink)
                .build());
        String templateText = emailTemplates.render(emailTemplates.getNotificationTemplateText().replace("__CONTENT__", content), ImmutableMap.<String, String>builder()
                .put("__title__", title)
                .put("__reply__", reply)
                .put("__sender__", senderName)
                .put("__reply_type__", userAuthorType.getReplyString())
                .put("__BUTTON_TEXT__", "VIEW REPLY")
                .put("__BUTTON_URL__", link)
                .put("__UNSUBSCRIBE_URL__", unsubscribeLink)
                .build());

        return new Email(
                user.getEmail(),
                subject,
                templateHtml,
                templateText,
                configAdmin.getProjectId(),
                "COMMENT_REPLY"
        );
    }

    public BrowserPush browserPush(UserModel user, AuthorType userAuthorType, UserModel sender, IdeaModel idea, CommentModel comment, String link, String authToken) {
        checkArgument(!Strings.isNullOrEmpty(user.getBrowserPushToken()));

        String subject = shortSubject(userAuthorType, sender, idea);

        String content = StringUtils.abbreviate(emailTemplates.sanitize(comment.getContentAsText(sanitizer)), 50);

        return new BrowserPush(
                user.getBrowserPushToken(),
                subject,
                content,
                idea.getProjectId(),
                user.getUserId(),
                link + "?" + AUTH_TOKEN_PARAM_NAME + "=" + authToken
        );
    }

    public String inAppDescription(UserModel user, AuthorType userAuthorType, UserModel sender, IdeaModel idea, CommentModel comment, String link) {
        return shortSubject(userAuthorType, sender, idea);
    }

    private String shortSubject(AuthorType userAuthorType, UserModel sender, IdeaModel idea) {
        return emailTemplates.render(config.subjectTemplate(), ImmutableMap.of(
                "__reply_type__", userAuthorType.getReplyString(),
                "__sender__", senderName(sender),
                "__title__", StringUtils.abbreviate(emailTemplates.sanitize(idea.getTitle()), 20)));
    }

    private String senderName(UserModel sender) {
        String senderName = StringUtils.abbreviate(emailTemplates.sanitize(sender.getName() == null ? "" : sender.getName()), 10);
        if (senderName.isEmpty()) {
            senderName = "Someone";
        }
        return senderName;
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(OnCommentReply.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
