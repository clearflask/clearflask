// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.base.Strings;
import com.smotana.clearflask.store.AccountStore;
import org.junit.Test;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class IdUtilTest {

    @Test
    public void accountIdHasLongSuffixWithinColumnLength() {
        AccountStore store = mock(AccountStore.class, CALLS_REAL_METHODS);
        String shortId = store.genAccountId("My Company, Inc.");
        assertTrue(shortId, shortId.matches("my-company-inc-[0-9a-z]{12}"));
        assertNotEquals(shortId, store.genAccountId("My Company, Inc."));

        String longId = store.genAccountId(Strings.repeat("a", 200));
        assertTrue(longId, longId.matches("a{41}-[0-9a-z]{12}"));
        assertEquals(IdUtil.CONTENT_UNIQUE_MAX_LENGTH, longId.length());
    }

    @Test
    public void otherIdsKeepTheirFormat() {
        assertTrue(IdUtil.contentUnique("A post with a long title").matches("a-post-with-a-long-title-[0-9a-z]{3}"));
        assertTrue(IdUtil.contentUnique("abc").matches("abc-[0-9a-z]{8}"));
    }
}
