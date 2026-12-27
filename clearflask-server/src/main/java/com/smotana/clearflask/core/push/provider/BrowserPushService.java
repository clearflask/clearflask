// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.provider;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NonNull;
import lombok.ToString;
import lombok.Value;

import java.util.Optional;

public interface BrowserPushService {

    void send(BrowserPush browserPush);

    /** Subscriptions made with any other key are refused by push services */
    Optional<String> getPublicKey();

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    class BrowserPush {
        @NonNull
        @ToString.Exclude // Contains the push keys
        private final String subscription;
        @NonNull
        private final String title;
        @NonNull
        private final String body;
        @NonNull
        private final String projectId;
        @NonNull
        private final String userId;
        @NonNull
        // Must not sign in, the subscription may outlive the session of the browser it was created in
        private final String url;
    }
}
