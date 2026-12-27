// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Striped;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.google.inject.multibindings.Multibinder;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.EmbeddedDynamoDbProvider;
import com.smotana.clearflask.store.elastic.DefaultElasticSearchProvider;
import com.smotana.clearflask.store.mysql.DefaultMysqlProvider;
import com.smotana.clearflask.util.IdUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

/**
 * Posts, responses and comments keep a copy of the author's name and picture, this keeps them up to date.
 */
@Slf4j
@Singleton
public class AuthorUpdater extends ManagedService {

    private static final int QUEUE_CAPACITY = 1_000;

    @Inject
    private IdeaStore ideaStore;
    @Inject
    private CommentStore commentStore;
    @Inject
    private UserStore userStore;

    private final Striped<Lock> userLocks = Striped.lazyWeakLock(1024);
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(QUEUE_CAPACITY),
            new ThreadFactoryBuilder().setNameFormat("author-updater-%d").setDaemon(true).build());

    @Override
    protected ImmutableSet<Class> serviceDependencies() {
        return ImmutableSet.of(
                DefaultDynamoDbProvider.class,
                EmbeddedDynamoDbProvider.class,
                DefaultMysqlProvider.class,
                DefaultElasticSearchProvider.class,
                IdeaStore.class,
                CommentStore.class,
                UserStore.class);
    }

    @Override
    protected void serviceStop() throws Exception {
        executor.shutdown();
        if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
            log.warn("Stopped before updating author of all posts and comments, {} users left", executor.getQueue().size());
        }
    }

    /** Applies a change of name or picture if there is one, in the background as there may be many posts. */
    public void onUserUpdated(UserModel userBefore, UserModel user) {
        if (!Strings.nullToEmpty(userBefore.getName()).equals(Strings.nullToEmpty(user.getName()))
                || !Strings.nullToEmpty(userBefore.getPic()).equals(Strings.nullToEmpty(user.getPic()))
                || !withoutSignature(userBefore.getPicUrl()).equals(withoutSignature(user.getPicUrl()))) {
            onUserUpdated(user);
        }
    }

    private static String withoutSignature(String picUrl) {
        return StringUtils.substringBefore(Strings.nullToEmpty(picUrl), "?");
    }

    public void onUserUpdated(UserModel user) {
        try {
            executor.execute(() -> withLock(user.getProjectId(), ImmutableSet.of(user.getUserId()),
                    () -> updateToCurrent(user.getProjectId(), user.getUserId())));
        } catch (RejectedExecutionException ex) {
            log.warn("Too many author updates in progress, skipping project {} user {}", user.getProjectId(), user.getUserId());
        }
    }

    /** Leaves posts and comments of deleted users without a name and picture. */
    public void onUsersDeleted(String projectId, ImmutableCollection<String> userIds) {
        ImmutableMap<String, String> newUserIds = userIds.stream().distinct().collect(ImmutableMap.toImmutableMap(
                userId -> userId,
                // Ids used to be made of the name
                userId -> IdUtil.isRandomId(userId) || UserStore.IMPORTED_USER_ID_PATTERN.matcher(userId).matches()
                        ? userId : IdUtil.randomId()));
        withLock(projectId, userIds, () -> update(projectId, newUserIds, null, null, null));
    }

    /** An update in progress would otherwise bring back what was just cleared. Those of other users must not wait for it. */
    private void withLock(String projectId, ImmutableCollection<String> userIds, Runnable update) {
        List<Lock> locks = ImmutableList.copyOf(userLocks.bulkGet(userIds.stream()
                .map(userId -> projectId + '/' + userId)
                .collect(ImmutableSet.toImmutableSet())));
        locks.forEach(Lock::lock);
        try {
            update.run();
        } finally {
            locks.forEach(Lock::unlock);
        }
    }

    /** Reads the user again, it may have been changed or deleted while waiting. */
    private void updateToCurrent(String projectId, String userId) {
        try {
            Optional<UserModel> userOpt = userStore.getUser(projectId, userId);
            update(projectId, ImmutableMap.of(userId, userId),
                    userOpt.map(UserModel::getName).orElse(null),
                    userOpt.map(UserModel::getPic).orElse(null),
                    userOpt.map(UserModel::getPicUrl).orElse(null));
        } catch (Exception ex) {
            log.warn("Failed to update author, project {} user {}", projectId, userId, ex);
        }
    }

    private void update(String projectId, ImmutableMap<String, String> newUserIds, String name, String pic, String picUrl) {
        try {
            ideaStore.updateAuthor(projectId, newUserIds, name, pic, picUrl);
        } catch (Exception ex) {
            log.warn("Failed to update author of posts, project {} users {}", projectId, newUserIds.keySet(), ex);
        }
        try {
            commentStore.updateAuthor(projectId, newUserIds, name, pic, picUrl);
        } catch (Exception ex) {
            log.warn("Failed to update author of comments, project {} users {}", projectId, newUserIds.keySet(), ex);
        }
    }

    @VisibleForTesting
    void awaitIdle() throws Exception {
        executor.submit(() -> null).get();
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(AuthorUpdater.class).asEagerSingleton();
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(AuthorUpdater.class).asEagerSingleton();
            }
        };
    }
}
