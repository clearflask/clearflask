// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import lombok.extern.slf4j.Slf4j;
import com.google.common.collect.ImmutableList;
import com.jayway.jsonpath.JsonPathException;
import org.junit.Test;

import java.util.Optional;

import static com.smotana.clearflask.util.JsonPathUtil.findFirstAsString;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@Slf4j
public class JsonPathUtilTest {

    @Test(timeout = 10_000L)
    public void testFindFirstAsString() throws Exception {
        // https://docs.github.com/en/rest/reference/users
        String input = "{\n" +
                "  \"login\": \"octocat\",\n" +
                "  \"id\": 1,\n" +
                "  \"node_id\": \"MDQ6VXNlcjE=\",\n" +
                "  \"avatar_url\": \"https://github.com/images/error/octocat_happy.gif\",\n" +
                "  \"gravatar_id\": \"\",\n" +
                "  \"url\": \"https://api.github.com/users/octocat\",\n" +
                "  \"html_url\": \"https://github.com/octocat\",\n" +
                "  \"followers_url\": \"https://api.github.com/users/octocat/followers\",\n" +
                "  \"following_url\": \"https://api.github.com/users/octocat/following{/other_user}\",\n" +
                "  \"gists_url\": \"https://api.github.com/users/octocat/gists{/gist_id}\",\n" +
                "  \"starred_url\": \"https://api.github.com/users/octocat/starred{/owner}{/repo}\",\n" +
                "  \"subscriptions_url\": \"https://api.github.com/users/octocat/subscriptions\",\n" +
                "  \"organizations_url\": \"https://api.github.com/users/octocat/orgs\",\n" +
                "  \"repos_url\": \"https://api.github.com/users/octocat/repos\",\n" +
                "  \"events_url\": \"https://api.github.com/users/octocat/events{/privacy}\",\n" +
                "  \"received_events_url\": \"https://api.github.com/users/octocat/received_events\",\n" +
                "  \"type\": \"User\",\n" +
                "  \"site_admin\": false,\n" +
                "  \"name\": \"monalisa octocat\",\n" +
                "  \"company\": \"GitHub\",\n" +
                "  \"blog\": \"https://github.com/blog\",\n" +
                "  \"location\": \"San Francisco\",\n" +
                "  \"email\": \"octocat@github.com\",\n" +
                "  \"hireable\": false,\n" +
                "  \"bio\": \"There once was...\",\n" +
                "  \"twitter_username\": \"monatheoctocat\",\n" +
                "  \"public_repos\": 2,\n" +
                "  \"public_gists\": 1,\n" +
                "  \"followers\": 20,\n" +
                "  \"following\": 0,\n" +
                "  \"created_at\": \"2008-01-14T04:33:35Z\",\n" +
                "  \"updated_at\": \"2008-01-14T04:33:35Z\",\n" +
                "  \"private_gists\": 81,\n" +
                "  \"total_private_repos\": 100,\n" +
                "  \"owned_private_repos\": 100,\n" +
                "  \"disk_usage\": 10000,\n" +
                "  \"collaborators\": 8,\n" +
                "  \"two_factor_authentication\": true,\n" +
                "  \"plan\": {\n" +
                "    \"name\": \"Medium\",\n" +
                "    \"space\": 400,\n" +
                "    \"private_repos\": 20,\n" +
                "    \"collaborators\": 0\n" +
                "  }\n" +
                "}\n";
        assertEquals(Optional.of("monalisa octocat"), findFirstAsString("['name','login']", input));
        assertEquals(Optional.of("octocat"), findFirstAsString("['login','name']", input));
        assertEquals(Optional.of("monalisa octocat"), findFirstAsString("['missing','name']", input));
        assertEquals(Optional.of("monalisa octocat"), findFirstAsString("['name','missing']", input));

        String input2 = "[\n" +
                "  {\n" +
                "    \"email\": \"octocat4@github.com\",\n" +
                "  },\n" +
                "  {\n" +
                "    \"email\": \"octocat3@github.com\",\n" +
                "    \"verified\": false,\n" +
                "    \"primary\": true,\n" +
                "    \"visibility\": \"public\"\n" +
                "  },\n" +
                "  {\n" +
                "    \"email\": \"octocat2@github.com\",\n" +
                "    \"verified\": true,\n" +
                "    \"primary\": false,\n" +
                "    \"visibility\": \"public\"\n" +
                "  },\n" +
                "  {\n" +
                "    \"email\": \"octocat@github.com\",\n" +
                "    \"verified\": true,\n" +
                "    \"primary\": true,\n" +
                "    \"visibility\": \"public\"\n" +
                "  }\n" +
                "]\n";
        assertEquals(Optional.of("octocat@github.com"), findFirstAsString("[?(@.verified == true)][?(@.primary == true)].email", input2));
    }

    @Test(timeout = 10_000L)
    public void supportsCommonPaths() {
        String input = "{\"id\":12345678901,\"email\":\"a@example.com\",\"data\":[{\"id\":\"7\",\"email\":\"b@example.com\"},{\"id\":\"8\"}],"
                + "\"handle~\":{\"emailAddress\":\"c@example.com\"},\"@type\":\"user\",\"user-info\":{\"full name\":\"Ann\"}}";
        assertEquals(Optional.of("12345678901"), findFirstAsString("id", input));
        assertEquals(Optional.of("12345678901"), findFirstAsString(" $.id ", input));
        assertEquals(Optional.of("a@example.com"), findFirstAsString("$.email", input));
        assertEquals(Optional.of("a@example.com"), findFirstAsString("$['email']", input));
        assertEquals(Optional.of("b@example.com"), findFirstAsString("data[0].email", input));
        assertEquals(Optional.of("8"), findFirstAsString("data[-1].id", input));
        assertEquals(Optional.of("8"), findFirstAsString("data[-1:].id", input));
        assertEquals(Optional.of("7"), findFirstAsString("$.data[*].id", input));
        assertEquals(Optional.of("8"), findFirstAsString("$.data[?(@.id == '8' && @.id != \"7\")].id", input));
        assertEquals(Optional.of("7"), findFirstAsString("$.data[?(@.email)].id", input));
        assertEquals(Optional.of("c@example.com"), findFirstAsString("$.['handle~'].emailAddress", input));
        assertEquals(Optional.of("c@example.com"), findFirstAsString("$..emailAddress", input));
        assertEquals(Optional.of("user"), findFirstAsString("$.@type", input));
        assertEquals(Optional.of("Ann"), findFirstAsString("user-info[\"full name\"]", input));
        assertEquals(Optional.empty(), findFirstAsString("missing.path", input));
    }

    @Test(timeout = 10_000L)
    public void rejectsExpensivePaths() {
        String input = "{\"a\":[{\"v\":\"" + "a".repeat(100_000) + "\"}]}";
        for (String path : ImmutableList.of(
                "$.a[?(@.v =~ /.*.*.*.*x/)]",
                "$.a[?(@.v=~/(a+)+\\1b/)].v",
                "$.a[?(@['v'] =~ /.*.*.*.*x/)]",
                "$.a[?(@.v == 'x' || @.v =~ /.*.*.*.*x/)]",
                "$.a[?(/.*.*.*.*x/ =~ @.v)]",
                "$.a[?(!(@.v =~ /.*.*.*.*x/))]",
                "$.a[?(@.v == $..*..*)]",
                "$..*..*..*",
                "$..a..v",
                "$.a[0,0][0,0]",
                "$['a','a']['v','v']",
                "$..['a'" + ",'a'".repeat(57) + "].b",
                "$..['a'" + ",'a'".repeat(57) + "].*.b",
                "['a','b','c','d','e','f']",
                "$.a.length()",
                "$.concat($..*, $..*)",
                "$.a[?]",
                "",
                "a".repeat(1000))) {
            assertFalse(path, JsonPathUtil.isSupported(path));
            try {
                findFirstAsString(path, input);
                fail("Expected path to be rejected: " + path);
            } catch (JsonPathException ex) {
                // Expected
            }
        }
    }

    @Test(timeout = 10_000L)
    public void boundsEvaluationOfHostileDocuments() {
        String key = "k".repeat(500_000);
        try {
            findFirstAsString("$..x", "{\"" + key + "\":[" + "[],".repeat(150_000) + "[]]}");
            fail("Expected document to be rejected");
        } catch (JsonPathException ex) {
            // Expected
        }
        assertEquals(Optional.empty(), findFirstAsString("$..*.*.*", "[" + "[],".repeat(300_000) + "[]]"));
        try {
            findFirstAsString("$..*", "[".repeat(1_000_000));
            fail("Expected document to be rejected");
        } catch (JsonPathException ex) {
            // Expected
        }
    }

    @Test(timeout = 60_000L)
    public void boundsRepeatedVisits() {
        String longKeys = "\"" + "k".repeat(1000) + "\"";
        String objects = "{\"a\":{}},".repeat(100_000) + "{}";
        for (String input : ImmutableList.of(
                "{" + longKeys + ":[" + objects + "]}",
                "[".repeat(100) + objects + "]".repeat(100),
                "{\"a\":".repeat(100) + "[" + objects + "]" + "}".repeat(100),
                "[".repeat(200) + "\"\"," .repeat(300_000) + "\"\"" + "]".repeat(200))) {
            for (String path : ImmutableList.of(
                    "$..b",
                    "$..*",
                    "$..['a','a','a','a','a'].b",
                    "$..['a','a','a','a','a'].*.b",
                    "$.." + "*" + ".*".repeat(120) + ".b",
                    "$..*" + "[:]".repeat(80) + ".b",
                    "$..[?(@.a && @.a && @.a && @.a && @.a && @.a && @.a && @.a && @.a && @.a && @.a && @.b)].b")) {
                long start = System.nanoTime();
                String outcome;
                try {
                    outcome = findFirstAsString(path, input).toString();
                } catch (JsonPathException ex) {
                    outcome = ex.getMessage();
                }
                long tookMs = (System.nanoTime() - start) / 1_000_000;
                log.info("Took {}ms for {}: {}", tookMs, path, outcome);
                assertTrue("Took " + tookMs + "ms: " + path, tookMs < 5_000);
            }
        }
    }

    @Test(timeout = 10_000L)
    public void allowsDeepScanOfLargeDocument() {
        assertEquals(Optional.of("1"), findFirstAsString("$..id", "[" + "{\"a\":[]},".repeat(100_000) + "{\"id\":1}]"));
        assertEquals(Optional.of("1"), findFirstAsString("$..['id','key']", "[" + "{\"a\":[]},".repeat(100_000) + "{\"id\":1,\"key\":2}]"));
    }

    @Test(timeout = 1_000L)
    public void rejectsLongNumbers() {
        assertEquals(Optional.of("7".repeat(1000)), findFirstAsString("id", "{\"id\":" + "7".repeat(1000) + "}"));
        for (String number : ImmutableList.of(
                "7".repeat(1_000_000),
                "-" + "7".repeat(1_000_000),
                "1." + "7".repeat(1_000_000),
                "1e" + "7".repeat(1_000_000))) {
            try {
                findFirstAsString("id", "{\"id\":" + number + "}");
                fail("Expected document to be rejected");
            } catch (JsonPathException ex) {
                // Expected
            }
        }
    }

    @Test(timeout = 1_000L)
    public void reportsNumbersThatCannotBeCompared() {
        try {
            JsonPathUtil.Document document = JsonPathUtil.parse("{\"data\":[{\"id\":1e999999999}]}");
            assertEquals(Optional.empty(), document.findFirstAsString("$.data[?(@.id < 5)].id"));
        } catch (JsonPathException ex) {
            // Either is handled by the caller
        }
    }
}
