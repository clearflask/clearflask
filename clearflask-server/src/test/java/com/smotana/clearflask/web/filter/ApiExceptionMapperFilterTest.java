// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.filter;

import com.google.common.base.Throwables;
import org.junit.Test;

import javax.servlet.ServletException;

import static org.junit.Assert.*;

public class ApiExceptionMapperFilterTest {

    @Test
    public void longMessagesAreTruncatedForLogging() {
        Exception root = new IllegalStateException("a".repeat(1_000_000));
        Throwable limited = ApiExceptionMapperFilter.limitMessages(new ServletException(root));
        assertTrue(Throwables.getStackTraceAsString(limited).length() < 50_000);
        assertEquals(2, Throwables.getCausalChain(limited).size());
        assertTrue(limited.getCause().getMessage().startsWith("java.lang.IllegalStateException: aaa"));
        assertArrayEquals(root.getStackTrace(), limited.getCause().getStackTrace());

        Exception ordinary = new ServletException(new IllegalStateException("test"));
        assertSame(ordinary, ApiExceptionMapperFilter.limitMessages(ordinary));
    }
}
