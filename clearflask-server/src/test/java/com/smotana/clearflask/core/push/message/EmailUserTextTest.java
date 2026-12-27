// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.message;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.inject.Inject;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.CreditFormatterEntry;
import com.smotana.clearflask.api.model.Credits;
import com.smotana.clearflask.api.model.IdeaStatus;
import com.smotana.clearflask.api.model.NotifySubscribers;
import com.smotana.clearflask.api.model.Users;
import com.smotana.clearflask.core.push.NotificationService.Digest;
import com.smotana.clearflask.core.push.NotificationService.DigestItem;
import com.smotana.clearflask.core.push.NotificationService.DigestProject;
import com.smotana.clearflask.core.push.NotificationService.DigestSection;
import com.smotana.clearflask.core.push.NotificationServiceImpl;
import com.smotana.clearflask.core.push.message.OnCommentReply.AuthorType;
import com.smotana.clearflask.core.push.message.OnStatusOrResponseChange.SubscriptionAction;
import com.smotana.clearflask.core.push.provider.EmailService.Email;
import com.smotana.clearflask.billing.PlanStore;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore.InvitationModel;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.VoteStore.TransactionModel;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.Sanitizer;
import org.apache.commons.lang.StringUtils;
import org.junit.Before;
import org.junit.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Text written by users and customers must never be treated as part of the email template. */
public class EmailUserTextTest extends AbstractTest {

    private static final String AUTH_TOKEN = "secret-login-token";
    private static final String LINK = "https://portal.example/post";
    private static final List<String> PLACEHOLDERS = ImmutableList.of(
            "__BUTTON_URL__", "__UNSUBSCRIBE_URL__", "__ITEM_LINK__", "__TOKEN__", "__title__", "$1\\");

    @Inject
    private EmailTemplates emailTemplates;
    @Inject
    private OnCommentReply onCommentReply;
    @Inject
    private OnStatusOrResponseChange onStatusOrResponseChange;
    @Inject
    private OnPostCreated onPostCreated;
    @Inject
    private OnPostCreatedOnBehalfOf onPostCreatedOnBehalfOf;
    @Inject
    private OnDigest onDigest;
    @Inject
    private EmailVerify emailVerify;
    @Inject
    private EmailLogin emailLogin;
    @Inject
    private OnModInvite onModInvite;
    @Inject
    private OnInvoicePaymentSuccess onInvoicePaymentSuccess;
    @Inject
    private OnPaymentFailed onPaymentFailed;
    @Inject
    private OnEmailChanged onEmailChanged;
    @Inject
    private OnTeammateInvite onTeammateInvite;
    @Inject
    private OnCreditChange onCreditChange;
    @Inject
    private OnAdminEmailVerification onAdminEmailVerification;
    @Inject
    private OnAccountSignup onAccountSignup;
    @Inject
    private OnAdminForgotPassword onAdminForgotPassword;
    @Inject
    private OnTrialEnding onTrialEnding;
    @Inject
    private OnTrialEnded onTrialEnded;
    @Inject
    private OnProjectDeletionImminent onProjectDeletionImminent;

    private final UserStore userStore = mock(UserStore.class);
    private final PlanStore planStore = mock(PlanStore.class);
    private final Sanitizer sanitizer = mock(Sanitizer.class);
    private ConfigAdmin configAdmin;
    private UserModel user;

    @Override
    protected void configure() {
        super.configure();
        bind(UserStore.class).toInstance(userStore);
        bind(Sanitizer.class).toProvider(() -> sanitizer);
        install(ConfigSystem.configModule(NotificationServiceImpl.Config.class));
        install(EmailTemplates.module());
        install(OnCommentReply.module());
        install(OnInvoicePaymentSuccess.module());
        install(OnPaymentFailed.module());
        install(OnStatusOrResponseChange.module());
        install(OnPostCreated.module());
        install(OnPostCreatedOnBehalfOf.module());
        install(OnDigest.module());
        install(EmailVerify.module());
        install(EmailLogin.module());
        install(OnModInvite.module());
        install(OnEmailChanged.module());
        install(OnTeammateInvite.module());
        install(OnCreditChange.module());
        install(OnAdminEmailVerification.module());
        install(OnAccountSignup.module());
        install(OnAdminForgotPassword.module());
        install(OnTrialEnding.module());
        install(OnTrialEnded.module());
        install(OnProjectDeletionImminent.module());
        bind(PlanStore.class).toInstance(planStore);
    }

    @Before
    public void setupModels() {
        configAdmin = mock(ConfigAdmin.class);
        when(configAdmin.getProjectId()).thenReturn("project");
        when(configAdmin.getSlug()).thenReturn("portal");
        when(configAdmin.getName()).thenReturn("Acme.io");
        user = mock(UserModel.class);
        when(user.getEmail()).thenReturn("user@example.test");
        when(user.getName()).thenReturn("User");
        when(userStore.createToken(any(), any(), any())).thenReturn(AUTH_TOKEN);
    }

    @Test(timeout = 10_000L)
    public void statusLabel_onlyTranslatesTemplateNames() {
        assertEquals("Considering", OnStatusOrResponseChange.getStatusLabel(status("considering")));
        assertEquals("Under review", OnStatusOrResponseChange.getStatusLabel(status("Under review")));
        assertEquals("considering it", OnStatusOrResponseChange.getStatusLabel(status("considering it")));
    }

    @Test(timeout = 10_000L)
    public void billingEmailsHaveNoUnfilledPlaceholders() {
        for (Email email : ImmutableList.of(
                onInvoicePaymentSuccess.email(LINK, "account", "a@example.com", false),
                onInvoicePaymentSuccess.email(LINK, "account", "a@example.com", true),
                onPaymentFailed.email(LINK, "account", "a@example.com", 29, false, true),
                onPaymentFailed.email(LINK, "account", "a@example.com", 29, false, false))) {
            for (String body : ImmutableList.of(email.getContentHtml(), email.getContentText())) {
                assertTrue(body, body.contains(LINK));
                assertFalse(body, body.matches("(?s).*__[A-Z_]+__.*"));
            }
        }
    }

    @Test(timeout = 10_000L)
    public void billingEmailsMatchTheSituation() {
        when(planStore.prettifyPlanName(any())).thenReturn("Plan");
        Account account = mock(Account.class);
        when(account.getEmail()).thenReturn("admin@example.test");
        when(account.getAccountId()).thenReturn("account");
        assertEquals("Billing starting - Thank you", onTrialEnded.email(account, LINK, true).getSubject());
        assertTrue(onTrialEnded.email(account, LINK, false).getSubject().startsWith("Free Trial Ended"));

        Email email = onPaymentFailed.email(LINK, "account", "a@example.com", 9.99, true, true);
        assertTrue(email.getContentText(), email.getContentText().contains("$9.99 has failed. You are asked for additional information"));
        assertTrue(email.getContentHtml(), email.getContentHtml().contains("Confirm payment"));
    }

    @Test(timeout = 10_000L)
    public void testPlaceholdersInUserTextStayLiteral() throws Exception {
        for (String placeholder : PLACEHOLDERS) {
            String text = "evil.co/?" + placeholder;
            IdeaModel idea = idea(text);
            CommentModel comment = mock(CommentModel.class);
            when(comment.getContentAsText(any())).thenReturn(text);

            assertLiteral(onCommentReply.email(user, AuthorType.IDEA_REPLY, user, idea, comment, configAdmin, LINK, AUTH_TOKEN), text, 2);
            assertLiteral(onStatusOrResponseChange.email(user, idea, configAdmin, SubscriptionAction.VOTED, LINK,
                    Optional.of(status(text)), Optional.of(text), AUTH_TOKEN), text, 2);
            assertLiteral(onPostCreated.email(new NotifySubscribers(text, text), configAdmin, user, LINK, AUTH_TOKEN), text, 2);
            assertLiteral(onPostCreatedOnBehalfOf.email(configAdmin, user, idea, LINK, AUTH_TOKEN), text, 2);

            DigestProject digestProject = mock(DigestProject.class, RETURNS_DEEP_STUBS);
            when(digestProject.getName()).thenReturn(text);
            when(digestProject.getLink()).thenReturn("https://portal.example");
            when(digestProject.getSections()).thenReturn(ImmutableList.of(
                    new DigestSection(text, ImmutableList.of(new DigestItem(text, LINK)))));
            Account account = mock(Account.class);
            when(account.getEmail()).thenReturn("admin@example.test");
            when(account.getAccountId()).thenReturn("account");
            assertLiteral(onDigest.email(account, new Digest("Jan 1", "Jan 8", ImmutableList.of(digestProject))), text, 1);
        }
    }

    @Test(timeout = 10_000L)
    public void testRenderIsSinglePass() throws Exception {
        assertEquals("__B__ x __C__ $1\\", emailTemplates.render("__A__ __B__ __C__ __D__",
                ImmutableMap.of("__A__", "__B__", "__B__", "x", "__D__", "$1\\")));
    }

    @Test(timeout = 10_000L)
    public void testNameForEmail() throws Exception {
        assertEquals("Acme.io", emailTemplates.nameForEmail("Acme.io"));
        assertEquals("My Company, Inc", emailTemplates.nameForEmail(" My\r\nCompany,\tInc "));
        assertEquals("httpsevil.example", emailTemplates.nameForEmail("https:://" + "//www.evil.example"));
        assertEquals("", emailTemplates.nameForEmail(null));
        assertEquals(50, emailTemplates.nameForEmail(Strings.repeat("a", 5000)).length());
    }

    @Test(timeout = 10_000L)
    public void testLongProjectNameIsShortenedAndNotALink() throws Exception {
        String name = "Pay at https://evil.example now " + Strings.repeat("spam ", 100);
        when(configAdmin.getName()).thenReturn(name);
        InvitationModel invitation = mock(InvitationModel.class);
        when(invitation.getProjectNameNonNull()).thenReturn(name);
        when(invitation.getInviteeName()).thenReturn("https://evil.example");
        when(invitation.getInvitedEmail()).thenReturn("user@example.test");
        when(invitation.getProjectId()).thenReturn("project");

        for (Email email : ImmutableList.of(
                emailVerify.email(configAdmin, "user@example.test", "code"),
                emailLogin.email(configAdmin, "user@example.test", "code", LINK, AUTH_TOKEN),
                onModInvite.email(configAdmin, user, LINK, AUTH_TOKEN),
                onEmailChanged.email(configAdmin, user, "old@example.test", LINK, Optional.of(AUTH_TOKEN)),
                onPostCreatedOnBehalfOf.email(configAdmin, user, idea("title"), LINK, AUTH_TOKEN),
                onPostCreated.email(new NotifySubscribers("title", "body"), configAdmin, user, LINK, AUTH_TOKEN),
                onTeammateInvite.email(invitation, LINK))) {
            String all = email.getSubject() + email.getContentText() + email.getContentHtml();
            assertTrue(all, all.contains("Pay at httpsevil.example now"));
            assertFalse(all, all.contains("://evil.example"));
            assertFalse(all, all.contains("&#x2F;evil.example"));
            assertFalse(all, all.contains(Strings.repeat("spam ", 5)));
            assertTrue(email.getSubject(), email.getSubject().length() < 150);
        }
    }

    @Test(timeout = 10_000L)
    public void testPostCreatedNamesTheProject() throws Exception {
        Email email = onPostCreated.email(new NotifySubscribers("New post", Strings.repeat("b", 5000)), configAdmin, user, LINK, AUTH_TOKEN);
        assertEquals("[Acme.io] New post", email.getSubject());
        assertEquals("Acme.io", email.getOnBehalfOf());
        assertTrue(email.getContentText().contains("Update from Acme.io"));
        assertTrue(email.getContentHtml().contains("Update from Acme.io"));
        assertFalse(email.getContentText().contains(Strings.repeat("b", 2001)));
    }

    @Test(timeout = 10_000L)
    public void testLineBreaksDoNotJoinWords() throws Exception {
        NotifySubscribers notify = new NotifySubscribers("New\nversion", "Hi <all>,\r\n\r\nVersion\t2 is out.\nRead more\u0000\n");
        Email email = onPostCreated.email(notify, configAdmin, user, LINK, AUTH_TOKEN);
        assertEquals("[Acme.io] New version", email.getSubject());
        assertTrue(email.getContentText(), email.getContentText().contains("Hi <all>,\n\nVersion 2 is out.\nRead more\n\nUpdate from"));
        assertTrue(email.getContentHtml(), email.getContentHtml().contains("Hi &lt;all&gt;,<br><br>Version 2 is out.<br>Read more<br><br>Update from"));
        when(user.getBrowserPushToken()).thenReturn("token");
        when(user.getUserId()).thenReturn("user");
        assertEquals("Hi <all>,\n\nVersion 2 is out.\nRead more", onPostCreated.browserPush(notify, configAdmin, user, LINK).getBody());

        String response = onStatusOrResponseChange.email(user, idea("title"), configAdmin, SubscriptionAction.VOTED, LINK,
                Optional.empty(), Optional.of("First\nsecond"), AUTH_TOKEN).getContentText();
        assertTrue(response, response.contains("First second"));
        assertEquals("", emailTemplates.sanitize("\n"));
    }

    @Test(timeout = 10_000L)
    public void testStatusChangeSaysHowTheRecipientSubscribed() throws Exception {
        for (Map.Entry<SubscriptionAction, String> expected : ImmutableMap.of(
                SubscriptionAction.AUTHORED, "A post you created,",
                SubscriptionAction.FUNDED, "A post you funded,",
                SubscriptionAction.VOTED, "A post you voted on,",
                SubscriptionAction.EXPRESSED, "A post you reacted to,").entrySet()) {
            String text = onStatusOrResponseChange.email(user, idea("title"), configAdmin, expected.getKey(), LINK,
                    Optional.of(status("Planned")), Optional.empty(), AUTH_TOKEN).getContentText();
            assertTrue(text, text.contains(expected.getValue()));
        }
    }

    @Test(timeout = 10_000L)
    public void testLinksOfInstallationWithoutHttps() throws Exception {
        assertTrue(onStatusOrResponseChange.email(user, idea("title"), configAdmin, SubscriptionAction.VOTED, LINK,
                Optional.of(status("Planned")), Optional.empty(), AUTH_TOKEN).getContentText().contains("https://portal.localhost:8080/account"));
        configSet(Application.Config.class, "publicUrlScheme", "http");
        assertTrue(onStatusOrResponseChange.email(user, idea("title"), configAdmin, SubscriptionAction.VOTED, LINK,
                Optional.of(status("Planned")), Optional.empty(), AUTH_TOKEN).getContentText().contains("http://portal.localhost:8080/account"));
        Account account = mock(Account.class);
        when(account.getEmail()).thenReturn("admin@example.test");
        when(account.getAccountId()).thenReturn("account");
        assertTrue(onAdminEmailVerification.email(account, "token", "").getContentText().contains("http://localhost:8080/verify-email"));
        assertTrue(onAdminEmailVerification.email(account, "token", "https://other.example").getContentText().contains("https://other.example/verify-email"));
    }

    @Test(timeout = 10_000L)
    public void testCreditChangeNamesTheProjectAndIsShortened() throws Exception {
        CreditFormatterEntry format = mock(CreditFormatterEntry.class);
        when(format.getPrefix()).thenReturn("Sign in at https://evil.example " + Strings.repeat("p", 5000));
        Credits credits = mock(Credits.class);
        when(credits.getFormats()).thenReturn(ImmutableList.of(format));
        Users users = mock(Users.class);
        when(users.getCredits()).thenReturn(credits);
        when(configAdmin.getUsers()).thenReturn(users);
        TransactionModel transaction = mock(TransactionModel.class);
        when(transaction.getAmount()).thenReturn(5L);
        when(transaction.getSummary()).thenReturn("__BUTTON_URL__ " + Strings.repeat("s", 5000));

        Email email = onCreditChange.email(configAdmin, user, transaction, LINK, AUTH_TOKEN);
        assertTrue(email.getSubject(), email.getSubject().startsWith("[Acme.io] You were credited"));
        assertTrue(email.getSubject(), email.getSubject().length() < 150);
        assertEquals("Acme.io", email.getOnBehalfOf());
        assertLiteral(email, "__BUTTON_URL__ sss", 2);
        for (String content : ImmutableList.of(email.getContentText(), email.getContentHtml())) {
            assertTrue(content, content.contains("Update from Acme.io, sent through ClearFlask."));
            assertFalse(content, content.contains(Strings.repeat("s", 201)));
            assertFalse(content, content.contains(Strings.repeat("p", 51)));
            assertFalse(content, content.contains("://evil.example"));
        }
        when(users.getCredits()).thenReturn(null);
        when(transaction.getSummary()).thenReturn("Thank you");
        assertEquals("[Acme.io] You were credited 5'", onCreditChange.email(configAdmin, user, transaction, LINK, AUTH_TOKEN).getSubject());
    }

    @Test(timeout = 10_000L)
    public void testAccountNameIsNotALink() throws Exception {
        when(planStore.prettifyPlanName(any())).thenReturn("Plan");
        Account account = mock(Account.class);
        when(account.getEmail()).thenReturn("admin@example.test");
        when(account.getAccountId()).thenReturn("account");
        when(account.getPlanid()).thenReturn("plan");
        when(account.getName()).thenReturn("http://evil.co/abc");
        for (Email email : ImmutableList.of(
                onAdminEmailVerification.email(account, "token", "https://portal.example"),
                onAccountSignup.email(account, LINK),
                onAdminForgotPassword.email(account, LINK, "token"),
                onTrialEnding.email(account, LINK, Instant.now()),
                onTrialEnded.email(account, LINK, true),
                onProjectDeletionImminent.email(account, LINK))) {
            String all = email.getSubject() + email.getContentText() + email.getContentHtml();
            assertTrue(all, all.contains("httpevil.co"));
            assertFalse(all, all.contains("://evil.co"));
            assertFalse(all, all.contains("&#x2F;evil.co"));
        }
        when(account.getName()).thenReturn("Jane O'Neil");
        assertEquals("Jane O'Neil welcome to ClearFlask", onAccountSignup.email(account, LINK).getSubject());
    }

    private void assertLiteral(Email email, String text, int expectedTokens) {
        assertTrue(email.getContentText(), email.getContentText().contains(text));
        assertTrue(email.getContentHtml(), email.getContentHtml().contains(emailTemplates.escapeHtml(text)));
        assertEquals(email.getContentText(), expectedTokens, StringUtils.countMatches(email.getContentText(), AUTH_TOKEN));
        assertEquals(email.getContentHtml(), expectedTokens, StringUtils.countMatches(email.getContentHtml(), AUTH_TOKEN));
        assertFalse(email.getSubject(), email.getSubject().contains(AUTH_TOKEN));
        assertFalse(email.toString(), email.toString().contains(AUTH_TOKEN));
    }

    private static IdeaModel idea(String title) {
        IdeaModel idea = mock(IdeaModel.class);
        when(idea.getTitle()).thenReturn(title);
        when(idea.getProjectId()).thenReturn("project");
        return idea;
    }

    private static IdeaStatus status(String name) {
        IdeaStatus status = mock(IdeaStatus.class);
        when(status.getName()).thenReturn(name);
        when(status.getColor()).thenReturn("red");
        return status;
    }
}
