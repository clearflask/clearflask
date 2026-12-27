// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.slack;

import com.smotana.clearflask.util.MarkdownAndQuillUtil;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SlackMrkdwnTest {

    private final MarkdownAndQuillUtil markdownAndQuillUtil = new MarkdownAndQuillUtil();

    @Test
    public void controlSequencesAreNeverEmitted() {
        for (String html : new String[]{
                "<div>[x](!channel) hi</div>",
                "<div>[x](!here)</div>",
                "<div>[x](@U12345) and [y](#C12345)</div>",
                "<div>[x](!subteam^S1)</div>",
                "<div>&lt;!channel&gt; &lt;@U12345&gt;</div>",
                "<div>[x](https://a.com|&lt;!here&gt;)</div>",
                "<pre>&lt;!channel&gt;</pre>",
                "<pre class=\"ql-syntax\">&lt;!channel&gt; [x](!here)</pre>",
                "<a href=\"!channel\">x</a>",
                "<a href=\"https://a.com\">&lt;!channel&gt;</a>",
                "<div>\uE0000\uE001 [x](!channel)</div>",
        }) {
            String result = convertHtml(html);
            assertFalse(html + " -> " + result, result.matches("(?s).*<[!@#].*"));
        }
        assertEquals("&lt;!channel&gt;", SlackMrkdwn.escape("<!channel>"));
    }

    @Test
    public void formattingIsKept() {
        assertEquals("<https://a.com/?b=1&amp;c=2|link>", convertHtml("<a href=\"https://a.com/?b=1&amp;c=2\">link</a>"));
        assertEquals("<https://a.com/x>", convertHtml("<a href=\"https://a.com/x\">https://a.com/x</a>"));
        assertEquals("<mailto:a@b.com|write us>", convertHtml("<a href=\"mailto:a@b.com\">write us</a>"));
        assertEquals("_italic_", convertHtml("<em>italic</em>"));
        assertEquals("> quoted", convertHtml("<blockquote>quoted</blockquote>"));
        assertEquals("_see <https://a.com|x>_", SlackMrkdwn.fromMarkdown("*see [x](https://a.com)*"));
        assertEquals("<https://ok.com|ab>", SlackMrkdwn.fromMarkdown("[a|b](https://ok.com)"));
        assertEquals("<https://ok.com/a_b_c*d*|x>", SlackMrkdwn.fromMarkdown("[x](https://ok.com/a_b_c*d*)"));
        assertEquals("a &lt; b &amp; c", SlackMrkdwn.fromMarkdown("a < b & c"));
        assertEquals("", SlackMrkdwn.fromMarkdown(null));
    }

    @Test(timeout = 10_000L)
    public void longTextIsHandled() {
        for (String part : new String[]{"[", "[a](https://", "a", "[a", "<https://"}) {
            String text = "[" + part.repeat(5_000);
            assertEquals(SlackMrkdwn.escape(text), SlackMrkdwn.fromMarkdown(text));
        }
        for (String part : new String[]{"a", "a.", "1.", "a-"}) {
            SlackMrkdwn.fromMarkdown(("[" + part.repeat(1000 / part.length()) + "](https://a.com) ").repeat(100));
        }
    }

    @Test
    public void labelCannotImpersonateAnotherAddress() {
        assertEquals("<https://evil.com>", SlackMrkdwn.fromMarkdown("[https://bank.com](https://evil.com)"));
        assertEquals("<https://evil.com|bank.com/login (evil.com)>", SlackMrkdwn.fromMarkdown("[bank.com/login](https://evil.com)"));
        assertEquals("<https://evil.com|Go to https://bank.com (evil.com)>", SlackMrkdwn.fromMarkdown("[Go to https://bank.com](https://evil.com)"));
        assertEquals("<https://bank.com@evil.com/|bank.com (evil.com)>", SlackMrkdwn.fromMarkdown("[bank.com](https://bank.com@evil.com/)"));
        assertEquals("<https://evil.com?bank.com|bank.com (evil.com)>", SlackMrkdwn.fromMarkdown("[bank.com](https://evil.com?bank.com)"));
        assertEquals("<https://evil.com\\@bank.com>", SlackMrkdwn.fromMarkdown("[bank.com](https://evil.com\\@bank.com)"));
        assertEquals("<mailto:a@evil.com>", SlackMrkdwn.fromMarkdown("[help@bank.com](mailto:a@evil.com)"));
        assertEquals("<https://evil.com|10.0.0.1 (evil.com)>", SlackMrkdwn.fromMarkdown("[10.0.0.1](https://evil.com)"));
        for (String label : new String[]{"bank\u200B.com", "bank\uFF0Ecom", "bank\u3002com", "bank\\.com", "**bank**.com", "ba|nk.com", "bank.xn--p1ai"}) {
            String result = SlackMrkdwn.fromMarkdown("[" + label + "](https://evil.com)");
            assertTrue(label + " -> " + result, result.endsWith(" (evil.com)>"));
        }

        // Own address
        assertEquals("<https://www.a.com/x|see A.com>", SlackMrkdwn.fromMarkdown("[see A.com](https://www.a.com/x)"));
        assertEquals("<https://a.com/x.html|a.com/x.html>", SlackMrkdwn.fromMarkdown("[a.com/x.html](https://a.com/x.html)"));
        assertEquals("<mailto:a@b.com|a@b.com>", SlackMrkdwn.fromMarkdown("[a@b.com](mailto:a@b.com)"));
        assertEquals("<https://a.com|v1.2, e.g. this>", SlackMrkdwn.fromMarkdown("[v1.2, e.g. this](https://a.com)"));
    }

    private String convertHtml(String html) {
        return SlackMrkdwn.fromMarkdown(markdownAndQuillUtil.quillToMarkdown(html)).trim();
    }
}
