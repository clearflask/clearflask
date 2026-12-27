// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.base.Strings;
import com.google.common.html.HtmlEscapers;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.smotana.clearflask.web.security.Sanitizer;
import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter;
import com.vladsch.flexmark.parser.Parser;
import lombok.extern.slf4j.Slf4j;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Singleton
public class MarkdownAndQuillUtil {

    /** Release notes are commonly longer than what users may post themselves */
    public static final int RELEASE_MAX_LENGTH = 30_000;

    private static final String MARKDOWN_BLOCKQUOTE_PREFIX = "> ";
    private static final String TRUNCATED_NOTE = "<p><em>Shortened, continued at source</em></p>";
    /**
     * Each nested block is matched against all of its parents and rendered recursively, so parsing slows down
     * quadratically and eventually overflows the stack.
     */
    private static final int MAX_NESTED_BLOCKS = 20;
    private static final Pattern TOO_MANY_NESTED_BLOCKS = Pattern.compile(
            "^(?:[ \\t]*+(?:>|(?:[-*+]|\\d{1,9}+[.)])(?=[ \\t]))){" + (MAX_NESTED_BLOCKS + 1) + "}",
            Pattern.MULTILINE);

    @Inject
    private Sanitizer sanitizer;

    private final Parser parser = Parser.builder().build();
    private final HtmlRenderer renderer = HtmlRenderer.builder().build();
    private final FlexmarkHtmlConverter converter = FlexmarkHtmlConverter.builder().build();

    public String markdownToQuill(String projectId, String identifierType, String identifierId, String markdown) {
        return markdownToQuill(projectId, identifierType, identifierId, markdown, (int) Sanitizer.CONTENT_MAX_LENGTH);
    }

    /**
     * @param markdown Content from an external source, may be null
     * @param maxLength Longer content is cut, parsing time and output size both grow with length
     */
    public String markdownToQuill(String projectId, String identifierType, String identifierId, String markdown, int maxLength) {
        String input = Strings.nullToEmpty(markdown);
        boolean truncated = input.length() > maxLength;
        if (truncated) {
            input = input.substring(0, Character.isHighSurrogate(input.charAt(maxLength - 1)) ? maxLength - 1 : maxLength);
        }
        return sanitizer.richHtml(
                markdownToHtml(input) + (truncated ? TRUNCATED_NOTE : ""),
                identifierType,
                identifierId,
                projectId,
                true);
    }

    private String markdownToHtml(String markdown) {
        if (!TOO_MANY_NESTED_BLOCKS.matcher(markdown).find()) {
            try {
                return renderer.render(parser.parse(markdown));
            } catch (RuntimeException | StackOverflowError ex) {
                log.info("Failed to parse markdown, falling back to plain text: {}", ex.getClass().getSimpleName());
            }
        }
        return "<p>" + HtmlEscapers.htmlEscaper().escape(markdown).replaceAll("\r\n?|\n", "<br>") + "</p>";
    }

    public String quillToMarkdown(String html) {
        return converter.convert(html);
    }

    public String markdownSign(String name, String action, String markdown) {
        return "**" + name + "** " + action + ":\n\n" + markdown;
    }

    public String markdownQuote(String markdown) {
        return "\n"
                + MARKDOWN_BLOCKQUOTE_PREFIX + markdown.replaceAll("(?:\r\n?|\n)(?!\\z)", "$0" + Matcher.quoteReplacement(MARKDOWN_BLOCKQUOTE_PREFIX))
                + "\n";
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(MarkdownAndQuillUtil.class).asEagerSingleton();
            }
        };
    }
}
