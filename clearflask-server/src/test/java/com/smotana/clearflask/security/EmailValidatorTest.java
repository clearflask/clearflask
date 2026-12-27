// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.security;

import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ProjectAccess;
import com.smotana.clearflask.web.security.Sanitizer;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
        for (EmailValidator validator : new EmailValidator[]{simple, checkMail}) {
            String email = "a".repeat(310) + "@example.com";
            assertThrows(ApiException.class, () -> validator.assertValid(email));
            assertEquals(EmailValidator.EmailValidResult.INVALID, validator.checkValid(email));
        }
    }

    @Test
    public void rejectsAddressesThatMailSoftwareReadsDifferently() {
        Sanitizer sanitizer = new Sanitizer();
        SimpleEmailValidator simple = new SimpleEmailValidator();
        CheckMailOrgEmailValidator checkMail = new CheckMailOrgEmailValidator();
        EmailSignup companyOnly = mock(EmailSignup.class);
        when(companyOnly.getAllowedDomains()).thenReturn(ImmutableList.of("company.com"));
        for (String email : new String[]{
                "<attacker@evil.com>@company.com", "X<attacker@evil.com>@company.com", "<attacker@evil.com>ceo@company.com",
                "attacker@evil.com,ceo@company.com", "attacker@evil.com@company.com", "attacker@evil.com(@company.com",
                "\"attacker@evil.com\"@company.com", "group:attacker@evil.com;@company.com", "<@company.com:attacker@evil.com>",
                "ceo", "@company.com", "ceo@"}) {
            assertThrows(email, ApiException.class, () -> sanitizer.email(email));
            assertThrows(email, ApiException.class, () -> simple.assertValid(email));
            assertThrows(email, ApiException.class, () -> checkMail.assertValid(email));
            assertFalse(email, ProjectAccess.isDomainAllowed(companyOnly, email));
        }
        for (String email : new String[]{"ceo@company.com", "First.O'Last+tag@Company.com"}) {
            sanitizer.email(email);
            simple.assertValid(email);
            assertTrue(email, ProjectAccess.isDomainAllowed(companyOnly, email));
        }
        when(companyOnly.getAllowedDomains()).thenReturn(ImmutableList.of("Microsoft.com", "m\u00fcnchen.de"));
        assertFalse(ProjectAccess.isDomainAllowed(companyOnly, "ceo@m\u0131crosoft.com"));
        assertTrue(ProjectAccess.isDomainAllowed(companyOnly, "ceo@MICROSOFT.com"));
        assertTrue(ProjectAccess.isDomainAllowed(companyOnly, "ceo@M\u00dcNCHEN.de"));
        sanitizer.email("admin@localhost");
        simple.assertValid("admin@localhost");
    }
}
