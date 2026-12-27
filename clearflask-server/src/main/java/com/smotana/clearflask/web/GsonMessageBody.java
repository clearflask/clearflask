// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web;


import com.google.common.base.Charsets;
import com.google.common.collect.ImmutableSet;
import com.google.gson.Gson;
import com.google.gson.JsonIOException;
import com.google.gson.JsonParseException;
import com.google.inject.Inject;
import com.smotana.clearflask.api.model.AccountBindAdmin;
import com.smotana.clearflask.api.model.UserBind;
import com.smotana.clearflask.core.ServiceInjector;
import com.smotana.clearflask.util.GsonStrictEnumAdapterFactory;

import javax.ws.rs.Consumes;
import javax.ws.rs.Produces;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.MultivaluedMap;
import javax.ws.rs.core.Response;
import javax.ws.rs.ext.MessageBodyReader;
import javax.ws.rs.ext.MessageBodyWriter;
import javax.ws.rs.ext.Provider;
import javax.ws.rs.ext.ReaderInterceptor;
import javax.ws.rs.ext.ReaderInterceptorContext;
import java.io.*;
import java.lang.annotation.Annotation;
import java.lang.reflect.Type;
import java.time.DateTimeException;

@Provider
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
public class GsonMessageBody implements MessageBodyWriter<Object>, MessageBodyReader<Object>, ReaderInterceptor {

    /** Can also be called without a body */
    private static final ImmutableSet<Class<?>> BODY_OPTIONAL = ImmutableSet.of(UserBind.class, AccountBindAdmin.class);

    @Inject
    private Gson gson;
    /** Stored data may contain values that no longer exist, only new input is held to the known ones */
    private volatile Gson requestGson;

    public GsonMessageBody() {
        ServiceInjector.INSTANCE.get().injectMembers(this);
    }

    /** Not in {@link #readFrom}, which is skipped for a request without a content type */
    @Override
    public Object aroundReadFrom(ReaderInterceptorContext context) throws IOException {
        Object body = context.proceed();
        if (body == null && !BODY_OPTIONAL.contains(context.getType())) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Request body is required");
        }
        return body;
    }

    @Override
    public boolean isReadable(Class<?> type, Type genericType, Annotation[] annotations, MediaType mediaType) {
        return true;
    }

    @Override
    public Object readFrom(
            Class<Object> type,
            Type genericType,
            Annotation[] annotations,
            MediaType mediaType,
            MultivaluedMap<String, String> httpHeaders,
            InputStream entityStream) throws IOException {
        try (InputStreamReader streamReader = new InputStreamReader(entityStream, Charsets.UTF_8)) {
            return getRequestGson().fromJson(streamReader, genericType);
        } catch (JsonParseException | DateTimeException | UnsupportedOperationException | IllegalStateException ex) {
            // Without the cause, its message may repeat the whole body
            throw new ApiException(Response.Status.BAD_REQUEST, "Malformed JSON");
        } catch (IllegalArgumentException ex) {
            // Well-formed JSON that fails validation, e.g. a missing required field
            throw new ApiException(Response.Status.BAD_REQUEST, ex.getMessage(), ex);
        }
    }

    private Gson getRequestGson() {
        if (requestGson == null) {
            requestGson = gson.newBuilder()
                    .registerTypeAdapterFactory(new GsonStrictEnumAdapterFactory())
                    .create();
        }
        return requestGson;
    }

    @Override
    public boolean isWriteable(Class<?> type, Type genericType,
            Annotation[] annotations, MediaType mediaType) {
        return true;
    }

    @Override
    public void writeTo(
            Object object,
            Class<?> type,
            Type genericType,
            Annotation[] annotations,
            MediaType mediaType,
            MultivaluedMap<String, Object> httpHeaders,
            OutputStream entityStream) throws IOException {
        try (OutputStreamWriter writer = new OutputStreamWriter(entityStream, Charsets.UTF_8)) {
            gson.toJson(object, genericType, writer);
        } catch (JsonIOException ex) {
            throw new IOException("Failed to construct JSON", ex);
        }
    }
}
