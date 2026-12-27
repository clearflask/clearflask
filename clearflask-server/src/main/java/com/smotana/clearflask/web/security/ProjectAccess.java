// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.base.Strings;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.NotificationMethods;
import com.smotana.clearflask.api.model.Onboarding;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.util.EmailUtil;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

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
                || isVouchedFor(project, user)) {
            return Admission.ADMITTED;
        }
        // Has to satisfy the same rules as someone signing up
        boolean isFormerTeammate = isFormerTeammate(project, user);
        NotificationMethods methods = project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods();

        if (Strings.isNullOrEmpty(user.getEmail())) {
            boolean isAllowed = methods.getAnonymous() != null
                    || (!Strings.isNullOrEmpty(user.getBrowserPushToken()) && methods.getBrowserPush() == Boolean.TRUE);
            return isAllowed ? Admission.ADMITTED : Admission.REFUSED;
        }

        // Admins may add users by email that do not satisfy the rules and those are not told apart from the ones that
        // signed up. Hence only users from before the rules were narrowed are checked.
        Instant accessRestrictedAt = project.getModel().getAccessRestrictedAt();
        if (!isFormerTeammate && (accessRestrictedAt == null || user.getCreated().isAfter(accessRestrictedAt))) {
            return Admission.ADMITTED;
        }
        EmailSignup emailSignup = methods.getEmail();
        if (emailSignup == null) {
            return Admission.REFUSED;
        }
        if (isFormerTeammate && emailSignup.getMode() == EmailSignup.ModeEnum.LOGINONLY) {
            return Admission.REFUSED;
        }
        if (!isDomainAllowed(emailSignup, user.getEmail())) {
            return Admission.REFUSED;
        }
        boolean verificationRequired = emailSignup.getAllowedDomains() != null
                || EmailSignup.VerificationEnum.REQUIRED.equals(emailSignup.getVerification());
        return verificationRequired && !user.hasProvenEmail()
                ? Admission.EMAIL_UNVERIFIED : Admission.ADMITTED;
    }

    /** By SSO, OAuth or an account. A guid given by an import only identifies the author of imported content. */
    private static boolean isVouchedFor(Project project, UserModel user) {
        return !isFormerTeammate(project, user)
                && !Strings.isNullOrEmpty(user.getSsoGuid())
                // Before this was tracked, an import may have replaced the guid of an existing member
                && (user.getImportedOnly() == null || !UserStore.IMPORTED_SSO_GUID_PATTERN.matcher(user.getSsoGuid()).matches());
    }

    /** Whether the only one that vouched for the user is an account that has since lost access to the project. */
    private static boolean isFormerTeammate(Project project, UserModel user) {
        String ssoGuid = user.getSsoGuid();
        if (Strings.isNullOrEmpty(ssoGuid) || project.isAdmin(ssoGuid)) {
            return false;
        }
        if (ssoGuid.equals(user.getFormerAccountId())) {
            return true;
        }
        if (!ssoGuid.equals(user.getFormerModGuid())) {
            return false;
        }
        // Removed before the account was recorded, the guid is only known to be an account if there is no other source
        ConfigAdmin config = project.getVersionedConfigAdmin().getConfig();
        return Strings.isNullOrEmpty(config.getSsoSecretKey())
                && config.getUsers().getOnboarding().getNotificationMethods().getOauth().isEmpty();
    }

    /**
     * Users created by an integration as the author of imported content may only sign in if they could have signed up
     * with that email themselves.
     */
    public static boolean canImportedUserSignIn(Project project, UserModel user) {
        EmailSignup emailSignup = project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods().getEmail();
        return !Strings.isNullOrEmpty(user.getEmail())
                && emailSignup != null
                && emailSignup.getMode() != EmailSignup.ModeEnum.LOGINONLY
                && isDomainAllowed(emailSignup, user.getEmail());
    }

    public static boolean isDomainAllowed(EmailSignup emailSignup, String email) {
        if (emailSignup.getAllowedDomains() == null) {
            return true;
        }
        if (!EmailUtil.isPlainAddress(email)) {
            return false;
        }
        // Unlike equalsIgnoreCase, this tells a dotless i from an i, which are different domains
        String domain = email.substring(email.lastIndexOf('@') + 1).toLowerCase(Locale.ROOT);
        return emailSignup.getAllowedDomains().stream()
                .anyMatch(allowedDomain -> domain.equals(allowedDomain.toLowerCase(Locale.ROOT)));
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
