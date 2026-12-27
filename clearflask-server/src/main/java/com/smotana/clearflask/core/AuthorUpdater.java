// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableSet;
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
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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

    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(QUEUE_CAPACITY),
            new ThreadFactoryBuilder().setNameFormat("author-updater-%d").setDaemon(true).build());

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
            executor.execute(() -> updateToCurrent(user.getProjectId(), user.getUserId()));
        } catch (RejectedExecutionException ex) {
            log.warn("Too many author updates in progress, skipping project {} user {}", user.getProjectId(), user.getUserId());
        }
    }

    /** Leaves posts and comments of deleted users without a name and picture. */
    public void onUsersDeleted(String projectId, ImmutableCollection<String> userIds) {
        update(projectId, userIds, null, null, null);
    }

    /** Reads the user again, it may have been changed or deleted while waiting. */
    private synchronized void updateToCurrent(String projectId, String userId) {
        try {
            Optional<UserModel> userOpt = userStore.getUser(projectId, userId);
            update(projectId, ImmutableSet.of(userId),
                    userOpt.map(UserModel::getName).orElse(null),
                    userOpt.map(UserModel::getPic).orElse(null),
                    userOpt.map(UserModel::getPicUrl).orElse(null));
        } catch (Exception ex) {
            log.warn("Failed to update author, project {} user {}", projectId, userId, ex);
        }
    }

    private synchronized void update(String projectId, ImmutableCollection<String> userIds, String name, String pic, String picUrl) {
        try {
            ideaStore.updateAuthor(projectId, userIds, name, pic, picUrl);
        } catch (Exception ex) {
            log.warn("Failed to update author of posts, project {} users {}", projectId, userIds, ex);
        }
        try {
            commentStore.updateAuthor(projectId, userIds, name, pic, picUrl);
        } catch (Exception ex) {
            log.warn("Failed to update author of comments, project {} users {}", projectId, userIds, ex);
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
