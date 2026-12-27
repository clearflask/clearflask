// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.api.model.CreditFormatterEntry;
import com.smotana.clearflask.api.model.Credits;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class CreditViewUtilTest {

    @Test
    public void test() {
        assertEquals("$12.50", view(1250L, CreditFormatterEntry.builder().prefix("$").multiplier(0.01d).minimumFractionDigits(2L).build()));
        assertEquals("($0.99)", view(-99L, CreditFormatterEntry.builder().prefix("$").multiplier(0.01d).minimumFractionDigits(2L).build()));
        assertEquals("1.5k", view(1500L, CreditFormatterEntry.builder().suffix("k").multiplier(0.001d).maximumFractionDigits(2L).build()));
        assertEquals("1k", view(1999L, CreditFormatterEntry.builder().suffix("k").multiplier(0.001d).maximumFractionDigits(0L).build()));
        assertEquals("1.25 weeks", view(50L, CreditFormatterEntry.builder().suffix(" weeks").multiplier(0.025d).build()));
        assertEquals("1,234,567", view(1234567L, CreditFormatterEntry.builder().build()));
        assertEquals("5", view(5L, CreditFormatterEntry.builder().minimumFractionDigits(-1L).maximumFractionDigits(400L).build()));
        assertEquals("1,200", view(1234L, CreditFormatterEntry.builder().maximumFractionDigits(-2L).build()));
        assertEquals("5", CreditViewUtil.creditView(5L, null));
    }

    private String view(long amount, CreditFormatterEntry format) {
        return CreditViewUtil.creditView(amount, Credits.builder().formats(ImmutableList.of(format)).build());
    }
}
