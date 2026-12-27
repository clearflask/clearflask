// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.security;

import com.amazonaws.util.StringInputStream;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.CharMatcher;
import com.google.common.base.Strings;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Maps;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.gson.Gson;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.CertGetOrCreateResponse;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.CertStore;
import com.smotana.clearflask.store.CertStore.CertModel;
import com.smotana.clearflask.store.CertStore.ChallengeModel;
import com.smotana.clearflask.store.CertStore.KeypairModel;
import com.smotana.clearflask.store.CertStore.KeypairModel.KeypairType;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import lombok.SneakyThrows;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.shredzone.acme4j.*;
import org.shredzone.acme4j.challenge.Challenge;
import org.shredzone.acme4j.challenge.Dns01Challenge;
import org.shredzone.acme4j.challenge.Http01Challenge;
import org.shredzone.acme4j.exception.AcmeRateLimitedException;
import org.shredzone.acme4j.toolbox.AcmeUtils;
import org.shredzone.acme4j.util.CSRBuilder;
import org.shredzone.acme4j.util.KeyPairUtils;
import org.xbill.DNS.ARecord;
import org.xbill.DNS.Lookup;
import org.xbill.DNS.NSRecord;
import org.xbill.DNS.Record;
import org.xbill.DNS.Resolver;
import org.xbill.DNS.SimpleResolver;
import org.xbill.DNS.TXTRecord;
import org.xbill.DNS.Type;

import javax.ws.rs.core.Response;
import java.io.StringWriter;
import java.security.KeyPair;
import java.security.Security;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

@Slf4j
@Singleton
public class CertFetcherImpl extends ManagedService implements CertFetcher {

    public static final String KEYPAIR_ID_INTERNAL_WILD = "clearflask-wildcard";

    public interface Config {
        @DefaultValue("true")
        boolean enabled();

        @DefaultValue("P30D")
        Duration renewWithExpiryRangeMin();

        @DefaultValue("P60D")
        Duration renewWithExpiryRangeMax();

        @DefaultValue("")
        String staticCert();

        /**
         * Before attempting an ACME HTTP-01 challenge for a customer's custom domain, verify the
         * domain's DNS actually resolves to us (the same A record(s) this target resolves to). This
         * avoids hammering Let's Encrypt and spamming error logs for domains that were set up once
         * but later re-pointed elsewhere. Should match {@code Sanitizer.Config.sniDomain()}, the
         * CNAME target customers are instructed to use. Leave empty to disable the check. The default
         * is not used when self-hosting, domains there resolve to the installation itself.
         */
        @DefaultValue(CLOUD_CNAME_TARGET)
        String customDomainExpectedCnameTarget();

        /** How long a request waits for a certificate that is being created, enough for an ordinary HTTP challenge */
        @DefaultValue("PT25S")
        Duration creationWaitTimeout();

        /** Waiting requests occupy threads shared with the rest of the API */
        @DefaultValue("5")
        int creationMaxWaiting();

        /** Delay before trying a domain again after a failure, doubled for each consecutive failure */
        @DefaultValue("PT1M")
        Duration failureBackoffMin();

        @DefaultValue("PT1H")
        Duration failureBackoffMax();
    }

    private static final String CLOUD_CNAME_TARGET = "sni.clearflask.com";
    private static final int CUSTOM_DOMAIN_THREADS = 4;
    private static final int CUSTOM_DOMAIN_QUEUE_SIZE = 100;

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private Environment env;
    @Inject
    private Gson gson;
    @Inject
    private CertStore certStore;
    @Inject
    private ProjectStore projectStore;

    private final LoadingCache<String, CertGetOrCreateResponse> staticCertCache = CacheBuilder.newBuilder()
            .maximumSize(1)
            .build(new CacheLoader<>() {
                @Override
                public CertGetOrCreateResponse load(@NotNull String certStr) throws Exception {
                    // Replace literal '\n' into new line
                    certStr = certStr.replaceAll("\\\\n", "\n");
                    // Parse from JSON
                    return gson.fromJson(certStr, CertGetOrCreateResponse.class);
                }
            });
    private final ConcurrentMap<String, Future<Optional<CertAndKeypair>>> creationsInProgress = Maps.newConcurrentMap();
    private final Cache<String, Backoff> backoffs = CacheBuilder.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(Duration.ofDays(1))
            .build();
    /** Separate from custom domains, so that those cannot hold up our own certificate */
    private ExecutorService wildcardExecutor;
    private ExecutorService customDomainExecutor;
    private Semaphore creationWaiting;
    private Duration renewWithExpiry;

    @Value
    private static class Backoff {
        int failures;
        Instant retryAt;
        /** Saving the project's settings allows another attempt right away */
        String configVersion;
    }

    @Override
    protected void serviceStart() throws Exception {
        Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());

        wildcardExecutor = Executors.newSingleThreadExecutor(new ThreadFactoryBuilder()
                .setNameFormat("WildCertManager-worker-%d").build());
        customDomainExecutor = new ThreadPoolExecutor(
                CUSTOM_DOMAIN_THREADS, CUSTOM_DOMAIN_THREADS, 0L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(CUSTOM_DOMAIN_QUEUE_SIZE),
                new ThreadFactoryBuilder().setNameFormat("CustomDomainCertManager-worker-%d").build());
        creationWaiting = new Semaphore(config.creationMaxWaiting());
        Duration expiryRange = config.renewWithExpiryRangeMax()
                .minus(config.renewWithExpiryRangeMin());
        renewWithExpiry = config.renewWithExpiryRangeMin()
                .plus((long) (expiryRange.toSeconds() * ThreadLocalRandom.current().nextDouble()), ChronoUnit.SECONDS);
    }

    @Override
    protected void serviceStop() throws Exception {
        wildcardExecutor.shutdownNow();
        customDomainExecutor.shutdownNow();
        wildcardExecutor.awaitTermination(30, TimeUnit.SECONDS);
        customDomainExecutor.awaitTermination(30, TimeUnit.SECONDS);
    }

    @Override
    public Optional<CertGetOrCreateResponse> getOrCreateCertAndKeypair(String domainRaw) {
        if (!config.enabled()) {
            return Optional.empty();
        }

        // Static cert handling
        String staticCert = config.staticCert();
        if (!Strings.isNullOrEmpty(staticCert)) {
            try {
                return Optional.of(staticCertCache.get(staticCert));
            } catch (ExecutionException ex) {
                throw new RuntimeException("Failed to parse static from configuration, check for 'staticCert' property", ex);
            }
        }

        // A trailing dot and letter case do not make it another host, but would get it a certificate of its own
        String domain = CharMatcher.is('.').trimTrailingFrom(Strings.nullToEmpty(domainRaw)).toLowerCase(Locale.ROOT);

        // Dynamic cert handling
        try {
            String domainToRequest;
            // Custom domains (a customer's own domain pointed at us) use the ACME HTTP-01 challenge,
            // which only succeeds if their DNS resolves to us. Our own (sub)domains use a wildcard
            // cert via the DNS-01 challenge and never need this check.
            boolean isCustomDomain;
            String configVersion = "";
            if (configApp.domain().equals(domain)
                    || domain.endsWith("." + configApp.domain())) {
                String subdomain = domain.substring(0, Math.max(0, domain.length() - configApp.domain().length() - 1));
                // The wildcard covers a single label only
                boolean isMultiLabel = subdomain.contains(".");
                String wildDomain = "*." + configApp.domain();
                if (env.isSelfHostLike() && (isMultiLabel || !hasUnexpiredCert(wildDomain))) {
                    // A wildcard needs a DNS challenge, which only our own DNS provider is supported for
                    if (!configApp.domain().contains(".")) {
                        return Optional.empty();
                    }
                    if (!subdomain.isEmpty()) {
                        Optional<Project> projectOpt = projectStore.getProjectBySlug(domain, true)
                                // Also found by the first label alone, which would allow any number of hosts per project
                                .filter(project -> !isMultiLabel || project.getHostnameFromDomain().filter(domain::equalsIgnoreCase).isPresent());
                        if (projectOpt.isEmpty()) {
                            return Optional.empty();
                        }
                        configVersion = Strings.nullToEmpty(projectOpt.get().getVersion());
                    }
                    domainToRequest = domain;
                    isCustomDomain = true;
                } else if (isMultiLabel) {
                    return Optional.empty();
                } else {
                    domainToRequest = wildDomain;
                    isCustomDomain = false;
                }
            } else if (!domain.contains(".")) {
                // Would find a project by its slug, but it is not a domain anyone can own
                return Optional.empty();
            } else {
                Optional<Project> projectOpt = projectStore.getProjectBySlug(domain, true);
                if (projectOpt.isEmpty()) {
                    return Optional.empty();
                }
                domainToRequest = domain;
                isCustomDomain = true;
                configVersion = Strings.nullToEmpty(projectOpt.get().getVersion());
            }

            Optional<CertModel> certModelOpt = certStore.getCert(domainToRequest, false);
            if (certModelOpt.isPresent()
                    && Instant.now().isAfter(certModelOpt.get().getExpiresAt().minus(renewWithExpiry))
                    && (certModelOpt.get().getRetryAfter() == null || Instant.now().isAfter(certModelOpt.get().getRetryAfter()))) {
                try {
                    startCreation(domainToRequest, isCustomDomain, configVersion, true);
                } catch (RejectedExecutionException ex) {
                    log.info("Too many certs are being created, will renew domain {} later", domainToRequest);
                }
            }
            if (certModelOpt.isPresent()) {
                Optional<KeypairModel> keypairModelOpt = certStore.getKeypair(KeypairType.CERT, domainToRequest);
                if (keypairModelOpt.isPresent()) {
                    return Optional.of(new CertAndKeypair(
                                    certModelOpt.get(),
                                    keypairModelOpt.get()))
                            .map(CertAndKeypair::toCertGetOrCreateResponse);
                }
                log.warn("No keypair found matching cert for domain {}, re-creating both", domainToRequest);
                certStore.deleteCert(domainToRequest);
            }

            Optional<Future<Optional<CertAndKeypair>>> creationOpt = startCreation(domainToRequest, isCustomDomain, configVersion, false);
            if (creationOpt.isEmpty()) {
                return Optional.empty();
            }
            return awaitCreation(domainToRequest, creationOpt.get())
                    .map(CertAndKeypair::toCertGetOrCreateResponse);
        } catch (ApiException ex) {
            throw ex;
        } catch (RejectedExecutionException ex) {
            if (LogUtil.rateLimitAllowLog("CertFetcher-creation-queue-full")) {
                log.warn("Too many certs are being created, skipping domain {}", domain);
            }
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "Certificate is not ready yet", ex);
        } catch (Exception ex) {
            if (LogUtil.rateLimitAllowLog("WildCertFetcherImpl-failed-get-create-wildcart-cert")) {
                log.warn("Failed to get/create wildcard cert for domain {}", domain, ex);
            }
            return Optional.empty();
        }
    }

    private boolean hasUnexpiredCert(String domain) {
        return certStore.getCert(domain, false)
                .filter(cert -> Instant.now().isBefore(cert.getExpiresAt()))
                .isPresent();
    }

    /**
     * Starts creating a cert in the background, or joins the attempt already in progress for the same domain. Returns
     * empty if the domain failed recently and it is too early to try again.
     *
     * @throws RejectedExecutionException if too many certs are being created already
     */
    private Optional<Future<Optional<CertAndKeypair>>> startCreation(String domain, boolean isCustomDomain, String configVersion, boolean isRenewal) {
        if (isBackingOff(domain, configVersion)) {
            return Optional.empty();
        }
        return Optional.of(creationsInProgress.computeIfAbsent(domain, d -> (isCustomDomain ? customDomainExecutor : wildcardExecutor).submit(() -> {
            try {
                return createCertIfPossible(domain, isCustomDomain, configVersion, isRenewal);
            } finally {
                creationsInProgress.remove(domain);
            }
        })));
    }

    private boolean isBackingOff(String domain, String configVersion) {
        Backoff backoff = backoffs.getIfPresent(domain);
        return backoff != null
                && Instant.now().isBefore(backoff.getRetryAt())
                && backoff.getConfigVersion().equals(configVersion);
    }

    private Optional<CertAndKeypair> awaitCreation(String domain, Future<Optional<CertAndKeypair>> creation) throws Exception {
        if (!creationWaiting.tryAcquire()) {
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "Certificate is not ready yet");
        }
        try {
            return creation.get(config.creationWaitTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            log.info("Cert for domain {} is still being created, not waiting any longer", domain);
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "Certificate is not ready yet", ex);
        } finally {
            creationWaiting.release();
        }
    }

    private Optional<CertAndKeypair> createCertIfPossible(String domain, boolean isCustomDomain, String configVersion, boolean isRenewal) {
        // The previous attempt may have failed just before this one was started
        if (isBackingOff(domain, configVersion)) {
            return Optional.empty();
        }
        Backoff previous = backoffs.getIfPresent(domain);
        int failures = previous == null ? 0 : previous.getFailures();
        try {
            if (isCustomDomain && !isCustomDomainPointingToUs(domain)) {
                if (LogUtil.rateLimitAllowLog("CertFetcher-custom-domain-dns-mismatch-" + domain)) {
                    log.info("Skipping cert {} for custom domain {}, its DNS does not resolve to us (expected to match {})",
                            isRenewal ? "renewal" : "creation", domain, config.customDomainExpectedCnameTarget());
                }
                // Not counted as a failure so that it is picked up soon after the DNS is fixed
                backoffs.put(domain, new Backoff(failures, Instant.now().plus(config.failureBackoffMin()), configVersion));
                return Optional.empty();
            }

            if (!isRenewal) {
                // Another server may have created it in the meantime
                Optional<CertModel> certModelOpt = certStore.getCert(domain, true);
                Optional<KeypairModel> keypairModelOpt = certModelOpt.isPresent()
                        ? certStore.getKeypair(KeypairType.CERT, domain) : Optional.empty();
                if (keypairModelOpt.isPresent()) {
                    return Optional.of(new CertAndKeypair(certModelOpt.get(), keypairModelOpt.get()));
                }
            }

            CertAndKeypair certAndKeypair = createCert(domain);
            backoffs.invalidate(domain);
            return Optional.of(certAndKeypair);
        } catch (Exception ex) {
            log.warn("Failed to {} cert for domain {}", isRenewal ? "renew" : "create", domain, ex);
            Duration delay = config.failureBackoffMin().multipliedBy(1L << Math.min(failures, 16));
            Instant retryAt = Instant.now().plus(delay.compareTo(config.failureBackoffMax()) < 0 ? delay : config.failureBackoffMax());
            if (ex instanceof AcmeRateLimitedException) {
                Optional<Instant> retryAfterOpt = ((AcmeRateLimitedException) ex).getRetryAfter();
                if (retryAfterOpt.isPresent() && isRenewal) {
                    certStore.setCertRetryAfter(domain, retryAfterOpt.get());
                }
                if (retryAfterOpt.isPresent() && retryAfterOpt.get().isAfter(retryAt)) {
                    retryAt = retryAfterOpt.get();
                }
            }
            backoffs.put(domain, new Backoff(failures + 1, retryAt, configVersion));
            return Optional.empty();
        }
    }

    /**
     * Returns whether the custom domain currently resolves to us, i.e. shares at least one A record
     * with our expected CNAME target. This predicts whether an ACME HTTP-01 challenge can succeed
     * before we bother attempting it. Fails open (returns true) if our own target can't be resolved,
     * so a transient resolver hiccup never blocks legitimate renewals.
     */
    @VisibleForTesting
    boolean isCustomDomainPointingToUs(String domain) {
        String target = config.customDomainExpectedCnameTarget();
        if (Strings.isNullOrEmpty(target)
                || (env.isSelfHostLike() && CLOUD_CNAME_TARGET.equals(target))) {
            // Check disabled
            return true;
        }

        ImmutableSet<String> ourIps;
        try {
            ourIps = resolveARecords(target);
        } catch (Exception ex) {
            log.warn("Custom domain DNS pre-check: failed to resolve our own target {}, proceeding without check", target, ex);
            return true;
        }
        if (ourIps.isEmpty()) {
            log.warn("Custom domain DNS pre-check: our own target {} resolved to no A records, proceeding without check", target);
            return true;
        }

        ImmutableSet<String> domainIps;
        try {
            domainIps = resolveARecords(domain);
        } catch (Exception ex) {
            // Domain doesn't resolve at all; it cannot pass an HTTP-01 challenge, so treat as not pointing to us
            return false;
        }
        return domainIps.stream().anyMatch(ourIps::contains);
    }

    private ImmutableSet<String> resolveARecords(String host) throws Exception {
        // Use a fresh, cache-less lookup so DNS changes are picked up immediately (mirrors dnsChallengeSetup)
        org.xbill.DNS.Cache cache = new org.xbill.DNS.Cache();
        cache.setMaxCache(0);
        cache.setMaxNCache(0);
        cache.setMaxEntries(0);
        Lookup lookup = new Lookup(host, Type.A);
        lookup.setCache(cache);
        org.xbill.DNS.Record[] records = lookup.run();
        if (records == null) {
            return ImmutableSet.of();
        }
        return Arrays.stream(records)
                .filter(r -> r instanceof ARecord)
                .map(r -> ((ARecord) r).getAddress().getHostAddress())
                .collect(ImmutableSet.toImmutableSet());
    }

    @SneakyThrows
    @VisibleForTesting
    static boolean checkPrivatePublicMatches(CertModel certModel, KeypairModel keypairModel) {
        KeyPair keyPair = keypairModel.toJavaKeyPair();

        X509Certificate cert;
        try (StringInputStream sis = new StringInputStream(certModel.getCert())) {
            return CertificateFactory.getInstance("X.509").generateCertificate(sis)
                    .getPublicKey()
                    .equals(keyPair.getPublic());
        }
    }

    @VisibleForTesting
    CertAndKeypair createCert(String domain) throws Exception {
        log.info("Creating cert for domain {}", domain);

        KeypairModel accountKeypair = loadOrCreateKeyPair(KeypairType.ACCOUNT, domain);

        Session session = new Session("acme://letsencrypt.org");

        Account account = findOrRegisterAccount(session, accountKeypair.toJavaKeyPair());

        KeypairModel domainKeypair = loadOrCreateKeyPair(KeypairType.CERT, domain);

        // Order the certificate
        boolean isWild = domain.startsWith("*.");
        ImmutableSet<String> domains = isWild
                ? ImmutableSet.of(domain, domain.substring(2))
                : ImmutableSet.of(domain);
        Order order = account.newOrder()
                .domains(domains)
                .create();

        for (Authorization auth : order.getAuthorizations()) {
            authorize(auth);
        }

        if (!Status.VALID.equals(order.getStatus())) {
            // Generate a CSR for all of the domains, and sign it with the domain key pair.
            CSRBuilder csrBuilder = new CSRBuilder();
            csrBuilder.addDomains(domains);
            csrBuilder.sign(domainKeypair.toJavaKeyPair());

            // Order the certificate
            order.execute(csrBuilder.getEncoded());
        }

        // Wait for the order to complete
        int attempts = 10;
        while (!Status.VALID.equals(order.getStatus()) && attempts-- > 0) {
            // Did the order fail?
            if (Status.INVALID.equals(order.getStatus())) {
                log.warn("Order has failed, reason: {}", order.getError());
                throw new Exception("Order failed... Giving up.");
            }

            // Wait for a few seconds
            Thread.sleep(3000L);

            // Then update the status
            order.update();
        }

        // Get the certificate
        Certificate certificate = order.getCertificate();

        CertModel certModel = new CertModel(
                domain,
                certToPemString(certificate.getCertificate()),
                certificate.getCertificateChain().stream()
                        .map(this::certToPemString)
                        .collect(Collectors.joining("\n\n")),
                domains.asList(),
                certificate.getCertificate().getNotBefore().toInstant(),
                certificate.getCertificate().getNotAfter().toInstant(),
                certificate.getCertificate().getNotAfter().toInstant().getEpochSecond(),
                null);

        certStore.setCert(certModel);

        return new CertAndKeypair(certModel, domainKeypair);
    }

    @SneakyThrows
    private String certToPemString(X509Certificate cert) {
        try (StringWriter certWriter = new StringWriter()) {
            AcmeUtils.writeToPem(cert.getEncoded(), AcmeUtils.PemLabel.CERTIFICATE, certWriter);
            return certWriter.toString();
        }
    }

    private KeypairModel loadOrCreateKeyPair(KeypairType type, String id) {
        Optional<KeypairModel> keyPairOpt = certStore.getKeypair(
                type, id);
        if (keyPairOpt.isEmpty()) {
            KeyPair javaKeyPair = KeyPairUtils.createKeyPair();
            keyPairOpt = Optional.of(new KeypairModel(
                    id,
                    type,
                    javaKeyPair));
            certStore.setKeypair(keyPairOpt.get());
        }
        return keyPairOpt.get();
    }

    @SneakyThrows
    private Account findOrRegisterAccount(Session session, KeyPair accountKey) {
        return new AccountBuilder()
                .agreeToTermsOfService()
                .useKeyPair(accountKey)
                .create(session);
    }

    @SneakyThrows
    private void authorize(Authorization authorization) {
        if (Status.VALID.equals(authorization.getStatus())) {
            return;
        }

        Challenge challenge = challengeSetup(authorization);

        try {
            if (Status.VALID.equals(challenge.getStatus())) {
                return;
            }

            challenge.trigger();

            // Poll for the challenge to complete.
            int attempts = 10;
            while (challenge.getStatus() != Status.VALID && attempts-- > 0) {
                // Did the authorization fail?
                if (challenge.getStatus() == Status.INVALID) {
                    log.error("Challenge has failed, reason: {}", challenge.getError());
                    throw new Exception("Challenge failed... Giving up.");
                }

                // Wait for a few seconds
                Thread.sleep(3000L);

                challenge.update();
            }

            if (challenge.getStatus() != Status.VALID) {
                throw new Exception("Failed to pass the challenge for domain "
                        + authorization.getIdentifier().getDomain() + ", ... Giving up.");
            }

        } finally {
            challengeTeardown(authorization, challenge);
        }
    }

    @SneakyThrows
    private Challenge challengeSetup(Authorization authorization) {
        Optional<Http01Challenge> httpChallengeOpt = authorization.findChallenge(Http01Challenge.TYPE);
        if (httpChallengeOpt.isPresent()) {
            httpChallengeSetup(authorization, httpChallengeOpt.get());
            return httpChallengeOpt.get();
        }

        Optional<Dns01Challenge> dnsChallengeOpt = authorization.findChallenge(Dns01Challenge.TYPE);
        if (dnsChallengeOpt.isPresent()) {
            dnsChallengeSetup(authorization, dnsChallengeOpt.get());
            return dnsChallengeOpt.get();
        }

        throw new RuntimeException("No appropriate challenges found, available ones: "
                + authorization.getChallenges().stream().map(Challenge::getType).collect(Collectors.joining(",")));
    }

    @SneakyThrows
    private void httpChallengeSetup(Authorization authorization, Http01Challenge challenge) {
        certStore.setHttpChallenge(new ChallengeModel(
                challenge.getToken(),
                challenge.getAuthorization()));
    }

    @SneakyThrows
    private void dnsChallengeSetup(Authorization authorization, Dns01Challenge challenge) {
        String challengeDomain = dnsChallengeDomainToHost(authorization.getIdentifier().getDomain());
        certStore.setDnsChallenge(
                challengeDomain,
                challenge.getDigest());

        // Disable JVM DNS caching
        try {
            java.security.Security.setProperty("networkaddress.cache.ttl", "0");
        } catch (Exception ignored) {
        }

        // Verify the challenge record is visible before triggering Let's Encrypt validation.
        //
        // We query the zone's AUTHORITATIVE nameservers directly rather than going through a
        // recursive resolver: recursive resolvers negatively-cache the (previously absent)
        // _acme-challenge name for the zone's negative-cache TTL, and our DNS provider
        // (Porkbun) can take a couple of minutes to propagate a freshly-created record to its
        // own authoritative nameservers. Querying the authoritative servers avoids the
        // negative-cache trap and reflects exactly what Let's Encrypt will check. We also poll
        // for several minutes to allow that propagation to complete (the record stays in place
        // until the challenge is torn down).
        Optional<Resolver> authoritativeResolverOpt = authoritativeResolver(authorization.getIdentifier().getDomain());

        ImmutableList<String> txtStrings = ImmutableList.of();
        int attempts = 80;
        for (int i = 0; i < attempts; i++) {
            // Fresh Lookup + empty cache each iteration so we actually re-query rather than
            // returning the first (likely empty) result.
            org.xbill.DNS.Cache cache = new org.xbill.DNS.Cache();
            cache.setMaxCache(0);
            cache.setMaxNCache(0);
            cache.setMaxEntries(0);
            Lookup lookup = new Lookup(challengeDomain, Type.TXT);
            lookup.setCache(cache);
            authoritativeResolverOpt.ifPresent(lookup::setResolver);

            txtStrings = Optional.ofNullable(lookup.run())
                    .stream()
                    .flatMap(Arrays::stream)
                    .filter(r -> r.getType() == Type.TXT)
                    .filter(r -> r instanceof TXTRecord)
                    .map(r -> (TXTRecord) r)
                    .map(TXTRecord::getStrings)
                    .flatMap(List::stream)
                    .collect(ImmutableList.toImmutableList());

            if (txtStrings.stream().anyMatch(challenge.getDigest()::equals)) {
                return;
            }

            // Wait a few seconds before re-checking
            Thread.sleep(3000L);
        }
        throw new Exception("Failed to verify own set DNS challenge for domain: " + authorization.getIdentifier().getDomain()
                + " expected string: " + challenge.getDigest()
                + " got strings: " + txtStrings);
    }

    /**
     * Returns a resolver that queries the authoritative nameservers for the given domain's
     * zone, so challenge verification is unaffected by recursive-resolver negative caching.
     * Walks up the labels until an NS record set is found (so subdomains resolve to their zone
     * apex's nameservers). Returns empty on failure, in which case the caller falls back to the
     * default resolver.
     */
    private Optional<Resolver> authoritativeResolver(String domain) {
        try {
            String name = domain.endsWith(".") ? domain : domain + ".";
            // Stop once only the TLD label remains (don't query the TLD/root for NS).
            while (name.indexOf('.') != name.lastIndexOf('.')) {
                Record[] records = new Lookup(name, Type.NS).run();
                if (records != null) {
                    for (Record record : records) {
                        if (record instanceof NSRecord) {
                            String ns = ((NSRecord) record).getTarget().toString();
                            log.info("Verifying DNS challenge against authoritative nameserver {} for {}", ns, domain);
                            return Optional.of(new SimpleResolver(ns));
                        }
                    }
                }
                // Try the parent zone.
                name = name.substring(name.indexOf('.') + 1);
            }
        } catch (Exception ex) {
            log.warn("Could not resolve authoritative nameserver for {}; falling back to default resolver", domain, ex);
        }
        return Optional.empty();
    }

    private void challengeTeardown(Authorization authorization, Challenge challenge) {
        if (challenge instanceof Http01Challenge) {
            httpChallengeTeardown((Http01Challenge) challenge);
        } else if (challenge instanceof Dns01Challenge) {
            dnsChallengeTeardown(authorization, (Dns01Challenge) challenge);
        } else {
            log.warn("Failed to teardown unknown challenge type {}, continuing...", challenge.getType());
        }
    }

    private void httpChallengeTeardown(Http01Challenge challenge) {
        certStore.deleteHttpChallenge(challenge.getToken());
    }

    private void dnsChallengeTeardown(Authorization authorization, Dns01Challenge challenge) {
        String challengeDomain = dnsChallengeDomainToHost(authorization.getIdentifier().getDomain());
        try {
            certStore.deleteDnsChallenge(challengeDomain, challenge.getDigest());
        } catch (Exception ex) {
            log.info("Failed to teardown challenge, but continuing certificate creation of host {} challenge {}",
                    challengeDomain, challenge.getDigest(), ex);
        }
    }

    private String dnsChallengeDomainToHost(String domain) {
        return "_acme-challenge." + domain;
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(CertFetcher.class).to(CertFetcherImpl.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(CertFetcherImpl.class).asEagerSingleton();
            }
        };
    }
}
