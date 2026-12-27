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
import com.jayway.jsonpath.spi.json.JsonSmartJsonProvider;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
    private static final int MAX_DOCUMENT_PATH_LENGTH = 1024;
    /** Characters added to the path for each level besides the property name, e.g. ['name'] */
    private static final int DOCUMENT_PATH_LEVEL_OVERHEAD = 4;
    private static final int MAX_ALTERNATIVE_NAMES = 5;
    /**
     * Covers a deep scan over the largest response, but not combinations of selectors that visit the same values
     * over and over.
     */
    private static final int MAX_OPERATIONS = 5_000_000;
    /** Converting a number from and to text takes quadratic time */
    private static final int MAX_CONSECUTIVE_DIGITS = 1000;

    private static final String QUOTED = "(?:'(?:[^'\\\\]|\\\\.)*+'|\"(?:[^\"\\\\]|\\\\.)*+\")";
    private static final Pattern QUOTED_PATTERN = Pattern.compile(QUOTED);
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
     * Whether an expression is limited to property and index access, wildcards and simple comparisons. Regular
     * expression filters, functions, repeated deep scans and long lists of names are not supported. How often the
     * remaining ones visit a document is limited during evaluation.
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
        boolean hasAlternativeNames = false;
        int end = 0;
        Matcher matcher = SEGMENT.matcher(path);
        while (matcher.find()) {
            end = matcher.end();
            // Either of these multiplies the number of visited values each time it is repeated
            if (matcher.group("scan") != null && ++scans > 1) {
                return false;
            }
            if (matcher.group("names") != null) {
                if (hasAlternativeNames || countQuoted(matcher.group("names")) + 1 > MAX_ALTERNATIVE_NAMES) {
                    return false;
                }
                hasAlternativeNames = true;
            }
        }
        return end == path.length();
    }

    private static int countQuoted(String names) {
        return (int) QUOTED_PATTERN.matcher(names).results().count();
    }

    /**
     * @throws JsonPathException if the input cannot be parsed or is too expensive to evaluate
     */
    public static Document parse(String input) {
        checkDigits(input);
        Object root;
        try {
            root = new JsonSmartJsonProvider().parse(input);
        } catch (JsonPathException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new JsonPathException("Failed to parse document", ex);
        }
        checkPathLength(root, 0);
        return new Document(root);
    }

    /**
     * @throws JsonPathException if the path is not supported or cannot be evaluated
     */
    public static Optional<String> findFirstAsString(String jsonPath, String input) {
        return parse(input).findFirstAsString(jsonPath);
    }

    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    public static class Document {
        private final Object root;

        /**
         * @throws JsonPathException if the path is not supported or cannot be evaluated
         */
        public Optional<String> findFirstAsString(String jsonPath) {
            if (!isSupported(jsonPath)) {
                throw new InvalidPathException("Unsupported JsonPath expression: " + jsonPath);
            }
            BoundedJsonProvider jsonProvider = new BoundedJsonProvider();
            Configuration configuration = Configuration.builder()
                    .jsonProvider(jsonProvider)
                    .options(Option.ALWAYS_RETURN_LIST, Option.SUPPRESS_EXCEPTIONS)
                    .evaluationListener(found -> found.index() + 1 < MAX_RESULTS
                            ? EvaluationListener.EvaluationContinuation.CONTINUE
                            : EvaluationListener.EvaluationContinuation.ABORT)
                    .build();
            try {
                List<Object> results = JsonPath.compile(jsonPath.trim()).read(root, configuration);
                // The library swallows exceptions and returns an empty result instead
                jsonProvider.checkOperations();
                return findFirstString(results, jsonProvider);
            } catch (JsonPathException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                throw new JsonPathException("Failed to evaluate JsonPath expression: " + jsonPath, ex);
            }
        }
    }

    private static class BoundedJsonProvider extends JsonSmartJsonProvider {
        private int operations = 0;

        private void countOperation() {
            operations++;
            checkOperations();
        }

        private void checkOperations() {
            if (operations > MAX_OPERATIONS) {
                throw new JsonPathException("JsonPath expression takes too long to evaluate");
            }
        }

        @Override
        public boolean isArray(Object obj) {
            countOperation();
            return super.isArray(obj);
        }

        @Override
        public boolean isMap(Object obj) {
            countOperation();
            return super.isMap(obj);
        }

        @Override
        public Object getArrayIndex(Object obj, int idx) {
            countOperation();
            return super.getArrayIndex(obj, idx);
        }

        @Override
        public Object getMapValue(Object obj, String key) {
            countOperation();
            return super.getMapValue(obj, key);
        }
    }

    private static void checkDigits(String input) {
        int consecutive = 0;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            consecutive = c >= '0' && c <= '9' ? consecutive + 1 : 0;
            if (consecutive > MAX_CONSECUTIVE_DIGITS) {
                throw new JsonPathException("Document contains a number that is too long");
            }
        }
    }

    /** Recursion is bounded by the maximum nesting the parser accepts */
    private static void checkPathLength(Object value, int length) {
        if (length > MAX_DOCUMENT_PATH_LENGTH) {
            throw new JsonPathException("Document property names are too long");
        }
        if (value instanceof List<?>) {
            for (Object item : (List<?>) value) {
                checkPathLength(item, length + DOCUMENT_PATH_LEVEL_OVERHEAD);
            }
        } else if (value instanceof Map<?, ?>) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                checkPathLength(entry.getValue(),
                        length + String.valueOf(entry.getKey()).length() + DOCUMENT_PATH_LEVEL_OVERHEAD);
            }
        }
    }

    private static Optional<String> findFirstString(Object value, BoundedJsonProvider jsonProvider) {
        jsonProvider.countOperation();
        Collection<?> values;
        if (value == null) {
            return Optional.empty();
        } else if (value instanceof List<?>) {
            values = (List<?>) value;
        } else if (value instanceof Map<?, ?>) {
            values = ((Map<?, ?>) value).values();
        } else {
            return Optional.of(value.toString()).filter(not(Strings::isNullOrEmpty));
        }
        for (Object item : values) {
            Optional<String> found = findFirstString(item, jsonProvider);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }
}
