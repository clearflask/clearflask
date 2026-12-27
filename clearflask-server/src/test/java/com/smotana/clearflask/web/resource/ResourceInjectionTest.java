// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.reflect.ClassPath;
import com.google.inject.Inject;
import org.junit.Test;

import javax.ws.rs.core.Context;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Unit tests set these fields by reflection, which does not tell if they are missing when created by Guice. */
public class ResourceInjectionTest {

    @Test
    public void dependenciesOfResourcesAreInjected() throws Exception {
        ImmutableList<Class<?>> resources = ClassPath.from(getClass().getClassLoader())
                .getTopLevelClasses(UserResource.class.getPackageName()).stream()
                .filter(info -> info.getSimpleName().endsWith("Resource"))
                .map(ClassPath.ClassInfo::load)
                .collect(ImmutableList.toImmutableList());
        assertTrue(resources.contains(UserResource.class));
        assertEquals(ImmutableList.of(), resources.stream()
                .flatMap(resource -> Arrays.stream(resource.getDeclaredFields()))
                .filter(field -> !Modifier.isStatic(field.getModifiers()) && !Modifier.isFinal(field.getModifiers()) && !field.isSynthetic())
                .filter(field -> !isInjected(field))
                .collect(ImmutableList.toImmutableList()));
    }

    private static boolean isInjected(Field field) {
        return field.isAnnotationPresent(Inject.class)
                || field.isAnnotationPresent(javax.inject.Inject.class)
                || field.isAnnotationPresent(Context.class);
    }
}
