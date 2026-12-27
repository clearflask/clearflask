// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web;

import com.google.gson.Gson;
import com.google.inject.Inject;
import com.smotana.clearflask.api.model.IdeaSearchAdmin;
import com.smotana.clearflask.api.model.UserBind;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.GsonProvider;
import org.junit.Before;
import org.junit.Test;

import javax.ws.rs.ext.ReaderInterceptorContext;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class GsonMessageBodyTest extends AbstractTest {

    @Inject
    private Gson gson;

    private GsonMessageBody messageBody;

    @Override
    protected void configure() {
        super.configure();
        install(GsonProvider.module());
    }

    @Before
    public void setupMessageBody() throws Exception {
        // The constructor needs the application's injector
        messageBody = mock(GsonMessageBody.class, CALLS_REAL_METHODS);
        inject(messageBody, "gson", gson);
    }

    @Test(timeout = 10_000L)
    public void unknownEnumValueIsRefused() throws Exception {
        IdeaSearchAdmin search = (IdeaSearchAdmin) read(IdeaSearchAdmin.class, "{\"sortBy\":\"New\"}");
        assertEquals(IdeaSearchAdmin.SortByEnum.NEW, search.getSortBy());
        assertNull(((IdeaSearchAdmin) read(IdeaSearchAdmin.class, "{\"sortBy\":null}")).getSortBy());
        assertRefused(IdeaSearchAdmin.class, "{\"sortBy\":\"bogus\"}", "Unknown value 'bogus' at $.sortBy, expected one of: ");

        // Stored data may contain values that were removed since
        assertNull(gson.fromJson("{\"sortBy\":\"bogus\"}", IdeaSearchAdmin.class).getSortBy());
    }

    @Test(timeout = 10_000L)
    public void malformedValuesAreRefused() {
        assertRefused(IdeaSearchAdmin.class, "{\"filterCreatedStart\":\"yesterday\"}", "Malformed JSON");
        assertRefused(IdeaSearchAdmin.class, "{\"filterCreatedStart\":{}}", "Malformed JSON");
        assertRefused(IdeaSearchAdmin.class, "{\"filterCreatedStart\":[]}", "Malformed JSON");
    }

    @Test(timeout = 10_000L)
    public void bodyIsOptionalForBind() throws Exception {
        ReaderInterceptorContext context = mock(ReaderInterceptorContext.class);
        doReturn(UserBind.class).when(context).getType();
        assertNull(messageBody.aroundReadFrom(context));
        doReturn(IdeaSearchAdmin.class).when(context).getType();
        assertEquals(400, assertThrows(ApiException.class, () -> messageBody.aroundReadFrom(context)).getStatus().getStatusCode());
    }

    private void assertRefused(Class<?> clazz, String json, String message) {
        ApiException ex = assertThrows(ApiException.class, () -> read(clazz, json));
        assertEquals(400, ex.getStatus().getStatusCode());
        assertTrue(ex.getUserFacingMessageOpt().get(), ex.getUserFacingMessageOpt().get().startsWith(message));
    }

    @SuppressWarnings("unchecked")
    private Object read(Class<?> clazz, String json) throws Exception {
        return messageBody.readFrom((Class<Object>) clazz, clazz, null, null, null,
                new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }
}
