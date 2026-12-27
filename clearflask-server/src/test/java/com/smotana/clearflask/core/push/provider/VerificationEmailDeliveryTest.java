// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.provider;

import com.google.common.collect.ImmutableMap;
import com.google.common.util.concurrent.RateLimiter;
import com.smotana.clearflask.web.Application;
import org.junit.Test;
import java.io.*;
import java.net.*;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class VerificationEmailDeliveryTest {
    private static EmailService.Email message(String tag) {
        return new EmailService.Email("admin@example.test", "Verify", "<p>Confirm ownership</p>", "Confirm ownership", "owner", tag);
    }
    @Test public void disabledAndRateLimitedDeliveryCannotBeReportedAsSuccessful() throws Exception {
        EmailServiceImpl service = new EmailServiceImpl();
        EmailServiceImpl.Config config = mock(EmailServiceImpl.Config.class);
        RateLimiter limiter = mock(RateLimiter.class);
        inject(service, "config", config);
        inject(service, "rateLimiters", ImmutableMap.of(EmailServiceImpl.Allowance.ADMIN_VERIFICATION, limiter, EmailServiceImpl.Allowance.OTHER, limiter));
        for (boolean enabled : new boolean[]{false, true}) {
            when(config.enabled()).thenReturn(enabled);
            try { service.send(message("ADMIN_EMAIL_VERIFICATION")); fail("Delivery must fail explicitly"); }
            catch (IllegalStateException expected) { }
            service.send(message("ACCOUNT_SIGNUP")); // Normal notifications keep their existing best-effort behaviour.
        }
    }
    @Test(timeout = 15000) public void smtpAcknowledgementPrecedesSuccessfulReturn() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            CompletableFuture<String> received = new CompletableFuture<>();
            ExecutorService worker = Executors.newSingleThreadExecutor();
            worker.submit(() -> {
                try (Socket socket = server.accept();
                     BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                     PrintWriter output = new PrintWriter(socket.getOutputStream(), true)) {
                    socket.setSoTimeout(10000); output.print("220 localhost SMTP\r\n"); output.flush();
                    StringBuilder content = new StringBuilder(); boolean data = false; String line;
                    while ((line = input.readLine()) != null) {
                        if (data) {
                            if (line.equals(".")) { received.complete(content.toString()); data = false; output.print("250 Accepted\r\n"); }
                            else content.append(line).append('\n');
                        } else if (line.startsWith("DATA")) { data = true; output.print("354 Send message\r\n"); }
                        else if (line.startsWith("QUIT")) { output.print("221 Bye\r\n"); output.flush(); break; }
                        else output.print("250 OK\r\n");
                        output.flush();
                    }
                } catch (Exception ex) { received.completeExceptionally(ex); }
            });
            try {
                EmailServiceImpl service = new EmailServiceImpl(); EmailServiceImpl.Config config = mock(EmailServiceImpl.Config.class);
                Application.Config app = mock(Application.Config.class); RateLimiter limiter = mock(RateLimiter.class);
                when(limiter.tryAcquire()).thenReturn(true); when(config.enabled()).thenReturn(true);
                when(config.useService()).thenReturn("smtp"); when(config.smtpHost()).thenReturn("localhost"); when(config.smtpPort()).thenReturn(server.getLocalPort());
                when(config.smtpStrategy()).thenReturn("SMTP"); when(config.smtpTlsProtocols()).thenReturn("TLSv1.2");
                when(config.smtpUser()).thenReturn(""); when(config.smtpPassword()).thenReturn("");
                when(config.emailDisplayName()).thenReturn("ClearFlask"); when(config.fromEmailLocalPart()).thenReturn("support"); when(config.fromEmailDomainOverride()).thenReturn("example.test");
                inject(service, "config", config); inject(service, "configApp", app); inject(service, "rateLimiters", ImmutableMap.of(EmailServiceImpl.Allowance.ADMIN_VERIFICATION, limiter));
                service.send(message("ADMIN_EMAIL_VERIFICATION"));
                assertTrue("SMTP must accept the message before signup records it as sent", received.isDone());
                assertTrue(received.get().contains("Confirm ownership"));
            } finally { worker.shutdownNow(); }
        }
    }
    private static void inject(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name); f.setAccessible(true); f.set(target, value);
    }
}
