// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.security.limiter;

import com.google.common.collect.Sets;
import com.google.common.util.concurrent.ControllableSleepingStopwatch;
import com.google.common.util.concurrent.GuavaRateLimiters;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.convert.ConfigSystems;
import com.smotana.clearflask.security.limiter.challenge.LocalChallengeLimiter;
import com.smotana.clearflask.security.limiter.challenge.MockChallenger;
import com.smotana.clearflask.security.limiter.rate.LocalRateLimiter;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Role;
import lombok.extern.slf4j.Slf4j;
import org.glassfish.jersey.internal.MapPropertiesDelegate;
import org.glassfish.jersey.server.ApplicationHandler;
import org.glassfish.jersey.server.ContainerRequest;
import org.glassfish.jersey.server.ResourceConfig;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

import javax.annotation.security.RolesAllowed;
import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.POST;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.WebApplicationException;
import javax.ws.rs.container.ContainerRequestContext;
import javax.ws.rs.container.ContainerRequestFilter;
import javax.ws.rs.container.DynamicFeature;
import javax.ws.rs.container.ResourceInfo;
import javax.ws.rs.core.MultivaluedHashMap;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.UriInfo;
import java.lang.annotation.Annotation;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

@Slf4j
public class TieredWebLimiterTest extends AbstractTest {

    @Inject
    private Limiter limiter;
    @Inject
    private ControllableSleepingStopwatch stopwatch;

    private ResourceInfo resourceInfo;

    @Before
    public void setupResourceInfo() throws Exception {
        resourceInfo = Mockito.mock(ResourceInfo.class);
        Mockito.when(resourceInfo.getResourceClass()).thenReturn((Class) RoutedResource.class);
        Mockito.when(resourceInfo.getResourceMethod()).thenReturn(RoutedResource.class.getMethod("login"));
    }

    @Path("/")
    public static class RoutedResource {
        @POST
        @Path("login")
        public Response login() {
            return Response.ok().build();
        }

        @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_USER})
        public Response adminOrUser() {
            return Response.ok().build();
        }

        @RolesAllowed(Role.PROJECT_USER)
        public Response userOnly() {
            return Response.ok().build();
        }

        @POST
        @Path("project/{projectId}/login")
        public Response projectLogin(@PathParam("projectId") String projectId) {
            return Response.ok().build();
        }
    }

    @Override
    protected void configure() {
        super.configure();

        install(Modules.override(
                LocalChallengeLimiter.module(),
                TieredWebLimiter.module()
        ).with(new AbstractModule() {
            @Override
            protected void configure() {
                install(ConfigSystem.overrideModule(TieredWebLimiter.Config.class, om -> {
                    om.override(om.id().tiers()).withValue(ConfigSystems.configSafeCollection(Sets.newHashSet(
                            Duration.ofMinutes(1),
                            Duration.ofHours(1),
                            Duration.ofDays(1)
                    )));
                    om.override(om.id().prechargedPeriod()).withValue(Duration.ofHours(1));
                    om.override(om.id().qpsBase()).withValue(1d);
                    om.override(om.id().qpsStepUpMultiplier()).withValue(3.16d);
                }));
                install(ConfigSystem.overrideModule(LocalChallengeLimiter.Config.class, om -> {
                    om.override(om.id().enabled()).withValue(true);
                }));
            }
        }));

        install(MockChallenger.module());

        install(LocalRateLimiter.module());
        ControllableSleepingStopwatch controllableSleepingStopwatch = new ControllableSleepingStopwatch();
        install(GuavaRateLimiters.testModule(controllableSleepingStopwatch));
        bind(ControllableSleepingStopwatch.class).toInstance(controllableSleepingStopwatch);
    }


    @Test(timeout = 10_000L)
    public void testChallenger() throws Exception {
        Limit limit = createLimit(Optional.empty(), Optional.of(3));
        for (int i = 0; i < limit.challengeAfter(); i++) {
            limiter.filter(createRequestContext(Optional.empty()), resourceInfo, limit, "127.0.0.1", "a");
        }
        try {
            limiter.filter(createRequestContext(Optional.empty()), resourceInfo, limit, "127.0.0.1", "a");
            fail();
        } catch (WebApplicationException ex) {
            // Expected
        }
        try {
            limiter.filter(createRequestContext(Optional.of("false")), resourceInfo, limit, "127.0.0.1", "a");
            fail();
        } catch (WebApplicationException ex) {
            // Expected
        }
        limiter.filter(createRequestContext(Optional.of("true")), resourceInfo, limit, "127.0.0.1", "a");
    }

    @Test(timeout = 10_000L)
    public void pathVariantsOfAnEndpointShareOneCounter() throws Exception {
        assertEquals(200, post("login", null));
        assertEquals(200, post("login;a=1", null));
        assertEquals(200, post("login/", null));
        assertEquals(429, post("login;a=2", null));
        assertEquals(429, post("login/;a=3", null));
        assertEquals(200, post("login;a=4", "true"));

        assertEquals(200, post("project/one/login", null));
        assertEquals(200, post("project/one;a=1/login", null));
        assertEquals(200, post("project/one/login;a=1", null));
        assertEquals(429, post("project/one;a=2/login", null));
        // Other projects are not affected
        assertEquals(200, post("project/two/login", null));
    }

    private ApplicationHandler applicationHandler;

    private int post(String path, String solution) throws Exception {
        if (applicationHandler == null) {
            Limit limit = createLimit(Optional.empty(), Optional.of(3));
            applicationHandler = new ApplicationHandler(new ResourceConfig(RoutedResource.class)
                    .register((DynamicFeature) (info, context) -> context.register(
                            (ContainerRequestFilter) request -> limiter.filter(request, info, limit, "127.0.0.1", "127.0.0.1"))));
        }
        URI base = URI.create("http://localhost/");
        ContainerRequest request = new ContainerRequest(base, base.resolve(path), "POST", null, new MapPropertiesDelegate(), null);
        if (solution != null) {
            request.header(TieredWebLimiter.SOLUTION_HEADER, solution);
        }
        return applicationHandler.apply(request).get().getStatus();
    }

    @Test(timeout = 10_000L)
    public void solutionIsRequiredOutsideOfAnEndpointsOwnLimit() {
        HttpServletRequest request = Mockito.mock(HttpServletRequest.class);
        WebApplicationException ex = org.junit.Assert.assertThrows(WebApplicationException.class, () -> limiter.requireSolution(request, "127.0.0.1", "target"));
        assertEquals(429, ex.getResponse().getStatus());
        org.junit.Assert.assertNotNull(ex.getResponse().getHeaderString(TieredWebLimiter.CHALLENGE_HEADER));
        Mockito.when(request.getHeader(TieredWebLimiter.SOLUTION_HEADER)).thenReturn("true");
        limiter.requireSolution(request, "127.0.0.1", "target");
        Mockito.verify(request).setAttribute(TieredWebLimiter.SOLVED_PROPERTY, Boolean.TRUE);

        // Already verified for the endpoint's own limit, the provider would refuse it a second time
        HttpServletRequest solved = Mockito.mock(HttpServletRequest.class);
        Mockito.when(solved.getAttribute(TieredWebLimiter.SOLVED_PROPERTY)).thenReturn(true);
        limiter.requireSolution(solved, "127.0.0.1", "target");
    }

    @Test(timeout = 10_000L)
    public void superadminSkipsCaptchaIncludingWhileImpersonating() {
        Limit limit = createLimit(Optional.empty(), Optional.of(0));
        ContainerRequestContext context = authenticatedContext(Optional.of("superadmin"), true);
        limiter.filter(context, resourceInfo, limit, "127.0.0.1", "impersonated-account");
        limiter.filter(context, resourceInfo, limit, "127.0.0.1", "127.0.0.1");

        // A request from the same IP without verified superadmin authentication is challenged.
        assertChallenged(authenticatedContext(Optional.empty(), false), limit);
        assertChallenged(createRequestContext(Optional.empty()), limit);
        ContainerRequestContext spoofed = createRequestContext(Optional.empty());
        javax.ws.rs.core.SecurityContext unverified = Mockito.mock(javax.ws.rs.core.SecurityContext.class);
        Mockito.when(unverified.isUserInRole(Role.SUPER_ADMIN)).thenReturn(true);
        Mockito.when(spoofed.getSecurityContext()).thenReturn(unverified);
        assertChallenged(spoofed, limit);
        // A role claim alone or an authenticated ID without the role is insufficient.
        assertChallenged(authenticatedContext(Optional.empty(), true), limit);
        assertChallenged(authenticatedContext(Optional.of("superadmin"), false), limit);
    }

    @Test(timeout = 10_000L)
    public void superadminStillRateLimited() {
        ContainerRequestContext context = authenticatedContext(Optional.of("superadmin"), true);
        Limit limit = createLimit(Optional.of(Integer.MAX_VALUE), Optional.of(0));
        // Guava may grant the initial request and charge the bucket for subsequent requests.
        try {
            limiter.filter(context, resourceInfo, limit, "127.0.0.1", "superadmin");
            limiter.filter(context, resourceInfo, limit, "127.0.0.1", "superadmin");
            fail("Superadmin must still consume rate permits");
        } catch (ApiException expected) {
            assertEquals(429, expected.getStatus().getStatusCode());
        }
    }

    @Test(timeout = 10_000L)
    public void integrationSkipsCaptchaOnlyWhereItsKeyGivesAccess() throws Exception {
        Limit limit = createLimit(Optional.empty(), Optional.of(3));
        AccountStore.AccountSession session = new AccountStore.AccountSession("session", "account", "a@example.test", 1L);
        ContainerRequestContext apiKey = accountContext(Optional.empty(), Role.PROJECT_ADMIN_ACTIVE);

        Mockito.when(resourceInfo.getResourceMethod()).thenReturn(RoutedResource.class.getMethod("adminOrUser"));
        for (int i = 0; i < 10; i++) {
            limiter.filter(apiKey, resourceInfo, limit, "127.0.0.1", "127.0.0.1");
        }
        for (int i = 0; i < 3; i++) {
            limiter.filter(accountContext(Optional.of(session), Role.PROJECT_ADMIN_ACTIVE), resourceInfo, limit, "127.0.0.1", "127.0.0.1");
        }
        assertChallenged(accountContext(Optional.of(session), Role.PROJECT_ADMIN_ACTIVE), limit);
        // Key of an account that has no access to the project
        assertChallenged(accountContext(Optional.empty(), Role.ADMINISTRATOR), limit);

        for (String method : new String[]{"login", "userOnly"}) {
            Mockito.when(resourceInfo.getResourceMethod()).thenReturn(RoutedResource.class.getMethod(method));
            for (int i = 0; i < 3; i++) {
                limiter.filter(accountContext(Optional.empty(), Role.PROJECT_USER), resourceInfo, limit, "127.0.0.1", "127.0.0.1");
            }
            assertChallenged(accountContext(Optional.empty(), Role.PROJECT_USER), limit);
        }
    }

    @Test(timeout = 10_000L)
    public void integrationStillRateLimited() throws Exception {
        Mockito.when(resourceInfo.getResourceMethod()).thenReturn(RoutedResource.class.getMethod("adminOrUser"));
        Limit limit = createLimit(Optional.of(Integer.MAX_VALUE), Optional.of(0));
        ContainerRequestContext context = accountContext(Optional.empty(), Role.PROJECT_ADMIN_ACTIVE);
        org.junit.Assert.assertThrows(ApiException.class, () -> {
            limiter.filter(context, resourceInfo, limit, "127.0.0.1", "account");
            limiter.filter(context, resourceInfo, limit, "127.0.0.1", "account");
        });
    }

    private ContainerRequestContext accountContext(Optional<AccountStore.AccountSession> sessionOpt, String heldRole) {
        ContainerRequestContext context = createRequestContext(Optional.empty());
        ExtendedSecurityContext security = ExtendedSecurityContext.create("127.0.0.1",
                Optional.of("account"), Optional.empty(), Optional.empty(), sessionOpt, Optional.empty(), heldRole::equals, context);
        Mockito.when(context.getSecurityContext()).thenReturn(security);
        return context;
    }

    private ContainerRequestContext authenticatedContext(Optional<String> superAccountId, boolean hasSuperRole) {
        ContainerRequestContext context = createRequestContext(Optional.empty());
        ExtendedSecurityContext security = ExtendedSecurityContext.create("127.0.0.1",
                Optional.of("impersonated-account"), superAccountId, Optional.empty(), Optional.empty(),
                Optional.empty(), role -> hasSuperRole && Role.SUPER_ADMIN.equals(role), context);
        Mockito.when(context.getSecurityContext()).thenReturn(security);
        return context;
    }

    private void assertChallenged(ContainerRequestContext context, Limit limit) {
        try {
            limiter.filter(context, resourceInfo, limit, "127.0.0.1", "127.0.0.1");
            fail("Unverified superadmin must be challenged");
        } catch (WebApplicationException expected) {
            assertEquals(429, expected.getResponse().getStatus());
            org.junit.Assert.assertNotNull(expected.getResponse().getHeaderString(TieredWebLimiter.CHALLENGE_HEADER));
        }
    }

    @Test(timeout = 10_000L)
    public void testLimiterFresh() throws Exception {
        testLimiter(minutes -> {
            if (minutes == 0) {
                return 20d;
            } else if (minutes < 5) {
                return 10d;
            } else {
                return 1d;
            }
        }, 60);
    }

    @Test(timeout = 30_000L)
    public void testLimiterFullyCharged() throws Exception {
        configSet(TieredWebLimiter.Config.class, "prechargedPeriod", "P100D");
        stopwatch.addMicros(Duration.ofDays(100L).toSeconds() * 1_000_000L);
        testLimiter(minutes -> {
            if (minutes == 0) {
                return 20d;
            } else if (minutes < 23) {
                return 10d;
            } else if (minutes < 403) {
                return 3.16d;
            } else {
                return 1d;
            }
        }, 500);
    }

    private void testLimiter(Function<Integer, Double> minuteToExpectedQps, int minutesToAssert) throws Exception {
        Limit limit = createLimit(Optional.of(1), Optional.empty());
        for (int i = 0; i < minutesToAssert; i++) {
            int[] successes = new int[60];
            for (int j = 0; j < successes.length; j++) {
                int success = 0;
                try {
                    for (; ; ) {
                        limiter.filter(null, resourceInfo, limit, "127.0.0.1", "a");
                        success++;
                    }
                } catch (ApiException ignored) {
                }
                successes[j] = success;
                stopwatch.addMicros(1_000_000);
            }
            int successesSum = IntStream.of(successes).sum();
            double qps = successesSum / 60d;
            double qpsExpected = minuteToExpectedQps.apply(i);
            assertEquals(qpsExpected, qps, 0.3);
            // Too verbose, uncomment to see better
            //log.info("{}m {}qps {}:\t{}", i, qps, successesSum, successes);
        }
    }

    @Test(timeout = 10_000L)
    public void challengeKeyIsSharedAcrossPaths() {
        Limit limit = createLimit(Optional.empty(), Optional.of(2), "talk");
        limiter.filter(createRequestContext("convo/new/message", Optional.empty()), resourceInfo, limit, "127.0.0.1", "127.0.0.1");
        limiter.filter(createRequestContext("convo/New/message", Optional.empty()), resourceInfo, limit, "127.0.0.1", "127.0.0.1");
        assertChallenged(createRequestContext("convo/some-id/message", Optional.empty()), limit);
    }

    @Test(timeout = 10_000L)
    public void talkMessagesShareOneChallengeCounter() throws Exception {
        Limit limit = java.util.Arrays.stream(com.smotana.clearflask.web.resource.LlmResource.class.getMethods())
                .filter(method -> method.getName().equals("messageCreateAdmin") && method.isAnnotationPresent(Limit.class))
                .findAny().orElseThrow()
                .getAnnotation(Limit.class);
        for (int i = 0; i < limit.challengeAfter(); i++) {
            limiter.challenge(createRequestContext("convo/" + i + "/message", Optional.empty()), resourceInfo, limit, "127.0.0.1", "127.0.0.1");
        }
        assertChallenged(createRequestContext("convo/another/message", Optional.empty()), limit);
    }

    private Limit createLimit(Optional<Integer> requiredPermitsOpt, Optional<Integer> challengeAfterOpt) {
        return createLimit(requiredPermitsOpt, challengeAfterOpt, "");
    }

    private Limit createLimit(Optional<Integer> requiredPermitsOpt, Optional<Integer> challengeAfterOpt, String challengeKey) {
        return new Limit() {
            @Override
            public Class<? extends Annotation> annotationType() {
                return Limit.class;
            }

            @Override
            public int requiredPermits() {
                return requiredPermitsOpt.orElse(-1);
            }

            @Override
            public int challengeAfter() {
                return challengeAfterOpt.orElse(-1);
            }

            @Override
            public String challengeKey() {
                return challengeKey;
            }
        };
    }

    private ContainerRequestContext createRequestContext(Optional<String> solutionOpt) {
        return createRequestContext("/path/to/resource", solutionOpt);
    }

    private ContainerRequestContext createRequestContext(String path, Optional<String> solutionOpt) {
        UriInfo uriInfo = Mockito.mock(UriInfo.class);
        Mockito.when(uriInfo
                        .getPathParameters())
                .thenReturn(new MultivaluedHashMap<>(java.util.Map.of("path", path)));
        ContainerRequestContext contextMock = Mockito.mock(ContainerRequestContext.class);
        Mockito.when(contextMock
                        .getHeaderString(TieredWebLimiter.SOLUTION_HEADER))
                .thenReturn(solutionOpt.orElse(null));
        Mockito.when(contextMock
                        .getUriInfo())
                .thenReturn(uriInfo);
        return contextMock;
    }
}