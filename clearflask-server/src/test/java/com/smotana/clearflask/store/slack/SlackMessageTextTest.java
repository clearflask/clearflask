// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.slack;

import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.parser.Parser;
import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

public class SlackMessageTextTest {

    @Test
    public void linksAreNotStyled() {
        String text = "Export &amp; import broken, see <https://e.com/docs/my_long_page_name?a=1&amp;b=2>";
        assertHtml("<p>Export &amp; import broken, see <a href=\"https://e.com/docs/my_long_page_name?a=1&amp;b=2\">"
                + "https://e.com/docs/my_long_page_name?a=1&amp;b=2</a></p>", text);
        assertEquals("Export & import broken, see https://e.com/docs/my_long_page_name?a=1&b=2", SlackMessageText.toPlainText(text));
        assertHtml("<p>wow!<a href=\"https://e.com/a_b_c_(d)?a=1&amp;copy=2\">x_y_z [&lt;1&gt;]</a></p>",
                "wow!<https://e.com/a_b_c_(d)?a=1&amp;copy=2|x_y_z [&lt;1&gt;]>");
        assertHtml("<p><strong>see <a href=\"https://e.com\">docs</a></strong></p>", "*see <https://e.com|docs>*");
    }

    @Test
    public void onlyWholeWordsAreStyled() {
        assertHtml("<p><strong>bold</strong>, <em>it</em> <s>gone</s> <em><strong>both</strong></em></p>", "*bold*, _it_ ~gone~ _*both*_");
        for (String text : new String[]{"max_retry_count", "2*3*4", "__init__", "**x**", "C:\\a_x_\\*y*z", "a * b * c", "`` x", "&lt;b&gt; &amp;amp;"}) {
            assertHtml("<p>" + text + "</p>", text);
        }
        assertEquals("bold, it gone <b> max_retry_count", SlackMessageText.toPlainText("*bold*, _it_ ~gone~ &lt;b&gt; max_retry_count"));
    }

    @Test
    public void codeIsKept() {
        assertHtml("<p>Error log:</p>\n<pre><code>const a = 1 &lt; 2;\nfoo_bar_baz(*x*);\nreturn a;\n</code></pre>\n<p>after <em>text</em></p>",
                "Error log:\n```const a = 1 &lt; 2;\nfoo_bar_baz(*x*);\nreturn a;```\nafter _text_");
        assertHtml("<pre><code>a\n  b\n</code></pre>", "```\na\n  b\n```");
        assertHtml("<p>set <code>my_var_name &amp;&amp; *x*</code></p>", "set `my_var_name &amp;&amp; *x*`");
    }

    @Test
    public void controlSequencesAreReadable() {
        assertEquals("mail help@acme.com or 555-1234, a@b.com",
                SlackMessageText.toPlainText("mail <mailto:help@acme.com|help@acme.com> or <tel:+15551234|555-1234>, <mailto:a@b.com>"));
        assertEquals("@here @channel @devs @group #general #channel @U1 @bob Feb 18",
                SlackMessageText.toPlainText("<!here> <!channel|channel> <!subteam^S1|@devs> <!subteam^S2> <#C1|general> <#C2> <@U1> <@U2|bob> <!date^1392734382^{date}|Feb 18>"));
        assertHtml("<p>#a_b_c</p>", "<#C1|a_b_c>");
    }

    @Test
    public void titleIsPlainText() {
        assertSplit("Export & import", "Fix <s>x</s>", "*Export &amp; import*\nFix ~x~");
        assertSplit("One.", "**Two**.", "One. *Two*.");
        assertSplit("short", "", "short");
        assertSplit("Untitled", "", " ");
        assertSplit("Untitled", "", null);
        // Sentence does not end within a link
        assertSplit("See a. b now.", "See [a. b](<https://e.com>) now. Bye", "See <https://e.com|a. b> now. Bye");
        // Address would be lost
        assertSplit("see docs", "see [docs](<https://e.com>)", "see <https://e.com|docs>");
        assertSplit("see e.com", "", "see <https://e.com|e.com>");
        // Code spans the title
        assertSplit("Error: a_b_c", "```\nError: a_b_c\nline 2\n```\n\nafter", "```Error: a_b_c\nline 2```\nafter");
        assertSplit("a b", "```\na\nb\n```", "```\na\nb\n```");
        assertSplit("x".repeat(200) + "...", "x".repeat(300), "x".repeat(300));
    }

    @Test(timeout = 10_000L)
    public void longTextIsHandled() {
        for (String part : new String[]{"*a ", "_a", "~", "`", "```", "<", "<a|", "*_~", ". ", "a. <"}) {
            SlackMessageText.toTitleAndDescription(part.repeat(40_000 / part.length()));
        }
    }

    private void assertSplit(String title, String description, String text) {
        assertArrayEquals(new String[]{title, description}, SlackMessageText.toTitleAndDescription(text));
    }

    private void assertHtml(String html, String text) {
        assertEquals(html, HtmlRenderer.builder().build().render(Parser.builder().build().parse(SlackMessageText.toMarkdown(text))).trim());
    }
}
