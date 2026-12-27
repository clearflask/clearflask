// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.dynamo.DefaultDynamoDbProvider;
import com.smotana.clearflask.store.elastic.DefaultElasticSearchProvider;
import com.smotana.clearflask.store.mysql.DefaultMysqlProvider;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.util.IdUtil;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.Optional;
import java.util.concurrent.CountDownLatch;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

public class AuthorUpdaterTest {

    private final IdeaStore ideaStore = mock(IdeaStore.class);
    private final CommentStore commentStore = mock(CommentStore.class);
    private final UserStore userStore = mock(UserStore.class);
    private final AuthorUpdater authorUpdater = new AuthorUpdater();

    @Before
    public void setup() throws Exception {
        inject(authorUpdater, "ideaStore", ideaStore);
        inject(authorUpdater, "commentStore", commentStore);
        inject(authorUpdater, "userStore", userStore);
    }

    @Test
    public void onlyChangeOfNameOrPictureIsApplied() throws Exception {
        UserModel user = MockModelUtil.getRandomUser().toBuilder()
                .name("before").pic(null).picUrl("https://example.com/pic?signature=1").build();
        authorUpdater.onUserUpdated(user, user.toBuilder().pic("").email("new@example.com").picUrl("https://example.com/pic?signature=2").build());
        authorUpdater.awaitIdle();
        verifyNoInteractions(ideaStore, commentStore);

        ImmutableMap<String, String> userIds = ImmutableMap.of(user.getUserId(), user.getUserId());
        // Must not keep comments from being updated
        doThrow(new IllegalStateException("denied")).when(ideaStore).updateAuthor(any(), any(), any(), any(), any());
        UserModel after = user.toBuilder().name("after").build();
        when(userStore.getUser(user.getProjectId(), user.getUserId())).thenReturn(Optional.of(after));
        authorUpdater.onUserUpdated(user, after);
        authorUpdater.awaitIdle();
        verify(ideaStore).updateAuthor(user.getProjectId(), userIds, "after", null, user.getPicUrl());
        verify(commentStore).updateAuthor(user.getProjectId(), userIds, "after", null, user.getPicUrl());

        // Deleted before the change was applied
        when(userStore.getUser(user.getProjectId(), user.getUserId())).thenReturn(Optional.empty());
        authorUpdater.onUserUpdated(user, after);
        authorUpdater.awaitIdle();
        verify(commentStore).updateAuthor(user.getProjectId(), userIds, null, null, null);

    }

    @Test
    public void idMadeOfTheNameIsReplacedOnceDeleted() {
        String randomId = IdUtil.randomId();
        authorUpdater.onUsersDeleted("project", ImmutableList.of("jane-roe-smith-k3f", randomId, "slack-U123"));
        ArgumentCaptor<ImmutableMap<String, String>> userIds = ArgumentCaptor.forClass(ImmutableMap.class);
        verify(ideaStore).updateAuthor(eq("project"), userIds.capture(), isNull(), isNull(), isNull());
        verify(commentStore).updateAuthor("project", userIds.getValue(), null, null, null);
        assertEquals(randomId, userIds.getValue().get(randomId));
        assertEquals("slack-U123", userIds.getValue().get("slack-U123"));
        assertTrue(IdUtil.isRandomId(userIds.getValue().get("jane-roe-smith-k3f")));
    }

    @Test(timeout = 20_000L)
    public void deletionWaitsForUpdateOfSameUserOnly() throws Exception {
        UserModel user = MockModelUtil.getRandomUser();
        when(userStore.getUser(user.getProjectId(), user.getUserId())).thenReturn(Optional.of(user));
        CountDownLatch isUpdating = new CountDownLatch(1);
        CountDownLatch canFinish = new CountDownLatch(1);
        doAnswer(call -> {
            isUpdating.countDown();
            canFinish.await();
            return null;
        }).when(ideaStore).updateAuthor(any(), any(), eq(user.getName()), any(), any());
        authorUpdater.onUserUpdated(user);
        isUpdating.await();

        authorUpdater.onUsersDeleted("other", ImmutableList.of("other"));
        Thread deletion = new Thread(() -> authorUpdater.onUsersDeleted(user.getProjectId(), ImmutableList.of(user.getUserId())));
        deletion.start();
        deletion.join(200);
        assertTrue(deletion.isAlive());
        canFinish.countDown();
        deletion.join();
        InOrder inOrder = inOrder(commentStore);
        inOrder.verify(commentStore).updateAuthor(eq(user.getProjectId()), any(), eq(user.getName()), any(), any());
        inOrder.verify(commentStore).updateAuthor(eq(user.getProjectId()), any(), isNull(), isNull(), isNull());
    }

    @Test
    public void storesAreStillUsableWhileStopping() {
        assertTrue(authorUpdater.serviceDependencies().containsAll(ImmutableList.of(
                DefaultDynamoDbProvider.class, DefaultMysqlProvider.class, DefaultElasticSearchProvider.class,
                IdeaStore.class, CommentStore.class, UserStore.class)));
    }
}
