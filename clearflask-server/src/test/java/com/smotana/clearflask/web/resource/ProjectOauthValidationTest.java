// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.NotificationMethodsOauth;
import com.smotana.clearflask.web.ApiException;
import org.junit.Test;

import java.util.Optional;

import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.*;

public class ProjectOauthValidationTest {

    private static final String REGEX_PATH = "$.a[?(@.v =~ /.*.*x/)]";

    private final ProjectResource resource = new ProjectResource();

    @Test
    public void rejectsUnsupportedPathsUnlessAlreadySaved() {
        assertThrows(ApiException.class, () -> resource.validateOutboundUrls(Optional.empty(), config(REGEX_PATH)));
        assertThrows(ApiException.class, () -> resource.validateOutboundUrls(Optional.of(config("id")), config(REGEX_PATH)));
        resource.validateOutboundUrls(Optional.of(config(REGEX_PATH)), config(REGEX_PATH));
    }

    @Test
    public void allowsProviderTemplatesAndEmptyPaths() {
        resource.validateOutboundUrls(Optional.empty(), config("id"));
        resource.validateOutboundUrls(Optional.empty(), config("data[0].id"));
        resource.validateOutboundUrls(Optional.empty(), config("[?(@.verified == true)][?(@.primary == true)].email"));
        resource.validateOutboundUrls(Optional.empty(), config("$.['handle~'].emailAddress"));
        resource.validateOutboundUrls(Optional.empty(), config(""));
    }

    private ConfigAdmin config(String guidJsonPath) {
        NotificationMethodsOauth oauth = mock(NotificationMethodsOauth.class);
        when(oauth.getGuidJsonPath()).thenReturn(guidJsonPath);
        when(oauth.getNameJsonPath()).thenReturn("['name','login']");
        ConfigAdmin config = mock(ConfigAdmin.class, RETURNS_DEEP_STUBS);
        when(config.getUsers().getOnboarding().getNotificationMethods().getOauth()).thenReturn(ImmutableList.of(oauth));
        return config;
    }
}
