// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.api.model.TransactionSearchAdmin;
import com.smotana.clearflask.api.model.TransactionSearchAdminResponse;
import com.smotana.clearflask.api.model.TransactionType;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.VoteStore;
import com.smotana.clearflask.store.VoteStore.ListResponse;
import com.smotana.clearflask.store.VoteStore.TransactionModel;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.Optional;
import java.util.function.Predicate;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

public class CreditResourceTest {

    private static final Instant CREATED = Instant.parse("2026-01-02T03:04:05Z");
    private static final TransactionModel TRANSACTION = MockModelUtil.getRandomTransaction().toBuilder()
            .userId("user").targetId("post").transactionType("vote").amount(5L).created(CREATED).build();

    private final VoteStore voteStore = mock(VoteStore.class);
    private final UserStore userStore = mock(UserStore.class);
    private final CreditResource resource = new CreditResource();

    @Before
    public void setup() throws Exception {
        inject(resource, "voteStore", voteStore);
        inject(resource, "userStore", userStore);
        when(voteStore.transactionListForProject(any(), any(), any())).thenReturn(new ListResponse<>(ImmutableList.of(TRANSACTION), Optional.of("next")));
        when(voteStore.transactionList(any(), any(), any(), any())).thenReturn(new ListResponse<>(ImmutableList.of(TRANSACTION), Optional.empty()));
    }

    @Test
    public void searchAdmin() {
        TransactionSearchAdminResponse response = resource.transactionSearchAdmin("project", TransactionSearchAdmin.builder().build(), "cursor");
        verify(voteStore).transactionListForProject(eq("project"), any(), eq(Optional.of("cursor")));
        assertEquals(ImmutableList.of(TRANSACTION.toTransaction()), response.getResults());
        assertEquals("next", response.getCursor());
        assertNull(response.getBalance());

        when(userStore.getUser("project", "user")).thenReturn(Optional.of(MockModelUtil.getRandomUser().toBuilder().balance(42L).build()));
        response = resource.transactionSearchAdmin("project", TransactionSearchAdmin.builder().filterUserIds(ImmutableList.of("user")).build(), null);
        verify(voteStore).transactionList(eq("project"), eq("user"), any(), eq(Optional.empty()));
        assertEquals(Long.valueOf(42L), response.getBalance().getBalance());
    }

    @Test
    public void filters() {
        assertTrue(matches(TransactionSearchAdmin.builder()
                .filterTransactionTypes(ImmutableList.of(TransactionType.VOTE))
                .filterAmountMin(5L).filterAmountMax(5L)
                .filterCreatedStart(CREATED).filterCreatedEnd(CREATED)
                .filterUserIds(ImmutableList.of("user", "other")).filterTargetId("post").build()));
        assertFalse(matches(TransactionSearchAdmin.builder().filterTransactionTypes(ImmutableList.of(TransactionType.INCOME)).build()));
        assertFalse(matches(TransactionSearchAdmin.builder().filterAmountMin(6L).build()));
        assertFalse(matches(TransactionSearchAdmin.builder().filterAmountMax(4L).build()));
        assertFalse(matches(TransactionSearchAdmin.builder().filterCreatedStart(CREATED.plusSeconds(1)).build()));
        assertFalse(matches(TransactionSearchAdmin.builder().filterCreatedEnd(CREATED.minusSeconds(1)).build()));
        assertFalse(matches(TransactionSearchAdmin.builder().filterUserIds(ImmutableList.of("other1", "other2")).build()));
        assertFalse(matches(TransactionSearchAdmin.builder().filterTargetId("other").build()));
    }

    @SuppressWarnings("unchecked")
    private boolean matches(TransactionSearchAdmin search) {
        clearInvocations(voteStore);
        resource.transactionSearchAdmin("project", search, null);
        ArgumentCaptor<Predicate<TransactionModel>> filter = ArgumentCaptor.forClass(Predicate.class);
        verify(voteStore).transactionListForProject(any(), filter.capture(), any());
        return filter.getValue().test(TRANSACTION);
    }
}
