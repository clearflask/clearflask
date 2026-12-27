// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.Credits;
import com.smotana.clearflask.api.model.CreditsCreditPurchase;
import com.smotana.clearflask.api.model.CustomTerms;
import com.smotana.clearflask.api.model.CustomTermsDocuments;
import com.smotana.clearflask.api.model.LandingLink;
import com.smotana.clearflask.api.model.LayoutLanding;
import com.smotana.clearflask.api.model.NotificationMethodsOauth;
import com.smotana.clearflask.api.model.Onboarding;
import com.smotana.clearflask.api.model.Page;
import com.smotana.clearflask.api.model.SsoSignup;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.ApiException;
import org.junit.Test;

import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class ProjectBrowserUrlTest {
    private static final ConfigAdmin EMPTY = ModelUtil.createEmptyConfig("project").getConfig();
    private static final Function<String, ConfigAdmin> WEBSITE = url -> EMPTY.toBuilder().website(url).build();
    private static final Function<String, ConfigAdmin> LANDING = url -> EMPTY.toBuilder()
            .layout(EMPTY.getLayout().toBuilder().pages(ImmutableList.of(
                    Page.builder().pageId("other").name("other").slug("other").panels(ImmutableList.of()).build(),
                    Page.builder().pageId("page").name("page").slug("page").panels(ImmutableList.of())
                            .landing(new LayoutLanding(ImmutableList.of(
                                    LandingLink.builder().title("link").linkToPageId("other").build(),
                                    LandingLink.builder().title("link").url(url).build())))
                            .build())).build()).build();
    private static final Function<String, ConfigAdmin> CREDITS = url -> EMPTY.toBuilder()
            .users(EMPTY.getUsers().toBuilder().credits(Credits.builder()
                    .formats(ImmutableList.of())
                    .creditPurchase(CreditsCreditPurchase.builder().redirectUrl(url).build()).build()).build()).build();
    private static final Function<String, ConfigAdmin> TERMS = url -> withOnboarding(EMPTY.getUsers().getOnboarding().toBuilder()
            .terms(new CustomTerms(ImmutableList.of(CustomTermsDocuments.builder().shortName("t").name("t").link(url).build()))).build());
    private static final Function<String, ConfigAdmin> SSO = url -> withOnboarding(EMPTY.getUsers().getOnboarding().toBuilder()
            .notificationMethods(EMPTY.getUsers().getOnboarding().getNotificationMethods().toBuilder()
                    .sso(SsoSignup.builder().redirectUrl(url).build()).build()).build());
    private static final Function<String, ConfigAdmin> OAUTH = url -> withOnboarding(EMPTY.getUsers().getOnboarding().toBuilder()
            .notificationMethods(EMPTY.getUsers().getOnboarding().getNotificationMethods().toBuilder()
                    .oauth(ImmutableList.of(NotificationMethodsOauth.builder()
                            .oauthId("id").buttonTitle("title").clientId("client").authorizeUrl(url)
                            .tokenUrl("").userProfileUrl("").guidJsonPath("").scope("").build())).build()).build());
    private static final Map<String, Function<String, ConfigAdmin>> ALL = ImmutableMap.of(
            "website", WEBSITE, "landing", LANDING, "credits", CREDITS, "terms", TERMS, "sso", SSO, "oauth", OAUTH);

    @Test
    public void scriptUrlsAreRejectedWhenNewOrChanged() {
        ALL.forEach((name, configOf) -> ImmutableList.of(
                "javascript:alert(1)", "JaVaScRiPt:alert(1)", " javascript:alert(1)", "\u0001javascript:alert(1)",
                "java\nscript:alert(1)", "java\tscript:alert(1)", "javascript:alert(1)//https://example.com",
                "data:text/html,x", "vbscript:x").forEach(url -> {
            assertRejected(Optional.empty(), configOf.apply(url));
            assertRejected(Optional.of(EMPTY), configOf.apply(url));
            assertRejected(Optional.of(configOf.apply("https://example.com")), configOf.apply(url));
        }));
    }

    @Test
    public void unchangedUrlsStillSave() {
        ALL.forEach((name, configOf) -> {
            ConfigAdmin legacy = configOf.apply("javascript:alert(1)");
            ProjectResource.validateBrowserUrls(Optional.of(legacy), legacy.toBuilder().name("renamed").build());
        });
    }

    @Test
    public void ordinaryUrlsSave() {
        ALL.forEach((name, configOf) -> ImmutableList.of(
                "", "https://example.com", "http://intranet:8080/a", "HTTPS://example.com", "example.com", "/sso", "//example.com",
                "https://example.com/login?r=<return_uri>", "https://login.example.com/<tenant-id>/authorize")
                .forEach(url -> ProjectResource.validateBrowserUrls(Optional.empty(), configOf.apply(url))));
        ProjectResource.validateBrowserUrls(Optional.empty(), EMPTY);
        ProjectResource.validateBrowserUrls(Optional.empty(), WEBSITE.apply("example.com:8080"));
        ProjectResource.validateBrowserUrls(Optional.empty(), LANDING.apply("mailto://support@example.com"));
        ProjectResource.validateBrowserUrls(Optional.empty(), LANDING.apply("tel:+123"));
        assertRejected(Optional.empty(), SSO.apply("mailto:a@example.com"));
    }

    private static ConfigAdmin withOnboarding(Onboarding onboarding) {
        return EMPTY.toBuilder().users(EMPTY.getUsers().toBuilder().onboarding(onboarding).build()).build();
    }

    private static void assertRejected(Optional<ConfigAdmin> previous, ConfigAdmin config) {
        ApiException ex = assertThrows(ApiException.class, () -> ProjectResource.validateBrowserUrls(previous, config));
        assertEquals(400, ex.getStatus().getStatusCode());
    }
}
