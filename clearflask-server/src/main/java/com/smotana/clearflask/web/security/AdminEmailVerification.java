// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.ErrorResponse;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.core.push.message.OnAdminEmailVerification;
import com.smotana.clearflask.core.push.provider.EmailService;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.store.TokenVerifyStore;
import com.smotana.clearflask.util.AdminEmailIdentity;
import com.smotana.clearflask.web.ApiException;
import lombok.extern.slf4j.Slf4j;

import javax.ws.rs.WebApplicationException;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

@Slf4j
@Singleton
public class AdminEmailVerification {
    public enum Mode { off, optional, mandatory }
    public interface Config {
        @DefaultValue("mandatory") String mode();
        @DefaultValue("PT1M") Duration resendCooldown();
        /** Optional trusted application origin, including scheme (useful for local SMTP testing). */
        @DefaultValue("") String origin();
    }
    private static final String PURPOSE = "adminEmailVerification";
    @Inject private Config config;
    @Inject private AccountStore accounts;
    @Inject private TokenVerifyStore tokens;
    @Inject private EmailService emailService;
    @Inject private Environment env;
    @Inject private OnAdminEmailVerification email;

    @Inject private void validate() { mode(); }

    public Mode mode() {
        Mode mode = configuredMode();
        // One-click installs start without a mail server and only let their administrator sign up
        return mode == Mode.mandatory && env.isPlatform() && !emailService.isConfigured() ? Mode.optional : mode;
    }

    private Mode configuredMode() { return Mode.valueOf(config.mode().toLowerCase(Locale.ROOT)); }

    public boolean requiresVerification(Account account) {
        // Only accounts created under mandatory policy are gated; config changes preserve existing access.
        return mode() == Mode.mandatory && isGatedAtSignup(account);
    }

    private static boolean isGatedAtSignup(Account account) {
        return Boolean.TRUE.equals(account.getEmailVerificationRequiredAtSignup())
                && !Boolean.TRUE.equals(account.getEmailVerified());
    }

    /**
     * Called when an account is let in. An account let in for the lack of a mail server keeps its access once there is
     * one, its address may not even be able to receive mail.
     */
    public void onAdmitted(Account account) {
        if (!isGatedAtSignup(account) || !isWaivedWithoutMailServer()) return;
        try {
            accounts.waiveEmailVerification(account.getAccountId());
        } catch (Exception ex) {
            log.warn("Unable to waive email verification for account {}", account.getAccountId(), ex);
        }
    }

    private boolean isWaivedWithoutMailServer() {
        return configuredMode() == Mode.mandatory && mode() != Mode.mandatory;
    }

    public Account send(Account account) {
        if (Boolean.TRUE.equals(account.getEmailVerified())) return account;
        if (!emailService.isEnabled()) throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "Email delivery is disabled. Contact your ClearFlask administrator.");
        long now = Instant.now().getEpochSecond();
        long next = Instant.now().plus(config.resendCooldown()).getEpochSecond();
        if (accounts.claimEmailVerificationSend(account.getAccountId(), account.getEmail(), now, next).isEmpty()) {
            Account latest = accounts.getAccount(account.getAccountId(), false)
                    .orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED));
            if (Boolean.TRUE.equals(latest.getEmailVerified())) return latest;
            long retry = Math.max(1, (latest.getEmailVerificationResendAfter() == null ? next : latest.getEmailVerificationResendAfter()) - now);
            throw new WebApplicationException(Response.status(429).type(MediaType.APPLICATION_JSON)
                    .header("Retry-After", retry)
                    .entity(new ErrorResponse("Please wait before requesting another verification email.")).build());
        }
        try {
            TokenVerifyStore.Token token = tokens.createToken(PURPOSE, account.getAccountId(), AdminEmailIdentity.canonical(account.getEmail()));
            emailService.send(email.email(account, account.getAccountId() + ":" + token.getToken(), config.origin()));
            accounts.finishEmailVerificationSend(account.getAccountId(), next, true);
        } catch (Exception ex) {
            accounts.finishEmailVerificationSend(account.getAccountId(), next, false);
            log.warn("Unable to send admin verification email for account {} ({})", account.getAccountId(), ex.getClass().getSimpleName());
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, emailService.isConfigured()
                    ? "We could not send the verification email. Please try again."
                    : "We could not send the verification email, outgoing email is not configured on this installation.");
        }
        return accounts.getAccount(account.getAccountId(), false)
                .orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED));
    }

    public Account afterSignup(Account account) {
        if (mode() == Mode.off) return account;
        try { return send(account); }
        catch (Exception ex) {
            // Keep the created account recoverable if SMTP fails; the verification screen offers retry.
            return accounts.getAccount(account.getAccountId(), false).orElse(account);
        }
    }

    public Account verify(Account account, String compoundToken) {
        if (compoundToken == null || compoundToken.length() > 1000) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Invalid verification link. Request a new email.");
        }
        int split = compoundToken.indexOf(':');
        if (split < 1 || !compoundToken.substring(0, split).equals(account.getAccountId())) {
            throw new ApiException(Response.Status.FORBIDDEN, "Sign in to the account that requested this verification email.");
        }
        if (Boolean.TRUE.equals(account.getEmailVerified())) return account;
        if (!tokens.useToken(compoundToken.substring(split + 1), PURPOSE, account.getAccountId(), AdminEmailIdentity.canonical(account.getEmail()))) {
            throw new ApiException(Response.Status.BAD_REQUEST, "This verification link is invalid or expired. Request a new email.");
        }
        return accounts.verifyEmail(account.getAccountId(), account.getEmail());
    }

    public static Module module() {
        return new AbstractModule() {
            @Override protected void configure() {
                bind(AdminEmailVerification.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                install(OnAdminEmailVerification.module());
            }
        };
    }
}
