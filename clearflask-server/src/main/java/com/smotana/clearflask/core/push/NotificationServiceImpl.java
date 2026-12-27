// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push;

import com.google.common.base.Predicates;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Sets;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Provider;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.IdeaStatus;
import com.smotana.clearflask.api.model.IdeaVisibility;
import com.smotana.clearflask.api.model.NotifySubscribers;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.core.push.message.*;
import com.smotana.clearflask.core.push.message.OnCommentReply.AuthorType;
import com.smotana.clearflask.core.push.message.OnStatusOrResponseChange.SubscriptionAction;
import com.smotana.clearflask.core.push.provider.BrowserPushService;
import com.smotana.clearflask.core.push.provider.BrowserPushService.BrowserPush;
import com.smotana.clearflask.core.push.provider.EmailService;
import com.smotana.clearflask.core.push.provider.EmailServiceImpl;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.NotificationStore;
import com.smotana.clearflask.store.NotificationStore.NotificationModel;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.ProjectStore.InvitationModel;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.TokenVerifyStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.VoteStore;
import com.smotana.clearflask.store.VoteStore.ListResponse;
import com.smotana.clearflask.store.VoteStore.TransactionModel;
import com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.EmbeddedDynamoDbProvider;
import com.smotana.clearflask.util.KeyedFairExecutor;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.EmailChangeRecovery;
import com.smotana.clearflask.web.security.ProjectAccess;
import com.smotana.clearflask.web.security.Sanitizer;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NonNull;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static com.smotana.clearflask.core.push.message.OnStatusOrResponseChange.SubscriptionAction.*;

@Slf4j
@Singleton
public class NotificationServiceImpl extends ManagedService implements NotificationService {
    /**
     * If changed, also change in App.tsx
     */
    public static final String AUTH_TOKEN_PARAM_NAME = "authToken";
    /**
     * If changed, also change in App.tsx
     */
    public static final String SSO_TOKEN_PARAM_NAME = "token";

    public interface Config {
        @DefaultValue("true")
        boolean enabled();

        @DefaultValue("P90D")
        Duration notificationExpiry();

        @DefaultValue("P7D")
        Duration autoLoginExpiry();

        /** Matches the expiry of the code sent in the same email */
        @DefaultValue("PT15M")
        Duration emailLoginExpiry();

        @DefaultValue("false")
        boolean notifyPaymentFailedBecauseNoPaymentMethod();

        /** Threads notifying about events in projects, across all projects */
        @DefaultValue("50")
        int eventMaxThreads();

        @DefaultValue("4")
        int eventMaxRunningPerProject();

        /** Notifications of further events are dropped */
        @DefaultValue("1000")
        int eventMaxPendingPerProject();

        @DefaultValue("5000")
        int eventMaxPending();

        /** Threads sending browser pushes, across all projects */
        @DefaultValue("100")
        int browserPushMaxThreads();

        /** Browser pushes each project may send at once */
        @DefaultValue("8")
        int browserPushParallelism();

        /** Further browser pushes are dropped */
        @DefaultValue("10000")
        int browserPushMaxPendingPerProject();

        @DefaultValue("30000")
        int browserPushMaxPending();

        /** Browser pushes that have not started by then are skipped */
        @DefaultValue("PT10M")
        Duration browserPushMaxDuration();

        /** Time to finish notifications in progress when shutting down */
        @DefaultValue("PT30S")
        Duration shutdownGracePeriod();
    }

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private EmailService emailService;
    @Inject
    private BrowserPushService browserPushService;
    @Inject
    private NotificationStore notificationStore;
    @Inject
    private VoteStore voteStore;
    @Inject
    private UserStore userStore;
    @Inject
    private Provider<ProjectStore> projectStoreProvider;
    @Inject
    private OnCommentReply onCommentReply;
    @Inject
    private OnTrialEnding onTrialEnding;
    @Inject
    private OnTrialEnded onTrialEnded;
    @Inject
    private OnAccountSignup accountSignup;
    @Inject
    private OnInvoicePaymentSuccess onInvoicePaymentSuccess;
    @Inject
    private OnPaymentFailed onPaymentFailed;
    @Inject
    private OnCreditChange onCreditChange;
    @Inject
    private OnStatusOrResponseChange onStatusOrResponseChange;
    @Inject
    private OnForgotPassword onForgotPassword;
    @Inject
    private OnAdminForgotPassword onAdminForgotPassword;
    @Inject
    private OnModInvite onModInvite;
    @Inject
    private OnTeammateInvite onTeammateInvite;
    @Inject
    private OnEmailChanged onEmailChanged;
    @Inject
    private OnPostCreated onPostCreated;
    @Inject
    private OnPostCreatedOnBehalfOf onPostCreatedOnBehalfOf;
    @Inject
    private EmailVerify emailVerify;
    @Inject
    private EmailLogin emailLogin;
    @Inject
    private Sanitizer sanitizer;
    @Inject
    private TokenVerifyStore tokenVerifyStore;
    @Inject
    private OnDigest onDigest;
    @Inject
    private OnProjectDeletionImminent onProjectDeletionImminent;

    private ListeningExecutorService executor;
    private KeyedFairExecutor eventExecutor;
    /** Separate from events as endpoints are chosen by the recipients and may be slow on purpose */
    private KeyedFairExecutor browserPushExecutor;
    private volatile boolean isStopping = false;

    @Override
    protected void serviceStart() throws Exception {
        eventExecutor = new KeyedFairExecutor("NotificationServiceImpl-event", config.eventMaxThreads(),
                config.eventMaxRunningPerProject(), config.eventMaxPendingPerProject(), config.eventMaxPending());
        browserPushExecutor = new KeyedFairExecutor("NotificationServiceImpl-push", config.browserPushMaxThreads(),
                config.browserPushParallelism(), config.browserPushMaxPendingPerProject(), config.browserPushMaxPending());
        executor = MoreExecutors.listeningDecorator(new ThreadPoolExecutor(
                2, Integer.MAX_VALUE, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(),
                new ThreadFactoryBuilder().setNameFormat("NotificationServiceImpl-worker-%d").build()));
    }

    @Override
    protected ImmutableSet<Class> serviceDependencies() {
        return ImmutableSet.of(
                DefaultDynamoDbProvider.class,
                EmbeddedDynamoDbProvider.class,
                EmailServiceImpl.class);
    }

    @Override
    protected void serviceStop() throws Exception {
        // Nothing resumes a notification after a restart, finish what was started
        long deadline = System.nanoTime() + config.shutdownGracePeriod().toNanos();
        eventExecutor.shutdown();
        executor.shutdown();
        eventExecutor.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        executor.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        // Events submit browser pushes
        browserPushExecutor.shutdown();
        browserPushExecutor.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);

        isStopping = true;
        int events = eventExecutor.shutdownNow();
        int browserPushes = browserPushExecutor.shutdownNow();
        executor.shutdownNow();
        if (events > 0 || browserPushes > 0) {
            log.warn("Shutting down with unfinished notifications, {} events and {} browser pushes", events, browserPushes);
        }
        eventExecutor.awaitTermination(10, TimeUnit.SECONDS);
        browserPushExecutor.awaitTermination(10, TimeUnit.SECONDS);
        executor.awaitTermination(10, TimeUnit.SECONDS);
    }

    @Override
    public void onStatusOrResponseChanged(ConfigAdmin configAdmin, IdeaModel idea, boolean statusChanged, boolean responseChanged, Optional<UserModel> senderOpt) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        eventExecutor.submit(idea.getProjectId(), () -> {
            checkArgument(statusChanged || responseChanged);

            Optional<IdeaStatus> changedStatus;
            if (statusChanged) {
                IdeaStatus status = configAdmin.getContent()
                        .getCategories()
                        .stream()
                        .filter(c -> idea.getCategoryId().equals(c.getCategoryId()))
                        .findAny()
                        .orElseThrow(IllegalStateException::new)
                        .getWorkflow()
                        .getStatuses()
                        .stream()
                        .filter(s -> idea.getStatusId().equals(s.getStatusId()))
                        .findAny()
                        .orElseThrow(IllegalStateException::new);
                changedStatus = Optional.of(status);
            } else {
                changedStatus = Optional.empty();
            }

            Optional<String> changedResponse;
            if (responseChanged) {
                checkState(idea.hasResponse());
                changedResponse = Optional.of(idea.getResponseAsText(sanitizer));
            } else {
                changedResponse = Optional.empty();
            }

            String link = Application.getUrlScheme(configApp) + Project.getHostname(configAdmin, configApp) + "/post/" + idea.getIdeaId();

            // Moving a post to a hidden status is not announced to anyone but staff
            Predicate<UserModel> canReceive = getRecipientFilter(idea, !statusChanged);
            Set<String> userSeen = Sets.newHashSet();
            AtomicInteger skipped = new AtomicInteger();
            BiConsumer<SubscriptionAction, UserModel> sendToUser = (subscriptionAction, subscriber) -> {
                if (!canReceive.test(subscriber)) {
                    return;
                }
                if (!userSeen.add(subscriber.getUserId())) {
                    return;
                }
                if (isStopping) {
                    skipped.incrementAndGet();
                    return;
                }
                Optional<UserModel> recipientOpt = getRecipient(projectStoreProvider.get().getProject(idea.getProjectId(), true), subscriber);
                if (!recipientOpt.isPresent()) {
                    return;
                }
                UserModel user = recipientOpt.get();

                try {
                    notificationStore.notificationCreate(new NotificationModel(
                            idea.getProjectId(),
                            user.getUserId(),
                            notificationStore.genNotificationId(),
                            idea.getIdeaId(),
                            null,
                            Instant.now(),
                            Instant.now().plus(config.notificationExpiry()).getEpochSecond(),
                            onStatusOrResponseChange.inAppDescription(
                                    user, idea, configAdmin, subscriptionAction,
                                    link, changedStatus, changedResponse)));
                } catch (Exception ex) {
                    log.warn("Failed to send in-app notification", ex);
                }
                Optional<String> authTokenOpt = Optional.empty();
                try {
                    if (user.isEmailNotify() && !Strings.isNullOrEmpty(user.getEmail())) {
                        if (!authTokenOpt.isPresent()) {
                            authTokenOpt = Optional.of(userStore.createToken(user.getProjectId(), user.getUserId(), config.autoLoginExpiry()));
                        }
                        emailService.send(onStatusOrResponseChange.email(
                                user, idea, configAdmin, subscriptionAction,
                                link, changedStatus, changedResponse, authTokenOpt.get()));
                    }
                } catch (Exception ex) {
                    log.warn("Failed to send email notification", ex);
                }
                try {
                    if (!Strings.isNullOrEmpty(user.getBrowserPushToken())) {
                        if (!authTokenOpt.isPresent()) {
                            authTokenOpt = Optional.of(userStore.createToken(user.getProjectId(), user.getUserId(), config.autoLoginExpiry()));
                        }
                        sendBrowserPush(onStatusOrResponseChange.browserPush(
                                user, idea, configAdmin, subscriptionAction,
                                link, changedStatus, changedResponse, authTokenOpt.get()));
                    }
                } catch (Exception ex) {
                    log.warn("Failed to send browser push notification", ex);
                }
            };
            Subscribers subscribers = getSubscribers(idea, senderOpt);
            // First, as most authors have also voted on their own post
            subscribers.author.ifPresent(user -> sendToUser.accept(AUTHORED, user));
            subscribers.usersExpressed.forEach(user -> sendToUser.accept(EXPRESSED, user));
            subscribers.usersFunded.forEach(user -> sendToUser.accept(FUNDED, user));
            subscribers.usersVoted.forEach(user -> sendToUser.accept(VOTED, user));
            if (skipped.get() > 0) {
                log.warn("Shutting down, {} recipients not notified of change to post, projectId {} ideaId {}",
                        skipped, idea.getProjectId(), idea.getIdeaId());
            }
        });
    }

    @Override
    public void onCreditChanged(ConfigAdmin configAdmin, UserModel recipient, TransactionModel transaction) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        eventExecutor.submit(recipient.getProjectId(), () -> {
            Optional<UserModel> recipientOpt = getRecipient(projectStoreProvider.get().getProject(recipient.getProjectId(), true), recipient);
            if (!recipientOpt.isPresent()) {
                return;
            }
            UserModel user = recipientOpt.get();
            String link = Application.getUrlScheme(configApp) + Project.getHostname(configAdmin, configApp) + "/account";

            try {
                notificationStore.notificationCreate(new NotificationModel(
                        transaction.getProjectId(),
                        user.getUserId(),
                        notificationStore.genNotificationId(),
                        null,
                        null,
                        transaction.getCreated(),
                        Instant.now().plus(config.notificationExpiry()).getEpochSecond(),
                        onCreditChange.inAppDescription(configAdmin, user, transaction)));
            } catch (Exception ex) {
                log.warn("Failed to send in-app notification", ex);
            }
            Optional<String> authTokenOpt = Optional.empty();
            try {
                if (user.isEmailNotify() && !Strings.isNullOrEmpty(user.getEmail())) {
                    if (!authTokenOpt.isPresent()) {
                        authTokenOpt = Optional.of(userStore.createToken(user.getProjectId(), user.getUserId(), config.autoLoginExpiry()));
                    }
                    emailService.send(onCreditChange.email(configAdmin, user, transaction, link, authTokenOpt.get()));
                }
            } catch (Exception ex) {
                log.warn("Failed to send email notification", ex);
            }
            try {
                if (!Strings.isNullOrEmpty(user.getBrowserPushToken())) {
                    if (!authTokenOpt.isPresent()) {
                        authTokenOpt = Optional.of(userStore.createToken(user.getProjectId(), user.getUserId(), config.autoLoginExpiry()));
                    }
                    sendBrowserPush(onCreditChange.browserPush(configAdmin, user, transaction, link, authTokenOpt.get()));
                }
            } catch (Exception ex) {
                log.warn("Failed to send browser push notification", ex);
            }
        });
    }

    @Override
    public void onCommentReply(ConfigAdmin configAdmin, IdeaModel idea, Optional<CommentModel> parentCommentOpt, CommentModel comment, UserModel sender) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        String userId = parentCommentOpt.isPresent()
                ? parentCommentOpt.get().getAuthorUserId()
                : idea.getAuthorUserId();
        if (userId == null) {
            log.trace("Not sending notification, parent comment is deleted");
            return;
        }
        if (sender.getUserId().equals(userId)) {
            log.trace("Not sending notification, user is replying to self");
            return;
        }
        eventExecutor.submit(idea.getProjectId(), () -> {
            String link = Application.getUrlScheme(configApp) + Project.getHostname(configAdmin, configApp) + "/post/" + idea.getIdeaId() + "/comment/" + comment.getCommentId();

            Optional<UserModel> userOpt = userStore.getUser(idea.getProjectId(), userId);
            if (!userOpt.isPresent()) {
                log.debug("Cannot send comment notification, user disappeared {} commentId {}",
                        userId, comment.getCommentId());
                return;
            }
            if (!getRecipientFilter(idea, true).test(userOpt.get())) {
                log.trace("Not sending notification, user cannot view the post");
                return;
            }
            Optional<UserModel> recipientOpt = getRecipient(projectStoreProvider.get().getProject(idea.getProjectId(), true), userOpt.get());
            if (!recipientOpt.isPresent()) {
                return;
            }
            UserModel user = recipientOpt.get();
            AuthorType userAuthorType = parentCommentOpt.isPresent()
                    ? AuthorType.COMMENT_REPLY
                    : AuthorType.IDEA_REPLY;

            try {
                notificationStore.notificationCreate(new NotificationModel(
                        idea.getProjectId(),
                        user.getUserId(),
                        notificationStore.genNotificationId(),
                        idea.getIdeaId(),
                        comment.getCommentId(),
                        Instant.now(),
                        Instant.now().plus(config.notificationExpiry()).getEpochSecond(),
                        onCommentReply.inAppDescription(user, userAuthorType, sender, idea, comment, link)));
            } catch (Exception ex) {
                log.warn("Failed to send in-app notification", ex);
            }
            Optional<String> authTokenOpt = Optional.empty();
            try {
                if (user.isEmailNotify() && !Strings.isNullOrEmpty(user.getEmail())) {
                    if (!authTokenOpt.isPresent()) {
                        authTokenOpt = Optional.of(userStore.createToken(user.getProjectId(), user.getUserId(), config.autoLoginExpiry()));
                    }
                    emailService.send(onCommentReply.email(user, userAuthorType, sender, idea, comment, configAdmin, link, authTokenOpt.get()));
                }
            } catch (Exception ex) {
                log.warn("Failed to send email notification", ex);
            }
            try {
                if (!Strings.isNullOrEmpty(user.getBrowserPushToken())) {
                    if (!authTokenOpt.isPresent()) {
                        authTokenOpt = Optional.of(userStore.createToken(user.getProjectId(), user.getUserId(), config.autoLoginExpiry()));
                    }
                    sendBrowserPush(onCommentReply.browserPush(user, userAuthorType, sender, idea, comment, link, authTokenOpt.get()));
                }
            } catch (Exception ex) {
                log.warn("Failed to send browser push notification", ex);
            }
        });
    }

    @Override
    public void onForgotPassword(ConfigAdmin configAdmin, UserModel user) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        submit(() -> {
            String link = Application.getUrlScheme(configApp) + Project.getHostname(configAdmin, configApp) + "/account";
            checkState(!Strings.isNullOrEmpty(user.getEmail()));

            String authToken = userStore.createEmailToken(user, config.autoLoginExpiry());

            try {
                emailService.send(onForgotPassword.email(configAdmin, user, link, authToken));
            } catch (Exception ex) {
                log.warn("Failed to send email notification", ex);
            }
        });
    }

    @Override
    public void onTrialEnding(Account account, Instant trialEnd) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        submit(() -> {
            String link = Application.getUrlScheme(configApp) + configApp.domain() + "/dashboard/billing";
            checkState(!Strings.isNullOrEmpty(account.getEmail()));

            try {
                emailService.send(onTrialEnding.email(account, link, trialEnd));
            } catch (Exception ex) {
                log.warn("Failed to send email notification", ex);
            }
        });
    }

    @Override
    public void onTrialEnded(Account account, boolean hasPaymentMethod) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        submit(() -> {
            String link = Application.getUrlScheme(configApp) + configApp.domain() + "/dashboard";
            if (!hasPaymentMethod) {
                link += "/billing";
            }
            checkState(!Strings.isNullOrEmpty(account.getEmail()));

            try {
                emailService.send(onTrialEnded.email(account, link, hasPaymentMethod));
            } catch (Exception ex) {
                log.warn("Failed to send email notification", ex);
            }
        });
    }

    @Override
    public void onInvoicePaymentSuccess(String accountId, String accountEmail, String invoiceIdStr, boolean isCardExpiringSoon) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        submit(() -> {
            String link = Application.getUrlScheme(configApp) + configApp.domain() + "/invoice/" + invoiceIdStr;
            checkState(!Strings.isNullOrEmpty(accountEmail));

            try {
                emailService.send(onInvoicePaymentSuccess.email(link, accountId, accountEmail, isCardExpiringSoon));
            } catch (Exception ex) {
                log.warn("Failed to send email notification", ex);
            }
        });
    }

    @Override
    public void onPaymentFailed(String accountId, String accountEmail, long amount, boolean requiresAction, boolean hasPaymentMethod) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        if (!hasPaymentMethod && !config.notifyPaymentFailedBecauseNoPaymentMethod()) {
            // Only notify when has payment method, mainly to not duplicate emails right after trial ended
            return;
        }
        submit(() -> {
            String link = Application.getUrlScheme(configApp) + configApp.domain() + "/dashboard/billing";
            checkState(!Strings.isNullOrEmpty(accountEmail));

            try {
                emailService.send(onPaymentFailed.email(link, accountId, accountEmail, amount, requiresAction, hasPaymentMethod));
            } catch (Exception ex) {
                log.warn("Failed to send email notification", ex);
            }
        });
    }

    @Override
    public void onModInvite(ConfigAdmin configAdmin, UserModel user) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        if (Strings.isNullOrEmpty(user.getEmail())) {
            log.trace("On mod invite with user having no email {}", user);
            return;
        }
        submit(() -> {
            String link = Application.getUrlScheme(configApp) + Project.getHostname(configAdmin, configApp) + "/account";
            checkState(!Strings.isNullOrEmpty(user.getEmail()));

            String authToken = userStore.createToken(user.getProjectId(), user.getUserId(), config.autoLoginExpiry());

            try {
                emailService.send(onModInvite.email(configAdmin, user, link, authToken));
            } catch (Exception ex) {
                log.warn("Failed to send email notification", ex);
            }
        });
    }

    @Override
    public void onTeammateInvite(InvitationModel invitation) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        submit(() -> {
            String link = Application.getUrlScheme(configApp) + configApp.domain() + "/invitation/" + invitation.getInvitationId();
            try {
                emailService.send(onTeammateInvite.email(invitation, link));
            } catch (Exception ex) {
                log.warn("Failed to send email notification", ex);
            }
        });
    }

    @Override
    public void onEmailChanged(ConfigAdmin configAdmin, UserModel user, String oldEmail, boolean canRecover, boolean newEmailVerified) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        if (Strings.isNullOrEmpty(oldEmail)) {
            log.warn("On email changed with user having no email {}", user);
            return;
        }
        submit(() -> {
            String link = Application.getUrlScheme(configApp) + Project.getHostname(configAdmin, configApp) + "/account";
            checkState(!Strings.isNullOrEmpty(user.getEmail()));

            // Tokens issued by the user store stop working once the email is changed, which is what this one recovers from
            Optional<String> authTokenOpt = canRecover
                    ? Optional.of(EmailChangeRecovery.createAuthToken(tokenVerifyStore, user.getProjectId(), user.getUserId(), user.getIsMod() == Boolean.TRUE, newEmailVerified, config.autoLoginExpiry()))
                    : Optional.empty();

            try {
                emailService.send(onEmailChanged.email(configAdmin, user, oldEmail, link, authTokenOpt));
            } catch (Exception ex) {
                log.warn("Failed to send email notification", ex);
            }
        });
    }

    @Override
    public void onEmailVerify(ConfigAdmin configAdmin, String email, String token) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        submit(() -> {
            try {
                emailService.send(emailVerify.email(configAdmin, email, token));
            } catch (Exception ex) {
                log.warn("Failed to send email verification", ex);
            }
        });
    }

    @Override
    public void onEmailLogin(ConfigAdmin configAdmin, UserModel user, String token) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        submit(() -> {
            String link = Application.getUrlScheme(configApp) + Project.getHostname(configAdmin, configApp);
            checkState(!Strings.isNullOrEmpty(user.getEmail()));

            String authToken = userStore.createEmailToken(user, config.emailLoginExpiry());

            try {
                emailService.send(emailLogin.email(configAdmin, user.getEmail(), token, link, authToken));
            } catch (Exception ex) {
                log.warn("Failed to send email verification", ex);
            }
        });
    }

    @Override
    public void onPostCreated(Project project, IdeaModel idea, NotifySubscribers notifySubscribers, UserModel author) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        if (!project.getCategory(idea.getCategoryId())
                .flatMap(c -> Optional.ofNullable(c.getSubscription()))
                .isPresent()) {
            return;
        }
        eventExecutor.submit(project.getProjectId(), () -> {
            String projectId = project.getProjectId();
            ConfigAdmin configAdmin = project.getVersionedConfigAdmin().getConfig();
            String link = Application.getUrlScheme(configApp)
                    + Project.getHostname(configAdmin, configApp)
                    + "/post/"
                    + idea.getIdeaId();

            Predicate<UserModel> canReceive = getRecipientFilter(idea, true);
            Optional<String> cursor = Optional.empty();
            AtomicInteger skipped = new AtomicInteger();
            do {
                ListResponse<VoteStore.VoteModel> subscriptionsBatch = voteStore.voteListByTarget(projectId, idea.getCategoryId(), cursor);
                cursor = subscriptionsBatch.getCursorOpt();

                ImmutableList<UserModel> subscribersBatch = userStore.getUsers(
                        projectId,
                        subscriptionsBatch.getItems().stream()
                                .map(VoteStore.VoteModel::getUserId)
                                .filter(Predicates.not(author.getUserId()::equals))
                                .collect(ImmutableList.toImmutableList()))
                        .values().stream()
                        .filter(canReceive)
                        .flatMap(user -> getRecipient(Optional.of(project), user).stream())
                        .collect(ImmutableList.toImmutableList());
                if (subscribersBatch.isEmpty()) {
                    continue;
                }

                try {
                    notificationStore.notificationsCreate(subscribersBatch.stream()
                            .map(user -> new NotificationModel(
                                    projectId,
                                    user.getUserId(),
                                    notificationStore.genNotificationId(),
                                    idea.getIdeaId(),
                                    null,
                                    idea.getCreated(),
                                    Instant.now().plus(this.config.notificationExpiry()).getEpochSecond(),
                                    onPostCreated.inAppDescription(notifySubscribers, configAdmin, user)))
                            .collect(ImmutableList.toImmutableList()));
                } catch (Exception ex) {
                    log.warn("Failed to send in-app notification", ex);
                }

                subscribersBatch.forEach(user -> {
                    if (isStopping) {
                        skipped.incrementAndGet();
                        return;
                    }
                    Optional<String> authTokenOpt = Optional.empty();
                    try {
                        if (user.isEmailNotify() && !Strings.isNullOrEmpty(user.getEmail())) {
                            if (!authTokenOpt.isPresent()) {
                                authTokenOpt = Optional.of(userStore.createToken(user.getProjectId(), user.getUserId(), this.config.autoLoginExpiry()));
                            }
                            emailService.send(onPostCreated.email(notifySubscribers, configAdmin, user, link, authTokenOpt.get()));
                        }
                    } catch (Exception ex) {
                        log.warn("Failed to send email notification", ex);
                    }
                    try {
                        if (!Strings.isNullOrEmpty(user.getBrowserPushToken())) {
                            if (!authTokenOpt.isPresent()) {
                                authTokenOpt = Optional.of(userStore.createToken(user.getProjectId(), user.getUserId(), this.config.autoLoginExpiry()));
                            }
                            sendBrowserPush(onPostCreated.browserPush(notifySubscribers, configAdmin, user, link, authTokenOpt.get()));
                        }
                    } catch (Exception ex) {
                        log.warn("Failed to send browser push notification", ex);
                    }
                });

            } while (cursor.isPresent() && !isStopping);
            if (skipped.get() > 0 || cursor.isPresent()) {
                log.warn("Shutting down, {}{} subscribers not notified of new post, projectId {} ideaId {}",
                        cursor.isPresent() ? "more than " : "", skipped, projectId, idea.getIdeaId());
            }
        });
    }

    @Override
    public void onPostCreatedOnBehalfOf(Project project, IdeaModel idea, UserModel recipient) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        eventExecutor.submit(project.getProjectId(), () -> {
            if (!getRecipientFilter(idea, true).test(recipient)) {
                log.trace("Not sending notification, author cannot view the post");
                return;
            }
            Optional<UserModel> recipientOpt = getRecipient(Optional.of(project), recipient);
            if (!recipientOpt.isPresent()) {
                return;
            }
            UserModel author = recipientOpt.get();
            ConfigAdmin configAdmin = project.getVersionedConfigAdmin().getConfig();
            String link = Application.getUrlScheme(configApp)
                    + Project.getHostname(configAdmin, configApp)
                    + "/post/"
                    + idea.getIdeaId();

            try {
                notificationStore.notificationCreate(new NotificationModel(
                        idea.getProjectId(),
                        author.getUserId(),
                        notificationStore.genNotificationId(),
                        idea.getIdeaId(),
                        null,
                        idea.getCreated(),
                        Instant.now().plus(config.notificationExpiry()).getEpochSecond(),
                        onPostCreatedOnBehalfOf.inAppDescription(configAdmin, idea)));
            } catch (Exception ex) {
                log.warn("Failed to send in-app notification", ex);
            }

            Optional<String> authTokenOpt = Optional.empty();
            try {
                if (author.isEmailNotify() && !Strings.isNullOrEmpty(author.getEmail())) {
                    if (!authTokenOpt.isPresent()) {
                        authTokenOpt = Optional.of(userStore.createToken(author.getProjectId(), author.getUserId(), config.autoLoginExpiry()));
                    }
                    emailService.send(onPostCreatedOnBehalfOf.email(configAdmin, author, idea, link, authTokenOpt.get()));
                }
            } catch (Exception ex) {
                log.warn("Failed to send email notification", ex);
            }
            try {
                if (!Strings.isNullOrEmpty(author.getBrowserPushToken())) {
                    if (!authTokenOpt.isPresent()) {
                        authTokenOpt = Optional.of(userStore.createToken(author.getProjectId(), author.getUserId(), config.autoLoginExpiry()));
                    }
                    sendBrowserPush(onPostCreatedOnBehalfOf.browserPush(configAdmin, author, idea, link, authTokenOpt.get()));
                }
            } catch (Exception ex) {
                log.warn("Failed to send browser push notification", ex);
            }
        });
    }

    @Override
    public void onAccountSignup(Account account) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        submit(() -> {
            String link = Application.getUrlScheme(configApp) + configApp.domain() + "/dashboard";

            try {
                emailService.send(accountSignup.email(account, link));
            } catch (Exception ex) {
                log.warn("Failed to send email signup", ex);
            }
        });
    }

    @Override
    public void onAdminForgotPassword(Account account, String resetToken) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        submit(() -> {
            String link = Application.getUrlScheme(configApp) + configApp.domain() + "/reset-password";
            checkState(!Strings.isNullOrEmpty(account.getEmail()));

            try {
                emailService.send(onAdminForgotPassword.email(account, link, resetToken));
            } catch (Exception ex) {
                log.warn("Failed to send admin forgot password email", ex);
            }
        });
    }

    @Override
    public void onDigest(Account account, Digest projects) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        submit(() -> {
            try {
                emailService.send(onDigest.email(account, projects));
            } catch (Exception ex) {
                log.warn("Failed to send email digest", ex);
            }
        });
    }

    @Override
    public void onProjectDeletionImminent(Account account) {
        if (!config.enabled()) {
            log.debug("Not enabled, skipping");
            return;
        }
        submit(() -> {
            String link = Application.getUrlScheme(configApp) + configApp.domain() + "/dashboard/billing";
            checkState(!Strings.isNullOrEmpty(account.getEmail()));

            try {
                emailService.send(onProjectDeletionImminent.email(account, link));
            } catch (Exception ex) {
                log.warn("Failed to send email notification", ex);
            }
        });
    }

    /** Content of a private project is only sent to users that may access it. */
    private Optional<UserModel> getRecipient(Optional<Project> projectOpt, UserModel user) {
        if (user.isImportedAuthorOnly()
                && projectOpt.filter(project -> ProjectAccess.isPrivate(project) && !ProjectAccess.canImportedUserSignIn(project, user)).isPresent()) {
            log.debug("Not notifying imported author without access, projectId {} userId {}", user.getProjectId(), user.getUserId());
            return Optional.empty();
        }
        ProjectAccess.Admission admission = projectOpt.map(project -> ProjectAccess.check(project, user))
                .orElse(ProjectAccess.Admission.ADMITTED);
        switch (admission) {
            case ADMITTED:
                return Optional.of(user);
            case EMAIL_UNVERIFIED:
                // Whoever reads that email could sign in, but the subscribed browser may be someone else's
                return Optional.of(user.toBuilder().browserPushToken(null).build());
            default:
                log.debug("Not notifying user without access, projectId {} userId {}", user.getProjectId(), user.getUserId());
                return Optional.empty();
        }
    }

    /**
     * Posts that are private or in a status hidden from public view must only be announced to users who can open them.
     *
     * @param includeAuthor Whether to include the author of a post in a hidden status, who can still read it
     */
    private Predicate<UserModel> getRecipientFilter(IdeaModel idea, boolean includeAuthor) {
        Optional<Project> projectOpt = projectStoreProvider.get().getProject(idea.getProjectId(), true);
        boolean isPrivate = IdeaVisibility.PRIVATE.equals(idea.getVisibility());
        boolean isStatusHidden = projectOpt
                .filter(project -> project.isStatusHidden(idea.getCategoryId(), idea.getStatusId()))
                .isPresent();
        if (!isPrivate && !isStatusHidden) {
            return user -> true;
        }
        return user -> user.getIsMod() == Boolean.TRUE
                // Project admins may be linked to a user that was not created as a moderator
                || projectOpt.filter(project -> !Strings.isNullOrEmpty(user.getSsoGuid()) && project.isAdmin(user.getSsoGuid())).isPresent()
                || includeAuthor && !isPrivate && user.getUserId().equals(idea.getAuthorUserId());
    }

    private Subscribers getSubscribers(IdeaModel idea, Optional<UserModel> senderOpt) {
        String skipUserId = senderOpt.map(UserModel::getUserId).orElse("");
        // Not all authors are among the voters, e.g. if voting is not allowed
        Optional<String> authorUserIdOpt = Optional.ofNullable(idea.getAuthorUserId())
                .filter(Predicates.not(skipUserId::equals));
        ImmutableSet.Builder<String> userIdsFundBuilder = ImmutableSet.builder();
        if (idea.getFundersCount() != null && idea.getFundersCount() != 0) {
            ListResponse<VoteStore.FundModel> resultFund = null;
            do {
                resultFund = voteStore.fundListByTarget(idea.getProjectId(), idea.getIdeaId(), Optional.ofNullable(resultFund).flatMap(ListResponse::getCursorOpt));
                userIdsFundBuilder.addAll(resultFund.getItems().stream()
                        .map(VoteStore.FundModel::getUserId)
                        .filter(Predicates.not(skipUserId::equals))
                        .collect(Collectors.toSet()));
            } while (resultFund.getCursorOpt().isPresent());
        }
        ImmutableSet<String> userIdsFund = userIdsFundBuilder.build();

        ImmutableSet.Builder<String> userIdsVoteBuilder = ImmutableSet.builder();
        if (idea.getVotersCount() != null && idea.getVotersCount() != 0) {
            ListResponse<VoteStore.VoteModel> resultVote = null;
            do {
                resultVote = voteStore.voteListByTarget(idea.getProjectId(), idea.getIdeaId(), Optional.ofNullable(resultVote).flatMap(ListResponse::getCursorOpt));
                userIdsVoteBuilder.addAll(resultVote.getItems().stream()
                        .map(VoteStore.VoteModel::getUserId)
                        .filter(Predicates.not(skipUserId::equals))
                        .collect(Collectors.toSet()));
            } while (resultVote.getCursorOpt().isPresent());
        }
        ImmutableSet<String> userIdsVote = userIdsVoteBuilder.build();

        ImmutableSet.Builder<String> userIdsExpressBuilder = ImmutableSet.builder();
        if (!idea.getExpressions().isEmpty()) {
            ListResponse<VoteStore.ExpressModel> resultExpress = null;
            do {
                resultExpress = voteStore.expressListByTarget(idea.getProjectId(), idea.getIdeaId(), Optional.ofNullable(resultExpress).flatMap(ListResponse::getCursorOpt));
                userIdsExpressBuilder.addAll(resultExpress.getItems().stream()
                        .map(VoteStore.ExpressModel::getUserId)
                        .filter(Predicates.not(skipUserId::equals))
                        .collect(Collectors.toSet()));
            } while (resultExpress.getCursorOpt().isPresent());
        }
        ImmutableSet<String> userIdsExpress = userIdsExpressBuilder.build();

        ImmutableSet<String> userIds = ImmutableSet.<String>builder()
                .addAll(userIdsExpress)
                .addAll(userIdsFund)
                .addAll(userIdsVote)
                .addAll(authorUserIdOpt.stream().iterator())
                .build();
        if (userIds.isEmpty()) {
            return new Subscribers(Optional.empty(), ImmutableSet.of(), ImmutableSet.of(), ImmutableSet.of());
        }
        ImmutableMap<String, UserModel> usersById = userStore.getUsers(idea.getProjectId(), userIds);

        return new Subscribers(
                authorUserIdOpt.map(usersById::get),
                userIdsFund.stream()
                        .map(usersById::get).filter(Objects::nonNull).collect(ImmutableSet.toImmutableSet()),
                userIdsVote.stream()
                        .filter(object -> !userIdsFund.contains(object))
                        .map(usersById::get).filter(Objects::nonNull).collect(ImmutableSet.toImmutableSet()),
                userIdsExpress.stream()
                        .filter(object -> !userIdsFund.contains(object))
                        .filter(object -> !userIdsVote.contains(object))
                        .map(usersById::get).filter(Objects::nonNull).collect(ImmutableSet.toImmutableSet()));
    }

    private void sendBrowserPush(BrowserPush browserPush) {
        long start = System.nanoTime();
        long maxDuration = config.browserPushMaxDuration().toNanos();
        browserPushExecutor.submit(browserPush.getProjectId(), () -> {
            if (System.nanoTime() - start >= maxDuration) {
                if (LogUtil.rateLimitAllowLog("notificationservice-push-skipped")) {
                    log.warn("Skipping browser pushes waiting for too long, projectId {}", browserPush.getProjectId());
                }
                return;
            }
            try {
                browserPushService.send(browserPush);
            } catch (Exception ex) {
                log.warn("Failed to send browser push notification", ex);
            }
        });
    }

    private void submit(Runnable task) {
        executor.submit(() -> {
            try {
                task.run();
            } catch (Throwable th) {
                log.warn("Failed to complete task", th);
            }
        });
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(NotificationService.class).to(NotificationServiceImpl.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(NotificationServiceImpl.class).asEagerSingleton();
            }
        };
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    private static class Subscribers {
        @NonNull
        private final Optional<UserModel> author;
        @NonNull
        private final ImmutableSet<UserModel> usersExpressed;
        @NonNull
        private final ImmutableSet<UserModel> usersFunded;
        @NonNull
        private final ImmutableSet<UserModel> usersVoted;
    }
}
