// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.slack;

import com.google.common.base.Strings;

import java.net.URI;
import java.net.URISyntaxException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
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
    private static final String LINK_REGEX =
            "(?<!\\\\)\\[((?:\\\\.|[^\\]\\\\]){1,1000})]\\((" + LINK_SCHEME + "[^\\s<>|)]{1,2000})(?:\\s+\"[^\"]{0,1000}\")?\\)"
                    + "|(?<!\\\\)<(" + LINK_SCHEME + "[^\\s<>|]{1,2000})>";
    private static final Pattern URL_LIKE_LABEL_PATTERN = Pattern.compile("^\\W*(?:https?:|www\\.).*", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern HOST_PATTERN = Pattern.compile(
            "[\\p{L}\\p{N}-]{1,63}(?:\\.[\\p{L}\\p{N}-]{1,63}){0,20}\\.\\p{L}[\\p{L}\\p{N}-]{1,62}|\\d{1,3}(?:\\.\\d{1,3}){3}");
    // Invisible or removed when displayed, so they could be used to break up an address
    private static final Pattern LABEL_NOISE_PATTERN = Pattern.compile("[\\p{Cf}\\\\*_~`|]");
    private static final Pattern QUOTE_PATTERN = Pattern.compile("(?m)^(?:&gt; ?){1,50}");
    private static final Pattern TOKEN_PATTERN = Pattern.compile(
            LINK_REGEX
                    + "|(?m:^(`{3,})[^`\\n]*\\n((?s:.*?))^\\4[ \\t]*$)"
                    + "|(?<!\\\\)`([^`\\n]+)`",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern HEADING_PATTERN = Pattern.compile("(?m)^(?:([^\\n]*[^\\s])\\n-{2,}|#{3,4} ([^\\n]+))$");
    private static final Pattern UNDERLINE_PATTERN = Pattern.compile("(?<![\\p{L}\\p{N}+])\\+\\+(?!\\s)([^+\\n]*[^\\s+])\\+\\+(?![\\p{L}\\p{N}+])");
    private static final Pattern ESCAPED_PATTERN = Pattern.compile("\\\\([!-/:-@\\[-`{-~])");
    // Private use characters standing in for links, code and others while the rest of the text is converted
    private static final Pattern RESERVED_PATTERN = Pattern.compile("[\uE000-\uE1FF]");
    private static final char TOKEN_START = '\uE000';
    private static final char TOKEN_END = '\uE001';
    private static final char BOLD = '\uE002';
    private static final char ESCAPED_OFFSET = '\uE100';
    private static final Pattern TOKEN_PLACEHOLDER_PATTERN = Pattern.compile(TOKEN_START + "(\\d+)" + TOKEN_END);
    private static final Pattern ESCAPED_PLACEHOLDER_PATTERN = Pattern.compile("[\uE100-\uE1FF]");

    private SlackMrkdwn() {
    }

    static String fromMarkdown(String markdown) {
        if (Strings.isNullOrEmpty(markdown)) {
            return "";
        }

        List<String> tokens = new ArrayList<>();
        String text = TOKEN_PATTERN.matcher(RESERVED_PATTERN.matcher(markdown).replaceAll(" ")).replaceAll(match -> {
            if (match.group(2) != null) {
                tokens.add(link(match.group(2), match.group(1)));
            } else if (match.group(3) != null) {
                tokens.add("<" + escape(match.group(3)) + ">");
            } else if (match.group(5) != null) {
                // Code containing a fence of its own would end early
                tokens.add("```\n" + escape(match.group(5).replace("```", "``\u200B`")) + "```");
            } else {
                tokens.add("`" + escape(match.group(6)) + "`");
            }
            return TOKEN_START + String.valueOf(tokens.size() - 1) + TOKEN_END;
        });

        text = convertStyles(escape(holdEscaped(text)));
        text = QUOTE_PATTERN.matcher(text).replaceAll(match -> match.group().replace("&gt;", ">"));
        text = restoreEscaped(text);

        return TOKEN_PLACEHOLDER_PATTERN.matcher(text).replaceAll(match ->
                Matcher.quoteReplacement(tokens.get(Integer.parseInt(match.group(1)))));
    }

    /** Slack has no way to escape Markdown characters, but they must not be taken for styles before that. */
    private static String holdEscaped(String text) {
        return ESCAPED_PATTERN.matcher(text).replaceAll(match -> String.valueOf((char) (ESCAPED_OFFSET + match.group(1).charAt(0))));
    }

    private static String restoreEscaped(String text) {
        return ESCAPED_PLACEHOLDER_PATTERN.matcher(text).replaceAll(match ->
                Matcher.quoteReplacement(escape(String.valueOf((char) (match.group().charAt(0) - ESCAPED_OFFSET)))));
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
        String suffix = "";
        if (mentionsAnotherHost(url, label)) {
            Optional<String> hostOpt = getHost(url);
            if (hostOpt.isEmpty()) {
                return "<" + escape(url) + ">";
            }
            suffix = " (" + escape(hostOpt.get()) + ")";
        }
        return "<" + escape(url) + "|" + restoreEscaped(convertStyles(escape(holdEscaped(label.replace("\\|", "").replace("|", ""))))) + suffix + ">";
    }

    private static boolean mentionsAnotherHost(String url, String label) {
        String text = LABEL_NOISE_PATTERN.matcher(Normalizer.normalize(label, Normalizer.Form.NFKC)).replaceAll("")
                .replace('\u3002', '.');
        // The label is the address itself
        if (url.regionMatches(true, url.length() - text.length(), text, 0, text.length())
                && url.substring(0, url.length() - text.length()).matches("(?i)" + LINK_SCHEME)) {
            return false;
        }
        String host = getHost(url).map(SlackMrkdwn::withoutWww).orElse("");
        return HOST_PATTERN.matcher(text).results()
                .anyMatch(match -> !withoutWww(match.group()).equals(host));
    }

    private static Optional<String> getHost(String url) {
        try {
            return Optional.ofNullable(new URI(url).getHost());
        } catch (URISyntaxException ex) {
            return Optional.empty();
        }
    }

    private static String withoutWww(String host) {
        String lower = host.toLowerCase(Locale.ROOT);
        return lower.startsWith("www.") ? lower.substring(4) : lower;
    }

    private static String convertStyles(String text) {
        // Convert headings, which Slack does not have, to bold
        text = HEADING_PATTERN.matcher(text).replaceAll(match -> Matcher.quoteReplacement(
                "**" + (match.group(1) != null ? match.group(1) : match.group(2)).replace("**", "").trim() + "**"));
        text = UNDERLINE_PATTERN.matcher(text).replaceAll("$1");
        text = convertItalic(text)
                // Convert bold: **text** → *text*, using a stand-in as it would look like italic
                .replaceAll("\\*\\*([^*]+)\\*\\*", BOLD + "$1" + BOLD);
        // Again for text that is both
        return convertItalic(text)
                .replace(BOLD, '*')
                // Convert strikethrough: ~~text~~ → ~text~
                .replaceAll("~~([^~]+)~~", "~$1~");
    }

    /** Convert italic: *text* → _text_ */
    private static String convertItalic(String text) {
        return text.replaceAll("(?<!\\*)\\*([^*]+)\\*(?!\\*)", "_$1_");
    }
}
