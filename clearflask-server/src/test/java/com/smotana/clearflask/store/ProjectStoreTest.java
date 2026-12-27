// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.amazonaws.services.dynamodbv2.AmazonDynamoDB;
import com.amazonaws.services.dynamodbv2.model.TransactWriteItemsRequest;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.gson.Gson;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.api.model.Category;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.Expressing;
import com.smotana.clearflask.api.model.Expression;
import com.smotana.clearflask.api.model.Onboarding;
import com.smotana.clearflask.api.model.Template;
import com.smotana.clearflask.api.model.TemplatePages;
import com.smotana.clearflask.api.model.Users;
import com.smotana.clearflask.api.model.IdeaStatus;
import com.smotana.clearflask.api.model.VersionedConfig;
import com.smotana.clearflask.api.model.VersionedConfigAdmin;
import com.smotana.clearflask.core.ServiceInjector;
import com.smotana.clearflask.api.model.Workflow;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.ProjectStore.SearchEngine;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.impl.DynamoProjectStore;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.*;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.security.SuperAdminPredicate;
import io.dataspray.singletable.TableSchema;
import io.dataspray.singletable.SingleTable;
import lombok.extern.slf4j.Slf4j;
import org.elasticsearch.ElasticsearchException;
import org.junit.Test;

import javax.ws.rs.core.Response;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

@Slf4j
public class ProjectStoreTest extends AbstractTest {

    @Inject
    private ProjectStore store;
    @Inject
    private AccountStore accounts;
    @Inject
    private SingleTable singleTable;
    @Inject
    private DnsStubSanitizer sanitizer;
    @Inject
    private Gson gson;
    @Inject
    private ProjectUpgrader projectUpgrader;

    @Override
    protected void configure() {
        overrideSearchEngine = SearchEngine.READ_ELASTICSEARCH_WRITE_BOTH;
        super.configure();

        bindMock(ContentStore.class);
        bindMock(ProjectUpgrader.class);
        bindMock(AccountStore.class);

        install(Modules.override(
                DynamoProjectStore.module(),
                InMemoryDynamoDbProvider.module(),
                SingleTableProvider.module(),
                Sanitizer.module(),
                SuperAdminPredicate.module(),
                IntercomUtil.module(),
                ChatwootUtil.module()
        ).with(new AbstractModule() {
            @Override
            protected void configure() {
                bind(Sanitizer.class).to(DnsStubSanitizer.class);
                install(ConfigSystem.overrideModule(DynamoProjectStore.Config.class, om -> {
                    om.override(om.id().enableConfigCacheRead()).withValue(true);
                    om.override(om.id().enableSlugCacheRead()).withValue(true);
                    om.override(om.id().webhookListenersMax()).withValue(2);
                    // Collections have to be in the raw format as in a config file
                    om.<Object>override(om.id().allowedCustomDomainsUnderOwnDomain()).withValue("allowed-host.localhost:8080,another.localhost:8080");
                }));
                install(ConfigSystem.overrideModule(SuperAdminPredicate.Config.class, om -> {
                    om.override(om.id().superAdminEmailRegex()).withValue("^super@example\\.com$");
                }));
            }
        }));
    }

    @Test(timeout = 10_000L)
    public void test() throws Exception {
        String newProject = "newProject";
        store.createProject(IdUtil.randomId(), newProject, ModelUtil.createEmptyConfig(newProject));

        assertTrue(store.getProject(newProject, false).isPresent());
        assertFalse(store.getProjects(ImmutableSet.of(newProject), false).isEmpty());

        Project project = store.getProject(newProject, true).get();
        VersionedConfig c = project.getVersionedConfig();
        VersionedConfigAdmin ca = project.getVersionedConfigAdmin();
        assertEquals(ImmutableSet.of(project), store.getProjects(ImmutableSet.of(newProject), false));

        VersionedConfigAdmin ca1 = ca.toBuilder()
                .version("ca1")
                .config(ca.getConfig().toBuilder()
                        .name("New name")
                        .build()).build();
        store.updateConfig(newProject, Optional.of(ca.getVersion()), ca1, false);
        assertEquals(Optional.of(ca1), store.getProject(newProject, false).map(Project::getVersionedConfigAdmin));

        VersionedConfigAdmin ca2 = ca.toBuilder()
                .version("ca2")
                .config(ca.getConfig().toBuilder()
                        .name("New name again")
                        .build()).build();
        try {
            store.updateConfig(newProject, Optional.of(ca.getVersion()), ca2, false);
            fail();
        } catch (Exception ex) {
            log.info("Expected updating conflict", ex);
        }
        assertEquals(Optional.of(ca1), store.getProject(newProject, false).map(Project::getVersionedConfigAdmin));

        VersionedConfig c1 = c.toBuilder()
                .version(ca1.getVersion())
                .config(c.getConfig().toBuilder()
                        .name(ca1.getConfig().getName())
                        .build()).build();
        assertEquals(Optional.of(c1), store.getProject(newProject, true).map(Project::getVersionedConfig));
        assertEquals(Optional.of(c1), store.getProject(newProject, false).map(Project::getVersionedConfig));
    }

    @Test(timeout = 10_000L)
    public void recordsWhenSignInRulesAreNarrowed() throws Exception {
        String projectId = "restricted";
        VersionedConfigAdmin config = ModelUtil.createEmptyConfig(projectId);
        store.createProject(IdUtil.randomId(), projectId, config);
        EmailSignup email = new EmailSignup(EmailSignup.ModeEnum.SIGNUPANDLOGIN, EmailSignup.PasswordEnum.NONE,
                EmailSignup.VerificationEnum.NONE, null);

        assertNull(restrictedAtAfter(projectId, config, Onboarding.VisibilityEnum.PUBLIC, email));
        Instant madePrivate = restrictedAtAfter(projectId, config, Onboarding.VisibilityEnum.PRIVATE, email);
        assertNotNull(madePrivate);
        assertEquals(madePrivate, restrictedAtAfter(projectId, config, Onboarding.VisibilityEnum.PRIVATE, email));
        Instant domainLimited = restrictedAtAfter(projectId, config, Onboarding.VisibilityEnum.PRIVATE,
                email.toBuilder().allowedDomains(ImmutableList.of("a.com")).build());
        assertTrue(domainLimited.isAfter(madePrivate));
        assertEquals(domainLimited, restrictedAtAfter(projectId, config, Onboarding.VisibilityEnum.PRIVATE,
                email.toBuilder().allowedDomains(ImmutableList.of("a.com", "b.com")).build()));
        Instant domainRemoved = restrictedAtAfter(projectId, config, Onboarding.VisibilityEnum.PRIVATE,
                email.toBuilder().allowedDomains(ImmutableList.of("b.com")).build());
        assertTrue(domainRemoved.isAfter(domainLimited));
        assertTrue(restrictedAtAfter(projectId, config, Onboarding.VisibilityEnum.PRIVATE, null).isAfter(domainRemoved));
    }

    private Instant restrictedAtAfter(String projectId, VersionedConfigAdmin config, Onboarding.VisibilityEnum visibility, EmailSignup email) throws Exception {
        Thread.sleep(5);
        Users users = config.getConfig().getUsers();
        store.updateConfig(projectId, Optional.empty(), config.toBuilder().config(config.getConfig().toBuilder()
                .users(users.toBuilder().onboarding(users.getOnboarding().toBuilder()
                        .visibility(visibility)
                        .notificationMethods(users.getOnboarding().getNotificationMethods().toBuilder().email(email).build())
                        .build()).build()).build()).build(), false);
        return store.getProject(projectId, false).get().getModel().getAccessRestrictedAt();
    }

    @Test(timeout = 10_000L)
    public void testHiddenStatusesWithSameIdInTwoCategories() throws Exception {
        String projectId = "hiddenStatuses";
        VersionedConfigAdmin config = ModelUtil.createEmptyConfig(projectId);
        Category category = config.getConfig().getContent().getCategories().get(0);
        config = config.toBuilder().config(config.getConfig().toBuilder()
                .content(config.getConfig().getContent().toBuilder()
                        .categories(ImmutableList.of(
                                category.toBuilder().categoryId("a").workflow(new Workflow(null, ImmutableList.of(
                                        status("new", true), status("spam", true), status("rejected", true)))).build(),
                                category.toBuilder().categoryId("b").workflow(new Workflow(null, ImmutableList.of(
                                        status("new", null), status("spam", true), status("done", false)))).build()))
                        .build())
                .build()).build();
        Project project = store.createProject(IdUtil.randomId(), projectId, config);

        assertEquals(ImmutableSet.of("spam", "rejected"), project.getHiddenStatusIds());
        assertTrue(project.isStatusHidden("a", "new"));
        assertFalse(project.isStatusHidden("b", "new"));
        assertFalse(project.isStatusHidden("a", null));
        assertFalse(project.isStatusHidden("a", "missing"));
    }

    @Test(timeout = 10_000L)
    public void statusesWithSeparatorInIdAreNotMixedUp() throws Exception {
        Category category = ModelUtil.createEmptyConfig("p").getConfig().getContent().getCategories().get(0);
        Project project = store.createProject("account", "separator", withCategories("separator", "v1",
                category.toBuilder().categoryId("a").workflow(new Workflow(null, ImmutableList.of(status("b:c", null)))).build(),
                category.toBuilder().categoryId("a:b").workflow(new Workflow(null, ImmutableList.of(status("c", true)))).build()));
        assertFalse(project.isStatusHidden("a", "b:c"));
        assertTrue(project.isStatusHidden("a:b", "c"));
    }

    @Test(timeout = 10_000L)
    public void postsStayHiddenAfterTheirStatusIsRemoved() throws Exception {
        String projectId = "removedStatus";
        Category category = ModelUtil.createEmptyConfig(projectId).getConfig().getContent().getCategories().get(0);
        Category a = category.toBuilder().categoryId("a").workflow(new Workflow(null, ImmutableList.of(status("spam", true), status("old", null)))).build();
        Category b = category.toBuilder().categoryId("b").workflow(new Workflow(null, ImmutableList.of(status("secret", true)))).build();
        store.createProject("account", projectId, withCategories(projectId, "v1", a, b));

        Category aWithout = a.toBuilder().workflow(new Workflow(null, ImmutableList.of(status("done", null)))).build();
        store.updateConfig(projectId, Optional.of("v1"), withCategories(projectId, "v2", aWithout), false);
        for (boolean useCache : new boolean[]{true, false}) {
            Project project = store.getProject(projectId, useCache).get();
            assertTrue(project.isStatusHidden("a", "spam"));
            assertTrue(project.isStatusHidden("b", "secret"));
            assertFalse(project.isStatusHidden("a", "old"));
            assertEquals(ImmutableSet.of("spam", "secret"), project.getHiddenStatusIds());
            // Leftover statuses do not fail
            assertTrue(project.isVotingAllowed(VoteStore.VoteValue.Upvote, "a", Optional.of("spam")));
        }

        // Added back as visible
        store.updateConfig(projectId, Optional.of("v2"), withCategories(projectId, "v3",
                a.toBuilder().workflow(new Workflow(null, ImmutableList.of(status("spam", null)))).build()), false);
        assertFalse(store.getProject(projectId, false).get().isStatusHidden("a", "spam"));
        assertEquals(ImmutableSet.of("secret"), store.getProject(projectId, false).get().getHiddenStatusIds());
    }

    @Test(timeout = 10_000L)
    public void entryStatusHasToExist() throws Exception {
        String projectId = "entryStatus";
        Category category = ModelUtil.createEmptyConfig(projectId).getConfig().getContent().getCategories().get(0).toBuilder().categoryId("a").build();
        Category valid = category.toBuilder().workflow(new Workflow("new", ImmutableList.of(status("new", null)))).build();
        Category broken = category.toBuilder().workflow(new Workflow("new", ImmutableList.of(status("done", null)))).build();
        Project project = store.createProject("account", projectId, withCategories(projectId, "v1", valid));
        assertEquals(Optional.of("new"), project.getEntryStatusId("a"));
        assertStatus(400, () -> store.updateConfig(projectId, Optional.of("v1"), withCategories(projectId, "v2", broken), false));
        assertStatus(400, () -> store.validateConfigUpdate(projectId, Optional.of("v1"), withCategories(projectId, "v2", broken).getConfig(), false, Optional.empty()));

        // A project that is already broken can still be saved
        Project stored = store.createProject("account", "stored", withCategories("stored", "v1", broken));
        assertEquals(Optional.empty(), stored.getEntryStatusId("a"));
        store.updateConfig("stored", Optional.of("v1"), withCategories("stored", "v2", broken), false);
    }

    private static VersionedConfigAdmin withCategories(String projectId, String version, Category... categories) {
        ConfigAdmin config = ModelUtil.createEmptyConfig(projectId).getConfig();
        return new VersionedConfigAdmin(config.toBuilder()
                .content(config.getContent().toBuilder().categories(ImmutableList.copyOf(categories)).build())
                .build(), version);
    }

    @Test(timeout = 10_000L)
    public void supportFollowsStatusUnlessItWasDeleted() throws Exception {
        String projectId = "deletedStatus";
        VersionedConfigAdmin config = ModelUtil.createEmptyConfig(projectId);
        Category category = config.getConfig().getContent().getCategories().get(0);
        config = config.toBuilder().config(config.getConfig().toBuilder()
                .content(config.getConfig().getContent().toBuilder()
                        .categories(ImmutableList.of(category.toBuilder().categoryId("a").workflow(new Workflow(null, ImmutableList.of(
                                status("open", null),
                                status("closed", null).toBuilder().disableVoting(true).disableExpressions(true).disableFunding(true).build()))).build()))
                        .build())
                .build()).build();
        Project project = store.createProject(IdUtil.randomId(), projectId, config);

        for (Optional<String> statusIdOpt : ImmutableList.of(Optional.<String>empty(), Optional.of("open"), Optional.of("deleted"), Optional.of("closed"))) {
            boolean isAllowed = !statusIdOpt.equals(Optional.of("closed"));
            assertEquals(isAllowed, project.isVotingAllowed(VoteStore.VoteValue.Upvote, "a", statusIdOpt));
            assertEquals(isAllowed, project.isExpressingAllowed("a", statusIdOpt));
            assertEquals(isAllowed, project.isFundingAllowed("a", statusIdOpt));
            assertFalse(project.isVotingAllowed(VoteStore.VoteValue.Upvote, "deleted", statusIdOpt));
            assertFalse(project.isExpressingAllowed("deleted", statusIdOpt));
            assertFalse(project.isFundingAllowed("deleted", statusIdOpt));
        }
    }

    private static IdeaStatus status(String statusId, Boolean disablePublicDisplay) {
        return new IdeaStatus(statusId, statusId, null, "#bbddaa", false, false, false, false, false, disablePublicDisplay);
    }

    @Test(timeout = 10_000L)
    public void configThatCannotBeLoadedIsNotSaved() throws Exception {
        VersionedConfigAdmin valid = ModelUtil.createEmptyConfig("valid");
        store.createProject("account", "valid", valid);
        Category category = valid.getConfig().getContent().getCategories().get(0).toBuilder().categoryId("a").build();
        Expression expression = new Expression("👀", "👀", 1d);
        for (List<Category> categories : ImmutableList.of(
                ImmutableList.of(category, category),
                ImmutableList.of(category.toBuilder().workflow(new Workflow(null, ImmutableList.of(status("s", null), status("s", null)))).build()),
                ImmutableList.of(category.toBuilder().support(category.getSupport().toBuilder()
                        .express(new Expressing(false, ImmutableList.of(expression, expression))).build()).build()),
                ImmutableList.of(category.toBuilder().categoryId("a".repeat(256)).build()))) {
            assertBadRequest(() -> store.updateConfig("valid", Optional.empty(), withCategories(valid, categories), false));
            assertBadRequest(() -> store.createProject("account", "invalid", withCategories(ModelUtil.createEmptyConfig("invalid"), categories)));
        }
        assertEquals(Optional.of(valid), store.getProject("valid", false).map(Project::getVersionedConfigAdmin));
        assertEquals(Optional.empty(), store.getProject("invalid", false));
        assertEquals(Optional.empty(), store.getProjectBySlug("invalid", false));
        // Same ids in different categories are fine
        store.updateConfig("valid", Optional.empty(), withCategories(valid, ImmutableList.of(
                category.toBuilder().workflow(new Workflow(null, ImmutableList.of(status("s", null)))).build(),
                category.toBuilder().categoryId("b").workflow(new Workflow(null, ImmutableList.of(status("s", null)))).build())), false);
    }

    @Test(timeout = 10_000L)
    public void storedBrokenConfigDoesNotAffectOtherProjects() throws Exception {
        for (String projectId : ImmutableList.of("ok", "duplicate", "broken")) {
            store.createProject("account", projectId, ModelUtil.createEmptyConfig(projectId));
        }
        VersionedConfigAdmin config = ModelUtil.createEmptyConfig("duplicate");
        Category category = config.getConfig().getContent().getCategories().get(0).toBuilder().categoryId("a").build();
        setStoredConfig("duplicate", gson.toJson(withCategories(config, ImmutableList.of(
                category.toBuilder().name("first").workflow(new Workflow(null, ImmutableList.of(status("s", true), status("s", null)))).build(),
                category.toBuilder().name("second").build())).getConfig()));
        setStoredConfig("broken", "{}");

        Project duplicate = store.getProject("duplicate", false).get();
        assertEquals("first", duplicate.getCategory("a").get().getName());
        assertTrue(duplicate.isStatusHidden("a", "s"));

        assertEquals(ImmutableSet.of("ok", "duplicate"), store.getProjects(ImmutableSet.of("ok", "duplicate", "broken"), false).stream()
                .map(Project::getProjectId).collect(ImmutableSet.toImmutableSet()));
        Set<String> listed = new HashSet<>();
        Set<String> skipped = new HashSet<>();
        store.listAllProjects(project -> listed.add(project.getProjectId()), projectModel -> skipped.add(projectModel.getProjectId()));
        assertEquals(ImmutableSet.of("ok", "duplicate"), listed);
        assertEquals(ImmutableSet.of("broken"), skipped);

        store.updateConfig("duplicate", Optional.empty(), config, false);
        assertEquals(Optional.of(config), store.getProject("duplicate", false).map(Project::getVersionedConfigAdmin));
    }

    @Test(timeout = 10_000L)
    public void nullListElementsAreRejectedAndIgnoredWhenStored() throws Exception {
        VersionedConfigAdmin valid = ModelUtil.createEmptyConfig("nulls");
        store.createProject("account", "nulls", valid);
        List<TemplatePages> nullPage = Collections.singletonList(null);
        VersionedConfigAdmin config = valid.toBuilder().config(valid.getConfig().toBuilder()
                .style(valid.getConfig().getStyle().toBuilder()
                        .templates(Template.builder().pages(nullPage).pageFooters(ImmutableList.of()).build()).build())
                .build()).build();
        assertBadRequest(() -> store.updateConfig("nulls", Optional.empty(), config, false));
        assertBadRequest(() -> store.validateConfig(config.getConfig()));

        setStoredConfig("nulls", gson.toJson(config.getConfig()));
        Project project = store.getProject("nulls", false).get();
        assertEquals(ImmutableList.of(), project.getVersionedConfigAdmin().getConfig().getStyle().getTemplates().getPages());
        assertEquals(ImmutableList.of(), project.getVersionedConfig().getConfig().getStyle().getTemplates().getPages());
        store.updateConfig("nulls", Optional.empty(), project.getVersionedConfigAdmin(), false);
    }

    @Test(timeout = 10_000L)
    public void failedUpgradeDoesNotHideProjects() throws Exception {
        store.createProject("account", "ok", ModelUtil.createEmptyConfig("ok"));
        for (RuntimeException failure : ImmutableList.of(
                new ApiException(Response.Status.INTERNAL_SERVER_ERROR, "Failed to upgrade project under maintenance"),
                new ElasticsearchException("unavailable"))) {
            doThrow(failure).when(projectUpgrader).upgrade(any());
            assertSame(failure, assertThrows(RuntimeException.class, () -> store.getProjects(ImmutableSet.of("ok"), false)));
            assertSame(failure, assertThrows(RuntimeException.class, () -> store.listAllProjects(project -> {
            })));
        }
    }

    @Test(timeout = 10_000L)
    public void tooLongHostnameIsNotLookedUp() throws Exception {
        assertEquals(Optional.empty(), store.getProjectBySlug("a".repeat(3_000), false));
    }

    private void setStoredConfig(String projectId, String configJson) {
        TableSchema<ProjectStore.ProjectModel> schema = singleTable.parseTableSchema(ProjectStore.ProjectModel.class);
        ProjectStore.ProjectModel model = schema.fromItem(schema.table().getItem(schema.primaryKey(java.util.Map.of("projectId", projectId))));
        schema.table().putItem(schema.toItem(model.toBuilder().configJson(configJson).build()));
    }

    private static VersionedConfigAdmin withCategories(VersionedConfigAdmin config, List<Category> categories) {
        return config.toBuilder().config(config.getConfig().toBuilder()
                .content(config.getConfig().getContent().toBuilder().categories(categories).build())
                .build()).build();
    }

    private static void assertBadRequest(org.junit.function.ThrowingRunnable runnable) {
        assertEquals(400, assertThrows(ApiException.class, runnable).getStatus().getStatusCode());
    }

    @Test(timeout = 10_000L)
    public void testInvitations() throws Exception {
        String projectId = "projectId";
        Project project = store.createProject(IdUtil.randomId(), projectId, ModelUtil.createEmptyConfig(projectId));

        ProjectStore.InvitationModel invitation = store.createInvitation(projectId, "sandy@example.com", "Johnny", project.getAccountId());
        ProjectStore.InvitationModel invitationExpected = new ProjectStore.InvitationModel(
                invitation.getInvitationId(),
                projectId,
                "sandy@example.com",
                "Johnny",
                project.getVersionedConfigAdmin().getConfig().getName(),
                null,
                invitation.getTtlInEpochSec(),
                project.getAccountId());
        assertEquals(invitationExpected, invitation);
        assertEquals(Optional.of(invitationExpected), store.getInvitation(invitation.getInvitationId()));
        assertEquals(Optional.empty(), store.getInvitation("asdfdsaf"));
        assertEquals(ImmutableList.of(invitationExpected), store.getInvitations(projectId));

        assertEquals(ImmutableSet.of(), store.getProject(projectId, true).get().getModel().getAdminsAccountIds());
        String admin1AccountId = IdUtil.randomId();
        AccountStore.Account acceptingAccount = mock(AccountStore.Account.class);
        when(accounts.getAccount(admin1AccountId, false)).thenReturn(Optional.of(acceptingAccount));
        when(acceptingAccount.getEmail()).thenReturn("attacker@example.com");
        when(acceptingAccount.getEmailVerified()).thenReturn(true);
        try {
            store.acceptInvitation(invitation.getInvitationId(), admin1AccountId);
            fail("An unrelated email must not redeem an invitation");
        } catch (com.smotana.clearflask.web.ApiException expected) {
            assertEquals(403, expected.getStatus().getStatusCode());
        }
        assertEquals(Optional.of(invitationExpected), store.getInvitation(invitation.getInvitationId()));
        assertEquals(ImmutableSet.of(), store.getProject(projectId, true).get().getModel().getAdminsAccountIds());
        when(acceptingAccount.getEmail()).thenReturn("Sandy@example.com");
        when(acceptingAccount.getEmailVerified()).thenReturn(false);
        try {
            store.acceptInvitation(invitation.getInvitationId(), admin1AccountId);
            fail("A self-supplied matching email must not grant access without proof");
        } catch (com.smotana.clearflask.web.ApiException expected) {
            assertEquals(403, expected.getStatus().getStatusCode());
        }
        assertEquals(Optional.of(invitationExpected), store.getInvitation(invitation.getInvitationId()));
        when(acceptingAccount.getEmailVerified()).thenReturn(true);
        assertEquals(projectId, store.acceptInvitation(invitation.getInvitationId(), admin1AccountId));
        try {
            store.acceptInvitation(invitation.getInvitationId(), IdUtil.randomId());
            fail("An invitation must only be accepted once");
        } catch (com.smotana.clearflask.web.ApiException expected) {
            assertEquals(404, expected.getStatus().getStatusCode());
        }
        assertEquals(ImmutableSet.of(admin1AccountId), store.getProject(projectId, true).get().getModel().getAdminsAccountIds());

        String admin2AccountId = IdUtil.randomId();
        store.addAdmin(projectId, admin2AccountId);
        assertEquals(ImmutableSet.of(admin1AccountId, admin2AccountId), store.getProject(projectId, true).get().getModel().getAdminsAccountIds());
        store.addAdmin(projectId, admin2AccountId);
        assertEquals(ImmutableSet.of(admin1AccountId, admin2AccountId), store.getProject(projectId, true).get().getModel().getAdminsAccountIds());

        store.removeAdmin(projectId, admin1AccountId);
        assertEquals(ImmutableSet.of(admin2AccountId), store.getProject(projectId, true).get().getModel().getAdminsAccountIds());

        store.removeAdmin(projectId, admin1AccountId);
        assertEquals(ImmutableSet.of(admin2AccountId), store.getProject(projectId, true).get().getModel().getAdminsAccountIds());
    }

    @Test(timeout = 10_000L)
    public void invitationIsRenewedInsteadOfDuplicated() {
        String projectId = "projectId";
        Project project = store.createProject("owner", projectId, ModelUtil.createEmptyConfig(projectId));
        ProjectStore.InvitationModel first = store.createInvitation(projectId, "sandy@example.com", "Johnny", "owner");
        ProjectStore.InvitationModel other = store.createInvitation(projectId, "other@example.com", "Johnny", "owner");
        ProjectStore.InvitationModel second = store.createInvitation(projectId, "Sandy@example.com", "Owner", "owner");
        assertEquals(first.getInvitationId(), second.getInvitationId());
        assertEquals(ImmutableSet.of(other, second), ImmutableSet.copyOf(store.getInvitations(projectId)));

        AccountStore.Account acceptingAccount = mock(AccountStore.Account.class);
        when(accounts.getAccount("sandy", false)).thenReturn(Optional.of(acceptingAccount));
        when(acceptingAccount.getEmail()).thenReturn("sandy@example.com");
        when(acceptingAccount.getEmailVerified()).thenReturn(true);
        store.acceptInvitation(second.getInvitationId(), "sandy");
        // Removed and invited again
        assertNotEquals(first.getInvitationId(), store.createInvitation(projectId, "sandy@example.com", "Johnny", "owner").getInvitationId());
    }

    @Test(timeout = 10_000L)
    public void invitationIsOnlyGoodWhileInviterIsAdmin() {
        String projectId = "projectId";
        store.createProject("owner", projectId, ModelUtil.createEmptyConfig(projectId));
        store.addAdmin(projectId, "inviter");
        ProjectStore.InvitationModel invitation = store.createInvitation(projectId, "sandy@example.com", "Johnny", "inviter");
        AccountStore.Account acceptingAccount = mock(AccountStore.Account.class);
        when(accounts.getAccount("sandy", false)).thenReturn(Optional.of(acceptingAccount));
        when(acceptingAccount.getEmail()).thenReturn("sandy@example.com");
        when(acceptingAccount.getEmailVerified()).thenReturn(true);
        store.removeAdmin(projectId, "inviter");
        assertEquals(404, assertThrows(com.smotana.clearflask.web.ApiException.class,
                () -> store.acceptInvitation(invitation.getInvitationId(), "sandy")).getStatus().getStatusCode());
        assertEquals(ImmutableSet.of(), store.getProject(projectId, false).get().getModel().getAdminsAccountIds());

        // Created before the inviter was recorded
        ProjectStore.InvitationModel legacy = store.createInvitation(projectId, "sandy@example.com", "Johnny", null);
        assertEquals(projectId, store.acceptInvitation(legacy.getInvitationId(), "sandy"));
    }

    @Test(timeout = 10_000L)
    public void testDeleteProject() throws Exception {
        String projectId = "projectId";
        String slug1 = "slug1";
        VersionedConfigAdmin configSlug1 = ModelUtil.createEmptyConfig(projectId);
        configSlug1 = configSlug1.toBuilder().config(configSlug1.getConfig().toBuilder()
                .slug(slug1).build()).build();
        store.createProject(IdUtil.randomId(), projectId, configSlug1);

        assertEquals(Optional.of(projectId), store.getProject(projectId, false).map(Project::getProjectId));
        assertEquals(Optional.of(projectId), store.getProjectBySlug(slug1, false).map(Project::getVersionedConfigAdmin).map(VersionedConfigAdmin::getConfig).map(ConfigAdmin::getProjectId));

        String slug2 = "slug2";
        VersionedConfigAdmin configSlug2 = configSlug1.toBuilder().config(configSlug1.getConfig().toBuilder()
                .slug(slug2).build()).build();
        store.updateConfig(projectId, Optional.empty(), configSlug2, false);

        assertEquals(Optional.of(projectId), store.getProject(projectId, false).map(Project::getProjectId));
        assertEquals(Optional.of(projectId), store.getProjectBySlug(slug1, false).map(Project::getVersionedConfigAdmin).map(VersionedConfigAdmin::getConfig).map(ConfigAdmin::getProjectId));
        assertEquals(Optional.of(projectId), store.getProjectBySlug(slug2, false).map(Project::getVersionedConfigAdmin).map(VersionedConfigAdmin::getConfig).map(ConfigAdmin::getProjectId));

        store.deleteProject(projectId);

        assertEquals(Optional.empty(), store.getProject(projectId, false).map(Project::getProjectId));
        assertEquals(Optional.empty(), store.getProjectBySlug(slug1, false).map(Project::getVersionedConfigAdmin).map(VersionedConfigAdmin::getConfig).map(ConfigAdmin::getProjectId));
        assertEquals(Optional.empty(), store.getProjectBySlug(slug2, false).map(Project::getVersionedConfigAdmin).map(VersionedConfigAdmin::getConfig).map(ConfigAdmin::getProjectId));

        // Ensure we can create another project with same slug
        store.createProject(IdUtil.randomId(), projectId, configSlug1);
        store.updateConfig(projectId, Optional.empty(), configSlug2, false);
    }

    @Test(timeout = 10_000L)
    public void testDeletingProjectIsOfflineUntilDeleted() throws Exception {
        String projectId = "project-id";
        String accountId = IdUtil.randomId();
        VersionedConfigAdmin config = ModelUtil.createEmptyConfig(projectId);
        String slug = config.getConfig().getSlug();
        store.createProject(accountId, projectId, config);
        assertFalse(store.getProject(projectId, true).get().isDeleting());

        store.markProjectDeleting(projectId);
        assertTrue(store.getProject(projectId, true).get().isDeleting());
        assertTrue(store.getProject(projectId, true).get().isAdmin(accountId));
        assertEquals(Optional.empty(), store.getProjectBySlug(slug, true));

        store.deleteProject(projectId);
        store.markProjectDeleting(projectId);
        assertEquals(Optional.empty(), store.getProject(projectId, false));

        // Slug is free to be used by another project
        String newProjectId = "newProjectId";
        store.createProject(accountId, newProjectId, config.toBuilder().config(config.getConfig().toBuilder()
                .projectId(newProjectId).build()).build());
        assertEquals(Optional.of(newProjectId), store.getProjectBySlug(slug, true).map(Project::getProjectId));
    }

    @Test(timeout = 10_000L)
    public void testWebhookListenersLimit() throws Exception {
        String projectId = "projectId";
        store.createProject(IdUtil.randomId(), projectId, ModelUtil.createEmptyConfig(projectId));
        ProjectStore.WebhookListener listener1 = webhookListener("https://example.com/1");
        ProjectStore.WebhookListener listener2 = webhookListener("https://example.com/2");
        ProjectStore.WebhookListener listener3 = webhookListener("https://example.com/3");

        store.addWebhookListener(projectId, listener1);
        store.addWebhookListener(projectId, listener2);
        assertWebhookListenerRejected(400, projectId, listener3);
        store.addWebhookListener(projectId, listener2);
        assertEquals(ImmutableSet.of(listener1, listener2), store.getProject(projectId, false).get().getAllWebhookListeners());

        store.removeWebhookListener(projectId, listener1);
        store.addWebhookListener(projectId, listener3);
        assertEquals(ImmutableSet.of(listener2, listener3), store.getProject(projectId, false).get().getAllWebhookListeners());

        assertWebhookListenerRejected(404, "missing", listener1);
    }

    private void assertWebhookListenerRejected(int expectedStatus, String projectId, ProjectStore.WebhookListener listener) {
        ApiException ex = assertThrows(ApiException.class, () -> store.addWebhookListener(projectId, listener));
        assertEquals(expectedStatus, ex.getStatus().getStatusCode());
    }

    private ProjectStore.WebhookListener webhookListener(String url) {
        return new ProjectStore.WebhookListener(ProjectStore.WebhookListener.ResourceType.POST, "NEW", url);
    }

    @Test(timeout = 10_000L)
    public void testSubdomainOwnerTakesPrecedenceOverFullHostname() throws Exception {
        VersionedConfigAdmin attacker = ModelUtil.createEmptyConfig("attacker");
        attacker = attacker.toBuilder().config(attacker.getConfig().toBuilder()
                .slug("victim.localhost:8080").build()).build();
        store.createProject(IdUtil.randomId(), "attacker", attacker);
        assertResolves(null, "victim.localhost:8080");

        VersionedConfigAdmin victim = ModelUtil.createEmptyConfig("victim");
        victim = victim.toBuilder().config(victim.getConfig().toBuilder().slug("victim").build()).build();
        store.createProject(IdUtil.randomId(), "victim", victim);

        for (boolean useCache : new boolean[]{false, true, true}) {
            assertEquals(Optional.of("victim"), store.getProjectBySlug("victim.localhost:8080", useCache).map(Project::getProjectId));
            assertEquals(Optional.of("victim"), store.getProjectBySlug("victim", useCache).map(Project::getProjectId));
            assertEquals(Optional.empty(), store.getProjectBySlug("other.localhost:8080", useCache).map(Project::getProjectId));
        }

        store.deleteProject("victim");
        assertResolves(null, "victim.localhost:8080");
    }

    @Test(timeout = 10_000L)
    public void testOwnPortalsUnderOwnDomain() throws Exception {
        store.createProject("super", "own", config("own", "own", "feedback.localhost:8080", "v1"));
        store.createProject("other", "allowed", config("allowed", "allowed", "allowed-host.localhost:8080", "v1"));
        assertResolves(null, "feedback.localhost:8080");
        assertResolves("allowed", "allowed-host.localhost:8080");

        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getEmail()).thenReturn("super@example.com");
        when(account.getEmailVerified()).thenReturn(false);
        when(accounts.getAccount("super", true)).thenReturn(Optional.of(account));
        assertResolves(null, "feedback.localhost:8080");
        when(account.getEmailVerified()).thenReturn(null);
        assertResolves("own", "feedback.localhost:8080");
    }

    @Test(timeout = 10_000L)
    public void testBrieflyHeldSlugIsNotReserved() throws Exception {
        store.createProject("account", "project", config("project", "foo", null, "v1"));
        store.createProject("other", "other", config("other", "other", null, "v1"));

        // Taking a name back in turns does not make it count as held for long
        for (int i = 0; i < 3; i++) {
            store.updateConfig("project", Optional.empty(), config("project", "bar", null, "a" + i), false);
            assertResolves("project", "foo");
            ageSlugRow("foo", Duration.ofHours(20));
            store.updateConfig("project", Optional.empty(), config("project", "foo", null, "b" + i), false);
        }
        store.updateConfig("project", Optional.empty(), config("project", "baz", null, "v2"), false);
        assertConflict(() -> store.updateConfig("other", Optional.empty(), config("other", "foo", null, "v2"), false));
        ageSlugRow("foo", Duration.ofDays(2));
        assertResolves(null, "foo");
        store.updateConfig("other", Optional.empty(), config("other", "foo", null, "v2"), false);
        assertResolves("other", "foo");
    }

    @Test(timeout = 10_000L)
    public void testReservationSurvivesBriefTakeBack() throws Exception {
        store.createProject("account", "project", config("project", "foo", null, "v1"));
        store.createProject("other", "other", config("other", "other", null, "v1"));
        // Claimed before this was tracked
        setSlugClaimed("foo", null);
        store.updateConfig("project", Optional.empty(), config("project", "bar", null, "v2"), false);
        ageSlugRow("foo", Duration.ofDays(2));
        store.createProject("account", "sibling", config("sibling", "foo", null, "v1"));
        store.updateConfig("sibling", Optional.empty(), config("sibling", "baz", null, "v2"), false);
        ageSlugRow("foo", Duration.ofDays(2));
        assertConflict(() -> store.updateConfig("other", Optional.empty(), config("other", "foo", null, "v2"), false));
    }

    @Test(timeout = 10_000L)
    public void testStaleSaveKeepsHostnames() throws Exception {
        store.createProject("account", "project", config("project", "foo", null, "v1"));
        store.updateConfig("project", Optional.of("v1"), config("project", "bar", null, "v2"), false);
        ProjectStore.SlugModel released = getSlugRow("foo");

        assertStatus(412, () -> store.updateConfig("project", Optional.of("v1"), config("project", "bar", null, "v3"), false));
        assertStatus(412, () -> store.updateConfig("project", Optional.of("v1"), config("project", "foo", null, "v3"), false));

        assertResolves("project", "bar");
        assertEquals(released, getSlugRow("foo"));
    }

    @Test(timeout = 10_000L)
    public void testConflictingHostnameLeavesNothingBehind() throws Exception {
        store.createProject("other", "other", config("other", "taken", null, "v1"));
        store.createProject("account", "project", config("project", "foo", null, "v1"));

        assertConflict(() -> store.updateConfig("project", Optional.of("v1"), config("project", "taken", "feedback.example.com", "v2"), false));

        assertNull(getSlugRow("feedback.example.com"));
        assertResolves("project", "foo");
        assertResolves("other", "taken");
        assertEquals("v1", store.getProject("project", false).get().getVersion());
    }

    @Test(timeout = 10_000L)
    public void testReleasedSlugStaysReserved() throws Exception {
        store.createProject("account", "project", config("project", "foo", null, "v1"));
        setSlugClaimed("foo", Instant.now().minus(Duration.ofDays(2)).getEpochSecond());
        store.updateConfig("project", Optional.empty(), config("project", "bar", null, "v2"), false);
        assertResolves("project", "foo");

        ageSlugRow("foo", Duration.ofDays(2));
        assertResolves(null, "foo");
        assertConflict(() -> store.createProject("other", "other", config("other", "foo", null, "v1")));
        store.createProject("other", "other", config("other", "other", null, "v1"));
        assertConflict(() -> store.updateConfig("other", Optional.empty(), config("other", "foo", null, "v2"), false));

        // The former project may take it back
        store.updateConfig("project", Optional.empty(), config("project", "foo", null, "v3"), false);
        assertResolves("project", "foo");

        // So may another project of the same account
        store.updateConfig("project", Optional.empty(), config("project", "bar", null, "v4"), false);
        assertConflict(() -> store.createProject("account", "sibling", config("sibling", "foo", null, "v1")));
        ageSlugRow("foo", Duration.ofDays(2));
        store.createProject("account", "sibling", config("sibling", "foo", null, "v1"));
        assertResolves("sibling", "foo");

        // Free for anyone after the reservation
        store.updateConfig("sibling", Optional.empty(), config("sibling", "baz", null, "v2"), false);
        ageSlugRow("foo", Duration.ofDays(312));
        store.updateConfig("other", Optional.empty(), config("other", "foo", null, "v2"), false);
        assertResolves("other", "foo");
    }

    @Test(timeout = 10_000L)
    public void testRevertingHostnamesClearsRelease() throws Exception {
        store.createProject("account", "project", config("project", "foo", "feedback.example.com", "v1"));
        store.updateConfig("project", Optional.of("v1"), config("project", "bar", "feedback2.example.com", "v2"), false);
        store.updateConfig("project", Optional.of("v2"), config("project", "foo", "feedback.example.com", "v3"), false);
        assertNull(getSlugRow("foo").getTtlInEpochSec());
        assertNull(getSlugRow("feedback.example.com").getTtlInEpochSec());
        assertNotNull(getSlugRow("bar").getTtlInEpochSec());
    }

    @Test(timeout = 10_000L)
    public void refusedUpdateIsKnownBeforeSaving() throws Exception {
        store.createProject("account", "project", config("project", "foo", null, "v1"));
        store.createProject("other", "other", config("other", "bar", "feedback.example.com", "v1"));
        assertStatus(412, () -> store.validateConfigUpdate("project", Optional.of("v0"), config("project", "foo", null, "v2").getConfig(), false, Optional.of("account")));
        assertConflict(() -> store.validateConfigUpdate("project", Optional.of("v1"), config("project", "bar", null, "v2").getConfig(), false, Optional.of("account")));
        assertConflict(() -> store.validateConfigUpdate("project", Optional.empty(), config("project", "foo", "feedback.example.com", "v2").getConfig(), false, Optional.empty()));

        // Nothing is claimed yet
        store.validateConfigUpdate("project", Optional.of("v1"), config("project", "baz", null, "v2").getConfig(), false, Optional.of("account"));
        assertEquals("v1", store.getProject("project", false).get().getVersion());
        assertResolves("project", "foo");
        assertResolves(null, "baz");
        store.updateConfig("project", Optional.of("v1"), config("project", "baz", null, "v2"), false);
        assertResolves("project", "baz");
    }

    @Test(timeout = 10_000L)
    public void hostnameCannotBeChangedDuringDeletion() throws Exception {
        store.createProject("account", "project", config("project", "foo", null, "v1"));
        store.markProjectDeleting("project");
        assertConflict(() -> store.updateConfig("project", Optional.empty(), config("project", "bar", null, "v2"), false));
        assertNull(getSlugRow("bar"));
    }

    @Test(timeout = 10_000L)
    public void hostnameOfMissingProjectIsFree() throws Exception {
        TableSchema<ProjectStore.SlugModel> schema = singleTable.parseTableSchema(ProjectStore.SlugModel.class);
        for (String slug : new String[]{"foo", "bar"}) {
            schema.table().putItem(schema.toItem(ProjectStore.SlugModel.builder().slug(slug).projectId("missing").build()));
        }
        store.createProject("account", "project", config("project", "foo", null, "v1"));
        assertResolves("project", "foo");
        store.updateConfig("project", Optional.of("v1"), config("project", "bar", null, "v2"), false);
        assertResolves("project", "bar");
        assertNull(getSlugRow("bar").getTtlInEpochSec());
    }

    @Test(timeout = 10_000L)
    public void getsMoreProjectsThanFitInOneRequest() throws Exception {
        ImmutableSet.Builder<String> projectIds = ImmutableSet.builder();
        for (int i = 0; i < 101; i++) {
            store.createProject("account", "many" + i, config("many" + i, "many" + i, null, "v1"));
            projectIds.add("many" + i);
        }
        assertEquals(101, store.getProjects(projectIds.build(), false).size());
    }

    @Test(timeout = 10_000L)
    public void acceptingInvitationsIsLimited() throws Exception {
        store.createProject("owner", "project", config("project", "foo", null, "v1"));
        account("first", "first@example.com", 1);
        account("second", "second@example.com", 2);
        when(accounts.getAccount("first", false).get().getEmailVerified()).thenReturn(true);
        when(accounts.getAccount("second", false).get().getEmailVerified()).thenReturn(true);
        String first = store.createInvitation("project", "first@example.com", "Owner", "owner").getInvitationId();
        String second = store.createInvitation("project", "second@example.com", "Owner", "owner").getInvitationId();
        store.acceptInvitation(first, "first", Optional.of(2L));
        assertStatus(400, () -> store.acceptInvitation(second, "second", Optional.of(2L)));
        assertEquals(ImmutableSet.of("first"), store.getProject("project", false).get().getModel().getAdminsAccountIds());
        // Still valid once there is room
        store.acceptInvitation(second, "second", Optional.of(3L));
        assertEquals(ImmutableSet.of("first", "second"), store.getProject("project", false).get().getModel().getAdminsAccountIds());
    }

    @Test(timeout = 10_000L)
    public void testReleasedDomainNeedsProof() throws Exception {
        String domain = "feedback.example.com";
        store.createProject("account", "project", config("project", "foo", domain, "v1"));
        store.deleteProject("project");
        assertResolves(null, domain);

        assertEquals(400, assertThrows(ApiException.class, () -> store.createProject("other", "other", config("other", "other", domain, "v1")))
                .getStatus().getStatusCode());
        store.createProject("other", "other", config("other", "other", null, "v1"));
        assertThrows(ApiException.class, () -> store.updateConfig("other", Optional.empty(), config("other", "other", domain, "v2"), false));
        sanitizer.txtRecords = ImmutableSet.of(Sanitizer.domainOwnershipValue(domain, "account"));
        assertThrows(ApiException.class, () -> store.updateConfig("other", Optional.empty(), config("other", "other", domain, "v2"), false));
        assertResolves(null, domain);

        // Former account needs no proof
        sanitizer.txtRecords = ImmutableSet.of();
        store.createProject("account", "project2", config("project2", "foo", domain, "v1"));
        assertResolves("project2", domain);

        // Released by a change instead of a deletion
        store.updateConfig("project2", Optional.empty(), config("project2", "foo", null, "v2"), false);
        sanitizer.txtRecords = ImmutableSet.of(Sanitizer.domainOwnershipValue(domain, "other"));
        assertConflict(() -> store.updateConfig("other", Optional.empty(), config("other", "other", domain, "v2"), false));
        ageSlugRow(domain, Duration.ofDays(2));
        sanitizer.txtRecords = ImmutableSet.of();
        assertThrows(ApiException.class, () -> store.updateConfig("other", Optional.empty(), config("other", "other", domain, "v2"), false));
        sanitizer.txtRecords = ImmutableSet.of(Sanitizer.domainOwnershipValue(domain, "other"));
        store.updateConfig("other", Optional.empty(), config("other", "other", domain, "v2"), false);
        assertResolves("other", domain);
    }

    @Test(timeout = 10_000L)
    public void testDeletedDomainWithoutSlugNeedsProof() throws Exception {
        String domain = "feedback.example.com";
        TableSchema<ProjectStore.SlugModel> slugSchema = singleTable.parseTableSchema(ProjectStore.SlugModel.class);
        for (String projectId : new String[]{"project", "project2"}) {
            store.createProject("account-" + projectId, projectId, config(projectId, projectId, null, "v1"));
            sanitizer.txtRecords = ImmutableSet.of(Sanitizer.domainOwnershipValue(domain, "account-" + projectId));
            store.updateConfig(projectId, Optional.empty(), config(projectId, projectId, domain, "v2"), false);
            sanitizer.txtRecords = ImmutableSet.of();
            slugSchema.table().deleteItem(slugSchema.primaryKey(java.util.Map.of("slug", domain)));
            store.getProjectBySlug(domain, false);
        }

        // A later owner that is already on record is not replaced
        TableSchema<ProjectStore.ReleasedDomainModel> releasedSchema = singleTable.parseTableSchema(ProjectStore.ReleasedDomainModel.class);
        store.deleteProject("project2");
        store.deleteProject("project");
        assertEquals("account-project2", releasedSchema.fromItem(releasedSchema.table().getItem(
                releasedSchema.primaryKey(java.util.Map.of("domain", domain)))).getAccountId());

        assertEquals(400, assertThrows(ApiException.class, () -> store.createProject("other", "other", config("other", "other", domain, "v1")))
                .getStatus().getStatusCode());
        store.createProject("account-project2", "project3", config("project3", "project3", domain, "v1"));
        assertResolves("project3", domain);
    }

    @Test(timeout = 10_000L)
    public void testDeletionDoesNotRecordDomainHeldByAnotherProject() throws Exception {
        String domain = "feedback.example.com";
        store.createProject("account", "project", config("project", "foo", domain, "v1"));
        TableSchema<ProjectStore.SlugModel> slugSchema = singleTable.parseTableSchema(ProjectStore.SlugModel.class);
        slugSchema.table().putItem(slugSchema.toItem(new ProjectStore.SlugModel(domain, "other", null, null, null)));
        store.deleteProject("project");
        TableSchema<ProjectStore.ReleasedDomainModel> releasedSchema = singleTable.parseTableSchema(ProjectStore.ReleasedDomainModel.class);
        assertNull(releasedSchema.table().getItem(releasedSchema.primaryKey(java.util.Map.of("domain", domain))));
        assertEquals("other", getSlugRow(domain).getProjectId());
    }

    @Test(timeout = 10_000L)
    public void testDomainWithLeftoverKeypairNeedsProof() throws Exception {
        String domain = "feedback.example.com";
        TableSchema<CertStore.KeypairModel> keypairSchema = singleTable.parseTableSchema(CertStore.KeypairModel.class);
        keypairSchema.table().putItem(keypairSchema.toItem(new CertStore.KeypairModel(domain, CertStore.KeypairModel.KeypairType.CERT, "pem")));

        assertThrows(ApiException.class, () -> store.createProject("other", "other", config("other", "other", domain, "v1")));
        store.createProject("other", "other", config("other", "other", "unused.example.com", "v1"));
        assertResolves("other", "unused.example.com");
    }

    @Test(timeout = 10_000L)
    public void testHostnameIsNormalizedOnLookup() throws Exception {
        store.createProject("account", "victim", config("victim", "foo", "feedback.example.com", "v1"));
        TableSchema<ProjectStore.SlugModel> slugSchema = singleTable.parseTableSchema(ProjectStore.SlugModel.class);
        slugSchema.table().putItem(slugSchema.toItem(new ProjectStore.SlugModel("feedback.example.com.", "attacker", null, null, null)));
        assertResolves("victim", "feedback.example.com.");
        assertResolves("victim", "Feedback.Example.com");
    }

    @Test(timeout = 10_000L)
    public void testSelfHostDomainUnderOwnDomain() throws Exception {
        setSelfHost();

        store.createProject("account", "first", config("first", "feedback", null, "v1"));
        store.createProject("account", "second", config("second", "bar", "feedback.localhost:8080", "v1"));
        assertResolves("second", "feedback.localhost:8080");
        assertResolves("first", "feedback");
        assertResolves("second", "bar.localhost:8080");

        // Hostnames are not reserved and need no proof
        store.updateConfig("second", Optional.empty(), config("second", "baz", null, "v2"), false);
        ageSlugRow("bar", Duration.ofDays(2));
        ageSlugRow("feedback.localhost:8080", Duration.ofDays(2));
        assertResolves("first", "feedback.localhost:8080");
        store.updateConfig("first", Optional.empty(), config("first", "bar", "feedback.localhost:8080", "v2"), false);
        assertResolves("first", "bar");
    }

    @Test(timeout = 10_000L)
    public void testSelfHostOwnDomainIsForInstallationOwner() throws Exception {
        setSelfHost();
        AccountStore.Account owner = account("owner", "owner@example.com", 1);
        AccountStore.Account later = account("later", "later@example.com", 2);
        AccountStore.Account admin = account("super", "super@example.com", 3);
        doAnswer(invocation -> {
            java.util.function.Consumer<AccountStore.Account> consumer = invocation.getArgument(0);
            ImmutableSet.of(later, owner, admin).forEach(consumer);
            return null;
        }).when(accounts).listAllAccounts(any());

        for (VersionedConfigAdmin config : new VersionedConfigAdmin[]{
                config("later", "later", "localhost:8080", "v1"),
                config("later", "localhost:8080", null, "v1")}) {
            assertEquals(400, assertThrows(ApiException.class, () -> store.createProject("later", "later", config))
                    .getStatus().getStatusCode());
        }
        store.createProject("later", "later", config("later", "later", "roadmap.localhost:8080", "v1"));
        assertThrows(ApiException.class, () -> store.updateConfig("later", Optional.empty(), config("later", "later", "localhost:8080", "v2"), false));
        assertResolves(null, "localhost:8080");

        store.createProject("owner", "owner", config("owner", "owner", "localhost:8080", "v1"));
        assertResolves("owner", "localhost:8080");
        store.deleteProject("owner");
        when(admin.getEmailVerified()).thenReturn(false);
        assertThrows(ApiException.class, () -> store.createProject("super", "admin", config("admin", "admin", "localhost:8080", "v1")));
        when(admin.getEmailVerified()).thenReturn(true);
        store.createProject("super", "admin", config("admin", "admin", "localhost:8080", "v1"));
        store.deleteProject("admin");

        // Changed on behalf of the account by a super admin, who then may switch back and forth
        store.updateConfig("later", Optional.empty(), config("later", "later", "localhost:8080", "v2"), true);
        store.updateConfig("later", Optional.empty(), config("later", "later", null, "v3"), false);
        store.updateConfig("later", Optional.empty(), config("later", "later", "localhost:8080", "v4"), false);
        assertResolves("later", "localhost:8080");
    }

    @Test(timeout = 10_000L)
    public void testSelfHostDomainCannotShadowSlugOfAnotherAccount() throws Exception {
        setSelfHost();
        store.createProject("account", "victim", config("victim", "victim", null, "v1"));
        assertConflict(() -> store.createProject("other", "other", config("other", "other", "victim.localhost:8080", "v1")));
        store.createProject("other", "other", config("other", "other", null, "v1"));
        assertConflict(() -> store.updateConfig("other", Optional.empty(), config("other", "other", "victim.localhost:8080", "v2"), false));
        assertResolves("victim", "victim.localhost:8080");
        store.updateConfig("victim", Optional.empty(), config("victim", "victim", "victim.localhost:8080", "v2"), false);
        assertResolves("victim", "victim.localhost:8080");
    }

    @Test(timeout = 10_000L)
    public void testSelfHostSlugCannotBeShadowedInAdvance() throws Exception {
        setSelfHost();
        store.createProject("other", "other", config("other", "other", "support.localhost:8080", "v1"));
        assertConflict(() -> store.createProject("account", "first", config("first", "support", null, "v1")));
        store.createProject("account", "first", config("first", "first", null, "v1"));
        for (boolean isSuperAdmin : new boolean[]{false, true}) {
            assertConflict(() -> store.updateConfig("first", Optional.empty(), config("first", "support", null, "v2"), isSuperAdmin));
        }
        assertResolves("first", "first");

        // Same account, and same project
        store.createProject("other", "third", config("third", "support", null, "v1"));
        store.updateConfig("first", Optional.empty(), config("first", "bar", "bar.localhost:8080", "v2"), false);
        assertResolves("first", "bar.localhost:8080");
        // Swaps its slug for the counterpart of the domain it is letting go of
        store.updateConfig("first", Optional.empty(), config("first", "first", "first.localhost:8080", "v3"), false);
        store.updateConfig("first", Optional.empty(), config("first", "bar", null, "v4"), false);
        assertResolves("first", "bar.localhost:8080");
    }

    @Test(timeout = 10_000L)
    public void testSelfHostConcurrentClaimsDoNotShadow() throws Exception {
        setSelfHost();
        beforeNextTransaction(() -> store.createProject("other", "other", config("other", "other", "support.localhost:8080", "v1")));
        assertConflict(() -> store.createProject("account", "first", config("first", "support", null, "v1")));
        assertResolves("other", "support.localhost:8080");

        store.createProject("account", "first", config("first", "first", null, "v1"));
        beforeNextTransaction(() -> store.updateConfig("first", Optional.empty(), config("first", "victim", null, "v2"), false));
        assertConflict(() -> store.updateConfig("other", Optional.empty(), config("other", "other", "victim.localhost:8080", "v2"), false));
        assertResolves("first", "victim.localhost:8080");
    }

    /** Runs another change after the store has checked its preconditions, but before it writes */
    private void beforeNextTransaction(Runnable change) throws Exception {
        java.lang.reflect.Field storeDynamo = DynamoProjectStore.class.getDeclaredField("dynamo");
        storeDynamo.setAccessible(true);
        AmazonDynamoDB dynamo = (AmazonDynamoDB) storeDynamo.get(store);
        AmazonDynamoDB intercepted = mock(AmazonDynamoDB.class);
        doAnswer(invocation -> {
            storeDynamo.set(store, dynamo);
            change.run();
            return dynamo.transactWriteItems(invocation.<TransactWriteItemsRequest>getArgument(0));
        }).when(intercepted).transactWriteItems(any());
        storeDynamo.set(store, intercepted);
    }

    @Test(timeout = 10_000L)
    public void testSelfHostTeammateCannotMoveProjectOntoOwnDomain() throws Exception {
        setSelfHost();
        AccountStore.Account owner = account("owner", "owner@example.com", 1);
        AccountStore.Account teammate = account("teammate", "teammate@example.com", 2);
        doAnswer(invocation -> {
            java.util.function.Consumer<AccountStore.Account> consumer = invocation.getArgument(0);
            ImmutableSet.of(teammate, owner).forEach(consumer);
            return null;
        }).when(accounts).listAllAccounts(any());
        store.createProject("owner", "shared", config("shared", "shared", "roadmap.example.com", "v1"));
        store.createProject("owner", "private", config("private", "private", null, "v1"));

        assertEquals(400, assertThrows(ApiException.class, () -> store.updateConfig("shared", Optional.empty(),
                config("shared", "shared", "localhost:8080", "v2"), false, Optional.of("teammate"))).getStatus().getStatusCode());
        assertConflict(() -> store.updateConfig("shared", Optional.empty(),
                config("shared", "shared", "private.localhost:8080", "v2"), false, Optional.of("teammate")));
        store.updateConfig("shared", Optional.empty(),
                config("shared", "shared", "shared.localhost:8080", "v2"), false, Optional.of("teammate"));

        store.updateConfig("shared", Optional.empty(),
                config("shared", "shared", "localhost:8080", "v3"), false, Optional.of("owner"));
        assertResolves("shared", "localhost:8080");
        // Unrelated changes by the teammate keep working
        store.updateConfig("shared", Optional.empty(),
                config("shared", "renamed", "localhost:8080", "v4"), false, Optional.of("teammate"));
        assertResolves("shared", "localhost:8080");
    }

    private AccountStore.Account account(String accountId, String email, long createdEpochSec) {
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getAccountId()).thenReturn(accountId);
        when(account.getEmail()).thenReturn(email);
        when(account.getCreated()).thenReturn(Instant.ofEpochSecond(createdEpochSec));
        when(accounts.getAccount(accountId, false)).thenReturn(Optional.of(account));
        return account;
    }

    private void setSelfHost() throws Exception {
        java.lang.reflect.Field storeEnv = DynamoProjectStore.class.getDeclaredField("env");
        storeEnv.setAccessible(true);
        storeEnv.set(store, ServiceInjector.Environment.PRODUCTION_SELF_HOST);
        java.lang.reflect.Field sanitizerEnv = Sanitizer.class.getDeclaredField("env");
        sanitizerEnv.setAccessible(true);
        sanitizerEnv.set(sanitizer, ServiceInjector.Environment.PRODUCTION_SELF_HOST);
    }

    private static VersionedConfigAdmin config(String projectId, String slug, String domain, String version) {
        VersionedConfigAdmin config = ModelUtil.createEmptyConfig(projectId);
        return config.toBuilder().version(version).config(config.getConfig().toBuilder()
                .slug(slug).domain(domain).build()).build();
    }

    private void assertResolves(String projectId, String slug) {
        for (boolean useCache : new boolean[]{true, false, true}) {
            assertEquals(Optional.ofNullable(projectId), store.getProjectBySlug(slug, useCache).map(Project::getProjectId));
        }
    }

    private static void assertConflict(org.junit.function.ThrowingRunnable runnable) {
        assertStatus(409, runnable);
    }

    private static void assertStatus(int status, org.junit.function.ThrowingRunnable runnable) {
        assertEquals(status, assertThrows(ApiException.class, runnable).getStatus().getStatusCode());
    }

    private ProjectStore.SlugModel getSlugRow(String slug) {
        TableSchema<ProjectStore.SlugModel> schema = singleTable.parseTableSchema(ProjectStore.SlugModel.class);
        return schema.fromItem(schema.table().getItem(schema.primaryKey(java.util.Map.of("slug", slug))));
    }

    private void setSlugClaimed(String slug, Long claimedEpochSec) {
        TableSchema<ProjectStore.SlugModel> schema = singleTable.parseTableSchema(ProjectStore.SlugModel.class);
        schema.table().putItem(schema.toItem(getSlugRow(slug).toBuilder().claimedEpochSec(claimedEpochSec).build()));
    }

    /**
     * Shifts the release into the past and refreshes the cache
     */
    private void ageSlugRow(String slug, Duration age) {
        TableSchema<ProjectStore.SlugModel> schema = singleTable.parseTableSchema(ProjectStore.SlugModel.class);
        ProjectStore.SlugModel row = getSlugRow(slug);
        schema.table().putItem(schema.toItem(row.toBuilder()
                .ttlInEpochSec(row.getTtlInEpochSec() - age.toSeconds())
                .resolveUntilEpochSec(row.getResolveUntilEpochSec() - age.toSeconds())
                .build()));
        store.getProjectBySlug(slug, false);
    }

    @Singleton
    static class DnsStubSanitizer extends Sanitizer {
        volatile ImmutableSet<String> txtRecords = ImmutableSet.of();

        @Override
        public void domain(String domain, boolean isSuperAdmin) {
            // Avoid DNS lookup
        }

        @Override
        protected ImmutableSet<String> lookupTxtRecords(String name) {
            return "_clearflask.feedback.example.com".equals(name) ? txtRecords : ImmutableSet.of();
        }
    }
}
