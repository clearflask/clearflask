// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import org.junit.Test;

import javax.ws.rs.core.SecurityContext;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class SuperAdminCheckTest {

    @Test
    public void onlySuperAccountIsSuperAdmin() {
        assertEquals(false, isSuperAdmin(Optional.of("account"), Optional.empty()));
        assertEquals(true, isSuperAdmin(Optional.of("account"), Optional.of("super")));
        ProjectResource anonymous = new ProjectResource();
        anonymous.securityContext = mock(SecurityContext.class);
        assertEquals(false, anonymous.isSuperAdmin());
    }

    private boolean isSuperAdmin(Optional<String> accountIdOpt, Optional<String> superAccountIdOpt) {
        ProjectResource resource = new ProjectResource();
        resource.securityContext = mock(SecurityContext.class);
        when(resource.securityContext.getUserPrincipal()).thenReturn(ExtendedPrincipal.builder()
                .name("name")
                .remoteIp("127.0.0.1")
                .authenticatedAccountIdOpt(accountIdOpt)
                .authenticatedSuperAccountIdOpt(superAccountIdOpt)
                .authenticatedUserSessionOpt(Optional.empty())
                .accountSessionOpt(Optional.empty())
                .superAccountSessionOpt(Optional.empty())
                .build());
        return resource.isSuperAdmin();
    }
}
