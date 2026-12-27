// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.security;

import com.google.common.base.Charsets;
import com.google.common.base.Strings;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.gson.Gson;
import com.google.gson.GsonNonNull;
import com.google.gson.JsonSyntaxException;
import com.google.gson.annotations.SerializedName;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.util.Extern;
import com.smotana.clearflask.util.EmailUtil;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.web.ApiException;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;

import javax.ws.rs.core.Response;
import java.io.IOException;
import java.net.URLEncoder;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.Semaphore;

/**
 * <a href="https://check-mail.org/">External email checker service</a> for validating email addresses
 * and checking for disposable emails.
 */
@Slf4j
@Singleton
public class CheckMailOrgEmailValidator extends ManagedService implements EmailValidator {

    public interface Config {
        @DefaultValue("true")
        boolean enabled();

        @DefaultValue("https://mailcheck.p.rapidapi.com/?domain=")
        String endpointPrefix();

        @DefaultValue("mailcheck.p.rapidapi.com")
        String rapidApiHost();

        @DefaultValue("")
        String apiKey();
    }

    @Inject
    private Config config;
    @Inject
    private Gson gson;
    @Inject
    private OutboundUrlGuard outboundUrlGuard;

    // Signups wait for the result on a request thread, so neither a slow service nor many signups may hold up more than
    // a few of those. Without a result in time the email is accepted.
    private static final int MAX_CONCURRENT_CHECKS = 4;
    private static final int CONNECT_TIMEOUT_MILLIS = 2_000;
    private static final int SOCKET_TIMEOUT_MILLIS = 2_000;
    private static final Duration TOTAL_TIMEOUT = Duration.ofSeconds(4);

    private final Semaphore checks = new Semaphore(MAX_CONCURRENT_CHECKS);
    private final Cache<String, EmailValidResult> resultByDomain = CacheBuilder.newBuilder()
            .expireAfterWrite(Duration.ofHours(1))
            .maximumSize(10_000)
            .build();
    private CloseableHttpClient client;

    @Override
    protected void serviceStart() throws Exception {
        client = HttpClientBuilder.create()
                .setMaxConnPerRoute(MAX_CONCURRENT_CHECKS)
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectTimeout(CONNECT_TIMEOUT_MILLIS)
                        .setConnectionRequestTimeout(CONNECT_TIMEOUT_MILLIS)
                        .setSocketTimeout(SOCKET_TIMEOUT_MILLIS)
                        .build())
                .build();
    }

    @Override
    protected void serviceStop() throws Exception {
        if (client != null) {
            client.close();
        }
    }

    @Extern
    @Override
    public void assertValid(String email) throws ApiException {
        if (!EmailUtil.isPlainAddress(email) || email.length() > EmailUtil.MAX_LENGTH) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Email is invalid! Please contact support if this is a mistake");
        }
        if (!config.enabled()) {
            return;
        }
        if (Strings.isNullOrEmpty(config.apiKey())) {
            log.warn("Could not check email validity, api key not set");
            return;
        }

        EmailValidResult result = checkValid(email);

        if (EmailValidResult.VALID.equals(result)) {
            return;
        }

        if (EmailValidResult.DISPOSABLE.equals(result)) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Email is disposable! Please contact support if this is a mistake");
        }

        if (EmailValidResult.INVALID.equals(result)) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Email is invalid! Please contact support if this is a mistake");
        }

        if (LogUtil.rateLimitAllowLog("CheckMailOrgEmailValidator-unknown-result")) {
            log.warn("Unknown result {} for email {}", result, email);
        }
    }

    @Extern
    @Override
    public EmailValidResult checkValid(String email) {
        if (!EmailUtil.isPlainAddress(email) || email.length() > EmailUtil.MAX_LENGTH) {
            return EmailValidResult.INVALID;
        }
        if (!config.enabled()) {
            return EmailValidResult.VALID;
        }
        if (Strings.isNullOrEmpty(config.apiKey())) {
            log.warn("Could not check email validity, api key not set");
            return EmailValidResult.VALID;
        }

        try {
            Optional<String> domainOpt = getDomain(email);
            if (domainOpt.isEmpty()) {
                return EmailValidResult.INVALID;
            }

            String domain = domainOpt.get().toLowerCase(Locale.ROOT);
            EmailValidResult cachedResult = resultByDomain.getIfPresent(domain);
            if (cachedResult != null) {
                return cachedResult;
            }

            String domainEscaped = URLEncoder.encode(domain, Charsets.UTF_8);

            HttpGet req = new HttpGet(
                    config.endpointPrefix()
                            + domainEscaped);
            req.setHeader("x-rapidapi-host", config.rapidApiHost());
            req.setHeader("x-rapidapi-key", config.apiKey());
            String responseStr;
            if (!checks.tryAcquire()) {
                if (LogUtil.rateLimitAllowLog("CheckMailOrgEmailValidator-busy")) {
                    log.warn("Too many concurrent checks, skipping check of email {}", email);
                }
                return EmailValidResult.VALID;
            }
            try (OutboundUrlGuard.Deadline deadline = outboundUrlGuard.startDeadline(TOTAL_TIMEOUT);
                 CloseableHttpResponse res = deadline.execute(client, req)) {
                if (res.getStatusLine().getStatusCode() < 200
                        || res.getStatusLine().getStatusCode() > 299) {
                    if (LogUtil.rateLimitAllowLog("CheckMailOrgEmailValidator-non-200")) {
                        log.warn("API returned non 200 result for email {}, status {}",
                                email, res.getStatusLine().getStatusCode());
                    }
                    return EmailValidResult.VALID;
                }
                responseStr = outboundUrlGuard.readBodyBounded(res);
            } catch (IOException ex) {
                if (LogUtil.rateLimitAllowLog("CheckMailOrgEmailValidator-ioexc")) {
                    log.warn("Failed to check email {} with io exception", email, ex);
                }
                return EmailValidResult.VALID;
            } finally {
                checks.release();
            }

            CheckMailResponse response;
            try {
                response = gson.fromJson(responseStr, CheckMailResponse.class);
            } catch (JsonSyntaxException ex) {
                if (LogUtil.rateLimitAllowLog("CheckMailOrgEmailValidator-invalid-response")) {
                    log.warn("Failed to parse response for email {}: {}", email, responseStr, ex);
                }
                return EmailValidResult.VALID;
            }

            if (response.disposable) {
                log.info("Denying email as disposable, email {} reason {}",
                        email, response.reason);
                resultByDomain.put(domain, EmailValidResult.DISPOSABLE);
                return EmailValidResult.DISPOSABLE;
            }
            if (!response.valid || response.block) {
                log.info("Denying email as invalid, email {} reason {}",
                        email, response.reason);
                resultByDomain.put(domain, EmailValidResult.INVALID);
                return EmailValidResult.INVALID;
            }
            resultByDomain.put(domain, EmailValidResult.VALID);
            return EmailValidResult.VALID;
        } catch (Exception ex) {
            if (LogUtil.rateLimitAllowLog("CheckMailOrgEmailValidator-failed-processing")) {
                log.warn("Failed to proces email {}", email, ex);
            }
            return EmailValidResult.VALID;
        }
    }

    private Optional<String> getDomain(String email) {
        if (Strings.isNullOrEmpty(email)) {
            return Optional.empty();
        }

        int atIndex = email.indexOf("@");
        if (atIndex == -1) {
            return Optional.empty();
        }

        String domain = email.substring(atIndex + 1).trim();

        if (Strings.isNullOrEmpty(domain)) {
            return Optional.empty();
        }

        return Optional.of(domain);
    }

    /**
     * API definition
     * <p>
     * https://check-mail.org/get-started/
     * https://rapidapi.com/Top-Rated/api/e-mail-check-invalid-or-disposable-domain
     */
    @Value
    private static class CheckMailResponse {
        @GsonNonNull
        @SerializedName("valid")
        boolean valid;

        @GsonNonNull
        @SerializedName("block")
        boolean block;

        @GsonNonNull
        @SerializedName("disposable")
        boolean disposable;

        @SerializedName("reason")
        String reason;

        // Remainder left out as it is not needed
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(EmailValidator.class).to(CheckMailOrgEmailValidator.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(CheckMailOrgEmailValidator.class).asEagerSingleton();
            }
        };
    }
}
