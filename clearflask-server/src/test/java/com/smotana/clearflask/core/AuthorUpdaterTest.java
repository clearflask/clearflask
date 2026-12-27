// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.MockModelUtil;
import org.junit.Before;
import org.junit.Test;

import java.util.Optional;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.mockito.ArgumentMatchers.any;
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

        // Must not keep comments from being updated
        doThrow(new IllegalStateException("denied")).when(ideaStore).updateAuthor(any(), any(), any(), any(), any());
        UserModel after = user.toBuilder().name("after").build();
        when(userStore.getUser(user.getProjectId(), user.getUserId())).thenReturn(Optional.of(after));
        authorUpdater.onUserUpdated(user, after);
        authorUpdater.awaitIdle();
        verify(ideaStore).updateAuthor(user.getProjectId(), ImmutableSet.of(user.getUserId()), "after", null, user.getPicUrl());
        verify(commentStore).updateAuthor(user.getProjectId(), ImmutableSet.of(user.getUserId()), "after", null, user.getPicUrl());

        // Deleted before the change was applied
        when(userStore.getUser(user.getProjectId(), user.getUserId())).thenReturn(Optional.empty());
        authorUpdater.onUserUpdated(user, after);
        authorUpdater.awaitIdle();
        verify(commentStore).updateAuthor(user.getProjectId(), ImmutableSet.of(user.getUserId()), null, null, null);

        authorUpdater.onUsersDeleted("project", ImmutableList.of("user"));
        verify(commentStore).updateAuthor("project", ImmutableList.of("user"), null, null, null);
    }
}
