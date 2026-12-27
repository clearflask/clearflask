package com.smotana.clearflask.core.email;

import com.amazonaws.services.dynamodbv2.document.spec.GetItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.PutItemSpec;
import com.amazonaws.services.dynamodbv2.model.ConditionalCheckFailedException;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Lists;
import com.google.common.util.concurrent.*;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.billing.CommonPlanVerifyStore;
import com.smotana.clearflask.billing.PlanVerifyStore;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.core.push.NotificationService.Digest;
import com.smotana.clearflask.core.push.NotificationService.DigestItem;
import com.smotana.clearflask.core.push.NotificationService.DigestProject;
import com.smotana.clearflask.core.push.NotificationService.DigestSection;
import com.smotana.clearflask.core.push.NotificationServiceImpl;
import com.smotana.clearflask.store.*;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.store.AccountStore.SearchAccountsResponse;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.NotificationStore.NotificationModel;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.EmbeddedDynamoDbProvider;
import com.smotana.clearflask.store.elastic.DefaultElasticSearchProvider;
import com.smotana.clearflask.util.Extern;
import com.smotana.clearflask.web.Application;
import io.dataspray.singletable.DynamoTable;
import io.dataspray.singletable.Expression;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import lombok.*;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static com.smotana.clearflask.store.UserStore.UserModel;
import static io.dataspray.singletable.TableType.Primary;

@Slf4j
@Singleton
public class WeeklyDigestService extends ManagedService {

    /** Items listed in each section, the total is shown if there are more */
    private static final int SECTION_MAX_ITEMS = 25;
    /** Pages read to fill a section and count its total */
    private static final int SECTION_MAX_PAGES = 40;
    private static final Duration LOCK_EXPIRY = Duration.ofHours(3);
    private static final String FEEDBACK_CATEGORY_ID_PREFIX = "feedback-";

    public interface Config {

        @DefaultValue("true")
        boolean enabled();

        /**
         * Will try to send emails on Monday at this time
         */
        @DefaultValue("9")
        int sendAtTime();

        /**
         * Will add jitter to the sendAtTime
         */
        @DefaultValue("300")
        int jitterSeconds();

        /**
         * Will try to send emails on Monday at this time
         */
        @DefaultValue("1")
        double rateLimiterPermitsPerSecond();
    }

    public enum Status {
        PROCESSING,
        COMPLETE,
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = {"weekStart"}, rangePrefix = "weeklyDigestWork")
    public static class WeeklyDigestWork {
        @NonNull
        Instant weekStart;

        @NonNull
        Status status;

        @NonNull
        long ttlInEpochSec;
    }

    /** Records that an account was sent the digest of a week, so that a run can be repeated after it was cut short */
    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = {"weekStart", "accountId"}, rangePrefix = "weeklyDigestSent")
    public static class WeeklyDigestSent {
        @NonNull
        Instant weekStart;

        @NonNull
        String accountId;

        @NonNull
        long ttlInEpochSec;
    }

    @Value
    @AllArgsConstructor
    private class DigestRun {
        ZonedDateTime now;
        Instant start;
        Instant end;
        RateLimiter rateLimiter = guavaRateLimiters.create(config.rateLimiterPermitsPerSecond(), 1, 1);
        LoadingCache<String, Optional<Project>> projectCache = CacheBuilder.newBuilder()
                .build(new CacheLoader<>() {
                    @Override
                    public Optional<Project> load(@NotNull String projectId) {
                        return projectStore.getProject(projectId, false);
                    }
                });

        LoadingCache<String, Boolean> isAccountActiveCache = CacheBuilder.newBuilder()
                .build(new CacheLoader<>() {
                    @Override
                    public Boolean load(@NotNull String accountId) {
                        return accountStore.getAccount(accountId, true)
                                .filter(WeeklyDigestService::isActive)
                                .isPresent();
                    }
                });

        public DigestRun() {
            this.now = now();
            this.start = getDigestStart(now);
            this.end = getDigestEnd(now);
        }

        public DigestRun(ZonedDateTime now) {
            this.now = now;
            this.start = getDigestStart(now);
            this.end = getDigestEnd(now);
        }

        public DigestRun(Instant start, Instant end) {
            this.now = now();
            this.start = getDigestStart(now);
            this.end = getDigestEnd(now);
        }
    }

    @Inject
    private Config config;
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
    private GuavaRateLimiters guavaRateLimiters;
    @Inject
    private PlanVerifyStore planVerifyStore;

    private TableSchema<WeeklyDigestWork> weeklyDigestWorkSchema;
    private TableSchema<WeeklyDigestSent> weeklyDigestSentSchema;
    private ListeningScheduledExecutorService executor;
    private volatile boolean isStopping = false;

    @Inject
    private void setup() {
        weeklyDigestWorkSchema = singleTable.parseTableSchema(WeeklyDigestWork.class);
        weeklyDigestSentSchema = singleTable.parseTableSchema(WeeklyDigestSent.class);
    }

    @Override
    protected ImmutableSet<Class> serviceDependencies() {
        return ImmutableSet.of(
                DefaultDynamoDbProvider.class,
                EmbeddedDynamoDbProvider.class,
                DefaultElasticSearchProvider.class,
                AccountStore.class,
                IdeaStore.class,
                UserStore.class,
                NotificationServiceImpl.class);
    }

    @Override
    protected void serviceStart() throws Exception {
        executor = MoreExecutors.listeningDecorator(Executors.newSingleThreadScheduledExecutor(new ThreadFactoryBuilder()
                .setNameFormat("WeeklyDigestService-worker-%d").build()));
        Duration nextRuntime = getNextRuntime(now(), config.sendAtTime(), config.jitterSeconds());
        log.info("Weekly digest next runtime {}", nextRuntime);
        executor.scheduleAtFixedRate(this::processAllSafely, nextRuntime, Duration.ofDays(1));
    }

    @Override
    protected void serviceStop() throws Exception {
        // Finish with the current account, the rest is left for the next run
        isStopping = true;
        executor.shutdown();
        if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
            executor.shutdownNow();
            executor.awaitTermination(30, TimeUnit.SECONDS);
        }
    }

    /** An exception would cancel all later runs */
    private void processAllSafely() {
        try {
            processAll();
        } catch (Exception ex) {
            log.error("Weekly digest: run failed", ex);
        }
    }

    @VisibleForTesting
    @Extern
    void processAll() {
        synchronized (this) {
            if (!config.enabled()) {
                return;
            }
            log.info("Starting weekly digest");

            // Prepare for this run
            DigestRun digestRun = new DigestRun();

            // Check if this run is already complete or already in progress
            if (!lock(digestRun)) {
                return;
            }

            // Iterate all accounts
            long countFailed = 0;
            long countSent = 0;
            long countSkipped = 0;
            try {
                Optional<String> cursorOpt = Optional.empty();
                do {
                    renewLock(digestRun);
                    // Not filtered by status, as teammates may use another account's project without a subscription of their own
                    SearchAccountsResponse searchAccountsResponse = accountStore.searchAccounts(AccountSearchSuperAdmin.builder()
                            // Pre-filtering by planid, will be checked again below
                            .filterPlanid(CommonPlanVerifyStore.PLANS_WITHOUT_WEEKLY_DIGEST.asList())
                            .invertPlanid(true)
                            .build(), true, cursorOpt, Optional.empty());
                    cursorOpt = searchAccountsResponse.getCursorOpt();
                    for (Account account : searchAccountsResponse.getAccounts()) {
                        if (isStopping) {
                            unlock(digestRun);
                            log.info("Weekly digest: shutting down, remaining accounts are left for the next run, {} sent {} skipped {} failed",
                                    countSent, countSkipped, countFailed);
                            return;
                        }
                        // Process each account individually
                        try {
                            boolean isSent = processAccount(digestRun, account, true);
                            if (isSent) {
                                countSent++;
                            } else {
                                countSkipped++;
                            }
                        } catch (Exception ex) {
                            countFailed++;
                            log.warn("Weekly digest: Failed to process account {} {}",
                                    account.getEmail(), account.getAccountId(), ex);
                        }
                    }
                } while (cursorOpt.isPresent());
            } catch (Exception ex) {
                log.error("Weekly digest: aborted, remaining accounts are left for the next run, {} sent {} skipped {} failed",
                        countSent, countSkipped, countFailed);
                // Accounts that already got one are skipped
                unlock(digestRun);
                throw ex;
            }

            // Signal completion
            complete(digestRun);
            log.info("Weekly digest: Complete, {} sent {} skipped {} failed",
                    countSent, countSkipped, countFailed);
        }
    }

    @Extern
    private boolean processAccount(String accountId) {
        return processAccount(
                new DigestRun(),
                accountStore.getAccount(accountId, true).orElseThrow(),
                false);
    }

    @Extern
    private boolean processAccountWithCustomRange(String accountId, String start, String end) {
        return processAccount(
                new DigestRun(Instant.parse(start), Instant.parse(end)),
                accountStore.getAccount(accountId, true).orElseThrow(),
                false);
    }

    @SneakyThrows
    private boolean processAccount(DigestRun digestRun, Account account, boolean oncePerWeek) {
        ImmutableList<DigestProject> projects = Stream.concat(
                        isActive(account) ? account.getProjectIds().stream() : Stream.empty(),
                        account.getExternalProjectIds().stream()
                                .filter(projectId -> digestRun.projectCache.getUnchecked(projectId)
                                        .filter(project -> digestRun.isAccountActiveCache.getUnchecked(project.getAccountId()))
                                        .isPresent()))
                .distinct()
                .filter(projectId -> planVerifyStore.verifyAccountAllowedDigest(account, projectId))
                .flatMap(projectId -> {
                    try {
                        return digestRun.projectCache.get(projectId).stream();
                    } catch (ExecutionException e) {
                        throw new RuntimeException(e);
                    }
                })
                .flatMap(project -> processAccountProject(digestRun, account, project).stream())
                .collect(ImmutableList.toImmutableList());
        if (projects.isEmpty()) {
            log.info("Weekly digest: skipping account {} {}",
                    account.getEmail(), account.getAccountId());
            return false;
        }
        if (oncePerWeek && !markSent(digestRun, account)) {
            log.info("Weekly digest: already sent this week to account {} {}",
                    account.getEmail(), account.getAccountId());
            return false;
        }
        String from = digestRun.getStart().atZone(ZoneId.of(configApp.zoneId()))
                .format(DateTimeFormatter.ofPattern("MMM d"));
        String to = digestRun.getEnd().atZone(ZoneId.of(configApp.zoneId()))
                .format(DateTimeFormatter.ofPattern("MMM d"));

        log.info("Weekly digest: sending to account {} {} projects {}",
                account.getEmail(), account.getAccountId(),
                projects.stream().map(DigestProject::getName).toArray());
        digestRun.rateLimiter.acquire();
        notificationService.onDigest(account, new Digest(from, to, projects));

        return true;
    }

    private static boolean isActive(Account account) {
        return Billing.SUBSCRIPTION_STATUS_ACTIVE_ENUMS.contains(account.getStatus());
    }

    private Optional<DigestProject> processAccountProject(DigestRun digestRun, Account account, Project project) {
        UserModel adminUser = userStore.accountCreateOrGet(project.getProjectId(), account);

        // New posts, leaving out categories only the team posts in such as a roadmap
        ImmutableList<Category> categories = project.getVersionedConfigAdmin().getConfig().getContent().getCategories().stream()
                .filter(category -> isFeedbackCategory(category) || category.getUserCreatable() == Boolean.TRUE)
                .collect(ImmutableList.toImmutableList());
        long feedbackCategoriesCount = categories.stream().filter(WeeklyDigestService::isFeedbackCategory).count();
        IdeaSearchAdmin search = IdeaSearchAdmin.builder()
                .filterCreatedStart(digestRun.start)
                .filterCreatedEnd(digestRun.end)
                .filterAuthorId(adminUser.getUserId())
                .invertAuthorId(true)
                .sortBy(IdeaSearchAdmin.SortByEnum.NEW).build();
        ImmutableList<DigestSection> newPostsSections = feedbackCategoriesCount == 0
                ? processSectionPosts(digestRun, project, "New posts", search).stream().collect(ImmutableList.toImmutableList())
                : categories.stream()
                .flatMap(category -> processSectionPosts(digestRun, project,
                        isFeedbackCategory(category) && feedbackCategoriesCount == 1 ? "New feedback" : "New in " + category.getName(),
                        search.toBuilder().filterCategoryIds(List.of(category.getCategoryId())).build()).stream())
                .collect(ImmutableList.toImmutableList());

        // Notifications
        Optional<DigestSection> notificationsSectionOpt = processSectionNotifications(digestRun, project, adminUser);

        // New users
        Optional<DigestSection> newUsersSectionOpt = processSectionUsers(digestRun, project, "New users", UserSearchAdmin.builder()
                        // Sort by newest users
                        .sortOrder(UserSearchAdmin.SortOrderEnum.DESC)
                        .sortBy(UserSearchAdmin.SortByEnum.CREATED).build(),
                // Filter out self
                user -> !user.getUserId().equals(adminUser.getUserId()));

        // See if we have enough data to send a digest
        if (notificationsSectionOpt.isEmpty() && newPostsSections.isEmpty()) {
            log.debug("No significant sections are present for account {} project {}", account.getAccountId(), project.getProjectId());
            return Optional.empty();
        }

        return Optional.of(new DigestProject(
                adminUser,
                project.getName(),
                project.getLink(),
                Stream.of(
                                notificationsSectionOpt.stream(),
                                newPostsSections.stream(),
                                newUsersSectionOpt.stream())
                        .flatMap(sections -> sections)
                        .collect(ImmutableList.toImmutableList())));
    }

    private static boolean isFeedbackCategory(Category category) {
        return category.getCategoryId().startsWith(FEEDBACK_CATEGORY_ID_PREFIX);
    }

    private Optional<DigestSection> processSectionPosts(DigestRun digestRun, Project project, String title, IdeaSearchAdmin search) {
        SectionBuilder section = new SectionBuilder(digestRun, title);
        Optional<String> cursorOpt = Optional.empty();
        do {
            // An accurate cursor would leave a scroll open in ElasticSearch as paging stops early
            IdeaStore.SearchResponse response = ideaStore.searchIdeas(project.getProjectId(), search, false, cursorOpt);
            cursorOpt = response.getCursorOpt();
            ImmutableMap<String, IdeaModel> ideas = ideaStore.getIdeas(project.getProjectId(), response.getIdeaIds());
            response.getIdeaIds().stream()
                    .map(ideas::get)
                    .filter(Objects::nonNull)
                    .forEach(idea -> section.add(idea.getCreated(), () -> new DigestItem(
                            idea.getTitle(),
                            project.getLink() + "/post/" + idea.getIdeaId())));
        } while (section.hasNextPage(cursorOpt));
        return section.build();
    }

    private Optional<DigestSection> processSectionUsers(DigestRun digestRun, Project project, String title, UserSearchAdmin search, Predicate<UserModel> userPredicate) {
        SectionBuilder section = new SectionBuilder(digestRun, title);
        Optional<String> cursorOpt = Optional.empty();
        do {
            UserStore.SearchUsersResponse response = userStore.searchUsers(project.getProjectId(), search, false, cursorOpt, Optional.empty());
            cursorOpt = response.getCursorOpt();
            ImmutableMap<String, UserModel> users = userStore.getUsers(project.getProjectId(), response.getUserIds());
            response.getUserIds().stream()
                    .map(users::get)
                    .filter(Objects::nonNull)
                    .filter(userPredicate)
                    .forEach(user -> section.add(user.getCreated(), () -> new DigestItem(
                            user.getNameOrEmailOrId(),
                            project.getLink() + "/user/" + user.getUserId())));
        } while (section.hasNextPage(cursorOpt));
        return section.build();
    }

    private Optional<DigestSection> processSectionNotifications(DigestRun digestRun, Project project, UserModel adminUser) {
        SectionBuilder section = new SectionBuilder(digestRun, "Missed notifications");
        // Pages are not in order of time, notification ids are not chronological
        List<NotificationModel> notifications = Lists.newArrayList();
        Optional<String> cursorOpt = Optional.empty();
        do {
            NotificationStore.NotificationListResponse response = notificationStore.notificationList(
                    project.getProjectId(), adminUser.getUserId(), cursorOpt);
            cursorOpt = response.getCursorOpt();
            notifications.addAll(response.getNotifications());
        } while (section.hasNextPage(cursorOpt));
        notifications.stream()
                .sorted(Comparator.comparing(NotificationModel::getCreated).reversed())
                .forEach(notification -> section.add(notification.getCreated(), () -> new DigestItem(
                        notification.getDescription(),
                        project.getLink() + notification.getLinkPath())));
        return section.build();
    }

    /** Collects what was created during the week, to be added by newest first */
    @RequiredArgsConstructor
    private static class SectionBuilder {
        private final DigestRun digestRun;
        private final String title;
        private final ImmutableList.Builder<DigestItem> items = ImmutableList.builder();
        private long total = 0;
        private int pages = 0;
        private boolean isPastStart = false;
        private boolean isCutShort = false;

        void add(Instant created, Supplier<DigestItem> item) {
            if (!created.isAfter(digestRun.getStart())) {
                isPastStart = true;
            } else if (created.isBefore(digestRun.getEnd()) && ++total <= SECTION_MAX_ITEMS) {
                items.add(item.get());
            }
        }

        boolean hasNextPage(Optional<String> cursorOpt) {
            boolean hasNext = cursorOpt.isPresent() && !isPastStart;
            isCutShort = hasNext && ++pages >= SECTION_MAX_PAGES;
            return hasNext && !isCutShort;
        }

        Optional<DigestSection> build() {
            if (total == 0) {
                return Optional.empty();
            }
            String count = "";
            if (total > SECTION_MAX_ITEMS) {
                count = " (" + SECTION_MAX_ITEMS + " of " + total + (isCutShort ? "+" : "") + ")";
            } else if (isCutShort) {
                count = " (" + total + "+)";
            }
            return Optional.of(new DigestSection(title + count, items.build()));
        }
    }

    @Extern
    private String checkLockNowExtern() {
        return checkLock(Instant.now()).toString();
    }

    @Extern
    private String checkLockExtern(String tsStr) {
        return checkLock(Instant.parse(tsStr)).toString();
    }

    @VisibleForTesting
    Optional<WeeklyDigestWork> checkLock(Instant now) {
        DigestRun digestRun = new DigestRun(ZonedDateTime.ofInstant(now, ZoneId.of(configApp.zoneId())));
        return getWork(digestRun);
    }

    private Optional<WeeklyDigestWork> getWork(DigestRun digestRun) {
        return Optional.ofNullable(weeklyDigestWorkSchema.fromItem(weeklyDigestWorkSchema.table().getItem(new GetItemSpec()
                .withConsistentRead(true)
                .withPrimaryKey(weeklyDigestWorkSchema.primaryKey(Map.of(
                        "weekStart", digestRun.getStart()))
                ))));
    }

    @VisibleForTesting
    boolean lock(Instant now) {
        DigestRun digestRun = new DigestRun(ZonedDateTime.ofInstant(now, ZoneId.of(configApp.zoneId())));
        return lock(digestRun);
    }

    private void unlock(DigestRun digestRun) {
        weeklyDigestWorkSchema.table().deleteItem(weeklyDigestWorkSchema.primaryKey(Map.of(
                "weekStart", digestRun.getStart())));
    }

    private boolean lock(DigestRun digestRun) {
        if (putLock(digestRun, weeklyDigestWorkSchema.expressionBuilder()
                .conditionNotExists()
                .build())) {
            return true;
        }
        // Expired items are removed with a delay
        Optional<WeeklyDigestWork> abandonedOpt = getWork(digestRun)
                .filter(work -> work.getStatus() == Status.PROCESSING)
                .filter(work -> work.getTtlInEpochSec() < Instant.now().getEpochSecond());
        if (abandonedOpt.isEmpty()) {
            return false;
        }
        log.warn("Weekly digest: taking over a run that did not finish");
        return putLock(digestRun, weeklyDigestWorkSchema.expressionBuilder()
                .conditionFieldEquals("status", Status.PROCESSING)
                .conditionFieldEquals("ttlInEpochSec", abandonedOpt.get().getTtlInEpochSec())
                .build());
    }

    private boolean putLock(DigestRun digestRun, Expression expression) {
        try {
            weeklyDigestWorkSchema.table().putItem(new PutItemSpec()
                    .withConditionExpression(expression.conditionExpression().orElse(null))
                    .withNameMap(expression.nameMap().orElse(null))
                    .withValueMap(expression.valMap().orElse(null))
                    .withItem(weeklyDigestWorkSchema.toItem(processing(digestRun))));
        } catch (ConditionalCheckFailedException ex) {
            return false;
        }
        return true;
    }

    private void renewLock(DigestRun digestRun) {
        weeklyDigestWorkSchema.table().putItem(new PutItemSpec()
                .withItem(weeklyDigestWorkSchema.toItem(processing(digestRun))));
    }

    private WeeklyDigestWork processing(DigestRun digestRun) {
        return WeeklyDigestWork.builder()
                .weekStart(digestRun.getStart())
                .status(Status.PROCESSING)
                .ttlInEpochSec(Instant.now().plus(LOCK_EXPIRY).getEpochSecond())
                .build();
    }

    /** @return false if already marked */
    private boolean markSent(DigestRun digestRun, Account account) {
        Expression expression = weeklyDigestSentSchema.expressionBuilder()
                .conditionNotExists()
                .build();
        try {
            weeklyDigestSentSchema.table().putItem(new PutItemSpec()
                    .withConditionExpression(expression.conditionExpression().orElse(null))
                    .withNameMap(expression.nameMap().orElse(null))
                    .withValueMap(expression.valMap().orElse(null))
                    .withItem(weeklyDigestSentSchema.toItem(WeeklyDigestSent.builder()
                            .weekStart(digestRun.getStart())
                            .accountId(account.getAccountId())
                            .ttlInEpochSec(Instant.now().plus(30, ChronoUnit.DAYS).getEpochSecond())
                            .build())));
        } catch (ConditionalCheckFailedException ex) {
            return false;
        }
        return true;
    }

    @Extern
    private void skipThisWeek() {
        complete(new DigestRun());
    }

    @VisibleForTesting
    void complete(Instant now) {
        DigestRun digestRun = new DigestRun(ZonedDateTime.ofInstant(now, ZoneId.of(configApp.zoneId())));
        complete(digestRun);
    }

    private void complete(DigestRun digestRun) {
        weeklyDigestWorkSchema.table().putItem(new PutItemSpec()
                .withItem(weeklyDigestWorkSchema.toItem(WeeklyDigestWork.builder()
                        .weekStart(digestRun.getStart())
                        .status(Status.COMPLETE)
                        .ttlInEpochSec(Instant.now().plus(30, ChronoUnit.DAYS).getEpochSecond())
                        .build())));
    }

    private ZonedDateTime now() {
        return ZonedDateTime.now(ZoneId.of(configApp.zoneId()));
    }

    public static Duration getNextRuntime(ZonedDateTime now, int sendAtTime, int jitterSeconds) {
        ZonedDateTime next = now.withHour(sendAtTime)
                .withMinute(0)
                .withSecond(0)
                .withNano(0);
        if (next.isBefore(now)) {
            next = next.plusDays(1);
        }
        Duration between = Duration.between(now, next);

        // Add jitter
        if (jitterSeconds > 0) {
            between = between.plus(Duration.ofSeconds(ThreadLocalRandom.current().nextInt(jitterSeconds) - jitterSeconds / 2));
        }

        return between;
    }

    @VisibleForTesting
    static Instant getDigestStart(ZonedDateTime now) {
        ZonedDateTime lastWeek = now.minusWeeks(1);
        // get Monday
        return lastWeek.minusDays(lastWeek.getDayOfWeek().getValue() - DayOfWeek.MONDAY.getValue())
                .withHour(0).withMinute(0).withSecond(0).withNano(0).toInstant();
    }

    @VisibleForTesting
    static Instant getDigestEnd(ZonedDateTime now) {
        ZonedDateTime lastWeek = now.minusWeeks(1);
        // get Monday
        return lastWeek.plusDays(DayOfWeek.SUNDAY.getValue() - lastWeek.getDayOfWeek().getValue())
                .withHour(23).withMinute(59).withSecond(59).withNano(999999999).toInstant();
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(WeeklyDigestService.class).asEagerSingleton();
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(WeeklyDigestService.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
