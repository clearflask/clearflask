// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.name.Named;
import com.google.inject.name.Names;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.web.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameter;
import org.junit.runners.Parameterized.Parameters;

import javax.ws.rs.core.Response;
import java.util.Base64;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;

@Slf4j
@RunWith(Parameterized.class)
public class ServerSecretTest extends AbstractTest {

    @Inject
    @Named("testOne")
    private ServerSecret serverSecretOne;
    @Inject
    @Named("testTwo")
    private ServerSecret serverSecretTwo;

    @Override
    protected void configure() {
        super.configure();

        Named serverSecretNameOne = Names.named("testOne");
        Named serverSecretNameTwo = Names.named("testTwo");

        install(Modules.override(
                DefaultServerSecret.module(serverSecretNameOne),
                DefaultServerSecret.module(serverSecretNameTwo)
        ).with(new AbstractModule() {
            @Override
            protected void configure() {
                install(ConfigSystem.overrideModule(DefaultServerSecret.Config.class, serverSecretNameOne, om -> {
                    om.override(om.id().sharedKey()).withValue(getRandomSharedKey());
                }));
                install(ConfigSystem.overrideModule(DefaultServerSecret.Config.class, serverSecretNameTwo, om -> {
                    om.override(om.id().sharedKey()).withValue(getRandomSharedKey());
                }));
            }
        }));
    }

    @Parameter(0)
    public String expected;

    @Parameters(name = "{0}")
    public static Object[][] data() {
        return new Object[][]{
                {"dctfvgh476589!@#$%^&*(][;.'>:"},
                {"a"},
                {"1"},
                {""},
                {" "}
        };
    }

    @Test(timeout = 10_000L)
    public void test() throws Exception {
        log.info("KEY: {}", getRandomSharedKey());
        log.info("KEY: {}", getRandomSharedKey());
        log.info("KEY: {}", getRandomSharedKey());
        log.info("KEY: {}", getRandomSharedKey());
        log.info("KEY: {}", getRandomSharedKey());
        String deterministic = serverSecretOne.encryptStringDeterministic(expected);
        assertEquals(deterministic, serverSecretOne.encryptStringDeterministic(expected));
        assertNotEquals(deterministic, serverSecretOne.encryptStringDeterministic(expected + "a"));
        assertNotEquals(deterministic, serverSecretTwo.encryptStringDeterministic(expected));
        assertEquals(expected, serverSecretOne.decryptString(deterministic));

        String cipherTextOne = serverSecretOne.encryptString(expected);
        String cipherTextTwo = serverSecretTwo.encryptString(expected);
        String actualOne = serverSecretOne.decryptString(cipherTextOne);
        String actualTwo = serverSecretTwo.decryptString(cipherTextTwo);
        assertEquals(expected, actualOne);
        assertEquals(expected, actualTwo);
        assertNotEquals(cipherTextOne, cipherTextTwo);
        assertNotEquals(serverSecretOne.encryptString(expected), serverSecretOne.encryptString(expected));

        // '+' arriving as a space after query string decoding
        assertEquals(expected, serverSecretOne.decryptString(cipherTextOne.replace('+', ' ')));

        assertEquals(serverSecretOne.mac(expected), serverSecretOne.mac(expected));
        assertNotEquals(serverSecretOne.mac(expected), serverSecretTwo.mac(expected));

        assertBadRequest(() -> serverSecretOne.decryptString("not base64!"));
        assertBadRequest(() -> serverSecretOne.decryptString(Base64.getEncoder().encodeToString(new byte[]{1, 2, 3})));
        assertBadRequest(() -> serverSecretOne.decryptString(cipherTextTwo));
    }

    private void assertBadRequest(ThrowingRunnable runnable) {
        ApiException ex = assertThrows(ApiException.class, runnable);
        assertEquals(Response.Status.BAD_REQUEST, ex.getStatus());
    }

    public static String getRandomSharedKey() {
        byte[] sharedKey = new byte[16];
        ThreadLocalRandom.current().nextBytes(sharedKey);
        return Base64.getEncoder().encodeToString(sharedKey);
    }
}