// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang.RandomStringUtils;
import org.apache.commons.lang.StringUtils;

import java.security.SecureRandom;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Used for intercepting registration of already registered beans. Handles it by re-registering instead of throwing.
 */
@Slf4j
public class IdUtil {
    private static final int CONTENT_UNIQUE_CONTENT_MAX_LENGTH = 50;
    public static final int CONTENT_UNIQUE_MAX_LENGTH = CONTENT_UNIQUE_CONTENT_MAX_LENGTH + 4;
    private static final int CONTENT_SECRET_RANDOM_LENGTH = 12;
    private static final char[] CONTENT_SECRET_RANDOM_CHARS = "0123456789abcdefghijklmnopqrstuvwxyz".toCharArray();
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    public static final int UUID_DASHLESS_MAX_LENGTH = 32;
    private static final Pattern RANDOM_ID_PATTERN = Pattern.compile("[0-9a-f]{" + UUID_DASHLESS_MAX_LENGTH + "}");

    public static String randomId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /** Whether the id is made up of nothing but random characters, see {@link #randomId()}. */
    public static boolean isRandomId(String id) {
        return RANDOM_ID_PATTERN.matcher(id).matches();
    }

    public static String randomAscId() {
        return UUIDGen.getTimeUUID().toString().replace("-", "");
    }

    public static String contentUnique(String content) {
        String contentPart = contentPart(content, CONTENT_UNIQUE_CONTENT_MAX_LENGTH);
        int randomChars;
        if (contentPart.length() < 5) {
            randomChars = 8;
        } else if (contentPart.length() < 10) {
            randomChars = 5;
        } else if (contentPart.length() < 15) {
            randomChars = 4;
        } else {
            randomChars = 3;
        }
        return (contentPart + '-' + RandomStringUtils.randomAlphanumeric(randomChars))
                .toLowerCase();
    }

    /** Same shape and maximum length as {@link #contentUnique}, but cannot be guessed by knowing the content. */
    public static String contentSecret(String content) {
        return contentPart(content, CONTENT_UNIQUE_MAX_LENGTH - 1 - CONTENT_SECRET_RANDOM_LENGTH)
                + '-' + RandomStringUtils.random(CONTENT_SECRET_RANDOM_LENGTH, 0, CONTENT_SECRET_RANDOM_CHARS.length,
                false, false, CONTENT_SECRET_RANDOM_CHARS, SECURE_RANDOM);
    }

    private static String contentPart(String content, int maxLength) {
        return StringUtils.left(content, maxLength)
                .toLowerCase()
                .replaceAll("[\\r\\n]+", " ")
                .replaceAll("[^0-9a-z ]+", "")
                .replaceAll(" +", "-")
                .trim();
    }

    public static String randomId(int charCount) {
        StringBuilder idFullSize = new StringBuilder(randomId());
        while (charCount > idFullSize.length()) {
            idFullSize.append(randomId());
        }
        return idFullSize.substring(0, charCount);
    }

    public static UUID parseDashlessUuid(String uuidStr) {
        // From https://stackoverflow.com/questions/18986712/creating-a-uuid-from-a-string-with-no-dashes
        return UUID.fromString(uuidStr.replaceFirst("(\\p{XDigit}{8})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}{4})(\\p{XDigit}+)", "$1-$2-$3-$4-$5"));
    }
}
