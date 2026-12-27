// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core;

import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.AbstractIdleService;
import com.google.common.util.concurrent.Service;
import com.google.inject.Inject;
import com.google.inject.Provider;
import lombok.extern.slf4j.Slf4j;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkState;
import static java.util.function.Predicate.not;

@Slf4j
public abstract class ManagedService extends AbstractIdleService {

    @Inject
    private Provider<Set<ManagedService>> managedServicesProvider;
    @Inject
    private Provider<Set<Service>> servicesProvider;

    /**
     * Override to supply set of dependencies.
     * This service starts after them and stops before them.
     */
    protected ImmutableSet<Class> serviceDependencies() {
        // Default no dependencies
        return ImmutableSet.of();
    }

    /**
     * Start this service first blocking all other services
     * and don't stop this service until all other services stopped.
     */
    protected boolean serviceStartFirstStopLast() {
        return false;
    }

    /**
     * Override to start service
     */
    protected void serviceStart() throws Exception {
        // Default noop
    }

    /**
     * Override to stop service
     */
    protected void serviceStop() throws Exception {
        // Default noop
    }

    @Override
    protected final void startUp() throws Exception {
        log.debug("Starting up {}", getClass().getSimpleName());
        awaitDependencies(true);
        serviceStart();
    }

    @Override
    protected final void shutDown() throws Exception {
        log.debug("Shutting down {}", getClass().getSimpleName());
        awaitDependencies(false);
        serviceStop();
    }

    private void awaitDependencies(boolean isStarting) {
        // Wait for core services to start this non-core service
        if (isStarting && !serviceStartFirstStopLast()) {
            managedServicesProvider.get().stream()
                    .filter(not(this::equals))
                    .filter(ManagedService::serviceStartFirstStopLast)
                    .forEach(managedService -> {
                        log.debug("Service {} awaiting core service {} before starting up",
                                getClass().getSimpleName(), managedService.getClass().getSimpleName());
                        managedService.awaitRunning();
                    });
        }

        // Wait for non-core services to stop before this core service
        if (!isStarting && serviceStartFirstStopLast()) {
            Stream.concat(servicesProvider.get().stream(), managedServicesProvider.get().stream())
                    .filter(not(this::equals))
                    .filter(service -> !(service instanceof ManagedService)
                            || !((ManagedService) service).serviceStartFirstStopLast())
                    .forEach(managedService -> {
                        log.debug("Core service {} awaiting {} before shutting down",
                                getClass().getSimpleName(), managedService.getClass().getSimpleName());
                        awaitService(managedService, isStarting);
                    });
        }

        // Wait for services depending on this one
        if (!isStarting) {
            managedServicesProvider.get().stream()
                    .filter(not(this::equals))
                    .filter(managedService -> managedService.serviceDependencies().stream().anyMatch(dClazz -> dClazz.isInstance(this)))
                    .forEach(managedService -> {
                        log.debug("Service {} awaiting dependent {} before shutting down",
                                getClass().getSimpleName(), managedService.getClass().getSimpleName());
                        awaitService(managedService, isStarting);
                    });
        }

        // Wait for dependencies
        ImmutableSet<Class> dependencies = serviceDependencies();
        if (isStarting && !dependencies.isEmpty()) {
            Stream.concat(servicesProvider.get().stream(), managedServicesProvider.get().stream())
                    .filter(not(this::equals))
                    .filter(s -> {
                        Class<? extends Service> sClazz = s.getClass();
                        return dependencies.stream().anyMatch(dClazz -> dClazz.isAssignableFrom(sClazz));
                    })
                    .forEach(managedService -> {
                        log.debug("Service {} awaiting dependency {} before starting up",
                                getClass().getSimpleName(), managedService.getClass().getSimpleName());
                        awaitService(managedService, isStarting);
                    });
        }
    }

    private void awaitService(Service service, boolean isStarting) {
        if (!isStarting) {
            checkState(!State.NEW.equals(service.state()), "During shutdown, found service %s in NEW state, this can happen if service is not a Singleton and we are attempting to wait for a service to shutdown that is never going to stop", service.getClass().getSimpleName());
        }
        if (isStarting) {
            service.awaitRunning();
        } else {
            try {
                service.awaitTerminated();
            } catch (IllegalStateException ex) {
                log.warn("Service {} failed, no longer waiting for it before shutting down {}",
                        service.getClass().getSimpleName(), getClass().getSimpleName(), ex);
            }
        }
    }

    @Override
    public String toString() {
        return super.toString() + " [" + serviceDependencies().stream().map(Class::getSimpleName).
                collect(Collectors.joining(", ")) + "]";
    }
}
