// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.security.limiter.challenge;

import com.google.common.collect.ImmutableList;
import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.google.gson.annotations.SerializedName;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.util.Extern;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import rx.Observable;

import javax.ws.rs.ProcessingException;
import javax.ws.rs.client.Client;
import javax.ws.rs.client.ClientBuilder;
import javax.ws.rs.client.Entity;
import javax.ws.rs.core.Form;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Slf4j
@Singleton
public class CaptchaChallenger implements Challenger {
    private enum Version {
        RECAPTCHA_V2
    }

    /** Real tokens are URL-safe base64 of up to a few KB */
    private static final Pattern SOLUTION_PATTERN = Pattern.compile("[A-Za-z0-9_-]{1,6000}");
    private static final long PROVIDER_CONNECT_TIMEOUT_SECONDS = 5;
    private static final long PROVIDER_READ_TIMEOUT_SECONDS = 10;

    public interface Config {
        @DefaultValue("true")
        boolean enabled();

        @DefaultValue("true")
        boolean allowOnUnavailable();

        @DefaultValue("https://www.google.com/recaptcha/api/siteverify")
        String recaptchaV2Api();

        /**
         * Test no-op key that always passes
         * https://developers.google.com/recaptcha/docs/faq#id-like-to-run-automated-tests-with-recaptcha.-what-should-i-do
         */
        @DefaultValue("6LeIxAcTAAAAAJcZVRqyHh71UMIEGNQ_MXjiZKhI")
        String siteKey();

        Observable<String> siteKeyObservable();

        /**
         * Test no-op key that always passes
         * https://developers.google.com/recaptcha/docs/faq#id-like-to-run-automated-tests-with-recaptcha.-what-should-i-do
         */
        @DefaultValue("6LeIxAcTAAAAAGG-vFI1TnRWxMZNFuojJ4WifJWe")
        String secretKey();
    }

    @Value
    class CaptchaChallenge {
        private final Version version;
        private final String challenge;
    }

    @Value
    class CaptchaSolution {
        private final Version version;
        private final String solution;
    }

    @Value
    private class RecaptchaV2Response {
        @SerializedName("success")
        private final boolean success;
        /**
         * timestamp of the challenge load (ISO format yyyy-MM-dd'T'HH:mm:ssZZ)
         */
        @SerializedName("challenge_ts")
        private final String challengeTs;
        /**
         * the hostname of the site where the reCAPTCHA was solved
         */
        @SerializedName("hostname")
        private final String hostname;
        /**
         * Optional error codes
         */
        @SerializedName("error-codes")
        private final ImmutableList<String> errorCodes;

    }

    @Inject
    private Config config;
    @Inject
    private Gson gson;

    private String challenge;

    @Inject
    private void setup() {
        config.siteKeyObservable().subscribe(this::onSiteKeyChanged);
        onSiteKeyChanged(config.siteKey());
    }

    private void onSiteKeyChanged(String siteKey) {
        this.challenge = gson.toJson(new CaptchaChallenge(Version.RECAPTCHA_V2, siteKey));
    }

    @Override
    public boolean isEnabled() {
        return config.enabled();
    }

    @Extern
    @Override
    public String issue(String remoteIp, String target) {
        return challenge;
    }

    @Extern
    @Override
    public boolean verify(String remoteIp, String target, String solutionStr) {
        return verify(remoteIp, target, solutionStr, config.allowOnUnavailable());
    }

    /** Registration must not succeed if CAPTCHA is disabled or its provider fails. */
    public boolean verifyRegistration(String remoteIp, String target, String solutionStr) {
        return config.enabled() && verify(remoteIp, target, solutionStr, false);
    }

    private boolean verify(String remoteIp, String target, String solutionStr, boolean allowOnUnavailable) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return true;
        }

        CaptchaSolution solution;
        try {
            solution = gson.fromJson(solutionStr, CaptchaSolution.class);
        } catch (JsonSyntaxException ex) {
            log.info("Challenge solution cannot be parsed, length {}", solutionStr.length());
            return false;
        }

        if (solution == null) {
            return false;
        }
        if (!Version.RECAPTCHA_V2.equals(solution.getVersion())) {
            log.info("Captcha version mismatch, expecting {} received {}", Version.RECAPTCHA_V2, solution.getVersion());
            return false;
        }

        // Must be rejected here: an error caused by the client must not be mistaken for an unavailable provider
        if (solution.getSolution() == null || !SOLUTION_PATTERN.matcher(solution.getSolution()).matches()) {
            log.debug("Captcha solution malformed");
            return false;
        }

        int status;
        String responseStr;
        Client client = ClientBuilder.newBuilder()
                .connectTimeout(PROVIDER_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(PROVIDER_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build();
        try (Response response = client.target(config.recaptchaV2Api())
                .request(MediaType.APPLICATION_JSON)
                .post(Entity.form(new Form()
                        .param("secret", config.secretKey())
                        .param("response", solution.getSolution())
                        .param("remoteip", remoteIp)))) {
            status = response.getStatus();
            responseStr = status == 200 ? response.readEntity(String.class) : "";
        } catch (ProcessingException ex) {
            log.warn("Captcha service unreachable", ex);
            return allowOnUnavailable;
        } finally {
            client.close();
        }

        if (status != 200) {
            // Never log the request or response itself, they include the secret
            log.warn("Captcha service returned status {}", status);
            return allowOnUnavailable && (status >= 500 || status == 429);
        }

        RecaptchaV2Response captchaResponse;
        try {
            captchaResponse = gson.fromJson(responseStr, RecaptchaV2Response.class);
        } catch (JsonSyntaxException ex) {
            log.warn("Captcha service response cannot be parsed, given '{}'", responseStr);
            return allowOnUnavailable;
        }

        if (captchaResponse.getErrorCodes() != null
                && (captchaResponse.getErrorCodes().contains("missing-input-secret")
                || captchaResponse.getErrorCodes().contains("invalid-input-secret"))) {
            log.warn("Captcha service error codes {} for ip {}", captchaResponse.getErrorCodes(), remoteIp);
            return allowOnUnavailable;
        }

        log.trace("challenge result {} ip {} target {}", captchaResponse, remoteIp, target);

        return captchaResponse.isSuccess();
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(Challenger.class).to(CaptchaChallenger.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
