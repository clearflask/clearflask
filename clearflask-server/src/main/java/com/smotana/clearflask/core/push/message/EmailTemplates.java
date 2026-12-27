// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.message;

import com.google.common.base.Charsets;
import com.google.common.base.Strings;
import com.google.common.io.Resources;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.StringUtils;

import java.io.IOException;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Slf4j
@Singleton
@Getter
public class EmailTemplates {

    public interface Config {
        @DefaultValue("\\p{C}")
        String sanitizeRegex();
    }

    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("__[A-Za-z]+(?:_[A-Za-z]+)*__");
    private static final Pattern WWW_PATTERN = Pattern.compile("\\bwww\\.", Pattern.CASE_INSENSITIVE);
    /** Control characters that separate words or lines */
    private static final Pattern BREAK_PATTERN = Pattern.compile("[\\t\\n\\x0B\\f\\r\\x85]+");
    private static final int NAME_MAX_LENGTH = 50;
    private static final int NAME_MAX_INPUT_LENGTH = 1000;

    @Inject
    private Config config;

    private final String notificationNoUnsubLargeTemplateHtml;
    private final String notificationNoUnsubTemplateHtml;
    private final String notificationNoUnsubTemplateText;
    private final String notificationTemplateHtml;
    private final String notificationTemplateText;
    private final String verificationTemplateHtml;
    private final String verificationTemplateText;
    private final String loginTemplateHtml;
    private final String loginTemplateText;
    private final String digestTemplateHtml;
    private final String digestProjectTemplateHtml;
    private final String digestProjectSectionTemplateHtml;
    private final String digestProjectSectionItemTemplateHtml;
    private final String digestTemplateText;
    private final String digestProjectTemplateText;
    private final String digestProjectSectionTemplateText;
    private final String digestProjectSectionItemTemplateText;

    public EmailTemplates() throws IOException {
        this.notificationNoUnsubLargeTemplateHtml = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/notificationNoUnsubLarge.html"), Charsets.UTF_8);
        this.notificationNoUnsubTemplateHtml = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/notificationNoUnsub.html"), Charsets.UTF_8);
        this.notificationNoUnsubTemplateText = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/notificationNoUnsub.txt"), Charsets.UTF_8);
        this.notificationTemplateHtml = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/notification.html"), Charsets.UTF_8);
        this.notificationTemplateText = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/notification.txt"), Charsets.UTF_8);
        this.verificationTemplateHtml = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/emailVerify.html"), Charsets.UTF_8);
        this.verificationTemplateText = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/emailVerify.txt"), Charsets.UTF_8);
        this.loginTemplateHtml = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/emailLogin.html"), Charsets.UTF_8);
        this.loginTemplateText = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/emailLogin.txt"), Charsets.UTF_8);
        this.digestTemplateHtml = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/digest.html"), Charsets.UTF_8);
        this.digestProjectTemplateHtml = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/digest-project.html"), Charsets.UTF_8);
        this.digestProjectSectionTemplateHtml = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/digest-project-section.html"), Charsets.UTF_8);
        this.digestProjectSectionItemTemplateHtml = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/digest-project-section-item.html"), Charsets.UTF_8);
        this.digestTemplateText = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/digest.txt"), Charsets.UTF_8);
        this.digestProjectTemplateText = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/digest-project.txt"), Charsets.UTF_8);
        this.digestProjectSectionTemplateText = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/digest-project-section.txt"), Charsets.UTF_8);
        this.digestProjectSectionItemTemplateText = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("email/digest-project-section-item.txt"), Charsets.UTF_8);
    }

    /**
     * Fills in placeholders such as __BUTTON_URL__ in a single pass, so that a placeholder name appearing inside a
     * value, typically user-supplied text, is never expanded. Unknown placeholders are left as they are.
     *
     * @param template trusted text; anything user-supplied must be passed in through values
     * @param values   values by full placeholder name, already escaped if the template is HTML
     */
    public String render(String template, Map<String, String> values) {
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(template);
        StringBuffer result = new StringBuffer();
        while (matcher.find()) {
            matcher.appendReplacement(result, Matcher.quoteReplacement(
                    values.getOrDefault(matcher.group(), matcher.group())));
        }
        return matcher.appendTail(result).toString();
    }

    /**
     * Prepares a name chosen by a customer, such as a project or account name, for an email sent from our own address: single
     * line, short, and without the parts that make mail clients turn it into a link.
     */
    public String nameForEmail(String name) {
        String result = StringUtils.left(Strings.nullToEmpty(name), NAME_MAX_INPUT_LENGTH).replaceAll("\\s+", " ");
        result = sanitize(result);
        String previous;
        do {
            // Removing one occurrence can form another
            previous = result;
            result = WWW_PATTERN.matcher(result.replace("://", "")).replaceAll("");
        } while (!previous.equals(result));
        return StringUtils.abbreviate(result.trim(), NAME_MAX_LENGTH);
    }

    /** Result is a single line */
    public String sanitize(String input) {
        return BREAK_PATTERN.matcher(Strings.nullToEmpty(input).trim()).replaceAll(" ").replaceAll(config.sanitizeRegex(), "");
    }

    /** Same as {@link #sanitize(String)} but keeps the lines, separated by \\n */
    public String sanitizeMultiline(String input) {
        return Strings.nullToEmpty(input).trim().lines().map(this::sanitize).collect(Collectors.joining("\n"));
    }

    /**
     * HTML-escape a string so it is safe to interpolate into HTML element/attribute content.
     * Use this (or {@link #sanitizeAndEscapeHtml(String)}) for any user/admin-supplied text
     * substituted into an HTML email template.
     */
    public String escapeHtml(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length() + 16);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '&': sb.append("&amp;"); break;
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '"': sb.append("&quot;"); break;
                case '\'': sb.append("&#x27;"); break;
                case '/': sb.append("&#x2F;"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    public String sanitizeAndEscapeHtml(String input) {
        return escapeHtml(sanitize(input));
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(EmailTemplates.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
