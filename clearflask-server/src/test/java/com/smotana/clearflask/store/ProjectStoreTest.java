// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.Onboarding;
import com.smotana.clearflask.api.model.Users;
import com.smotana.clearflask.api.model.VersionedConfig;
import com.smotana.clearflask.api.model.VersionedConfigAdmin;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.ProjectStore.SearchEngine;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.impl.DynamoProjectStore;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.*;
import com.smotana.clearflask.web.security.Sanitizer;
import io.dataspray.singletable.SingleTable;
import lombok.extern.slf4j.Slf4j;
import org.junit.Test;

import java.time.Instant;
import java.util.Optional;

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
                IntercomUtil.module(),
                ChatwootUtil.module()
        ).with(new AbstractModule() {
            @Override
            protected void configure() {
                install(ConfigSystem.overrideModule(DynamoProjectStore.Config.class, om -> {
                    om.override(om.id().enableConfigCacheRead()).withValue(true);
                    om.override(om.id().enableSlugCacheRead()).withValue(true);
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
    public void testInvitations() throws Exception {
        String projectId = "projectId";
        Project project = store.createProject(IdUtil.randomId(), projectId, ModelUtil.createEmptyConfig(projectId));

        ProjectStore.InvitationModel invitation = store.createInvitation(projectId, "sandy@example.com", "Johnny");
        ProjectStore.InvitationModel invitationExpected = new ProjectStore.InvitationModel(
                invitation.getInvitationId(),
                projectId,
                "sandy@example.com",
                "Johnny",
                project.getVersionedConfigAdmin().getConfig().getName(),
                null,
                invitation.getTtlInEpochSec());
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
    public void testSubdomainOwnerTakesPrecedenceOverFullHostname() throws Exception {
        VersionedConfigAdmin attacker = ModelUtil.createEmptyConfig("attacker");
        attacker = attacker.toBuilder().config(attacker.getConfig().toBuilder()
                .slug("victim.localhost:8080").build()).build();
        store.createProject(IdUtil.randomId(), "attacker", attacker);
        assertEquals(Optional.of("attacker"), store.getProjectBySlug("victim.localhost:8080", true).map(Project::getProjectId));

        VersionedConfigAdmin victim = ModelUtil.createEmptyConfig("victim");
        victim = victim.toBuilder().config(victim.getConfig().toBuilder().slug("victim").build()).build();
        store.createProject(IdUtil.randomId(), "victim", victim);

        for (boolean useCache : new boolean[]{false, true, true}) {
            assertEquals(Optional.of("victim"), store.getProjectBySlug("victim.localhost:8080", useCache).map(Project::getProjectId));
            assertEquals(Optional.of("victim"), store.getProjectBySlug("victim", useCache).map(Project::getProjectId));
            assertEquals(Optional.empty(), store.getProjectBySlug("other.localhost:8080", useCache).map(Project::getProjectId));
        }
    }
}
