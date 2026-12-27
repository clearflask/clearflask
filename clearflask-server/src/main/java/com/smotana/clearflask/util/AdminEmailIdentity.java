// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import java.util.Locale;

public final class AdminEmailIdentity {
    private AdminEmailIdentity() { }
    public static String canonical(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }
}
