// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.inject.AbstractModule;
import com.google.inject.Module;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.name.Names;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.billing.PlanStore;
import com.smotana.clearflask.billing.StripeBilling;
import com.smotana.clearflask.core.ClearFlaskCreditSync;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.WebhookEventDedupStore;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.stripe.Stripe;
import com.stripe.exception.EventDataObjectDeserializationException;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.exception.StripeException;
import com.stripe.model.Customer;
import com.stripe.model.Event;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.PaymentIntent;
import com.stripe.model.StripeObject;
import com.stripe.model.checkout.Session;
import com.stripe.net.Webhook;
import lombok.extern.slf4j.Slf4j;

import javax.inject.Inject;
import javax.inject.Singleton;
import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.Consumes;
import javax.ws.rs.POST;
import javax.ws.rs.Path;
import javax.ws.rs.Produces;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * Stripe webhook receiver. Verifies signatures via {@link Webhook.Signature#verifyHeader}.
 *
 * <p>Dedup on {@code event.id} via {@link WebhookEventDedupStore}. If handling fails, a non-2xx response
 * makes Stripe deliver the event again, so handlers must tolerate being re-run after a failure.
 *
 * <p>Events handled:
 * <ul>
 *   <li>{@code checkout.session.completed} - finalize stripeCustomerId on local Account.
 *   <li>{@code customer.updated} - start a subscription waiting for the payment method that was just added.
 *   <li>{@code customer.subscription.*} - sync local account.planid and account.status.
 *   <li>{@code customer.subscription.trial_will_end} - trigger trial-ending email.
 *   <li>{@code invoice.payment_succeeded} - emit success notification + credit sync.
 *   <li>{@code invoice.payment_failed} - emit payment-failed notification.
 *   <li>{@code entitlements.active_entitlement_summary.updated} - logged only;
 *       EntitlementChecker cache invalidation will happen here once that lands.
 * </ul>
 */
@Slf4j
@Singleton
@Path(Application.RESOURCE_VERSION)
public class StripeWebhookResource {

    public static final String WEBHOOK_PATH = "/webhook/stripe";

    @Inject
    private StripeBilling.Config stripeConfig;
    @Inject
    private StripeBilling stripeBilling;
    @Inject
    private AccountStore accountStore;
    @Inject
    private Billing billing;
    @Inject
    private PlanStore planStore;
    @Inject
    private NotificationService notificationService;
    @Inject
    private ClearFlaskCreditSync clearFlaskCreditSync;
    @Inject
    private WebhookEventDedupStore dedupStore;

    @POST
    @Path(WEBHOOK_PATH)
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    // No @Limit: Stripe's webhook delivery IP cannot solve CAPTCHA challenges, and event
    // bursts (dunning runs, mass plan migrations) routinely exceed any per-endpoint cap.
    // Authenticity is enforced by the HMAC signature check on every request below.
    public Response webhook(@Context HttpServletRequest req) throws IOException {
        String body = readBody(req);
        String signature = req.getHeader("Stripe-Signature");
        if (signature == null) {
            if (LogUtil.rateLimitAllowLog("stripe-webhook-no-signature")) {
                log.info("Stripe webhook missing Stripe-Signature header");
            }
            return Response.status(Response.Status.BAD_REQUEST).build();
        }
        String secret;
        try {
            secret = stripeBilling.webhookSecret();
        } catch (ApiException ex) {
            if (LogUtil.rateLimitAllowLog("stripe-webhook-no-secret")) {
                log.warn("Stripe webhook cannot be verified", ex);
            }
            return Response.status(ex.getStatus()).build();
        }
        Event event;
        try {
            // Webhook#constructEvent parses the body first, which until verified can be sent by anyone
            Webhook.Signature.verifyHeader(body, signature, secret, stripeConfig.webhookToleranceSeconds());
            event = Webhook.constructEvent(body, signature, secret, stripeConfig.webhookToleranceSeconds());
        } catch (SignatureVerificationException | NumberFormatException | IndexOutOfBoundsException ex) {
            // Runtime exceptions are caused by a malformed header
            if (LogUtil.rateLimitAllowLog("stripe-webhook-bad-signature")) {
                log.warn("Stripe webhook signature verification failed", ex);
            }
            return Response.status(Response.Status.UNAUTHORIZED).build();
        }
        return process(event);
    }

    @VisibleForTesting
    Response process(Event event) {
        // Atomic claim BEFORE processing so concurrent deliveries from Stripe (or fan-out
        // from a load-balanced multi-instance deployment) never run the handler twice.
        switch (dedupStore.tryClaim(event.getId())) {
            case ALREADY_COMPLETE:
                log.debug("Stripe webhook: event {} already processed, skipping", event.getId());
                return Response.ok().build();
            case IN_PROGRESS:
                // Not a success yet: Stripe has to deliver it again in case the other handler fails
                return Response.status(Response.Status.SERVICE_UNAVAILABLE).build();
            default:
                break;
        }
        try {
            handle(event);
        } catch (Exception ex) {
            log.warn("Stripe webhook handler failed for event {} type {}",
                    event.getId(), event.getType(), ex);
            try {
                dedupStore.release(event.getId());
            } catch (Exception ex2) {
                log.warn("Stripe webhook: failed to release event {}, will be retried after its lease ends",
                        event.getId(), ex2);
            }
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR).build();
        }
        try {
            dedupStore.complete(event.getId());
        } catch (Exception ex) {
            log.warn("Stripe webhook: failed to mark event {} complete", event.getId(), ex);
        }
        return Response.ok().build();
    }

    private void handle(Event event) {
        String type = event.getType();
        if (type == null) return;
        switch (type) {
            case "checkout.session.completed":
                onCheckoutSessionCompleted(event);
                return;
            case "customer.updated":
                onCustomerUpdated(event);
                return;
            case "customer.subscription.created":
            case "customer.subscription.updated":
            case "customer.subscription.deleted":
                onSubscriptionChanged(event);
                return;
            case "customer.subscription.trial_will_end":
                onTrialWillEnd(event);
                return;
            case "invoice.payment_succeeded":
                onInvoicePaymentSucceeded(event);
                return;
            case "invoice.payment_failed":
                onInvoicePaymentFailed(event);
                return;
            case "entitlements.active_entitlement_summary.updated":
                // EntitlementChecker cache invalidation will hook in here.
                log.debug("Stripe webhook: entitlements summary updated for event {}", event.getId());
                return;
            default:
                log.debug("Stripe webhook: ignoring event type {}", type);
        }
    }

    private void onCheckoutSessionCompleted(Event event) {
        Session session = (Session) deserialize(event);
        stripeBilling.finalizeCheckoutSession(session.getId());
        // The subscription events may have arrived before the account was linked
        stripeBilling.findOrLinkAccount(session.getCustomer(), session.getMetadata(), false)
                .ifPresent(account -> syncAccount(account.getAccountId(), event.getType()));
    }

    private void onCustomerUpdated(Event event) {
        // Any other change must not charge a payment method that was already there
        Map<String, Object> previous = event.getData().getPreviousAttributes();
        Object previousInvoiceSettings = previous == null ? null : previous.get("invoice_settings");
        if (!(previousInvoiceSettings instanceof Map)
                || !((Map<?, ?>) previousInvoiceSettings).containsKey("default_payment_method")) {
            return;
        }
        Customer customer = (Customer) deserialize(event);
        String paymentMethodId = customer.getInvoiceSettings() == null
                ? null : customer.getInvoiceSettings().getDefaultPaymentMethod();
        AccountStore.Account account = accountStore.getAccountByStripeCustomerId(customer.getId()).orElse(null);
        if (account == null || Strings.isNullOrEmpty(paymentMethodId)) {
            return;
        }
        try {
            stripeBilling.startAfterPaymentMethodAdded(account.getAccountId(), paymentMethodId);
        } catch (ApiException ex) {
            if (ex.getStatus().getFamily() != Response.Status.Family.CLIENT_ERROR) {
                throw ex;
            }
            // Declined, the customer has to act
            log.info("Stripe webhook: could not start subscription of account {}: {}", account.getAccountId(), ex.getMessage());
        }
        syncAccount(account.getAccountId(), event.getType());
    }

    private void onSubscriptionChanged(Event event) {
        com.stripe.model.Subscription sub = (com.stripe.model.Subscription) deserialize(event);
        AccountStore.Account account = stripeBilling.findOrLinkAccount(
                sub.getCustomer(), sub.getMetadata(), !StripeBilling.isEnded(sub)).orElse(null);
        if (account == null) {
            log.warn("Stripe webhook: no local account for customer {} on event {}",
                    sub.getCustomer(), event.getType());
            return;
        }
        syncAccount(account.getAccountId(), event.getType());
    }

    /**
     * Sync plan and status from the current state in Stripe. The event payload is not used since events
     * can be delivered late and out of order.
     */
    private void syncAccount(String accountId, String eventType) {
        // The webhook means Stripe state just changed -- drop the per-account snapshot
        // cache so the calls below read fresh from Stripe rather than returning the
        // 5s-stale snapshot.
        stripeBilling.invalidateSnapshot(accountId);
        stripeBilling.syncPlan(accountId);
        AccountStore.Account account = accountStore.getAccount(accountId, false)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Account not found"));
        billing.updateAndGetEntitlementStatus(
                account.getStatus(),
                billing.getAccount(accountId),
                billing.getSubscription(accountId),
                "Stripe webhook " + eventType);
    }

    private void onTrialWillEnd(Event event) {
        com.stripe.model.Subscription sub = (com.stripe.model.Subscription) deserialize(event);
        if (sub.getTrialEnd() == null) return;
        AccountStore.Account account = stripeBilling.findOrLinkAccount(
                sub.getCustomer(), sub.getMetadata(), !StripeBilling.isEnded(sub)).orElse(null);
        if (account == null) return;
        Instant trialEnd = Instant.ofEpochSecond(sub.getTrialEnd());
        account = accountStore.getAccount(account.getAccountId(), false).orElse(null);
        // Subscriptions migrated from KillBill are paid for until the end of what Stripe considers a trial, so
        // their account is not in a trial. TrialEndingReminderService sends the same reminder.
        if (account == null
                || !SubscriptionStatus.ACTIVETRIAL.equals(account.getStatus())
                || Boolean.TRUE.equals(sub.getCancelAtPeriodEnd())
                || account.isRemindedOfTrialEnd(trialEnd)
                || StripeBilling.isMigratedFromKillBill(sub)) {
            return;
        }
        account = accountStore.setTrialReminderSent(account.getAccountId(), trialEnd);
        notificationService.onTrialEnding(account, trialEnd);
    }

    private void onInvoicePaymentSucceeded(Event event) {
        com.stripe.model.Invoice invoice = (com.stripe.model.Invoice) deserialize(event);
        AccountStore.Account account = lookupAccount(invoice, true).orElse(null);
        if (account == null) return;
        if (invoice.getAmountPaid() == null || invoice.getAmountPaid() <= 0) {
            // Starting a trial produces an invoice of zero, nothing was received
            return;
        }

        String planName = invoice.getMetadata() == null
                ? null
                : invoice.getMetadata().get(StripeBilling.META_CLEARFLASK_PLAN_ID);
        if (planName == null) planName = account.getPlanid();
        String summary = "Credit for " + planStore.prettifyPlanName(planName) + " plan";
        // Before the email, so that a retry after a failure here doesn't send the email twice
        try {
            double amount = invoice.getAmountPaid() / 100.0;
            clearFlaskCreditSync.process(invoice.getId(), account, amount, summary);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        } catch (ApiException ex) {
            if (ex.getStatus().getFamily() == Response.Status.Family.SERVER_ERROR
                    || ex.getStatus() == Response.Status.TOO_MANY_REQUESTS) {
                throw ex;
            }
            // Retrying doesn't fix a rejected request, don't hold back the email
            log.error("Stripe webhook: clearFlaskCreditSync rejected for invoice {}", invoice.getId(), ex);
        }

        Optional<Billing.PaymentMethodDetails> pmOpt = billing.getDefaultPaymentMethodDetails(account.getAccountId());
        boolean isCardExpiringSoon = pmOpt
                .map(pm -> isCardExpiringSoon(pm.getCardExpiryYear(), pm.getCardExpiryMonth(), 30))
                .orElse(false);
        notificationService.onInvoicePaymentSuccess(
                account.getAccountId(),
                account.getEmail(),
                invoice.getId(),
                Optional.ofNullable(Strings.emptyToNull(invoice.getHostedInvoiceUrl())),
                isCardExpiringSoon);
    }

    private void onInvoicePaymentFailed(Event event) {
        com.stripe.model.Invoice invoice = (com.stripe.model.Invoice) deserialize(event);
        AccountStore.Account account = lookupAccount(invoice, false).orElse(null);
        if (account == null) return;
        double amount = invoice.getAmountDue() == null ? 0d : invoice.getAmountDue() / 100.0;
        boolean hasPaymentMethod = billing.getDefaultPaymentMethodDetails(account.getAccountId()).isPresent();
        boolean requiresAction = isConfirmationRequired(invoice);
        notificationService.onPaymentFailed(
                account.getAccountId(),
                account.getEmail(),
                amount,
                requiresAction,
                // There is one to confirm, even if it is only set on the subscription
                hasPaymentMethod || requiresAction,
                Optional.ofNullable(Strings.emptyToNull(invoice.getHostedInvoiceUrl())));
    }

    /** Whether the bank asked the customer to confirm the payment, e.g. with 3D Secure. */
    private boolean isConfirmationRequired(com.stripe.model.Invoice invoice) {
        if (Strings.isNullOrEmpty(invoice.getPaymentIntent())) {
            return false;
        }
        try {
            return "requires_action".equals(PaymentIntent.retrieve(invoice.getPaymentIntent()).getStatus());
        } catch (StripeException ex) {
            log.warn("Stripe webhook: failed to look up why payment of invoice {} failed", invoice.getId(), ex);
            return false;
        }
    }

    private StripeObject deserialize(Event event) {
        EventDataObjectDeserializer d = event.getDataObjectDeserializer();
        Optional<StripeObject> objectOpt = d.getObject();
        if (objectOpt.isPresent()) {
            return objectOpt.get();
        }
        // Empty if the endpoint uses another API version than the SDK
        log.debug("Stripe webhook: event {} has API version {}, SDK expects {}",
                event.getId(), event.getApiVersion(), Stripe.API_VERSION);
        try {
            return d.deserializeUnsafe();
        } catch (EventDataObjectDeserializationException ex) {
            throw new IllegalStateException("Cannot deserialize Stripe event " + event.getId(), ex);
        }
    }

    private Optional<AccountStore.Account> lookupAccount(com.stripe.model.Invoice invoice, boolean allowLink) {
        return stripeBilling.findOrLinkAccount(
                invoice.getCustomer(),
                invoice.getSubscriptionDetails() == null ? null : invoice.getSubscriptionDetails().getMetadata(),
                allowLink);
    }

    private static boolean isCardExpiringSoon(Optional<Long> yearOpt, Optional<Long> monthOpt, int withinDays) {
        if (yearOpt.isEmpty() || monthOpt.isEmpty()) return false;
        java.time.YearMonth expiry = java.time.YearMonth.of(yearOpt.get().intValue(), monthOpt.get().intValue());
        return expiry.atEndOfMonth().isBefore(java.time.LocalDate.now().plusDays(withinDays));
    }

    private static String readBody(HttpServletRequest req) throws IOException {
        // Read the raw bytes of the request body. We MUST NOT use req.getReader() +
        // readLine() here -- it strips line terminators, and Stripe's HMAC is computed
        // over the exact bytes of the payload. Stripe sends compact single-line JSON;
        // appending a synthetic '\n' would corrupt the signed payload, and
        // Webhook.Signature.verifyHeader would reject every event with SignatureVerificationException.
        try (InputStream in = req.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(StripeWebhookResource.class);
                Multibinder.newSetBinder(binder(), Object.class, Names.named(Application.RESOURCE_NAME)).addBinding()
                        .to(StripeWebhookResource.class);
            }
        };
    }
}
