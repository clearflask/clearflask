// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.LocalLicenseStore;
import com.smotana.clearflask.web.ApiException;
import org.junit.Before;
import org.junit.Test;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.core.Response;
import java.lang.reflect.Field;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.*;

public class AccountLicenseCheckTest {

    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final LocalLicenseStore licenses = mock(LocalLicenseStore.class);
    private final AccountResource resource = new AccountResource();

    @Before
    public void setup() throws Exception {
        resource.request = request;
        inject("env", Environment.TEST);
        inject("localLicenseStore", licenses);
        when(licenses.validateLicenseLocally(eq("valid"), any(), any())).thenReturn(true);
    }

    @Test
    public void repeatedFailuresAreLimitedPerAddress() {
        when(request.getRemoteAddr()).thenReturn("198.51.100.1");
        exhaust();
        assertStatus(Response.Status.TOO_MANY_REQUESTS, "guess");
        // Otherwise a limited source could still tell a valid key apart
        assertStatus(Response.Status.TOO_MANY_REQUESTS, "valid");

        when(request.getRemoteAddr()).thenReturn("198.51.100.2");
        resource.licenseCheck("valid");
    }

    @Test
    public void addressesInSameIpv6NetworkShareLimit() {
        when(request.getRemoteAddr()).thenReturn("2001:db8:1:1::1");
        exhaust();
        when(request.getRemoteAddr()).thenReturn("2001:db8:1:1:ffff::2");
        assertStatus(Response.Status.TOO_MANY_REQUESTS, "guess");
        when(request.getRemoteAddr()).thenReturn("2001:db8:1:2::1");
        assertStatus(Response.Status.UNAUTHORIZED, "guess");
    }

    @Test
    public void validChecksAreNotLimited() {
        when(request.getRemoteAddr()).thenReturn("198.51.100.1");
        for (int i = 0; i < AccountResource.LICENSE_CHECK_MAX_FAILURES_PER_HOUR * 2; i++) {
            resource.licenseCheck("valid");
        }
    }

    private void exhaust() {
        for (int i = 0; i < AccountResource.LICENSE_CHECK_MAX_FAILURES_PER_HOUR; i++) {
            assertStatus(Response.Status.UNAUTHORIZED, "guess");
        }
    }

    private void assertStatus(Response.Status status, String license) {
        assertEquals(status, assertThrows(ApiException.class, () -> resource.licenseCheck(license)).getStatus());
    }

    private void inject(String name, Object value) throws Exception {
        Field field = AccountResource.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
