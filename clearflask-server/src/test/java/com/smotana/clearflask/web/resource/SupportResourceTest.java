// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.amazonaws.services.simpleemailv2.AmazonSimpleEmailServiceV2;
import com.amazonaws.services.simpleemailv2.model.SendEmailRequest;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.smotana.clearflask.api.model.SupportMessage;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Sanitizer;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.util.Map;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class SupportResourceTest {

    private final SupportResource resource = new SupportResource();
    private final AmazonSimpleEmailServiceV2 ses = mock(AmazonSimpleEmailServiceV2.class);

    @Before
    public void setup() throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");
        resource.securityContext = mock(ExtendedSecurityContext.class);
        resource.sanitizer = mock(Sanitizer.class);
        inject("config", mock(SupportResource.Config.class));
        inject("configApp", mock(Application.Config.class));
        inject("ses", ses);
        inject("env", Environment.TEST);
        inject("request", request);
    }

    @Test
    public void onlyCheckedBoxIsImportant() {
        assertTrue(getSubject(send(ImmutableMap.of("important", "true"))).startsWith("[IMPORTANT]"));
        assertFalse(getSubject(send(ImmutableMap.of("important", "false"))).contains("IMPORTANT"));
        assertFalse(getSubject(send(ImmutableMap.of())).contains("IMPORTANT"));
    }

    @Test
    public void unknownTypeIsNotUsedAsTag() {
        assertEquals("sales", getTag(send(ImmutableMap.of("type", "sales"))));
        assertEquals("unknown", getTag(send(ImmutableMap.of("type", "a b"))));
        assertEquals("unknown", getTag(send(ImmutableMap.of())));
    }

    @Test
    public void oversizedMessageIsRefused() {
        ApiException ex = assertThrows(ApiException.class, () -> resource.supportMessage(
                SupportMessage.builder().content(ImmutableMap.of("details", Strings.repeat("&", 100_001))).build()));
        assertEquals(Response.Status.BAD_REQUEST, ex.getStatus());
        verifyNoInteractions(ses);
    }

    private SendEmailRequest send(Map<String, String> content) {
        clearInvocations(ses);
        resource.supportMessage(SupportMessage.builder().content(ImmutableMap.copyOf(content)).build());
        ArgumentCaptor<SendEmailRequest> captor = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(ses).sendEmail(captor.capture());
        return captor.getValue();
    }

    private static String getSubject(SendEmailRequest email) {
        return email.getContent().getSimple().getSubject().getData();
    }

    private static String getTag(SendEmailRequest email) {
        return email.getEmailTags().get(0).getValue();
    }

    private void inject(String name, Object value) throws Exception {
        Field field = SupportResource.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
