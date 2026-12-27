// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push;

import com.amazonaws.auth.AWSCredentialsProvider;
import com.amazonaws.auth.AWSStaticCredentialsProvider;
import com.amazonaws.auth.BasicAWSCredentials;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Maps;
import com.google.common.util.concurrent.ControllableSleepingStopwatch;
import com.google.common.util.concurrent.GuavaRateLimiters;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.inject.Inject;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.NotificationMethods;
import com.smotana.clearflask.api.model.Onboarding;
import com.smotana.clearflask.api.model.Category;
import com.smotana.clearflask.api.model.IdeaVisibility;
import com.smotana.clearflask.api.model.NotifySubscribers;
import com.smotana.clearflask.api.model.Subscription;
import com.smotana.clearflask.api.model.TransactionType;
import com.smotana.clearflask.api.model.VersionedConfigAdmin;
import com.smotana.clearflask.billing.PlanStore;
import com.smotana.clearflask.core.push.NotificationService.Digest;
import com.smotana.clearflask.core.push.NotificationService.DigestItem;
import com.smotana.clearflask.core.push.NotificationService.DigestProject;
import com.smotana.clearflask.core.push.NotificationService.DigestSection;
import com.smotana.clearflask.core.push.message.*;
import com.smotana.clearflask.core.push.provider.BrowserPushService.BrowserPush;
import com.smotana.clearflask.core.push.provider.EmailService.Email;
import com.smotana.clearflask.core.push.provider.MockBrowserPushService;
import com.smotana.clearflask.core.push.provider.MockEmailService;
import com.smotana.clearflask.core.push.provider.MockNotificationStore;
import com.smotana.clearflask.security.limiter.rate.LocalRateLimiter;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.store.*;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.NotificationStore.NotificationModel;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.VoteStore.ExpressModel;
import com.smotana.clearflask.store.VoteStore.FundModel;
import com.smotana.clearflask.store.VoteStore.FundModel;
import com.smotana.clearflask.store.VoteStore.TransactionModel;
import com.smotana.clearflask.store.VoteStore.VoteModel;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.util.KeyedFairExecutor;
import com.smotana.clearflask.util.ModelUtil;
import com.smotana.clearflask.web.security.Sanitizer;
import lombok.extern.slf4j.Slf4j;
import nl.martijndwars.webpush.Base64Encoder;
import nl.martijndwars.webpush.Utils;
import org.bouncycastle.jce.ECNamedCurveTable;
import org.bouncycastle.jce.interfaces.ECPrivateKey;
import org.bouncycastle.jce.interfaces.ECPublicKey;
import org.bouncycastle.jce.spec.ECNamedCurveParameterSpec;
import org.junit.Test;

import java.lang.reflect.Field;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Security;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.smotana.clearflask.testutil.HtmlUtil.textToSimpleHtml;
import static nl.martijndwars.webpush.Utils.ALGORITHM;
import static nl.martijndwars.webpush.Utils.CURVE;
import static org.bouncycastle.jce.provider.BouncyCastleProvider.PROVIDER_NAME;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Slf4j
public class NotificationServiceTest extends AbstractTest {

    @Inject
    private NotificationService service;
    @Inject
    private MockEmailService mockEmailService;
    @Inject
    private MockBrowserPushService mockBrowserPushService;
    @Inject
    private VoteStore mockVoteStore;
    @Inject
    private UserStore mockUserStore;
    @Inject
    private TokenVerifyStore mockTokenVerifyStore;
    @Inject
    private IdeaStore mockIdeaStore;
    @Inject
    private ProjectStore mockProjectStore;
    @Inject
    private PlanStore mockPlanStore;
    @Inject
    private MockNotificationStore mockNotificationStore;

    @Override
    protected void configure() {
        super.configure();

        bind(AWSCredentialsProvider.class).toInstance(new AWSStaticCredentialsProvider(new BasicAWSCredentials("", "")));

        bindMock(VoteStore.class);
        bindMock(UserStore.class);
        bindMock(TokenVerifyStore.class);
        bindMock(ContentStore.class);
        bindMock(IdeaStore.class);
        bindMock(PlanStore.class);
        bindMock(ProjectStore.class);

        install(NotificationServiceImpl.module());
        install(EmailTemplates.module());
        install(OnCommentReply.module());
        install(OnStatusOrResponseChange.module());
        install(OnTrialEnding.module());
        install(OnProjectDeletionImminent.module());
        install(OnTrialEnded.module());
        install(OnPaymentFailed.module());
        install(OnInvoicePaymentSuccess.module());
        install(OnCreditChange.module());
        install(OnForgotPassword.module());
        install(OnAdminForgotPassword.module());
        install(OnAccountSignup.module());
        install(OnTeammateInvite.module());
        install(OnModInvite.module());
        install(OnEmailChanged.module());
        install(OnDigest.module());
        install(OnPostCreated.module());
        install(OnPostCreatedOnBehalfOf.module());
        install(EmailVerify.module());
        install(EmailLogin.module());
        install(Sanitizer.module());

        install(MockBrowserPushService.module());
        install(MockEmailService.module());
        install(MockNotificationStore.module());
        install(LocalRateLimiter.module());
        ControllableSleepingStopwatch controllableSleepingStopwatch = new ControllableSleepingStopwatch();
        install(GuavaRateLimiters.testModule(controllableSleepingStopwatch));
        bind(ControllableSleepingStopwatch.class).toInstance(controllableSleepingStopwatch);
    }

    @Test(timeout = 10_000L)
    public void testOnStatusOrResponseChanged() throws Exception {
        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder()
                .projectId(projectId)
                .statusId(versionedConfigAdmin.getConfig().getContent().getCategories().get(0).getWorkflow().getStatuses().get(0).getStatusId())
                .response(textToSimpleHtml("My response"))
                .categoryId(versionedConfigAdmin.getConfig().getContent().getCategories().get(0).getCategoryId())
                .fundersCount(3L).funded(300L)
                .votersCount(4L).voteValue(2L)
                .expressions(ImmutableMap.of("😘", 4L)).expressionsValue(3.4d)
                .build();
        UserModel user = MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId)
                .userId(IdUtil.randomId())
                .email("user@email.com")
                .emailNotify(true)
                .browserPushToken("browserPushToken")
                .build();
        when(this.mockVoteStore.expressListByTarget(any(), any(), any())).thenReturn(new VoteStore.ListResponse<>(ImmutableList.of(ExpressModel.builder().mergedExpressions(ImmutableSet.of())
                .userId(user.getUserId())
                .projectId(projectId)
                .targetId(idea.getIdeaId())
                .expressions(ImmutableSet.of())
                .build()), Optional.empty()));
        when(this.mockVoteStore.fundListByTarget(any(), any(), any())).thenReturn(new VoteStore.ListResponse<>(ImmutableList.of(FundModel.builder()
                .userId(user.getUserId())
                .projectId(projectId)
                .targetId(idea.getIdeaId())
                .fundAmount(400L)
                .build()), Optional.empty()));
        when(this.mockVoteStore.voteListByTarget(any(), any(), any())).thenReturn(new VoteStore.ListResponse<>(ImmutableList.of(VoteModel.builder().mergedFromPostIds(ImmutableSet.of())
                .userId(user.getUserId())
                .projectId(projectId)
                .targetId(idea.getIdeaId())
                .vote(1)
                .build()), Optional.empty()));
        when(this.mockUserStore.getUsers(any(), any())).thenReturn(ImmutableMap.of(user.getUserId(), user));
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");

        service.onStatusOrResponseChanged(
                versionedConfigAdmin.getConfig(),
                idea,
                true,
                true,
                Optional.empty());

        Email email = mockEmailService.sent.take();
        BrowserPush push = mockBrowserPushService.sent.take();
        NotificationModel inApp = mockNotificationStore.sent.take();
        log.info("email {}", email);
        log.info("push {}", push);
        log.info("inApp {}", inApp);
        assertNotNull(email);
        assertFalse(email.getSubject(), email.getSubject().contains("__"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("__"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
        assertNotNull(push);
        assertFalse(push.getTitle(), push.getTitle().contains("__"));
        assertFalse(push.getBody(), push.getBody().contains("__"));
        assertNotNull(inApp);
        assertFalse(inApp.getDescription(), inApp.getDescription().contains("__"));
    }

    @Test(timeout = 10_000L)
    public void testSlowBrowserPushDoesNotHoldUpOthers() throws Exception {
        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder()
                .projectId(projectId)
                .statusId(versionedConfigAdmin.getConfig().getContent().getCategories().get(0).getWorkflow().getStatuses().get(0).getStatusId())
                .response(textToSimpleHtml("My response"))
                .categoryId(versionedConfigAdmin.getConfig().getContent().getCategories().get(0).getCategoryId())
                .fundersCount(0L).funded(0L)
                .votersCount(30L).voteValue(30L)
                .expressions(ImmutableMap.of()).expressionsValue(0d)
                .build();
        ImmutableMap.Builder<String, UserModel> users = ImmutableMap.builder();
        ImmutableList.Builder<VoteModel> votes = ImmutableList.builder();
        for (int i = 0; i < 30; i++) {
            String userId = "user-" + i;
            users.put(userId, MockModelUtil.getRandomUser().toBuilder()
                    .projectId(projectId)
                    .userId(userId)
                    .emailNotify(false)
                    .browserPushToken(i < 7 ? "slow" : "fast")
                    .build());
            votes.add(VoteModel.builder().mergedFromPostIds(ImmutableSet.of())
                    .userId(userId)
                    .projectId(projectId)
                    .targetId(idea.getIdeaId())
                    .vote(1)
                    .build());
        }
        when(this.mockVoteStore.voteListByTarget(any(), any(), any())).thenReturn(new VoteStore.ListResponse<>(votes.build(), Optional.empty()));
        when(this.mockUserStore.getUsers(any(), any())).thenReturn(users.build());
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        mockBrowserPushService.onSend = push -> {
            maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
            if ("slow".equals(push.getSubscription())) {
                Uninterruptibles.awaitUninterruptibly(release);
            }
            active.decrementAndGet();
        };

        service.onStatusOrResponseChanged(versionedConfigAdmin.getConfig(), idea, false, true, Optional.empty());
        for (int i = 0; i < 23; i++) {
            assertEquals("fast", mockBrowserPushService.sent.take().getSubscription());
        }
        release.countDown();
        for (int i = 0; i < 7; i++) {
            assertEquals("slow", mockBrowserPushService.sent.take().getSubscription());
        }
        assertEquals(8, maxActive.get());
    }

    @Test(timeout = 20_000L)
    public void testSlowBrowserPushesOfManyEventsDoNotHoldThreads() throws Exception {
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig("slowProject");
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        mockBrowserPushService.onSend = push -> {
            maxActive.accumulateAndGet(active.incrementAndGet(), Math::max);
            if ("slow".equals(push.getSubscription())) {
                Uninterruptibles.awaitUninterruptibly(release);
            }
            active.decrementAndGet();
        };
        TransactionModel transaction = MockModelUtil.getRandomTransaction().toBuilder()
                .transactionType(TransactionType.INCOME.name())
                .projectId("slowProject")
                .targetId(null)
                .build();
        UserModel slowUser = MockModelUtil.getRandomUser().toBuilder()
                .projectId("slowProject").emailNotify(false).browserPushToken("slow").build();
        UserModel fastUser = slowUser.toBuilder().projectId("fastProject").browserPushToken("fast").build();

        for (int i = 0; i < 100; i++) {
            service.onCreditChanged(versionedConfigAdmin.getConfig(), slowUser, transaction);
        }
        // All events are handled even though none of their pushes complete
        for (int i = 0; i < 100; i++) {
            mockNotificationStore.sent.take();
        }
        service.onCreditChanged(ModelUtil.createEmptyConfig("fastProject").getConfig(), fastUser, transaction.toBuilder().projectId("fastProject").build());
        assertEquals("fast", mockBrowserPushService.sent.take().getSubscription());
        release.countDown();
        for (int i = 0; i < 100; i++) {
            assertEquals("slow", mockBrowserPushService.sent.take().getSubscription());
        }
        assertTrue(String.valueOf(maxActive.get()), maxActive.get() <= 9);
    }

    @Test(timeout = 10_000L)
    public void testOnCommentReply() throws Exception {
        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder()
                .projectId(projectId)
                .statusId(versionedConfigAdmin.getConfig().getContent().getCategories().get(0).getWorkflow().getStatuses().get(0).getStatusId())
                .response(textToSimpleHtml("My response"))
                .categoryId(versionedConfigAdmin.getConfig().getContent().getCategories().get(0).getCategoryId())
                .fundersCount(3L).funded(300L)
                .votersCount(4L).voteValue(2L)
                .expressions(ImmutableMap.of("😘", 4L)).expressionsValue(3.4d)
                .build();
        UserModel user = MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId)
                .userId(IdUtil.randomId())
                .email("user@email.com")
                .emailNotify(true)
                .browserPushToken("browserPushToken")
                .build();
        UserModel sender = MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId)
                .userId(IdUtil.randomId())
                .email("sender@email.com")
                .emailNotify(true)
                .browserPushToken("browserPushToken")
                .build();
        CommentStore.CommentModel parentComment = MockModelUtil.getRandomComment().toBuilder()
                .projectId(projectId)
                .ideaId(idea.getIdeaId())
                .authorUserId(user.getUserId())
                .build();
        CommentStore.CommentModel comment = MockModelUtil.getRandomComment().toBuilder()
                .projectId(projectId)
                .ideaId(idea.getIdeaId())
                .authorUserId(sender.getUserId())
                .build();
        when(this.mockUserStore.getUser(any(), any())).thenReturn(Optional.of(user));
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");

        service.onCommentReply(
                versionedConfigAdmin.getConfig(),
                idea,
                Optional.of(parentComment),
                comment,
                sender);

        Email email = mockEmailService.sent.take();
        BrowserPush push = mockBrowserPushService.sent.take();
        NotificationModel inApp = mockNotificationStore.sent.take();
        log.info("email {}", email);
        log.info("push {}", push);
        log.info("inApp {}", inApp);
        assertNotNull(email);
        assertFalse(email.getSubject(), email.getSubject().contains("__"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("__"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
        assertNotNull(push);
        assertFalse(push.getTitle(), push.getTitle().contains("__"));
        assertFalse(push.getBody(), push.getBody().contains("__"));
        assertNotNull(inApp);
        assertFalse(inApp.getDescription(), inApp.getDescription().contains("__"));
    }

    @Test(timeout = 10_000L)
    public void testPrivateProjectOnlyNotifiesUsersWithAccess() throws Exception {
        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        ConfigAdmin config = versionedConfigAdmin.getConfig();
        NotificationMethods methods = NotificationMethods.builder()
                .browserPush(false)
                .oauth(ImmutableList.of())
                .email(new EmailSignup(EmailSignup.ModeEnum.SIGNUPANDLOGIN, EmailSignup.PasswordEnum.NONE,
                        EmailSignup.VerificationEnum.NONE, ImmutableList.of("company.com")))
                .build();
        config = config.toBuilder().users(config.getUsers().toBuilder().onboarding(config.getUsers().getOnboarding().toBuilder()
                .visibility(Onboarding.VisibilityEnum.PRIVATE)
                .notificationMethods(methods).build()).build()).build();
        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        when(project.getVersionedConfigAdmin()).thenReturn(new VersionedConfigAdmin(config, "version"));
        when(project.getModel().getAccessRestrictedAt()).thenReturn(Instant.now());
        when(mockProjectStore.getProject(projectId, true)).thenReturn(Optional.of(project));
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId)
                .statusId(config.getContent().getCategories().get(0).getWorkflow().getStatuses().get(0).getStatusId())
                .categoryId(config.getContent().getCategories().get(0).getCategoryId())
                .fundersCount(0L).votersCount(3L).expressions(ImmutableMap.of())
                .build();
        UserModel refused = MockModelUtil.getRandomUser().toBuilder().projectId(projectId).userId("refused")
                .isMod(null).ssoGuid(null).emailVerified(null).created(Instant.EPOCH)
                .email("user@other.com").emailNotify(true).browserPushToken("refusedToken").build();
        UserModel unverified = refused.toBuilder().userId("unverified").email("user@company.com").browserPushToken("unverifiedToken").build();
        UserModel sso = refused.toBuilder().userId("sso").ssoGuid("guid").email("sso@other.com").browserPushToken("ssoToken").build();
        ImmutableMap<String, UserModel> users = ImmutableMap.of("refused", refused, "unverified", unverified, "sso", sso);
        when(mockUserStore.getUsers(any(), any())).thenReturn(users);
        when(mockUserStore.getUser(any(), any())).thenAnswer(call -> Optional.of(users.get(call.<String>getArgument(1))));
        when(mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");
        when(mockVoteStore.voteListByTarget(any(), any(), any())).thenReturn(new VoteStore.ListResponse<>(users.keySet().stream()
                .map(userId -> VoteModel.builder().mergedFromPostIds(ImmutableSet.of()).userId(userId).projectId(projectId).targetId(idea.getIdeaId()).vote(1).build())
                .collect(ImmutableList.toImmutableList()), Optional.empty()));

        // Recipients are handled in order, hence by the time the last one arrives the others were too
        service.onStatusOrResponseChanged(config, idea, true, false, Optional.empty());
        assertEquals("user@company.com", mockEmailService.sent.take().getToAddress());
        assertEquals("sso@other.com", mockEmailService.sent.take().getToAddress());
        assertEquals("sso", mockBrowserPushService.sent.take().getUserId());
        assertEquals("unverified", mockNotificationStore.sent.take().getUserId());
        assertEquals("sso", mockNotificationStore.sent.take().getUserId());

        for (String userId : users.keySet()) {
            service.onCommentReply(config, idea.toBuilder().authorUserId(userId).build(), Optional.empty(),
                    MockModelUtil.getRandomComment().toBuilder().projectId(projectId).ideaId(idea.getIdeaId()).build(), sso.toBuilder().userId("sender").build());
        }
        assertEquals(ImmutableSet.of("unverified", "sso"), ImmutableSet.of(
                mockNotificationStore.sent.take().getUserId(), mockNotificationStore.sent.take().getUserId()));
        assertEquals("sso", mockBrowserPushService.sent.take().getUserId());
        assertEquals(ImmutableSet.of("user@company.com", "sso@other.com"), ImmutableSet.of(
                mockEmailService.sent.take().getToAddress(), mockEmailService.sent.take().getToAddress()));

        service.onPostCreatedOnBehalfOf(project, idea, refused);
        service.onPostCreatedOnBehalfOf(project, idea, sso);
        assertEquals("sso@other.com", mockEmailService.sent.take().getToAddress());
        assertNull(mockEmailService.sent.poll(200, TimeUnit.MILLISECONDS));
        assertEquals("sso", mockBrowserPushService.sent.take().getUserId());
        assertNull(mockBrowserPushService.sent.poll());
    }

    @Test(timeout = 10_000L)
    public void testOnCreditChange() throws Exception {
        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        UserModel user = MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId)
                .userId(IdUtil.randomId())
                .email("user@email.com")
                .emailNotify(true)
                .browserPushToken("browserPushToken")
                .build();
        TransactionModel transaction = MockModelUtil.getRandomTransaction().toBuilder()
                .transactionType(TransactionType.INCOME.name())
                .userId(user.getUserId())
                .targetId(null)
                .build();
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");

        service.onCreditChanged(
                versionedConfigAdmin.getConfig(),
                user,
                transaction);

        Email email = mockEmailService.sent.take();
        BrowserPush push = mockBrowserPushService.sent.take();
        NotificationModel inApp = mockNotificationStore.sent.take();
        log.info("email {}", email);
        log.info("push {}", push);
        log.info("inApp {}", inApp);
        assertNotNull(email);
        assertFalse(email.getSubject(), email.getSubject().contains("__"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("__"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
        assertNotNull(push);
        assertFalse(push.getTitle(), push.getTitle().contains("__"));
        assertFalse(push.getBody(), push.getBody().contains("__"));
        assertEquals("https://" + versionedConfigAdmin.getConfig().getSlug() + ".localhost:8080/account", push.getUrl());
        assertTrue(email.getContentText(), email.getContentText().contains(push.getUrl() + "?authToken=myAuthToken"));
        assertNotNull(inApp);
        assertFalse(inApp.getDescription(), inApp.getDescription().contains("__"));
    }

    @Test(timeout = 10_000L)
    public void testOnForgotPassword() throws Exception {
        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        UserModel user = MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId)
                .userId(IdUtil.randomId())
                .email("user@email.com")
                .emailNotify(true)
                .browserPushToken("browserPushToken")
                .build();
        when(this.mockUserStore.getUser(any(), any())).thenReturn(Optional.of(user));
        when(this.mockUserStore.createEmailToken(any(), any())).thenReturn("myAuthToken");

        service.onForgotPassword(
                versionedConfigAdmin.getConfig(),
                user);

        Email email = mockEmailService.sent.take();
        log.info("email {}", email);
        assertNotNull(email);
        assertFalse(email.getSubject(), email.getSubject().contains("__"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("__"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
    }

    @Test(timeout = 10_000L)
    public void testOnModInvite() throws Exception {
        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        UserModel user = MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId)
                .isMod(true)
                .userId(IdUtil.randomId())
                .email("user@email.com")
                .emailNotify(true)
                .build();
        when(this.mockUserStore.getUser(any(), any())).thenReturn(Optional.of(user));
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");

        service.onModInvite(
                versionedConfigAdmin.getConfig(),
                user);

        Email email = mockEmailService.sent.take();
        log.info("email {}", email);
        assertNotNull(email);
        assertFalse(email.getSubject(), email.getSubject().contains("__"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("__"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
    }

    @Test(timeout = 10_000L)
    public void testOnTeammateInvite() throws Exception {
        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        UserModel user = MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId)
                .isMod(true)
                .userId(IdUtil.randomId())
                .email("user@email.com")
                .emailNotify(true)
                .build();
        when(this.mockUserStore.getUser(any(), any())).thenReturn(Optional.of(user));
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");

        service.onTeammateInvite(new ProjectStore.InvitationModel(
                IdUtil.randomId(),
                projectId,
                "sandy@example.com",
                "Sanders",
                "Sand Project",
                null,
                Instant.now().plusSeconds(1000L).getEpochSecond(),
                null));

        Email email = mockEmailService.sent.take();
        log.info("email {}", email);
        assertNotNull(email);
        assertFalse(email.getSubject(), email.getSubject().contains("__"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("__"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
    }

    @Test(timeout = 10_000L)
    public void testOnEmailChanged() throws Exception {
        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        UserModel user = MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId)
                .isMod(true)
                .userId(IdUtil.randomId())
                .email("user@email.com")
                .emailNotify(true)
                .build();
        when(this.mockUserStore.getUser(any(), any())).thenReturn(Optional.of(user));
        when(this.mockTokenVerifyStore.createTokenWithExpiry(any(Duration.class), any()))
                .thenReturn(new TokenVerifyStore.Token("target", "myRecoveryToken", 1L));

        service.onEmailChanged(
                versionedConfigAdmin.getConfig(),
                user,
                "oldEmail@email.com",
                true, true);

        Email email = mockEmailService.sent.take();
        log.info("email {}", email);
        assertNotNull(email);
        assertFalse(email.getSubject(), email.getSubject().contains("__"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("__"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
        assertTrue(email.getContentText(), email.getContentText().contains("authToken=emailchange." + user.getUserId() + ".myRecoveryToken"));

        service.onEmailChanged(versionedConfigAdmin.getConfig(), user, "oldEmail@email.com", false, false);

        email = mockEmailService.sent.take();
        assertEquals("oldEmail@email.com", email.getToAddress());
        // Must not share a limit with emails that anyone can request for this address
        assertEquals("EMAIL_CHANGED", email.getTypeTag());
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("authToken"));
        assertFalse(email.getContentText(), email.getContentText().contains("authToken"));
        assertTrue(email.getContentText(), email.getContentText().contains("/account"));
        verify(this.mockTokenVerifyStore, times(1)).createTokenWithExpiry(any(Duration.class), any());
    }

    @Test(timeout = 10_000L)
    public void testOnEmailLogin() throws Exception {
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig("myProject");
        UserModel user = MockModelUtil.getRandomUser().toBuilder().email("user@email.com").build();
        when(this.mockUserStore.createEmailToken(any(), any())).thenReturn("myAuthToken");

        service.onEmailLogin(versionedConfigAdmin.getConfig(), user, "myCode");

        assertNotNull(mockEmailService.sent.take());
        verify(this.mockUserStore).createEmailToken(user, Duration.ofMinutes(15));
    }

    @Test(timeout = 10_000L)
    public void testOnSignup() throws Exception {
        Account account = MockModelUtil.getRandomAccount().toBuilder()
                .email("user@email.com")
                .build();
        when(this.mockPlanStore.prettifyPlanName(any())).thenReturn("Starter");

        service.onAccountSignup(account);

        Email email = mockEmailService.sent.take();
        log.info("email {}", email);
        assertNotNull(email);
        assertFalse(email.getSubject(), email.getSubject().contains("__"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("__"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
    }

    @Test(timeout = 10_000L)
    public void testOnDigest() throws Exception {
        String projectId = "myProject";
        Account account = MockModelUtil.getRandomAccount().toBuilder()
                .email("user@email.com")
                .build();
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");

        service.onDigest(
                account,
                Digest.builder().from("Mar 1").to("Mar 7").projects(ImmutableList.of(
                        DigestProject.builder()
                                .author(MockModelUtil.getRandomUser())
                                .name("My Project")
                                .link("https://example.com")
                                .sections(ImmutableList.of(
                                        DigestSection.builder()
                                                .sectionName("Missed notifications")
                                                .items(ImmutableList.of(
                                                        DigestItem.builder()
                                                                .text("Someone commented")
                                                                .link("https://example.com")
                                                                .build(),
                                                        DigestItem.builder()
                                                                .text("Someone replied")
                                                                .link("https://example.com")
                                                                .build(),
                                                        DigestItem.builder()
                                                                .text("There is a new announcement")
                                                                .link("https://example.com")
                                                                .build()
                                                )).build(),
                                        DigestSection.builder()
                                                .sectionName("New feedback")
                                                .items(ImmutableList.of(
                                                        DigestItem.builder()
                                                                .text("I would like dark mode please")
                                                                .link("https://example.com")
                                                                .build(),
                                                        DigestItem.builder()
                                                                .text("How about you implement this other thing")
                                                                .link("https://example.com")
                                                                .build(),
                                                        DigestItem.builder()
                                                                .text("What if this button did everything")
                                                                .link("https://example.com")
                                                                .build()
                                                )).build(),
                                        DigestSection.builder()
                                                .sectionName("New users")
                                                .items(ImmutableList.of(
                                                        DigestItem.builder()
                                                                .text("Power House")
                                                                .link("https://example.com")
                                                                .build(),
                                                        DigestItem.builder()
                                                                .text("Gregory Gregoryson")
                                                                .link("https://example.com")
                                                                .build(),
                                                        DigestItem.builder()
                                                                .text("Sandy Sanderson")
                                                                .link("https://example.com")
                                                                .build()
                                                )).build()
                                )).build()
                )).build());

        Email email = mockEmailService.sent.take();
        log.info("email {}", email);
        assertNotNull(email);
        assertFalse(email.getSubject(), email.getSubject().contains("__"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("__"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
    }

    @Test(timeout = 10_000L)
    public void testOnTrialEnding() throws Exception {
        Instant trialEnd = Instant.now();
        Account account = MockModelUtil.getRandomAccount().toBuilder()
                .email("user@email.com")
                .build();
        when(this.mockPlanStore.prettifyPlanName(any())).thenReturn("Starter");

        service.onTrialEnding(account, trialEnd);

        Email email = mockEmailService.sent.take();
        log.info("email {}", email);
        assertNotNull(email);
        assertFalse(email.getSubject(), email.getSubject().contains("__"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("__"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
    }

    @Test(timeout = 10_000L)
    public void testOnTrialEndedHasPayment() throws Exception {
        Account account = MockModelUtil.getRandomAccount().toBuilder()
                .email("user@email.com")
                .build();
        when(this.mockPlanStore.prettifyPlanName(any())).thenReturn("Starter");

        service.onTrialEnded(account, true);

        Email email = mockEmailService.sent.take();
        log.info("email {}", email);
        assertNotNull(email);
        assertFalse(email.getSubject(), email.getSubject().contains("__"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("__"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
    }

    @Test(timeout = 10_000L)
    public void testOnProjectDeletionImminent() throws Exception {
        Account account = MockModelUtil.getRandomAccount().toBuilder()
                .email("user@email.com")
                .build();

        service.onProjectDeletionImminent(account);

        Email email = mockEmailService.sent.take();
        log.info("email {}", email);
        assertNotNull(email);
        assertFalse(email.getSubject(), email.getSubject().contains("__"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("__"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
    }

    @Test(timeout = 10_000L)
    public void testOnTrialEndedNoPayment() throws Exception {
        Account account = MockModelUtil.getRandomAccount().toBuilder()
                .email("user@email.com")
                .build();
        when(this.mockPlanStore.prettifyPlanName(any())).thenReturn("Starter");

        service.onTrialEnded(account, false);

        Email email = mockEmailService.sent.take();
        log.info("email {}", email);
        assertNotNull(email);
        assertFalse(email.getSubject(), email.getSubject().contains("__"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("__"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
    }

    @Test(timeout = 10_000L)
    public void testOnPostCreatedOnBehalfOf() throws Exception {
        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getVersionedConfigAdmin()).thenReturn(versionedConfigAdmin);
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder()
                .projectId(projectId)
                .title("Test Post Title")
                .categoryId(versionedConfigAdmin.getConfig().getContent().getCategories().get(0).getCategoryId())
                .build();
        UserModel author = MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId)
                .userId(IdUtil.randomId())
                .email("author@email.com")
                .emailNotify(true)
                .browserPushToken("browserPushToken")
                .build();
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");

        service.onPostCreatedOnBehalfOf(project, idea, author);

        Email email = mockEmailService.sent.take();
        BrowserPush push = mockBrowserPushService.sent.take();
        NotificationModel inApp = mockNotificationStore.sent.take();
        log.info("email {}", email);
        log.info("push {}", push);
        log.info("inApp {}", inApp);
        assertNotNull(email);
        assertFalse(email.getSubject(), email.getSubject().contains("__"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("__"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
        assertNotNull(push);
        assertFalse(push.getTitle(), push.getTitle().contains("__"));
        assertFalse(push.getBody(), push.getBody().contains("__"));
        assertNotNull(inApp);
        assertFalse(inApp.getDescription(), inApp.getDescription().contains("__"));
    }

    @Test(timeout = 10_000L)
    public void testOnPostCreatedOnBehalfOfNoEmail() throws Exception {
        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getVersionedConfigAdmin()).thenReturn(versionedConfigAdmin);
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder()
                .projectId(projectId)
                .title("Test Post Title")
                .categoryId(versionedConfigAdmin.getConfig().getContent().getCategories().get(0).getCategoryId())
                .build();
        UserModel author = MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId)
                .userId(IdUtil.randomId())
                .email(null) // No email
                .emailNotify(true)
                .browserPushToken("browserPushToken")
                .build();
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");

        service.onPostCreatedOnBehalfOf(project, idea, author);

        // Only browser push and in-app should be sent (no email)
        BrowserPush push = mockBrowserPushService.sent.take();
        NotificationModel inApp = mockNotificationStore.sent.take();
        assertNotNull(push);
        assertNotNull(inApp);
    }

    @Test(timeout = 10_000L)
    public void testOnPostCreatedOnBehalfOfEmailNotifyDisabled() throws Exception {
        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getVersionedConfigAdmin()).thenReturn(versionedConfigAdmin);
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder()
                .projectId(projectId)
                .title("Test Post Title")
                .categoryId(versionedConfigAdmin.getConfig().getContent().getCategories().get(0).getCategoryId())
                .build();
        UserModel author = MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId)
                .userId(IdUtil.randomId())
                .email("author@email.com")
                .emailNotify(false) // Email notifications disabled
                .browserPushToken("browserPushToken")
                .build();
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");

        service.onPostCreatedOnBehalfOf(project, idea, author);

        // Only browser push and in-app should be sent (no email due to emailNotify=false)
        BrowserPush push = mockBrowserPushService.sent.take();
        NotificationModel inApp = mockNotificationStore.sent.take();
        assertNotNull(push);
        assertNotNull(inApp);
    }

    @Test(timeout = 10_000L)
    public void testOnPostCreatedOnBehalfOfNoBrowserPushToken() throws Exception {
        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getVersionedConfigAdmin()).thenReturn(versionedConfigAdmin);
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder()
                .projectId(projectId)
                .title("Test Post Title")
                .categoryId(versionedConfigAdmin.getConfig().getContent().getCategories().get(0).getCategoryId())
                .build();
        UserModel author = MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId)
                .userId(IdUtil.randomId())
                .email("author@email.com")
                .emailNotify(true)
                .browserPushToken(null) // No browser push token
                .build();
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");

        service.onPostCreatedOnBehalfOf(project, idea, author);

        // Only email and in-app should be sent (no browser push)
        Email email = mockEmailService.sent.take();
        NotificationModel inApp = mockNotificationStore.sent.take();
        assertNotNull(email);
        assertNotNull(inApp);
    }

    @Test(timeout = 10_000L)
    public void testRecipientsOfPublicPost() throws Exception {
        for (IdeaVisibility visibility : new IdeaVisibility[]{null, IdeaVisibility.PUBLIC}) {
            assertRecipients(visibility, false, true, ImmutableSet.of("author", "user", "mod", "admin"));
            assertRecipients(visibility, false, false, ImmutableSet.of("author", "user", "mod", "admin"));
        }
    }

    @Test(timeout = 10_000L)
    public void testRecipientsOfPrivatePost() throws Exception {
        assertRecipients(IdeaVisibility.PRIVATE, false, true, ImmutableSet.of("mod", "admin"));
        assertRecipients(IdeaVisibility.PRIVATE, false, false, ImmutableSet.of("mod", "admin"));
        assertRecipients(IdeaVisibility.PRIVATE, true, false, ImmutableSet.of("mod", "admin"));
    }

    @Test(timeout = 10_000L)
    public void testRecipientsOfPostInHiddenStatus() throws Exception {
        assertRecipients(null, true, true, ImmutableSet.of("mod", "admin"));
        assertRecipients(null, true, false, ImmutableSet.of("author", "mod", "admin"));
    }

    @Test(timeout = 10_000L)
    public void testStatusChangeRecipients() throws Exception {
        runEventsSynchronously();
        String projectId = "myProject";
        ConfigAdmin config = ModelUtil.createEmptyConfig(projectId).getConfig();
        Category category = config.getContent().getCategories().get(0);
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder()
                .projectId(projectId)
                .authorUserId("author")
                .categoryId(category.getCategoryId())
                .statusId(category.getWorkflow().getStatuses().get(0).getStatusId())
                .visibility(null)
                .fundersCount(0L).votersCount(0L)
                .expressions(ImmutableMap.of())
                .build();
        when(this.mockUserStore.getUsers(any(), any())).thenAnswer(call -> call.<ImmutableCollection<String>>getArgument(1).stream()
                .collect(ImmutableMap.toImmutableMap(id -> id, id -> recipient(projectId, id, null, null))));
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");
        when(this.mockVoteStore.voteListByTarget(any(), any(), any())).thenReturn(new VoteStore.ListResponse<>(ImmutableList.of(
                VoteModel.builder().mergedFromPostIds(ImmutableSet.of()).projectId(projectId).userId("author").targetId(idea.getIdeaId()).vote(1).build(),
                VoteModel.builder().mergedFromPostIds(ImmutableSet.of()).projectId(projectId).userId("voter").targetId(idea.getIdeaId()).vote(1).build()), Optional.empty()));
        when(this.mockVoteStore.expressListByTarget(any(), any(), any())).thenReturn(new VoteStore.ListResponse<>(ImmutableList.of(
                ExpressModel.builder().mergedExpressions(ImmutableSet.of()).projectId(projectId).userId("voter").targetId(idea.getIdeaId()).expressions(ImmutableSet.of()).build(),
                ExpressModel.builder().mergedExpressions(ImmutableSet.of()).projectId(projectId).userId("reacted").targetId(idea.getIdeaId()).expressions(ImmutableSet.of()).build()), Optional.empty()));

        when(this.mockVoteStore.fundListByTarget(any(), any(), any())).thenReturn(new VoteStore.ListResponse<>(ImmutableList.of(
                FundModel.builder().projectId(projectId).userId("funder").targetId(idea.getIdeaId()).fundAmount(1L).build()), Optional.empty()));

        // Author did not vote
        service.onStatusOrResponseChanged(config, idea, true, false, Optional.empty());
        assertTrue(mockEmailService.sent.peek().getContentText().contains("A post you created"));
        assertSentTo(ImmutableSet.of("author"));

        service.onStatusOrResponseChanged(config, idea, true, false, Optional.of(recipient(projectId, "author", null, null)));
        assertSentTo(ImmutableSet.of());

        // Each user is only notified once
        service.onStatusOrResponseChanged(config, idea.toBuilder().fundersCount(1L).votersCount(2L).expressions(ImmutableMap.of("x", 2L)).build(),
                true, false, Optional.empty());
        Map<String, String> actionByEmail = Maps.newHashMap();
        for (Email email : mockEmailService.sent) {
            Matcher matcher = Pattern.compile("A post you ([a-z ]+),").matcher(email.getContentText());
            assertTrue(email.getContentText(), matcher.find());
            actionByEmail.put(email.getToAddress(), matcher.group(1));
        }
        assertEquals(ImmutableMap.of(
                recipient(projectId, "author", null, null).getEmail(), "created",
                recipient(projectId, "funder", null, null).getEmail(), "funded",
                recipient(projectId, "voter", null, null).getEmail(), "voted on",
                recipient(projectId, "reacted", null, null).getEmail(), "reacted to"), actionByEmail);
        for (BrowserPush push : mockBrowserPushService.sent) {
            assertFalse(push.getUrl(), push.getUrl().contains("authToken"));
        }
        assertSentTo(ImmutableSet.of("author", "funder", "voter", "reacted"));
    }

    @Test(timeout = 10_000L)
    public void testPostCreatedSkipsAuthor() throws Exception {
        runEventsSynchronously();
        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder().projectId(projectId).visibility(null).build();
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getProjectId()).thenReturn(projectId);
        when(project.getVersionedConfigAdmin()).thenReturn(versionedConfigAdmin);
        when(project.getCategory(any())).thenReturn(Optional.of(versionedConfigAdmin.getConfig().getContent().getCategories().get(0).toBuilder()
                .subscription(Subscription.builder().build()).build()));
        when(this.mockUserStore.getUsers(any(), any())).thenAnswer(call -> call.<ImmutableCollection<String>>getArgument(1).stream()
                .collect(ImmutableMap.toImmutableMap(id -> id, id -> recipient(projectId, id, null, null))));
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");
        when(this.mockVoteStore.voteListByTarget(any(), any(), any())).thenReturn(new VoteStore.ListResponse<>(ImmutableList.of(
                VoteModel.builder().mergedFromPostIds(ImmutableSet.of()).projectId(projectId).userId("author").targetId(idea.getCategoryId()).vote(1).build(),
                VoteModel.builder().mergedFromPostIds(ImmutableSet.of()).projectId(projectId).userId("subscriber").targetId(idea.getCategoryId()).vote(1).build()), Optional.empty()));

        service.onPostCreated(project, idea, new NotifySubscribers("title", "body"), recipient(projectId, "author", null, null));
        assertSentTo(ImmutableSet.of("subscriber"));
    }

    @Test(timeout = 10_000L)
    public void testStopFinishesStartedNotifications() throws Exception {
        String projectId = "myProject";
        ConfigAdmin config = ModelUtil.createEmptyConfig(projectId).getConfig();
        TransactionModel transaction = MockModelUtil.getRandomTransaction().toBuilder()
                .transactionType(TransactionType.INCOME.name()).projectId(projectId).targetId(null).build();
        CountDownLatch started = new CountDownLatch(1);
        when(this.mockUserStore.createToken(any(), any(), any())).thenAnswer(call -> {
            started.countDown();
            Thread.sleep(20);
            return "myAuthToken";
        });
        for (int i = 0; i < 20; i++) {
            service.onCreditChanged(config, recipient(projectId, "user" + i, null, null), transaction);
        }
        started.await();

        ((NotificationServiceImpl) service).stopAsync().awaitTerminated();

        assertEquals(20, mockEmailService.sent.size());
        assertEquals(20, mockBrowserPushService.sent.size());
        assertEquals(20, mockNotificationStore.sent.size());
    }

    private void runEventsSynchronously() throws Exception {
        for (String name : new String[]{"eventExecutor", "browserPushExecutor"}) {
            Field executorField = NotificationServiceImpl.class.getDeclaredField(name);
            executorField.setAccessible(true);
            ((KeyedFairExecutor) executorField.get(service)).shutdownNow();
            executorField.set(service, new KeyedFairExecutor(name, 1, 1, 1, 1) {
                @Override
                public boolean submit(String key, Runnable task) {
                    task.run();
                    return true;
                }
            });
        }
    }

    private void assertRecipients(IdeaVisibility visibility, boolean isStatusHidden, boolean statusChanged, ImmutableSet<String> expected) throws Exception {
        // Run synchronously to be able to tell that a notification was not sent
        runEventsSynchronously();

        String projectId = "myProject";
        VersionedConfigAdmin versionedConfigAdmin = ModelUtil.createEmptyConfig(projectId);
        Category category = versionedConfigAdmin.getConfig().getContent().getCategories().get(0);
        ImmutableMap<String, UserModel> users = ImmutableMap.of(
                "author", recipient(projectId, "author", null, null),
                "user", recipient(projectId, "user", null, "someone"),
                "mod", recipient(projectId, "mod", true, null),
                "admin", recipient(projectId, "admin", null, "adminAccountId"));
        UserModel sender = recipient(projectId, "sender", true, null);
        IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder()
                .projectId(projectId)
                .authorUserId("author")
                .categoryId(category.getCategoryId())
                .statusId(category.getWorkflow().getStatuses().get(0).getStatusId())
                .visibility(visibility)
                .votersCount(4L).voteValue(4L)
                .build();
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getProjectId()).thenReturn(projectId);
        when(project.getVersionedConfigAdmin()).thenReturn(versionedConfigAdmin);
        when(project.getCategory(any())).thenReturn(Optional.of(category.toBuilder().subscription(Subscription.builder().build()).build()));
        when(project.isStatusHidden(idea.getCategoryId(), idea.getStatusId())).thenReturn(isStatusHidden);
        when(project.isAdmin("adminAccountId")).thenReturn(true);
        when(this.mockProjectStore.getProject(any(), anyBoolean())).thenReturn(Optional.of(project));
        when(this.mockVoteStore.voteListByTarget(any(), any(), any())).thenReturn(new VoteStore.ListResponse<>(users.keySet().stream()
                .map(userId -> VoteModel.builder().mergedFromPostIds(ImmutableSet.of())
                        .userId(userId)
                        .projectId(projectId)
                        .targetId(idea.getIdeaId())
                        .vote(1)
                        .build())
                .collect(ImmutableList.toImmutableList()), Optional.empty()));
        when(this.mockUserStore.getUsers(any(), any())).thenReturn(users);
        when(this.mockUserStore.getUser(any(), any())).thenAnswer(i -> Optional.ofNullable(users.get(i.<String>getArgument(1))));
        when(this.mockUserStore.createToken(any(), any(), any())).thenReturn("myAuthToken");

        service.onStatusOrResponseChanged(versionedConfigAdmin.getConfig(), idea, statusChanged, !statusChanged, Optional.empty());
        assertSentTo(expected);

        if (statusChanged) {
            return;
        }

        service.onPostCreated(project, idea, new NotifySubscribers("title", "body"), sender);
        assertSentTo(expected);

        users.values().forEach(user -> service.onPostCreatedOnBehalfOf(project, idea.toBuilder()
                .authorUserId(user.getUserId().equals("author") ? "author" : "other").build(), user));
        assertSentTo(expected);

        users.keySet().forEach(userId -> service.onCommentReply(
                versionedConfigAdmin.getConfig(),
                idea,
                Optional.of(MockModelUtil.getRandomComment().toBuilder().authorUserId(userId).build()),
                MockModelUtil.getRandomComment(),
                sender));
        assertSentTo(expected);
    }

    private void assertSentTo(ImmutableSet<String> expected) {
        List<NotificationModel> inApps = new ArrayList<>();
        mockNotificationStore.sent.drainTo(inApps);
        assertEquals(expected, inApps.stream().map(NotificationModel::getUserId).collect(ImmutableSet.toImmutableSet()));
        List<Email> emails = new ArrayList<>();
        mockEmailService.sent.drainTo(emails);
        assertEquals(expected.size(), emails.size());
        List<BrowserPush> pushes = new ArrayList<>();
        mockBrowserPushService.sent.drainTo(pushes);
        assertEquals(expected.size(), pushes.size());
    }

    private UserModel recipient(String projectId, String userId, Boolean isMod, String ssoGuid) {
        return MockModelUtil.getRandomUser().toBuilder()
                .projectId(projectId)
                .userId(userId)
                .isMod(isMod)
                .ssoGuid(ssoGuid)
                .email(userId + "@email.com")
                .emailNotify(true)
                .browserPushToken("browserPushToken")
                .build();
    }

    @Test(timeout = 10_000L)
    public void testOnAdminForgotPassword() throws Exception {
        Account account = mock(Account.class);
        when(account.getAccountId()).thenReturn("myAccount");
        when(account.getName()).thenReturn("Joe");
        when(account.getEmail()).thenReturn("joe@email.com");

        service.onAdminForgotPassword(account, "myAccount:myToken");

        Email email = mockEmailService.sent.take();
        assertTrue(email.getContentHtml(), email.getContentHtml().contains("/reset-password#token=myAccount%3AmyToken"));
        assertTrue(email.getContentText(), email.getContentText().contains("/reset-password#token=myAccount%3AmyToken"));
        assertFalse(email.getContentHtml(), email.getContentHtml().contains("?token="));
    }

    @Test(timeout = 10_000L)
    public void testOnAdminForgotPasswordOauth() throws Exception {
        Account account = mock(Account.class);
        when(account.getAccountId()).thenReturn("myAccount");
        when(account.getName()).thenReturn("Joe");
        when(account.getEmail()).thenReturn("joe@email.com");

        service.onAdminForgotPasswordOauth(account);

        Email email = mockEmailService.sent.take();
        assertTrue(email.getContentHtml(), email.getContentHtml().contains("/login\""));
        assertTrue(email.getContentText(), email.getContentText().contains("Google or GitHub"));
        assertFalse(email.getContentText(), email.getContentText().contains("__"));
    }

    @Test(timeout = 10_000L)
    public void testInvoiceLink() throws Exception {
        service.onInvoicePaymentSuccess("myAccount", "joe@email.com", "in_1", Optional.of("https://invoice.stripe.com/i/1"), false);
        assertTrue(mockEmailService.sent.take().getContentText().contains("https://invoice.stripe.com/i/1"));
        service.onInvoicePaymentSuccess("myAccount", "joe@email.com", "in_1", Optional.empty(), false);
        assertTrue(mockEmailService.sent.take().getContentText().contains("/dashboard/billing"));
    }

    private KeyPair generateKeyPair() {
        try {
            Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());

            ECNamedCurveParameterSpec parameterSpec = ECNamedCurveTable.getParameterSpec(CURVE);

            KeyPairGenerator keyPairGenerator = KeyPairGenerator.getInstance(ALGORITHM, PROVIDER_NAME);
            keyPairGenerator.initialize(parameterSpec);

            return keyPairGenerator.generateKeyPair();
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private String encodePublicKey(KeyPair keyPair) {
        return Base64Encoder.encodeUrl(Utils.encode((ECPublicKey) keyPair.getPublic()));
    }

    private String encodePrivateKey(KeyPair keyPair) {
        return Base64Encoder.encodeUrl(Utils.encode((ECPrivateKey) keyPair.getPrivate()));
    }
}