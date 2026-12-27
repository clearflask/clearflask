// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.mysql;

import com.google.common.base.Charsets;
import com.google.common.base.Throwables;
import com.google.common.collect.ImmutableList;
import com.google.common.hash.Hashing;
import com.google.common.primitives.Ints;
import com.google.inject.Module;
import com.google.inject.*;
import com.google.inject.name.Named;
import com.smotana.clearflask.api.model.HistogramInterval;
import com.smotana.clearflask.api.model.HistogramResponse;
import com.smotana.clearflask.api.model.HistogramResponsePoints;
import com.smotana.clearflask.api.model.Hits;
import com.smotana.clearflask.store.elastic.ElasticUtil.ConfigSearch;
import com.smotana.clearflask.store.impl.DynamoElasticIdeaStore.SearchIdeasConditions;
import com.smotana.clearflask.util.MathUtil;
import com.smotana.clearflask.util.ServerSecret;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;
import org.jooq.*;
import org.jooq.exception.DataAccessException;
import org.jooq.exception.SQLStateClass;
import org.jooq.impl.DSL;

import javax.annotation.Nullable;
import java.io.Reader;
import java.io.StringReader;
import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.smotana.clearflask.store.mysql.DefaultMysqlProvider.ID_MAX_LENGTH;

@Slf4j
@Singleton
public class MysqlUtil {
    @Inject
    private Provider<DSLContext> mysql;
    @Inject
    @Named("cursor")
    private ServerSecret serverSecretCursor;

    private final Pattern similarTextExtractor = Pattern.compile("(\\w{2,})", Pattern.UNICODE_CHARACTER_CLASS);

    /** Fits a user ID into the column holding the author of a post or comment. Longer ones came from imported content. */
    public static String toAuthorUserId(String userId) {
        return userId == null || userId.length() <= ID_MAX_LENGTH
                ? userId : Hashing.sha256().hashString(userId, Charsets.UTF_8).toString().substring(0, ID_MAX_LENGTH);
    }

    @SafeVarargs
    public final Condition similarToCondition(String text, TableField<?, String>... fields) {
        String textTrimmed = text.trim();
        if (textTrimmed.isEmpty()) {
            return DSL.noCondition();
        }
        Matcher matcher = similarTextExtractor.matcher(textTrimmed);
        Condition condition = DSL.noCondition();
        int words = 0;
        while (matcher.find() && ++words <= 6) {
            condition = condition.or(anyContains(matcher.group(1), fields));
        }
        // Nothing but short words or symbols
        return words == 0 ? anyContains(textTrimmed, fields) : condition;
    }

    private Condition anyContains(String text, TableField<?, String>... fields) {
        return Arrays.stream(fields)
                .map(field -> (Condition) field.contains(text))
                .reduce(DSL.noCondition(), Condition::or);
    }

    public CompletionStage<Integer> sequentialBatch(Queries queries) {
        @NotNull Query[] qs = queries.queries();
        if (qs.length <= 0) {
            return CompletableFuture.completedFuture(0);
        }
        CompletionStage<Integer> completionStage = qs[0].executeAsync();
        for (int i = 1; i < qs.length; i++) {
            Query nextQuery = qs[i];
            completionStage = completionStage.thenComposeAsync(count -> nextQuery.executeAsync());
        }
        return completionStage;
    }

    /**
     * Transaction was rolled back because of another one and may be tried again.
     */
    public boolean isDeadlock(Throwable th) {
        return Throwables.getCausalChain(th).stream()
                .anyMatch(cause -> cause instanceof DataAccessException
                        && SQLStateClass.C40_TRANSACTION_ROLLBACK.equals(((DataAccessException) cause).sqlStateClass()));
    }

    public void createIndexIfNotExists(CreateIndexIncludeStep query) {
        try {
            query.execute();
        } catch (DataAccessException ex) {
            Optional<String> causeSqlExMessageOpt = Optional.ofNullable(ex.getCause(SQLSyntaxErrorException.class))
                    .map(SQLException::getMessage);
            @Nullable SQLStateClass sqlStateClass = ex.sqlStateClass();
            if (SQLStateClass.C42_SYNTAX_ERROR_OR_ACCESS_RULE_VIOLATION.equals(sqlStateClass)
                    && causeSqlExMessageOpt.filter(msg -> msg.contains("Duplicate key name")).isPresent()) {
                log.debug("Index already exists: {}", ex.getMessage());
            } else {
                throw new RuntimeException("Failed to create index with SQL cause " + Optional.ofNullable(sqlStateClass) + " msg " + causeSqlExMessageOpt, ex);
            }
        }
    }

    public void createFunctionIfNotExists(MysqlCustomFunction fun) {
        try {
            mysql.get().connection(connection -> {
                try (Reader sourceReader = new StringReader(fun.getSource())) {
                    new ScriptRunner(connection, false, true)
                            .runScript(sourceReader);
                }
            });
        } catch (DataAccessException ex) {
            Optional<String> causeSqlSyntaxExMessageOpt = Optional.ofNullable(ex.getCause(SQLSyntaxErrorException.class))
                    .map(SQLException::getMessage);
            @Nullable SQLStateClass sqlStateClass = ex.sqlStateClass();
            if ((SQLStateClass.C42_SYNTAX_ERROR_OR_ACCESS_RULE_VIOLATION.equals(sqlStateClass)
                    || SQLStateClass.NONE.equals(sqlStateClass))
                    && causeSqlSyntaxExMessageOpt.filter(msg -> msg.contains("already exists")).isPresent()) {
                log.debug("Function already exists: {}", ex.getMessage());
            } else {
                throw new RuntimeException("Failed to create function with SQL cause " + Optional.ofNullable(sqlStateClass) + " msg " + causeSqlSyntaxExMessageOpt, ex);
            }
        }
    }

    @SneakyThrows
    public <R extends org.jooq.Record> HistogramResponse histogram(
            Table<R> table,
            Condition projectIdCondition,
            Field<Instant> aggregateFieldName,
            Optional<LocalDate> startOpt,
            Optional<LocalDate> endOpt,
            Optional<HistogramInterval> intervalOpt,
            Optional<SearchIdeasConditions> searchIdeasOpt) {
        Function<LocalDate, LocalDate> toIntervalStart;
        switch (intervalOpt.orElse(HistogramInterval.DAY)) {
            case YEAR:
                toIntervalStart = date -> date.withDayOfYear(1);
                break;
            case QUARTER:
                toIntervalStart = date -> date.with(date.getMonth().firstMonthOfQuarter()).withDayOfMonth(1);
                break;
            case MONTH:
                toIntervalStart = date -> date.withDayOfMonth(1);
                break;
            case WEEK:
                toIntervalStart = date -> date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                break;
            case DAY:
            default:
                toIntervalStart = Function.identity();
                break;
        }

        Optional<Condition> startBoundOpt = startOpt.map(start -> start
                        .atStartOfDay(ZoneOffset.UTC)
                        .toInstant())
                .map(aggregateFieldName::greaterOrEqual);
        Optional<Condition> endBoundOpt = endOpt.map(end -> end
                        .plusDays(1)
                        .atStartOfDay(ZoneOffset.UTC)
                        .toInstant())
                .map(aggregateFieldName::lessThan);
        HistogramResponse.HistogramResponseBuilder histogramBuilder = HistogramResponse.builder();


        CompletionStage<Void> pointsCompletionStage = mysql.get().select(
                        DSL.year(aggregateFieldName),
                        DSL.month(aggregateFieldName),
                        DSL.day(aggregateFieldName),
                        DSL.countDistinct(table.getPrimaryKey().getFieldsArray()))
                .from(table)
                .where(projectIdCondition, and(
                        searchIdeasOpt.map(SearchIdeasConditions::getConditions),
                        searchIdeasOpt.map(SearchIdeasConditions::getConditionsRange),
                        startBoundOpt,
                        endBoundOpt))
                .groupBy(
                        DSL.year(aggregateFieldName),
                        DSL.month(aggregateFieldName),
                        DSL.day(aggregateFieldName))
                .fetchAsync()
                .thenAcceptAsync(result -> histogramBuilder.points(result.stream()
                        .collect(Collectors.groupingBy(
                                record -> toIntervalStart.apply(LocalDate.of(record.component1(), record.component2(), record.component3())),
                                TreeMap::new,
                                Collectors.summingLong(record -> record.component4().longValue())))
                        .entrySet().stream()
                        .map(entry -> new HistogramResponsePoints(entry.getKey(), entry.getValue()))
                        .collect(ImmutableList.toImmutableList())));

        CompletionStage<Void> hitsCompletionStage = mysql.get().select(
                        DSL.countDistinct(table.getPrimaryKey().getFieldsArray()))
                .from(table)
                .where(projectIdCondition, and(searchIdeasOpt.map(SearchIdeasConditions::getConditions)))
                .fetchAsync()
                .thenAcceptAsync(result -> histogramBuilder.hits(
                        new Hits(result.get(0).component1().longValue(), null)));

        CompletionStageUtil.toSettableFuture(pointsCompletionStage, hitsCompletionStage).get();
        return histogramBuilder.build();
    }

    @SafeVarargs
    public final Condition and(Optional<Condition>... conditions) {
        return Arrays.stream(conditions)
                .filter(Optional::isPresent)
                .map(Optional::get)
                .reduce(DSL.noCondition(), Condition::and);
    }

    public Condition and(Condition... conditions) {
        return Arrays.stream(conditions)
                .reduce(DSL.noCondition(), Condition::and);
    }

    public Condition and(Collection<Condition> conditions) {
        return conditions.stream()
                .reduce(DSL.noCondition(), Condition::and);
    }

    public int offset(Optional<String> cursorOpt) {
        return cursorOpt
                .map(serverSecretCursor::decryptString)
                .map(Ints::tryParse)
                .filter(Objects::nonNull)
                .orElse(0);
    }

    public int pageSizeMax(ConfigSearch configSearch, Optional<Integer> sizeOpt) {
        if (sizeOpt.isPresent()) {
            return MathUtil.minmax(1, sizeOpt.get(), configSearch.pageSizeMax());
        } else {
            return configSearch.pageSizeDefault();
        }
    }

    public Optional<String> nextCursor(ConfigSearch configSearch, Optional<String> cursorOpt, Optional<Integer> sizeOpt, int resultSize) {
        int limit = pageSizeMax(configSearch, sizeOpt);
        int offset = offset(cursorOpt);
        return resultSize < limit
                ? Optional.empty()
                : Optional.of(String.valueOf(offset + limit))
                .map(serverSecretCursor::encryptString);
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(MysqlUtil.class).asEagerSingleton();
            }
        };
    }
}
