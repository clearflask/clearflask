// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.provider;

import com.amazonaws.services.simpleemailv2.AmazonSimpleEmailServiceV2;
import com.amazonaws.services.simpleemailv2.model.AccountSuspendedException;
import com.amazonaws.services.simpleemailv2.model.BadRequestException;
import com.amazonaws.services.simpleemailv2.model.Body;
import com.amazonaws.services.simpleemailv2.model.Content;
import com.amazonaws.services.simpleemailv2.model.Destination;
import com.amazonaws.services.simpleemailv2.model.EmailContent;
import com.amazonaws.services.simpleemailv2.model.LimitExceededException;
import com.amazonaws.services.simpleemailv2.model.MailFromDomainNotVerifiedException;
import com.amazonaws.services.simpleemailv2.model.Message;
import com.amazonaws.services.simpleemailv2.model.MessageRejectedException;
import com.amazonaws.services.simpleemailv2.model.MessageTag;
import com.amazonaws.services.simpleemailv2.model.NotFoundException;
import com.amazonaws.services.simpleemailv2.model.SendEmailRequest;
import com.amazonaws.services.simpleemailv2.model.SendEmailResult;
import com.amazonaws.services.simpleemailv2.model.SendingPausedException;
import com.amazonaws.services.simpleemailv2.model.TooManyRequestsException;
import com.google.common.base.Charsets;
import com.google.common.base.Enums;
import com.google.common.base.Strings;
import com.google.common.base.Throwables;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;
import com.google.common.util.concurrent.GuavaRateLimiters;
import com.google.common.util.concurrent.RateLimiter;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Provider;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.web.Application;
import lombok.extern.slf4j.Slf4j;
import org.simplejavamail.MailException;
import org.simplejavamail.email.EmailBuilder;
import org.simplejavamail.email.EmailPopulatingBuilder;
import org.simplejavamail.mailer.Mailer;
import org.simplejavamail.mailer.MailerBuilder;
import org.simplejavamail.mailer.config.TransportStrategy;
import rx.Observable;

import javax.mail.internet.InternetAddress;
import java.io.UnsupportedEncodingException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

@Slf4j
@Singleton
public class EmailServiceImpl extends ManagedService implements EmailService {

    private static final Set<String> ADMIN_SECURITY_TYPES = ImmutableSet.of("ADMIN_EMAIL_VERIFICATION", "ADMIN_FORGOT_PASSWORD");
    private static final String PORTAL_LOGIN_TYPE = "EMAIL_VERIFY";
    private static final Set<String> PORTAL_SECURITY_TYPES = ImmutableSet.of(PORTAL_LOGIN_TYPE, "FORGOT_PASSWORD");
    private static final String BROADCAST_TYPE = "POST_CREATED";

    public interface Config {
        @DefaultValue("true")
        boolean enabled();

        /**
         * Valid options: ses smtp
         */
        @DefaultValue("ses")
        String useService();

        @DefaultValue("support")
        String fromEmailLocalPart();

        @DefaultValue("")
        String fromEmailDomainOverride();

        @DefaultValue("ClearFlask")
        String emailDisplayName();

        /**
         * Applies separately to admin security emails, portal login emails and all other emails, so that none of them can
         * use up the allowance of another.
         */
        @DefaultValue("0.1")
        double rateLimitPerSecond();

        Observable<Double> rateLimitPerSecondObservable();

        @DefaultValue("P1D")
        Duration rateLimitCapacity();

        Observable<Duration> rateLimitCapacityObservable();

        /**
         * Share of the rate limit a single project or account may use; zero to disable. Not applied when self-hosting.
         */
        @DefaultValue("0.5")
        double projectRateLimitShare();

        Observable<Double> projectRateLimitShareObservable();

        /**
         * New post notifications a single project may send per day; zero to disable. Not applied when self-hosting.
         */
        @DefaultValue("10000")
        int projectBroadcastDailyLimit();

        Observable<Integer> projectBroadcastDailyLimitObservable();

        /**
         * Portal login and signup emails a single recipient may receive per hour across all projects; zero to disable.
         */
        @DefaultValue("10")
        int recipientLoginHourlyLimit();

        Observable<Integer> recipientLoginHourlyLimitObservable();

        @DefaultValue(value = "TRIAL_ENDING,TRIAL_ENDED,ACCOUNT_SIGNUP,INVOICE_PAYMENT_SUCCESS,PAYMENT_FAILURE,WEEKLY_DIGEST,PROJECT_DELETION_IMMINENT", innerType = String.class)
        List<String> bccOnTagTypes();

        @DefaultValue(value = "", innerType = String.class)
        List<String> bccEmails();

        /**
         * Valid options: TransportStrategy
         */
        @DefaultValue("SMTP_TLS")
        String smtpStrategy();

        @DefaultValue("localhost")
        String smtpHost();

        @DefaultValue("587")
        int smtpPort();

        @DefaultValue("")
        String smtpUser();

        @DefaultValue("")
        String smtpPassword();

        @DefaultValue("TLSv1.2")
        String smtpTlsProtocols();

        Observable<String> smtpHostObservable();

        Observable<Integer> smtpPortObservable();

        Observable<String> smtpUserObservable();

        Observable<String> smtpPasswordObservable();

        Observable<String> smtpStrategyObservable();

        Observable<String> smtpTlsProtocolsObservable();
    }

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private Provider<AmazonSimpleEmailServiceV2> sesProvider;
    @Inject
    private GuavaRateLimiters guavaRateLimiters;
    @Inject
    private Environment env;

    private volatile RateLimiter rateLimiter;
    private volatile RateLimiter adminSecurityRateLimiter;
    private volatile RateLimiter portalSecurityRateLimiter;
    private final Cache<String, RateLimiter> keyedRateLimiters = CacheBuilder.newBuilder()
            .expireAfterAccess(1, TimeUnit.DAYS)
            .maximumSize(100_000)
            .build();
    private final ThreadPoolExecutor smtpExecutor = createSmtpExecutor();
    private volatile Optional<Mailer> smtpOpt = Optional.empty();

    @Inject
    private void setup() {
        config.rateLimitCapacityObservable().subscribe(c -> createRateLimiters(Duration.ofMinutes(1)));
        createRateLimiters(Duration.ofMinutes(10));

        config.rateLimitPerSecondObservable().subscribe(rateLimitPerSecond -> {
            rateLimiter.setRate(rateLimitPerSecond);
            adminSecurityRateLimiter.setRate(rateLimitPerSecond);
            portalSecurityRateLimiter.setRate(rateLimitPerSecond);
            keyedRateLimiters.invalidateAll();
        });
        config.projectRateLimitShareObservable().subscribe(v -> keyedRateLimiters.invalidateAll());
        config.projectBroadcastDailyLimitObservable().subscribe(v -> keyedRateLimiters.invalidateAll());
        config.recipientLoginHourlyLimitObservable().subscribe(v -> keyedRateLimiters.invalidateAll());

        config.smtpHostObservable().subscribe(host -> smtpOpt = Optional.empty());
        config.smtpPortObservable().subscribe(port -> smtpOpt = Optional.empty());
        config.smtpUserObservable().subscribe(user -> smtpOpt = Optional.empty());
        config.smtpPasswordObservable().subscribe(pass -> smtpOpt = Optional.empty());
        config.smtpStrategyObservable().subscribe(strategy -> smtpOpt = Optional.empty());
        config.smtpTlsProtocolsObservable().subscribe(protos -> smtpOpt = Optional.empty());
    }

    private void createRateLimiters(Duration precharged) {
        rateLimiter = createRateLimiter(precharged);
        adminSecurityRateLimiter = createRateLimiter(precharged);
        portalSecurityRateLimiter = createRateLimiter(precharged);
        keyedRateLimiters.invalidateAll();
    }

    private RateLimiter createRateLimiter(Duration precharged) {
        return guavaRateLimiters.create(
                config.rateLimitPerSecond(),
                config.rateLimitCapacity().getSeconds(),
                precharged.getSeconds());
    }

    private static ThreadPoolExecutor createSmtpExecutor() {
        // Emails are sent from background threads, let those wait rather than drop emails if the server is slow
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                4, 4, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(1000),
                new ThreadFactoryBuilder().setNameFormat("EmailServiceImpl-smtp-%d").setDaemon(true).build(),
                new ThreadPoolExecutor.CallerRunsPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    @Override
    protected void serviceStop() throws Exception {
        smtpExecutor.shutdown();
        smtpExecutor.awaitTermination(30, TimeUnit.SECONDS);
    }

    private boolean tryAcquire(Email email) {
        if (ADMIN_SECURITY_TYPES.contains(email.getTypeTag())) {
            return adminSecurityRateLimiter.tryAcquire();
        }
        boolean portalSecurity = PORTAL_SECURITY_TYPES.contains(email.getTypeTag());

        int recipientLimit = config.recipientLoginHourlyLimit();
        if (PORTAL_LOGIN_TYPE.equals(email.getTypeTag()) && recipientLimit > 0
                && !tryAcquireKeyed("recipient-" + email.getToAddress().toLowerCase(Locale.ROOT), recipientLimit / 3600d, Duration.ofHours(1))) {
            return false;
        }
        int broadcastLimit = config.projectBroadcastDailyLimit();
        if (BROADCAST_TYPE.equals(email.getTypeTag()) && broadcastLimit > 0 && !env.isSelfHostLike()
                && !tryAcquireKeyed("broadcast-" + email.getProjectOrAccountId(), broadcastLimit / 86400d, Duration.ofDays(1))) {
            return false;
        }
        double projectShare = config.projectRateLimitShare();
        if (projectShare > 0 && !env.isSelfHostLike()
                && !tryAcquireKeyed((portalSecurity ? "portal-" : "project-") + email.getProjectOrAccountId(),
                config.rateLimitPerSecond() * projectShare, config.rateLimitCapacity())) {
            return false;
        }
        return (portalSecurity ? portalSecurityRateLimiter : rateLimiter).tryAcquire();
    }

    private boolean tryAcquireKeyed(String key, double permitsPerSecond, Duration capacity) {
        try {
            return keyedRateLimiters.get(key, () -> guavaRateLimiters.create(
                    permitsPerSecond, capacity.getSeconds(), capacity.getSeconds())).tryAcquire();
        } catch (ExecutionException ex) {
            throw new RuntimeException(ex);
        }
    }

    @Override
    public boolean isEnabled() { return config.enabled(); }

    @Override
    public void send(Email email) {
        boolean verification = "ADMIN_EMAIL_VERIFICATION".equals(email.getTypeTag());
        if (!config.enabled()) {
            if (verification) throw new IllegalStateException("Email delivery is disabled");
            log.debug("Not enabled, skipping");
            return;
        }

        if (!tryAcquire(email)) {
            if (verification) throw new IllegalStateException("Email delivery is rate limited");
            if (LogUtil.rateLimitAllowLog("emailpush-ratelimited")) {
                log.warn("Email service self rate limited, project/account id {} toAddress {} type {} subject {}",
                        email.getProjectOrAccountId(), email.getToAddress(), email.getTypeTag(), email.getSubject());
            }
            return;
        }

        String fromEmailAddress = config.fromEmailLocalPart()
                + "@"
                + Optional.ofNullable(Strings.emptyToNull(config.fromEmailDomainOverride()))
                .orElseGet(configApp::domain);

        if ("ses".equals(config.useService())) {
            String emailDisplayName = config.emailDisplayName();
            if (email.getOnBehalfOf() != null) {
                try {
                    // Encodes and quotes the customer-supplied name
                    fromEmailAddress = new InternetAddress(fromEmailAddress, onBehalfOfDisplayName(email), Charsets.UTF_8.name()).toString();
                } catch (UnsupportedEncodingException ex) {
                    throw new IllegalStateException(ex);
                }
            } else if (!Strings.isNullOrEmpty(emailDisplayName)) {
                fromEmailAddress = emailDisplayName + " <" + fromEmailAddress + ">";
            }

            Destination destination = new Destination()
                    .withToAddresses(email.getToAddress());
            if (config.bccOnTagTypes() != null
                    && config.bccOnTagTypes().contains(email.getTypeTag())) {
                destination.withBccAddresses(getBccEmails());
            }

            SendEmailResult sendEmailResult;
            try {
                sendEmailResult = sesProvider.get().sendEmail(new SendEmailRequest()
                        .withDestination(destination)
                        .withFromEmailAddress(fromEmailAddress)
                        .withEmailTags(new MessageTag().withName("id").withValue(email.getProjectOrAccountId()),
                                new MessageTag().withName("type").withValue(email.getTypeTag()))
                        .withContent(new EmailContent().withSimple(new Message()
                                .withSubject(new Content()
                                        .withCharset(Charsets.UTF_8.name())
                                        .withData(email.getSubject()))
                                .withBody(new Body()
                                        .withHtml(new Content()
                                                .withCharset(Charsets.UTF_8.name())
                                                .withData(email.getContentHtml()))
                                        .withText(new Content()
                                                .withCharset(Charsets.UTF_8.name())
                                                .withData(email.getContentText()))))));
            } catch (TooManyRequestsException | SendingPausedException | LimitExceededException ex) {
                if (verification) throw new IllegalStateException("Verification email delivery failed", ex);
                if (LogUtil.rateLimitAllowLog("emailpush-toomanyreqs")) {
                    log.warn("Email service limited, project/account id {} toAddress {} subject {}",
                            email.getProjectOrAccountId(), email.getToAddress(), email.getSubject(), ex);
                }
                return;
            } catch (AccountSuspendedException ex) {
                if (verification) throw new IllegalStateException("Verification email delivery failed", ex);
                if (LogUtil.rateLimitAllowLog("emailpush-accountsuspended")) {
                    log.warn("Email service account suspended", ex);
                }
                return;
            } catch (MessageRejectedException | MailFromDomainNotVerifiedException | NotFoundException |
                     BadRequestException ex) {
                if (verification) throw new IllegalStateException("Verification email delivery failed", ex);
                if (LogUtil.rateLimitAllowLog("emailpush-misconfigured")) {
                    log.warn("Email service misconfigured", ex);
                }
                return;
            } catch (Exception ex) {
                if (verification) throw new IllegalStateException("Verification email delivery failed", ex);
                if (LogUtil.rateLimitAllowLog("emailpush-exception")) {
                    log.warn("Email cannot be delivered", ex);
                }
                return;
            }
            log.trace("Email sent to {} project/account id {} message id {} subject {}",
                    email.getToAddress(), email.getProjectOrAccountId(), sendEmailResult.getMessageId(), email.getSubject());
        } else {
            if (this.smtpOpt.isEmpty()) {
                System.setProperty("mail.smtp.ssl.protocols", config.smtpTlsProtocols());
                this.smtpOpt = Optional.of(MailerBuilder
                        .withSMTPServer(
                                config.smtpHost(),
                                config.smtpPort(),
                                config.smtpUser(),
                                config.smtpPassword())
                        .withTransportStrategy(Enums.getIfPresent(TransportStrategy.class, config.smtpStrategy())
                                .or(TransportStrategy.SMTP_TLS))
                        .buildMailer());
            }
            EmailPopulatingBuilder emailBuilder = EmailBuilder.startingBlank()
                    .from(email.getOnBehalfOf() != null ? onBehalfOfDisplayName(email) : config.emailDisplayName(), fromEmailAddress)
                    .to(email.getToAddress())
                    .withSubject(email.getSubject())
                    .withHTMLText(email.getContentHtml())
                    .withPlainText(email.getContentText());
            if (config.bccOnTagTypes() != null
                    && config.bccOnTagTypes().contains(email.getTypeTag())) {
                Set<String> bccEmails = getBccEmails();
                if (!bccEmails.isEmpty()) {
                    emailBuilder.bcc(String.join(",", bccEmails));
                }
            }
            org.simplejavamail.email.Email message = emailBuilder.buildEmail();
            if (verification) {
                MailerBuilder.withSMTPServer(config.smtpHost(), config.smtpPort(), config.smtpUser(), config.smtpPassword())
                        .withTransportStrategy(Enums.getIfPresent(TransportStrategy.class, config.smtpStrategy()).or(TransportStrategy.SMTP_TLS))
                        .withSessionTimeout(10_000).buildMailer()
                        .sendMail(message, false);
            } else {
                // The mailer's own asynchronous mode gives no way to find out about failures
                Mailer sender = this.smtpOpt.get();
                smtpExecutor.execute(() -> sendSmtp(sender, message, email));
            }
            log.info("Sending email to {} subject '{}' project/account id {} ",
                    email.getToAddress(), email.getSubject(), email.getProjectOrAccountId());
        }
    }

    private void sendSmtp(Mailer sender, org.simplejavamail.email.Email message, Email email) {
        try {
            sender.sendMail(message, false);
        } catch (Exception ex) {
            if (LogUtil.rateLimitAllowLog("emailpush-smtp-failed")) {
                // The mail library's own exceptions may quote the whole email
                Throwable cause = Throwables.getRootCause(ex);
                String reason = cause instanceof MailException ? cause.getClass().getName() : cause.toString();
                log.warn("Email delivery over SMTP failed, check the SMTP settings. toAddress {} type {} project/account id {} reason {}",
                        email.getToAddress(), email.getTypeTag(), email.getProjectOrAccountId(), reason);
            }
        }
    }

    private String onBehalfOfDisplayName(Email email) {
        String emailDisplayName = config.emailDisplayName();
        return Strings.isNullOrEmpty(emailDisplayName)
                ? email.getOnBehalfOf()
                : email.getOnBehalfOf() + " via " + emailDisplayName;
    }

    private Set<String> getBccEmails() {
        Set<String> bccEmails = Sets.newHashSet();
        if (configApp.enableTelemetry()) {
            bccEmails.add("events@clearflask.com");
        }
        Optional.ofNullable(config.bccEmails())
                .ifPresent(configBccEmails -> configBccEmails.stream()
                        .filter(email -> !Strings.isNullOrEmpty(email))
                        .forEach(bccEmails::add));
        return bccEmails;
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(EmailService.class).to(EmailServiceImpl.class).asEagerSingleton();
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(EmailServiceImpl.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
