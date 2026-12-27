// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class SanitizerHostnameTest {

    @Test
    public void subdomainFormatAppliesToEveryone() throws Exception {
        for (Environment env : new Environment[]{Environment.PRODUCTION_AWS, Environment.PRODUCTION_SELF_HOST}) {
            for (boolean isSuperAdmin : new boolean[]{false, true}) {
                Sanitizer sanitizer = create(env);
                sanitizer.subdomain("my-company", isSuperAdmin);
                for (String subdomain : new String[]{"", "victim.clearflask.com", "a.b", "Upper", "-a", "a ", "a".repeat(31)}) {
                    assertThrows(subdomain, ApiException.class, () -> sanitizer.subdomain(subdomain, isSuperAdmin));
                }
            }
        }
    }

    @Test
    public void reservedSubdomainNeedsSuperAdminOnlyInCloud() throws Exception {
        assertThrows(ApiException.class, () -> create(Environment.PRODUCTION_AWS).subdomain("admin", false));
        create(Environment.PRODUCTION_AWS).subdomain("admin", true);
        create(Environment.PRODUCTION_SELF_HOST).subdomain("admin", false);
    }

    @Test
    public void customDomainCannotBeUnderOwnDomain() throws Exception {
        Sanitizer sanitizer = create(Environment.PRODUCTION_AWS);
        for (String domain : new String[]{"clearflask.com", "victim.clearflask.com", "Victim.example.com", "victim.example.com.", " victim.example.com", "not a domain", "com"}) {
            assertThrows(domain, ApiException.class, () -> sanitizer.domain(domain, false));
        }
    }

    @Test
    public void customDomainIsNotCheckedForSuperAdminOrSelfHost() throws Exception {
        create(Environment.PRODUCTION_AWS).domain("product.clearflask.com", true);
        create(Environment.PRODUCTION_SELF_HOST).domain("feedback.example.com", false);
        create(Environment.PRODUCTION_PLATFORM).domain("feedback.internal", false);
        for (String domain : new String[]{"Product.clearflask.com", "product.clearflask.com.", "b\u00fccher.example.com", "victim\u3002clearflask.com"}) {
            assertThrows(domain, ApiException.class, () -> create(Environment.PRODUCTION_AWS).domain(domain, true));
        }
    }

    private Sanitizer create(Environment env) throws Exception {
        Sanitizer.Config config = mock(Sanitizer.Config.class);
        when(config.reservedSubdomains()).thenReturn(ImmutableSet.of("admin"));
        when(config.reservedDomains()).thenReturn(ImmutableSet.of("clearflask.com"));
        Application.Config configApp = mock(Application.Config.class);
        when(configApp.domain()).thenReturn("clearflask.com");
        Sanitizer sanitizer = new Sanitizer();
        inject(sanitizer, "config", config);
        inject(sanitizer, "configApp", configApp);
        inject(sanitizer, "env", env);
        Method setup = Sanitizer.class.getDeclaredMethod("setup");
        setup.setAccessible(true);
        setup.invoke(sanitizer);
        return sanitizer;
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
