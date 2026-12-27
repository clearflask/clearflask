// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.security.limiter;

import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.security.limiter.challenge.CaptchaChallenger;
import com.smotana.clearflask.security.limiter.challenge.LocalChallengeLimiter;
import com.smotana.clearflask.security.limiter.rate.RateLimiter;
import org.glassfish.jersey.internal.MapPropertiesDelegate;
import org.glassfish.jersey.server.ApplicationHandler;
import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import javax.annotation.Priority;
import javax.annotation.security.RolesAllowed;
import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.POST;
import javax.ws.rs.Path;
import javax.ws.rs.Priorities;
import javax.ws.rs.container.ContainerRequestContext;
import javax.ws.rs.container.ContainerRequestFilter;
import javax.ws.rs.container.DynamicFeature;
import javax.ws.rs.container.ResourceInfo;
import javax.ws.rs.core.FeatureContext;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.SecurityContext;
import java.lang.reflect.Field;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class LimiterDynamicFeatureTest {
    private String remoteIp = "127.0.0.1";

    public static class Resource {
        @Limit(requiredPermits = 10, challengeAfter = 0)
        public void publicEndpoint() {}

        @Limit(requiredPermits = 10, challengeAfter = 0)
        @RolesAllowed("ADMINISTRATOR")
        public void protectedEndpoint() {}
    }

    @Test
    public void defersOnlyCaptchaUntilAfterAuthenticationOnPublicAndProtectedEndpoints() throws Exception {
        verifyFilters("publicEndpoint", 2);
        verifyFilters("protectedEndpoint", 3);
    }

    @Path("/")
    public static class RoutedResource {
        @POST
        @Path("open")
        @Limit(requiredPermits = 10, challengeAfter = 1)
        public Response open() {
            return Response.ok().build();
        }

        @POST
        @Path("export")
        @Limit(requiredPermits = 10, challengeAfter = 1)
        @RolesAllowed("ADMINISTRATOR")
        public Response export() {
            return Response.ok().build();
        }
    }

    @Test
    public void jerseyRunsEveryPhaseAndVerifiesASolutionOnce() throws Exception {
        List<String> rateLimited = new ArrayList<>();
        Set<String> unusedSolutions = new HashSet<>(List.of("one", "two"));
        CaptchaChallenger challenger = mock(CaptchaChallenger.class);
        when(challenger.isEnabled()).thenReturn(true);
        when(challenger.issue(any(), any())).thenReturn("challenge");
        when(challenger.verify(any(), any(), any())).thenAnswer(call -> unusedSolutions.remove(call.<String>getArgument(2)));
        ApplicationHandler handler = handler(challenger, rateLimited, "account");

        assertEquals(200, post(handler, "export", null));
        assertEquals(List.of("127.0.0.1", "account"), rateLimited);
        assertEquals(429, post(handler, "export", null));
        assertEquals(200, post(handler, "export", "one"));
        assertEquals(429, post(handler, "export", "one"));
        assertEquals(200, post(handler, "export", "two"));

        assertEquals(200, post(handler, "open", null));
        assertEquals(429, post(handler, "open", null));
    }

    @Test
    public void callerWithoutAccountOrUserCountsOnce() throws Exception {
        List<String> rateLimited = new ArrayList<>();
        CaptchaChallenger challenger = mock(CaptchaChallenger.class);
        when(challenger.isEnabled()).thenReturn(true);
        assertEquals(200, post(handler(challenger, rateLimited, "127.0.0.1"), "export", null));
        assertEquals(List.of("127.0.0.1"), rateLimited);
    }

    @Test
    public void addressesOfOneIpv6NetworkShareLimits() throws Exception {
        List<String> rateLimited = new ArrayList<>();
        CaptchaChallenger challenger = mock(CaptchaChallenger.class);
        when(challenger.isEnabled()).thenReturn(true);
        when(challenger.issue(any(), any())).thenReturn("challenge");
        remoteIp = "2001:db8:0:0:0:0:0:1";
        // The principal of a caller without account or user is its address
        ApplicationHandler handler = handler(challenger, rateLimited, remoteIp);
        assertEquals(200, post(handler, "export", null));
        assertEquals(200, post(handler, "open", null));
        remoteIp = "2001:db8:0:0:0:0:0:2";
        assertEquals(429, post(handler, "open", null));
        assertEquals(List.of("20010DB800000000", "20010DB800000000", "20010DB800000000"), rateLimited);
        remoteIp = "2001:db8:0:1:0:0:0:1";
        assertEquals(200, post(handler, "open", null));
    }

    @Test
    public void noChallengeIfCaptchaIsTurnedOff() throws Exception {
        ApplicationHandler handler = handler(mock(CaptchaChallenger.class), new ArrayList<>(), "account");
        for (int i = 0; i < 5; i++) {
            assertEquals(200, post(handler, "export", null));
        }
    }

    private ApplicationHandler handler(CaptchaChallenger challenger, List<String> rateLimited, String principalName) throws Exception {
        LocalChallengeLimiter.Config challengeConfig = mock(LocalChallengeLimiter.Config.class);
        when(challengeConfig.enabled()).thenReturn(true);
        LocalChallengeLimiter challengeLimiter = new LocalChallengeLimiter();
        inject(challengeLimiter, "config", challengeConfig);
        inject(challengeLimiter, "challenger", challenger);
        inject(challengeLimiter, "attemptsCounter", new ConcurrentHashMap<>());

        TieredWebLimiter.Config config = mock(TieredWebLimiter.Config.class);
        when(config.enabled()).thenReturn(true);
        TieredWebLimiter limiter = new TieredWebLimiter();
        inject(limiter, "config", config);
        inject(limiter, "challengeLimiter", challengeLimiter);
        inject(limiter, "rateLimiter", (RateLimiter) mock(RateLimiter.class, call -> {
            if (call.getMethod().getName().equals("tryAcquire")) {
                rateLimited.add(call.getArgument(0));
                return true;
            }
            return RETURNS_DEFAULTS.answer(call);
        }));

        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenAnswer(call -> remoteIp);
        LimiterDynamicFeature feature = new LimiterDynamicFeature();
        inject(feature, "limiter", limiter);
        inject(feature, "request", request);
        inject(feature, "env", Environment.TEST);

        return new ApplicationHandler(new ResourceConfig(RoutedResource.class)
                // Injected already, an instance registered directly would have its context fields replaced
                .register((DynamicFeature) feature::configure)
                .register(new Authenticator(principalName)));
    }

    @Priority(Priorities.AUTHENTICATION)
    private static class Authenticator implements ContainerRequestFilter {
        private final String principalName;

        private Authenticator(String principalName) {
            this.principalName = principalName;
        }

        @Override
        public void filter(ContainerRequestContext requestContext) {
            SecurityContext security = mock(SecurityContext.class);
            when(security.getUserPrincipal()).thenReturn(() -> principalName);
            requestContext.setSecurityContext(security);
        }
    }

    private static int post(ApplicationHandler handler, String path, String solution) throws Exception {
        URI base = URI.create("http://localhost/");
        ContainerRequest request = new ContainerRequest(base, base.resolve(path), "POST", null, new MapPropertiesDelegate(), null);
        if (solution != null) {
            request.header(TieredWebLimiter.SOLUTION_HEADER, solution);
        }
        return handler.apply(request).get().getStatus();
    }

    private void verifyFilters(String methodName, int count) throws Exception {
        LimiterDynamicFeature feature = new LimiterDynamicFeature();
        Limiter limiter = mock(Limiter.class);
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("127.0.0.1");
        inject(feature, "limiter", limiter);
        inject(feature, "request", request);
        inject(feature, "env", Environment.TEST);
        ResourceInfo info = mock(ResourceInfo.class);
        when(info.getResourceClass()).thenReturn((Class) Resource.class);
        when(info.getResourceMethod()).thenReturn(Resource.class.getMethod(methodName));
        FeatureContext configuration = mock(FeatureContext.class);
        feature.configure(info, configuration);
        ArgumentCaptor<Object> filters = ArgumentCaptor.forClass(Object.class);
        ArgumentCaptor<Integer> priorities = ArgumentCaptor.forClass(Integer.class);
        verify(configuration, times(count)).register(filters.capture(), priorities.capture());
        assertEquals(Integer.valueOf(Priorities.AUTHENTICATION - 10), priorities.getAllValues().get(0));
        assertEquals(Integer.valueOf(Priorities.AUTHENTICATION + 5), priorities.getAllValues().get(1));

        ContainerRequestContext context = mock(ContainerRequestContext.class);
        Limit limit = Resource.class.getMethod(methodName).getAnnotation(Limit.class);
        ((ContainerRequestFilter) filters.getAllValues().get(0)).filter(context);
        verify(limiter).rateLimit(context, limit, "127.0.0.1", "127.0.0.1");
        verify(limiter, never()).challenge(any(), any(), any(), anyString(), anyString());
        ((ContainerRequestFilter) filters.getAllValues().get(1)).filter(context);
        verify(limiter).challenge(context, info, limit, "127.0.0.1", "127.0.0.1");
        if (count == 3) {
            assertEquals(Integer.valueOf(Priorities.AUTHENTICATION + 10), priorities.getAllValues().get(2));
            SecurityContext security = mock(SecurityContext.class);
            when(context.getSecurityContext()).thenReturn(security);
            when(security.getUserPrincipal()).thenReturn(() -> "account");
            ((ContainerRequestFilter) filters.getAllValues().get(2)).filter(context);
            verify(limiter).filter(context, info, limit, "127.0.0.1", "account");
        }
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
