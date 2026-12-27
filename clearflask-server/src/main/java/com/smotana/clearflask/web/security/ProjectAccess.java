// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.base.Strings;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.NotificationMethods;
import com.smotana.clearflask.api.model.Onboarding;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore.UserModel;

import java.time.Instant;
import java.util.List;

/**
 * Decides whether an existing user may still access a private project under its current sign-in rules.
 */
public class ProjectAccess {

    public enum Admission {
        ADMITTED,
        /** Would be admitted after proving ownership of their email */
        EMAIL_UNVERIFIED,
        REFUSED
    }

    private ProjectAccess() {
        // disallow ctor
    }

    public static boolean isPrivate(Project project) {
        return isPrivate(project.getVersionedConfigAdmin().getConfig());
    }

    private static boolean isPrivate(ConfigAdmin config) {
        return !Onboarding.VisibilityEnum.PUBLIC.equals(config.getUsers().getOnboarding().getVisibility());
    }

    public static boolean isAdmitted(Project project, UserModel user) {
        return check(project, user) == Admission.ADMITTED;
    }

    public static Admission check(Project project, UserModel user) {
        if (!isPrivate(project)
                || user.getIsMod() == Boolean.TRUE
                // Vouched for by SSO, OAuth or an account
                || !Strings.isNullOrEmpty(user.getSsoGuid())) {
            return Admission.ADMITTED;
        }
        NotificationMethods methods = project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods();

        if (Strings.isNullOrEmpty(user.getEmail())) {
            boolean isAllowed = methods.getAnonymous() != null
                    || (!Strings.isNullOrEmpty(user.getBrowserPushToken()) && methods.getBrowserPush() == Boolean.TRUE);
            return isAllowed ? Admission.ADMITTED : Admission.REFUSED;
        }

        // Admins may add users by email that do not satisfy the rules and those are not told apart from the ones that
        // signed up. Hence only users from before the rules were narrowed are checked.
        Instant accessRestrictedAt = project.getModel().getAccessRestrictedAt();
        if (accessRestrictedAt == null || user.getCreated().isAfter(accessRestrictedAt)) {
            return Admission.ADMITTED;
        }
        EmailSignup emailSignup = methods.getEmail();
        if (emailSignup == null) {
            return Admission.REFUSED;
        }
        List<String> allowedDomains = emailSignup.getAllowedDomains();
        if (allowedDomains != null) {
            String domain = user.getEmail().substring(user.getEmail().lastIndexOf('@') + 1);
            if (allowedDomains.stream().noneMatch(domain::equalsIgnoreCase)) {
                return Admission.REFUSED;
            }
        }
        boolean verificationRequired = allowedDomains != null
                || EmailSignup.VerificationEnum.REQUIRED.equals(emailSignup.getVerification());
        // The verified flag used to survive an email change, so it only counts for an email that has not changed since
        boolean isVerified = user.getEmailVerified() == Boolean.TRUE && user.getEmailLastUpdated() == null;
        return verificationRequired && !isVerified
                ? Admission.EMAIL_UNVERIFIED : Admission.ADMITTED;
    }

    /** Whether a config change makes the project private or narrows who may sign in to a private project. */
    public static boolean isRestricted(ConfigAdmin configOld, ConfigAdmin configNew) {
        if (!isPrivate(configNew)) {
            return false;
        }
        if (!isPrivate(configOld)) {
            return true;
        }
        NotificationMethods methodsOld = configOld.getUsers().getOnboarding().getNotificationMethods();
        NotificationMethods methodsNew = configNew.getUsers().getOnboarding().getNotificationMethods();
        // Guests and push users may have added an email since, which makes them look like email users
        if ((methodsOld.getAnonymous() != null && methodsNew.getAnonymous() == null)
                || (methodsOld.getBrowserPush() == Boolean.TRUE && methodsNew.getBrowserPush() != Boolean.TRUE)) {
            return true;
        }
        EmailSignup emailOld = methodsOld.getEmail();
        EmailSignup emailNew = methodsNew.getEmail();
        if (emailOld == null) {
            return false;
        }
        if (emailNew == null) {
            return true;
        }
        if (emailNew.getAllowedDomains() != null
                && (emailOld.getAllowedDomains() == null || !emailNew.getAllowedDomains().containsAll(emailOld.getAllowedDomains()))) {
            return true;
        }
        return EmailSignup.VerificationEnum.REQUIRED.equals(emailNew.getVerification())
                && !EmailSignup.VerificationEnum.REQUIRED.equals(emailOld.getVerification());
    }
}
