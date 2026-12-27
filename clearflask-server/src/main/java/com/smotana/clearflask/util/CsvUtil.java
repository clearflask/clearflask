// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.smotana.clearflask.web.ApiException;

import javax.annotation.Nullable;
import javax.ws.rs.core.Response;
import java.io.IOException;
import java.io.InputStream;
import java.util.regex.Pattern;

public class CsvUtil {

    /**
     * Text a spreadsheet would evaluate as a formula. Leading apostrophes are included so that a value which already
     * looks escaped is escaped once more and survives an export and import unchanged.
     */
    private static final Pattern FORMULA_PREFIX = Pattern.compile("'*(?:[\t\r\n]|\\s*[=+\\-@\uFF1D\uFF0B\uFF0D\uFF20])");

    private CsvUtil() {
        // disable ctor
    }

    /**
     * Makes spreadsheet programs treat a user supplied value as plain text. Do not use for numeric columns.
     */
    public static String escapeFormula(@Nullable String value) {
        return value != null && FORMULA_PREFIX.matcher(value).lookingAt()
                ? "'" + value
                : value;
    }

    /**
     * Reverses {@link #escapeFormula}
     */
    public static String unescapeFormula(@Nullable String value) {
        return value != null && value.startsWith("'") && FORMULA_PREFIX.matcher(value).lookingAt()
                ? value.substring(1)
                : value;
    }

    /**
     * Fails once the input exceeds a limit rather than silently truncating it. The number of separators is limited
     * because the parser keeps a whole record in memory and even an empty cell costs many times its size in the file.
     */
    public static InputStream limit(InputStream in, long maxBytes, long maxSeparators) {
        return new LimitedInputStream(in, maxBytes, maxSeparators);
    }

    private static class LimitedInputStream extends InputStream {
        private final InputStream in;
        private long remainingBytes;
        private long remainingSeparators;

        private LimitedInputStream(InputStream in, long maxBytes, long maxSeparators) {
            this.in = in;
            this.remainingBytes = maxBytes;
            this.remainingSeparators = maxSeparators;
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            return read(single, 0, 1) == -1 ? -1 : single[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int count = in.read(b, off, len);
            if (count <= 0) {
                return count;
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
}
