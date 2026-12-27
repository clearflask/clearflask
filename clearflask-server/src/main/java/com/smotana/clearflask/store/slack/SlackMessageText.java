// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.slack;

import com.google.common.base.Strings;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts text of messages received from Slack. Slack escapes &amp;, &lt; and &gt; everywhere, so anything between
 * angle brackets is a control sequence such as a link or a mention.
 *
 * @see <a href="https://api.slack.com/reference/surfaces/formatting">Slack formatting</a>
 */
class SlackMessageText {

    private static final int TITLE_MAX_LENGTH = 200;
    private static final String CODE_BLOCK_FENCE = "```";
    private static final Pattern TOKEN_PATTERN = Pattern.compile(
            CODE_BLOCK_FENCE + "(?<block>(?s:.+?))" + CODE_BLOCK_FENCE
                    + "|`(?<code>[^`\\n]+)`"
                    + "|<(?<control>[^<>\\n]+)>");
    private static final Pattern LABELED_LINK_PATTERN = Pattern.compile("<(https?://[^|<>\\n]+)\\|([^<>\\n]+)>");
    // Private use characters standing in for converted parts while the rest of the text is converted
    private static final Pattern RESERVED_PATTERN = Pattern.compile("[\uE000-\uE005]");
    private static final char TOKEN_START = '\uE000';
    private static final char TOKEN_END = '\uE001';
    private static final char BOLD = '\uE002';
    private static final char ITALIC = '\uE003';
    private static final char STRIKE_START = '\uE004';
    private static final char STRIKE_END = '\uE005';
    private static final Pattern TOKEN_PLACEHOLDER_PATTERN = Pattern.compile(TOKEN_START + "(\\d+)" + TOKEN_END);
    private static final Pattern BOLD_PATTERN = stylePattern("\\*");
    private static final Pattern ITALIC_PATTERN = stylePattern("_");
    private static final Pattern STRIKE_PATTERN = stylePattern("~");
    /** Leaves out bullets and others that have no effect. An exclamation mark would turn a link into an image. */
    private static final Pattern MARKDOWN_SPECIAL_PATTERN = Pattern.compile("[\\\\`]|[*_](?!\\s|\\z)|!(?=" + TOKEN_START + ")");
    private static final Pattern MARKDOWN_LABEL_SPECIAL_PATTERN = Pattern.compile("[\\\\`*_\\[\\]]");

    private SlackMessageText() {
    }

    static String toMarkdown(String text) {
        return convert(text, true);
    }

    static String toPlainText(String text) {
        return convert(text, false);
    }

    /**
     * Split into a plain text title and a description in Markdown. The first line or sentence becomes the title, the
     * rest the description. If the title cannot hold all of its part, the description has the whole message.
     */
    static String[] toTitleAndDescription(String text) {
        String message = Strings.nullToEmpty(text).trim();
        if (message.isEmpty()) {
            return new String[]{"Untitled", ""};
        }

        int titleEnd = findTitleEnd(message);
        String titlePart = message.substring(0, titleEnd);
        String title = toTitle(titlePart);
        boolean isWholeInDescription = title.length() > TITLE_MAX_LENGTH
                || titlePart.contains(CODE_BLOCK_FENCE)
                || LABELED_LINK_PATTERN.matcher(titlePart).results()
                .anyMatch(match -> !match.group(1).contains(match.group(2)));
        if (title.isEmpty()) {
            title = toTitle(message);
        }
        if (title.length() > TITLE_MAX_LENGTH) {
            title = title.substring(0, Character.isHighSurrogate(title.charAt(TITLE_MAX_LENGTH - 1)) ? TITLE_MAX_LENGTH - 1 : TITLE_MAX_LENGTH) + "...";
        }
        return new String[]{
                title.isEmpty() ? "Untitled" : title,
                toMarkdown(isWholeInDescription ? message : message.substring(titleEnd)).trim()};
    }

    private static int findTitleEnd(String message) {
        int newlineIndex = message.indexOf('\n');
        if (newlineIndex > 0 && toTitle(message.substring(0, newlineIndex)).length() < TITLE_MAX_LENGTH) {
            return newlineIndex;
        }
        for (int index = message.indexOf(". "); index > 0; index = message.indexOf(". ", index + 1)) {
            String sentence = message.substring(0, index + 1);
            // Do not break up a link or code
            if (sentence.lastIndexOf('<') > sentence.lastIndexOf('>')
                    || sentence.chars().filter(c -> c == '`').count() % 2 != 0) {
                continue;
            }
            if (toTitle(sentence).length() <= TITLE_MAX_LENGTH) {
                return index + 1;
            }
            break;
        }
        return message.length();
    }

    private static String toTitle(String text) {
        return toPlainText(text).replace(CODE_BLOCK_FENCE, "").replaceAll("\\s+", " ").trim();
    }

    private static String convert(String text, boolean isMarkdown) {
        if (Strings.isNullOrEmpty(text)) {
            return "";
        }

        List<String> tokens = new ArrayList<>();
        String result = TOKEN_PATTERN.matcher(RESERVED_PATTERN.matcher(text).replaceAll(" ")).replaceAll(match -> {
            // Groups by index: block, code, control
            if (match.group(1) != null) {
                tokens.add(convertCodeBlock(match.group(1), isMarkdown));
            } else if (match.group(2) != null) {
                String code = decode(match.group(2));
                tokens.add(isMarkdown ? "`" + code + "`" : code);
            } else {
                tokens.add(convertControl(match.group(3), isMarkdown));
            }
            return TOKEN_START + String.valueOf(tokens.size() - 1) + TOKEN_END;
        });

        result = BOLD_PATTERN.matcher(result).replaceAll(BOLD + "$1" + BOLD);
        result = ITALIC_PATTERN.matcher(result).replaceAll(ITALIC + "$1" + ITALIC);
        result = STRIKE_PATTERN.matcher(result).replaceAll(STRIKE_START + "$1" + STRIKE_END);
        if (isMarkdown) {
            // Characters escaped by Slack are left as is, they are escaped the same way in Markdown
            result = MARKDOWN_SPECIAL_PATTERN.matcher(result).replaceAll("\\\\$0")
                    .replace(String.valueOf(BOLD), "**")
                    .replace(String.valueOf(ITALIC), "*")
                    .replace(String.valueOf(STRIKE_START), "<s>")
                    .replace(String.valueOf(STRIKE_END), "</s>");
        } else {
            result = decode(result.replaceAll("[" + BOLD + ITALIC + STRIKE_START + STRIKE_END + "]", ""));
        }

        return TOKEN_PLACEHOLDER_PATTERN.matcher(result).replaceAll(match ->
                Matcher.quoteReplacement(tokens.get(Integer.parseInt(match.group(1)))));
    }

    /** Slack puts code on the same line as the fence, where Markdown expects the name of a language. */
    private static String convertCodeBlock(String block, boolean isMarkdown) {
        String code = decode(block.replaceAll("^\\n|\\n$", ""));
        return isMarkdown
                ? "\n" + CODE_BLOCK_FENCE + "\n" + code + "\n" + CODE_BLOCK_FENCE + "\n"
                : code;
    }

    private static String convertControl(String control, boolean isMarkdown) {
        int separatorIndex = control.indexOf('|');
        String target = separatorIndex < 0 ? control : control.substring(0, separatorIndex);
        String label = separatorIndex < 0 ? "" : control.substring(separatorIndex + 1);

        if (target.startsWith("http://") || target.startsWith("https://")) {
            return convertLink(target, label, isMarkdown);
        }

        String text;
        if (target.startsWith("@")) {
            text = "@" + (label.isEmpty() ? target.substring(1) : label);
        } else if (target.startsWith("#")) {
            text = "#" + (label.isEmpty() ? "channel" : label);
        } else if (target.equals("!here") || target.equals("!channel") || target.equals("!everyone")) {
            text = "@" + target.substring(1);
        } else if (target.startsWith("!subteam^")) {
            text = label.isEmpty() ? "@group" : label;
        } else if (!label.isEmpty()) {
            text = label;
        } else {
            text = target.replaceFirst("^(?:mailto:|tel:|!)", "");
        }
        return isMarkdown ? escapeLabel(text) : decode(text);
    }

    private static String convertLink(String target, String label, boolean isMarkdown) {
        boolean hasLabel = !label.isBlank() && !label.equals(target);
        if (!isMarkdown) {
            return decode(hasLabel ? label : target);
        }
        String url = decode(target)
                .replace("\\", "%5C")
                .replace("<", "%3C")
                .replace(">", "%3E")
                .replace(" ", "%20");
        return hasLabel
                ? "[" + escapeLabel(label) + "](<" + url.replace("&", "&amp;") + ">)"
                : "<" + url + ">";
    }

    private static String escapeLabel(String label) {
        return MARKDOWN_LABEL_SPECIAL_PATTERN.matcher(label).replaceAll("\\\\$0");
    }

    private static String decode(String text) {
        return text
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&");
    }

    /** Slack only styles whole words, unlike in names such as max_retry_count. */
    private static Pattern stylePattern(String marker) {
        return Pattern.compile("(?<![\\p{L}\\p{N}" + marker + "])" + marker
                + "((?!\\s)[^" + marker + "\\n]*[^\\s" + marker + "])" + marker
                + "(?![\\p{L}\\p{N}" + marker + "])");
    }
}
