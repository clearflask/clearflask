// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.base.Strings;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.UserStore;
import org.junit.Test;

import java.util.Optional;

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
    public void userIdCannotBeObtainedAgainByName() {
        UserStore store = mock(UserStore.class, CALLS_REAL_METHODS);
        String userId = store.genUserId(Optional.of("A name of thirty characters ab"));
        assertTrue(userId, userId.matches("a-name-of-thirty-characters-ab-[0-9a-z]{12}"));
        assertTrue(store.genUserId(Optional.empty()).matches("[0-9a-f]{32}"));
    }

    @Test
    public void otherIdsKeepTheirFormat() {
        assertTrue(IdUtil.contentUnique("A post with a long title").matches("a-post-with-a-long-title-[0-9a-z]{3}"));
        assertTrue(IdUtil.contentUnique("abc").matches("abc-[0-9a-z]{8}"));
    }
}
