// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.billing.CouponStore;
import com.smotana.clearflask.billing.CouponStore.CouponModel;
import com.smotana.clearflask.billing.PlanConstants;
import com.smotana.clearflask.billing.PlanStore;
import com.smotana.clearflask.billing.PlanStore.PlanWithAddons;
import com.smotana.clearflask.billing.PlanStoreRouter;
import com.smotana.clearflask.billing.PlanVerifyStore;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.AdminEmailVerification;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.ExtendedSecurityContext.ExtendedPrincipal;
import org.junit.Before;
import org.junit.Test;
import org.killbill.billing.client.model.gen.Subscription;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.*;

public class AccountBillingTest {

    private final AccountResource resource = new AccountResource();
    private final AccountStore accounts = mock(AccountStore.class);
    private final AccountStore.Account account = mock(AccountStore.Account.class);
    private final Billing billing = mock(Billing.class);
    private final PlanStore plans = mock(PlanStore.class);
    private final PlanVerifyStore planVerify = mock(PlanVerifyStore.class);
    private final CouponStore coupons = mock(CouponStore.class);

    @Before
    public void setup() throws Exception {
        when(account.getAccountId()).thenReturn("account");
        when(account.getStatus()).thenReturn(SubscriptionStatus.ACTIVE);
        when(account.toAccountAdmin(any(), any(), any(), any(), any())).thenReturn(mock(AccountAdmin.class, RETURNS_DEEP_STUBS));
        when(accounts.getAccount(eq("account"), anyBoolean())).thenReturn(Optional.of(account));
        when(accounts.updateAddons(any(), any(), anyBoolean())).thenReturn(account);
        when(accounts.setPlan(any(), any(), any())).thenReturn(
                new AccountStore.AccountAndIndexingFuture(account, Futures.immediateFuture(null)));
        ExtendedPrincipal principal = mock(ExtendedPrincipal.class);
        when(principal.getAuthenticatedAccountIdOpt()).thenReturn(Optional.of("account"));
        ExtendedSecurityContext context = mock(ExtendedSecurityContext.class);
        when(context.getUserPrincipal()).thenReturn(principal);
        AdminEmailVerification verification = mock(AdminEmailVerification.class);
        when(verification.mode()).thenReturn(AdminEmailVerification.Mode.mandatory);

        Plan lifetime = plan("pro-lifetime", null);
        when(plans.getCouponPlans()).thenReturn(ImmutableList.of(lifetime));

        resource.securityContext = context;
        inject("config", mock(AccountResource.Config.class));
        inject("env", Environment.PRODUCTION_AWS);
        inject("accountStore", accounts);
        inject("billing", billing);
        inject("planStore", plans);
        inject("planVerifyStore", planVerify);
        inject("couponStore", coupons);
        inject("adminEmailVerification", verification);
    }

    @Test
    public void couponStacksOnlyOnce() {
        onPlan("pro-lifetime");
        CouponModel coupon = new CouponModel("coupon", "pro-lifetime", Instant.now(), "account", null);
        when(plans.getCouponPlan(any(), any())).thenReturn(Optional.of(new PlanWithAddons(
                plan("pro-lifetime", null), ImmutableMap.of(PlanConstants.ADDON_EXTRA_PROJECT, "1"))));
        when(coupons.redeemFirst("coupon", "account")).thenReturn(Optional.of(coupon)).thenReturn(Optional.empty());
        when(coupons.check("coupon")).thenReturn(Optional.of(coupon));

        resource.accountAcceptCouponAdmin("coupon");
        resource.accountAcceptCouponAdmin("coupon");
        verify(accounts, times(1)).updateAddons(any(), any(), anyBoolean());
        verify(accounts, never()).setPlan(any(), any(), any());
    }

    @Test
    public void couponCanBeRetriedIfPlanChangeFailed() {
        onPlan("cloud-monthly2");
        CouponModel coupon = new CouponModel("coupon", "pro-lifetime", Instant.now(), "account", null);
        when(plans.getCouponPlan(any(), any())).thenReturn(Optional.of(new PlanWithAddons(
                plan("pro-lifetime", null), ImmutableMap.of(PlanConstants.ADDON_EXTRA_PROJECT, "1"))));
        when(coupons.redeemFirst("coupon", "account")).thenReturn(Optional.empty());
        when(coupons.check("coupon")).thenReturn(Optional.of(coupon));
        when(billing.changePlan(any(), any(), any())).thenReturn(new Subscription().setPlanName("pro-lifetime"));

        resource.accountAcceptCouponAdmin("coupon");
        verify(accounts).setPlan("account", "pro-lifetime", Optional.of(ImmutableMap.of()));
    }

    @Test
    public void couponOfOtherAccountIsRefused() {
        onPlan("cloud-monthly2");
        when(coupons.redeemFirst("coupon", "account")).thenReturn(Optional.empty());
        when(coupons.check("coupon")).thenReturn(Optional.of(
                new CouponModel("coupon", "pro-lifetime", Instant.now(), "other", null)));
        assertStatus(Response.Status.NOT_FOUND, () -> resource.accountAcceptCouponAdmin("coupon"));
    }

    @Test
    public void couponThatChangesNothingIsNotUsedUp() {
        // Paid plans, a coupon does not start a subscription
        onPlan("cloud-monthly2");
        for (String planId : new String[]{"cloud-monthly2", "flat-yearly"}) {
            when(coupons.check("coupon")).thenReturn(Optional.of(new CouponModel("coupon", planId, Instant.now(), null, null)));
            when(plans.getPlan(eq(planId), any())).thenReturn(Optional.of(plan(planId, null)));
            when(plans.getCouponPlan(any(), any())).thenReturn(Optional.of(new PlanWithAddons(plan(planId, null), ImmutableMap.of())));
            assertStatus(Response.Status.BAD_REQUEST, () -> resource.accountAcceptCouponAdmin("coupon"));
            assertStatus(Response.Status.BAD_REQUEST, () -> resource.couponGenerateSuperAdmin(
                    CouponGenerateSuperAdmin.builder().basePlanId(planId).amount(1L).build()));
        }
        // Nothing to stack
        onPlan("pro-lifetime");
        when(coupons.check("coupon")).thenReturn(Optional.of(new CouponModel("coupon", "pro-lifetime", Instant.now(), null, null)));
        when(plans.getCouponPlan(any(), any())).thenReturn(Optional.of(new PlanWithAddons(plan("pro-lifetime", null), ImmutableMap.of())));
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.accountAcceptCouponAdmin("coupon"));
        // Exceeds what the plan allows
        onPlan("cloud-monthly2");
        doThrow(new ApiException(Response.Status.BAD_REQUEST, "test"))
                .when(planVerify).verifyAccountMeetsPlanRestrictions("pro-lifetime", "account");
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.accountAcceptCouponAdmin("coupon"));
        verify(coupons, never()).redeemFirst(any(), any());
    }

    @Test
    public void lifetimePlansAreOfferedForCoupons() throws Exception {
        PlanStoreRouter router = new PlanStoreRouter();
        PlanStore legacy = mock(PlanStore.class);
        Field field = PlanStoreRouter.class.getDeclaredField("legacyPlanStore");
        field.setAccessible(true);
        field.set(router, legacy);
        when(legacy.getAllPlans()).thenReturn(new AllPlansGetResponse(ImmutableList.of(
                plan("pro-lifetime", null), plan("flat-yearly", null), plan("cloud-monthly2", null), plan(PlanStore.TEAMMATE_PLAN_ID, null))));
        assertEquals(List.of("pro-lifetime"), router.getCouponPlans().stream().map(Plan::getBasePlanId).collect(Collectors.toList()));
    }

    @Test
    public void accountRecordCannotBeFilledUp() {
        when(accounts.updateAttrs(any(), any())).thenReturn(Optional.of(account));
        when(account.getProjectIds()).thenReturn(ImmutableSet.of("own"));
        when(account.getExternalProjectIds()).thenReturn(ImmutableSet.of("shared"));
        when(accounts.setWeeklyDigestOptOut(any(), any())).thenReturn(account);
        resource.accountUpdateAdmin(AccountUpdateAdmin.builder().digestOptOutForProjectIds(ImmutableList.of("own", "invented", "shared")).build());
        verify(accounts).setWeeklyDigestOptOut("account", ImmutableSet.of("own", "shared"));

        assertAttrsRefused(ImmutableMap.of("key", "v".repeat(1_001)));
        assertAttrsRefused(ImmutableMap.of("k".repeat(101), "value"));
        assertAttrsRefused(attrs(51, "v"));
        assertAttrsRefused(attrs(30, "v".repeat(1_000)));
        // The database counts bytes
        assertAttrsRefused(attrs(15, "\u20ac".repeat(500)));
        when(account.getAttrs()).thenReturn(attrs(50, "v"));
        assertAttrsRefused(ImmutableMap.of("another", "v"));
        verify(accounts, never()).updateAttrs(any(), any());

        resource.accountAttrsUpdateAdmin(new AccountAttrsUpdateAdmin(ImmutableMap.of("key1", "w")));
        // Stored before there was a limit
        when(account.getAttrs()).thenReturn(attrs(60, "v".repeat(2_000)));
        resource.accountAttrsUpdateAdmin(new AccountAttrsUpdateAdmin(ImmutableMap.of("key1", "")));
        resource.accountAttrsUpdateAdmin(new AccountAttrsUpdateAdmin(ImmutableMap.of("key1", "short")));
        verify(accounts, times(3)).updateAttrs(any(), any());

        assertStatus(Response.Status.BAD_REQUEST, () -> resource.accountUpdateAdmin(
                AccountUpdateAdmin.builder().apiKey("k".repeat(201)).build()));
    }

    @Test
    public void attributesAddedMeanwhileCountTowardsLimit() {
        AccountStore.Account before = mock(AccountStore.Account.class);
        when(before.getAccountId()).thenReturn("account");
        when(before.getAttrs()).thenReturn(ImmutableMap.of("old", "v"));
        when(account.getAttrs()).thenReturn(attrs(49, "v"));
        when(accounts.updateAttrs(eq(before), any())).thenReturn(Optional.empty());
        when(accounts.updateAttrs(eq(account), any())).thenReturn(Optional.of(account));

        when(accounts.getAccount("account", false)).thenReturn(Optional.of(before), Optional.of(account));
        resource.accountAttrsUpdateAdmin(new AccountAttrsUpdateAdmin(ImmutableMap.of("a", "v")));
        verify(accounts).updateAttrs(account, ImmutableMap.<String, String>builder().putAll(attrs(49, "v")).put("a", "v").build());

        when(accounts.getAccount("account", false)).thenReturn(Optional.of(before), Optional.of(account));
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.accountAttrsUpdateAdmin(
                new AccountAttrsUpdateAdmin(ImmutableMap.of("a", "v", "b", "v"))));

        when(accounts.getAccount("account", false)).thenReturn(Optional.of(before));
        assertStatus(Response.Status.CONFLICT, () -> resource.accountAttrsUpdateAdmin(new AccountAttrsUpdateAdmin(ImmutableMap.of("a", "v"))));
    }

    private void assertAttrsRefused(ImmutableMap<String, String> attrs) {
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.accountAttrsUpdateAdmin(new AccountAttrsUpdateAdmin(attrs)));
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.accountUpdateAdmin(AccountUpdateAdmin.builder().attrs(attrs).build()));
    }

    private static ImmutableMap<String, String> attrs(int count, String value) {
        return IntStream.range(0, count).boxed().collect(ImmutableMap.toImmutableMap(i -> "key" + i, i -> value));
    }

    @Test
    public void extraTeammatesRequireSubscriptionToCharge() throws Exception {
        onPlan("lifetime2-lifetime");
        when(plans.getPlan(eq("lifetime2-lifetime"), any())).thenReturn(Optional.of(plan("lifetime2-lifetime",
                PlanPricing.builder().basePrice(150L).baseMau(0L).unitPrice(0L).unitMau(0L)
                        .period(PlanPricing.PeriodEnum.LIFETIME).admins(new PlanPricingAdmins(1L, 75L)).build())));
        AccountUpdateAdmin update = AccountUpdateAdmin.builder().addExtraTeammates(2L).build();

        assertStatus(Response.Status.BAD_REQUEST, () -> resource.accountUpdateAdmin(update));
        verify(billing, never()).creditAdjustment(any(), anyLong(), any());
        verify(accounts, never()).updateAddons(any(), any(), anyBoolean());

        when(billing.hasActiveStripeSubscription(account)).thenReturn(true);
        resource.accountUpdateAdmin(update);
        verify(billing).creditAdjustment(eq("account"), eq(-150L), any());
        verify(accounts).updateAddons("account", ImmutableMap.of(PlanConstants.ADDON_EXTRA_TEAMMATE, "2"), false);

        when(billing.hasActiveStripeSubscription(account)).thenReturn(false);
        inject("env", Environment.PRODUCTION_SELF_HOST);
        resource.accountUpdateAdmin(update);
        verify(accounts, times(2)).updateAddons(any(), any(), anyBoolean());
    }

    @Test
    public void checkoutOnlyForPlansAccountCanChangeTo() {
        onPlan("cloud-starter-monthly");
        when(plans.getAccountChangePlanOptions("account")).thenReturn(ImmutableSet.of(plan("cloud-monthly2", null)));
        when(billing.createCheckoutSession(any(), any())).thenReturn("https://checkout.example");

        assertStatus(Response.Status.BAD_REQUEST, () -> resource.accountBillingCheckoutSessionAdmin("selfhost-monthly2"));
        verify(billing, never()).createCheckoutSession(any(), any());

        resource.accountBillingCheckoutSessionAdmin("cloud-monthly2");
        verify(planVerify).verifyAccountMeetsPlanRestrictions("cloud-monthly2", "account");
        // Current plan, even if retired
        resource.accountBillingCheckoutSessionAdmin("");
        resource.accountBillingCheckoutSessionAdmin("cloud-starter-monthly");
        verify(billing, times(3)).createCheckoutSession(any(), any());
        verifyNoMoreInteractions(planVerify);

        doThrow(new ApiException(Response.Status.BAD_REQUEST, "test"))
                .when(planVerify).verifyAccountMeetsPlanRestrictions("cloud-monthly2", "account");
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.accountBillingCheckoutSessionAdmin("cloud-monthly2"));
        verify(billing, times(3)).createCheckoutSession(any(), any());
    }

    private void onPlan(String planId) {
        when(account.getPlanid()).thenReturn(planId);
    }

    private static Plan plan(String planId, PlanPricing pricing) {
        return Plan.builder().basePlanId(planId).title(planId).pricing(pricing).perks(java.util.List.of()).build();
    }

    private static void assertStatus(Response.Status status, org.junit.function.ThrowingRunnable runnable) {
        assertEquals(status, assertThrows(ApiException.class, runnable).getStatus());
    }

    private void inject(String name, Object value) throws Exception {
        Field field = AccountResource.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
