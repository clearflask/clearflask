// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.filter;

import com.google.common.base.Throwables;
import org.junit.Test;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class ApiExceptionMapperFilterTest {

    @Test
    public void unfinishedResponseIsAborted() throws Exception {
        ApiExceptionMapperFilter filter = new ApiExceptionMapperFilter();
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        FilterChain ioFailure = (req, res) -> {
            throw new IOException("test");
        };
        when(response.isCommitted()).thenReturn(true);
        filter.doFilter(request, response, ioFailure);

        when(request.getAttribute(ApiExceptionMapperFilter.ABORT_RESPONSE_ATTRIBUTE)).thenReturn(true);
        assertThrows(ServletException.class, () -> filter.doFilter(request, response, ioFailure));
        assertThrows(ServletException.class, () -> filter.doFilter(request, response, (req, res) -> {
        }));
        // An error response can still be sent
        when(response.isCommitted()).thenReturn(false);
        filter.doFilter(request, response, (req, res) -> {
        });
    }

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
