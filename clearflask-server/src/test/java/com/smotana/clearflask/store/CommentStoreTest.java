// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import org.junit.Test;

import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

public class CommentStoreTest {

    @Test(timeout = 10_000L)
    public void genCommentId_isUniqueWithinTheLimitOfAnId() {
        CommentStore store = mock(CommentStore.class, CALLS_REAL_METHODS);
        String commentId = store.genCommentId();
        assertTrue(commentId, commentId.matches("[0-9a-f]{32}"));
        assertNotEquals(commentId, store.genCommentId());
    }
}
