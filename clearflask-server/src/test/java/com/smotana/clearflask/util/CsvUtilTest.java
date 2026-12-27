// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.smotana.clearflask.web.ApiException;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

public class CsvUtilTest {

    @Test
    public void escapesFormulasAndReversesThem() {
        for (String value : new String[]{"=1+1", "+1", "-1", "@SUM(A1)", "\tx", "\rx", "\nx", "  =1", "\uFF1D1", "'=1", "''=1"}) {
            assertEquals("'" + value, CsvUtil.escapeFormula(value));
            assertEquals(value, CsvUtil.unescapeFormula(CsvUtil.escapeFormula(value)));
        }
    }

    @Test
    public void leavesOtherTextAlone() {
        for (String value : new String[]{null, "", "Title", "a=b", "a@example.com", "'quoted'", " indented", "'"}) {
            assertEquals(value, CsvUtil.escapeFormula(value));
            assertEquals(value, CsvUtil.unescapeFormula(value));
        }
    }

    @Test
    public void limitsInput() throws Exception {
        assertEquals("a,b", read("a,b", 3, 1));
        assertThrows(ApiException.class, () -> read("a,bc", 3, 1));
        assertThrows(ApiException.class, () -> read("a,,", 3, 1));
    }

    private String read(String content, long maxBytes, long maxSeparators) throws Exception {
        return new String(CsvUtil.limit(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)), maxBytes, maxSeparators)
                .readAllBytes(), StandardCharsets.UTF_8);
    }
}
