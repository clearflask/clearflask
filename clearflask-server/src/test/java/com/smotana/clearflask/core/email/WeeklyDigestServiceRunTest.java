// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.email;

import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.ControllableSleepingStopwatch;
import com.google.common.util.concurrent.GuavaRateLimiters;
import com.google.inject.Inject;
import com.smotana.clearflask.api.model.AccountSearchSuperAdmin;
import com.smotana.clearflask.api.model.Category;
import com.smotana.clearflask.api.model.IdeaSearchAdmin;
import com.smotana.clearflask.api.model.SubscriptionStatus;
import com.smotana.clearflask.billing.PlanVerifyStore;
import com.smotana.clearflask.core.email.WeeklyDigestService.WeeklyDigestWork;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.core.push.NotificationService.Digest;
import com.smotana.clearflask.core.push.NotificationService.DigestItem;
import com.smotana.clearflask.core.push.NotificationService.DigestProject;
import com.smotana.clearflask.core.push.NotificationService.DigestSection;
import com.smotana.clearflask.store.AccountStore;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.store.AccountStore.SearchAccountsResponse;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.NotificationStore;
import com.smotana.clearflask.store.NotificationStore.NotificationListResponse;
import com.smotana.clearflask.store.NotificationStore.NotificationModel;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.SearchUsersResponse;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.impl.DynamoTokenVerifyStore;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.web.Application;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.*;

public class WeeklyDigestServiceRunTest extends AbstractTest {

    @Inject
    private WeeklyDigestService service;
    @Inject
    private Application.Config configApp;
    @Inject
    private SingleTable singleTable;
    @Inject
    private AccountStore accountStore;
    @Inject
    private IdeaStore ideaStore;
    @Inject
    private UserStore userStore;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private NotificationStore notificationStore;
    @Inject
    private NotificationService notificationService;
    @Inject
    private PlanVerifyStore planVerifyStore;

    private Instant start;
    private Instant duringWeek;
    private Instant afterWeek;

    @Override
    protected void configure() {
        super.configure();

        bindMock(AccountStore.class);
        bindMock(IdeaStore.class);
        bindMock(UserStore.class);
        bindMock(ProjectStore.class);
        bindMock(NotificationStore.class);
        bindMock(NotificationService.class);
        bindMock(PlanVerifyStore.class);

        ControllableSleepingStopwatch controllableSleepingStopwatch = new ControllableSleepingStopwatch();
        install(GuavaRateLimiters.testModule(controllableSleepingStopwatch));
        bind(ControllableSleepingStopwatch.class).toInstance(controllableSleepingStopwatch);

        install(WeeklyDigestService.module());
        install(DynamoTokenVerifyStore.module());
        install(InMemoryDynamoDbProvider.module());
        install(SingleTableProvider.module());
    }

    @Before
    public void setupStores() {
        ZonedDateTime now = ZonedDateTime.now(ZoneId.of(configApp.zoneId()));
        start = WeeklyDigestService.getDigestStart(now);
        duringWeek = start.plusSeconds(3600);
        afterWeek = WeeklyDigestService.getDigestEnd(now).plusSeconds(60);

        when(planVerifyStore.verifyAccountAllowedDigest(any(), any())).thenReturn(true);
        UserModel admin = mock(UserModel.class);
        when(admin.getUserId()).thenReturn("adminUser");
        when(userStore.accountCreateOrGet(any(), any())).thenReturn(admin);
        when(ideaStore.searchIdeas(any(), any(IdeaSearchAdmin.class), anyBoolean(), any()))
                .thenReturn(new IdeaStore.SearchResponse(ImmutableList.of("idea"), Optional.empty(), 1L, true));
        when(ideaStore.getIdeas(any(), any())).thenAnswer(call -> call.<ImmutableCollection<String>>getArgument(1).stream()
                .collect(ImmutableMap.toImmutableMap(id -> id, this::idea)));
        when(notificationStore.notificationList(any(), any(), any()))
                .thenReturn(new NotificationListResponse(ImmutableList.of(), Optional.empty()));
        when(userStore.getUsers(any(), any())).thenReturn(ImmutableMap.of());
        when(userStore.searchUsers(any(), any(), anyBoolean(), any(), any()))
                .thenReturn(new SearchUsersResponse(ImmutableList.of(), Optional.empty(), 0L, false));
    }

    @Test(timeout = 10_000L)
    public void repeatedRunSkipsAccountsAlreadySent() throws Exception {
        project("projectA", "a");
        project("projectB", "b");
        Account a = account("a", SubscriptionStatus.ACTIVE, ImmutableSet.of("projectA"), ImmutableSet.of());
        Account b = account("b", SubscriptionStatus.ACTIVE, ImmutableSet.of("projectB"), ImmutableSet.of());
        when(accountStore.searchAccounts(any(), anyBoolean(), any(), any()))
                .thenReturn(new SearchAccountsResponse(ImmutableList.of(a), Optional.of("page2")))
                .thenThrow(new RuntimeException("test"))
                .thenReturn(new SearchAccountsResponse(ImmutableList.of(a, b), Optional.empty()));

        assertThrows(RuntimeException.class, () -> service.processAll());
        service.processAll();
        service.processAll();

        verify(notificationService, times(1)).onDigest(eq(a), any());
        verify(notificationService, times(1)).onDigest(eq(b), any());
        assertEquals(Optional.of(WeeklyDigestService.Status.COMPLETE), service.checkLock(Instant.now()).map(WeeklyDigestWork::getStatus));
    }

    @Test(timeout = 10_000L)
    public void stoppingLeavesRemainingAccountsForNextRun() throws Exception {
        project("projectA", "a");
        project("projectB", "b");
        Account a = account("a", SubscriptionStatus.ACTIVE, ImmutableSet.of("projectA"), ImmutableSet.of());
        Account b = account("b", SubscriptionStatus.ACTIVE, ImmutableSet.of("projectB"), ImmutableSet.of());
        accounts(a, b);
        doAnswer(call -> {
            service.serviceStop();
            return null;
        }).when(notificationService).onDigest(any(), any());

        service.processAll();

        verify(notificationService, times(1)).onDigest(any(), any());
        assertEquals(Optional.empty(), service.checkLock(Instant.now()));
    }

    @Test(timeout = 10_000L)
    public void takesOverExpiredRunOnly() throws Exception {
        project("projectA", "a");
        accounts(account("a", SubscriptionStatus.ACTIVE, ImmutableSet.of("projectA"), ImmutableSet.of()));

        putWork(WeeklyDigestService.Status.PROCESSING, Instant.now().plusSeconds(600));
        service.processAll();
        putWork(WeeklyDigestService.Status.COMPLETE, Instant.now().minusSeconds(600));
        service.processAll();
        verify(notificationService, never()).onDigest(any(), any());

        putWork(WeeklyDigestService.Status.PROCESSING, Instant.now().minusSeconds(600));
        service.processAll();
        verify(notificationService, times(1)).onDigest(any(), any());
    }

    @Test(timeout = 10_000L)
    public void receiversMayUseTheProject() throws Exception {
        account("paying", SubscriptionStatus.ACTIVE, ImmutableSet.of(), ImmutableSet.of());
        account("blocked", SubscriptionStatus.BLOCKED, ImmutableSet.of(), ImmutableSet.of());
        project("paidProject", "paying");
        project("blockedProject", "blocked");
        project("own", "self");
        ImmutableSet<String> external = ImmutableSet.of("paidProject", "blockedProject", "deletedProject");
        Account cancelled = account("cancelled", SubscriptionStatus.ACTIVENORENEWAL, ImmutableSet.of("own"), ImmutableSet.of());
        Account retrying = account("retrying", SubscriptionStatus.ACTIVEPAYMENTRETRY, ImmutableSet.of("own"), ImmutableSet.of());
        Account teammate = account("teammate", SubscriptionStatus.NOPAYMENTMETHOD, ImmutableSet.of("own"), external);
        Account lapsed = account("lapsed", SubscriptionStatus.BLOCKED, ImmutableSet.of("own"), ImmutableSet.of("blockedProject"));
        accounts(cancelled, retrying, teammate, lapsed);

        service.processAll();

        assertEquals(ImmutableList.of("own"), projectNames(digest(cancelled)));
        assertEquals(ImmutableList.of("own"), projectNames(digest(retrying)));
        assertEquals(ImmutableList.of("paidProject"), projectNames(digest(teammate)));
        verify(notificationService, never()).onDigest(eq(lapsed), any());
    }

    @Test(timeout = 10_000L)
    public void readsPastNewerEntriesAndShowsTotals() throws Exception {
        project("project", "a");
        Account a = account("a", SubscriptionStatus.ACTIVE, ImmutableSet.of("project"), ImmutableSet.of());
        accounts(a);
        // First page is from after the week, second and third are from the week, fourth goes past its start
        when(userStore.searchUsers(any(), any(), anyBoolean(), any(), any())).thenAnswer(call -> {
            int page = call.<Optional<String>>getArgument(3).map(Integer::parseInt).orElse(0);
            return new SearchUsersResponse(IntStream.range(0, 20).mapToObj(i -> page + "-" + i).collect(ImmutableList.toImmutableList()),
                    Optional.of(String.valueOf(page + 1)), 20L, true);
        });
        when(userStore.getUsers(any(), any())).thenAnswer(call -> call.<ImmutableCollection<String>>getArgument(1).stream()
                .collect(ImmutableMap.toImmutableMap(id -> id, id -> {
                    UserModel user = mock(UserModel.class);
                    when(user.getUserId()).thenReturn(id);
                    when(user.getNameOrEmailOrId()).thenReturn(id);
                    when(user.getCreated()).thenReturn(pageTime(Character.getNumericValue(id.charAt(0))));
                    return user;
                })));
        when(notificationStore.notificationList(any(), any(), any())).thenAnswer(call -> {
            int page = call.<Optional<String>>getArgument(2).map(Integer::parseInt).orElse(0);
            return new NotificationListResponse(ImmutableList.of(notification("notification" + page, pageTime(page))),
                    page == 3 ? Optional.empty() : Optional.of(String.valueOf(page + 1)));
        });
        when(ideaStore.searchIdeas(any(), any(IdeaSearchAdmin.class), anyBoolean(), any())).thenAnswer(call -> {
            int page = call.<Optional<String>>getArgument(3).map(Integer::parseInt).orElse(0);
            return new IdeaStore.SearchResponse(IntStream.range(0, 20).mapToObj(i -> "idea" + page + "-" + i).collect(ImmutableList.toImmutableList()),
                    page == 3 ? Optional.empty() : Optional.of(String.valueOf(page + 1)), 20L, true);
        });

        service.processAll();

        ImmutableList<DigestSection> sections = digest(a).getProjects().get(0).getSections();
        assertEquals(ImmutableList.of("Missed notifications", "New posts (25 of 80)", "New users (25 of 40)"),
                sections.stream().map(DigestSection::getSectionName).collect(ImmutableList.toImmutableList()));
        assertEquals(ImmutableList.of("notification1", "notification2"),
                sections.get(0).getItems().stream().map(DigestItem::getText).collect(ImmutableList.toImmutableList()));
        assertEquals(25, sections.get(1).getItems().size());
        assertEquals("1-0", sections.get(2).getItems().get(0).getText());
        assertEquals("https://portal.example/user/1-0", sections.get(2).getItems().get(0).getLink());
        // Paging stops early which would leave scrolls open
        verify(userStore, never()).searchUsers(any(), any(), eq(true), any(), any());
        verify(ideaStore, never()).searchIdeas(any(), any(IdeaSearchAdmin.class), eq(true), any());
    }

    @Test(timeout = 10_000L)
    public void findsNotificationsInAnyOrder() throws Exception {
        project("project", "a");
        Account a = account("a", SubscriptionStatus.ACTIVE, ImmutableSet.of("project"), ImmutableSet.of());
        accounts(a);
        ImmutableList<NotificationModel> notifications = ImmutableList.of(
                notification("old", start.minusSeconds(60)),
                notification("first", duringWeek),
                notification("new", afterWeek),
                notification("last", duringWeek.plusSeconds(120)),
                notification("older", start.minusSeconds(120)),
                notification("middle", duringWeek.plusSeconds(60)));
        when(notificationStore.notificationList(any(), any(), any())).thenAnswer(call -> {
            int page = call.<Optional<String>>getArgument(2).map(Integer::parseInt).orElse(0);
            return new NotificationListResponse(ImmutableList.of(notifications.get(page)),
                    page == 5 ? Optional.empty() : Optional.of(String.valueOf(page + 1)));
        });

        service.processAll();

        DigestSection section = digest(a).getProjects().get(0).getSections().get(0);
        assertEquals("Missed notifications", section.getSectionName());
        assertEquals(ImmutableList.of("last", "middle", "first"),
                section.getItems().stream().map(DigestItem::getText).collect(ImmutableList.toImmutableList()));
    }

    @Test(timeout = 10_000L)
    public void showsThatNotAllNotificationsWereRead() throws Exception {
        project("project", "a");
        Account a = account("a", SubscriptionStatus.ACTIVE, ImmutableSet.of("project"), ImmutableSet.of());
        accounts(a);
        NotificationModel old = notification("old", start.minusSeconds(60));
        NotificationModel missed = notification("missed", duringWeek);
        when(notificationStore.notificationList(any(), any(), any())).thenAnswer(call -> new NotificationListResponse(
                ImmutableList.of(call.<Optional<String>>getArgument(2).isEmpty() ? missed : old), Optional.of("next")));

        service.processAll();

        assertEquals("Missed notifications (1+)", digest(a).getProjects().get(0).getSections().get(0).getSectionName());
    }

    @Test(timeout = 10_000L)
    public void listsPostsOfAllCategoriesUsersPostIn() throws Exception {
        project("project", "a", category("feedback-1", "Feedback", true), category("bugs", "Bugs", true), category("roadmap-1", "Roadmap", false));
        project("project2", "a", category("feedback-1", "Ideas", true), category("feedback-2", "Mobile", true));
        Account a = account("a", SubscriptionStatus.ACTIVE, ImmutableSet.of("project", "project2"), ImmutableSet.of());
        accounts(a);
        when(ideaStore.searchIdeas(any(), any(IdeaSearchAdmin.class), anyBoolean(), any())).thenAnswer(call -> new IdeaStore.SearchResponse(
                ImmutableList.copyOf(call.<IdeaSearchAdmin>getArgument(1).getFilterCategoryIds()), Optional.empty(), 1L, true));

        service.processAll();

        assertEquals(ImmutableList.of("New feedback", "New in Bugs"), digest(a).getProjects().get(0).getSections().stream()
                .map(DigestSection::getSectionName).collect(ImmutableList.toImmutableList()));
        assertEquals(ImmutableList.of("New in Ideas", "New in Mobile"), digest(a).getProjects().get(1).getSections().stream()
                .map(DigestSection::getSectionName).collect(ImmutableList.toImmutableList()));
    }

    private Instant pageTime(int page) {
        return page == 0 ? afterWeek : page <= 2 ? duringWeek : start.minusSeconds(60);
    }

    private static NotificationModel notification(String description, Instant created) {
        NotificationModel notification = mock(NotificationModel.class);
        when(notification.getCreated()).thenReturn(created);
        when(notification.getDescription()).thenReturn(description);
        when(notification.getLinkPath()).thenReturn("/account");
        return notification;
    }

    private IdeaModel idea(String id) {
        IdeaModel idea = mock(IdeaModel.class);
        when(idea.getIdeaId()).thenReturn(id);
        when(idea.getTitle()).thenReturn(id);
        when(idea.getCreated()).thenReturn(duringWeek);
        return idea;
    }

    private static Category category(String id, String name, boolean userCreatable) {
        Category category = mock(Category.class);
        when(category.getCategoryId()).thenReturn(id);
        when(category.getName()).thenReturn(name);
        when(category.getUserCreatable()).thenReturn(userCreatable);
        return category;
    }

    private void project(String projectId, String ownerAccountId, Category... categories) {
        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        when(project.getProjectId()).thenReturn(projectId);
        when(project.getAccountId()).thenReturn(ownerAccountId);
        when(project.getName()).thenReturn(projectId);
        when(project.getLink()).thenReturn("https://portal.example");
        when(project.getVersionedConfigAdmin().getConfig().getContent().getCategories()).thenReturn(ImmutableList.copyOf(categories));
        when(projectStore.getProject(eq(projectId), anyBoolean())).thenReturn(Optional.of(project));
    }

    private Account account(String accountId, SubscriptionStatus status, ImmutableSet<String> projectIds, ImmutableSet<String> externalProjectIds) {
        Account account = mock(Account.class);
        when(account.getAccountId()).thenReturn(accountId);
        when(account.getStatus()).thenReturn(status);
        when(account.getProjectIds()).thenReturn(projectIds);
        when(account.getExternalProjectIds()).thenReturn(externalProjectIds);
        when(accountStore.getAccount(eq(accountId), anyBoolean())).thenReturn(Optional.of(account));
        return account;
    }

    /** Applies the status filter like MySQL does */
    private void accounts(Account... accounts) {
        when(accountStore.searchAccounts(any(), anyBoolean(), any(), any())).thenAnswer(call -> {
            var statuses = call.<AccountSearchSuperAdmin>getArgument(0).getFilterStatus();
            return new SearchAccountsResponse(ImmutableList.copyOf(accounts).stream()
                    .filter(account -> statuses == null || statuses.isEmpty() || statuses.contains(account.getStatus()))
                    .collect(ImmutableList.toImmutableList()), Optional.empty());
        });
    }

    private void putWork(WeeklyDigestService.Status status, Instant expiry) {
        TableSchema<WeeklyDigestWork> schema = singleTable.parseTableSchema(WeeklyDigestWork.class);
        schema.table().putItem(schema.toItem(new WeeklyDigestWork(start, status, expiry.getEpochSecond())));
    }

    private Digest digest(Account account) {
        ArgumentCaptor<Digest> digest = ArgumentCaptor.forClass(Digest.class);
        verify(notificationService).onDigest(eq(account), digest.capture());
        return digest.getValue();
    }

    private static ImmutableList<String> projectNames(Digest digest) {
        return digest.getProjects().stream().map(DigestProject::getName).collect(ImmutableList.toImmutableList());
    }
}
