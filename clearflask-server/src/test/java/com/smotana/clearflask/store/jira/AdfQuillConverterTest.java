// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.jira;

import com.google.common.base.Strings;
import com.google.inject.Inject;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.web.security.Sanitizer;
import org.junit.Before;
import org.junit.Test;

import java.util.Optional;

import static org.junit.Assert.*;
import static org.mockito.Mockito.when;

public class AdfQuillConverterTest extends AbstractTest {

    private static final String LINK_ATTRS = " target=\"_blank\" rel=\"noreferrer noopener ugc\"";

    @Inject
    private AdfQuillConverter converter;
    @Inject
    private ContentStore contentStore;

    @Override
    protected void configure() {
        super.configure();
        bindMock(ContentStore.class);
        install(Sanitizer.module());
        install(AdfQuillConverter.module());
    }

    @Before
    public void setupMocks() {
        when(contentStore.getScheme()).thenReturn("https");
    }

    @Test(timeout = 20_000L)
    public void documentBecomesHtml() {
        assertEquals("<div>a <strong>b</strong></div>", toHtml(doc("{'type':'paragraph','content':["
                + "{'type':'text','text':'a '},{'type':'text','text':'b','marks':[{'type':'strong'}]}]}")));
        assertEquals("<h2>a</h2>", toHtml(doc("{'type':'heading','attrs':{'level':1},'content':[{'type':'text','text':'a'}]}")));
        assertEquals("<ul><li>a<ol><li>b</li></ol></li></ul>", toHtml(doc("{'type':'bulletList','content':[{'type':'listItem','content':["
                + paragraph("a") + ",{'type':'orderedList','content':[{'type':'listItem','content':[" + paragraph("b") + "]}]}]}]}")));
        assertEquals("<pre>a\nb</pre>", toHtml(doc("{'type':'codeBlock','content':[{'type':'text','text':'a\\nb'}]}")));
        assertEquals("<div>a</div>", toHtml(doc("{'type':'panel','content':[" + paragraph("a") + "]}")));
        String link = toHtml(doc("{'type':'paragraph','content':[{'type':'text','text':'a','marks':[{'type':'link','attrs':{'href':'https://example.com/?a=1'}}]}]}"));
        assertTrue(link, link.contains("href=\"https://example.com/?a") && link.contains(">a</a>"));
        assertEquals("", toHtml(doc("")));
        assertEquals("", toHtml("null"));
        assertEquals("", toHtml(null));
    }

    @Test(timeout = 20_000L)
    public void contentIsEscapedAndSanitized() {
        assertEquals("<div>&lt;img src&#61;x&gt;</div>", toHtml(doc(paragraph("<img src=x>"))));
        assertFalse(toHtml(doc("{'type':'paragraph','content':[{'type':'text','text':'a','marks':["
                + "{'type':'link','attrs':{'href':'javascript:alert(1)'}}]}]}")).contains("javascript"));
    }

    @Test(timeout = 20_000L)
    public void stringOfWebhookBecomesHtml() {
        assertEquals("<div>a<br />b &#34;c&#34;</div><div>d</div>", toHtml("\"a\\nb \\\"c\\\"\\n\\nd\""));
    }

    @Test(timeout = 20_000L)
    public void deepNestingDoesNotOverflow() {
        assertEquals("", toHtml(doc(Strings.repeat("{'type':'panel','content':[", 200) + paragraph("a") + Strings.repeat("]}", 200))));
    }

    @Test(timeout = 20_000L)
    public void htmlBecomesDocument() {
        assertAdf(paragraph("X wrote:") + ",{'type':'paragraph','content':[{'type':'text','text':'a '},"
                        + "{'type':'text','text':'b','marks':[{'type':'strong'}]},{'type':'hardBreak'},{'type':'text','text':'c'}]}",
                Optional.of("X wrote:"), "<div>a <strong>b</strong><br>c</div><div><br></div>");
        assertAdf("{'type':'bulletList','content':[{'type':'listItem','content':[" + paragraph("a")
                        + ",{'type':'bulletList','content':[{'type':'listItem','content':[" + paragraph("b") + "]}]}]}]}",
                Optional.empty(), "<ul><li>a</li><li class=\"ql-indent-1\">b</li></ul>");
        assertAdf("{'type':'codeBlock','content':[{'type':'text','text':'a\\n  b'}]}", Optional.empty(), "<pre>a\n  b\n</pre>");
        assertAdf("{'type':'heading','content':[{'type':'text','text':'a'}],'attrs':{'level':2}}", Optional.empty(), "<h2>a</h2>");
        assertAdf("{'type':'paragraph','content':[]}", Optional.empty(), "");
        assertTrue(converter.quillToAdf("p", "i", Optional.empty(), "<a href=\"https://example.com/\"" + LINK_ATTRS + ">a</a>")
                .contains("\"marks\":[{\"type\":\"link\",\"attrs\":{\"href\":\"https://example.com/\"}}]"));
    }

    private void assertAdf(String content, Optional<String> introOpt, String html) {
        assertEquals("{'version':1,'type':'doc','content':[".replace('\'', '"') + content.replace('\'', '"') + "]}",
                converter.quillToAdf("p", "i", introOpt, html));
    }

    private String toHtml(String json) {
        return converter.adfToQuill("p", "i", json);
    }

    private static String doc(String content) {
        return ("{'type':'doc','version':1,'content':[" + content + "]}").replace('\'', '"');
    }

    private static String paragraph(String text) {
        return "{'type':'paragraph','content':[{'type':'text','text':'" + text + "'}]}";
    }
}
