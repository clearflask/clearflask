// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core;

import com.google.common.base.Predicates;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.ServiceManager;
import com.google.gson.Gson;
import com.google.inject.Injector;
import com.google.inject.Key;
import com.google.inject.Stage;
import com.google.inject.TypeLiteral;
import com.google.inject.internal.Annotations;
import com.google.inject.spi.LinkedKeyBinding;
import com.smotana.clearflask.billing.SelfHostBilling;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.security.limiter.LimiterDynamicFeature;
import com.smotana.clearflask.web.ApiExceptionMapper;
import com.smotana.clearflask.web.GsonMessageBody;
import com.smotana.clearflask.web.resource.*;
import com.smotana.clearflask.web.security.AuthenticationFilter;
import lombok.extern.slf4j.Slf4j;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameters;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.stream.Stream;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@Slf4j
@RunWith(Parameterized.class)
public class ServiceInjectorTest {

    private final Environment env;

    public ServiceInjectorTest(Environment env) {
        this.env = env;
    }

    @Parameters(name = "{0}")
    public static Iterable<Object> data() {
        return Arrays.stream(Environment.values())
                .filter(Predicates.not(Environment.TEST::equals))
                .collect(ImmutableSet.toImmutableSet());
    }

    @Test(timeout = 10_000L)
    public void testBindings() throws Exception {
        Injector injector = ServiceInjector.INSTANCE.create(env, Stage.TOOL);

        ImmutableSet.of(
                Gson.class,
                AccountResource.class,
                CommentResource.class,
                LlmResource.class,
                IdeaResource.class,
                SupportResource.class,
                NotificationResource.class,
                UserResource.class,
                VoteResource.class,
                ConnectResource.class,
                HealthResource.class,
                !env.isSelfHostLike() ? StripeWebhookResource.class : SelfHostBilling.class,
                ProjectResource.class,
                CreditResource.class,
                ContentResource.class,
                HealthResource.class,
                ServiceManager.class,
                GitHubResource.class
        ).forEach(injector::getBinding);
    }

    /**
     * The web framework injects these classes itself and finds bindings of Guice only by their type. A field with a
     * binding annotation, or without a binding, keeps the whole API from starting.
     */
    @Test(timeout = 10_000L)
    public void testWebClassesAreInjectable() {
        Injector injector = ServiceInjector.INSTANCE.create(env, Stage.TOOL);

        Stream<Class<?>> resources = injector.findBindingsByType(TypeLiteral.get(Object.class)).stream()
                .filter(LinkedKeyBinding.class::isInstance)
                .map(binding -> ((LinkedKeyBinding<?>) binding).getLinkedKey().getTypeLiteral().getRawType());
        ImmutableSet<Class<?>> webClasses = Stream.concat(resources, Stream.of(
                GsonMessageBody.class,
                ApiExceptionMapper.class,
                AuthenticationFilter.class,
                LimiterDynamicFeature.class)).collect(ImmutableSet.toImmutableSet());
        assertTrue("Found " + webClasses, webClasses.contains(ProjectResource.class) && webClasses.contains(UserResource.class));

        for (Class<?> webClass : webClasses) {
            for (Class<?> clazz = webClass; clazz != Object.class; clazz = clazz.getSuperclass()) {
                for (Field field : clazz.getDeclaredFields()) {
                    if (!field.isAnnotationPresent(javax.inject.Inject.class)
                            && !field.isAnnotationPresent(com.google.inject.Inject.class)) {
                        continue;
                    }
                    for (Annotation annotation : field.getAnnotations()) {
                        assertFalse("Not injectable: " + field, Annotations.isBindingAnnotation(annotation.annotationType()));
                    }
                    if (!field.getType().getName().startsWith("javax.")) {
                        injector.getBinding(Key.get(field.getGenericType()));
                    }
                }
            }
        }
    }
}
