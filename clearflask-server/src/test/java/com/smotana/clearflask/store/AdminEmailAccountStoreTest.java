// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.amazonaws.services.dynamodbv2.AmazonDynamoDB;
import com.amazonaws.services.dynamodbv2.document.DynamoDB;
import com.google.common.collect.ImmutableSet;
import com.google.inject.Inject;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.impl.DynamoElasticAccountStore;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import io.dataspray.singletable.SingleTable;
import org.junit.Before;
import org.junit.Test;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class AdminEmailAccountStoreTest extends AbstractTest {
    @Inject private SingleTable singleTable;
    @Inject private AmazonDynamoDB dynamo;
    private DynamoElasticAccountStore store;
    @Override protected void configure() {
        super.configure(); install(InMemoryDynamoDbProvider.module()); install(SingleTableProvider.module());
    }
    @Before @Override public void setup() throws Exception {
        super.setup();
        store = new DynamoElasticAccountStore();
        DynamoElasticAccountStore.Config config = mock(DynamoElasticAccountStore.Config.class);
        when(config.configCacheExpireAfterWrite()).thenReturn(Duration.ofMinutes(1));
        inject(store, "config", config); inject(store, "configApp", mock(Application.Config.class));
        inject(store, "singleTable", singleTable); inject(store, "dynamo", dynamo); inject(store, "dynamoDoc", new DynamoDB(dynamo));
        Method start = DynamoElasticAccountStore.class.getDeclaredMethod("serviceStart"); start.setAccessible(true); start.invoke(store);
    }
    private AccountStore.Account seed(String id, String email, Boolean verified) {
        AccountStore.Account account = AccountStore.Account.builder().accountId(id).email(email)
                .status(SubscriptionStatus.ACTIVE).planid("test-plan").created(Instant.now()).name("Test admin")
                .projectIds(ImmutableSet.of()).externalProjectIds(ImmutableSet.of()).digestOptOutForProjectIds(ImmutableSet.of())
                .emailVerified(verified).build();
        var schema = singleTable.parseTableSchema(AccountStore.Account.class);
        schema.table().putItem(schema.toItem(account)); return account;
    }
    @Test public void flagAndCanonicalOwnershipPersistTogether() {
        AccountStore.Account account = seed("owner", "Owner@Example.com", false);
        AccountStore.Account verified = store.verifyEmail("owner", account.getEmail());
        assertEquals(Boolean.TRUE, verified.getEmailVerified());
        assertEquals(Boolean.TRUE, store.getAccount("owner", false).orElseThrow().getEmailVerified());
        assertEquals("owner", store.getAccountByEmail("OWNER@example.com").orElseThrow().getAccountId());
    }
    @Test public void projectsAreLimited() throws Exception {
        Application.Config configApp = mock(Application.Config.class);
        when(configApp.defaultSearchEngine()).thenReturn(ProjectStore.SearchEngine.READWRITE_MYSQL);
        inject(store, "configApp", configApp);
        seed("owner", "owner@example.com", true);
        try { store.addProject("owner", "none", Optional.of(0L)); fail(); }
        catch (ApiException ex) { assertTrue(store.getAccount("owner", false).orElseThrow().getProjectIds().isEmpty()); }
        store.addProject("owner", "first", Optional.of(1L));
        store.addProject("owner", "first", Optional.of(1L));
        try { store.addProject("owner", "second", Optional.of(1L)); fail(); }
        catch (ApiException ex) { assertEquals(1, store.getAccount("owner", false).orElseThrow().getProjectIds().size()); }
        store.addProject("owner", "second", Optional.empty());
        assertEquals(2, store.getAccount("owner", false).orElseThrow().getProjectIds().size());
    }
    @Test public void verifyingReplacesOriginalSpelling() {
        seed("owner", "Owner@Example.com", null); seed("other", "other@example.com", true);
        var schema = singleTable.parseTableSchema(AccountStore.AccountEmail.class);
        for (String email : new String[]{"Owner@Example.com", "owner@example.com"}) {
            schema.table().putItem(schema.toItem(new AccountStore.AccountEmail(email, "owner")));
        }
        schema.table().putItem(schema.toItem(new AccountStore.AccountEmail("other@example.com", "other")));
        // Accounts verified earlier have both
        List<String> listed = new ArrayList<>();
        store.listAllAccounts(account -> listed.add(account.getAccountId()));
        assertEquals(ImmutableSet.of("owner", "other"), ImmutableSet.copyOf(listed));

        store.verifyEmail("owner", "Owner@Example.com");
        assertNull(schema.table().getItem(schema.primaryKey(Map.of("email", "Owner@Example.com"))));
        assertEquals("owner", store.getAccountByEmail("Owner@Example.com").orElseThrow().getAccountId());
    }
    @Test public void passwordIsOnlyReplacedIfUnchanged() {
        AccountStore.Account account = seed("owner", "owner@example.com", true).toBuilder().password("legacy").build();
        var schema = singleTable.parseTableSchema(AccountStore.Account.class);
        schema.table().putItem(schema.toItem(account));
        assertEquals("upgraded", store.rehashPassword("owner", "legacy", "upgraded").orElseThrow().getPassword());
        assertFalse(store.rehashPassword("owner", "legacy", "late").isPresent());

        AccountStore.Account loaded = store.getAccount("owner", false).orElseThrow();
        AccountStore.AccountSession session = store.createSession(loaded, Instant.now().plusSeconds(1000).getEpochSecond());
        AccountStore.Account reset = store.resetPassword(loaded, "reset").orElseThrow();
        assertFalse(store.updatePassword(loaded, "late", Optional.of(session.getSessionId())).isPresent());
        assertFalse(store.updatePassword(reset.toBuilder().passwordResetGeneration(null).build(), "late", Optional.empty()).isPresent());
        assertEquals("reset", store.getAccount("owner", false).orElseThrow().getPassword());
        assertEquals("changed", store.updatePassword(reset, "changed", Optional.empty()).orElseThrow().getPassword());

        AccountStore.Account oauth = seed("oauth", "oauth@example.com", true);
        assertEquals("first", store.updatePassword(oauth, "first", Optional.empty()).orElseThrow().getPassword());
        assertFalse(store.updatePassword(oauth, "second", Optional.empty()).isPresent());
    }
    private long nextDay() { return Instant.now().plusSeconds(86400).getEpochSecond(); }
    private AccountStore.Account seedWithPassword() {
        AccountStore.Account account = seed("owner", "owner@example.com", true).toBuilder().password("old").build();
        var schema = singleTable.parseTableSchema(AccountStore.Account.class);
        schema.table().putItem(schema.toItem(account)); return account;
    }
    /** As left by the index of sessions if it does not list the latest ones yet. */
    private void restoreSession(AccountStore.AccountSession session) {
        var schema = singleTable.parseTableSchema(AccountStore.AccountSession.class);
        schema.table().putItem(schema.toItem(session));
    }
    private boolean isValid(AccountStore.AccountSession session) { return store.getSession(session.getSessionId()).isPresent(); }
    @Test public void sessionMissedByRevocationIsNotValid() {
        AccountStore.Account account = seedWithPassword();
        AccountStore.AccountSession early = store.createSession(account, nextDay());
        assertTrue(isValid(early));
        account = store.resetPassword(account, "reset").orElseThrow();
        restoreSession(early);
        assertFalse(isValid(early));

        AccountStore.AccountSession other = store.createSession(account, nextDay());
        AccountStore.AccountSession own = store.createSession(account, nextDay());
        account = store.updatePassword(account, "changed", Optional.of(own.getSessionId())).orElseThrow();
        restoreSession(other);
        assertFalse(isValid(other));
        assertTrue(isValid(own));

        other = store.createSession(account, nextDay());
        store.revokeSessions("owner", own.getSessionId());
        restoreSession(other);
        assertFalse(isValid(other));
        assertTrue(isValid(own));
        store.refreshSession(own, nextDay() + 1);
        assertTrue(isValid(own));

        store.revokeSessions("owner");
        restoreSession(own);
        assertFalse(isValid(own));
        store.revokeSessions("deleted");
        assertFalse(store.getAccount("deleted", false).isPresent());
    }
    @Test public void revokedSessionCannotChangePasswordOrBeKept() {
        AccountStore.Account account = seedWithPassword();
        AccountStore.AccountSession revoked = store.createSession(account, nextDay());
        AccountStore.AccountSession foreign = store.createSession(account.toBuilder().accountId("other").build(), nextDay());
        account = store.resetPassword(account, "reset").orElseThrow();
        // Loads the account after the reset
        assertFalse(store.updatePassword(account, "late", Optional.of(revoked.getSessionId())).isPresent());
        assertFalse(store.updatePassword(account, "late", Optional.of(foreign.getSessionId())).isPresent());
        restoreSession(revoked);
        assertFalse(store.updatePassword(account, "late", Optional.of(revoked.getSessionId())).isPresent());
        assertEquals("reset", store.getAccount("owner", false).orElseThrow().getPassword());
        store.revokeSessions("owner", revoked.getSessionId());
        assertFalse(isValid(revoked));
    }
    @Test public void sessionFromBeforeGenerationsKeepsWorking() {
        AccountStore.Account account = seedWithPassword();
        AccountStore.AccountSession session = new AccountStore.AccountSession("legacy", "owner", "owner@example.com", nextDay());
        restoreSession(session);
        assertTrue(isValid(session));
        store.revokeSessions("owner", "legacy");
        assertTrue(isValid(session));
        account = store.updatePassword(store.getAccount("owner", false).orElseThrow(), "changed", Optional.of("legacy")).orElseThrow();
        assertTrue(isValid(session));
        store.resetPassword(account, "reset").orElseThrow();
        assertFalse(isValid(session));
    }
    @Test public void attributesAreOnlyReplacedIfUnchanged() {
        AccountStore.Account account = seed("owner", "owner@example.com", true);
        AccountStore.Account first = store.updateAttrs(account, Map.of("a", "1", "3!@#$%^&*()-", "2!@#")).orElseThrow();
        assertEquals(Map.of("a", "1", "3!@#$%^&*()-", "2!@#"), first.getAttrs());
        assertFalse(store.updateAttrs(account, Map.of("b", "2")).isPresent());
        AccountStore.Account second = store.updateAttrs(first, Map.of("a", "2")).orElseThrow();
        assertFalse(store.updateAttrs(first, Map.of("b", "2")).isPresent());
        AccountStore.Account empty = store.updateAttrs(second, Map.of()).orElseThrow();
        assertEquals(Map.of("b", "2"), store.updateAttrs(empty, Map.of("b", "2")).orElseThrow().getAttrs());

        // As created on signup
        var schema = singleTable.parseTableSchema(AccountStore.Account.class);
        AccountStore.Account created = account.toBuilder().attrs(com.google.common.collect.ImmutableMap.of()).build();
        schema.table().putItem(schema.toItem(created));
        assertTrue(store.updateAttrs(created, Map.of("b", "2")).isPresent());
        assertFalse(store.updateAttrs(created, Map.of("c", "3")).isPresent());
    }
    @Test public void signupRequirementPersistsWithoutBeingInferredFromVerificationFlag() {
        AccountStore.Account account = seed("owner", "owner@example.com", false).toBuilder()
                .emailVerificationRequiredAtSignup(false).build();
        var schema = singleTable.parseTableSchema(AccountStore.Account.class);
        schema.table().putItem(schema.toItem(account));
        assertEquals(Boolean.FALSE, store.getAccount("owner", false).orElseThrow().getEmailVerificationRequiredAtSignup());
        AccountStore.Account verified = store.verifyEmail("owner", "owner@example.com");
        assertEquals(Boolean.TRUE, verified.getEmailVerified());
        assertEquals(Boolean.FALSE, verified.getEmailVerificationRequiredAtSignup());
    }
    @Test public void waivedRequirementPersistsAndLeavesEmailUnverified() {
        AccountStore.Account account = seed("owner", "owner@example.com", false).toBuilder()
                .emailVerificationRequiredAtSignup(true).build();
        var schema = singleTable.parseTableSchema(AccountStore.Account.class);
        schema.table().putItem(schema.toItem(account));
        assertEquals(Boolean.TRUE, store.getAccount("owner", true).orElseThrow().getEmailVerificationRequiredAtSignup());
        store.waiveEmailVerification("owner");
        AccountStore.Account waived = store.getAccount("owner", true).orElseThrow();
        assertEquals(Boolean.FALSE, waived.getEmailVerificationRequiredAtSignup());
        assertEquals(Boolean.FALSE, waived.getEmailVerified());
        store.waiveEmailVerification("deleted");
        assertFalse(store.getAccount("deleted", false).isPresent());
    }
    @Test public void competingCanonicalIdentityCannotBeVerified() {
        seed("owner", "Owner@Example.com", false); seed("another", "owner@example.com", true);
        var schema = singleTable.parseTableSchema(AccountStore.AccountEmail.class);
        schema.table().putItem(schema.toItem(new AccountStore.AccountEmail("owner@example.com", "another")));
        try { store.verifyEmail("owner", "Owner@Example.com"); fail(); }
        catch (ApiException ex) { assertEquals(409, ex.getStatus().getStatusCode()); }
        assertEquals(Boolean.FALSE, store.getAccount("owner", false).orElseThrow().getEmailVerified());
        assertEquals("another", store.getAccountByEmail("owner@example.com").orElseThrow().getAccountId());
    }
    @Test public void staleAddressCannotSetVerifiedOrCreateAlias() {
        seed("owner", "current@example.com", false);
        try { store.verifyEmail("owner", "previous@example.com"); fail(); }
        catch (ApiException ex) { assertEquals(409, ex.getStatus().getStatusCode()); }
        assertEquals(Boolean.FALSE, store.getAccount("owner", false).orElseThrow().getEmailVerified());
        assertFalse(store.getAccountByEmail("previous@example.com").isPresent());
    }
    @Test public void cooldownIsDurableAndFailedDeliveryCanRetry() {
        seed("owner", "owner@example.com", false); long now = Instant.now().getEpochSecond();
        assertTrue(store.claimEmailVerificationSend("owner", "owner@example.com", now, now + 60).isPresent());
        assertFalse(store.claimEmailVerificationSend("owner", "owner@example.com", now, now + 60).isPresent());
        store.finishEmailVerificationSend("owner", now + 60, false);
        assertTrue(store.claimEmailVerificationSend("owner", "owner@example.com", now, now + 70).isPresent());
        store.finishEmailVerificationSend("owner", now + 70, true);
        assertNotNull(store.getAccount("owner", false).orElseThrow().getEmailVerificationSentAt());
    }
    @Test public void oldDeliveryFailureCannotReleaseNewerCooldown() {
        seed("owner", "owner@example.com", false); long now = Instant.now().getEpochSecond();
        store.claimEmailVerificationSend("owner", "owner@example.com", now, now + 60);
        store.finishEmailVerificationSend("owner", now + 30, false);
        assertFalse(store.claimEmailVerificationSend("owner", "owner@example.com", now, now + 90).isPresent());
    }
    @Test public void verifiedAccountCannotIssueAnotherEmail() {
        seed("owner", "owner@example.com", true); long now = Instant.now().getEpochSecond();
        assertFalse(store.claimEmailVerificationSend("owner", "owner@example.com", now, now + 60).isPresent());
    }
    @Test public void legacyFlagRemainsUnknownUntilMailboxProof() {
        seed("legacy", "Legacy@Example.com", null);
        assertNull(store.getAccount("legacy", false).orElseThrow().getEmailVerified());
        assertTrue(store.claimEmailVerificationSend("legacy", "Legacy@Example.com", 1, 60).isPresent());
        assertEquals(Boolean.TRUE, store.verifyEmail("legacy", "Legacy@Example.com").getEmailVerified());
    }
    private AccountStore.Account seedWithKey(String id, Boolean verified) {
        AccountStore.Account account = seed(id, id + "@example.com", verified).toBuilder().password("old-hash").build();
        var schema = singleTable.parseTableSchema(AccountStore.Account.class);
        schema.table().putItem(schema.toItem(account));
        account = store.updateApiKey(id, "key-" + id);
        assertEquals(id, store.getAccountByApiKey("key-" + id).orElseThrow().getAccountId());
        return account;
    }
    @Test public void verifyingEmailDropsKeySetWhileUnverified() {
        AccountStore.Account account = seedWithKey("owner", false);
        assertNull(store.verifyEmail("owner", account.getEmail()).getApiKey());
        assertFalse(store.getAccountByApiKey("key-owner").isPresent());
        store.updateApiKey("owner", "new-key");
        assertEquals("owner", store.getAccountByApiKey("new-key").orElseThrow().getAccountId());
    }
    @Test public void removedKeyNoLongerResolves() {
        seedWithKey("owner", true);
        assertNull(store.removeApiKey("owner").getApiKey());
        assertNull(store.getAccount("owner", false).orElseThrow().getApiKey());
        assertFalse(store.getAccountByApiKey("key-owner").isPresent());
        assertNull(store.removeApiKey("owner").getApiKey());
    }
    @Test public void verifyingUnverifiedEmailWithoutKeySucceeds() {
        seed("owner", "owner@example.com", false);
        assertEquals(Boolean.TRUE, store.verifyEmail("owner", "owner@example.com").getEmailVerified());
    }
    @Test public void verifyingLegacyAccountKeepsKey() {
        AccountStore.Account account = seedWithKey("legacy", null);
        store.verifyEmail("legacy", account.getEmail());
        assertTrue(store.getAccountByApiKey("key-legacy").isPresent());
    }
    @Test public void passwordResetDropsKeyOnlyWhileUnverified() {
        AccountStore.Account unverified = seedWithKey("unverified", false);
        assertNull(store.resetPassword(unverified, "new-hash").orElseThrow().getApiKey());
        assertFalse(store.getAccountByApiKey("key-unverified").isPresent());
        for (Boolean verified : new Boolean[]{true, null}) {
            AccountStore.Account account = seedWithKey("id-" + verified, verified);
            assertTrue(store.resetPassword(account, "new-hash").isPresent());
            assertTrue(store.getAccountByApiKey("key-id-" + verified).isPresent());
        }
    }
    @Test public void passwordResetDropsLinkedOauth() {
        for (Boolean verified : new Boolean[]{true, false}) {
            String guid = "guid-" + verified;
            seedWithKey("linked-" + verified, verified);
            AccountStore.Account account = store.updateOauthGuid("linked-" + verified, Optional.of(guid));
            assertNull(account.getPasswordResetGeneration());
            assertTrue(store.getAccountByOauthGuid(guid).isPresent());
            assertNull(store.resetPassword(account, "new-hash").orElseThrow().getOauthGuid());
            assertFalse(store.getAccountByOauthGuid(guid).isPresent());
        }
    }
    @Test public void signInStartedBeforeResetCannotLinkOauth() {
        AccountStore.Account account = seedWithKey("owner", true);
        store.resetPassword(account, "new-hash").orElseThrow();
        ApiException ex = assertThrows(ApiException.class, () -> store.updateOauthGuid("owner", Optional.of("guid")));
        assertEquals(409, ex.getStatus().getStatusCode());
        assertFalse(store.getAccountByOauthGuid("guid").isPresent());
        assertNull(store.getAccount("owner", false).orElseThrow().getOauthGuid());
    }
    @Test public void unlinkedOauthIsMarked() {
        seedWithKey("owner", true);
        store.updateOauthGuid("owner", Optional.of("guid"));
        AccountStore.Account account = store.updateOauthGuid("owner", Optional.empty());
        assertNull(account.getOauthGuid());
        assertNotNull(account.getPasswordResetGeneration());
        assertFalse(store.getAccountByOauthGuid("guid").isPresent());
        assertTrue(store.getAccountByApiKey("key-owner").isPresent());
    }
    @Test public void staleResetKeepsKey() {
        AccountStore.Account account = seedWithKey("owner", false);
        assertFalse(store.resetPassword(account.toBuilder().password("other-hash").build(), "new-hash").isPresent());
        assertTrue(store.getAccountByApiKey("key-owner").isPresent());
    }
    private static void inject(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field); f.setAccessible(true); f.set(target, value);
    }
}
