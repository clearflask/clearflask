// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.google.gson.JsonObject;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.billing.*;
import com.smotana.clearflask.core.ClearFlaskCreditSync;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.store.AccountStore.AccountAndIndexingFuture;
import com.smotana.clearflask.store.ServiceSecretStore;
import com.smotana.clearflask.store.WebhookEventDedupStore;
import com.smotana.clearflask.store.WebhookEventDedupStore.Claim;
import com.smotana.clearflask.testutil.FakeStripe;
import com.smotana.clearflask.testutil.FakeStripe.Request;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.stripe.Stripe;
import com.stripe.exception.StripeException;
import com.stripe.model.Event;
import com.stripe.net.ApiResource;
import com.stripe.net.Webhook;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.core.Response;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

import static com.smotana.clearflask.api.model.SubscriptionStatus.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

/** Billing from the webhook and router down to requests sent to Stripe. */
public class StripeBillingFlowTest {

    private final Map<String, Account> accounts = new ConcurrentHashMap<>();
    private final AccountStore accountStore = mock(AccountStore.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final ClearFlaskCreditSync creditSync = mock(ClearFlaskCreditSync.class);
    private final WebhookEventDedupStore dedupStore = mock(WebhookEventDedupStore.class);
    private final PlanVerifyStore planVerifyStore = mock(PlanVerifyStore.class);
    private final StripeBilling stripeBilling = new StripeBilling();
    private final BillingRouter router = new BillingRouter();
    private final StripeWebhookResource webhook = new StripeWebhookResource();
    private FakeStripe stripe;
    private int eventCount = 0;

    @Before
    public void setup() throws Exception {
        stripe = new FakeStripe();

        when(accountStore.getAccount(anyString(), anyBoolean()))
                .thenAnswer(i -> Optional.ofNullable(accounts.get(i.<String>getArgument(0))));
        when(accountStore.getAccountByStripeCustomerId(anyString())).thenAnswer(i -> accounts.values().stream()
                .filter(a -> i.getArgument(0).equals(a.getStripeCustomerId())).findAny());
        when(accountStore.setPlan(anyString(), anyString(), any()))
                .thenAnswer(i -> update(i.getArgument(0), a -> a.toBuilder().planid(i.getArgument(1)).build()));
        when(accountStore.updateStatus(anyString(), any()))
                .thenAnswer(i -> update(i.getArgument(0), a -> a.toBuilder().status(i.getArgument(1)).build()));
        when(accountStore.setStripeCustomerId(anyString(), any())).thenAnswer(i -> update(i.getArgument(0), a -> a.toBuilder()
                .stripeCustomerId(i.<Optional<String>>getArgument(1).orElse(null)).build()).getAccount());
        when(accountStore.linkStripeCustomer(anyString(), anyString())).thenAnswer(i -> accounts.get(i.<String>getArgument(0)).getStripeCustomerId() == null
                ? Optional.of(update(i.getArgument(0), a -> a.toBuilder().stripeCustomerId(i.getArgument(1)).build()).getAccount())
                : Optional.empty());
        when(accountStore.setTrialReminderSent(anyString(), any())).thenAnswer(i -> update(i.getArgument(0), a -> a.toBuilder()
                .trialEndingReminderSent(true).trialEndingReminderSentFor(i.getArgument(1)).build()).getAccount());

        StripeBilling.Config stripeConfig = mock(StripeBilling.Config.class);
        when(stripeConfig.defaultTrialDays()).thenReturn(14L);
        when(stripeConfig.listPageSize()).thenReturn(100L);
        Application.Config configApp = mock(Application.Config.class);
        when(configApp.domain()).thenReturn("example.com");
        inject(stripeBilling, "config", stripeConfig);
        inject(stripeBilling, "configApp", configApp);
        inject(stripeBilling, "accountStore", accountStore);
        inject(stripeBilling, "notificationService", notifications);
        inject(stripeBilling, "planVerifyStore", planVerifyStore);
        java.lang.reflect.Method start = StripeBilling.class.getDeclaredMethod("serviceStart");
        start.setAccessible(true);
        start.invoke(stripeBilling);

        NoOpBilling noOpBilling = new NoOpBilling();
        inject(noOpBilling, "accountStore", accountStore);
        inject(noOpBilling, "planVerifyStore", planVerifyStore);
        inject(noOpBilling, "stripeConfig", stripeConfig);

        BillingRouter.Config routerConfig = mock(BillingRouter.Config.class);
        when(routerConfig.useStripeForNewSignups()).thenReturn(true);
        inject(router, "config", routerConfig);
        inject(router, "accountStore", accountStore);
        inject(router, "stripe", stripeBilling);
        inject(router, "noOp", noOpBilling);

        // Same outcome as the real store, see WebhookEventDedupStoreTest
        Set<String> completed = new HashSet<>();
        when(dedupStore.tryClaim(anyString()))
                .thenAnswer(i -> completed.contains(i.<String>getArgument(0)) ? Claim.ALREADY_COMPLETE : Claim.CLAIMED);
        doAnswer(i -> completed.add(i.getArgument(0))).when(dedupStore).complete(anyString());
        inject(webhook, "stripeBilling", stripeBilling);
        inject(webhook, "accountStore", accountStore);
        inject(webhook, "billing", router);
        inject(webhook, "planStore", mock(PlanStore.class));
        inject(webhook, "notificationService", notifications);
        inject(webhook, "clearFlaskCreditSync", creditSync);
        inject(webhook, "dedupStore", dedupStore);
    }

    @After
    public void cleanup() {
        stripe.close();
    }

    @Test(timeout = 30_000L)
    public void lifetimePlanSurvivesCancellationOfPreviousSubscription() throws Exception {
        addAccount("cloud-monthly2", ACTIVETRIAL, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "trialing", 1);

        router.changePlan("acct", "pro-lifetime", Optional.empty());
        assertEquals("canceled", sub.get("status").getAsString());
        assertAccount("pro-lifetime", ACTIVE);

        assertEquals(200, deliver("customer.subscription.deleted", sub));
        openBillingPage();
        assertAccount("pro-lifetime", ACTIVE);
        assertEquals("cus_1", accounts.get("acct").getStripeCustomerId());

        // Can upgrade again
        assertStatus(Response.Status.CONFLICT, () -> router.changePlan("acct", "cloud-monthly2", Optional.empty()));
        assertTrue(router.createCheckoutSession(accounts.get("acct"), Optional.of("cloud-monthly2")).startsWith("https://checkout.example/"));
        stripe.addSubscription("sub_2", "cus_1", "acct", "cloud-monthly2", "active", 2);
        stripeBilling.invalidateSnapshot("acct");
        openBillingPage();
        assertAccount("cloud-monthly2", ACTIVE);
    }

    @Test(timeout = 30_000L)
    public void lifetimePlanIsNotAppliedIfSubscriptionCannotBeCancelled() throws Exception {
        addAccount("cloud-monthly2", ACTIVE, "cus_1");
        stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "active", 1);
        stripe.failOn = "DELETE /v1/subscriptions/";

        assertThrows(ApiException.class, () -> router.changePlan("acct", "pro-lifetime", Optional.empty()));
        assertAccount("cloud-monthly2", ACTIVE);

        stripe.failOn = null;
        router.changePlan("acct", "pro-lifetime", Optional.empty());
        assertAccount("pro-lifetime", ACTIVE);
    }

    @Test(timeout = 30_000L)
    public void lifetimePlanSurvivesStaleSnapshot() throws Exception {
        addAccount("cloud-monthly2", ACTIVE, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "active", 1);
        openBillingPage();

        // Same change made by another server, this one still has the subscription cached
        sub.addProperty("status", "canceled");
        addAccount("pro-lifetime", ACTIVE, "cus_1");
        openBillingPage();
        assertAccount("pro-lifetime", ACTIVE);
        openBillingPage();
        assertAccount("pro-lifetime", ACTIVE);
    }

    @Test(timeout = 30_000L)
    public void closingLifetimeAccountCancelsLeftoverSubscription() throws Exception {
        addAccount("pro-lifetime", ACTIVE, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "active", 1);

        router.closeAccount("acct");
        assertEquals("canceled", sub.get("status").getAsString());
    }

    @Test(timeout = 30_000L)
    public void flatYearlyWithStripeCustomerStaysOnStripe() throws Exception {
        addAccount("flat-yearly", ACTIVE, "cus_1");
        stripe.addSubscription("sub_1", "cus_1", "acct", "flat-yearly", "past_due", 1);

        openBillingPage();
        assertAccount("flat-yearly", NOPAYMENTMETHOD);
    }

    @Test(timeout = 30_000L)
    public void staleEventDoesNotRevertPlan() throws Exception {
        addAccount("cloud-yearly", ACTIVE, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "active", 1);
        String stale = sub.toString();
        sub.getAsJsonObject("metadata").addProperty("clearflask_plan_id", "cloud-yearly");

        assertEquals(200, deliver("customer.subscription.updated", stale));
        assertAccount("cloud-yearly", ACTIVE);
    }

    @Test(timeout = 30_000L)
    public void endedSubscriptionStatusDependsOnHowItEnded() throws Exception {
        addAccount("cloud-monthly2", ACTIVENORENEWAL, "cus_1");
        assertEquals(NOPAYMENTMETHOD, currentStatus());
        addAccount("cloud-monthly2", BLOCKED, "cus_1");
        assertEquals(BLOCKED, currentStatus());

        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "canceled", 1);
        assertEquals(200, deliver("customer.subscription.deleted", sub));
        assertAccount("cloud-monthly2", CANCELLED);

        JsonObject overdue = stripe.addSubscription("sub_2", "cus_1", "acct", "cloud-monthly2", "canceled", 2);
        overdue.getAsJsonObject("metadata").addProperty(StripeBilling.META_OVERDUE_CANCELLED, "true");
        assertEquals(BLOCKED, currentStatus());

        stripe.addSubscription("sub_3", "cus_1", "acct", "cloud-monthly2", "active", 3);
        assertEquals(ACTIVE, currentStatus());
    }

    @Test(timeout = 30_000L)
    public void subscriptionEventBeforeCheckoutCompletedLinksAccount() throws Exception {
        addAccount("cloud-free", ACTIVE, null);
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "trialing", 1);
        stripe.addCompletedSession("cs_done", "cus_1", "sub_1", "acct");

        assertEquals(200, deliver("customer.subscription.created", sub));
        assertAccount("cloud-monthly2", ACTIVETRIAL);
        assertEquals("cus_1", accounts.get("acct").getStripeCustomerId());

        assertEquals(200, deliver("checkout.session.completed", stripe.sessions.get("cs_done")));
        assertAccount("cloud-monthly2", ACTIVETRIAL);
        assertEquals("trialing", sub.get("status").getAsString());
    }

    @Test(timeout = 30_000L)
    public void checkoutCompletedSyncsPlanAndStatus() throws Exception {
        addAccount("cloud-free", NOPAYMENTMETHOD, null);
        stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "active", 1);
        stripe.addCompletedSession("cs_done", "cus_1", "sub_1", "acct");

        assertEquals(200, deliver("checkout.session.completed", stripe.sessions.get("cs_done")));
        assertAccount("cloud-monthly2", ACTIVE);
    }

    @Test(timeout = 30_000L)
    public void failedEventIsHandledOnRedelivery() throws Exception {
        addAccount("cloud-monthly2", NOPAYMENTMETHOD, null);
        stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "active", 1);
        stripe.addCompletedSession("cs_done", "cus_1", "sub_1", "acct");
        Event event = event("checkout.session.completed", stripe.sessions.get("cs_done").toString());

        stripe.failOn = "GET /v1/checkout/sessions/";
        assertEquals(500, webhook.process(event).getStatus());
        verify(dedupStore).release(event.getId());
        verify(dedupStore, never()).complete(anyString());

        stripe.failOn = null;
        assertEquals(200, webhook.process(event).getStatus());
        assertAccount("cloud-monthly2", ACTIVE);

        int requestCount = stripe.requests.size();
        assertEquals(200, webhook.process(event).getStatus());
        assertEquals(requestCount, stripe.requests.size());
    }

    @Test(timeout = 30_000L)
    public void eventInProgressElsewhereIsNotAcknowledged() throws Exception {
        doReturn(Claim.IN_PROGRESS).when(dedupStore).tryClaim(anyString());
        assertEquals(503, deliver("customer.subscription.updated", new JsonObject()));
    }

    @Test(timeout = 30_000L)
    public void failedCreditSyncIsRetriedBeforeEmailIsSent() throws Exception {
        addAccount("cloud-monthly2", ACTIVE, "cus_1");
        Event event = event("invoice.payment_succeeded",
                "{\"id\":\"in_1\",\"object\":\"invoice\",\"customer\":\"cus_1\",\"amount_paid\":2900,\"hosted_invoice_url\":\"https://invoice.stripe.com/i/1\"}");

        doThrow(new IOException("test")).when(creditSync).process(any(), any(), anyDouble(), any());
        assertEquals(500, webhook.process(event).getStatus());
        verify(notifications, never()).onInvoicePaymentSuccess(any(), any(), any(), any(), anyBoolean());

        doNothing().when(creditSync).process(any(), any(), anyDouble(), any());
        assertEquals(200, webhook.process(event).getStatus());
        verify(notifications).onInvoicePaymentSuccess(any(), any(), eq("in_1"), eq(Optional.of("https://invoice.stripe.com/i/1")), anyBoolean());
    }

    @Test(timeout = 30_000L)
    public void invoiceIsOnlyShownToItsOwner() throws Exception {
        addAccount("cloud-monthly2", ACTIVE, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "active", 1);
        JsonObject invoice = stripe.addInvoice("in_1", sub, "paid");
        invoice.addProperty("customer", "cus_1");
        invoice.addProperty("hosted_invoice_url", "https://invoice.stripe.com/i/1");
        assertTrue(router.getInvoiceHtml("in_1", Optional.of("acct")).contains("https://invoice.stripe.com/i/1"));

        invoice.addProperty("customer", "cus_2");
        assertStatus(Response.Status.NOT_FOUND, () -> router.getInvoiceHtml("in_1", Optional.of("acct")));
    }

    @Test(timeout = 30_000L)
    public void invoiceOfZeroSendsNoPaymentEmail() throws Exception {
        addAccount("cloud-monthly2", ACTIVE, "cus_1");
        Event event = event("invoice.payment_succeeded",
                "{\"id\":\"in_1\",\"object\":\"invoice\",\"customer\":\"cus_1\",\"amount_paid\":0}");

        assertEquals(200, webhook.process(event).getStatus());
        verify(notifications, never()).onInvoicePaymentSuccess(any(), any(), any(), any(), anyBoolean());
        verify(creditSync, never()).process(any(), any(), anyDouble(), any());
    }

    @Test(timeout = 30_000L)
    public void eventOfOtherApiVersionIsHandled() throws Exception {
        addAccount("cloud-monthly2", NOPAYMENTMETHOD, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "active", 1);
        Event event = event("customer.subscription.updated", sub.toString());
        event.setApiVersion("2020-08-27");

        assertEquals(200, webhook.process(event).getStatus());
        assertAccount("cloud-monthly2", ACTIVE);
    }

    @Test(timeout = 30_000L)
    public void lapsedCustomerResubscribesOnSameCustomerWithoutTrial() throws Exception {
        addAccount("cloud-monthly2", CANCELLED, "cus_1");
        stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "canceled", 1);
        assertStatus(Response.Status.CONFLICT, () -> router.changePlan("acct", "cloud-yearly", Optional.empty()));

        String url = router.createCheckoutSession(accounts.get("acct"), Optional.empty());
        Request request = stripe.requests("POST", "/v1/checkout/sessions").get(0);
        assertEquals("cus_1", request.getParams().get("customer"));
        assertNull(request.getParams().get("customer_email"));
        assertNull(request.getParams().get("subscription_data[trial_period_days]"));

        // Same session while nothing changed, another one after the new subscription ended as well
        assertEquals(url, router.createCheckoutSession(accounts.get("acct"), Optional.empty()));
        stripe.addSubscription("sub_2", "cus_1", "acct", "cloud-monthly2", "canceled", 2);
        assertNotEquals(url, router.createCheckoutSession(accounts.get("acct"), Optional.empty()));
    }

    @Test(timeout = 30_000L)
    public void newCustomerGetsTrial() throws Exception {
        addAccount("cloud-monthly2", NOPAYMENTMETHOD, null);
        router.createCheckoutSession(accounts.get("acct"), Optional.empty());
        Request request = stripe.requests("POST", "/v1/checkout/sessions").get(0);
        assertEquals("acct@example.com", request.getParams().get("customer_email"));
        assertEquals("14", request.getParams().get("subscription_data[trial_period_days]"));
    }

    @Test(timeout = 30_000L)
    public void checkoutIsRefusedWithLiveSubscription() throws Exception {
        addAccount("cloud-monthly2", BLOCKED, "cus_1");
        stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "unpaid", 1);
        assertStatus(Response.Status.CONFLICT, () -> router.createCheckoutSession(accounts.get("acct"), Optional.empty()));
        assertTrue(stripe.requests("POST", "/v1/checkout/sessions").isEmpty());
    }

    @Test(timeout = 30_000L)
    public void secondCheckoutIsCancelled() throws Exception {
        for (String secondCustomer : new String[]{"cus_1", "cus_2"}) {
            addAccount("cloud-monthly2", ACTIVE, "cus_1");
            JsonObject first = stripe.addSubscription("first_" + secondCustomer, "cus_1", "acct", "cloud-monthly2", "active", 1);
            JsonObject second = stripe.addSubscription("second_" + secondCustomer, secondCustomer, "acct", "cloud-yearly", "active", 2);
            stripe.addCompletedSession("cs_first" + secondCustomer, "cus_1", first.get("id").getAsString(), "acct");
            stripe.addCompletedSession("cs_second" + secondCustomer, secondCustomer, second.get("id").getAsString(), "acct");

            assertEquals(200, deliver("checkout.session.completed", stripe.sessions.get("cs_first" + secondCustomer)));
            assertEquals(200, deliver("checkout.session.completed", stripe.sessions.get("cs_second" + secondCustomer)));
            assertEquals("active", first.get("status").getAsString());
            assertEquals("canceled", second.get("status").getAsString());
            assertAccount("cloud-monthly2", ACTIVE);
            stripe.subscriptions.clear();
        }
    }

    @Test(timeout = 30_000L)
    public void cancelAndResumeCanBeRepeated() throws Exception {
        addAccount("cloud-monthly2", ACTIVE, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "active", 1);
        for (int i = 0; i < 2; i++) {
            router.cancelSubscription("acct");
            assertTrue(sub.get("cancel_at_period_end").getAsBoolean());
            router.resumeSubscription("acct");
            assertFalse(sub.get("cancel_at_period_end").getAsBoolean());
        }
    }

    @Test(timeout = 30_000L)
    public void planChangeCanBeRepeated() throws Exception {
        addAccount("cloud-monthly2", ACTIVE, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "active", 1);
        for (String planId : new String[]{"cloud-yearly", "cloud-monthly2", "cloud-yearly", "cloud-yearly"}) {
            router.changePlan("acct", planId, Optional.empty());
            assertEquals(planId, sub.getAsJsonObject("metadata").get("clearflask_plan_id").getAsString());
            assertAccount(planId, ACTIVE);
        }
        assertEquals(3, stripe.requests("POST", "/v1/subscriptions/sub_1").size());
    }

    @Test(timeout = 30_000L)
    public void addingPaymentMethodAfterTrialStartsSubscription() throws Exception {
        addAccount("cloud-monthly2", NOPAYMENTMETHOD, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "paused", 1);
        stripe.addInvoice("in_trial", sub, "paid");
        stripe.setPaymentMethod("cus_1", "pm_1");

        assertEquals(200, customerUpdated("{\"invoice_settings\":{\"default_payment_method\":null}}"));
        assertEquals("active", sub.get("status").getAsString());
        assertEquals("now", stripe.requests("POST", "/v1/subscriptions/sub_1/resume").get(0).getParams().get("billing_cycle_anchor"));
        assertAccount("cloud-monthly2", ACTIVE);

        assertEquals(200, customerUpdated("{\"invoice_settings\":{\"default_payment_method\":null}}"));
        assertEquals(1, stripe.requests("POST", "/v1/subscriptions/sub_1/resume").size());
    }

    @Test(timeout = 30_000L)
    public void paymentMethodOnFileIsNotChargedWithoutCustomerAsking() throws Exception {
        addAccount("cloud-monthly2", NOPAYMENTMETHOD, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "paused", 1);
        stripe.setPaymentMethod("cus_1", "pm_1");

        openBillingPage();
        assertEquals(200, deliver("customer.subscription.updated", sub));
        assertEquals(200, customerUpdated("{\"email\":\"previous@example.com\"}"));
        assertEquals(200, customerUpdated("{\"invoice_settings\":{\"footer\":null}}"));
        // Event of a payment method that has been replaced since
        JsonObject previous = stripe.customer("cus_1").deepCopy();
        previous.getAsJsonObject("invoice_settings").addProperty("default_payment_method", "pm_0");
        assertEquals(200, customerUpdated("{\"invoice_settings\":{\"default_payment_method\":null}}", previous));
        // Asked to cancel
        sub.addProperty("cancel_at_period_end", true);
        assertEquals(200, customerUpdated("{\"invoice_settings\":{\"default_payment_method\":null}}"));
        // Moved to a plan that is not billed, but the subscription was left behind
        sub.addProperty("cancel_at_period_end", false);
        addAccount("pro-lifetime", ACTIVE, "cus_1");
        stripeBilling.startAfterPaymentMethodAdded("acct", "pm_1");

        assertEquals("paused", sub.get("status").getAsString());
        assertTrue(stripe.requests("POST", "/v1/subscriptions/").isEmpty());
    }

    @Test(timeout = 30_000L)
    public void customerResumesPausedSubscription() throws Exception {
        addAccount("cloud-monthly2", NOPAYMENTMETHOD, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "paused", 1);
        assertStatus(Response.Status.BAD_REQUEST, () -> router.resumeSubscription("acct"));
        assertFalse(stripeBilling.hasPaymentMethod("acct"));

        stripe.setPaymentMethod("cus_1", "pm_1");
        assertTrue(stripeBilling.hasPaymentMethod("acct"));
        router.resumeSubscription("acct");
        assertEquals("active", sub.get("status").getAsString());
        openBillingPage();
        assertAccount("cloud-monthly2", ACTIVE);
    }

    @Test(timeout = 30_000L)
    public void paymentMethodThatIsNotDefaultIsFoundButNotCharged() throws Exception {
        addAccount("cloud-monthly2", NOPAYMENTMETHOD, "cus_1");
        stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "paused", 1);
        stripe.attachedPaymentMethods.put("cus_1", List.of("pm_1"));
        assertTrue(stripeBilling.hasPaymentMethod("acct"));
        assertStatus(Response.Status.BAD_REQUEST, () -> router.resumeSubscription("acct"));
        assertTrue(stripe.requests("POST", "/v1/").isEmpty());

        stripe.attachedPaymentMethods.clear();
        assertFalse(stripeBilling.hasPaymentMethod("acct"));
        stripe.customer("cus_1").addProperty("default_source", "card_1");
        assertTrue(stripeBilling.hasPaymentMethod("acct"));
    }

    @Test(timeout = 30_000L)
    public void reopenedCheckoutPageOnlySetsPaymentMethodOfLiveSubscription() throws Exception {
        addAccount("cloud-monthly2", NOPAYMENTMETHOD, "cus_1");
        JsonObject previous = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "canceled", 1);
        previous.addProperty("default_payment_method", "pm_1");
        stripe.addCompletedSession("cs_done", "cus_1", "sub_1", "acct");
        JsonObject paused = stripe.addSubscription("sub_2", "cus_1", "acct", "cloud-monthly2", "paused", 2);

        stripeBilling.finalizeCheckoutSession("cs_done");
        assertTrue(stripe.requests("POST", "/v1/").isEmpty());
        assertEquals("paused", paused.get("status").getAsString());

        stripe.subscriptions.remove("sub_2");
        previous.addProperty("status", "active");
        stripeBilling.finalizeCheckoutSession("cs_done");
        assertEquals("pm_1", stripe.requests("POST", "/v1/customers/cus_1").get(0).getParams()
                .get("invoice_settings[default_payment_method]"));
    }

    @Test(timeout = 30_000L)
    public void unpaidInvoiceAfterResumeIsReported() throws Exception {
        addAccount("cloud-monthly2", NOPAYMENTMETHOD, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "paused", 1);
        stripe.setPaymentMethod("cus_1", "pm_1");
        stripe.unpaidInvoiceOnResume = "in_1";
        assertStatus(Response.Status.BAD_REQUEST, () -> router.resumeSubscription("acct"));

        router.resumeSubscription("acct");
        assertEquals("active", sub.get("status").getAsString());
        assertEquals(1, stripe.requests("POST", "/v1/subscriptions/sub_1/resume").size());
        assertEquals(1, stripe.requests("POST", "/v1/invoices/in_1/pay").size());
    }

    @Test(timeout = 30_000L)
    public void closingTrialAccountSendsNoTrialEndedEmail() throws Exception {
        when(accountStore.shouldSendTrialEndedNotification(anyString(), anyString())).thenReturn(true);
        for (boolean isClosed : new boolean[]{true, false}) {
            addAccount("cloud-monthly2", ACTIVETRIAL, "cus_1");
            JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "trialing", 1);
            if (isClosed) {
                router.closeAccount("acct");
            } else {
                sub.addProperty("status", "canceled");
            }
            assertEquals(200, deliver("customer.subscription.deleted", sub));
            assertAccount("cloud-monthly2", CANCELLED);
            verify(notifications, times(isClosed ? 0 : 1)).onTrialEnded(any(), anyBoolean());
        }
    }

    @Test(timeout = 30_000L)
    public void openInvoiceIsPaidInsteadOfCreatingAnother() throws Exception {
        for (String status : new String[]{"paused", "incomplete"}) {
            addAccount("selfhost-monthly2", NOPAYMENTMETHOD, "cus_1");
            stripe.setPaymentMethod("cus_1", "pm_1");
            JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "selfhost-monthly2", status, 1);
            JsonObject invoice = stripe.addInvoice("in_1", sub, "open");
            router.resumeSubscription("acct");
            assertEquals("paid", invoice.get("status").getAsString());
            assertEquals("active", sub.get("status").getAsString());
        }
        assertTrue(stripe.requests("POST", "/v1/subscriptions/sub_1/resume").isEmpty());
    }

    @Test(timeout = 30_000L)
    public void declinedPaymentMethodIsNotRetried() throws Exception {
        addAccount("cloud-monthly2", NOPAYMENTMETHOD, "cus_1");
        stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "paused", 1);
        stripe.setPaymentMethod("cus_1", "pm_1");
        stripe.failOn = "POST /v1/subscriptions/sub_1/resume";
        assertEquals(500, customerUpdated("{\"invoice_settings\":{\"default_payment_method\":null}}"));

        stripe.failStatus = 402;
        stripe.failWith = "{\"error\":{\"type\":\"card_error\",\"code\":\"card_declined\",\"message\":\"declined\"}}";
        assertStatus(Response.Status.BAD_REQUEST, () -> router.resumeSubscription("acct"));
        assertEquals(200, customerUpdated("{\"invoice_settings\":{\"default_payment_method\":null}}"));
        assertAccount("cloud-monthly2", NOPAYMENTMETHOD);
    }

    @Test(timeout = 30_000L)
    public void accountCannotBeClosedWhileSubscriptionCannotBeCancelled() throws Exception {
        addAccount("cloud-monthly2", ACTIVE, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "active", 1);
        for (String failOn : new String[]{"DELETE /v1/subscriptions/", "GET /v1/subscriptions"}) {
            stripe.failOn = failOn;
            assertThrows(ApiException.class, () -> router.closeAccount("acct"));
        }

        stripe.failWith = "{\"error\":{\"type\":\"invalid_request_error\",\"code\":\"resource_missing\",\"message\":\"No such customer\"}}";
        router.closeAccount("acct");

        stripe.failOn = null;
        router.closeAccount("acct");
        assertEquals("canceled", sub.get("status").getAsString());
    }

    @Test(timeout = 30_000L)
    public void customerBalanceIsCreditIfNegative() throws Exception {
        addAccount("cloud-monthly2", ACTIVE, "cus_1");
        assertBalance("0", "0");
        router.creditAdjustment("acct", 450L, "credit");
        assertBalance("0", "450");
        router.creditAdjustment("acct", -600L, "charge");
        assertBalance("150", "0");
    }

    @Test(timeout = 30_000L)
    public void trialEndingReminderIsOnlySentOnceAndToTrials() throws Exception {
        addAccount("cloud-monthly2", ACTIVETRIAL, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "trialing", 1);
        sub.addProperty("trial_end", 1893456000L);

        sub.addProperty("cancel_at_period_end", true);
        assertEquals(200, deliver("customer.subscription.trial_will_end", sub));
        sub.addProperty("cancel_at_period_end", false);
        sub.getAsJsonObject("metadata").addProperty(StripeBilling.META_MIGRATED_FROM_KILLBILL, "true");
        assertEquals(200, deliver("customer.subscription.trial_will_end", sub));
        sub.getAsJsonObject("metadata").remove(StripeBilling.META_MIGRATED_FROM_KILLBILL);
        addAccount("cloud-monthly2", ACTIVE, "cus_1");
        assertEquals(200, deliver("customer.subscription.trial_will_end", sub));
        verify(notifications, never()).onTrialEnding(any(), any());

        addAccount("cloud-monthly2", ACTIVETRIAL, "cus_1");
        assertEquals(200, deliver("customer.subscription.trial_will_end", sub));
        assertEquals(200, deliver("customer.subscription.trial_will_end", sub));
        verify(notifications).onTrialEnding(any(), eq(Instant.ofEpochSecond(1893456000L)));
    }

    @Test(timeout = 30_000L)
    public void anotherTrialIsRemindedOf() throws Exception {
        addAccount("cloud-monthly2", ACTIVETRIAL, "cus_1");
        Instant end = Instant.now().plus(Duration.ofDays(3)).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "trialing", 1);
        sub.addProperty("trial_end", end.getEpochSecond());
        assertEquals(Optional.of(end), router.getTrialEnd("acct"));

        // Sent before the end of the trial was stored with it
        accounts.computeIfPresent("acct", (id, a) -> a.toBuilder().trialEndingReminderSent(true)
                .created(end.minus(Duration.ofDays(14))).build());
        assertEquals(200, deliver("customer.subscription.trial_will_end", sub));
        verify(notifications, never()).onTrialEnding(any(), any());
        accounts.computeIfPresent("acct", (id, a) -> a.toBuilder().created(end.minus(Duration.ofDays(28))).build());
        assertEquals(200, deliver("customer.subscription.trial_will_end", sub));
        assertEquals(200, deliver("customer.subscription.trial_will_end", sub));
        verify(notifications).onTrialEnding(any(), eq(end));

        Instant nextEnd = end.plus(Duration.ofDays(14));
        sub.addProperty("trial_end", nextEnd.getEpochSecond());
        assertEquals(200, deliver("customer.subscription.trial_will_end", sub));
        verify(notifications).onTrialEnding(any(), eq(nextEnd));
    }

    @Test(timeout = 30_000L)
    public void checkoutReplacesTrialCreatedWhileItWasOpen() throws Exception {
        checkoutAfterRetriedSignup(false);
    }

    @Test(timeout = 30_000L)
    public void checkoutDoesNotReplaceTrialWithPaymentMethod() throws Exception {
        checkoutAfterRetriedSignup(true);
    }

    private void checkoutAfterRetriedSignup(boolean hasPaymentMethod) throws Exception {
        signedUp(Duration.ofDays(1));
        assertTrue(stripeBilling.retrySignup(accounts.get("acct")));
        String retriedCustomer = accounts.get("acct").getStripeCustomerId();
        JsonObject retried = stripe.subscriptions.values().iterator().next();
        if (hasPaymentMethod) {
            stripe.attachedPaymentMethods.put(retriedCustomer, List.of("pm_1"));
        }
        JsonObject bought = stripe.addSubscription("sub_bought", "cus_bought", "acct", "cloud-yearly", "trialing", 9);
        bought.addProperty("default_payment_method", "pm_bought");
        stripe.addCompletedSession("cs_done", "cus_bought", "sub_bought", "acct");

        assertEquals(200, deliver("customer.subscription.created", bought));
        assertEquals(200, deliver("checkout.session.completed", stripe.sessions.get("cs_done")));
        assertEquals(200, deliver("customer.subscription.deleted", hasPaymentMethod ? bought : retried));
        stripeBilling.finalizeCheckoutSession("cs_done");
        assertEquals(hasPaymentMethod ? retriedCustomer : "cus_bought", accounts.get("acct").getStripeCustomerId());
        assertEquals(hasPaymentMethod ? "trialing" : "canceled", retried.get("status").getAsString());
        assertEquals(hasPaymentMethod ? "canceled" : "trialing", bought.get("status").getAsString());
        assertEquals(hasPaymentMethod ? 0 : 1, stripe.requests("POST", "/v1/customers/cus_bought").size());
        assertAccount(hasPaymentMethod ? "cloud-monthly2" : "cloud-yearly", ACTIVETRIAL);
    }

    @Test(timeout = 30_000L)
    public void retriedSignupKeepsCustomerLinkedMeanwhile() throws Exception {
        signedUp(Duration.ofDays(1));
        doAnswer(i -> {
            accounts.computeIfPresent("acct", (id, a) -> a.toBuilder().stripeCustomerId("cus_bought").build());
            return Optional.empty();
        }).when(accountStore).linkStripeCustomer(anyString(), anyString());
        assertStatus(Response.Status.CONFLICT, () -> stripeBilling.retrySignup(accounts.get("acct")));
        assertEquals("cus_bought", accounts.get("acct").getStripeCustomerId());
        assertTrue(stripe.subscriptions.isEmpty());
    }

    @Test(timeout = 30_000L)
    public void signupWithoutSubscriptionLacksPaymentMethodAfterTrial() throws Exception {
        signedUp(Duration.ofDays(1));
        stripe.prices.clear();
        assertFalse(stripeBilling.retrySignup(accounts.get("acct")));
        assertNotNull(accounts.get("acct").getStripeCustomerId());
        accounts.computeIfPresent("acct", (id, a) -> a.toBuilder().created(Instant.now().minus(Duration.ofDays(15))).build());
        openBillingPage();
        assertAccount("cloud-monthly2", NOPAYMENTMETHOD);
    }

    @Test(timeout = 30_000L)
    public void trialEndedEmailAnnouncesBillingOnlyIfItStarts() throws Exception {
        when(accountStore.shouldSendTrialEndedNotification(anyString(), anyString())).thenReturn(true);
        stripe.setPaymentMethod("cus_1", "pm_1");
        addAccount("cloud-monthly2", ACTIVETRIAL, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "canceled", 1);
        assertEquals(200, deliver("customer.subscription.deleted", sub));
        verify(notifications).onTrialEnded(any(), eq(false));

        addAccount("cloud-monthly2", ACTIVETRIAL, "cus_1");
        sub.addProperty("status", "active");
        assertEquals(200, deliver("customer.subscription.updated", sub));
        verify(notifications).onTrialEnded(any(), eq(true));
    }

    @Test(timeout = 30_000L)
    public void failedPaymentReportsConfirmationAndCents() throws Exception {
        addAccount("cloud-monthly2", ACTIVE, "cus_1");
        String invoice = "{\"id\":\"in_1\",\"object\":\"invoice\",\"customer\":\"cus_1\",\"status\":\"open\",\"amount_due\":999,"
                + "\"payment_intent\":\"pi_1\",\"hosted_invoice_url\":\"https://invoice.example/in_1\"}";
        stripe.paymentIntentStatuses.put("pi_1", "requires_action");
        assertEquals(200, webhook.process(event("invoice.payment_failed", invoice)).getStatus());
        verify(notifications).onPaymentFailed("acct", "acct@example.com", 9.99, true, true, Optional.of("https://invoice.example/in_1"));

        stripe.setPaymentMethod("cus_1", "pm_1");
        stripe.paymentIntentStatuses.put("pi_1", "requires_payment_method");
        assertEquals(200, webhook.process(event("invoice.payment_failed", invoice)).getStatus());
        stripe.failOn = "GET /v1/payment_intents/";
        assertEquals(200, webhook.process(event("invoice.payment_failed", invoice)).getStatus());
        verify(notifications, times(2)).onPaymentFailed("acct", "acct@example.com", 9.99, false, true, Optional.of("https://invoice.example/in_1"));
    }

    @Test(timeout = 30_000L)
    public void trialContinuesUntilFailedSignupIsRetried() throws Exception {
        signedUp(Duration.ofDays(1));
        stripe.failOn = "POST /v1/customers";
        assertThrows(StripeException.class, () -> stripeBilling.retrySignup(accounts.get("acct")));
        openBillingPage();
        assertAccount("cloud-monthly2", ACTIVETRIAL);

        // Customer was created, but not its subscription
        accounts.computeIfPresent("acct", (id, a) -> a.toBuilder().stripeCustomerId("cus_1").build());
        stripe.failOn = null;
        openBillingPage();
        assertAccount("cloud-monthly2", ACTIVETRIAL);

        assertTrue(stripeBilling.retrySignup(accounts.get("acct")));
        assertEquals("14", stripe.requests("POST", "/v1/subscriptions").get(0).getParams().get("trial_period_days"));
        assertFalse(stripeBilling.retrySignup(accounts.get("acct")));
        openBillingPage();
        assertAccount("cloud-monthly2", ACTIVETRIAL);
        assertEquals(1, stripe.subscriptions.size());
    }

    @Test(timeout = 30_000L)
    public void onlyRecentSignupsAreRetried() throws Exception {
        signedUp(Duration.ofMinutes(1));
        assertFalse(stripeBilling.retrySignup(accounts.get("acct")));
        signedUp(Duration.ofDays(15));
        assertFalse(stripeBilling.retrySignup(accounts.get("acct")));
        openBillingPage();
        assertAccount("cloud-monthly2", NOPAYMENTMETHOD);

        signedUp(Duration.ofDays(1));
        accounts.computeIfPresent("acct", (id, a) -> a.toBuilder().stripeCustomerId("cus_1").build());
        stripe.setPaymentMethod("cus_1", "pm_1");
        assertFalse(stripeBilling.retrySignup(accounts.get("acct")));
        assertTrue(stripe.requests("POST", "/v1/").isEmpty());
    }

    private void signedUp(Duration ago) {
        addAccount("cloud-monthly2", ACTIVETRIAL, null);
        accounts.computeIfPresent("acct", (id, a) -> a.toBuilder().created(Instant.now().minus(ago)).build());
    }

    @Test(timeout = 30_000L)
    public void failedOverdueCancellationIsReportedAndForgottenOnRecovery() throws Exception {
        addAccount("cloud-monthly2", NOPAYMENTMETHOD, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "paused", 1);
        stripe.failOn = "DELETE /v1/subscriptions/";
        assertThrows(ApiException.class, () -> stripeBilling.cancelForOverdue(accounts.get("acct")));
        assertEquals(200, deliver("customer.subscription.updated", sub));
        assertTrue(sub.getAsJsonObject("metadata").has(StripeBilling.META_OVERDUE_CANCELLED));
        assertAccount("cloud-monthly2", NOPAYMENTMETHOD);

        stripe.failOn = null;
        sub.addProperty("status", "active");
        assertEquals(200, deliver("customer.subscription.updated", sub));
        assertFalse(sub.getAsJsonObject("metadata").has(StripeBilling.META_OVERDUE_CANCELLED));
        sub.addProperty("status", "canceled");
        assertEquals(200, deliver("customer.subscription.deleted", sub));
        assertAccount("cloud-monthly2", CANCELLED);
    }

    @Test(timeout = 30_000L)
    public void planWithoutBillingRecoversFromStoredTrialAndLimit() throws Exception {
        for (String planId : new String[]{"lifetime-lifetime", "lifetime2-lifetime"}) {
            assertTrue(PlanStore.PLANS_WITHOUT_TRIAL.contains(planId));
            addAccount(planId, ACTIVETRIAL, null);
            openBillingPage();
            assertAccount(planId, ACTIVE);

            addAccount("cloud-monthly2", ACTIVETRIAL, null);
            router.changePlan("acct", planId, Optional.empty());
            assertAccount(planId, ACTIVE);
        }

        when(planVerifyStore.isAccountExceedsPostLimit("cloud-free", "acct")).thenReturn(true);
        addAccount("cloud-free", LIMITED, null);
        openBillingPage();
        assertAccount("cloud-free", LIMITED);
        when(planVerifyStore.isAccountExceedsPostLimit("cloud-free", "acct")).thenReturn(false);
        openBillingPage();
        assertAccount("cloud-free", ACTIVE);
    }

    private void assertBalance(String owed, String credit) {
        assertEquals(0, new BigDecimal(owed).compareTo(router.getAccount("acct").getAccountBalance()));
        assertEquals(0, new BigDecimal(credit).compareTo(router.getAccount("acct").getAccountCBA()));
    }

    @Test(timeout = 30_000L)
    public void unsignedBodyIsNotParsed() throws Exception {
        ServiceSecretStore secrets = mock(ServiceSecretStore.class);
        when(secrets.get(anyString())).thenReturn(Optional.empty(), Optional.of("whsec_test"));
        inject(stripeBilling, "serviceSecretStore", secrets);
        StripeBilling.Config config = mock(StripeBilling.Config.class);
        when(config.webhookToleranceSeconds()).thenReturn(300L);
        inject(webhook, "stripeConfig", config);

        assertEquals(400, post("{}", null));
        assertEquals(503, post("{}", "x"));
        for (String signature : new String[]{"x", "t=x", "t", "t=1,v1", "t=" + Instant.now().getEpochSecond() + ",v1=00"}) {
            assertEquals(signature, 401, post("{\"" + "a".repeat(10_000) + "\":", signature));
        }

        addAccount("cloud-monthly2", NOPAYMENTMETHOD, "cus_1");
        JsonObject sub = stripe.addSubscription("sub_1", "cus_1", "acct", "cloud-monthly2", "active", 1);
        String body = "{\"id\":\"evt_signed\",\"object\":\"event\",\"type\":\"customer.subscription.updated\",\"api_version\":\""
                + Stripe.API_VERSION + "\",\"data\":{\"object\":" + sub + "}}";
        long now = Instant.now().getEpochSecond();
        assertEquals(200, post(body, "t=" + now + ",v1=" + Webhook.Util.computeHmacSha256("whsec_test", now + "." + body)));
        assertAccount("cloud-monthly2", ACTIVE);
    }

    private int post(String body, String signature) throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getHeader("Stripe-Signature")).thenReturn(signature);
        ByteArrayInputStream in = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
        when(request.getInputStream()).thenReturn(new ServletInputStream() {
            @Override
            public int read() {
                return in.read();
            }

            @Override
            public boolean isFinished() {
                return in.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener listener) {
            }
        });
        return webhook.webhook(request).getStatus();
    }

    private int customerUpdated(String previousAttributes) {
        return customerUpdated(previousAttributes, stripe.customer("cus_1"));
    }

    private int customerUpdated(String previousAttributes, JsonObject customer) {
        return webhook.process(ApiResource.GSON.fromJson("{\"id\":\"evt_" + (++eventCount)
                + "\",\"object\":\"event\",\"type\":\"customer.updated\",\"api_version\":\"" + Stripe.API_VERSION
                + "\",\"data\":{\"object\":" + customer + ",\"previous_attributes\":" + previousAttributes + "}}", Event.class)).getStatus();
    }

    private void openBillingPage() {
        router.syncActions("acct");
        router.updateAndGetEntitlementStatus(accounts.get("acct").getStatus(),
                router.getAccount("acct"), router.getSubscription("acct"), "test");
    }

    private SubscriptionStatus currentStatus() {
        stripeBilling.invalidateSnapshot("acct");
        return router.getEntitlementStatus(router.getAccount("acct"), router.getSubscription("acct"));
    }

    private int deliver(String type, Object object) {
        return webhook.process(event(type, object.toString())).getStatus();
    }

    private Event event(String type, String object) {
        return ApiResource.GSON.fromJson("{\"id\":\"evt_" + (++eventCount) + "\",\"object\":\"event\",\"type\":\"" + type
                + "\",\"api_version\":\"" + Stripe.API_VERSION + "\",\"data\":{\"object\":" + object + "}}", Event.class);
    }

    private void addAccount(String planId, SubscriptionStatus status, String customerId) {
        accounts.put("acct", new Account("acct", "acct@example.com", status, null, planId, Instant.now(), "name", null,
                ImmutableSet.of(), ImmutableSet.of(), null, ImmutableMap.of(), ImmutableMap.of(), null,
                ImmutableSet.of(), null, null, customerId, Instant.now(), null));
    }

    private AccountAndIndexingFuture update(String accountId, UnaryOperator<Account> updater) {
        return new AccountAndIndexingFuture(accounts.compute(accountId, (id, a) -> updater.apply(a)), Futures.immediateFuture(null));
    }

    private void assertAccount(String planId, SubscriptionStatus status) {
        assertEquals(planId, accounts.get("acct").getPlanid());
        assertEquals(status, accounts.get("acct").getStatus());
    }

    private static void assertStatus(Response.Status status, org.junit.function.ThrowingRunnable runnable) {
        assertEquals(status, assertThrows(ApiException.class, runnable).getStatus());
    }

    private static void inject(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
