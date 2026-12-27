// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.base.Strings;
import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.EvaluationListener;
import com.jayway.jsonpath.InvalidPathException;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.JsonPathException;
import com.jayway.jsonpath.Option;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.google.common.base.Predicates.not;

/**
 * Evaluates JsonPath expressions written by project admins against responses from servers of their choosing, so
 * neither side can be trusted to be cheap to evaluate.
 */
@Slf4j
public class JsonPathUtil {

    private static final int MAX_PATH_LENGTH = 256;
    /** Only the first non-empty value is used */
    private static final int MAX_RESULTS = 1000;
    /** The evaluator builds the full path of every value it visits */
    private static final int MAX_DOCUMENT_PATH_LENGTH = 4096;

    private static final String QUOTED = "(?:'(?:[^'\\\\]|\\\\.)*+'|\"(?:[^\"\\\\]|\\\\.)*+\")";
    private static final String NAME = "[^\\s.\\[\\]()'\"*?,]++";
    private static final String FILTER_NAME = "[^\\s.\\[\\]()'\"*?,=!<>~&|/@$]++";
    private static final String FILTER_CONDITION = "\\s*@(?:\\." + FILTER_NAME + "|\\[" + QUOTED + "])++"
            + "\\s*(?:(?:==|!=|<=|>=|<|>)\\s*(?:" + QUOTED + "|true|false|null|-?\\d++(?:\\.\\d++)?)\\s*)?";
    private static final Pattern SEGMENT = Pattern.compile("\\G(?:"
            + "(?<scan>\\.\\.)(?:" + NAME + "|\\*|(?=\\[))"
            + "|\\.(?:" + NAME + "|\\*)"
            + "|\\.?\\[\\s*(?:\\*|-?\\d+|-?\\d*:(?:-?\\d+)?|" + QUOTED + "(?<names>(?:\\s*,\\s*" + QUOTED + ")++)?)\\s*]"
            + "|\\.?\\[\\s*\\?\\(" + FILTER_CONDITION + "(?:(?:&&|\\|\\|)" + FILTER_CONDITION + ")*+\\)\\s*]"
            + ")");

    /**
     * Whether an expression is limited to property and index access, wildcards and simple comparisons. Each of these
     * takes time linear to the size of the document. Regular expression filters, functions and repeated deep scans do
     * not.
     */
    public static boolean isSupported(String jsonPath) {
        String path = jsonPath.trim();
        if (path.isEmpty() || path.length() > MAX_PATH_LENGTH) {
            return false;
        }
        if (path.startsWith("$")) {
            path = path.substring(1);
        } else if (!path.startsWith("[") && !path.startsWith(".")) {
            path = "." + path;
        }
        int scans = 0;
        int multipleNames = 0;
        int end = 0;
        Matcher matcher = SEGMENT.matcher(path);
        while (matcher.find()) {
            end = matcher.end();
            // Either of these multiplies the number of visited values each time it is repeated
            if (matcher.group("scan") != null && ++scans > 1
                    || matcher.group("names") != null && ++multipleNames > 1) {
                return false;
            }
        }
        return end == path.length();
    }

    /**
     * @throws JsonPathException if the path is not supported or cannot be evaluated
     */
    public static Optional<String> findFirstAsString(String jsonPath, String input) {
        if (!isSupported(jsonPath)) {
            throw new InvalidPathException("Unsupported JsonPath expression: " + jsonPath);
        }
        Configuration configuration = Configuration.builder()
                .options(Option.ALWAYS_RETURN_LIST, Option.SUPPRESS_EXCEPTIONS)
                .evaluationListener(found -> found.index() + 1 < MAX_RESULTS
                        ? EvaluationListener.EvaluationContinuation.CONTINUE
                        : EvaluationListener.EvaluationContinuation.ABORT)
                .build();
        Object document = configuration.jsonProvider().parse(input);
        checkPathLength(document, 0);
        return extractStrings(JsonPath.compile(jsonPath.trim()).<List<Object>>read(document, configuration)
                .stream())
                .filter(not(Strings::isNullOrEmpty))
                .findFirst();
    }

    /** Recursion is bounded by the maximum nesting the parser accepts */
    private static void checkPathLength(Object value, int length) {
        if (length > MAX_DOCUMENT_PATH_LENGTH) {
            throw new JsonPathException("Document property names are too long");
        }
        if (value instanceof List<?>) {
            for (Object item : (List<?>) value) {
                checkPathLength(item, length);
            }
        } else if (value instanceof Map<?, ?>) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                checkPathLength(entry.getValue(), length + String.valueOf(entry.getKey()).length());
            }
        }
    }

    public static Stream<String> extractStrings(Stream<?> result) {
        return result.flatMap(o -> {
            if (o == null) {
                return Stream.of();
            } else if (o instanceof List<?>) {
                return extractStrings(((List<?>) o).stream());
            } else if (o instanceof Map<?, ?>) {
                return extractStrings(((Map<?, ?>) o).values().stream());
            } else {
                return Stream.of(o.toString());
            }
        });
    }
}
