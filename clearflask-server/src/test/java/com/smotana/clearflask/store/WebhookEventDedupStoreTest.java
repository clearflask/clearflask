// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.inject.Inject;
import com.smotana.clearflask.store.WebhookEventDedupStore.Claim;
import com.smotana.clearflask.store.WebhookEventDedupStore.WebhookEventDedup;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.testutil.AbstractTest;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import org.junit.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.Assert.assertEquals;

public class WebhookEventDedupStoreTest extends AbstractTest {

    @Inject
    private WebhookEventDedupStore store;
    @Inject
    private SingleTable singleTable;

    @Override
    protected void configure() {
        super.configure();
        install(WebhookEventDedupStore.module());
        install(InMemoryDynamoDbProvider.module());
        install(SingleTableProvider.module());
    }

    @Test(timeout = 20_000L)
    public void completedEventStaysComplete() throws Exception {
        assertEquals(Claim.CLAIMED, store.tryClaim("evt"));
        assertEquals(Claim.IN_PROGRESS, store.tryClaim("evt"));
        store.complete("evt");
        assertEquals(Claim.ALREADY_COMPLETE, store.tryClaim("evt"));
        assertEquals(Claim.ALREADY_COMPLETE, store.tryClaim("evt", Instant.now().plus(Duration.ofDays(1))));
        store.release("evt");
        assertEquals(Claim.ALREADY_COMPLETE, store.tryClaim("evt"));
    }

    @Test(timeout = 20_000L)
    public void failedOrAbandonedEventCanBeClaimedAgain() throws Exception {
        assertEquals(Claim.CLAIMED, store.tryClaim("evt"));
        store.release("evt");
        assertEquals(Claim.CLAIMED, store.tryClaim("evt"));
        assertEquals(Claim.CLAIMED, store.tryClaim("evt", Instant.now().plus(Duration.ofHours(1))));
    }

    @Test(timeout = 20_000L)
    public void rowWithoutLeaseIsComplete() throws Exception {
        TableSchema<WebhookEventDedup> schema = singleTable.parseTableSchema(WebhookEventDedup.class);
        schema.table().putItem(schema.toItem(new WebhookEventDedup("old", Instant.now().plusSeconds(60).getEpochSecond(), null)));
        assertEquals(Claim.ALREADY_COMPLETE, store.tryClaim("old"));
    }
}
