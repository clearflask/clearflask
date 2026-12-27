// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.security.limiter;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableSet;
import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.ErrorResponse;
import com.smotana.clearflask.security.limiter.challenge.ChallengeLimiter;
import com.smotana.clearflask.security.limiter.rate.RateLimiter;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Role;
import lombok.extern.slf4j.Slf4j;
import rx.Observable;

import javax.annotation.security.RolesAllowed;
import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.WebApplicationException;
import javax.ws.rs.container.ContainerRequestContext;
import javax.ws.rs.container.ResourceInfo;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.time.Duration;
import java.util.Comparator;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

@Slf4j
@Singleton
public class TieredWebLimiter implements Limiter {

    public interface Config {
        @DefaultValue("true")
        boolean enabled();

        @DefaultValue(value = "PT1M,PT1H,P1D", innerType = Duration.class)
        Set<Duration> tiers();

        Observable<Set<Duration>> tiersObservable();

        @DefaultValue("PT10M")
        Duration prechargedPeriod();

        Observable<Duration> prechargedPeriodObservable();

        @DefaultValue("10")
        double qpsBase();

        Observable<Double> qpsBaseObservable();

        @DefaultValue("10")
        double qpsStepUpMultiplier();

        Observable<Double> qpsStepUpMultiplierObservable();

        @DefaultValue("We have detected excessive usage, please try again later...")
        String rateLimitedUserFacingMessage();

        @DefaultValue("Solve the challenge to continue")
        String challengedUserFacingMessage();
    }

    @VisibleForTesting
    static final String CHALLENGE_HEADER = "x-cf-challenge";
    @VisibleForTesting
    static final String SOLUTION_HEADER = "x-cf-solution";
    /**
     * Set on a request once its solution was accepted. The provider accepts a solution only once, while a request may be
     * subject to several limits. Request properties and servlet request attributes are the same thing.
     */
    @VisibleForTesting
    static final String SOLVED_PROPERTY = TieredWebLimiter.class.getName() + ".solved";

    private static final Set<String> ACCOUNT_ROLES = ImmutableSet.of(
            Role.ADMINISTRATOR, Role.ADMINISTRATOR_ACTIVE,
            Role.PROJECT_ADMIN, Role.PROJECT_ADMIN_ACTIVE,
            Role.PROJECT_OWNER, Role.PROJECT_OWNER_ACTIVE);

    @Inject
    private Config config;
    @Inject
    private RateLimiter rateLimiter;
    @Inject
    private ChallengeLimiter challengeLimiter;

    private double[] altPermitsCapacityCache;
    private double prechargedPeriodInSecondsCache;

    @Inject
    private void setup() {
        Runnable computeAltPermitsCapacityCallable = () -> computeAltPermitsCapacity(
                config.tiers(),
                config.qpsBase(),
                config.qpsStepUpMultiplier(),
                config.prechargedPeriod());
        Stream.of(
                        config.tiersObservable(),
                        config.qpsBaseObservable(),
                        config.qpsStepUpMultiplierObservable(),
                        config.prechargedPeriodObservable())
                .forEach(o -> o.subscribe(v -> computeAltPermitsCapacityCallable.run()));
        computeAltPermitsCapacityCallable.run();
    }

    private void computeAltPermitsCapacity(
            Set<Duration> tiers,
            double qpsBase,
            double qpsStepUpMultiplier,
            Duration prechargedPeriod) {
        Duration[] tiersReverseSorted = tiers.stream()
                .sorted(Comparator.reverseOrder())
                .toArray(Duration[]::new);
        if (prechargedPeriod.isNegative()) {
            log.error("Misconfiguration of prechargedPeriod {}", prechargedPeriod);
            return;
        }
        if (qpsStepUpMultiplier < 1) {
            log.error("Misconfiguration of qpsStepUpMultiplier {}", qpsStepUpMultiplier);
            return;
        }
        if (qpsBase <= 0) {
            log.error("Misconfiguration of qpsBase {}", qpsBase);
            return;
        }

        double[] altPermitsCapacity = new double[tiers.size() * 2];
        double qps = qpsBase;
        for (int i = 0; i < tiersReverseSorted.length; i++) {
            Duration tierDuration = tiersReverseSorted[i];
            if (tierDuration.getSeconds() < 0) {
                log.error("Misconfiguration of config tiers, duration cannot be less than one second: {}", tierDuration);
                return;
            }
            // permitsPerSecond
            altPermitsCapacity[i * 2] = qps;
            // capacityInSeconds
            altPermitsCapacity[i * 2 + 1] = (double) tierDuration.getSeconds();

            qps *= qpsStepUpMultiplier;
        }

        this.altPermitsCapacityCache = altPermitsCapacity;
        this.prechargedPeriodInSecondsCache = prechargedPeriod.getSeconds();
        rateLimiter.clearAll();
        log.info("Config changed, altPermitsCapacity {} prechargedPeriodInSeconds {}",
                altPermitsCapacityCache, prechargedPeriodInSecondsCache);
    }


    @Override
    public void rateLimit(ContainerRequestContext requestContext, Limit limit, String remoteIp, String target) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }

        // Rate limiter
        if (limit.requiredPermits() > 0) {
            if (!rateLimiter.tryAcquire(
                    target,
                    limit.requiredPermits(),
                    prechargedPeriodInSecondsCache,
                    altPermitsCapacityCache)) {
                throw new ApiException(
                        Response.Status.TOO_MANY_REQUESTS,
                        config.rateLimitedUserFacingMessage());
            }
        }

    }

    @Override
    public void challenge(ContainerRequestContext requestContext, ResourceInfo resourceInfo, Limit limit, String remoteIp, String target) {
        if (!config.enabled()) return;
        // Only server-verified superadmin authentication exempts this request from CAPTCHA.
        // This includes impersonation via a valid superadmin session; never exempt an IP.
        if (requestContext != null && requestContext.getSecurityContext() instanceof ExtendedSecurityContext) {
            ExtendedSecurityContext security = (ExtendedSecurityContext) requestContext.getSecurityContext();
            if (security.getUserPrincipal() != null
                    && security.getUserPrincipal().getAuthenticatedSuperAccountIdOpt().isPresent()
                    && security.isUserInRole(Role.SUPER_ADMIN)) {
                return;
            }
        }

        // Challenge
        if (limit.challengeAfter() >= 0 && !isIntegration(requestContext, resourceInfo)) {
            // Append request context to targe to make attempts resource independent
            String challengeTarget = target + "-" + resourceKey(requestContext, resourceInfo, limit);
            if (challengeLimiter.attempt(limit.challengeAfter(), challengeTarget)
                    && !Boolean.TRUE.equals(requestContext.getProperty(SOLVED_PROPERTY))) {
                requireSolution(remoteIp, challengeTarget, requestContext.getHeaderString(SOLUTION_HEADER));
                requestContext.setProperty(SOLVED_PROPERTY, Boolean.TRUE);
            }
        }
    }

    /**
     * Integrations cannot solve a CAPTCHA and one that never pauses would be locked out for good, their rate is still
     * limited. Applies only to what the key itself gives access to, otherwise anyone with a key could use it to skip the
     * CAPTCHA of public endpoints such as login.
     */
    private static boolean isIntegration(ContainerRequestContext requestContext, ResourceInfo resourceInfo) {
        if (!(requestContext.getSecurityContext() instanceof ExtendedSecurityContext)) {
            return false;
        }
        ExtendedSecurityContext security = (ExtendedSecurityContext) requestContext.getSecurityContext();
        RolesAllowed rolesAllowed = resourceInfo.getResourceMethod().getAnnotation(RolesAllowed.class);
        return security.getUserPrincipal() != null
                && security.getUserPrincipal().isAccountApiKey()
                && rolesAllowed != null
                && Stream.of(rolesAllowed.value()).filter(ACCOUNT_ROLES::contains).anyMatch(security::isUserInRole);
    }

    @Override
    public void requireSolution(HttpServletRequest request, String remoteIp, String target) {
        if (!config.enabled() || Boolean.TRUE.equals(request.getAttribute(SOLVED_PROPERTY))) {
            return;
        }
        requireSolution(remoteIp, target, request.getHeader(SOLUTION_HEADER));
        request.setAttribute(SOLVED_PROPERTY, Boolean.TRUE);
    }

    private void requireSolution(String remoteIp, String target, String solution) {
        challengeLimiter.challenge(remoteIp, target, Optional.ofNullable(Strings.emptyToNull(solution))).ifPresent(challenge -> {
            throw new WebApplicationException(
                    "Request challenged",
                    Response.status(Response.Status.TOO_MANY_REQUESTS)
                            .type(MediaType.APPLICATION_JSON)
                            .header(CHALLENGE_HEADER, challenge)
                            .entity(new ErrorResponse(config.challengedUserFacingMessage()))
                            .build());
        });
    }

    /**
     * Identifies the endpoint and its path parameters, e.g. project. The raw path must not be used: a client can
     * append matrix parameters or a slash to it and still reach the same endpoint. Hashed to bound memory use.
     */
    private String resourceKey(ContainerRequestContext requestContext, ResourceInfo resourceInfo, Limit limit) {
        if (!Strings.isNullOrEmpty(limit.challengeKey())) {
            return limit.challengeKey();
        }
        Hasher hasher = Hashing.sha256().newHasher();
        Stream.concat(
                        Stream.of(resourceInfo.getResourceClass().getName(), resourceInfo.getResourceMethod().toGenericString()),
                        new TreeMap<>(requestContext.getUriInfo().getPathParameters()).entrySet().stream()
                                .flatMap(e -> Stream.concat(Stream.of(e.getKey()), e.getValue().stream())))
                .forEach(part -> hasher.putInt(part.length()).putUnencodedChars(part));
        return hasher.hash().toString();
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(Limiter.class).to(TieredWebLimiter.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
