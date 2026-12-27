// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.core.push.provider.EmailService;
import com.smotana.clearflask.security.limiter.Limiter;
import com.smotana.clearflask.util.IpUtil;

import javax.servlet.http.HttpServletRequest;

/**
 * Anyone can have codes sent to addresses they made up or know of, from as many IPs as they can get. Once a project, or
 * all projects together, had too many of those, a CAPTCHA is needed for each so that the rest of the allowance is left
 * for people.
 */
@Singleton
public class SignupEmailChallenge {
    @Inject
    private Environment env;
    @Inject
    private EmailService emailService;
    @Inject
    private Limiter limiter;

    public void require(HttpServletRequest request, String projectId) {
        if (!emailService.tryAcquireUnchallengedSignup(projectId)) {
            limiter.requireSolution(request, IpUtil.getRemoteIp(request, env), projectId + "-signup-email");
        }
    }

    public void requireForLogin(HttpServletRequest request, String projectId) {
        if (!emailService.tryAcquireUnchallengedLogin(projectId)) {
            limiter.requireSolution(request, IpUtil.getRemoteIp(request, env), projectId + "-login-email");
        }
    }
}
