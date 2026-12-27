// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.jira;

import com.google.gson.Gson;
import com.smotana.clearflask.store.jira.JiraClientProvider.JiraApiClient;
import org.apache.http.HttpEntityEnclosingRequest;
import org.apache.http.HttpVersion;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.message.BasicStatusLine;
import org.apache.http.util.EntityUtils;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.*;

public class JiraClientProviderTest {

    @Test
    public void deletesWebhookByIdInBody() throws Exception {
        CloseableHttpResponse response = mock(CloseableHttpResponse.class);
        when(response.getStatusLine()).thenReturn(new BasicStatusLine(HttpVersion.HTTP_1_1, 202, "Accepted"));
        CloseableHttpClient httpClient = mock(CloseableHttpClient.class);
        ArgumentCaptor<HttpUriRequest> request = ArgumentCaptor.forClass(HttpUriRequest.class);
        when(httpClient.execute(request.capture())).thenReturn(response);
        JiraClientProviderImpl provider = new JiraClientProviderImpl();
        inject(provider, "sharedHttpClient", httpClient);
        inject(provider, "gson", new Gson());
        Constructor<?> constructor = Class.forName(JiraClientProviderImpl.class.getName() + "$JiraApiClientImpl")
                .getDeclaredConstructor(JiraClientProviderImpl.class, String.class, String.class);
        constructor.setAccessible(true);
        JiraApiClient client = (JiraApiClient) constructor.newInstance(provider, "cloud", "token");

        client.deleteWebhook("123");

        assertEquals("DELETE", request.getValue().getMethod());
        assertTrue(request.getValue().getURI().getPath().endsWith("/cloud/rest/api/3/webhook"));
        assertEquals("{\"webhookIds\":[123]}", EntityUtils.toString(((HttpEntityEnclosingRequest) request.getValue()).getEntity()));
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
