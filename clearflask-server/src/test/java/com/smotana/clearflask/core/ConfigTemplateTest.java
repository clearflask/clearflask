// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core;

import com.google.common.io.Resources;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assume.assumeTrue;

/** A setting under a name that does not exist is silently ignored, so the names we ship and document must be right. */
public class ConfigTemplateTest {

    private static final Pattern SETTING = Pattern.compile("^\\s*#?\\s*(com\\.smotana\\.[\\w.$]+)\\.(\\w+)(?::[\\w-]+)?=.*$");

    @Test(timeout = 10_000L)
    public void testTemplates() throws Exception {
        for (String template : List.of("config-selfhost.cfg", "config-platform.cfg")) {
            assertSettingsExist(template, Resources.toString(Resources.getResource(template), StandardCharsets.UTF_8));
        }
    }

    @Test(timeout = 10_000L)
    public void testHelmChart() throws Exception {
        File chart = new File("../clearflask-helm/charts/clearflask/templates/server/secret.yaml");
        assumeTrue(chart.exists());
        assertSettingsExist(chart.getName(), Files.readString(chart.toPath()));
    }

    private void assertSettingsExist(String name, String content) {
        List<Matcher> settings = Arrays.stream(content.split("\n"))
                .map(SETTING::matcher)
                .filter(Matcher::matches)
                .collect(Collectors.toList());
        assertFalse(name, settings.isEmpty());
        assertEquals(name, List.of(), settings.stream()
                .filter(setting -> !exists(setting.group(1), setting.group(2)))
                .map(Matcher::group)
                .collect(Collectors.toList()));
    }

    private boolean exists(String className, String settingName) {
        try {
            Class.forName(className, false, getClass().getClassLoader()).getMethod(settingName);
            return true;
        } catch (ClassNotFoundException | NoSuchMethodException ex) {
            return false;
        }
    }
}
