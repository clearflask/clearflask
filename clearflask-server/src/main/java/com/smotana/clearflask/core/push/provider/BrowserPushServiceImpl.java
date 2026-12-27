// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.provider;

import com.google.common.base.Strings;
import com.google.common.annotations.VisibleForTesting;
import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.kik.config.ice.annotations.NoDefaultValue;
import com.smotana.clearflask.api.model.UserUpdate;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.util.OutboundUrlGuard;
import com.smotana.clearflask.web.ApiException;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NonNull;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import nl.martijndwars.webpush.*;
import org.apache.commons.lang.StringUtils;
import org.apache.http.Header;
import org.apache.http.HttpResponse;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.impl.client.CloseableHttpClient;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.jose4j.lang.JoseException;
import rx.Observable;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.security.*;
import java.security.spec.InvalidKeySpecException;
import java.time.Duration;
import java.util.Optional;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkState;

@Slf4j
@Singleton
public class BrowserPushServiceImpl implements BrowserPushService {

    public interface Config {
        @DefaultValue("true")
        boolean enabled();

        Observable<Boolean> enabledObservable();

        @DefaultValue("NORMAL")
        Urgency urgency();

        /** Few recipients are notified at once, slow endpoints hold up the ones after them */
        @DefaultValue("PT10S")
        Duration timeout();

        @NoDefaultValue
        String publicKey();

        Observable<String> publicKeyObservable();

        @NoDefaultValue
        String privateKey();

        Observable<String> privateKeyObservable();
    }

    @Value
    @Builder
    @AllArgsConstructor
    public static class Payload {
        @NonNull
        private final String notificationTitle;
        @NonNull
        private final Options notificationOptions;

        /**
         * See https://developer.mozilla.org/en-US/docs/Web/API/ServiceWorkerRegistration/showNotification
         */
        @Value
        @Builder
        @AllArgsConstructor
        public static class Options {
            private final String body;
            private final Boolean silent;
            /** Opened by sw.js when the notification is clicked */
            private final Data data;
        }

        @Value
        @AllArgsConstructor
        public static class Data {
            private final String url;
        }
    }

    /** Push services accept about 4KB, a character may take up to 6 bytes as JSON */
    private static final int TITLE_MAX_LENGTH = 100;
    private static final int BODY_MAX_LENGTH = 300;

    @Inject
    private Config config;
    @Inject
    private Gson gson;
    @Inject
    private UserStore userStore;
    @Inject
    private OutboundUrlGuard outboundUrlGuard;

    private final PushService pushService = new PushService();

    @Inject
    private void setup() {
        Optional<String> providerInfoOpt = Optional.ofNullable(Security.getProvider(BouncyCastleProvider.PROVIDER_NAME))
                .map(Provider::getInfo);
        if (!providerInfoOpt.equals(Optional.of("BouncyCastle Security Provider v1.70"))) {
            BouncyCastleProvider bouncyCastleProvider = new BouncyCastleProvider();
            Security.insertProviderAt(bouncyCastleProvider, 1);
            log.info("Inserted Security Provider {}; existing info {} new info {}",
                    BouncyCastleProvider.PROVIDER_NAME, providerInfoOpt, bouncyCastleProvider.getInfo());
        }
        Provider[] providers = Security.getProviders();
        for (int i = 0; i < providers.length; i++) {
            log.info("Security Provider {}: {} ", i + 1, providers[i].getName());
        }

        Stream.of(
                        config.enabledObservable(),
                        config.publicKeyObservable(),
                        config.privateKeyObservable())
                .forEach(o -> o.subscribe(v -> setKeyPair(config.publicKey(), config.privateKey())));
        setKeyPair(config.publicKey(), config.privateKey());
    }

    private void setKeyPair(String publicKeyStr, String privateKeyStr) {
        if (!config.enabled()) {
            log.debug("Not enabled, not setting keypair");
            return;
        }

        PublicKey publicKey;
        PrivateKey privateKey;
        try {
            publicKey = Utils.loadPublicKey(publicKeyStr);
            privateKey = Utils.loadPrivateKey(privateKeyStr);
        } catch (NoSuchProviderException | NoSuchAlgorithmException | InvalidKeySpecException ex) {
            throw new RuntimeException(ex);
        }
        checkState(Utils.verifyKeyPair(privateKey, publicKey), "Configuration mismatch, public/private keys do not match");
        pushService.setKeyPair(new KeyPair(publicKey, privateKey));
    }

    @Override
    public Optional<String> getPublicKey() {
        return config.enabled() ? Optional.ofNullable(Strings.emptyToNull(config.publicKey())) : Optional.empty();
    }

    @Override
    public void send(BrowserPush browserPush) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }

        Subscription subscription;
        try {
            subscription = gson.fromJson(browserPush.getSubscription(), Subscription.class);
        } catch (JsonSyntaxException ex) {
            // The subscription contains keys, and the parser's message may quote it
            throw new RuntimeException("Cannot parse browser subscription for projectId " + browserPush.getProjectId()
                    + " userId " + browserPush.getUserId());
        }
        // The endpoint comes from the user's browser, or from whoever is pretending to be one
        try {
            outboundUrlGuard.validate(subscription.endpoint, "Push endpoint");
        } catch (ApiException ex) {
            log.info("Push endpoint rejected, removing subscription for projectId {} userId {}: {}",
                    browserPush.getProjectId(), browserPush.getUserId(), ex.getMessage());
            userStore.updateUser(browserPush.getProjectId(), browserPush.getUserId(),
                    UserUpdate.builder().browserPushToken("").build());
            return;
        }

        HttpPost request;
        try {
            request = pushService.preparePost(Notification.builder()
                    .endpoint(subscription.endpoint)
                    .userPublicKey(subscription.keys.p256dh)
                    .userAuth(subscription.keys.auth)
                    .urgency(config.urgency())
                    .payload(gson.toJson(payload(browserPush)))
                    .build(), Encoding.AESGCM);
        } catch (GeneralSecurityException | IOException | JoseException ex) {
            throw new RuntimeException("Cannot parse public key for projectId " + browserPush.getProjectId()
                    + " userId " + browserPush.getUserId(), ex);
        }

        try (CloseableHttpClient client = outboundUrlGuard.newClientBuilder().build();
             OutboundUrlGuard.Deadline deadline = outboundUrlGuard.startDeadline(config.timeout());
             CloseableHttpResponse response = deadline.execute(client, request)) {
            handleResponse(browserPush, subscription, response);
        } catch (IOException ex) {
            throw new RuntimeException("Failed to send browser push for projectId " + browserPush.getProjectId()
                    + " userId " + browserPush.getUserId(), ex);
        }
    }

    @VisibleForTesting
    static Payload payload(BrowserPush browserPush) {
        return Payload.builder()
                .notificationTitle(StringUtils.abbreviate(browserPush.getTitle(), TITLE_MAX_LENGTH))
                .notificationOptions(Payload.Options.builder()
                        .silent(true)
                        .body(StringUtils.abbreviate(browserPush.getBody(), BODY_MAX_LENGTH))
                        .data(new Payload.Data(browserPush.getUrl()))
                        .build())
                .build();
    }

    private void handleResponse(BrowserPush browserPush, Subscription subscription, HttpResponse response) {
        switch (response.getStatusLine().getStatusCode()) {
            case 201:
                break;
            case 429:
                Header retryAfterHeader = response.getFirstHeader("retry-after");
                if (LogUtil.rateLimitAllowLog("browserpush-ratelimited")) {
                    log.warn("Push service limit reached, endpoint retry-after {} host {}",
                            retryAfterHeader == null ? null : retryAfterHeader.getValue(), endpointHost(subscription));
                }
                break;
            case 400:
                if (LogUtil.rateLimitAllowLog("browserpush-invalidrequest")) {
                    log.warn("Invalid request, projectId {} userId {} host {}",
                            browserPush.getProjectId(), browserPush.getUserId(), endpointHost(subscription));
                }
                break;
            case 404:
                log.debug("Subscription expired for projectId {} userId {}",
                        browserPush.getProjectId(), browserPush.getUserId());
                userStore.updateUser(browserPush.getProjectId(), browserPush.getUserId(),
                        UserUpdate.builder().browserPushToken("").build());
                break;
            case 410:
                log.debug("Subscription no longer valid for projectId {} userId {}",
                        browserPush.getProjectId(), browserPush.getUserId());
                userStore.updateUser(browserPush.getProjectId(), browserPush.getUserId(),
                        UserUpdate.builder().browserPushToken("").build());
                break;
            case 413:
                if (LogUtil.rateLimitAllowLog("browserpush-payloadtoolarge")) {
                    log.warn("Payload too large, projectId, {} userId {}",
                            browserPush.getProjectId(), browserPush.getUserId());
                }
                break;
            default:
                if (LogUtil.rateLimitAllowLog("browserpush-unknown")) {
                    log.warn("Failed to send notification, unknown reason with http code {} projectId {} userId {} host {}",
                            response.getStatusLine().getStatusCode(), browserPush.getProjectId(), browserPush.getUserId(), endpointHost(subscription));
                }
                break;
        }
    }

    private static String endpointHost(Subscription subscription) {
        try {
            return new URL(subscription.endpoint).getHost();
        } catch (MalformedURLException exception) {
            return "unknown";
        }
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(BrowserPushService.class).to(BrowserPushServiceImpl.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
