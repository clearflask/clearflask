// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.jira;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.html.HtmlEscapers;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.smotana.clearflask.util.QuillDeltaUtil;
import com.smotana.clearflask.web.security.Sanitizer;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts between Atlassian Document Format (ADF) used by Jira and HTML of the Quill editor used by ClearFlask.
 *
 * ADF Structure:
 * {
 *   "version": 1,
 *   "type": "doc",
 *   "content": [
 *     {
 *       "type": "paragraph",
 *       "content": [
 *         { "type": "text", "text": "Hello" },
 *         { "type": "text", "text": " World", "marks": [{ "type": "strong" }] }
 *       ]
 *     }
 *   ]
 * }
 */
@Singleton
public class AdfQuillConverter {

    private static final int MAX_DEPTH = 50;
    private static final String MEDIA_PLACEHOLDER = "[Media]";
    private static final ImmutableSet<String> INLINE_TYPES = ImmutableSet.of(
            "text", "hardBreak", "mention", "emoji", "inlineCard", "date", "status", "mediaInline", "placeholder", "inlineExtension");
    private static final ImmutableSet<String> HTML_BLOCKS = ImmutableSet.of(
            "div", "p", "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "li", "blockquote", "pre");
    private static final ImmutableMap<String, String> HTML_TAG_TO_ADF_MARK = ImmutableMap.of(
            "strong", "strong", "em", "em", "u", "underline", "s", "strike");
    private static final Pattern INDENT_CLASS_PATTERN = Pattern.compile("ql-indent-([0-9])");

    @Inject
    private Gson gson;
    @Inject
    private Sanitizer sanitizer;

    // ==================== Jira → ClearFlask ====================

    /**
     * Convert a description or a comment of Jira.
     *
     * @param json Value from a payload in JSON, either an ADF document or a string. Webhooks contain the latter.
     * @return Sanitized HTML, empty if there is no content
     */
    public String adfToQuill(String projectId, String ideaId, String json) {
        if (Strings.isNullOrEmpty(json)) {
            return "";
        }

        JsonElement element;
        try {
            element = gson.fromJson(json, JsonElement.class);
        } catch (JsonParseException ex) {
            return plainTextToQuill(projectId, ideaId, json);
        }
        if (element == null || element.isJsonNull()) {
            return "";
        }
        if (!element.isJsonObject()) {
            return plainTextToQuill(projectId, ideaId, element.isJsonPrimitive() ? element.getAsString() : json);
        }

        StringBuilder html = new StringBuilder();
        appendBlocksHtml(html, element.getAsJsonObject(), 0);
        return sanitize(projectId, ideaId, html.toString());
    }

    public String plainTextToQuill(String projectId, String ideaId, String text) {
        StringBuilder html = new StringBuilder();
        for (String paragraph : Strings.nullToEmpty(text).trim().split("(?:\r\n?|\n)(?:[ \t]*(?:\r\n?|\n))+")) {
            if (!paragraph.isEmpty()) {
                html.append("<div>").append(escape(paragraph).replaceAll("\r\n?|\n", "<br>")).append("</div>");
            }
        }
        return sanitize(projectId, ideaId, html.toString());
    }

    private String sanitize(String projectId, String ideaId, String html) {
        return html.isEmpty() ? "" : sanitizer.richHtmlToStore(html, "jira", ideaId, projectId, true);
    }

    private void appendBlocksHtml(StringBuilder html, JsonObject parent, int depth) {
        if (depth > MAX_DEPTH) {
            return;
        }
        StringBuilder inlineHtml = new StringBuilder();
        for (JsonElement childElement : getContent(parent)) {
            JsonObject child = childElement.getAsJsonObject();
            if (INLINE_TYPES.contains(getType(child))) {
                inlineHtml.append(toInlineHtml(child));
                continue;
            }
            appendElement(html, "div", inlineHtml.toString());
            inlineHtml.setLength(0);
            appendBlockHtml(html, child, depth);
        }
        appendElement(html, "div", inlineHtml.toString());
    }

    private void appendBlockHtml(StringBuilder html, JsonObject block, int depth) {
        switch (getType(block)) {
            case "paragraph":
                String paragraphHtml = toInlineHtml(getContent(block));
                appendElement(html, "div", paragraphHtml.isEmpty() ? "<br>" : paragraphHtml);
                break;
            case "heading":
                int level = getAttr(block, "level").map(JsonElement::getAsInt).orElse(1);
                appendElement(html, "h" + Math.max(2, Math.min(4, level)), toInlineHtml(getContent(block)));
                break;
            case "bulletList":
            case "taskList":
            case "decisionList":
                appendListHtml(html, block, "ul", depth);
                break;
            case "orderedList":
                appendListHtml(html, block, "ol", depth);
                break;
            case "codeBlock":
                StringBuilder code = new StringBuilder();
                getContent(block).forEach(node -> code.append(getText(node.getAsJsonObject())));
                appendElement(html, "pre", escape(code.toString()));
                break;
            case "blockquote":
                StringBuilder quoteHtml = new StringBuilder();
                appendBlocksHtml(quoteHtml, block, depth + 1);
                appendElement(html, "blockquote", quoteHtml.toString());
                break;
            case "rule":
                appendElement(html, "div", "---");
                break;
            case "media":
            case "mediaSingle":
            case "mediaGroup":
                appendElement(html, "div", MEDIA_PLACEHOLDER);
                break;
            case "blockCard":
            case "embedCard":
                appendElement(html, "div", getAttr(block, "url")
                        .map(url -> QuillDeltaUtil.toLinkHtml(url.getAsString(), escape(url.getAsString())))
                        .orElse(""));
                break;
            case "expand":
            case "nestedExpand":
                appendElement(html, "div", getAttr(block, "title").map(title -> escape(title.getAsString())).orElse(""));
                appendBlocksHtml(html, block, depth + 1);
                break;
            default:
                // Panels, tables, columns and others only group blocks
                appendBlocksHtml(html, block, depth + 1);
                break;
        }
    }

    private void appendListHtml(StringBuilder html, JsonObject list, String tag, int depth) {
        if (depth > MAX_DEPTH) {
            return;
        }
        StringBuilder itemsHtml = new StringBuilder();
        for (JsonElement itemElement : getContent(list)) {
            JsonObject item = itemElement.getAsJsonObject();
            StringBuilder itemHtml = new StringBuilder();
            if ("taskItem".equals(getType(item))) {
                itemHtml.append(getAttr(item, "state").filter(state -> "DONE".equals(state.getAsString())).isPresent() ? "[x] " : "[ ] ");
            }
            boolean isTextLast = false;
            for (JsonElement childElement : getContent(item)) {
                JsonObject child = childElement.getAsJsonObject();
                if (INLINE_TYPES.contains(getType(child))) {
                    itemHtml.append(toInlineHtml(child));
                } else if ("paragraph".equals(getType(child))) {
                    itemHtml.append(isTextLast ? "<br>" : "").append(toInlineHtml(getContent(child)));
                    isTextLast = true;
                } else {
                    appendBlockHtml(itemHtml, child, depth + 1);
                    isTextLast = false;
                }
            }
            appendElement(itemsHtml, "li", itemHtml.toString());
        }
        appendElement(html, tag, itemsHtml.toString());
    }

    private String toInlineHtml(JsonArray nodes) {
        StringBuilder html = new StringBuilder();
        nodes.forEach(node -> html.append(toInlineHtml(node.getAsJsonObject())));
        return html.toString();
    }

    private String toInlineHtml(JsonObject node) {
        switch (getType(node)) {
            case "hardBreak":
                return "<br>";
            case "mention":
                return escape(getAttr(node, "text").map(JsonElement::getAsString).orElse("@mention"));
            case "emoji":
                return escape(getAttr(node, "text").or(() -> getAttr(node, "shortName")).map(JsonElement::getAsString).orElse(""));
            case "status":
                return escape(getAttr(node, "text").map(JsonElement::getAsString).orElse(""));
            case "date":
                return getAttr(node, "timestamp")
                        .map(timestamp -> LocalDate.ofInstant(Instant.ofEpochMilli(timestamp.getAsLong()), ZoneOffset.UTC).toString())
                        .orElse("");
            case "inlineCard":
                return getAttr(node, "url")
                        .map(url -> QuillDeltaUtil.toLinkHtml(url.getAsString(), escape(url.getAsString())))
                        .orElse("");
            case "mediaInline":
                return MEDIA_PLACEHOLDER;
            default:
                return addMarks(node, escape(getText(node)));
        }
    }

    private String addMarks(JsonObject textNode, String html) {
        if (html.isEmpty() || !textNode.has("marks")) {
            return html;
        }
        for (JsonElement markElement : textNode.getAsJsonArray("marks")) {
            JsonObject mark = markElement.getAsJsonObject();
            switch (getType(mark)) {
                case "strong":
                    html = "<strong>" + html + "</strong>";
                    break;
                case "em":
                    html = "<em>" + html + "</em>";
                    break;
                case "underline":
                    html = "<u>" + html + "</u>";
                    break;
                case "strike":
                    html = "<s>" + html + "</s>";
                    break;
                case "link":
                    Optional<JsonElement> hrefOpt = getAttr(mark, "href");
                    if (hrefOpt.isPresent()) {
                        html = QuillDeltaUtil.toLinkHtml(hrefOpt.get().getAsString(), html);
                    }
                    break;
                default:
                    // No equivalent in the editor
                    break;
            }
        }
        return html;
    }

    private static void appendElement(StringBuilder html, String tag, String contentHtml) {
        if (!contentHtml.isEmpty()) {
            html.append("<").append(tag).append(">").append(contentHtml).append("</").append(tag).append(">");
        }
    }

    private static String getType(JsonObject node) {
        return node.has("type") ? node.get("type").getAsString() : "";
    }

    private static String getText(JsonObject node) {
        return node.has("text") ? node.get("text").getAsString() : "";
    }

    private static JsonArray getContent(JsonObject node) {
        return node.has("content") && node.get("content").isJsonArray() ? node.getAsJsonArray("content") : new JsonArray();
    }

    private static Optional<JsonElement> getAttr(JsonObject node, String name) {
        return Optional.ofNullable(node.get("attrs"))
                .filter(JsonElement::isJsonObject)
                .map(attrs -> attrs.getAsJsonObject().get(name))
                .filter(attr -> !attr.isJsonNull());
    }

    private static String escape(String text) {
        return HtmlEscapers.htmlEscaper().escape(text);
    }

    // ==================== ClearFlask → Jira ====================

    /**
     * Convert stored content.
     *
     * @param introOpt Text to add as the first paragraph
     * @param html Unsanitized HTML
     * @return ADF document as JSON string
     */
    public String quillToAdf(String projectId, String ideaId, Optional<String> introOpt, String html) {
        JsonArray content = new JsonArray();
        introOpt.ifPresent(intro -> content.add(createAdfBlock("paragraph", createAdfText(intro, new JsonArray()))));
        if (!Strings.isNullOrEmpty(html)) {
            convertHtmlToAdf(Jsoup.parseBodyFragment(sanitize(projectId, ideaId, html)).body(), content, false);
        }
        if (content.size() == 0) {
            content.add(createAdfBlock("paragraph"));
        }

        JsonObject adf = new JsonObject();
        adf.addProperty("version", 1);
        adf.addProperty("type", "doc");
        adf.add("content", content);
        return gson.toJson(adf);
    }

    /**
     * @param isNested Whether within a list or a quote, where ADF does not allow headings and quotes
     */
    private void convertHtmlToAdf(Element parent, JsonArray blocks, boolean isNested) {
        JsonArray inlines = new JsonArray();
        for (Node child : parent.childNodes()) {
            if (!(child instanceof Element) || !HTML_BLOCKS.contains(((Element) child).tagName())) {
                convertInlineToAdf(child, new JsonArray(), inlines);
                continue;
            }
            inlines = flushParagraph(inlines, blocks);

            Element element = (Element) child;
            switch (element.tagName()) {
                case "ul":
                case "ol":
                    convertListToAdf(element, blocks);
                    break;
                case "pre":
                    String code = getWholeText(element).replaceAll("\n+$", "");
                    if (!code.isEmpty()) {
                        blocks.add(createAdfBlock("codeBlock", createAdfText(code, new JsonArray())));
                    }
                    break;
                case "blockquote":
                    JsonArray quoted = new JsonArray();
                    convertHtmlToAdf(element, quoted, true);
                    if (isNested) {
                        blocks.addAll(quoted);
                    } else if (quoted.size() > 0) {
                        JsonObject blockquote = createAdfBlock("blockquote");
                        blockquote.add("content", quoted);
                        blocks.add(blockquote);
                    }
                    break;
                case "h1":
                case "h2":
                case "h3":
                case "h4":
                case "h5":
                case "h6":
                    JsonArray headingInlines = new JsonArray();
                    element.childNodes().forEach(node -> convertInlineToAdf(node, new JsonArray(), headingInlines));
                    int sizePrevious = blocks.size();
                    flushParagraph(headingInlines, blocks);
                    if (!isNested && blocks.size() > sizePrevious) {
                        JsonObject heading = blocks.get(blocks.size() - 1).getAsJsonObject();
                        JsonObject attrs = new JsonObject();
                        attrs.addProperty("level", element.tagName().charAt(1) - '0');
                        heading.addProperty("type", "heading");
                        heading.add("attrs", attrs);
                    }
                    break;
                default:
                    convertHtmlToAdf(element, blocks, isNested);
                    break;
            }
        }
        flushParagraph(inlines, blocks);
    }

    /** The editor has flat lists where nested items are only marked as indented */
    private void convertListToAdf(Element listElement, JsonArray blocks) {
        String listType = "ol".equals(listElement.tagName()) ? "orderedList" : "bulletList";
        String prefix = !listElement.hasAttr("data-checked") ? ""
                : ("true".equals(listElement.attr("data-checked")) ? "[x] " : "[ ] ");
        Deque<JsonArray> lists = new ArrayDeque<>();
        for (Element itemElement : listElement.children()) {
            JsonArray itemBlocks = new JsonArray();
            if ("li".equals(itemElement.tagName())) {
                if (!prefix.isEmpty()) {
                    itemElement.prependText(prefix);
                }
                convertHtmlToAdf(itemElement, itemBlocks, true);
            } else {
                Element wrapper = new Element("li");
                wrapper.appendChild(itemElement.clone());
                convertHtmlToAdf(wrapper, itemBlocks, true);
            }
            // Items have to start with a paragraph
            JsonArray itemContent = new JsonArray();
            if (itemBlocks.size() == 0 || !"paragraph".equals(getType(itemBlocks.get(0).getAsJsonObject()))) {
                itemContent.add(createAdfBlock("paragraph"));
            }
            itemContent.addAll(itemBlocks);
            JsonObject item = createAdfBlock("listItem");
            item.add("content", itemContent);

            Matcher indentMatcher = INDENT_CLASS_PATTERN.matcher(itemElement.className());
            int depth = indentMatcher.find() ? Integer.parseInt(indentMatcher.group(1)) : 0;
            while (lists.size() > depth + 1) {
                lists.pop();
            }
            if (lists.isEmpty()) {
                lists.push(addAdfList(listType, blocks));
            }
            // Levels may be skipped in the editor, but not in ADF
            if (lists.size() <= depth && lists.peek().size() > 0) {
                JsonObject parentItem = lists.peek().get(lists.peek().size() - 1).getAsJsonObject();
                lists.push(addAdfList(listType, parentItem.getAsJsonArray("content")));
            }
            lists.peek().add(item);
        }
    }

    private JsonArray addAdfList(String listType, JsonArray blocks) {
        JsonObject list = createAdfBlock(listType);
        blocks.add(list);
        return list.getAsJsonArray("content");
    }

    private void convertInlineToAdf(Node node, JsonArray marks, JsonArray inlines) {
        if (node instanceof TextNode) {
            String text = ((TextNode) node).getWholeText().replaceAll("[\r\n]+", " ");
            if (!text.isEmpty()) {
                inlines.add(createAdfText(text, marks));
            }
            return;
        }
        if (!(node instanceof Element)) {
            return;
        }

        Element element = (Element) node;
        if ("br".equals(element.tagName())) {
            inlines.add(createHardBreak());
            return;
        }
        if ("img".equals(element.tagName())) {
            inlines.add(createAdfText("[Image]", marks));
            return;
        }
        JsonObject mark = null;
        if ("a".equals(element.tagName()) && element.hasAttr("href")) {
            mark = new JsonObject();
            mark.addProperty("type", "link");
            JsonObject attrs = new JsonObject();
            attrs.addProperty("href", element.attr("href"));
            mark.add("attrs", attrs);
        } else if (HTML_TAG_TO_ADF_MARK.containsKey(element.tagName())) {
            mark = new JsonObject();
            mark.addProperty("type", HTML_TAG_TO_ADF_MARK.get(element.tagName()));
        }
        JsonArray childMarks = marks;
        if (mark != null && !marks.contains(mark)) {
            childMarks = marks.deepCopy();
            childMarks.add(mark);
        }
        for (Node child : element.childNodes()) {
            convertInlineToAdf(child, childMarks, inlines);
        }
    }

    private JsonArray flushParagraph(JsonArray inlines, JsonArray blocks) {
        while (inlines.size() > 0 && isBlank(inlines.get(inlines.size() - 1).getAsJsonObject())) {
            inlines.remove(inlines.size() - 1);
        }
        while (inlines.size() > 0 && isBlank(inlines.get(0).getAsJsonObject())) {
            inlines.remove(0);
        }
        if (inlines.size() > 0) {
            JsonObject paragraph = createAdfBlock("paragraph");
            paragraph.add("content", inlines);
            blocks.add(paragraph);
        }
        return new JsonArray();
    }

    private static boolean isBlank(JsonObject inline) {
        return "hardBreak".equals(getType(inline)) || getText(inline).isBlank();
    }

    private static String getWholeText(Node node) {
        if (node instanceof TextNode) {
            return ((TextNode) node).getWholeText();
        }
        if (node instanceof Element && "br".equals(((Element) node).tagName())) {
            return "\n";
        }
        StringBuilder text = new StringBuilder();
        node.childNodes().forEach(child -> text.append(getWholeText(child)));
        return text.toString();
    }

    private static JsonObject createAdfBlock(String type, JsonObject... content) {
        JsonObject block = new JsonObject();
        block.addProperty("type", type);
        JsonArray contentArray = new JsonArray();
        for (JsonObject node : content) {
            contentArray.add(node);
        }
        block.add("content", contentArray);
        return block;
    }

    private static JsonObject createHardBreak() {
        JsonObject hardBreak = new JsonObject();
        hardBreak.addProperty("type", "hardBreak");
        return hardBreak;
    }

    private static JsonObject createAdfText(String text, JsonArray marks) {
        JsonObject textNode = new JsonObject();
        textNode.addProperty("type", "text");
        textNode.addProperty("text", text);
        if (marks.size() > 0) {
            textNode.add("marks", marks.deepCopy());
        }
        return textNode;
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(AdfQuillConverter.class).asEagerSingleton();
            }
        };
    }
}
