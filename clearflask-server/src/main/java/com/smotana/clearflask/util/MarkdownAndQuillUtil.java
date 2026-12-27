// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.base.CharMatcher;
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
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.NodeTraversor;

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

    /** GitHub shows these as text, see its tag filter. Unless closed, they would hide everything that follows. */
    private static final Pattern RAW_TEXT_TAG = Pattern.compile(
            "<(?=/?(?:title|textarea|style|xmp|iframe|noembed|noframes|script|plaintext|noscript|listing)\\b)",
            Pattern.CASE_INSENSITIVE);
    /** Invisible and keeps an issue tracker from finding a mention or a reference */
    private static final char WORD_JOINER = '\u2060';
    /** Only addresses that are certain to be turned into a link, where mentions and references have no effect */
    private static final Pattern URL_OR_REFERENCE = Pattern.compile(
            "(?<![^\\s(*_~])(?<url>(?:https?://|www\\.)[a-z0-9-]{1,63}(?:\\.[a-z0-9-]{1,63}){1,10}(?::\\d{1,5})?(?=[/?#\\s]|\\z)[^\\s<>]*+)"
                    + "|(?<scheme>https?://|(?<![a-z0-9./-])(?=www\\.))(?:www\\.)?github\\.com(?=/[^/\\s]+/[^/\\s]+/(?:issues|pull|discussions|commit)/)"
                    // Underscore in front may turn into emphasis
                    + "|(?<![a-z0-9])@(?=\\w|\\z)|@(?=[0-9a-f]{7,40}\\b)|[#!&](?=\\d|\\z)|(?<![a-z0-9])GH-(?=\\d|\\z)"
                    // Command in GitLab, which would run with permissions of whoever connected GitLab
                    + "|(?:\\A|(?<=\\n))[\\s\\u00a0&&[^\\n]]*+/(?=[a-z]|\\z)",
            Pattern.CASE_INSENSITIVE);
    /** Issues mentioned by address are notified too, except for this address meant for tools */
    private static final Pattern GITHUB_ADDRESS = Pattern.compile(
            "^(https?://)?(?:www\\.)?github\\.com(?=/[^/]+/[^/]+/(?:issues|pull|discussions|commit)/)", Pattern.CASE_INSENSITIVE);
    private static final Pattern BLANK = Pattern.compile("[\\s\\u00a0]*+");
    private static final CharMatcher MARKDOWN_SPECIAL = CharMatcher.anyOf("\\`*_{}[]<>()#+.!|~&:");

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
                    return RAW_TEXT_TAG.matcher(renderer.render(document)).replaceAll("&lt;");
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

    /**
     * For content that stays elsewhere for good, where links to our images would expire.
     *
     * @param url Where the images can be seen
     */
    public String linkImages(String html, String url) {
        if (Strings.isNullOrEmpty(html) || !html.contains("<img")) {
            return html;
        }
        org.jsoup.nodes.Document document = parseHtml(html);
        linkImages(document, url);
        return document.body().html();
    }

    private void linkImages(org.jsoup.nodes.Document document, String url) {
        for (Element image : document.select("img")) {
            Element replacement = image.closest("a") == null
                    ? new Element("a").attr("href", url)
                    : new Element("span");
            image.replaceWith(replacement.text("image"));
        }
    }

    /**
     * For issue trackers, where user content is posted under our name. Other than {@link #quillToMarkdown} it does not
     * mention users or refer to other issues.
     *
     * @param url Where the original can be seen
     */
    public String quillToIssueMarkdown(String html, String url) {
        if (Strings.isNullOrEmpty(html)) {
            return "";
        }
        org.jsoup.nodes.Document document = parseHtml(html);
        linkImages(document, url);
        // Leaves no trace in Markdown but would split a mention or an address into parts that are not recognized
        for (Element element : document.select("a, strong, b, em, i, u, ins, s, span")) {
            if (element.is("s, span") || (BLANK.matcher(element.wholeText()).matches() && element.select("br").isEmpty())) {
                element.unwrap();
            }
        }
        document = parseHtml(document.body().html());
        for (Element link : document.select("a[href]")) {
            String href = link.attr("href")
                    // Must not end the link early
                    .replace("(", "%28").replace(")", "%29")
                    // Would be unescaped in Markdown
                    .replace("\\", "%5C").replaceAll("&(?=#?\\w+;)", "&amp;");
            link.attr("href", GITHUB_ADDRESS.matcher(href).replaceFirst("$1redirect.github.com"));
        }
        NodeTraversor.traverse((node, depth) -> {
            if (!(node instanceof TextNode)) {
                return;
            }
            Element code = ((Element) node.parent()).closest("pre, code");
            // A backtick within may end the code early and code block needs to start on its own line
            if (code == null || code.wholeText().contains("`") || (code.is("pre") && code.closest("a, strong, b, em, i, u, ins") != null)) {
                ((TextNode) node).text(withoutReferences(((TextNode) node).getWholeText()));
            }
        }, document.body());
        return converter.convert(document.body().html());
    }

    private org.jsoup.nodes.Document parseHtml(String html) {
        org.jsoup.nodes.Document document = Jsoup.parseBodyFragment(html);
        document.outputSettings().prettyPrint(false);
        return document;
    }

    private String withoutReferences(String text) {
        return URL_OR_REFERENCE.matcher(text).replaceAll(match -> {
            String url = match.group(1);
            if (url != null) {
                return Matcher.quoteReplacement(GITHUB_ADDRESS.matcher(url.replace("@", "%40")).replaceFirst("$1redirect.github.com"));
            }
            return Matcher.quoteReplacement(match.group(2) != null
                    ? match.group(2) + "redirect.github.com"
                    : match.group() + WORD_JOINER);
        });
    }

    public String markdownSign(String name, String action, String markdown) {
        StringBuilder nameEscaped = new StringBuilder();
        for (char c : withoutReferences(Strings.nullToEmpty(name)).toCharArray()) {
            if (MARKDOWN_SPECIAL.matches(c)) {
                nameEscaped.append('\\');
            }
            nameEscaped.append(c);
        }
        return "**" + nameEscaped + "** " + action + ":\n\n" + markdown;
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
