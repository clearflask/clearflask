// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.ServiceManager;
import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ManagedServiceTest {

    @Singleton
    static class Events {
        final List<String> list = Collections.synchronizedList(new ArrayList<>());
    }

    static abstract class Recording extends ManagedService {
        @Inject
        Events events;

        @Override
        protected void serviceStart() throws Exception {
            Thread.sleep(20);
            events.list.add("start " + getClass().getSimpleName());
        }

        @Override
        protected void serviceStop() throws Exception {
            Thread.sleep(20);
            events.list.add("stop " + getClass().getSimpleName());
        }
    }

    @Singleton
    static class CoreA extends Recording {
        @Override
        protected boolean serviceStartFirstStopLast() {
            return true;
        }
    }

    @Singleton
    static class CoreB extends CoreA {
    }

    @Singleton
    static class Client extends Recording {
    }

    @Singleton
    static class User extends Recording {
        @Override
        protected ImmutableSet<Class> serviceDependencies() {
            return ImmutableSet.of(Client.class);
        }

        @Override
        protected void serviceStop() throws Exception {
            super.serviceStop();
            throw new IllegalStateException("Expected");
        }
    }

    @Test(timeout = 10_000L)
    public void stopsInReverseOrder() {
        var injector = Guice.createInjector(new AbstractModule() {
            @Override
            protected void configure() {
                install(ServiceManagerProvider.module());
                Multibinder<ManagedService> services = Multibinder.newSetBinder(binder(), ManagedService.class);
                for (Class<? extends ManagedService> service : ImmutableList.of(CoreA.class, CoreB.class, Client.class, User.class)) {
                    services.addBinding().to(service);
                }
            }
        });
        List<String> events = injector.getInstance(Events.class).list;
        ServiceManager manager = injector.getInstance(ServiceManager.class);

        manager.startAsync().awaitHealthy();
        assertEquals(Set.of("start CoreA", "start CoreB"), Set.copyOf(events.subList(0, 2)));
        assertEquals(List.of("start Client", "start User"), events.subList(2, 4));
        events.clear();

        // One failing does not keep the others from stopping
        manager.stopAsync().awaitStopped();
        assertEquals(List.of("stop User", "stop Client"), events.subList(0, 2));
        assertEquals(Set.of("stop CoreA", "stop CoreB"), Set.copyOf(events.subList(2, 4)));
        assertTrue(events.size() == 4);
    }
}
