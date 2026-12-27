// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.security.limiter;

import com.smotana.clearflask.core.ServiceInjector;
import com.smotana.clearflask.util.IpUtil;
import javax.inject.Inject;
import lombok.extern.slf4j.Slf4j;

import javax.annotation.security.RolesAllowed;
import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.InternalServerErrorException;
import javax.ws.rs.Priorities;
import javax.ws.rs.container.ContainerRequestContext;
import javax.ws.rs.container.ContainerRequestFilter;
import javax.ws.rs.container.DynamicFeature;
import javax.ws.rs.container.ResourceInfo;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.FeatureContext;
import java.io.IOException;
import java.lang.annotation.Annotation;
import java.security.Principal;
import java.util.Optional;

@Slf4j
public class LimiterDynamicFeature implements DynamicFeature {

    private enum TargetType {
        IP_RATE,
        IP_CHALLENGE,
        SESSION_PRINCIPAL
    }

    @Inject
    private ServiceInjector.Environment env;
    @Inject
    private Limiter limiter;
    @Context
    private ResourceInfo resourceInfo;
    @Context
    private HttpServletRequest request;

    @Override
    public void configure(final ResourceInfo resourceInfo, final FeatureContext configuration) {
        Optional<Limit> limitOpt = getAnnotation(Limit.class, resourceInfo);
        if (!limitOpt.isPresent()) {
            return;
        }
        Limit limit = limitOpt.get();

        configuration.register(
                new IpRateFilter(resourceInfo, limit),
                // Execute before authentication
                Priorities.AUTHENTICATION - 10);

        configuration.register(
                new IpChallengeFilter(resourceInfo, limit),
                // CAPTCHA needs verified authentication; IP rate limiting still runs before auth.
                Priorities.AUTHENTICATION + 5);

        Optional<RolesAllowed> rolesAllowedOpt = getAnnotation(RolesAllowed.class, resourceInfo);
        if (!rolesAllowedOpt.isPresent() || rolesAllowedOpt.get().value().length <= 0) {
            return;
        }

        configuration.register(
                new SessionPrincipalFilter(resourceInfo, limit),
                // Execute after authentication
                Priorities.AUTHENTICATION + 10);
    }

    private <T extends Annotation> Optional<T> getAnnotation(Class<T> annotationClazz, ResourceInfo resourceInfo) {
        // Method annotation overrides class annotation
        T methodAnnotation = resourceInfo.getResourceMethod().getAnnotation(annotationClazz);
        if (methodAnnotation != null) {
            return Optional.of(methodAnnotation);
        }

        // Use class annotation if present
        T classAnnotation = resourceInfo.getResourceClass().getAnnotation(annotationClazz);
        if (classAnnotation != null) {
            return Optional.of(classAnnotation);
        }

        return Optional.empty();
    }

    // Jersey ignores all but the first registration of a class, so each phase needs a class of its own

    public class IpRateFilter extends LimiterFilter {
        private IpRateFilter(ResourceInfo resourceInfo, Limit limit) {
            super(TargetType.IP_RATE, resourceInfo, limit);
        }
    }

    public class IpChallengeFilter extends LimiterFilter {
        private IpChallengeFilter(ResourceInfo resourceInfo, Limit limit) {
            super(TargetType.IP_CHALLENGE, resourceInfo, limit);
        }
    }

    public class SessionPrincipalFilter extends LimiterFilter {
        private SessionPrincipalFilter(ResourceInfo resourceInfo, Limit limit) {
            super(TargetType.SESSION_PRINCIPAL, resourceInfo, limit);
        }
    }

    public abstract class LimiterFilter implements ContainerRequestFilter {

        private final TargetType targetType;
        private final ResourceInfo resourceInfo;
        private final Limit limit;

        private LimiterFilter(TargetType targetType, ResourceInfo resourceInfo, Limit limit) {
            this.targetType = targetType;
            this.resourceInfo = resourceInfo;
            this.limit = limit;
        }

        @Override
        public void filter(ContainerRequestContext requestContext) throws IOException {
            String remoteIp = IpUtil.getRemoteIp(request, env);
            String target;
            switch (targetType) {
                case IP_RATE:
                case IP_CHALLENGE:
                    target = IpUtil.getSource(remoteIp);
                    break;
                case SESSION_PRINCIPAL:
                    Principal userPrincipal = requestContext.getSecurityContext().getUserPrincipal();
                    if (userPrincipal == null) {
                        log.trace("Not rate limiting by principal since no session was authenticated");
                        return;
                    }
                    target = userPrincipal.getName();
                    if (remoteIp.equals(target)) {
                        // Neither an account nor a user, already limited by IP
                        return;
                    }
                    break;
                default:
                    throw new InternalServerErrorException("Unknown target type: " + targetType);
            }

            switch (targetType) {
                case IP_RATE:
                    limiter.rateLimit(requestContext, limit, remoteIp, target);
                    break;
                case IP_CHALLENGE:
                    limiter.challenge(requestContext, resourceInfo, limit, remoteIp, target);
                    break;
                case SESSION_PRINCIPAL:
                    limiter.filter(requestContext, resourceInfo, limit, remoteIp, target);
                    break;
                default:
                    throw new InternalServerErrorException("Unknown target type: " + targetType);
            }
        }
    }
}
