// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.smotana.clearflask.web.ApiException;

import javax.annotation.Nullable;
import javax.ws.rs.core.Response;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.regex.Pattern;

public class CsvUtil {

    private static final String FORMULA_TRIGGER = "[=+\\-@\uFF1D\uFF0B\uFF0D\uFF20]";
    /**
     * Positions where a cell containing a formula may start. Besides the start of the value, spreadsheets in locales
     * that use a semicolon as the list separator split on it and, as they then do not see our quotes at the start of a
     * cell, on line breaks too. Existing apostrophes are included so that a value which already looks escaped is
     * escaped once more and survives an export and import unchanged.
     */
    private static final String AT_VALUE_START = "(?='*+[\t\r\n]|[' \\x0B\\f]*+" + FORMULA_TRIGGER + ")";
    private static final String AT_INNER_CELL_START = "(?=['\" \\x0B\\f]*+" + FORMULA_TRIGGER + ")";
    private static final Pattern ESCAPE = Pattern.compile("^" + AT_VALUE_START + "|(?<=[;\t\r\n])" + AT_INNER_CELL_START);
    private static final Pattern UNESCAPE = Pattern.compile("^'" + AT_VALUE_START + "|(?<=[;\t\r\n])'" + AT_INNER_CELL_START);

    private CsvUtil() {
        // disable ctor
    }

    /**
     * Makes spreadsheet programs treat a user supplied value as plain text. Do not use for numeric columns.
     */
    public static String escapeFormula(@Nullable String value) {
        return value == null ? null : ESCAPE.matcher(value).replaceAll("'");
    }

    /**
     * Reverses {@link #escapeFormula}
     */
    public static String unescapeFormula(@Nullable String value) {
        return value == null ? null : UNESCAPE.matcher(value).replaceAll("");
    }

    /**
     * Fails once the input exceeds a limit rather than silently truncating it. The number of separators is limited
     * because the parser keeps a whole record in memory and even an empty cell costs many times its size in the file.
     *
     * @param maxWait Total time to wait for the client to send data, excludes the time spent processing it
     */
    public static InputStream limit(InputStream in, long maxBytes, long maxSeparators, Duration maxWait) {
        return new LimitedInputStream(in, maxBytes, maxSeparators, maxWait);
    }

    /**
     * Fails once the total time spent waiting for the client to receive data exceeds the limit.
     */
    public static OutputStream limit(OutputStream out, Duration maxWait) {
        return new LimitedOutputStream(out, maxWait);
    }

    private static class LimitedInputStream extends InputStream {
        private final InputStream in;
        private long remainingBytes;
        private long remainingSeparators;
        private long remainingWaitNanos;

        private LimitedInputStream(InputStream in, long maxBytes, long maxSeparators, Duration maxWait) {
            this.in = in;
            this.remainingBytes = maxBytes;
            this.remainingSeparators = maxSeparators;
            this.remainingWaitNanos = maxWait.toNanos();
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            return read(single, 0, 1) == -1 ? -1 : single[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            long startNanos = System.nanoTime();
            int count = in.read(b, off, len);
            remainingWaitNanos -= System.nanoTime() - startNanos;
            if (count <= 0) {
                return count;
            }
            if (remainingWaitNanos < 0) {
                throw new ApiException(Response.Status.BAD_REQUEST, "Upload took too long, please try again or split it into smaller files");
            }
            remainingBytes -= count;
            if (remainingBytes < 0) {
                throw new ApiException(Response.Status.REQUEST_ENTITY_TOO_LARGE, "File is too large, please split it into smaller files");
            }
            for (int i = off; i < off + count; i++) {
                if (b[i] == ',') {
                    remainingSeparators--;
                }
            }
            if (remainingSeparators < 0) {
                throw new ApiException(Response.Status.REQUEST_ENTITY_TOO_LARGE, "File has too many columns, please remove the ones you don't need");
            }
            return count;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    private static class LimitedOutputStream extends OutputStream {
        private final OutputStream out;
        private long remainingWaitNanos;

        private LimitedOutputStream(OutputStream out, Duration maxWait) {
            this.out = out;
            this.remainingWaitNanos = maxWait.toNanos();
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            checkWait();
            long startNanos = System.nanoTime();
            out.write(b, off, len);
            remainingWaitNanos -= System.nanoTime() - startNanos;
            checkWait();
        }

        @Override
        public void flush() throws IOException {
            checkWait();
            long startNanos = System.nanoTime();
            out.flush();
            remainingWaitNanos -= System.nanoTime() - startNanos;
            checkWait();
        }

        @Override
        public void close() throws IOException {
            out.close();
        }

        private void checkWait() throws IOException {
            if (remainingWaitNanos < 0) {
                throw new IOException("Client is receiving data too slowly");
            }
        }
    }
}
