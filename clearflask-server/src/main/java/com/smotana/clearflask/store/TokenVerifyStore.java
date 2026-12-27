// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import io.dataspray.singletable.DynamoTable;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NonNull;
import lombok.Value;

import java.time.Duration;

import static io.dataspray.singletable.TableType.Primary;

public interface TokenVerifyStore {

    Token createToken(String... targetIdParts);

    Token createTokenWithExpiry(Duration expiry, String... targetIdParts);

    boolean useToken(String tokenStr, String... targetIdParts);

    /**
     * Reserves the next dashboard account password recovery email for this recipient across server instances. Nothing
     * that is requested on a project may use this, it would hold back recovery of the account.
     */
    boolean tryAcquireRecoveryEmail(String recipient);

    /**
     * Reserves the next portal login, signup or password recovery email for this recipient across server instances. Kept separate per purpose and
     * project so that requests on one project cannot hold back emails of another. Spellings of an address that differ in
     * case share a reservation, so tokens sent this way have to be bound to the lower-case address.
     */
    boolean tryAcquireVerificationEmail(String purpose, String projectId, String recipient);

    @Value
    @DynamoTable(type = Primary, partitionKeys = "recipientHash", rangePrefix = "recoveryEmailCooldown")
    class RecoveryEmailCooldown {
        String recipientHash;
        long ttlInEpochSec;
    }

    /**
     * Persisted form of a verification token. The {@link #token} stored on disk is the
     * server-side hash; the plaintext value is only ever returned to the caller of
     * {@link #createToken} (so it can be emailed to the user) and is never written to the table.
     */
    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    @DynamoTable(type = Primary, partitionKeys = {"targetId", "token"}, rangePrefix = "tokenVerify")
    class Token {
        @NonNull
        String targetId;

        @NonNull
        String token;

        @NonNull
        long ttlInEpochSec;
    }
}
