// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.inject.Inject;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.testutil.AbstractTest;
import org.junit.Test;

import java.util.Optional;

import static org.junit.Assert.assertEquals;

public class ServiceSecretStoreTest extends AbstractTest {

    @Inject
    private ServiceSecretStore store;

    @Override
    protected void configure() {
        super.configure();
        install(ServiceSecretStore.module());
        install(InMemoryDynamoDbProvider.module());
        install(SingleTableProvider.module());
    }

    @Test(timeout = 20_000L)
    public void firstValueIsKept() throws Exception {
        assertEquals("a", store.putIfAbsent("name", "a"));
        assertEquals("a", store.putIfAbsent("name", "b"));
        assertEquals("b", store.putIfAbsent("other", "b"));
        assertEquals(Optional.of("a"), store.get("name"));
        store.put("name", "c");
        assertEquals("c", store.putIfAbsent("name", "d"));
    }
}
