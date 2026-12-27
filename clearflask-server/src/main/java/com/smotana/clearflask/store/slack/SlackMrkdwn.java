// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.slack;

import com.google.common.base.Strings;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds Slack mrkdwn from user content. Anything between angle brackets is a control sequence to Slack, such as a
 * channel-wide mention, so the only ones emitted are links to an allowed scheme and all others are escaped.
 *
 * @see <a href="https://api.slack.com/reference/surfaces/formatting">Slack formatting</a>
 */
class SlackMrkdwn {

    // Lengths are bounded since matching a label recurses for each character
    private static final String LINK_SCHEME = "(?:https?://|mailto:|tel:)";
    private static final Pattern LINK_PATTERN = Pattern.compile(
            "(?<!\\\\)\\[((?:\\\\.|[^\\]\\\\]){1,1000})]\\((" + LINK_SCHEME + "[^\\s<>|)]{1,2000})(?:\\s+\"[^\"]{0,1000}\")?\\)"
                    + "|(?<!\\\\)<(" + LINK_SCHEME + "[^\\s<>|]{1,2000})>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern URL_LIKE_LABEL_PATTERN = Pattern.compile("^\\W*(?:https?:|www\\.).*", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern QUOTE_PATTERN = Pattern.compile("(?m)^(?:&gt; ?){1,50}");
    // Private use characters standing in for links while the rest of the text is converted
    private static final char LINK_START = '\uE000';
    private static final char LINK_END = '\uE001';
    private static final Pattern LINK_PLACEHOLDER_PATTERN = Pattern.compile(LINK_START + "(\\d+)" + LINK_END);

    private SlackMrkdwn() {
    }

    static String fromMarkdown(String markdown) {
        if (Strings.isNullOrEmpty(markdown)) {
            return "";
        }

        List<String> links = new ArrayList<>();
        String text = LINK_PATTERN.matcher(markdown.replace(LINK_START, ' ').replace(LINK_END, ' ')).replaceAll(match -> {
            links.add(match.group(2) != null
                    ? link(match.group(2), match.group(1))
                    : "<" + escape(match.group(3)) + ">");
            return LINK_START + String.valueOf(links.size() - 1) + LINK_END;
        });

        text = convertStyles(escape(text));
        text = QUOTE_PATTERN.matcher(text).replaceAll(match -> match.group().replace("&gt;", ">"));

        return LINK_PLACEHOLDER_PATTERN.matcher(text).replaceAll(match ->
                Matcher.quoteReplacement(links.get(Integer.parseInt(match.group(1)))));
    }

    static String escape(String text) {
        if (Strings.isNullOrEmpty(text)) {
            return "";
        }
        return text
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    private static String link(String url, String label) {
        // Do not let a link pretend to lead to a different address
        if (URL_LIKE_LABEL_PATTERN.matcher(label).matches()) {
            return "<" + escape(url) + ">";
        }
        return "<" + escape(url) + "|" + convertStyles(escape(label.replace("|", ""))) + ">";
    }

    private static String convertStyles(String text) {
        return text
                // Convert bold: **text** → *text*
                .replaceAll("\\*\\*([^*]+)\\*\\*", "*$1*")
                // Convert italic: *text* → _text_
                .replaceAll("(?<!\\*)\\*([^*]+)\\*(?!\\*)", "_$1_")
                // Convert strikethrough: ~~text~~ → ~text~
                .replaceAll("~~([^~]+)~~", "~$1~");
    }
}
