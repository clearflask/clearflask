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
    private static final Pattern LINK_PATTERN = Pattern.compile(
            "(?<!\\\\)\\[((?:\\\\.|[^\\]\\\\]){1,1000})]\\((" + LINK_SCHEME + "[^\\s<>|)]{1,2000})(?:\\s+\"[^\"]{0,1000}\")?\\)"
                    + "|(?<!\\\\)<(" + LINK_SCHEME + "[^\\s<>|]{1,2000})>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern URL_LIKE_LABEL_PATTERN = Pattern.compile("^\\W*(?:https?:|www\\.).*", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern HOST_PATTERN = Pattern.compile(
            "[\\p{L}\\p{N}-]{1,63}(?:\\.[\\p{L}\\p{N}-]{1,63}){0,20}\\.\\p{L}[\\p{L}\\p{N}-]{1,62}|\\d{1,3}(?:\\.\\d{1,3}){3}");
    // Invisible or removed when displayed, so they could be used to break up an address
    private static final Pattern LABEL_NOISE_PATTERN = Pattern.compile("[\\p{Cf}\\\\*_~`|]");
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
        String suffix = "";
        if (mentionsAnotherHost(url, label)) {
            Optional<String> hostOpt = getHost(url);
            if (hostOpt.isEmpty()) {
                return "<" + escape(url) + ">";
            }
            suffix = " (" + escape(hostOpt.get()) + ")";
        }
        return "<" + escape(url) + "|" + convertStyles(escape(label.replace("|", ""))) + suffix + ">";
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
        return text
                // Convert bold: **text** → *text*
                .replaceAll("\\*\\*([^*]+)\\*\\*", "*$1*")
                // Convert italic: *text* → _text_
                .replaceAll("(?<!\\*)\\*([^*]+)\\*(?!\\*)", "_$1_")
                // Convert strikethrough: ~~text~~ → ~text~
                .replaceAll("~~([^~]+)~~", "~$1~");
    }
}
