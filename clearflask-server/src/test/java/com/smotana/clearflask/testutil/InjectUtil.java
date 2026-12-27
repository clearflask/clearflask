// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.testutil;

import java.lang.reflect.Field;

public class InjectUtil {

    /**
     * Sets a private field of a class instantiated without Guice
     */
    public static void inject(Object target, String name, Object value) throws Exception {
        for (Class<?> clazz = target.getClass(); clazz != null; clazz = clazz.getSuperclass()) {
            try {
                Field field = clazz.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException ex) {
                // Continue with parent
            }
        }
        throw new NoSuchFieldException(name);
    }
}
