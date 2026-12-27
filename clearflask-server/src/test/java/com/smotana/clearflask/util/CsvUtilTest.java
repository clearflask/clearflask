// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.smotana.clearflask.web.ApiException;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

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
    public void escapesFormulasInCellsSplitOnOtherSeparators() {
        assertEquals("x;https://example.com/;'=HYPERLINK(B2&A3)", CsvUtil.escapeFormula("x;https://example.com/;=HYPERLINK(B2&A3)"));
        assertEquals("'=1;'=2", CsvUtil.escapeFormula("=1;=2"));
        assertEquals("x\n'=1", CsvUtil.escapeFormula("x\n=1"));
        assertEquals("x;'\"=1;y", CsvUtil.escapeFormula("x;\"=1;y"));
        assertEquals("a; '=1", CsvUtil.unescapeFormula("a; '=1"));
    }

    @Test
    public void escapingIsReversible() {
        char[] alphabet = "=-;'\" \t\nx".toCharArray();
        for (int seed = 0; seed < Math.pow(alphabet.length, 5); seed++) {
            StringBuilder value = new StringBuilder();
            for (int remaining = seed; remaining > 0; remaining /= alphabet.length) {
                value.append(alphabet[remaining % alphabet.length]);
            }
            String escaped = CsvUtil.escapeFormula(value.toString());
            assertEquals(value.toString(), CsvUtil.unescapeFormula(escaped));
            // A quote at the start of the whole value is escaped by the CSV format itself
            assertFalse(escaped, escaped.trim().startsWith("="));
            assertFalse(escaped, Pattern.compile("[;\t\n][\" ]*=").matcher(escaped).find());
        }
    }

    @Test
    public void leavesOtherTextAlone() {
        for (String value : new String[]{"a; b", "a;b=c", "a\nb", "\"-5\"", null, "", "Title", "a=b", "a@example.com", "'quoted'", " indented", "'"}) {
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

    @Test
    public void limitsTimeWaitingForClient() throws Exception {
        InputStream slowIn = new InputStream() {
            @Override
            public int read() {
                sleep();
                return 'a';
            }
        };
        InputStream limitedIn = CsvUtil.limit(slowIn, 1_000, 1_000, Duration.ofMillis(100));
        assertEquals('a', limitedIn.read());
        // Time spent between reads does not count
        Thread.sleep(200);
        assertEquals('a', limitedIn.read());
        assertThrows(ApiException.class, () -> {
            for (int i = 0; i < 100; i++) {
                limitedIn.read();
            }
        });

        AtomicInteger written = new AtomicInteger();
        OutputStream limitedOut = CsvUtil.limit(new OutputStream() {
            @Override
            public void write(int b) {
                sleep();
                written.incrementAndGet();
            }
        }, Duration.ofMillis(100));
        limitedOut.write('a');
        Thread.sleep(200);
        limitedOut.write('a');
        assertThrows(IOException.class, () -> {
            for (int i = 0; i < 100; i++) {
                limitedOut.write('a');
            }
        });
        // Closing the archive must not wait for the client again
        int writtenBefore = written.get();
        assertThrows(IOException.class, () -> limitedOut.write('a'));
        assertEquals(writtenBefore, written.get());
    }

    private static void sleep() {
        try {
            Thread.sleep(10);
        } catch (InterruptedException ex) {
            throw new RuntimeException(ex);
        }
    }

    private String read(String content, long maxBytes, long maxSeparators) throws Exception {
        return new String(CsvUtil.limit(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)), maxBytes, maxSeparators, Duration.ofMinutes(1))
                .readAllBytes(), StandardCharsets.UTF_8);
    }
}
