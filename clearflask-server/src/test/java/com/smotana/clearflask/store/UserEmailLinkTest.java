// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.name.Names;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.store.ProjectStore.SearchEngine;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.elastic.ElasticUtil;
import com.smotana.clearflask.store.impl.DynamoElasticUserStore;
import com.smotana.clearflask.store.mysql.MysqlUtil;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.util.StringableSecretKey;
import com.smotana.clearflask.web.util.WebhookService;
import io.jsonwebtoken.CompressionCodec;
import io.jsonwebtoken.CompressionCodecs;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.elasticsearch.client.RestHighLevelClient;
import org.jooq.DSLContext;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Login tokens and which logins may take over an existing user that has the same email. */
public class UserEmailLinkTest extends AbstractTest {

    private static final String SECRET = "0123456789012345678901234567890123456789";
    private static final String EMAIL = "victim@example.com";

    @Inject
    private UserStore store;
    @Inject
    private ProjectStore projectStore;

    private final String projectId = IdUtil.randomId();

    @Override
    protected void configure() {
        super.configure();
        bindMock(ProjectStore.class);
        bindMock(ContentStore.class);
        bindMock(WebhookService.class);
        bindMock(MysqlUtil.class);
        bindMock(ElasticUtil.class);
        bind(ServerSecret.class).annotatedWith(Names.named("cursor")).toInstance(mock(ServerSecret.class));
        bind(DSLContext.class).toInstance(mock(DSLContext.class, RETURNS_DEEP_STUBS));
        bind(RestHighLevelClient.class).toInstance(mock(RestHighLevelClient.class));
        install(Modules.override(
                InMemoryDynamoDbProvider.module(),
                SingleTableProvider.module(),
                DynamoElasticUserStore.module()
        ).with(new AbstractModule() {
            @Override
            protected void configure() {
                install(ConfigSystem.overrideModule(DynamoElasticUserStore.Config.class, om ->
                        om.override(om.id().tokenSignerPrivKey()).withValue(
                                new StringableSecretKey(Keys.secretKeyFor(SignatureAlgorithm.HS512)))));
            }
        }));
    }

    @Before
    public void setupMocks() {
        when(projectStore.getSearchEngineForProject(anyString())).thenReturn(SearchEngine.READWRITE_MYSQL);
    }

    @Test(timeout = 20_000L)
    public void ssoLinksToRegularUserUnlessUnverified() {
        UserModel existing = createUser(false);
        assertEquals(Optional.empty(), sso("attacker", EMAIL, false));
        assertEquals(Optional.empty(), sso("attacker", EMAIL, "false"));
        assertEquals(existing.getUserId(), sso("guid", EMAIL, null).get().getUserId());
        // Once linked the guid is enough
        assertEquals(existing.getUserId(), sso("guid", EMAIL, false).get().getUserId());
    }

    @Test(timeout = 20_000L)
    public void ssoLinksToModeratorOnlyWhenVerified() {
        UserModel existing = createUser(true);
        assertEquals(Optional.empty(), sso("guid", EMAIL, null));
        assertEquals(existing.getUserId(), sso("guid", EMAIL, true).get().getUserId());
    }

    @Test(timeout = 20_000L)
    public void ssoStillCreatesNewUsers() {
        UserModel existing = createUser(true);
        assertNotEquals(existing.getUserId(), sso("guid", "new@example.com", null).get().getUserId());
    }

    @Test(timeout = 20_000L)
    public void issuedAndCompressedTokensAreAccepted() {
        UserModel user = createUser(false);
        assertEquals(user.getUserId(), store.verifyToken(store.createToken(projectId, user.getUserId(), Duration.ofDays(1))).get().getUserId());
        for (CompressionCodec codec : new CompressionCodec[]{CompressionCodecs.GZIP, CompressionCodecs.DEFLATE}) {
            assertEquals(user.getUserId(), store.ssoCreateOrGet(projectId, SECRET, ssoBuilder(Map.of("guid", "guid", "email", EMAIL))
                    .compressWith(codec).compact()).get().getUserId());
        }
    }

    @Test(timeout = 20_000L)
    public void oversizedTokensAreRefused() {
        createUser(false);
        // Signed with the right key, so it is only refused because of the size
        String padding = Strings.repeat("a", 100_000);
        for (CompressionCodec codec : new CompressionCodec[]{CompressionCodecs.GZIP, CompressionCodecs.DEFLATE}) {
            String inflatesTooMuch = ssoBuilder(Map.of("guid", "guid", "email", EMAIL, "padding", padding)).compressWith(codec).compact();
            assertTrue(inflatesTooMuch.length() < 1_000);
            assertEquals(Optional.empty(), store.ssoCreateOrGet(projectId, SECRET, inflatesTooMuch));
            assertEquals(Optional.empty(), store.verifyToken(inflatesTooMuch));
        }
        String tooLong = ssoBuilder(Map.of("guid", "guid", "email", EMAIL, "padding", padding)).compact();
        assertEquals(Optional.empty(), store.ssoCreateOrGet(projectId, SECRET, tooLong));
        assertEquals(Optional.empty(), store.verifyToken(tooLong));
    }

    @Test(timeout = 20_000L)
    public void malformedTokensAreRefused() {
        for (String token : new String[]{"a", "a.b.c", "e30.!.c", Base64.getUrlEncoder().encodeToString("{\"alg\":\"HS256\",\"zip\":\"GZIP\"}".getBytes(StandardCharsets.UTF_8)) + ".AAAA.AAAA"}) {
            assertEquals(Optional.empty(), store.verifyToken(token));
            assertEquals(Optional.empty(), store.ssoCreateOrGet(projectId, SECRET, token));
        }
    }

    @Test(timeout = 20_000L)
    public void expiredSsoTokenIsNotLogged() {
        String token = ssoBuilder(Map.of("guid", "guid", "email", EMAIL)).setExpiration(new Date(1)).compact();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        Logger logger = (Logger) LoggerFactory.getLogger(DynamoElasticUserStore.class);
        logger.addAppender(appender);
        try {
            assertEquals(Optional.empty(), store.ssoCreateOrGet(projectId, SECRET, token));
        } finally {
            logger.detachAppender(appender);
        }
        assertTrue(appender.list.stream().noneMatch(event -> event.getFormattedMessage().contains(token)));
        assertTrue(appender.list.stream().anyMatch(event -> event.getFormattedMessage().contains("past expiration")));
    }

    private UserModel createUser(boolean isMod) {
        return store.createUser(new UserModel(
                projectId, IdUtil.randomId(), null, isMod ? true : null, "victim", EMAIL,
                null, null, null, null, true, 0, null, null, null, Instant.now(),
                null, null, null, null, null, null, null, ImmutableSet.of())).getUser();
    }

    private Optional<UserModel> sso(String guid, String email, Object emailVerified) {
        Map<String, Object> claims = new HashMap<>(Map.of("guid", guid, "email", email, "name", "someone"));
        if (emailVerified != null) {
            claims.put("email_verified", emailVerified);
        }
        return store.ssoCreateOrGet(projectId, SECRET, ssoBuilder(claims).compact());
    }

    private JwtBuilder ssoBuilder(Map<String, Object> claims) {
        return Jwts.builder()
                .setClaims(new HashMap<>(claims))
                .signWith(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"), SignatureAlgorithm.HS256);
    }
}
