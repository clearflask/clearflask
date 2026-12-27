// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.smotana.clearflask.api.model.AccountSignupAdmin;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.billing.CouponStore;
import com.smotana.clearflask.billing.CouponStore.CouponModel;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Sanitizer;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import javax.inject.Inject;
import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** A signup that is refused must not use up the coupon. */
public class SignupCouponTest {

    private final AccountResource resource = new AccountResource();
    private final AccountStore accounts = mock(AccountStore.class);
    private final ProjectStore projects = mock(ProjectStore.class);
    private final CouponStore coupons = mock(CouponStore.class);
    private final CouponModel coupon = new CouponModel("coupon", "pro-lifetime", Instant.now(), null, 123L);

    @Before
    public void setup() throws Exception {
        injectMocks(resource);
        AccountResource.Config config = mock(AccountResource.Config.class);
        when(config.signupEnabled()).thenReturn(true);
        Sanitizer sanitizer = mock(Sanitizer.class);
        when(sanitizer.accountName(any())).thenReturn("name");
        when(accounts.genAccountId(any())).thenReturn("new-account");
        when(coupons.check("coupon")).thenReturn(Optional.of(coupon));
        when(coupons.redeem("coupon", "new-account")).thenReturn(Optional.of(coupon.toBuilder()
                .redeemedAccountId("new-account").ttlInEpochSec(null).build()));
        inject("config", config);
        inject("env", Environment.PRODUCTION_AWS);
        resource.securityContext = mock(ExtendedSecurityContext.class);
        resource.sanitizer = sanitizer;
        inject("accountStore", accounts);
        inject("projectStore", projects);
        inject("couponStore", coupons);
    }

    @Test
    public void emailInUseKeepsCoupon() {
        assertStatus(Response.Status.CONFLICT, null);
        verifyNoInteractions(coupons);
    }

    @Test
    public void unknownInvitationKeepsCoupon() {
        when(accounts.isEmailAvailable("a@example.com")).thenReturn(true);
        when(projects.getInvitation("invitation")).thenReturn(Optional.empty());
        assertStatus(Response.Status.NOT_FOUND, "invitation");
        verifyNoInteractions(coupons);
    }

    @Test
    public void refusalWhileCreatingAccountReleasesCoupon() {
        when(accounts.isEmailAvailable("a@example.com")).thenReturn(true);
        when(accounts.createAccount(any())).thenThrow(new ApiException(Response.Status.CONFLICT, "test"));
        assertStatus(Response.Status.CONFLICT, null);
        verify(coupons).release(coupon, "new-account");
    }

    @Test
    public void licenseIsNotActiveBeforePayment() {
        when(accounts.isEmailAvailable("a@example.com")).thenReturn(true);
        when(accounts.createAccount(any())).thenThrow(new ApiException(Response.Status.CONFLICT, "test"));
        for (String planId : new String[]{"selfhost-monthly2", "pro-lifetime", "cloud-monthly2"}) {
            when(coupons.redeem("coupon", "new-account")).thenReturn(Optional.of(coupon.toBuilder().basePlanId(planId).build()));
            assertStatus(Response.Status.CONFLICT, null);
        }
        ArgumentCaptor<AccountStore.Account> created = ArgumentCaptor.forClass(AccountStore.Account.class);
        verify(accounts, times(3)).createAccount(created.capture());
        assertEquals(List.of(SubscriptionStatus.NOPAYMENTMETHOD, SubscriptionStatus.ACTIVE, SubscriptionStatus.ACTIVETRIAL),
                created.getAllValues().stream().map(AccountStore.Account::getStatus).collect(Collectors.toList()));
    }

    private void assertStatus(Response.Status status, String invitationId) {
        AccountSignupAdmin signup = AccountSignupAdmin.builder().email("a@example.com").name("name").password("password")
                .basePlanId("cloud-monthly2").couponId("coupon").invitationId(invitationId).build();
        assertEquals(status, assertThrows(ApiException.class, () -> resource.accountSignupAdmin(signup)).getStatus());
    }

    private static void injectMocks(Object target) throws Exception {
        for (Field field : target.getClass().getDeclaredFields()) {
            if (field.isAnnotationPresent(Inject.class) && !Modifier.isFinal(field.getType().getModifiers())) {
                field.setAccessible(true);
                field.set(target, mock(field.getType()));
            }
        }
    }

    private void inject(String name, Object value) throws Exception {
        Field field = resource.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
