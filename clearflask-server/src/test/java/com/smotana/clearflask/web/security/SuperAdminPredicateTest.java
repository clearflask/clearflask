// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import org.junit.Test;
import rx.Observable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class SuperAdminPredicateTest {

    private static final String ANCHORED = "^(admin@example\\.com|\\Qowner@example.com\\E)$";

    @Test
    public void matchesConfiguredEmails() throws Exception {
        SuperAdminPredicate predicate = create(ANCHORED);
        assertTrue(predicate.isEmailSuperAdmin("admin@example.com"));
        assertTrue(predicate.isEmailSuperAdmin("owner@example.com"));
        assertFalse(predicate.isEmailSuperAdmin("xadmin@example.com"));
        assertFalse(predicate.isEmailSuperAdmin("admin@example.com.evil.com"));
        assertFalse(predicate.isEmailSuperAdmin(null));
    }

    @Test
    public void rejectsLineBreaksAndWhitespace() throws Exception {
        for (String regex : new String[]{ANCHORED, "@example\\.com"}) {
            SuperAdminPredicate predicate = create(regex);
            for (String extra : new String[]{"\n", "\r", "\r\n", "\u0085", "\u2028", "\u2029", " ", "\t", "\u0000", "\u00a0"}) {
                assertFalse(predicate.isEmailSuperAdmin("admin@example.com" + extra));
                assertFalse(predicate.isEmailSuperAdmin(extra + "admin@example.com"));
            }
        }
    }

    @Test
    public void keepsSupportingUnanchoredRegex() throws Exception {
        assertTrue(create("@example\\.com").isEmailSuperAdmin("anyone@example.com"));
        assertFalse(create(".^").isEmailSuperAdmin("anyone@example.com"));
    }

    private static SuperAdminPredicate create(String regex) throws Exception {
        SuperAdminPredicate.Config config = mock(SuperAdminPredicate.Config.class);
        when(config.superAdminEmailRegex()).thenReturn(regex);
        when(config.superAdminEmailRegexObservable()).thenReturn(Observable.never());
        SuperAdminPredicate predicate = new SuperAdminPredicate();
        Field field = SuperAdminPredicate.class.getDeclaredField("config");
        field.setAccessible(true);
        field.set(predicate, config);
        Method setup = SuperAdminPredicate.class.getDeclaredMethod("setup");
        setup.setAccessible(true);
        setup.invoke(predicate);
        return predicate;
    }
}
