// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.html.HtmlEscapers;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/**
 * Content imported from Jira used to be stored in the format internal to the editor (Delta) instead of as HTML.
 */
public class QuillDeltaUtil {

    private static final String DELTA_PREFIX = "{\"ops\":[";
    private static final Gson GSON = new Gson();

    private QuillDeltaUtil() {
        // disallow ctor
    }

    /** @return Unsanitized HTML, content that is not in the Delta format is returned as is */
    public static String toHtml(String content) {
        if (content == null || !content.startsWith(DELTA_PREFIX)) {
            return content;
        }
        try {
            return deltaToHtml(GSON.fromJson(content, JsonObject.class).getAsJsonArray("ops"));
        } catch (RuntimeException ex) {
            return content;
        }
    }

    private static String deltaToHtml(JsonArray ops) {
        StringBuilder html = new StringBuilder();
        StringBuilder line = new StringBuilder();
        for (JsonElement opElement : ops) {
            JsonObject op = opElement.getAsJsonObject();
            if (!op.has("insert") || !op.get("insert").isJsonPrimitive()) {
                continue;
            }
            JsonObject attrs = op.has("attributes") ? op.getAsJsonObject("attributes") : new JsonObject();
            String text = decodeLiteral(op.get("insert").getAsString());
            if (attrs.has("code-block")) {
                html.append(line).append("<pre>").append(escape(text)).append("</pre>");
                line.setLength(0);
                continue;
            }
            String[] parts = text.split("\n", -1);
            for (int i = 0; i < parts.length; i++) {
                if (!parts[i].isEmpty()) {
                    line.append(toInlineHtml(parts[i], attrs));
                }
                if (i < parts.length - 1) {
                    appendLine(html, line.toString(), attrs);
                    line.setLength(0);
                }
            }
        }
        if (line.length() > 0) {
            appendLine(html, line.toString(), new JsonObject());
        }
        return html.toString();
    }

    /** Text used to be stored as a JSON string including quotes and escape characters */
    private static String decodeLiteral(String text) {
        if (text.length() < 2 || !text.startsWith("\"") || !text.endsWith("\"")) {
            return text;
        }
        try {
            return GSON.fromJson(text, JsonPrimitive.class).getAsString();
        } catch (RuntimeException ex) {
            return text;
        }
    }

    private static void appendLine(StringBuilder html, String line, JsonObject attrs) {
        if (attrs.has("header")) {
            appendElement(html, "h" + Math.max(2, Math.min(4, attrs.get("header").getAsInt())), line);
        } else if (attrs.has("blockquote")) {
            appendElement(html, "blockquote", line);
        } else if (attrs.has("list")) {
            String tag = "ordered".equals(attrs.get("list").getAsString()) ? "ol" : "ul";
            String closeTag = "</" + tag + ">";
            String previousEnd = "</li>" + closeTag;
            if (html.length() >= previousEnd.length()
                    && previousEnd.contentEquals(html.subSequence(html.length() - previousEnd.length(), html.length()))) {
                html.setLength(html.length() - closeTag.length());
            } else {
                html.append("<").append(tag).append(">");
            }
            appendElement(html, "li", line);
            html.append(closeTag);
        } else {
            appendElement(html, "div", line.isEmpty() ? "<br>" : line);
        }
    }

    private static void appendElement(StringBuilder html, String tag, String contentHtml) {
        html.append("<").append(tag).append(">").append(contentHtml).append("</").append(tag).append(">");
    }

    private static String toInlineHtml(String text, JsonObject attrs) {
        String html = escape(text);
        if (attrs.has("bold")) {
            html = "<strong>" + html + "</strong>";
        }
        if (attrs.has("italic")) {
            html = "<em>" + html + "</em>";
        }
        if (attrs.has("underline")) {
            html = "<u>" + html + "</u>";
        }
        if (attrs.has("strike")) {
            html = "<s>" + html + "</s>";
        }
        if (attrs.has("link")) {
            html = toLinkHtml(attrs.get("link").getAsString(), html);
        }
        return html;
    }

    /** Attributes have to match what {@link com.smotana.clearflask.web.security.Sanitizer} allows */
    public static String toLinkHtml(String url, String contentHtml) {
        return "<a href=\"" + escape(url) + "\" rel=\"noreferrer noopener ugc\" target=\"_blank\">" + contentHtml + "</a>";
    }

    private static String escape(String text) {
        return HtmlEscapers.htmlEscaper().escape(text);
    }
}
