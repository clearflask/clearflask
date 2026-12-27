package com.smotana.clearflask.store.impl;

import com.amazonaws.services.dynamodbv2.document.spec.GetItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.UpdateItemSpec;
import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.billing.SelfHostPlanStore;
import com.smotana.clearflask.store.RemoteLicenseStore;
import com.smotana.clearflask.util.Extern;
import io.dataspray.singletable.Expression;
import io.dataspray.singletable.ExpressionBuilder;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.utils.URIBuilder;
import org.apache.http.config.SocketConfig;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import static com.smotana.clearflask.api.model.SubscriptionStatus.*;

@Slf4j
@Singleton
public class DynamoRemoteLicenseStore implements RemoteLicenseStore {

    private static final String LICENSE_CHECK_URL = "https://clearflask.com/api/v1/license/check";
    private static final Duration GRACE_PERIOD = Duration.ofDays(3);
    private static final int HTTP_TIMEOUT_MILLIS = 4_000;
    /** The socket timeout only limits each read, this limits the whole check. */
    private static final int HTTP_DEADLINE_MILLIS = 8_000;

    @Inject
    private SingleTable singleTable;

    private final CloseableHttpClient client = HttpClientBuilder.create()
            .setDefaultRequestConfig(RequestConfig.custom()
                    .setConnectTimeout(HTTP_TIMEOUT_MILLIS)
                    .setConnectionRequestTimeout(HTTP_TIMEOUT_MILLIS)
                    .setSocketTimeout(HTTP_TIMEOUT_MILLIS)
                    .build())
            // Also applies during the TLS handshake
            .setDefaultSocketConfig(SocketConfig.custom().setSoTimeout(HTTP_TIMEOUT_MILLIS).build())
            .build();
    private final ConcurrentMap<String, CompletableFuture<Optional<Boolean>>> checksInFlight = new ConcurrentHashMap<>();
    @VisibleForTesting
    final Cache<String, Boolean> successfulValidationCache = CacheBuilder.newBuilder().expireAfterWrite(GRACE_PERIOD.toDays(), TimeUnit.DAYS).build();
    @VisibleForTesting
    final Cache<String, Boolean> lastValidationCache = CacheBuilder.newBuilder().expireAfterWrite(1, TimeUnit.DAYS).build();
    /** Interim result while the license server cannot be reached, short so that recovery is noticed soon. */
    @VisibleForTesting
    final Cache<String, Boolean> failedCheckCache = CacheBuilder.newBuilder().expireAfterWrite(5, TimeUnit.MINUTES).build();
    /** Shorter than an accepted license, so that a renewed license unblocks soon. */
    @VisibleForTesting
    final Cache<String, Boolean> rejectedCheckCache = CacheBuilder.newBuilder().expireAfterWrite(15, TimeUnit.MINUTES).build();
    private TableSchema<License> licenseSchema;

    @Inject
    private void setup() {
        licenseSchema = singleTable.parseTableSchema(License.class);
    }

    @Extern
    public String getLicenseExtern() {
        return getLicense().orElse("<empty>");
    }

    @Override
    public Optional<String> getLicense() {
        return getLicenseRecord().map(License::getLicense);
    }

    private Optional<License> getLicenseRecord() {
        return Optional.ofNullable(licenseSchema.fromItem(licenseSchema.table().getItem(new GetItemSpec().withPrimaryKey(licenseSchema.primaryKey(Map.of("type", Type.PRIMARY))))));
    }

    @Extern
    @Override
    public void setLicense(String license) {
        if (getLicense().filter(license::equals).isPresent()) {
            return; // Keep when it was last validated
        }
        licenseSchema.table().putItem(licenseSchema.toItem(new License(Type.PRIMARY, license, null)));
    }

    @Extern
    @Override
    public void clearLicense() {
        licenseSchema.table().deleteItem(licenseSchema.primaryKey(Map.of("type", Type.PRIMARY)));
    }

    @Override
    @SneakyThrows
    public Optional<Boolean> validateLicenseRemotely(boolean useCache) {
        return validateLicenseRemotely(useCache, this::validateExternally);
    }

    @VisibleForTesting
    Optional<Boolean> validateLicenseRemotely(boolean useCache, Function<String, Optional<Boolean>> validator) {
        Optional<License> licenseOpt = getLicenseRecord();

        // No license = not valid
        if (licenseOpt.isEmpty()) {
            return Optional.empty();
        }
        String license = licenseOpt.get().getLicense();

        // Use cache if present
        if (useCache) {
            Optional<Boolean> cachedValid = getCached(license);
            if (cachedValid.isPresent()) {
                return cachedValid;
            }
        }

        // If we fail to fetch a license due to network connectivity and if we are using a cache,
        // we want to give a grace period for failure
        boolean isInGracePeriod = (Boolean.TRUE.equals(successfulValidationCache.getIfPresent(license))
                || (licenseOpt.get().getLastValidatedAt() != null
                && licenseOpt.get().getLastValidatedAt().isAfter(Instant.now().minus(GRACE_PERIOD))));

        // Validate remotely, only one check at a time
        CompletableFuture<Optional<Boolean>> check = new CompletableFuture<>();
        CompletableFuture<Optional<Boolean>> otherCheck = checksInFlight.putIfAbsent(license, check);
        if (otherCheck != null) {
            return Optional.of((useCache && isInGracePeriod) || waitForCheck(otherCheck).orElse(false));
        }
        Optional<Boolean> isValid = Optional.empty();
        try {
            // Another check may have finished since we looked
            isValid = useCache ? getCached(license) : Optional.empty();
            if (isValid.isPresent()) {
                return isValid;
            }
            isValid = validator.apply(license);
            if (isValid.isPresent()) {
                failedCheckCache.invalidate(license);
                if (isValid.get()) {
                    lastValidationCache.put(license, Boolean.TRUE);
                    rejectedCheckCache.invalidate(license);
                    successfulValidationCache.put(license, Boolean.TRUE);
                    recordValidated(license);
                } else {
                    rejectedCheckCache.put(license, Boolean.FALSE);
                    lastValidationCache.invalidate(license);
                    successfulValidationCache.invalidate(license);
                    recordInvalid(license);
                }
            } else {
                // Not known, so it must not replace an earlier known result
                failedCheckCache.put(license, isInGracePeriod);
            }
        } finally {
            checksInFlight.remove(license, check);
            check.complete(isValid);
        }
        return Optional.of(isValid.orElse(useCache && isInGracePeriod));
    }

    private Optional<Boolean> getCached(String license) {
        return Optional.ofNullable(lastValidationCache.getIfPresent(license))
                .or(() -> Optional.ofNullable(rejectedCheckCache.getIfPresent(license)))
                .or(() -> Optional.ofNullable(failedCheckCache.getIfPresent(license)));
    }

    private Optional<Boolean> waitForCheck(CompletableFuture<Optional<Boolean>> check) {
        try {
            return check.get(HTTP_DEADLINE_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (ExecutionException | TimeoutException ex) {
            return Optional.empty();
        }
    }

    /** Remember when the license was valid, so that the grace period survives a restart. */
    private void recordValidated(String license) {
        updateLastValidatedAt(license, Optional.of(Instant.now()));
    }

    private void recordInvalid(String license) {
        updateLastValidatedAt(license, Optional.empty());
    }

    private void updateLastValidatedAt(String license, Optional<Instant> lastValidatedAtOpt) {
        try {
            ExpressionBuilder expressionBuilder = licenseSchema.expressionBuilder()
                    .conditionExists();
            expressionBuilder.condition(expressionBuilder.fieldMapping("license") + " = " + expressionBuilder.valueMapping("license", license));
            if (lastValidatedAtOpt.isPresent()) {
                expressionBuilder.set("lastValidatedAt", lastValidatedAtOpt.get());
            } else {
                expressionBuilder.remove("lastValidatedAt");
            }
            Expression expression = expressionBuilder.build();
            licenseSchema.table().updateItem(new UpdateItemSpec()
                    .withPrimaryKey(licenseSchema.primaryKey(Map.of("type", Type.PRIMARY)))
                    .withConditionExpression(expression.conditionExpression().orElse(null))
                    .withUpdateExpression(expression.updateExpression().orElse(null))
                    .withNameMap(expression.nameMap().orElse(null))
                    .withValueMap(expression.valMap().orElse(null)));
        } catch (ConditionalCheckFailedException ex) {
            // License changed in the meantime
        } catch (Exception ex) {
            log.warn("Failed to record license validation time", ex);
        }
    }

    /**
     * Externally validates against license server. An empty optional signifies a failure to check, likely due to
     * network connectivity.
     */
    private Optional<Boolean> validateExternally(String license) {
        return validateExternally(LICENSE_CHECK_URL, license);
    }

    @VisibleForTesting
    Optional<Boolean> validateExternally(String url, String license) {
        CompletableFuture<Void> deadline = null;
        try {
            HttpPost req = new HttpPost(new URIBuilder(url).addParameter("license", license).build());
            deadline = CompletableFuture.runAsync(req::abort,
                    CompletableFuture.delayedExecutor(HTTP_DEADLINE_MILLIS, TimeUnit.MILLISECONDS));
            try (CloseableHttpResponse res = client.execute(req)) {
                if (res.getStatusLine().getStatusCode() >= 200 && res.getStatusLine().getStatusCode() <= 299) {
                    log.info("License is valid");
                    return Optional.of(true);
                } else if (res.getStatusLine().getStatusCode() == 401) {
                    log.error("License is invalid");
                    return Optional.of(false);
                } else {
                    log.error("Failed to validate license: {}", res.getStatusLine().getStatusCode());
                    return Optional.empty();
                }
            }
        } catch (Exception ex) {
            log.error("Failed to validate license", ex);
            return Optional.empty();
        } finally {
            if (deadline != null) {
                deadline.cancel(false);
            }
        }
    }

    @Override
    public SubscriptionStatus getSelfhostEntitlementStatus(String planId) {
        // Other plans must not depend on the license server
        if (!SelfHostPlanStore.SELF_HOST_LICENSED_PLAN.getBasePlanId().equals(planId)) {
            return ACTIVE;
        }
        return validateLicenseRemotely(true)
                .map(isValid -> isValid ? ACTIVE : BLOCKED)
                .orElse(CANCELLED);
    }

    @Extern
    public void clearCache() {
        successfulValidationCache.invalidateAll();
        lastValidationCache.invalidateAll();
        failedCheckCache.invalidateAll();
        rejectedCheckCache.invalidateAll();
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(RemoteLicenseStore.class).to(DynamoRemoteLicenseStore.class).asEagerSingleton();
            }
        };
    }
}
