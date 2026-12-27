// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.smotana.clearflask.api.model.SubscriptionStatus;
import io.dataspray.singletable.DynamoTable;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NonNull;
import lombok.Value;

import java.time.Instant;
import java.util.Optional;

import static io.dataspray.singletable.TableType.Primary;

public interface RemoteLicenseStore {

    Optional<String> getLicense();

    void setLicense(String license);

    void clearLicense();

    Optional<Boolean> validateLicenseRemotely(boolean useCache);

    SubscriptionStatus getSelfhostEntitlementStatus(String planId);

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = "type", rangePrefix = "license")
    class License {
        @NonNull
        Type type;

        @NonNull
        String license;

        /**
         * When this license was last confirmed valid. Null if never, or not since upgrading from a version
         * that didn't record it.
         */
        Instant lastValidatedAt;
    }

    enum Type {
        PRIMARY
    }
}
