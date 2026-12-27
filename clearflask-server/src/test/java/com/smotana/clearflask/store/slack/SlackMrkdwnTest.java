// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.slack;

import com.smotana.clearflask.util.MarkdownAndQuillUtil;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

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
            String text = "[" + part.repeat(20_000);
            assertEquals(SlackMrkdwn.escape(text), SlackMrkdwn.fromMarkdown(text));
        }
    }

    @Test
    public void labelCannotImpersonateAnotherAddress() {
        assertEquals("<https://evil.com>", SlackMrkdwn.fromMarkdown("[https://bank.com](https://evil.com)"));
    }

    private String convertHtml(String html) {
        return SlackMrkdwn.fromMarkdown(markdownAndQuillUtil.quillToMarkdown(html)).trim();
    }
}
