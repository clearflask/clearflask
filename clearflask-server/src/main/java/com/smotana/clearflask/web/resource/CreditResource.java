// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Module;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.name.Names;
import com.smotana.clearflask.api.CreditAdminApi;
import com.smotana.clearflask.api.CreditApi;
import com.smotana.clearflask.api.model.*;
import com.smotana.clearflask.billing.Billing;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.security.limiter.Limit;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.VoteStore;
import com.smotana.clearflask.store.VoteStore.ListResponse;
import com.smotana.clearflask.store.VoteStore.TransactionModel;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.Role;
import lombok.extern.slf4j.Slf4j;

import javax.annotation.Nullable;
import javax.annotation.security.RolesAllowed;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.validation.Valid;
import javax.ws.rs.Path;
import javax.ws.rs.core.Response;
import java.time.Instant;
import java.util.Collection;
import java.util.Optional;
import java.util.function.Predicate;

@Slf4j
@Singleton
@Path(Application.RESOURCE_VERSION)
public class CreditResource extends AbstractResource implements CreditApi, CreditAdminApi {

    @Inject
    private VoteStore voteStore;
    @Inject
    private UserStore userStore;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private Billing billing;
    @Inject
    private NotificationService notificationService;

    @RolesAllowed({Role.PROJECT_ADMIN})
    @Limit(requiredPermits = 1)
    @Override
    public void creditIncome(String projectId, @Valid CreditIncome creditIncome) {
        sanitizer.email(creditIncome.getEmail());
        assertCreditAmountInRange(creditIncome.getAmount());

        UserModel user = userStore.getUserByIdentifier(projectId, UserStore.IdentifierType.GUID, creditIncome.getGuid())
                .orElseGet(() -> userStore.createOrGet(
                        projectId,
                        creditIncome.getGuid(),
                        Optional.ofNullable(Strings.emptyToNull(creditIncome.getEmail())),
                        Optional.ofNullable(Strings.emptyToNull(creditIncome.getName())),
                        false));
        TransactionModel transaction = voteStore.balanceAdjust(
                projectId,
                user.getUserId(),
                creditIncome.getAmount(),
                TransactionType.INCOME,
                Optional.ofNullable(Strings.emptyToNull(creditIncome.getSummary())).orElse("Automatic income"),
                Optional.of(creditIncome.getTransactionId()));
        userStore.indexUserBalance(projectId, user.getUserId());
        ConfigAdmin configAdmin = projectStore.getProject(projectId, true)
                .orElseThrow(() -> new ApiException(Response.Status.NOT_FOUND, "Project does not exist or was deleted by owner"))
                .getVersionedConfigAdmin().getConfig();
        notificationService.onCreditChanged(
                configAdmin,
                user.toBuilder().balance(user.getBalance() + creditIncome.getAmount()).build(),
                transaction);
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE})
    @Limit(requiredPermits = 1)
    @Override
    public TransactionSearchAdminResponse transactionSearchAdmin(String projectId, TransactionSearchAdmin transactionSearchAdmin, String cursor) {
        ImmutableSet<String> filterUserIds = Optional.ofNullable(transactionSearchAdmin.getFilterUserIds())
                .map(ImmutableSet::copyOf)
                .orElse(ImmutableSet.of());
        Optional<String> filterTargetIdOpt = Optional.ofNullable(Strings.emptyToNull(transactionSearchAdmin.getFilterTargetId()));
        Predicate<TransactionModel> filter = toFilter(
                transactionSearchAdmin.getFilterTransactionTypes(),
                transactionSearchAdmin.getFilterAmountMin(),
                transactionSearchAdmin.getFilterAmountMax(),
                transactionSearchAdmin.getFilterCreatedStart(),
                transactionSearchAdmin.getFilterCreatedEnd())
                .and(transaction -> filterUserIds.isEmpty() || filterUserIds.contains(transaction.getUserId()))
                .and(transaction -> filterTargetIdOpt.isEmpty() || filterTargetIdOpt.get().equals(transaction.getTargetId()));
        Optional<String> cursorOpt = Optional.ofNullable(Strings.emptyToNull(cursor));
        Optional<String> singleUserIdOpt = filterUserIds.size() == 1 ? Optional.of(filterUserIds.iterator().next()) : Optional.empty();
        ListResponse<TransactionModel> response = singleUserIdOpt.isPresent()
                ? voteStore.transactionList(projectId, singleUserIdOpt.get(), filter, cursorOpt)
                : voteStore.transactionListForProject(projectId, filter, cursorOpt);
        return new TransactionSearchAdminResponse(
                response.getCursorOpt().orElse(null),
                response.getItems().stream().map(TransactionModel::toTransaction).collect(ImmutableList.toImmutableList()),
                singleUserIdOpt.flatMap(userId -> userStore.getUser(projectId, userId))
                        .map(user -> new Balance(user.getBalance()))
                        .orElse(null));
    }

    @RolesAllowed({Role.PROJECT_USER})
    @Limit(requiredPermits = 1)
    @Override
    public TransactionSearchResponse transactionSearch(String projectId, String userId, TransactionSearch transactionSearch, String cursor) {
        assertUserIsSelf(userId);
        ListResponse<TransactionModel> transactionModelListResponse = voteStore.transactionList(
                projectId,
                userId,
                toFilter(
                        transactionSearch.getFilterTransactionTypes(),
                        transactionSearch.getFilterAmountMin(),
                        transactionSearch.getFilterAmountMax(),
                        transactionSearch.getFilterCreatedStart(),
                        transactionSearch.getFilterCreatedEnd()),
                Optional.ofNullable(Strings.emptyToNull(cursor)));
        UserModel user = userStore.getUser(projectId, userId).orElseThrow(() -> new ApiException(Response.Status.UNAUTHORIZED, "User not found"));
        return new TransactionSearchResponse(
                transactionModelListResponse.getCursorOpt().orElse(null),
                transactionModelListResponse.getItems().stream().map(TransactionModel::toTransaction).collect(ImmutableList.toImmutableList()),
                new Balance(user.getBalance()));
    }

    private Predicate<TransactionModel> toFilter(
            @Nullable Collection<TransactionType> types,
            @Nullable Long amountMin,
            @Nullable Long amountMax,
            @Nullable Instant createdStart,
            @Nullable Instant createdEnd) {
        return transaction -> (types == null || types.isEmpty() || types.contains(transaction.toTransaction().getTransactionType()))
                && (amountMin == null || transaction.getAmount() >= amountMin)
                && (amountMax == null || transaction.getAmount() <= amountMax)
                && (createdStart == null || !transaction.getCreated().isBefore(createdStart))
                && (createdEnd == null || !transaction.getCreated().isAfter(createdEnd));
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(CreditResource.class);
                Multibinder.newSetBinder(binder(), Object.class, Names.named(Application.RESOURCE_NAME)).addBinding()
                        .to(CreditResource.class);
            }
        };
    }
}
