// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.security;

import com.smotana.clearflask.web.ApiException;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class EmailValidatorTest {

    @Test
    public void rejectsWhitespaceAndControlCharacters() {
        EmailValidator simple = new SimpleEmailValidator();
        // Must refuse before looking at config, the check applies even when the external service is disabled
        EmailValidator checkMail = new CheckMailOrgEmailValidator();
        for (EmailValidator validator : new EmailValidator[]{simple, checkMail}) {
            for (String email : new String[]{"admin@example.com\n", "admin@example.com\r\n", " admin@example.com",
                    "admin@example.com ", "admin@example.com\u2028", "ad\nmin@example.com", null}) {
                assertThrows(ApiException.class, () -> validator.assertValid(email));
                assertEquals(EmailValidator.EmailValidResult.INVALID, validator.checkValid(email));
            }
        }
        simple.assertValid("admin+tag@example.com");
    }
}
