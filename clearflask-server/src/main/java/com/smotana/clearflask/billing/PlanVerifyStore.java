// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.billing;

import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.store.AccountStore.Account;
import com.smotana.clearflask.web.ApiException;

import java.util.Optional;

public interface PlanVerifyStore {

    boolean verifyAccountAllowedDigest(Account account, String projectId) throws ApiException;

    void verifyAccountMeetsPlanRestrictions(String planId, String accountId) throws ApiException;

    void verifyPlanMeetsLicense(String planId, String accountId);

    void verifyAccountMeetsLimits(String planId, String accountId) throws ApiException;

    boolean isAccountExceedsPostLimit(String planId, String accountId);

    void verifyActionMeetsPlanRestrictions(String planId, String accountId, Action action) throws ApiException;

    void verifyConfigMeetsPlanRestrictions(String planId, String accountId, ConfigAdmin config) throws ApiException;

    /** Same, but tolerates restricted features that were already in use */
    void verifyConfigUpdateMeetsPlanRestrictions(String planId, String accountId, ConfigAdmin configPrevious, ConfigAdmin config) throws ApiException;

    void verifyConfigChangeMeetsRestrictions(boolean isSuperAdmin, Optional<ConfigAdmin> configAdminPreviousOpt, ConfigAdmin config) throws ApiException;

    void verifyTeammateInviteMeetsPlanRestrictions(String planId, String accountId, boolean addOne) throws ApiException;

    /**
     * Throws if the account cannot join any project of the owner without exceeding the owner's teammate limit.
     *
     * @return Teammate limit including the owner, empty if unlimited
     */
    Optional<Long> verifyTeammateJoinMeetsPlanRestrictions(String planId, String ownerAccountId, String joiningAccountId) throws ApiException;

    /**
     * @return Maximum number of projects, empty if unlimited
     */
    Optional<Long> getProjectLimit(String planId, String accountId);

    void verifyProjectCountMeetsPlanRestrictions(String planId, String accountId, boolean addOne) throws ApiException;

    enum Action {
        API_KEY,
        CREATE_PROJECT
    }
}
