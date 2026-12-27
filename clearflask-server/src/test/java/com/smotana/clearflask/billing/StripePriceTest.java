// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.billing;

import com.google.gson.JsonObject;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.testutil.FakeStripe;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.time.Duration;
import java.util.Optional;
import java.util.stream.Collectors;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The price that is shown, charged and provisioned has to be the same. */
public class StripePriceTest {

    private final StripeBilling stripeBilling = new StripeBilling();
    private final StripePlanStore planStore = new StripePlanStore();
    private final StripeProvisioner provisioner = new StripeProvisioner();
    private FakeStripe stripe;

    @Before
    public void setup() throws Exception {
        stripe = new FakeStripe();
        StripeBilling.Config config = mock(StripeBilling.Config.class);
        when(config.listPageSize()).thenReturn(100L);
        inject(stripeBilling, "config", config);
        stripeBilling.serviceStart();
        StripePlanStore.Config planConfig = mock(StripePlanStore.Config.class);
        when(planConfig.cacheTtl()).thenReturn(Duration.ZERO);
        AccountStore accountStore = mock(AccountStore.class);
        when(accountStore.getAccount(anyString(), anyBoolean())).thenReturn(Optional.empty());
        inject(planStore, "config", planConfig);
        inject(planStore, "accountStoreProvider", (com.google.inject.Provider<AccountStore>) () -> accountStore);
        planStore.serviceStart();
        inject(provisioner, "stripeBilling", stripeBilling);
    }

    @After
    public void cleanup() {
        stripe.close();
    }

    @Test(timeout = 30_000L)
    public void newestPriceIsShownAndCharged() {
        stripe.addPrice("price_changed", "cloud-monthly2", 3900, 5);
        assertEquals(Optional.of("price_changed"), stripeBilling.resolvePriceId("cloud-monthly2"));
        assertEquals(39L, shownPrice());
    }

    @Test(timeout = 30_000L)
    public void provisioningReplacesOutdatedPriceOnce() throws Exception {
        JsonObject specified = stripe.prices.get("price_cloud-monthly2");
        JsonObject outdated = stripe.addPrice("price_outdated", "cloud-monthly2", 3900, 5);
        JsonObject custom = stripe.addPrice("price_custom", "cloud-monthly2", 100, 6);
        custom.getAsJsonObject("metadata").addProperty(StripeBilling.META_ONE_OFF_FOR_ACCOUNT, "acct");
        assertEquals(Optional.of("price_outdated"), stripeBilling.resolvePriceId("cloud-monthly2"));

        provision();
        assertTrue(specified.get("active").getAsBoolean());
        assertFalse(outdated.get("active").getAsBoolean());
        assertTrue(custom.get("active").getAsBoolean());
        assertEquals(Optional.of("price_cloud-monthly2"), stripeBilling.resolvePriceId("cloud-monthly2"));
        assertEquals(29L, shownPrice());

        specified.addProperty("unit_amount", 1900);
        provision();
        assertFalse(specified.get("active").getAsBoolean());
        assertEquals(29L, shownPrice());
        int count = stripe.prices.size();
        provision();
        assertEquals(count, stripe.prices.size());
    }

    @Test(timeout = 30_000L)
    public void failureKeepsPreviousPlans() throws Exception {
        assertEquals(1, planStore.getAccountChangePlanOptions("acct").size());
        stripe.failOn = "GET /v1/pr";
        assertEquals(1, planStore.getAccountChangePlanOptions("acct").size());
    }

    @Test(timeout = 30_000L)
    public void failureIsRetriedSoon() throws Exception {
        StripePlanStore.Config planConfig = mock(StripePlanStore.Config.class);
        when(planConfig.cacheTtl()).thenReturn(Duration.ofMinutes(5));
        inject(planStore, "config", planConfig);
        planStore.serviceStart();
        stripe.failOn = "GET /v1/pr";
        assertEquals(0, planStore.getAccountChangePlanOptions("acct").size());
        stripe.failOn = null;
        while (planStore.getAccountChangePlanOptions("acct").isEmpty()) {
            Thread.sleep(200);
        }
    }

    @Test(timeout = 30_000L)
    public void newerPriceThatCannotBeArchivedIsNotCharged() throws Exception {
        JsonObject stuck = stripe.addPrice("price_stuck", "cloud-monthly2", 3900, 4);
        stripe.failOn = "POST /v1/prices/price_stuck";
        provision();
        assertTrue(stuck.get("active").getAsBoolean());
        assertFalse(stripe.prices.get("price_cloud-monthly2").get("active").getAsBoolean());
        String charged = stripeBilling.resolvePriceId("cloud-monthly2").orElseThrow();
        assertEquals(2900, stripe.prices.get(charged).get("unit_amount").getAsLong());
        assertEquals(29L, shownPrice());

        int count = stripe.prices.size();
        provision();
        assertEquals(count, stripe.prices.size());
        assertEquals(Optional.of(charged), stripeBilling.resolvePriceId("cloud-monthly2"));
    }

    @Test(timeout = 30_000L)
    public void failureOfLaterPageIsHandledLikeOfFirst() {
        assertEquals(1, planStore.getAccountChangePlanOptions("acct").size());
        stripe.addPrice("price_first", "cloud-yearly", 100, 5);
        stripe.failNextPages = true;
        assertEquals(1, planStore.getAccountChangePlanOptions("acct").size());
        // Found on the first page
        assertEquals(Optional.of("price_first"), stripeBilling.resolvePriceId("cloud-yearly"));
        assertEquals(Optional.empty(), stripeBilling.resolvePriceId("cloud-monthly2"));
    }

    private void provision() throws Exception {
        provisioner.upsertPrices(StripeProvisioner.PLAN_SPECS.stream()
                .collect(Collectors.toMap(StripeProvisioner.PlanSpec::getPlanId, spec -> "prod_" + spec.getPlanId())), new StringBuilder());
    }

    private long shownPrice() {
        return planStore.getPlan("cloud-monthly2", Optional.empty()).orElseThrow().getPricing().getBasePrice();
    }
}
