// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.smotana.clearflask.api.model.CreditFormatterEntry;
import com.smotana.clearflask.api.model.Credits;

import javax.annotation.Nullable;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.util.Locale;
import java.util.Optional;

public class CreditViewUtil {
    private static final long FRACTION_DIGITS_MAX = 20L;

    /**
     * If changed, also change CreditView.tsx
     */
    public static String creditView(long amount, @Nullable Credits credits) {
        Optional<CreditFormatterEntry> formatOpt = creditGetFormat(amount, credits);
        String valFormatted = formatOpt.map(format -> creditFormatVal(amount, format)).orElse(amount + "");
        return renderCreditVal(valFormatted, amount < 0);
    }

    /**
     * If changed, also change CreditView.tsx
     */
    private static Optional<CreditFormatterEntry> creditGetFormat(long amount, @Nullable Credits credits) {
        if (credits == null) {
            return Optional.empty();
        }
        long valAbs = Math.abs(amount);
        return credits.getFormats().stream()
                .filter(format -> {
                    if (format.getGreaterOrEqual() != null && valAbs < format.getGreaterOrEqual()) {
                        return false;
                    }
                    if (format.getLessOrEqual() != null && valAbs > format.getLessOrEqual()) {
                        return false;
                    }
                    return true;
                })
                .findFirst();
    }

    /**
     * If changed, also change CreditView.tsx
     */
    private static String creditFormatVal(long amount, CreditFormatterEntry format) {
        double result = Math.abs(amount);

        if (format.getMultiplier() != null) {
            result = result * format.getMultiplier();
        }

        if (format.getMaximumFractionDigits() != null) {
            double exp = Math.pow(10, Math.min(format.getMaximumFractionDigits(), FRACTION_DIGITS_MAX));
            result = Math.floor(result * exp) / exp;
        }

        // Same defaults as toLocaleString in JavaScript
        int minimumFractionDigits = clampFractionDigits(format.getMinimumFractionDigits());
        NumberFormat numberInstance = NumberFormat.getNumberInstance(Locale.US);
        numberInstance.setRoundingMode(RoundingMode.HALF_UP);
        numberInstance.setMinimumFractionDigits(minimumFractionDigits);
        numberInstance.setMaximumFractionDigits(Math.max(3, minimumFractionDigits));
        String resultStr = numberInstance.format(result);

        resultStr = Optional.ofNullable(format.getPrefix()).orElse("")
                + resultStr
                + Optional.ofNullable(format.getSuffix()).orElse("");

        return resultStr;

    }

    /**
     * If changed, also change CreditView.tsx
     */
    private static int clampFractionDigits(@Nullable Long digits) {
        return digits == null ? 0 : (int) Math.max(0L, Math.min(digits, FRACTION_DIGITS_MAX));
    }

    /**
     * If changed, also change CreditView.tsx
     */
    private static String renderCreditVal(String valFormatted, boolean isNegative) {
        String result = valFormatted;
        if (isNegative) {
            result = "("
                    + result
                    + ")";
        }
        return result;
    }
}
