// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.core.AuthorUpdater;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.web.security.Role;
import org.junit.Test;

import javax.ws.rs.core.SecurityContext;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class UserDeletionTest {

    @Test
    public void deletesProfilePictureButKeepsOtherImages() throws Exception {
        UserResource resource = new UserResource();
        UserStore userStore = mock(UserStore.class);
        ContentStore contentStore = mock(ContentStore.class);
        inject(resource, "userStore", userStore);
        inject(resource, "contentStore", contentStore);
        AuthorUpdater authorUpdater = mock(AuthorUpdater.class);
        inject(resource, "authorUpdater", authorUpdater);
        resource.securityContext = mock(SecurityContext.class);
        when(resource.securityContext.isUserInRole(Role.PROJECT_ADMIN)).thenReturn(true);
        // Must not fail the deletion
        doThrow(new IllegalStateException("denied")).when(contentStore).deleteProfilePics(anyString(), any());

        resource.userDeleteAdmin("project", "user");

        verify(userStore).deleteUsers("project", ImmutableList.of("user"));
        verify(contentStore).deleteProfilePics("project", ImmutableList.of("user"));
        verifyNoMoreInteractions(contentStore);
        verify(authorUpdater).onUsersDeleted("project", ImmutableList.of("user"));
    }
}
