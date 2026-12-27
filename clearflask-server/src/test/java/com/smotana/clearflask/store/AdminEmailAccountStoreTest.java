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
