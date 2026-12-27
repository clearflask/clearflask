// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.provider;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.amazonaws.services.simpleemailv2.AmazonSimpleEmailServiceV2;
import com.amazonaws.services.simpleemailv2.model.SendEmailRequest;
import com.amazonaws.services.simpleemailv2.model.SendEmailResult;
import com.google.common.collect.ImmutableSet;
import com.google.common.io.Resources;
import com.google.common.util.concurrent.GuavaRateLimiters;
import com.google.inject.Inject;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.core.push.provider.EmailService.Email;
import com.smotana.clearflask.testutil.AbstractTest;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import javax.mail.internet.InternetAddress;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ThreadPoolExecutor;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class EmailServiceImplTest extends AbstractTest {

    @Inject
    private EmailServiceImpl service;

    private final AmazonSimpleEmailServiceV2 ses = mock(AmazonSimpleEmailServiceV2.class);
    private final Environment env = Environment.PRODUCTION_AWS;

    @Override
    protected void configure() {
        super.configure();
        when(ses.sendEmail(any())).thenReturn(new SendEmailResult().withMessageId("id"));
        bind(Environment.class).toInstance(env);
        bind(AmazonSimpleEmailServiceV2.class).toInstance(ses);
        install(GuavaRateLimiters.module());
        install(EmailServiceImpl.module());
    }

    @Test(timeout = 30_000L)
    public void testExhaustedEmailsLeaveOtherKindsWorking() throws Exception {
        configSet(EmailServiceImpl.Config.class, "projectRateLimitShare", "0");
        configSet(EmailServiceImpl.Config.class, "recipientLoginHourlyLimit", "0");
        for (int i = 0; i < 200; i++) {
            service.send(email("EMAIL_VERIFY", "project", "user" + i + "@example.test"));
            service.send(email("COMMENT_REPLY", "project", "user" + i + "@example.test"));
        }
        int sent = sent().size();
        assertTrue("Sent " + sent, sent < 200);

        service.send(email("ADMIN_FORGOT_PASSWORD", "account", "admin@example.test"));
        service.send(email("ADMIN_EMAIL_VERIFICATION", "account", "admin@example.test"));
        assertEquals(2, sentTo("admin@example.test"));
        service.send(email("FORGOT_PASSWORD", "project", "member@example.test"));
        assertEquals(1, sentTo("member@example.test"));
    }

    @Test(timeout = 30_000L)
    public void testExhaustedSignupsOfProjectLeavePasswordResetWorking() throws Exception {
        for (int i = 0; i < 200; i++) {
            service.send(email("EMAIL_VERIFY", "project", "user" + i + "@example.test"));
        }
        assertTrue("Sent " + sent().size(), sent().size() < 60);
        service.send(email("FORGOT_PASSWORD", "project", "member@example.test"));
        assertEquals(1, sentTo("member@example.test"));
    }

    @Test(timeout = 30_000L)
    public void testAdminSignupsLeaveAdminPasswordResetWorking() throws Exception {
        assertThrows(IllegalStateException.class, () -> {
            for (int i = 0; i < 200; i++) {
                service.send(email("ADMIN_EMAIL_VERIFICATION", "account" + i, "user" + i + "@example.test"));
            }
        });
        service.send(email("ADMIN_FORGOT_PASSWORD", "account", "admin@example.test"));
        assertEquals(1, sentTo("admin@example.test"));
    }

    @Test(timeout = 30_000L)
    public void testExhaustedSignupsOfProjectLeaveLoginWorking() throws Exception {
        for (int i = 0; i < 200; i++) {
            service.send(email("EMAIL_VERIFY", "project", "user" + i + "@example.test"));
        }
        service.send(email("EMAIL_LOGIN", "project", "member@example.test"));
        assertEquals(1, sentTo("member@example.test"));
    }

    @Test(timeout = 30_000L)
    public void testUnchallengedSignupsLeavePartOfProjectAllowance() throws Exception {
        int unchallenged = 0;
        for (int i = 0; i < 200; i++) {
            if (service.tryAcquireUnchallengedSignup("project")) {
                unchallenged++;
                service.send(email("EMAIL_VERIFY", "project", "user" + i + "@example.test"));
            }
        }
        assertEquals(unchallenged, sent().size());
        assertTrue("Unchallenged " + unchallenged, unchallenged >= 10 && unchallenged <= 20);
        assertTrue(service.tryAcquireUnchallengedSignup("other"));
        service.send(email("EMAIL_VERIFY", "project", "member@example.test"));
        assertEquals(1, sentTo("member@example.test"));
    }

    @Test(timeout = 30_000L)
    public void testUnchallengedLoginsLeavePartOfAllowance() throws Exception {
        while (service.tryAcquireUnchallengedSignup("project")) ;
        int unchallenged = 0;
        for (int i = 0; i < 200; i++) {
            if (service.tryAcquireUnchallengedLogin("project")) {
                unchallenged++;
                service.send(email("EMAIL_LOGIN", "project", "user" + i + "@example.test"));
            }
        }
        assertEquals(unchallenged, sent().size());
        assertTrue("Unchallenged " + unchallenged, unchallenged >= 10 && unchallenged <= 20);
        assertTrue(service.tryAcquireUnchallengedLogin("other"));
        service.send(email("EMAIL_LOGIN", "project", "member@example.test"));
        assertEquals(1, sentTo("member@example.test"));
    }

    @Test(timeout = 30_000L)
    public void testUnchallengedRequestsOfManyProjectsLeavePartOfAllowance() throws Exception {
        for (String type : new String[]{"EMAIL_VERIFY", "EMAIL_LOGIN"}) {
            int unchallenged = 0;
            for (int i = 0; i < 400; i++) {
                String project = "project" + i % 20;
                if ("EMAIL_VERIFY".equals(type) ? service.tryAcquireUnchallengedSignup(project) : service.tryAcquireUnchallengedLogin(project)) {
                    unchallenged++;
                    service.send(email(type, project, type + i + "@example.test"));
                }
            }
            assertTrue("Unchallenged " + unchallenged, unchallenged >= 25 && unchallenged <= 35);
            service.send(email(type, "other", type + "-member@example.test"));
            assertEquals(1, sentTo(type + "-member@example.test"));
        }
    }

    @Test(timeout = 30_000L)
    public void testPasswordResetsLeaveEmailChangeNoticeWorking() throws Exception {
        for (int i = 0; i < 200; i++) {
            service.send(email("FORGOT_PASSWORD", i % 2 == 0 ? "project" : "attacker" + i, "victim@example.test"));
        }
        long before = sentTo("victim@example.test");
        assertTrue("Sent " + before, before < 70);
        service.send(email("EMAIL_CHANGED", "project", "victim@example.test"));
        assertEquals(before + 1, sentTo("victim@example.test"));
    }

    @Test(timeout = 30_000L)
    public void testPasswordResetsPerRecipientAreCapped() throws Exception {
        configSet(EmailServiceImpl.Config.class, "rateLimitPerSecond", "1000");
        for (int i = 0; i < 100; i++) {
            service.send(email("FORGOT_PASSWORD", "attacker" + i % 2, "victim@example.test"));
        }
        assertTrue("Sent " + sent().size(), sent().size() <= 23);
        // Does not hold back the emails of other projects or kinds
        long before = sentTo("victim@example.test");
        service.send(email("FORGOT_PASSWORD", "project", "victim@example.test"));
        service.send(email("EMAIL_LOGIN", "attacker0", "victim@example.test"));
        assertEquals(before + 2, sentTo("victim@example.test"));
    }

    @Test(timeout = 30_000L)
    public void testSingleProjectCannotUseWholeAllowanceAfterStartup() throws Exception {
        assertProjectLeavesAllowanceForOthers();
    }

    @Test(timeout = 30_000L)
    public void testSingleProjectCannotUseWholeAllowanceAfterConfigChange() throws Exception {
        configSet(EmailServiceImpl.Config.class, "rateLimitCapacity", "PT12H");
        configSet(EmailServiceImpl.Config.class, "projectBroadcastDailyLimit", "9999");
        configSet(EmailServiceImpl.Config.class, "projectRateLimitShare", "0.4");
        configSet(EmailServiceImpl.Config.class, "rateLimitPerSecond", "0.2");
        assertProjectLeavesAllowanceForOthers();
    }

    private void assertProjectLeavesAllowanceForOthers() {
        for (String type : new String[]{"EMAIL_VERIFY", "COMMENT_REPLY"}) {
            for (int i = 0; i < 200; i++) {
                service.send(email(type, "project", type + i + "@example.test"));
            }
            service.send(email(type, "other", type + "-other@example.test"));
            assertEquals(1, sentTo(type + "-other@example.test"));
        }
    }

    @Test(timeout = 30_000L)
    public void testLoginEmailsPerRecipientAreCapped() throws Exception {
        configSet(EmailServiceImpl.Config.class, "rateLimitPerSecond", "1000");
        for (int i = 0; i < 50; i++) {
            service.send(email("EMAIL_VERIFY", "attacker", i % 2 == 0 ? "victim@example.test" : "VICTIM@example.test"));
        }
        assertTrue("Sent " + sent().size(), sent().size() >= 15 && sent().size() <= 17);
        service.send(email("EMAIL_VERIFY", "attacker", "other@example.test"));
        assertEquals(1, sentTo("other@example.test"));

        // Requests made on one project do not hold back the emails of another
        long before = sentTo("victim@example.test");
        service.send(email("EMAIL_VERIFY", "project", "victim@example.test"));
        assertEquals(before + 1, sentTo("victim@example.test"));
        for (int i = 0; i < 50; i++) {
            service.send(email("EMAIL_VERIFY", "project", "victim@example.test"));
        }
        assertTrue("Sent " + sentTo("victim@example.test"), sentTo("victim@example.test") <= before + 7);
    }

    @Test(timeout = 30_000L)
    public void testBroadcastsAreCappedPerProject() throws Exception {
        configSet(EmailServiceImpl.Config.class, "rateLimitPerSecond", "1000");
        configSet(EmailServiceImpl.Config.class, "projectBroadcastDailyLimit", "5");
        for (int i = 0; i < 20; i++) {
            service.send(email("POST_CREATED", "project", "user" + i + "@example.test"));
        }
        assertTrue("Sent " + sent().size(), sent().size() >= 5 && sent().size() <= 6);
        service.send(email("POST_CREATED", "other", "other@example.test"));
        for (int i = 0; i < 20; i++) {
            service.send(email("CREDIT_CHANGE", "project", "credit@example.test"));
        }
        assertTrue("Sent " + sentTo("credit@example.test"), sentTo("credit@example.test") >= 5 && sentTo("credit@example.test") <= 6);
        service.send(email("COMMENT_REPLY", "project", "reply@example.test"));
        assertEquals(1, sentTo("other@example.test"));
        assertEquals(1, sentTo("reply@example.test"));
    }

    @Test(timeout = 30_000L)
    public void testSingleProjectCannotUseWholeAllowance() throws Exception {
        configSet(EmailServiceImpl.Config.class, "projectRateLimitShare", "0.0001");
        for (int i = 0; i < 40; i++) {
            service.send(email("COMMENT_REPLY", "project", "user" + i + "@example.test"));
        }
        assertTrue("Sent " + sent().size(), sent().size() < 5);
        service.send(email("COMMENT_REPLY", "other", "other@example.test"));
        assertEquals(1, sentTo("other@example.test"));
    }

    @Test(timeout = 30_000L)
    public void testCustomerNameIsEncodedInSender() throws Exception {
        configSet(EmailServiceImpl.Config.class, "fromEmailDomainOverride", "example.test");
        service.send(new Email("user@example.test", "subject", "html", "text", "project", "POST_CREATED",
                "Evil\" <ceo@bank.example>, x"));
        String from = sent().get(0).getFromEmailAddress();
        InternetAddress[] parsed = InternetAddress.parse(from, true);
        assertEquals(from, 1, parsed.length);
        assertTrue(from, parsed[0].getAddress().startsWith("support@"));
        assertEquals("Evil\" <ceo@bank.example>, x via ClearFlask", parsed[0].getPersonal());

        service.send(email("COMMENT_REPLY", "project", "user@example.test"));
        assertTrue(sent().get(1).getFromEmailAddress().startsWith("ClearFlask <support@"));
    }

    @Test(timeout = 30_000L)
    public void testLoginLinksAreNeverCopied() throws Exception {
        configSet(EmailServiceImpl.Config.class, "bccEmails", "operator@example.test");
        service.send(email("ACCOUNT_SIGNUP", "account", "admin@example.test"));
        assertEquals(ImmutableSet.of("events@clearflask.com", "operator@example.test"), lastBcc());
        service.send(email("WEEKLY_DIGEST", "account", "admin@example.test"));
        assertEquals(ImmutableSet.of(), lastBcc());

        configSet(EmailServiceImpl.Config.class, "bccOnTagTypes", "WEEKLY_DIGEST");
        String link = "https://portal.example/post/1?authToken=secret";
        service.send(new Email("admin@example.test", "subject", "html", link, "account", "WEEKLY_DIGEST"));
        assertEquals(ImmutableSet.of(), lastBcc());
        service.send(new Email("admin@example.test", "subject", link, "text", "account", "WEEKLY_DIGEST"));
        assertEquals(ImmutableSet.of(), lastBcc());
        service.send(email("WEEKLY_DIGEST", "account", "admin@example.test"));
        assertEquals(ImmutableSet.of("events@clearflask.com", "operator@example.test"), lastBcc());

        configSet(EmailServiceImpl.Config.class, "bccOnTagTypes", "ADMIN_FORGOT_PASSWORD,ADMIN_EMAIL_VERIFICATION,FORGOT_PASSWORD,EMAIL_VERIFY,EMAIL_LOGIN,EMAIL_CHANGED");
        for (String type : new String[]{"ADMIN_FORGOT_PASSWORD", "ADMIN_EMAIL_VERIFICATION", "FORGOT_PASSWORD", "EMAIL_VERIFY", "EMAIL_LOGIN", "EMAIL_CHANGED"}) {
            int sentBefore = sent().size();
            service.send(email(type, "account", "admin@example.test"));
            assertEquals(sentBefore + 1, sent().size());
            assertEquals(type, ImmutableSet.of(), lastBcc());
        }
    }

    @Test(timeout = 30_000L)
    public void testSelfHostedEmailsAreCopiedOnlyToOperator() throws Exception {
        java.lang.reflect.Field serviceEnv = EmailServiceImpl.class.getDeclaredField("env");
        serviceEnv.setAccessible(true);
        for (Environment selfHost : new Environment[]{Environment.PRODUCTION_SELF_HOST, Environment.PRODUCTION_PLATFORM}) {
            serviceEnv.set(service, selfHost);
            configSet(EmailServiceImpl.Config.class, "bccEmails", "");
            service.send(email("ACCOUNT_SIGNUP", "account", "admin@example.test"));
            assertEquals(ImmutableSet.of(), lastBcc());
            configSet(EmailServiceImpl.Config.class, "bccEmails", "operator@example.test");
            service.send(email("ACCOUNT_SIGNUP", "account", "admin@example.test"));
            assertEquals(ImmutableSet.of("operator@example.test"), lastBcc());
        }
    }

    @Test(timeout = 30_000L)
    public void testMailServerIsConfigured() throws Exception {
        assertTrue(service.isConfigured());
        configSet(EmailServiceImpl.Config.class, "useService", "smtp");
        assertFalse(service.isConfigured());
        configSet(EmailServiceImpl.Config.class, "smtpHost", "smtp.example.test");
        assertTrue(service.isConfigured());
        configSet(EmailServiceImpl.Config.class, "smtpHost", "localhost");
        assertTrue(service.isConfigured());
        configSet(EmailServiceImpl.Config.class, "enabled", "false");
        assertFalse(service.isConfigured());
    }

    private ImmutableSet<String> lastBcc() {
        List<SendEmailRequest> sent = sent();
        List<String> bcc = sent.get(sent.size() - 1).getDestination().getBccAddresses();
        return bcc == null ? ImmutableSet.of() : ImmutableSet.copyOf(bcc);
    }

    @Test(timeout = 30_000L)
    public void testSmtpFailureIsLoggedWithoutContent() throws Exception {
        configSet(EmailServiceImpl.Config.class, "fromEmailDomainOverride", "example.test");
        assertSmtpFailureLogged("ConnectException");
    }

    @Test(timeout = 30_000L)
    public void testSmtpValidationFailureIsLoggedWithoutContent() throws Exception {
        configSet(EmailServiceImpl.Config.class, "fromEmailDomainOverride", "not a domain");
        assertSmtpFailureLogged("MailerException");
    }

    @Test(timeout = 30_000L)
    public void testSmtpEmailsAreNotDroppedOnceStopped() throws Exception {
        Method create = EmailServiceImpl.class.getDeclaredMethod("createSmtpExecutor");
        create.setAccessible(true);
        ThreadPoolExecutor executor = (ThreadPoolExecutor) create.invoke(null);
        executor.shutdown();
        AtomicBoolean isSent = new AtomicBoolean();
        executor.execute(() -> isSent.set(true));
        assertTrue(isSent.get());
    }

    private void assertSmtpFailureLogged(String expectedReason) throws Exception {
        Thread.sleep(1100); // This log line is limited to one per second across tests
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        configSet(EmailServiceImpl.Config.class, "useService", "smtp");
        configSet(EmailServiceImpl.Config.class, "smtpHost", "localhost");
        configSet(EmailServiceImpl.Config.class, "smtpPort", String.valueOf(closedPort));
        configSet(EmailServiceImpl.Config.class, "smtpStrategy", "SMTP");
        Logger logger = (Logger) LoggerFactory.getLogger(EmailServiceImpl.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            service.send(new Email("admin@example.test", "Reset", "<a href='secret-link'>", "secret-link", "account", "ADMIN_FORGOT_PASSWORD"));
            service.serviceStop();
        } finally {
            logger.detachAppender(appender);
        }
        List<String> lines = appender.list.stream().map(ILoggingEvent::getFormattedMessage).collect(Collectors.toList());
        assertEquals(lines.toString(), 1, lines.stream().filter(line -> line.contains("SMTP failed")).count());
        assertTrue(lines.toString(), lines.toString().contains(expectedReason));
        assertFalse(lines.toString(), lines.toString().contains("secret-link"));
    }

    @Test
    public void testMailLibraryLoggingIsOff() throws Exception {
        for (String file : new String[]{"logback.xml", "logback-selfhost.xml"}) {
            assertTrue(file, Resources.toString(Resources.getResource(file), StandardCharsets.UTF_8)
                    .contains("<logger name=\"org.simplejavamail\" level=\"OFF\"/>"));
        }
    }

    private static Email email(String typeTag, String projectOrAccountId, String toAddress) {
        return new Email(toAddress, "subject", "html", "text", projectOrAccountId, typeTag);
    }

    private List<SendEmailRequest> sent() {
        ArgumentCaptor<SendEmailRequest> captor = ArgumentCaptor.forClass(SendEmailRequest.class);
        verify(ses, atLeast(0)).sendEmail(captor.capture());
        return captor.getAllValues();
    }

    private long sentTo(String toAddress) {
        return sent().stream().filter(r -> r.getDestination().getToAddresses().contains(toAddress)).count();
    }
}
