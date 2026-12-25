// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.provider;

import com.google.gson.Gson;
import com.smotana.clearflask.api.model.UserUpdate;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.web.ApiException;
import org.junit.Test;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class BrowserPushServiceImplTest {

    @Test
    public void refusesInternalEndpointWithoutConnecting() throws Exception {
        String url = "https://169.254.169.254/latest/meta-data/";
        OutboundUrlGuard guard = mock(OutboundUrlGuard.class);
        when(guard.validate(eq(url), anyString())).thenThrow(new ApiException(Response.Status.BAD_REQUEST, "private"));
        UserStore userStore = mock(UserStore.class);
        BrowserPushServiceImpl.Config config = mock(BrowserPushServiceImpl.Config.class);
        when(config.enabled()).thenReturn(true);

        BrowserPushServiceImpl service = new BrowserPushServiceImpl();
        inject(service, "config", config);
        inject(service, "gson", new Gson());
        inject(service, "userStore", userStore);
        inject(service, "outboundUrlGuard", guard);

        BrowserPushService.BrowserPush push = mock(BrowserPushService.BrowserPush.class);
        when(push.getProjectId()).thenReturn("project");
        when(push.getUserId()).thenReturn("user");
        when(push.getSubscription()).thenReturn("{\"endpoint\":\"" + url + "\",\"keys\":{\"p256dh\":\"a\",\"auth\":\"b\"}}");
        service.send(push);

        verify(guard, never()).newClientBuilder();
        verify(userStore).updateUser(eq("project"), eq("user"), eq(UserUpdate.builder().browserPushToken("").build()));
        verifyNoMoreInteractions(userStore);
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
