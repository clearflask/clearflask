// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.smotana.clearflask.store.MockModelUtil;
import org.junit.Test;

import static org.junit.Assert.*;

public class QuillDeltaUtilTest {

    @Test(timeout = 10_000L)
    public void deltaBecomesHtml() {
        assertEquals("<div>a <strong>b</strong></div><ul><li>c</li><li>d</li></ul>", QuillDeltaUtil.toHtml(
                "{\"ops\":[{\"insert\":\"a \"},{\"insert\":\"b\",\"attributes\":{\"bold\":true}},{\"insert\":\"\\n\"}"
                        + ",{\"insert\":\"c\"},{\"insert\":\"\\n\",\"attributes\":{\"list\":\"bullet\"}}"
                        + ",{\"insert\":\"d\"},{\"insert\":\"\\n\",\"attributes\":{\"list\":\"bullet\"}}]}"));
        assertEquals("<div>&lt;b&gt;</div>", QuillDeltaUtil.toHtml("{\"ops\":[{\"insert\":\"<b>\\n\"}]}"));
        // Text that was stored as a JSON string
        assertEquals("<div>a</div><div>b</div>", QuillDeltaUtil.toHtml("{\"ops\":[{\"insert\":\"\\\"a\\\\nb\\\"\"}]}"));
    }

    @Test(timeout = 10_000L)
    public void otherContentIsKept() {
        for (String content : new String[]{null, "", "<div>a</div>", "{\"ops\":[", "{\"ops\":[1]}"}) {
            assertEquals(content, QuillDeltaUtil.toHtml(content));
        }
    }

    @Test(timeout = 10_000L)
    public void storedDeltaIsReadAsHtml() {
        String delta = "{\"ops\":[{\"insert\":\"a\\n\"}]}";
        assertEquals("<div>a</div>", MockModelUtil.getRandomIdea().toBuilder().description(delta).build().getDescriptionAsUnsafeHtml());
        assertEquals("<div>a</div>", MockModelUtil.getRandomComment().toBuilder().content(delta).build().getContentAsUnsafeHtml());
    }
}
