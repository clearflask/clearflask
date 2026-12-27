// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.amazonaws.services.dynamodbv2.document.spec.DeleteItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.GetItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.PutItemSpec;
import com.amazonaws.services.dynamodbv2.document.utils.NameMap;
import com.amazonaws.services.dynamodbv2.document.utils.ValueMap;
import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.google.common.annotations.VisibleForTesting;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import com.smotana.clearflask.core.ManagedService;
import io.dataspray.singletable.DynamoTable;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NonNull;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static io.dataspray.singletable.TableType.Primary;

/**
 * Persistent webhook-event deduplication, shared across server instances.
 *
 * <p>The Stripe SDK gives us {@code event.id} (e.g. {@code evt_1ABC...}) which is unique per
 * event. Stripe retries failed deliveries (up to 3 days), and a load-balanced multi-instance
 * deployment can route the same retry to different JVMs. Either situation can lead to a
 * non-idempotent handler firing twice (duplicate email, duplicate credit sync) if dedup
 * lives only in-process.
 *
 * <p>We use DDB conditional putItem as an atomic claim: the first caller that succeeds owns the
 * event for the duration of a lease, and marks it complete once handled. If handling fails the
 * claim is released, and if the JVM crashes the lease runs out; either way a later re-delivery
 * is handled again. TTL trims rows automatically after the retention window so the table doesn't
 * grow without bound.
 */
@Slf4j
@Singleton
public class WebhookEventDedupStore extends ManagedService {

    /** How long to keep dedup rows. Stripe webhook retry window is ~3 days; we keep 7d. */
    private static final Duration TTL = Duration.ofDays(7);
    /** Longer than any handler can take, shorter than Stripe's retry window. */
    private static final Duration LEASE = Duration.ofMinutes(10);

    public enum Claim {
        /** Caller owns the event and must call {@link #complete} or {@link #release}. */
        CLAIMED,
        /** Someone else is handling the event, the outcome is not known yet. */
        IN_PROGRESS,
        ALREADY_COMPLETE
    }

    @Inject
    private SingleTable singleTable;

    private TableSchema<WebhookEventDedup> schema;

    @Override
    protected void serviceStart() {
        schema = singleTable.parseTableSchema(WebhookEventDedup.class);
    }

    /**
     * Atomically claim ownership of an event.
     */
    public Claim tryClaim(String eventId) {
        return tryClaim(eventId, Instant.now());
    }

    @VisibleForTesting
    Claim tryClaim(String eventId, Instant now) {
        if (eventId == null || eventId.isEmpty()) {
            // No id => can't dedup; treat as a fresh event so handler runs. The webhook
            // handler logs this as suspicious; only happens when Stripe SDK fails to
            // populate the field.
            return Claim.CLAIMED;
        }
        try {
            schema.table().putItem(new PutItemSpec()
                    .withItem(schema.toItem(new WebhookEventDedup(
                            eventId, now.plus(TTL).getEpochSecond(), now.plus(LEASE).getEpochSecond())))
                    .withConditionExpression("attribute_not_exists(#partitionKey) OR #lease < :now")
                    .withNameMap(new NameMap()
                            .with("#partitionKey", schema.partitionKeyName())
                            .with("#lease", "leaseUntilEpochSec"))
                    .withValueMap(new ValueMap()
                            .withLong(":now", now.getEpochSecond())));
            return Claim.CLAIMED;
        } catch (ConditionalCheckFailedException ex) {
            WebhookEventDedup existing = schema.fromItem(schema.table().getItem(new GetItemSpec()
                    .withPrimaryKey(schema.primaryKey(Map.of("eventId", eventId)))
                    .withConsistentRead(true)));
            return existing != null && existing.getLeaseUntilEpochSec() == null
                    ? Claim.ALREADY_COMPLETE : Claim.IN_PROGRESS;
        }
    }

    /** Mark a claimed event as handled. */
    public void complete(String eventId) {
        if (eventId == null || eventId.isEmpty()) {
            return;
        }
        schema.table().putItem(new PutItemSpec()
                .withItem(schema.toItem(new WebhookEventDedup(
                        eventId, Instant.now().plus(TTL).getEpochSecond(), null))));
    }

    /** Give up a claimed event that failed, so that the next delivery is handled again. */
    public void release(String eventId) {
        if (eventId == null || eventId.isEmpty()) {
            return;
        }
        try {
            schema.table().deleteItem(new DeleteItemSpec()
                    .withPrimaryKey(schema.primaryKey(Map.of("eventId", eventId)))
                    .withConditionExpression("attribute_exists(#lease)")
                    .withNameMap(new NameMap().with("#lease", "leaseUntilEpochSec")));
        } catch (ConditionalCheckFailedException ex) {
            // Completed by someone else after our lease ran out
        }
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = {"eventId"}, rangePrefix = "webhookEventDedup")
    public static class WebhookEventDedup {
        @NonNull
        String eventId;

        @NonNull
        long ttlInEpochSec;

        /**
         * Set while the event is being handled. Absent once complete, as well as on rows written before
         * leases existed.
         */
        Long leaseUntilEpochSec;
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(WebhookEventDedupStore.class).asEagerSingleton();
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(WebhookEventDedupStore.class).asEagerSingleton();
            }
        };
    }
}
