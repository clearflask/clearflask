// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.gson.Gson;
import com.google.gson.JsonPrimitive;
import com.google.gson.TypeAdapter;
import com.google.gson.TypeAdapterFactory;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.util.Arrays;
import java.util.stream.Collectors;

/**
 * By default, Gson reads an unknown enum value as null, which is the same as leaving it out. For a search filter that
 * means matching everything.
 */
public class GsonStrictEnumAdapterFactory implements TypeAdapterFactory {

    @Override
    public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
        if (!type.getRawType().isEnum()) {
            return null;
        }
        TypeAdapter<T> delegate = gson.getDelegateAdapter(this, type);
        return new TypeAdapter<>() {
            @Override
            public void write(JsonWriter out, T value) throws IOException {
                delegate.write(out, value);
            }

            @Override
            @SuppressWarnings("unchecked")
            public T read(JsonReader in) throws IOException {
                if (in.peek() == JsonToken.NULL) {
                    in.nextNull();
                    return null;
                }
                String path = in.getPath();
                String name = in.nextString();
                T value = delegate.fromJsonTree(new JsonPrimitive(name));
                if (value == null) {
                    throw new IllegalArgumentException("Unknown value '" + StringUtils.abbreviate(name, 100) + "' at " + StringUtils.abbreviate(path, 200)
                            + ", expected one of: " + Arrays.stream((T[]) type.getRawType().getEnumConstants())
                            .map(constant -> delegate.toJsonTree(constant).getAsString())
                            .collect(Collectors.joining(", ")));
                }
                return value;
            }
        };
    }
}
