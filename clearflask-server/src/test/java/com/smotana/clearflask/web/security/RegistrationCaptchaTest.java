package com.smotana.clearflask.web.security;

import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.security.limiter.challenge.CaptchaChallenger;
import com.smotana.clearflask.security.limiter.challenge.LocalChallengeLimiter;
import org.junit.Test;
import com.smotana.clearflask.api.model.RegistrationAbuseSettings;
import com.smotana.clearflask.web.ApiException;
import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.WebApplicationException;
import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

public class RegistrationCaptchaTest {
    @Test
    public void firstAttemptWithoutSolutionIsChallengedIncludingTrailingSlash() throws Exception {
        Fixture f = new Fixture();
        when(f.request.getRequestURI()).thenReturn("/api/v1/admin/account/signup/");
        assertChallenged(f);
        verify(f.challenger, never()).verifyRegistration(anyString(), anyString(), anyString());
    }

    @Test
    public void invalidSolutionIsChallenged() throws Exception {
        Fixture f = new Fixture();
        when(f.request.getHeader("x-cf-solution")).thenReturn("invalid");
        assertChallenged(f);
    }

    @Test
    public void verifiedSolutionIsConsumedOnceWithinOneRequest() throws Exception {
        Fixture f = new Fixture();
        when(f.request.getHeader("x-cf-solution")).thenReturn("solution");
        when(f.challenger.verifyRegistration(anyString(), anyString(), eq("solution"))).thenReturn(true);
        f.guard.require(f.request, Optional.empty());
        f.guard.require(f.request, Optional.empty());
        verify(f.challenger, times(1)).verifyRegistration(anyString(), anyString(), eq("solution"));
    }

    @Test
    public void verifiedSuperadminKeepsExistingExemption() throws Exception {
        Fixture f = new Fixture();
        ExtendedSecurityContext.ExtendedPrincipal principal = mock(ExtendedSecurityContext.ExtendedPrincipal.class);
        when(principal.getAuthenticatedSuperAccountIdOpt()).thenReturn(Optional.of("owner"));
        f.guard.require(f.request, Optional.of(principal));
        verifyNoChallenge(f);
    }

    @Test
    public void ordinaryAccountAndForgedHeadersDoNotExemptRegistration() throws Exception {
        Fixture f = new Fixture();
        ExtendedSecurityContext.ExtendedPrincipal principal = mock(ExtendedSecurityContext.ExtendedPrincipal.class);
        when(principal.getAuthenticatedSuperAccountIdOpt()).thenReturn(Optional.empty());
        when(f.request.getHeader("X-Forwarded-For")).thenReturn("10.9.1.1");
        try {
            f.guard.require(f.request, Optional.of(principal));
            fail("ordinary account must solve CAPTCHA");
        } catch (WebApplicationException error) {
            assertEquals(429, error.getResponse().getStatus());
        }
    }

    @Test
    public void disabledCaptchaAllowsRegistrationWithoutProviderCall() throws Exception {
        Fixture f = new Fixture();
        when(f.policy.get()).thenReturn(new RegistrationAbuseSettings(true, false));
        f.guard.require(f.request, Optional.empty());
        verifyNoChallenge(f);
    }

    @Test
    public void repeatedRegistrationsAreChallengedWithoutMandatoryCaptcha() throws Exception {
        Fixture f = new Fixture();
        when(f.policy.get()).thenReturn(new RegistrationAbuseSettings(true, false));
        for (int i = 0; i < 5; i++) {
            // Signing in only does not count
            f.guard.requireCaptcha(f.newRequest("127.0.0.1", null), Optional.empty());
            f.guard.require(f.newRequest("127.0.0.1", null), Optional.empty());
        }
        f.request = f.newRequest("127.0.0.1", null);
        assertChallenged(f);
        f.request = f.newRequest("127.0.0.1", "wrong");
        assertChallenged(f);
        // Before the provider's one-use OAuth code is consumed
        assertThrows(WebApplicationException.class, () -> f.guard.requireCaptcha(f.newRequest("127.0.0.1", null), Optional.empty()));
        f.guard.require(f.newRequest("127.0.0.2", null), Optional.empty());

        when(f.challenger.verify(anyString(), anyString(), eq("solution"))).thenReturn(true, false);
        HttpServletRequest solved = f.newRequest("127.0.0.1", "solution");
        f.guard.requireCaptcha(solved, Optional.empty());
        f.guard.require(solved, Optional.empty());
        verify(f.challenger, never()).verifyRegistration(anyString(), anyString(), anyString());
    }

    @Test
    public void mandatoryCaptchaVerifiesOnceAfterRepeatedRegistrations() throws Exception {
        Fixture f = new Fixture();
        when(f.challenger.verifyRegistration(anyString(), anyString(), anyString())).thenReturn(true);
        for (int i = 0; i < 8; i++) {
            f.guard.require(f.newRequest("127.0.0.1", "solution"), Optional.empty());
        }
        verify(f.challenger, times(8)).verifyRegistration(anyString(), anyString(), eq("solution"));
        verify(f.challenger, never()).verify(anyString(), anyString(), anyString());
    }

    @Test
    public void repeatedRegistrationsAreAllowedIfCaptchaProviderIsTurnedOff() throws Exception {
        Fixture f = new Fixture();
        when(f.policy.get()).thenReturn(new RegistrationAbuseSettings(true, false));
        when(f.challenger.isEnabled()).thenReturn(false);
        for (int i = 0; i < 8; i++) {
            f.guard.require(f.newRequest("127.0.0.1", null), Optional.empty());
        }
    }

    @Test
    public void disabledRegistrationsRejectEvenWhenCaptchaIsDisabled() throws Exception {
        Fixture f = new Fixture();
        when(f.policy.get()).thenReturn(new RegistrationAbuseSettings(false, false));
        doThrow(new ApiException(javax.ws.rs.core.Response.Status.FORBIDDEN)).when(f.policy).requireRegistrationsEnabled();
        try {
            f.guard.require(f.request, Optional.empty());
            fail("registration must be disabled");
        } catch (ApiException e) {
            assertEquals(403, e.getStatus().getStatusCode());
        }
        verifyNoChallenge(f);
    }

    @Test
    public void loginPreflightDoesNotBlockExistingIdentityWhenRegistrationsDisabled() throws Exception {
        Fixture f = new Fixture();
        when(f.policy.get()).thenReturn(new RegistrationAbuseSettings(false, false));
        f.guard.requireCaptcha(f.request, Optional.empty());
        verify(f.policy, never()).requireRegistrationsEnabled();
        verifyNoChallenge(f);
    }

    private static void verifyNoChallenge(Fixture f) {
        verify(f.challenger, never()).issue(anyString(), anyString());
        verify(f.challenger, never()).verify(anyString(), anyString(), anyString());
        verify(f.challenger, never()).verifyRegistration(anyString(), anyString(), anyString());
    }

    private static void assertChallenged(Fixture f) {
        try {
            f.guard.require(f.request, Optional.empty());
            fail("registration must be challenged");
        } catch (WebApplicationException error) {
            assertEquals(429, error.getResponse().getStatus());
            assertEquals("challenge", error.getResponse().getHeaderString("x-cf-challenge"));
        }
    }

    private static class Fixture {
        final RegistrationCaptcha guard = new RegistrationCaptcha();
        HttpServletRequest request = newRequest("127.0.0.1", null);
        final RegistrationAbusePolicy policy = mock(RegistrationAbusePolicy.class);
        final CaptchaChallenger challenger = mock(CaptchaChallenger.class);
        Fixture() throws Exception {
            inject(guard, "abusePolicy", policy);
            when(policy.get()).thenReturn(new RegistrationAbuseSettings(true, true));
            inject(guard, "env", Environment.TEST);
            inject(guard, "challenger", challenger);
            when(challenger.isEnabled()).thenReturn(true);
            when(challenger.issue(anyString(), anyString())).thenReturn("challenge");
            LocalChallengeLimiter challengeLimiter = new LocalChallengeLimiter();
            LocalChallengeLimiter.Config limiterConfig = mock(LocalChallengeLimiter.Config.class);
            when(limiterConfig.enabled()).thenReturn(true);
            inject(challengeLimiter, "config", limiterConfig);
            inject(challengeLimiter, "challenger", challenger);
            inject(challengeLimiter, "attemptsCounter", new ConcurrentHashMap<>());
            inject(guard, "challengeLimiter", challengeLimiter);
        }

        HttpServletRequest newRequest(String ip, String solution) {
            HttpServletRequest request = mock(HttpServletRequest.class);
            when(request.getRemoteAddr()).thenReturn(ip);
            when(request.getRequestURI()).thenReturn("/api/v1/admin/account/signup");
            when(request.getHeader("x-cf-solution")).thenReturn(solution);
            Map<String, Object> attributes = new HashMap<>();
            when(request.getAttribute(anyString())).thenAnswer(i -> attributes.get(i.getArgument(0)));
            doAnswer(i -> { attributes.put(i.getArgument(0), i.getArgument(1)); return null; })
                    .when(request).setAttribute(anyString(), any());
            return request;
        }
    }

    static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
