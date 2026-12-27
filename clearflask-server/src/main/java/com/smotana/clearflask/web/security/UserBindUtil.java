// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.base.Strings;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.smotana.clearflask.api.model.NotificationMethodsOauth;
import com.smotana.clearflask.api.model.UserBindOauthToken;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.TokenVerifyStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.util.EmailUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.resource.UserResource;
import lombok.extern.slf4j.Slf4j;

import javax.inject.Singleton;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.ws.rs.core.Response;
import java.net.MalformedURLException;
import java.net.URL;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import static com.smotana.clearflask.web.resource.UserResource.USER_AUTH_COOKIE_NAME_PREFIX;

@Slf4j
@Singleton
public class UserBindUtil {

    /**
     * The browser may never receive the new cookie and guests have no other way back to their user, so the old session
     * has to outlive their next visit.
     */
    private static final Duration SESSION_MIGRATION_GRACE = Duration.ofDays(30);

    @Inject
    private UserResource.Config configUserResource;
    @Inject
    private Application.Config configApp;
    @Inject
    private UserStore userStore;
    @Inject
    private AccountStore accountStore;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private AuthCookie authCookie;
    @Inject
    private TokenVerifyStore tokenVerifyStore;

    public Optional<UserModel> userBind(
            HttpServletRequest request,
            HttpServletResponse response,
            String projectId,
            Optional<ExtendedSecurityContext.ExtendedPrincipal> extendedPrincipalOpt,
            Optional<String> ssoTokenOpt,
            Optional<String> authTokenOpt,
            Optional<UserBindOauthToken> oauthTokenOpt,
            Optional<String> browserPushTokenOpt) {

        Optional<UserSession> userSessionOpt = extendedPrincipalOpt.flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .filter(userSession -> projectId.equals(userSession.getProjectId()));
        Optional<UserModel> userOpt = userSessionOpt
                .flatMap(userSession -> userStore.getUser(userSession.getProjectId(), userSession.getUserId()));
        boolean createSession = false;

        // Revoke sessions if user doesn't exist
        if (!userOpt.isPresent() && userSessionOpt.isPresent()) {
            log.debug("User bind on valid session to non-existent user, revoking all sessions for userId {}", userSessionOpt.get().getUserId());
            userStore.revokeSessions(projectId, userSessionOpt.get().getUserId(), Optional.empty());
            authCookie.unsetAuthCookie(request, response, USER_AUTH_COOKIE_NAME_PREFIX + projectId);
            userSessionOpt = Optional.empty();
        }

        String cookieName = USER_AUTH_COOKIE_NAME_PREFIX + projectId;
        if (userOpt.isPresent()
                && !userSessionOpt.get().getSessionId().startsWith(UserStore.HOST_COOKIE_SESSION_ID_PREFIX)
                && authCookie.isHostCookie(cookieName)) {
            // Session was issued for a cookie without the __Host- prefix, move the user over to one that is only accepted
            // from a prefixed cookie.
            UserSession sessionOld = userSessionOpt.get();
            userSessionOpt = Optional.of(userStore.createSession(
                    userOpt.get(),
                    Instant.now().plus(configUserResource.sessionExpiry()).getEpochSecond(),
                    true));
            authCookie.setAuthCookie(request, response, cookieName, userSessionOpt.get().getSessionId(), userSessionOpt.get().getTtlInEpochSec());
            userStore.refreshSession(sessionOld, Math.min(
                    sessionOld.getTtlInEpochSec(),
                    Instant.now().plus(SESSION_MIGRATION_GRACE).getEpochSecond()));
        }

        // Token refresh
        if (userOpt.isPresent() && userSessionOpt.get().getTtlInEpochSec() < Instant.now().plus(configUserResource.sessionRenewIfExpiringIn()).getEpochSecond()) {
            userSessionOpt = Optional.of(userStore.refreshSession(
                    userSessionOpt.get(),
                    Instant.now().plus(configUserResource.sessionExpiry()).getEpochSecond()));
            authCookie.setAuthCookie(request, response, USER_AUTH_COOKIE_NAME_PREFIX + projectId, userSessionOpt.get().getSessionId(), userSessionOpt.get().getTtlInEpochSec());
        }

        // Auto login using auth token. A signed token wins over whatever session the browser already holds: an
        // account holder following the dashboard's portal link may already have an anonymous session on the portal
        // and would otherwise stay anonymous.
        if (authTokenOpt.isPresent()) {
            Optional<UserModel> tokenUserOpt = (EmailChangeRecovery.isRecovery(authTokenOpt.get())
                    ? EmailChangeRecovery.use(tokenVerifyStore, userStore, projectId, authTokenOpt.get())
                    : userStore.verifyToken(authTokenOpt.get()))
                    // All projects share the signing key, a token is only good for the project it was issued for
                    .filter(tokenUser -> projectId.equals(tokenUser.getProjectId()))
                    .filter(tokenUser -> isAdmitted(projectId, tokenUser))
                    .filter(this::tryAdmit);
            if (tokenUserOpt.isPresent()
                    && (!userOpt.isPresent() || !userOpt.get().getUserId().equals(tokenUserOpt.get().getUserId())
                    // The token has just confirmed the email which revokes existing sessions
                    || (!userOpt.get().hasProvenEmail() && tokenUserOpt.get().hasProvenEmail()))) {
                userOpt = tokenUserOpt;
                createSession = true;
            }
        }

        // Auto login using sso token. Also wins over an existing session, which may be of a guest or of someone else that
        // uses the same browser.
        if (!createSession && ssoTokenOpt.isPresent()) {
            Project project = projectStore.getProject(projectId, true)
                    .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
            Optional<UserModel> ssoUserOpt = keepSessionOnFailure(userOpt, () -> userStore.ssoCreateOrGet(
                    projectId, project.getVersionedConfigAdmin().getConfig().getSsoSecretKey(), ssoTokenOpt.get(), this::isAccountEmail));
            if (isSessionReplaced(project, userOpt, ssoUserOpt)) {
                userOpt = ssoUserOpt;
                createSession = true;
            }
        }

        // Auto login using oauth token, same as with sso token
        if (!createSession && oauthTokenOpt.isPresent()) {
            Project project = projectStore.getProject(projectId, true)
                    .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"));
            Optional<NotificationMethodsOauth> oauthMethodOpt = project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods().getOauth().stream()
                    .filter(nmo -> oauthTokenOpt.get().getId().equals(nmo.getClientId()))
                    .findAny();
            Optional<String> clientSecretOpt = oauthMethodOpt.flatMap(oauthMethod -> {
                if (project.getVersionedConfigAdmin().getConfig().getOauthClientSecrets() == null) {
                    return Optional.empty();
                }
                return Optional.ofNullable(Strings.emptyToNull(project.getVersionedConfigAdmin().getConfig().getOauthClientSecrets().get(oauthMethod.getOauthId())));
            });
            Optional<String> refererHostOpt = Optional.ofNullable(request.getHeader("referer"))
                    .flatMap(referer -> {
                        try {
                            return Optional.ofNullable(new URL(referer).getHost());
                        } catch (MalformedURLException exception) {
                            // Nothing to do
                        }
                        return Optional.empty();
                    });
            String redirectHostname;
            if (refererHostOpt.isPresent() && refererHostOpt.get().startsWith(project.getHostnameFromSubdomain())) {
                redirectHostname = project.getHostnameFromSubdomain();
            } else if (refererHostOpt.isPresent() && project.getHostnameFromDomain().isPresent() && refererHostOpt.get().startsWith(project.getHostnameFromDomain().get())) {
                redirectHostname = project.getHostnameFromDomain().get();
            } else {
                redirectHostname = project.getHostname();
            }
            if (clientSecretOpt.isPresent()) {
                Optional<UserModel> oauthUserOpt = keepSessionOnFailure(userOpt, () -> userStore.oauthCreateOrGet(
                        project.getProjectId(),
                        oauthMethodOpt.get(),
                        clientSecretOpt.get(),
                        Application.getUrlScheme(configApp) + redirectHostname + "/oauth",
                        oauthTokenOpt.get().getCode()));
                if (isSessionReplaced(project, userOpt, oauthUserOpt)) {
                    userOpt = oauthUserOpt;
                    createSession = true;
                }
            } else {
                log.trace("OAuth failed, oauth id {} with oauth provider present {} client secret present {}",
                        oauthTokenOpt.get().getId(), oauthMethodOpt.isPresent(), clientSecretOpt.isPresent());
            }
        }

        // Auto login using browser push token (if there is no other way to sign in)
        if (!userOpt.isPresent() && browserPushTokenOpt.isPresent()
                && projectStore.getProject(projectId, true)
                .filter(project -> project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods().getBrowserPush() == Boolean.TRUE)
                .isPresent()) {
            userOpt = userStore.getUserByIdentifier(
                    projectId,
                    UserStore.IdentifierType.BROWSER_PUSH,
                    browserPushTokenOpt.get());
            if (userOpt.isPresent()) {
                if (!Strings.isNullOrEmpty(userOpt.get().getPassword())
                        || !Strings.isNullOrEmpty(userOpt.get().getEmail())
                        || !Strings.isNullOrEmpty(userOpt.get().getSsoGuid())
                        || !isAdmitted(projectId, userOpt.get())) {
                    userOpt = Optional.empty();
                } else {
                    createSession = true;
                }
            }
        }

        // Auto login to auto-generated user tied to account holder.
        // Only do this when the account actually owns or is a teammate of the project,
        // otherwise any account-authenticated request to a foreign project would silently
        // promote the account holder to moderator on that project (e.g. via Login As).
        if (!userOpt.isPresent()) {
            Optional<AccountStore.Account> accountOpt = extendedPrincipalOpt
                    .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedAccountIdOpt)
                    .flatMap(accountId -> accountStore.getAccount(accountId, true));
            if (accountOpt.isPresent()
                    && (accountOpt.get().getProjectIds().contains(projectId)
                        || accountOpt.get().getExternalProjectIds().contains(projectId))) {
                userOpt = Optional.of(userStore.accountCreateOrGet(projectId, accountOpt.get()));
                createSession = true;
            }
        }

        if (createSession && userOpt.isPresent()) {
            UserSession session = userStore.createSession(
                    userOpt.get(),
                    Instant.now().plus(configUserResource.sessionExpiry()).getEpochSecond(),
                    authCookie.isHostCookie(cookieName));
            authCookie.setAuthCookie(request, response, USER_AUTH_COOKIE_NAME_PREFIX + projectId, session.getSessionId(), session.getTtlInEpochSec());
        }

        return userOpt;
    }

    /** A session that works must not be lost to a token that is outdated or refused */
    private static Optional<UserModel> keepSessionOnFailure(Optional<UserModel> sessionUserOpt, Supplier<Optional<UserModel>> signIn) {
        try {
            return signIn.get();
        } catch (ApiException ex) {
            if (sessionUserOpt.isEmpty()) {
                throw ex;
            }
            log.debug("Sign in failed, keeping existing session: {}", ex.getMessage());
            return Optional.empty();
        }
    }

    private static boolean isSessionReplaced(Project project, Optional<UserModel> sessionUserOpt, Optional<UserModel> signedInUserOpt) {
        if (sessionUserOpt.isEmpty() || signedInUserOpt.isEmpty()) {
            return signedInUserOpt.isPresent();
        }
        UserModel sessionUser = sessionUserOpt.get();
        UserModel signedInUser = signedInUserOpt.get();
        if (sessionUser.getUserId().equals(signedInUser.getUserId())) {
            // Linking the user just now may have revoked existing sessions
            return !Objects.equals(sessionUser.getAuthTokenValidityStart(), signedInUser.getAuthTokenValidityStart());
        }
        return ProjectAccess.isAdmitted(project, signedInUser);
    }

    private boolean isAccountEmail(String accountId, String email) {
        return accountStore.getAccount(accountId, true)
                .filter(account -> account.getEmailVerified() != Boolean.FALSE)
                .filter(account -> EmailUtil.isSameAddress(account.getEmail(), email))
                .isPresent();
    }

    private boolean isAdmitted(String projectId, UserModel user) {
        return projectStore.getProject(projectId, true)
                .map(project -> ProjectAccess.isAdmitted(project, user))
                .orElse(true);
    }

    /**
     * Whether a user that proved to own their email may sign in. Users created by an integration as the author of
     * imported content may only do so if they could have signed up with that email themselves.
     */
    public boolean tryAdmit(UserModel user) {
        if (!user.isImportedAuthorOnly()) {
            return true;
        }
        if (!canSignIn(user)) {
            log.info("Refused sign in of imported user {} projectId {}", user.getUserId(), user.getProjectId());
            return false;
        }
        userStore.admitImportedUser(user.getProjectId(), user.getUserId());
        return true;
    }

    /** Same as {@link #tryAdmit} without admitting the user yet. */
    public boolean canSignIn(UserModel user) {
        return !user.isImportedAuthorOnly()
                || projectStore.getProject(user.getProjectId(), true)
                .map(project -> ProjectAccess.canImportedUserSignIn(project, user))
                .orElse(false);
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(UserBindUtil.class).asEagerSingleton();
            }
        };
    }
}
