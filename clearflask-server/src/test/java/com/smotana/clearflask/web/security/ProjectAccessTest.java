// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.api.model.AnonymousSignup;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.NotificationMethods;
import com.smotana.clearflask.api.model.Onboarding.VisibilityEnum;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.web.security.ProjectAccess.Admission;
import org.junit.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class ProjectAccessTest {

    private static final Instant RESTRICTED_AT = Instant.parse("2026-06-01T00:00:00Z");
    private static final Instant BEFORE = RESTRICTED_AT.minusSeconds(60);
    private static final Instant AFTER = RESTRICTED_AT.plusSeconds(60);

    @Test
    public void publicProjectAdmitsEveryone() {
        Project project = project(VisibilityEnum.PUBLIC, methods(null, false, null), RESTRICTED_AT);
        assertEquals(Admission.ADMITTED, ProjectAccess.check(project, user(BEFORE).build()));
        assertEquals(Admission.ADMITTED, ProjectAccess.check(project, user(BEFORE).email("a@a.com").build()));
    }

    @Test
    public void guestNeedsTheirMethodEnabled() {
        UserModel guest = user(BEFORE).build();
        UserModel push = user(BEFORE).browserPushToken("token").build();
        Project neither = project(VisibilityEnum.PRIVATE, methods(null, false, null), null);
        assertEquals(Admission.REFUSED, ProjectAccess.check(neither, guest));
        assertEquals(Admission.REFUSED, ProjectAccess.check(neither, push));
        Project withPush = project(VisibilityEnum.PRIVATE, methods(null, true, null), null);
        assertEquals(Admission.REFUSED, ProjectAccess.check(withPush, guest));
        assertEquals(Admission.ADMITTED, ProjectAccess.check(withPush, push));
        Project withGuest = project(VisibilityEnum.PRIVATE, methods(mock(AnonymousSignup.class), false, null), null);
        assertEquals(Admission.ADMITTED, ProjectAccess.check(withGuest, guest));
    }

    @Test
    public void moderatorsAndExternalIdentitiesKeepAccess() {
        Project project = project(VisibilityEnum.PRIVATE, methods(null, false, null), RESTRICTED_AT);
        assertEquals(Admission.ADMITTED, ProjectAccess.check(project, user(BEFORE).email("a@a.com").isMod(true).build()));
        assertEquals(Admission.ADMITTED, ProjectAccess.check(project, user(BEFORE).email("a@a.com").ssoGuid("guid").build()));
    }

    @Test
    public void formerTeammateWithoutRecordedAccountNeedsToSatisfySignupRules() {
        UserModel former = user(AFTER).email("a@a.com").ssoGuid("account").formerModGuid("account").build();
        Project closed = project(VisibilityEnum.PRIVATE, methods(null, false, null), null);
        assertEquals(Admission.REFUSED, ProjectAccess.check(closed, former));
        assertEquals(Admission.ADMITTED, ProjectAccess.check(closed, former.toBuilder().ssoGuid("other").build()));
        // It may as well have been the id of their SSO
        when(closed.getVersionedConfigAdmin().getConfig().getSsoSecretKey()).thenReturn("secret");
        assertEquals(Admission.ADMITTED, ProjectAccess.check(closed, former));
        assertEquals(Admission.REFUSED, ProjectAccess.check(closed, former.toBuilder().formerAccountId("account").build()));
        when(closed.isAdmin("account")).thenReturn(true);
        assertEquals(Admission.ADMITTED, ProjectAccess.check(closed, former.toBuilder().formerAccountId("account").build()));
    }

    @Test
    public void emailUsersFromBeforeTheRestrictionNeedToSatisfyIt() {
        UserModel user = user(BEFORE).email("a@Company.com").build();
        assertEquals(Admission.REFUSED, ProjectAccess.check(
                project(VisibilityEnum.PRIVATE, methods(null, false, null), RESTRICTED_AT), user));
        assertEquals(Admission.REFUSED, ProjectAccess.check(
                project(VisibilityEnum.PRIVATE, methods(null, false, email(ImmutableList.of("other.com"))), RESTRICTED_AT),
                user.toBuilder().emailVerified(true).build()));
        Project matching = project(VisibilityEnum.PRIVATE, methods(null, false, email(ImmutableList.of("company.com"))), RESTRICTED_AT);
        assertEquals(Admission.EMAIL_UNVERIFIED, ProjectAccess.check(matching, user));
        assertEquals(Admission.ADMITTED, ProjectAccess.check(matching, user.toBuilder().emailVerified(true).build()));
        assertEquals(Admission.EMAIL_UNVERIFIED, ProjectAccess.check(matching,
                user.toBuilder().emailVerified(true).emailLastUpdated(BEFORE).build()));
        assertEquals(Admission.ADMITTED, ProjectAccess.check(
                project(VisibilityEnum.PRIVATE, methods(null, false, email(null)), RESTRICTED_AT), user));
    }

    @Test
    public void emailUsersAddedLaterOrBeforeRestrictionsWereRecordedKeepAccess() {
        NotificationMethods methods = methods(null, false, null);
        assertEquals(Admission.ADMITTED, ProjectAccess.check(
                project(VisibilityEnum.PRIVATE, methods, RESTRICTED_AT), user(AFTER).email("a@a.com").build()));
        assertEquals(Admission.ADMITTED, ProjectAccess.check(
                project(VisibilityEnum.PRIVATE, methods, null), user(BEFORE).email("a@a.com").build()));
    }

    @Test
    public void removingAGuestMethodRestrictsPrivateProjects() {
        NotificationMethods none = methods(null, false, null);
        NotificationMethods guests = methods(mock(AnonymousSignup.class), false, null);
        NotificationMethods push = methods(null, true, null);
        assertTrue(isRestricted(VisibilityEnum.PRIVATE, guests, none));
        assertTrue(isRestricted(VisibilityEnum.PRIVATE, push, none));
        assertFalse(isRestricted(VisibilityEnum.PRIVATE, none, guests));
        assertFalse(isRestricted(VisibilityEnum.PRIVATE, none, push));
        assertFalse(isRestricted(VisibilityEnum.PRIVATE, guests, guests));
        assertFalse(isRestricted(VisibilityEnum.PUBLIC, guests, none));
    }

    private static boolean isRestricted(VisibilityEnum visibility, NotificationMethods before, NotificationMethods after) {
        return ProjectAccess.isRestricted(
                project(visibility, before, null).getVersionedConfigAdmin().getConfig(),
                project(visibility, after, null).getVersionedConfigAdmin().getConfig());
    }

    static UserModel.UserModelBuilder user(Instant created) {
        return UserModel.builder().projectId("project").userId("user").created(created).subscribedCategoryIds(ImmutableSet.of());
    }

    static NotificationMethods methods(AnonymousSignup anonymous, boolean browserPush, EmailSignup email) {
        NotificationMethods methods = mock(NotificationMethods.class);
        when(methods.getAnonymous()).thenReturn(anonymous);
        when(methods.getBrowserPush()).thenReturn(browserPush);
        when(methods.getEmail()).thenReturn(email);
        return methods;
    }

    static EmailSignup email(List<String> allowedDomains) {
        return new EmailSignup(EmailSignup.ModeEnum.SIGNUPANDLOGIN, EmailSignup.PasswordEnum.NONE,
                EmailSignup.VerificationEnum.NONE, allowedDomains);
    }

    static Project project(VisibilityEnum visibility, NotificationMethods methods, Instant accessRestrictedAt) {
        Project project = mock(Project.class, RETURNS_DEEP_STUBS);
        when(project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getVisibility()).thenReturn(visibility);
        when(project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods()).thenReturn(methods);
        when(project.getModel().getAccessRestrictedAt()).thenReturn(accessRestrictedAt);
        return project;
    }
}
