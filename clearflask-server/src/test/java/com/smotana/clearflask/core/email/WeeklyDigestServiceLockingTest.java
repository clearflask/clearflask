package com.smotana.clearflask.core.email;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.ControllableSleepingStopwatch;
import com.google.common.util.concurrent.GuavaRateLimiters;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.util.Modules;
import com.smotana.clearflask.api.model.IdeaSearchAdmin;
import com.smotana.clearflask.billing.PlanVerifyStore;
import com.smotana.clearflask.core.email.WeeklyDigestService.WeeklyDigestWork;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.*;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.impl.DynamoTokenVerifyStore;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.web.Application;
import org.junit.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Optional;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class WeeklyDigestServiceLockingTest extends AbstractTest {

    @Inject
    private WeeklyDigestService weeklyDigestService;
    @Inject
    private Application.Config configApp;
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

        install(Modules.override(
                WeeklyDigestService.module(),
                DynamoTokenVerifyStore.module(),
                InMemoryDynamoDbProvider.module(),
                SingleTableProvider.module()
        ).with(new AbstractModule() {
            @Override
            protected void configure() {
            }
        }));
    }

    @Test(timeout = 10_000L)
    public void test() throws Exception {
        // No lock set
        Instant now = Instant.now();
        assertEquals(Optional.empty(), weeklyDigestService.checkLock(now));

        // Lock it successfully
        assertTrue(weeklyDigestService.lock(now));
        assertEquals(Optional.of(WeeklyDigestService.Status.PROCESSING), weeklyDigestService.checkLock(now)
                .map(WeeklyDigestWork::getStatus));

        // Lock it again, should fail
        assertFalse(weeklyDigestService.lock(now));
        assertEquals(Optional.of(WeeklyDigestService.Status.PROCESSING), weeklyDigestService.checkLock(now)
                .map(WeeklyDigestWork::getStatus));

        // Complete it
        weeklyDigestService.complete(now);
        assertEquals(Optional.of(WeeklyDigestService.Status.COMPLETE), weeklyDigestService.checkLock(now)
                .map(WeeklyDigestWork::getStatus));
    }

    @Test(timeout = 10_000L)
    public void failedRunIsRetriedIfNothingWasSent() throws Exception {
        when(accountStore.searchAccounts(any(), anyBoolean(), any(), any())).thenThrow(new RuntimeException("test"));
        assertThrows(RuntimeException.class, () -> weeklyDigestService.processAll());
        assertEquals(Optional.empty(), weeklyDigestService.checkLock(Instant.now()));
    }

    @Test(timeout = 10_000L)
    public void failedRunIsNotRepeatedIfSomeWereSent() throws Exception {
        AccountStore.Account account = mock(AccountStore.Account.class);
        when(account.getProjectIds()).thenReturn(ImmutableSet.of("project"));
        when(account.getExternalProjectIds()).thenReturn(ImmutableSet.of());
        when(planVerifyStore.verifyAccountAllowedDigest(any(), any())).thenReturn(true);
        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        when(project.getVersionedConfigAdmin().getConfig().getContent().getCategories()).thenReturn(ImmutableList.of());
        when(project.getVersionedConfigAdmin().getConfig().getSlug()).thenReturn("slug");
        when(projectStore.getProject(any(), anyBoolean())).thenReturn(Optional.of(project));
        when(userStore.accountCreateOrGet(any(), any())).thenReturn(mock(UserStore.UserModel.class, RETURNS_DEEP_STUBS));
        IdeaStore.IdeaModel idea = mock(IdeaStore.IdeaModel.class);
        when(idea.getTitle()).thenReturn("title");
        when(idea.getCreated()).thenReturn(WeeklyDigestService.getDigestEnd(
                ZonedDateTime.now(ZoneId.of(configApp.zoneId()))).minusSeconds(60));
        when(ideaStore.searchIdeas(any(), any(IdeaSearchAdmin.class), anyBoolean(), any()))
                .thenReturn(new IdeaStore.SearchResponse(ImmutableList.of("idea"), Optional.empty(), 1L, false));
        when(ideaStore.getIdeas(any(), any())).thenReturn(ImmutableMap.of("idea", idea));
        when(notificationStore.notificationList(any(), any(), any()))
                .thenReturn(new NotificationStore.NotificationListResponse(ImmutableList.of(), Optional.empty()));
        when(userStore.searchUsers(any(), any(), anyBoolean(), any(), any()))
                .thenReturn(new UserStore.SearchUsersResponse(ImmutableList.of(), Optional.empty(), 0L, false));
        when(userStore.getUsers(any(), any())).thenReturn(ImmutableMap.of());

        when(accountStore.searchAccounts(any(), anyBoolean(), any(), any()))
                .thenReturn(new AccountStore.SearchAccountsResponse(ImmutableList.of(account), Optional.of("page2")))
                .thenThrow(new RuntimeException("test"));
        assertThrows(RuntimeException.class, () -> weeklyDigestService.processAll());
        weeklyDigestService.processAll();
        verify(notificationService, times(1)).onDigest(any(), any());
        assertEquals(Optional.of(WeeklyDigestService.Status.COMPLETE), weeklyDigestService.checkLock(Instant.now())
                .map(WeeklyDigestWork::getStatus));
    }
}
