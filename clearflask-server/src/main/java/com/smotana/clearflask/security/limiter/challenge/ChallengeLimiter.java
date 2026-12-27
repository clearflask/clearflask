// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.security.limiter.challenge;

import java.util.Optional;

public interface ChallengeLimiter {

    /**
     * Counts an attempt.
     *
     * @param challengeAfter Amount of challenge-free attempts to allow.
     * @param target         Unique target identification such as username or IP.
     * @return Whether a challenge has to be solved for this attempt.
     */
    boolean attempt(long challengeAfter, String target);

    /**
     * Whether {@link #attempt} would ask for a challenge if it was called now.
     */
    boolean isNextChallenged(long challengeAfter, String target);

    /**
     * Validates the response to a challenge or issues a new one. A response can only be validated once.
     *
     * @param challengeResponse Challenge response string.
     * @return If present, deny this request and ask user to solve given challenge.
     */
    Optional<String> challenge(String remoteIp, String target, Optional<String> challengeResponse);
}
