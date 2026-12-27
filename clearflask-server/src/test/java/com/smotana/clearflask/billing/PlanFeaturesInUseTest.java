// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.billing;

import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.ApiException;
import org.junit.Before;
import org.junit.Test;

import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class PlanFeaturesInUseTest {

    private static final ConfigAdmin PLAIN = ModelUtil.createEmptyConfig("project").getConfig();
    private static final List<UnaryOperator<ConfigAdmin>> FEATURES = ImmutableList.of(
            c -> c.toBuilder().noIndex(true).build(),
            c -> c.toBuilder().github(mock(GitHub.class)).build(),
            c -> c.toBuilder().integrations(c.getIntegrations().toBuilder().googleAnalytics(new GoogleAnalytics("G-1", null)).build()).build(),
            c -> c.toBuilder().integrations(c.getIntegrations().toBuilder().hotjar(new Hotjar("1")).build()).build(),
            c -> c.toBuilder().integrations(c.getIntegrations().toBuilder().intercom(new Intercom("1")).build()).build(),
            c -> c.toBuilder().style(c.getStyle().toBuilder().templates(mock(Template.class)).build()).build(),
            c -> c.toBuilder().style(c.getStyle().toBuilder().whitelabel(new Whitelabel(Whitelabel.PoweredByEnum.HIDDEN)).build()).build(),
            c -> withOnboarding(c, o -> o.toBuilder().visibility(Onboarding.VisibilityEnum.PRIVATE).build()),
            c -> withOnboarding(c, o -> o.toBuilder().notificationMethods(o.getNotificationMethods().toBuilder().sso(mock(SsoSignup.class)).build()).build()),
            c -> withOnboarding(c, o -> o.toBuilder().notificationMethods(o.getNotificationMethods().toBuilder()
                    .oauth(ImmutableList.of(mock(NotificationMethodsOauth.class))).build()).build()));

    private final CommonPlanVerifyStore store = new CommonPlanVerifyStore();

    @Before
    public void setup() throws Exception {
        AccountStore accounts = mock(AccountStore.class);
        when(accounts.getAccount(anyString(), anyBoolean())).thenReturn(Optional.empty());
        PlanStore plans = mock(PlanStore.class);
        when(plans.getBasePlanId(anyString())).thenAnswer(i -> i.getArgument(0));
        inject(store, "accountStore", accounts);
        inject(store, "planStore", plans);
    }

    @Test
    public void onlyNewlyEnabledFeaturesAreRefused() {
        verify(PLAIN, PLAIN);
        for (int i = 0; i < FEATURES.size(); i++) {
            ConfigAdmin inUse = FEATURES.get(i).apply(PLAIN);
            assertThrows("" + i, ApiException.class, () -> store.verifyConfigMeetsPlanRestrictions("self-host", "acct", inUse));
            assertThrows("" + i, ApiException.class, () -> verify(PLAIN, inUse));
            verify(inUse, inUse.toBuilder().name("renamed").build());
            verify(inUse, PLAIN);
            ConfigAdmin another = FEATURES.get((i + 1) % FEATURES.size()).apply(inUse);
            assertThrows("" + i, ApiException.class, () -> verify(inUse, another));
        }
    }

    private void verify(ConfigAdmin previous, ConfigAdmin config) {
        store.verifyConfigUpdateMeetsPlanRestrictions("self-host", "acct", previous, config);
    }

    private static ConfigAdmin withOnboarding(ConfigAdmin config, UnaryOperator<Onboarding> change) {
        return config.toBuilder().users(config.getUsers().toBuilder()
                .onboarding(change.apply(config.getUsers().getOnboarding())).build()).build();
    }
}
