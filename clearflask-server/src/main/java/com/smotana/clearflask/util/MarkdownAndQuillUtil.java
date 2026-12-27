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
import com.vladsch.flexmark.ast.RefNode;
import com.vladsch.flexmark.ast.Reference;
import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.ast.Document;
import com.vladsch.flexmark.util.ast.Node;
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
    /** Spaced dividers such as "- - -" are not nested. Only these characters end a line in Markdown. */
    private static final String NOT_DIVIDER = "(?![ \\t]*+([-*])(?:[ \\t]*+\\1){2,}+[ \\t]*+(?:[\\r\\n]|\\z))";
    private static final Pattern TOO_MANY_NESTED_BLOCKS = Pattern.compile(
            "^(?:" + NOT_DIVIDER + "[ \\t]*+(?:>|(?:[-*+]|\\d{1,9}+[.)])(?=[ \\t]))){" + (MAX_NESTED_BLOCKS + 1) + "}",
            Pattern.MULTILINE);
    /** Every use of a link reference repeats the whole definition in the output */
    private static final int MAX_REFERENCED_LENGTH = 100_000;
    private static final int LINK_ATTRIBUTES_LENGTH = 70;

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
        return sanitizer.richHtmlToStore(
                markdownToHtml(input) + (truncated ? TRUNCATED_NOTE : ""),
                identifierType,
                identifierId,
                projectId,
                true);
    }

    private String markdownToHtml(String markdown) {
        if (!TOO_MANY_NESTED_BLOCKS.matcher(markdown).find()) {
            try {
                Document document = parser.parse(markdown);
                if (getReferencedLength(document) <= MAX_REFERENCED_LENGTH) {
                    return renderer.render(document);
                }
                log.info("Markdown repeats link references too many times, falling back to plain text");
            } catch (RuntimeException | StackOverflowError ex) {
                log.info("Failed to parse markdown, falling back to plain text: {}", ex.getClass().getSimpleName());
            }
        }
        return "<p>" + HtmlEscapers.htmlEscaper().escape(markdown).replaceAll("\r\n?|\n", "<br>") + "</p>";
    }

    private long getReferencedLength(Document document) {
        long length = 0;
        for (Node node : document.getDescendants()) {
            if (node instanceof RefNode) {
                Reference reference = ((RefNode) node).getReferenceNode(document);
                if (reference != null) {
                    length += reference.getUrl().length() + reference.getTitle().length() + LINK_ATTRIBUTES_LENGTH;
                }
            }
        }
        return length;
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
