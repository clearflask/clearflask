// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.gitlab;

import com.smotana.clearflask.store.UserStore;
import org.gitlab4j.api.models.User;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** GitLab users are linked by email, so a placeholder must not be mistaken for one. */
public class GitLabUserEmailTest {

    @Test
    public void placeholderEmailIsIgnored() throws Exception {
        assertEquals(Optional.empty(), emailFor("[REDACTED]"));
        assertEquals(Optional.empty(), emailFor(""));
        assertEquals(Optional.empty(), emailFor(null));
        assertEquals(Optional.of("a@example.com"), emailFor("a@example.com"));
    }

    @SuppressWarnings("unchecked")
    private Optional<String> emailFor(String email) throws Exception {
        UserStore userStore = mock(UserStore.class);
        GitLabStoreImpl store = new GitLabStoreImpl();
        Field field = GitLabStoreImpl.class.getDeclaredField("userStore");
        field.setAccessible(true);
        field.set(store, userStore);
        User user = new User();
        user.setId(1L);
        user.setEmail(email);
        Method method = GitLabStoreImpl.class.getDeclaredMethod("getCfUserFromGlUser", String.class, User.class);
        method.setAccessible(true);
        method.invoke(store, "p", user);
        ArgumentCaptor<Supplier<Optional<String>>> captor = ArgumentCaptor.forClass(Supplier.class);
        verify(userStore).importCreateOrGet(anyString(), anyString(), captor.capture(), any(Supplier.class), anyBoolean());
        return captor.getValue().get();
    }
}
