// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push.provider;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.NonNull;
import lombok.ToString;
import lombok.Value;

public interface EmailService {

    void send(Email email);

    default boolean isEnabled() { return true; }

    /** False if no outgoing mail server was ever set up, a mail server on the same host counts as not set up. */
    default boolean isConfigured() { return isEnabled(); }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    class Email {
        @NonNull
        private final String toAddress;
        @NonNull
        private final String subject;
        @ToString.Exclude // Contains login links and codes
        private final String contentHtml;
        @NonNull
        @ToString.Exclude
        private final String contentText;
        @NonNull
        private final String projectOrAccountId;
        @NonNull
        private final String typeTag;
        /**
         * Set when the content is written by a customer, to name their project as the sender next to our own name.
         */
        private final String onBehalfOf;

        public Email(String toAddress, String subject, String contentHtml, String contentText, String projectOrAccountId, String typeTag) {
            this(toAddress, subject, contentHtml, contentText, projectOrAccountId, typeTag, null);
        }
    }
}
