// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.base.Strings;
import com.google.common.base.Suppliers;
import com.google.common.collect.ImmutableSet;
import com.google.common.net.InetAddresses;
import com.google.inject.AbstractModule;
import com.google.inject.Module;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.NoDefaultValue;
import com.smotana.clearflask.api.model.Onboarding;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.*;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.store.AccountStore.AccountSession;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.UserStore.UserSession;
import com.smotana.clearflask.util.IpUtil;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.resource.AccountResource;
import com.smotana.clearflask.web.resource.UserResource;
import javax.inject.Inject;
import lombok.extern.slf4j.Slf4j;

import javax.annotation.Priority;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.ws.rs.Priorities;
import javax.ws.rs.container.ContainerRequestContext;
import javax.ws.rs.container.ContainerRequestFilter;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.Cookie;
import javax.ws.rs.core.HttpHeaders;
import javax.ws.rs.ext.Provider;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@Slf4j
@Provider
@Priority(Priorities.AUTHENTICATION)
public class AuthenticationFilter implements ContainerRequestFilter {
    public static final String EXTERNAL_API_AUTH_HEADER_NAME_TOKEN = "x-cf-token";
    public static final String EXTERNAL_API_AUTH_HEADER_NAME_CONNECT_TOKEN = "x-cf-connect-token";

    /** Session IDs are 32-character hex strings (UUID without dashes) */
    private static final Pattern SESSION_ID_PATTERN = Pattern.compile("^[a-f0-9]{32}$");
    private static final Pattern USER_SESSION_ID_PATTERN = Pattern.compile("^" + UserStore.HOST_COOKIE_SESSION_ID_PREFIX + "?[a-f0-9]{32}$");
    private static final ImmutableSet<String> SAFE_METHODS = ImmutableSet.of("GET", "HEAD", "OPTIONS");

    public interface Config {
        @NoDefaultValue
        String connectToken();
    }

    @Context
    private HttpServletRequest request;
    @Context
    protected HttpServletResponse response;
    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private Environment env;
    @Inject
    private SuperAdminPredicate superAdminPredicate;
    @Inject
    private AccountStore accountStore;
    @Inject
    private UserStore userStore;
    @Inject
    private IdeaStore ideaStore;
    @Inject
    private CommentStore commentStore;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private AuthCookie authCookie;
    @Inject
    private AdminEmailVerification adminEmailVerification;

    @Override
    public void filter(ContainerRequestContext requestContext) throws IOException {
        try {
            if (isCrossOriginWithSession(requestContext)) {
                log.info("Refusing cross-origin {} request carrying a session cookie", requestContext.getMethod());
                requestContext.abortWith(javax.ws.rs.core.Response.status(403)
                        .type(javax.ws.rs.core.MediaType.APPLICATION_JSON)
                        .entity(new com.smotana.clearflask.api.model.ErrorResponse("Cross-origin request not allowed"))
                        .build());
                return;
            }
            ExtendedSecurityContext securityContext = authenticate(requestContext);
            requestContext.setSecurityContext(securityContext);
            Optional<String> accountId = Optional.ofNullable(securityContext.getUserPrincipal())
                    .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedAccountIdOpt);
            if (accountId.isPresent()) {
                Optional<Account> account = accountStore.getAccount(accountId.get(), false);
                if (account.isPresent() && !adminEmailVerification.requiresVerification(account.get())) {
                    adminEmailVerification.onAdmitted(account.get());
                } else if (account.isPresent()
                        // Otherwise a super admin logged in as this account could not even switch back
                        && securityContext.getUserPrincipal().getAuthenticatedSuperAccountIdOpt().isEmpty()
                        && !allowsUnverifiedAccount(requestContext.getMethod(), requestContext.getUriInfo().getPath())) {
                    requestContext.abortWith(javax.ws.rs.core.Response.status(403)
                            .type(javax.ws.rs.core.MediaType.APPLICATION_JSON)
                            .entity(new com.smotana.clearflask.api.model.ErrorResponse("Verify your email address to continue."))
                            .build());
                }
            }
        } catch (Exception ex) {
            log.warn("Uncaught exception in Auth Filter", ex);
            throw ex;
        }
    }

    static boolean allowsUnverifiedAccount(String method, String path) {
        String normalized = path.replaceFirst("^/", "").replaceFirst("^api/", "").replaceFirst("/$", "");
        if ("GET".equals(method)) {
            // Viewing an invitation is public and grants nothing, accepting it is not allowed
            return java.util.Set.of("v1/admin/plan", "v1/legal", "v1/admin/account/invitation").contains(normalized);
        }
        if (!"POST".equals(method)) return false;
        return java.util.Set.of("v1/admin/account/bind", "v1/admin/account/login", "v1/admin/account/logout",
                "v1/admin/account/forgot", "v1/admin/account/password-reset",
                "v1/admin/account/email/verification", "v1/admin/account/email/verification/resend",
                // Public, and where those that cannot verify are told to go
                "v1/support/message").contains(normalized);
    }

    /**
     * Browsers attach session cookies to requests made by any sibling project subdomain regardless of SameSite, and
     * customers run arbitrary JS there. Clients that are not browsers send none of these headers and are unaffected.
     */
    private boolean isCrossOriginWithSession(ContainerRequestContext requestContext) {
        if (SAFE_METHODS.contains(Strings.nullToEmpty(requestContext.getMethod()))
                || !hasSessionCookie(requestContext)) {
            return false;
        }
        Optional<String> fetchSiteOpt = getHeaderParameter(requestContext, "Sec-Fetch-Site");
        boolean isCrossOrigin;
        if (fetchSiteOpt.isPresent()) {
            isCrossOrigin = !"same-origin".equals(fetchSiteOpt.get()) && !"none".equals(fetchSiteOpt.get());
        } else {
            // Browsers omit Sec-Fetch-Site over plain HTTP. Those deployments may sit behind a proxy that rewrites the
            // Host header and have SameSite=Strict cookies, so only compare the origin on secure deployments.
            boolean isSecureDeployment = !AccountResource.ACCOUNT_AUTH_COOKIE_NAME.equals(authCookie.wireName(AccountResource.ACCOUNT_AUTH_COOKIE_NAME));
            Optional<String> originOpt = getHeaderParameter(requestContext, "Origin");
            isCrossOrigin = isSecureDeployment && originOpt.isPresent() && !isOwnOrigin(requestContext, originOpt.get());
        }
        return isCrossOrigin && !getAccountByApiKey(requestContext).isPresent();
    }

    private boolean hasSessionCookie(ContainerRequestContext requestContext) {
        String accountCookieName = authCookie.wireName(AccountResource.ACCOUNT_AUTH_COOKIE_NAME);
        String superAdminCookieName = authCookie.wireName(AccountResource.SUPER_ADMIN_AUTH_COOKIE_NAME);
        String userCookiePrefix = authCookie.wireName(UserResource.USER_AUTH_COOKIE_NAME_PREFIX);
        return getCookies(requestContext).keySet().stream().anyMatch(name -> name.equals(accountCookieName)
                || name.equals(superAdminCookieName)
                || name.startsWith(userCookiePrefix)
                || name.startsWith(UserResource.USER_AUTH_COOKIE_NAME_PREFIX));
    }

    /** Compares hostnames only, proxies commonly drop the port from the Host header. */
    private boolean isOwnOrigin(ContainerRequestContext requestContext, String origin) {
        Optional<String> originHostOpt = parseHostname(origin);
        return originHostOpt.isPresent() && Stream.of(
                        getHeaderParameter(requestContext, "Host"),
                        getHeaderParameter(requestContext, "X-Forwarded-Host").map(hosts -> hosts.split(",")[0].trim()),
                        Optional.ofNullable(Strings.emptyToNull(configApp.domain())))
                .flatMap(Optional::stream)
                .flatMap(host -> parseHostname("https://" + host).stream())
                .anyMatch(originHostOpt.get()::equalsIgnoreCase);
    }

    private static Optional<String> parseHostname(String url) {
        try {
            return Optional.ofNullable(Strings.emptyToNull(new URL(url).getHost()));
        } catch (MalformedURLException ex) {
            // An opaque origin is sent as "null"
            return Optional.empty();
        }
    }

    private ExtendedSecurityContext authenticate(ContainerRequestContext requestContext) throws IOException {
        Optional<Account> accountByApiKey = getAccountByApiKey(requestContext);
        Optional<AccountSession> accountSessionOpt = getAccountSessionForCookieName(requestContext, AccountResource.ACCOUNT_AUTH_COOKIE_NAME);
        Optional<AccountSession> superAccountSessionOpt = getAccountSessionForCookieName(requestContext, AccountResource.SUPER_ADMIN_AUTH_COOKIE_NAME);

        Optional<String> authenticatedSuperAccountIdOpt = accountByApiKey
                .filter(account -> !Boolean.FALSE.equals(account.getEmailVerified()))
                .filter(account -> superAdminPredicate.isEmailSuperAdmin(account.getEmail()))
                .map(Account::getAccountId)
                .or(() -> superAccountSessionOpt
                        .filter(session -> superAdminPredicate.isEmailSuperAdmin(session.getEmail()))
                        .filter(session -> accountStore.getAccount(session.getAccountId(), false)
                                .map(account -> !Boolean.FALSE.equals(account.getEmailVerified())).orElse(false))
                        .map(AccountSession::getAccountId));
        // A deleted impersonated account can leave only the verified superadmin session.
        // Keep a valid regular identity first so impersonation retains its project scope.
        Optional<String> authenticatedAccountIdOpt = accountByApiKey.map(Account::getAccountId)
                .or(() -> accountSessionOpt.map(AccountSession::getAccountId))
                .or(() -> authenticatedSuperAccountIdOpt);
        Optional<UserSession> userSessionOpt = getPathParameter(requestContext, "projectId")
                .or(() -> getPathParameter(requestContext, "slug")
                        .flatMap(slug -> projectStore.getProjectBySlug(slug, true)
                                .map(Project::getProjectId)))
                .flatMap(projectId -> authenticateUserCookie(userStore, authCookie, getCookies(requestContext), projectId)
                        .filter(session -> !isForeignHost(projectId)));

        // Sessions can outlive their user, several roles are checked per request
        Supplier<Optional<UserModel>> userSupplier = Suppliers.memoize(() -> userSessionOpt
                .flatMap(session -> userStore.getUser(session.getProjectId(), session.getUserId())));
        Optional<UserSession> authenticatedUserSessionOpt = userSessionOpt
                .filter(session -> isAdmitted(session, userSupplier));
        Supplier<Optional<UserModel>> sessionUser = () -> authenticatedUserSessionOpt.flatMap(session -> userSupplier.get());

        return ExtendedSecurityContext.create(
                IpUtil.getRemoteIp(request, env),
                authenticatedAccountIdOpt,
                authenticatedSuperAccountIdOpt,
                authenticatedUserSessionOpt,
                accountSessionOpt,
                superAccountSessionOpt,
                role -> hasRole(role, authenticatedAccountIdOpt, authenticatedSuperAccountIdOpt, authenticatedUserSessionOpt, sessionUser, requestContext),
                requestContext);
    }

    private Optional<AccountSession> getAccountSessionForCookieName(ContainerRequestContext requestContext, String cookieName) {
        return Optional.ofNullable(getCookies(requestContext).get(authCookie.wireName(cookieName)))
                .map(Cookie::getValue)
                .filter(this::isValidSessionId)
                .flatMap(accountStore::getSession);
    }

    /**
     * Validate session ID format to prevent injection attacks.
     * Session IDs should be 32-character lowercase hex strings.
     */
    private boolean isValidSessionId(String sessionId) {
        if (sessionId == null || !SESSION_ID_PATTERN.matcher(sessionId).matches()) {
            // Anyone can send these, warnings would crowd out others in alert emails
            log.debug("Invalid session ID format received: {}",
                    sessionId == null ? "null" : sessionId.substring(0, Math.min(10, sessionId.length())) + "...");
            return false;
        }
        return true;
    }

    private Optional<Account> getAccountByApiKey(ContainerRequestContext requestContext) {
        return getHeaderParameter(requestContext, EXTERNAL_API_AUTH_HEADER_NAME_TOKEN)
                .flatMap(accountStore::getAccountByApiKey);
    }

    private boolean isAdmitted(UserSession userSession, Supplier<Optional<UserModel>> userSupplier) {
        return projectStore.getProject(userSession.getProjectId(), true)
                // The cache also remembers missing projects, this one may have just been created by another server
                .or(() -> projectStore.getProject(userSession.getProjectId(), false))
                // Sessions outlive their project
                .filter(project -> !project.isDeleting())
                .filter(project -> !ProjectAccess.isPrivate(project)
                        || userSupplier.get()
                        .filter(user -> ProjectAccess.isAdmitted(project, user))
                        .isPresent())
                .isPresent();
    }

    /**
     * A hostname can change hands while browsers still hold the previous project's sessions for it. A hostname leading
     * nowhere is foreign too, a page of its last project may still be open. The exceptions are the dashboard and
     * internal hosts, which never belong to a project. Self-host may serve several projects from any hostname.
     */
    private boolean isForeignHost(String projectId) {
        if (env.isSelfHostLike() || Strings.isNullOrEmpty(request.getServerName())) {
            return false;
        }
        String host = request.getServerName().toLowerCase(Locale.ROOT).replaceFirst("\\.$", "");
        if (host.equals(configApp.domain()) || host.indexOf('.') == -1 || InetAddresses.isUriInetAddress(host)) {
            return false;
        }
        return !projectStore.getProjectBySlug(host, true)
                .map(Project::getProjectId)
                .filter(projectId::equals)
                .isPresent();
    }

    /**
     * TODO Kind of a hack, authenticate* methods should be refactored out to a separate singleton class
     */
    public static Optional<UserSession> authenticateUserCookie(UserStore userStore, AuthCookie authCookie, Map<String, Cookie> cookies, String projectId) {
        String cookieName = UserResource.USER_AUTH_COOKIE_NAME_PREFIX + projectId;
        String wireName = authCookie.wireName(cookieName);
        Cookie cookie = cookies.get(wireName);
        if (cookie == null && !cookieName.equals(wireName)) {
            // Keeps users signed in that hold a cookie from before the __Host- prefix, or from before secure cookies were
            // turned on. UserBindUtil moves them over. Sessions issued for a prefixed cookie are refused here as the
            // plain name can be planted by a sibling subdomain.
            // TODO Remove once sessions from before have all expired, UserResource.Config.sessionExpiry after release
            cookie = cookies.get(cookieName);
            if (cookie != null && Strings.nullToEmpty(cookie.getValue()).startsWith(UserStore.HOST_COOKIE_SESSION_ID_PREFIX)) {
                return Optional.empty();
            }
        }
        if (cookie == null) {
            return Optional.empty();
        }

        String sessionId = cookie.getValue();
        if (sessionId == null || !USER_SESSION_ID_PATTERN.matcher(sessionId).matches()) {
            log.debug("Invalid user session ID format received: {}",
                    sessionId == null ? "null" : sessionId.substring(0, Math.min(10, sessionId.length())) + "...");
            return Optional.empty();
        }

        return userStore.getSession(sessionId)
                // The cookie is client-supplied, its name says nothing about the project the session was issued for
                .filter(session -> projectId.equals(session.getProjectId()));
    }

    private boolean hasRole(String role, Optional<String> authenticatedAccountIdOpt, Optional<String> authenticatedSuperAccountIdOpt, Optional<UserSession> authenticatedUserSessionOpt, Supplier<Optional<UserModel>> sessionUser, ContainerRequestContext requestContext) {

        boolean hasRole = hasRoleInternal(role, authenticatedAccountIdOpt, authenticatedSuperAccountIdOpt, authenticatedUserSessionOpt, sessionUser, requestContext);
        if (hasRole) {
            log.debug("User does have role {}", role);
        } else {
            log.debug("User doesn't have role {}", role);
        }
        return hasRole;
    }

    private boolean hasRoleInternal(String role, Optional<String> authenticatedAccountIdOpt, Optional<String> authenticatedSuperAccountIdOpt, Optional<UserSession> authenticatedUserSessionOpt, Supplier<Optional<UserModel>> sessionUser, ContainerRequestContext requestContext) {
        Optional<String> pathParamProjectIdOpt = getPathParameter(requestContext, "projectId");

        log.trace("hasRole role {} accountId {} superAccountIdOpt {} userIdOpt {} userProjectIdOpt {} projectIdParam {}",
                role, authenticatedAccountIdOpt, authenticatedSuperAccountIdOpt,
                authenticatedUserSessionOpt.map(UserSession::getUserId),
                authenticatedUserSessionOpt.map(UserSession::getProjectId),
                pathParamProjectIdOpt);

        if (pathParamProjectIdOpt.isPresent() && authenticatedUserSessionOpt.isPresent()
                && !authenticatedUserSessionOpt.get().getProjectId().equals(pathParamProjectIdOpt.get())) {
            log.warn("Potential attack attempt, projectId {} in path param mismatches user {} session projectId {} for method {}",
                    pathParamProjectIdOpt.get(), authenticatedUserSessionOpt.get().getUserId(), authenticatedUserSessionOpt.get().getProjectId(), requestContext.getMethod());
            return false;
        }

        Optional<String> pathParamIdeaIdOpt;
        Optional<String> pathParamCommentIdOpt;
        Optional<Project> projectOpt;
        Account authenticatedAccount;
        switch (role) {
            case Role.SUPER_ADMIN:
                return authenticatedSuperAccountIdOpt.isPresent();
            case Role.CONNECT:
                Optional<String> headerConnectToken = getHeaderParameter(requestContext, EXTERNAL_API_AUTH_HEADER_NAME_CONNECT_TOKEN);
                return headerConnectToken.isPresent()
                        && config.connectToken().equals(headerConnectToken.get());
            case Role.ADMINISTRATOR_ACTIVE:
            case Role.ADMINISTRATOR:
                if (!authenticatedAccountIdOpt.isPresent()) {
                    log.trace("Role {} missing account", role);
                    return false;
                }
                if (Role.ADMINISTRATOR.equals(role)) {
                    return true;
                }

                // From here on just checking the _ACTIVE portion

                authenticatedAccount = accountStore.getAccount(authenticatedAccountIdOpt.get(), true).get();
                if (!Billing.SUBSCRIPTION_STATUS_ACTIVE_ENUMS.contains(authenticatedAccount.getStatus())) {
                    log.trace("Role {} inactive subscription", role);
                    return false;
                }
                return true;
            case Role.PROJECT_ADMIN_ACTIVE:
            case Role.PROJECT_ADMIN:
                if (!pathParamProjectIdOpt.isPresent()) {
                    log.trace("Role {} missing project id", role);
                    return false;
                }
                if (!authenticatedAccountIdOpt.isPresent()) {
                    log.trace("Role {} missing account", role);
                    return false;
                }
                projectOpt = projectStore.getProject(pathParamProjectIdOpt.get(), true);
                if (!projectOpt.isPresent()) {
                    log.trace("Role {} missing project with id {}", role, pathParamProjectIdOpt.get());
                    return false;
                }
                if (!projectOpt.get().isAdmin(authenticatedAccountIdOpt.get())) {
                    log.trace("Role {} is not an admin of project {}", role, pathParamProjectIdOpt.get());
                    return false;
                }
                if (Role.PROJECT_ADMIN.equals(role)) {
                    return true;
                }

                // From here on just checking the _ACTIVE portion

                Optional<Account> accountOwnerOpt = accountStore.getAccount(projectOpt.get().getAccountId(), true);
                if (!accountOwnerOpt.isPresent()) {
                    log.warn("Role {} cannot find account {} given project id {}",
                            role, projectOpt.get().getAccountId(), pathParamProjectIdOpt.get());
                    return false;
                }

                if (!Billing.SUBSCRIPTION_STATUS_ACTIVE_ENUMS.contains(accountOwnerOpt.get().getStatus())) {
                    log.trace("Role {} inactive subscription", role);
                    return false;
                }
                return true;
            case Role.PROJECT_OWNER_ACTIVE:
            case Role.PROJECT_OWNER:
                if (!pathParamProjectIdOpt.isPresent()) {
                    log.trace("Role {} missing project id", role);
                    return false;
                }
                if (!authenticatedAccountIdOpt.isPresent()) {
                    log.trace("Role {} missing account", role);
                    return false;
                }
                authenticatedAccount = accountStore.getAccount(authenticatedAccountIdOpt.get(), true).get();
                if (authenticatedAccount.getProjectIds().stream().noneMatch(pathParamProjectIdOpt.get()::equals)) {
                    log.trace("Role {} doesn't own project", role);
                    return false;
                }
                if (Role.PROJECT_OWNER.equals(role)) {
                    return true;
                }

                // From here on just checking the _ACTIVE portion

                if (!Billing.SUBSCRIPTION_STATUS_ACTIVE_ENUMS.contains(authenticatedAccount.getStatus())) {
                    log.trace("Role {} inactive subscription", role);
                    return false;
                }
                return true;
            case Role.PROJECT_ANON:
                if (!pathParamProjectIdOpt.isPresent()) {
                    log.warn("Possible misconfiguration, role {} requested, but no projectId path param found in {}",
                            role, requestContext.getUriInfo().getRequestUri());
                    return false;
                }
                projectOpt = projectStore.getProject(pathParamProjectIdOpt.get(), true);
                if (projectOpt.isPresent() && projectOpt.get().isDeleting()) {
                    log.trace("Role {} missing project", role);
                    return false;
                }
                if (projectOpt.isPresent() && Onboarding.VisibilityEnum.PUBLIC.equals(projectOpt.get()
                        .getVersionedConfigAdmin()
                        .getConfig()
                        .getUsers()
                        .getOnboarding()
                        .getVisibility())) {
                    return true;
                }
                // Notably by API key, there is no portal user then
                if (projectOpt.isPresent() && authenticatedAccountIdOpt.filter(projectOpt.get()::isAdmin).isPresent()) {
                    return true;
                }
                return authenticatedUserSessionOpt.isPresent()
                        && authenticatedUserSessionOpt.get().getProjectId().equals(pathParamProjectIdOpt.get())
                        && sessionUser.get().isPresent();
            case Role.PROJECT_MODERATOR:
            case Role.PROJECT_MODERATOR_ACTIVE:
                if (!authenticatedUserSessionOpt.isPresent()) {
                    log.trace("Role {} with no user", role);
                    return false;
                }
                if (!pathParamProjectIdOpt.isPresent()) {
                    log.trace("Role {} with no path param", role);
                    return false;
                }
                if (!authenticatedUserSessionOpt.get().getProjectId().equals(pathParamProjectIdOpt.get())) {
                    log.trace("Role {} with user {} project {} not matching project {}",
                            role, authenticatedUserSessionOpt.get().getUserId(), authenticatedUserSessionOpt.get().getProjectId(), pathParamProjectIdOpt.get());
                    return false;
                }
                // Check the user record rather than the isMod snapshot taken when the session was created: a
                // demoted moderator or removed teammate would otherwise keep moderator rights for the life of the
                // session (up to 300 days, auto-renewed).
                boolean isMod = sessionUser.get()
                        .map(UserStore.UserModel::getIsMod)
                        .orElse(Boolean.FALSE) == Boolean.TRUE;
                if (!isMod) {
                    log.trace("Role {} with user {} not being a mod", role, authenticatedUserSessionOpt.get().getUserId());
                    return false;
                }
                if (Role.PROJECT_MODERATOR.equals(role)) {
                    return true;
                }

                // From here on just checking the _ACTIVE portion

                Optional<Account> projectAccountOpt = projectStore.getProject(pathParamProjectIdOpt.get(), true)
                        .map(Project::getAccountId)
                        .flatMap(accountId -> accountStore.getAccount(accountId, true));
                if (!projectAccountOpt.isPresent()) {
                    log.trace("Role {} missing account from projectId {}", role, pathParamProjectIdOpt.get());
                    return false;
                }
                if (!Billing.SUBSCRIPTION_STATUS_ACTIVE_ENUMS.contains(projectAccountOpt.get().getStatus())) {
                    log.trace("Role {} with inactive account status {}", role, projectAccountOpt.get().getStatus());
                    return false;
                }
                return true;
            case Role.PROJECT_USER:
                return authenticatedUserSessionOpt.isPresent() && pathParamProjectIdOpt.isPresent()
                        && authenticatedUserSessionOpt.get().getProjectId().equals(pathParamProjectIdOpt.get())
                        && sessionUser.get().isPresent();
            case Role.IDEA_OWNER:
                pathParamIdeaIdOpt = getPathParameter(requestContext, "ideaId");
                if (!authenticatedUserSessionOpt.isPresent() || !pathParamIdeaIdOpt.isPresent()) {
                    log.trace("Role {} missing path param idea id", role);
                    return false;
                }
                Optional<IdeaStore.IdeaModel> idea = ideaStore.getIdea(authenticatedUserSessionOpt.get().getProjectId(), pathParamIdeaIdOpt.get());
                return idea.isPresent() && sessionUser.get().isPresent() && idea.get().getAuthorUserId().equals(authenticatedUserSessionOpt.get().getUserId());
            case Role.COMMENT_OWNER:
                pathParamIdeaIdOpt = getPathParameter(requestContext, "ideaId");
                pathParamCommentIdOpt = getPathParameter(requestContext, "commentId");
                if (!authenticatedUserSessionOpt.isPresent()) {
                    log.trace("Role {} missing user session", role);
                    return false;
                }
                if (!pathParamIdeaIdOpt.isPresent()) {
                    log.trace("Role {} missing path param idea id", role);
                    return false;
                }
                if (!pathParamCommentIdOpt.isPresent()) {
                    log.trace("Role {} missing path param comment id", role);
                    return false;
                }
                Optional<CommentStore.CommentModel> comment = commentStore.getComment(authenticatedUserSessionOpt.get().getProjectId(), pathParamIdeaIdOpt.get(), pathParamCommentIdOpt.get());
                return comment.isPresent() && sessionUser.get().isPresent() && comment.get().getAuthorUserId().equals(authenticatedUserSessionOpt.get().getUserId());
            default:
                log.warn("Unknown role {}", role);
                return false;
        }
    }

    private Optional<String> getPathParameter(ContainerRequestContext requestContext, String name) {
        List<String> params = requestContext.getUriInfo().getPathParameters().get(name);
        if (params == null || params.size() != 1) {
            return Optional.empty();
        }
        return Optional.ofNullable(Strings.emptyToNull(params.get(0)));
    }

    private Map<String, Cookie> getCookies(ContainerRequestContext requestContext) {
        return CookieHeader.parse(requestContext.getHeaders().get(HttpHeaders.COOKIE));
    }

    private Optional<String> getHeaderParameter(ContainerRequestContext requestContext, String name) {
        return Optional.ofNullable(Strings.emptyToNull(requestContext.getHeaderString(name)));
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(AuthenticationFilter.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
