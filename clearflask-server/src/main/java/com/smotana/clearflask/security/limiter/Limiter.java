// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.security.limiter;

import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.container.ContainerRequestContext;
import javax.ws.rs.container.ResourceInfo;

public interface Limiter {

    default void filter(ContainerRequestContext requestContext, ResourceInfo resourceInfo, Limit limit, String remoteIp, String target) {
        rateLimit(requestContext, limit, remoteIp, target);
        challenge(requestContext, resourceInfo, limit, remoteIp, target);
    }

    void rateLimit(ContainerRequestContext requestContext, Limit limit, String remoteIp, String target);

    void challenge(ContainerRequestContext requestContext, ResourceInfo resourceInfo, Limit limit, String remoteIp, String target);

    /**
     * Refuses the request unless it carries a valid solution to a challenge. For limits that depend on more than the
     * endpoint and the caller.
     */
    void requireSolution(HttpServletRequest request, String remoteIp, String target);
}
