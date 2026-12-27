// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.billing;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.ListeningScheduledExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.AccountSearchSuperAdmin;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.util.Extern;
import com.stripe.exception.StripeException;
import com.stripe.model.Subscription;
import com.stripe.param.SubscriptionListParams;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Daily safety-net job that reconciles {@code account.status} against the live Stripe
 * {@code Subscription.status} for every Stripe-billed account. Catches drift caused by
 * missed webhooks.
 *
 * <p>Webhooks are the primary status push; live reads on the billing page are the secondary
 * check. This job is the third layer — runs once a day, lists active Stripe subscriptions,
 * and updates DynamoDB if it disagrees with Stripe. Also creates the subscription of recent signups for
 * which that failed.
 */
@Slf4j
@Singleton
public class StripeSyncService extends ManagedService {

    public interface Config {
        /**
         * Default false so a fresh KillBill-primary deploy makes zero Stripe API calls.
         * Operator flips to true alongside {@code BillingRouter.useStripeForNewSignups} or
         * just before migrating an existing paying customer. Without this, the daily
         * reconcile would list all Stripe subs every 24h (harmless but wasted calls when
         * no account has stripeCustomerId yet).
         */
        @DefaultValue("false")
        boolean enabled();

        @DefaultValue("PT24H")
        Duration runEvery();

        @DefaultValue("PT5M")
        Duration startupDelay();

        @DefaultValue("100")
        long pageSize();
    }

    @Inject
    private Config config;
    @Inject
    private Billing billing;
    @Inject
    private StripeBilling stripeBilling;
    @Inject
    private StripeBilling.Config stripeConfig;
    @Inject
    private BillingRouter.Config routerConfig;
    @Inject
    private AccountStore accountStore;

    private ListeningScheduledExecutorService executor;

    @Override
    protected void serviceStart() {
        if (!config.enabled()) {
            log.info("StripeSyncService disabled");
            return;
        }
        executor = MoreExecutors.listeningDecorator(Executors.newSingleThreadScheduledExecutor(
                new ThreadFactoryBuilder().setNameFormat("StripeSyncService-%d").build()));
        executor.scheduleAtFixedRate(this::reconcileSafely,
                config.startupDelay(), config.runEvery());
    }

    @Override
    protected void serviceStop() throws InterruptedException {
        if (executor != null) {
            executor.shutdownNow();
            executor.awaitTermination(30, TimeUnit.SECONDS);
        }
    }

    private void reconcileSafely() {
        try {
            retrySignups();
        } catch (Exception ex) {
            log.warn("StripeSyncService retry of signups failed", ex);
        }
        try {
            reconcile();
        } catch (Exception ex) {
            log.warn("StripeSyncService run failed", ex);
        }
    }

    @Extern
    public synchronized long retrySignups() {
        if (!routerConfig.useStripeForNewSignups()) {
            return 0;
        }
        long created = 0;
        Optional<String> cursorOpt = Optional.empty();
        do {
            AccountStore.SearchAccountsResponse page = accountStore.searchAccounts(
                    AccountSearchSuperAdmin.builder()
                            .filterStatus(ImmutableList.of(SubscriptionStatus.ACTIVETRIAL))
                            .filterCreatedStart(Instant.now().minus(stripeConfig.defaultTrialDays(), ChronoUnit.DAYS))
                            .build(),
                    true,
                    cursorOpt,
                    Optional.empty());
            cursorOpt = page.getCursorOpt();
            for (AccountStore.Account account : page.getAccounts()) {
                try {
                    if (stripeBilling.retrySignup(account)) {
                        created++;
                    }
                } catch (Exception ex) {
                    log.warn("StripeSyncService: failed to create subscription for account {}, will retry next run",
                            account.getAccountId(), ex);
                }
            }
        } while (cursorOpt.isPresent());
        if (created > 0) {
            log.info("StripeSyncService: created missing subscriptions of {} signups", created);
        }
        return created;
    }

    @Extern
    public synchronized String reconcile() throws StripeException {
        long checked = 0;
        long drift = 0;
        SubscriptionListParams params = SubscriptionListParams.builder()
                .setStatus(SubscriptionListParams.Status.ALL)
                .setLimit(config.pageSize())
                .build();
        for (Subscription sub : Subscription.list(params).autoPagingIterable()) {
            checked++;
            String customerId = sub.getCustomer();
            if (customerId == null) continue;
            Optional<AccountStore.Account> aOpt = stripeBilling.findOrLinkAccount(
                    customerId, sub.getMetadata(), !StripeBilling.isEnded(sub));
            if (aOpt.isEmpty()) {
                if (isCharging(sub)) {
                    log.error("ACTION REQUIRED: Stripe subscription {} of customer {} is {} but has no local account, check if it should be cancelled",
                            sub.getId(), customerId, sub.getStatus());
                } else {
                    log.debug("StripeSyncService: Stripe customer {} has no local account; skipping", customerId);
                }
                continue;
            }
            AccountStore.Account a = aOpt.get();
            SubscriptionStatus before = a.getStatus();
            try {
                stripeBilling.syncPlan(a.getAccountId());
                org.killbill.billing.client.model.gen.Account synthAccount = billing.getAccount(a.getAccountId());
                org.killbill.billing.client.model.gen.Subscription synthSub = billing.getSubscription(a.getAccountId());
                SubscriptionStatus after = billing.updateAndGetEntitlementStatus(before, synthAccount, synthSub,
                        "StripeSyncService reconcile");
                if (!after.equals(before)) drift++;
            } catch (Exception ex) {
                log.warn("StripeSyncService: reconcile failed for account {} (customer {})",
                        a.getAccountId(), customerId, ex);
            }
        }
        String msg = String.format("StripeSyncService: checked=%d drift=%d", checked, drift);
        log.info(msg);
        return msg;
    }

    /** Subscriptions that ClearFlask did not create are ignored */
    private static boolean isCharging(Subscription sub) {
        return ("active".equals(sub.getStatus()) || "past_due".equals(sub.getStatus()))
                && sub.getMetadata() != null
                && (sub.getMetadata().containsKey(StripeBilling.META_CLEARFLASK_ACCOUNT_ID)
                || sub.getMetadata().containsKey(StripeBilling.META_CLEARFLASK_PLAN_ID));
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(StripeSyncService.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding()
                        .to(StripeSyncService.class).asEagerSingleton();
            }
        };
    }
}
