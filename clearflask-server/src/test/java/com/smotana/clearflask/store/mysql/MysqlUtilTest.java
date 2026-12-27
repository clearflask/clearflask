// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.mysql;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.name.Names;
import com.smotana.clearflask.api.model.HistogramInterval;
import com.smotana.clearflask.api.model.HistogramResponsePoints;
import com.smotana.clearflask.store.mysql.model.tables.JooqIdea;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.ServerSecret;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record4;
import org.jooq.Result;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;

public class MysqlUtilTest extends AbstractTest {

    @Inject
    private MysqlUtil mysqlUtil;

    private final List<String> selects = new CopyOnWriteArrayList<>();

    @Override
    protected void configure() {
        super.configure();
        DSLContext create = DSL.using(SQLDialect.MYSQL);
        bind(DSLContext.class).toInstance(DSL.using(new MockConnection(ctx -> {
            selects.add(ctx.sql());
            if (!ctx.sql().contains("group by")) {
                Field<Integer> count = DSL.field("count", Integer.class);
                Result<org.jooq.Record1<Integer>> result = create.newResult(count);
                result.add(create.newRecord(count).values(10));
                return new MockResult[]{new MockResult(1, result)};
            }
            Field<Integer> year = DSL.field("year", Integer.class);
            Field<Integer> month = DSL.field("month", Integer.class);
            Field<Integer> day = DSL.field("day", Integer.class);
            Field<Integer> count = DSL.field("count", Integer.class);
            Result<Record4<Integer, Integer, Integer, Integer>> result = create.newResult(year, month, day, count);
            // Same day of month and same month of different years
            result.add(create.newRecord(year, month, day, count).values(2025, 5, 14, 1));
            result.add(create.newRecord(year, month, day, count).values(2026, 5, 12, 2));
            result.add(create.newRecord(year, month, day, count).values(2026, 5, 14, 3));
            result.add(create.newRecord(year, month, day, count).values(2026, 6, 14, 4));
            return new MockResult[]{new MockResult(result.size(), result)};
        }), SQLDialect.MYSQL));
        bind(ServerSecret.class).annotatedWith(Names.named("cursor")).toInstance(mock(ServerSecret.class));
        install(MysqlUtil.module());
    }

    @Test(timeout = 10_000L)
    public void histogramKeepsPeriodsApart() {
        ImmutableMap.<HistogramInterval, List<HistogramResponsePoints>>builder()
                .put(HistogramInterval.DAY, ImmutableList.of(point(2025, 5, 14, 1), point(2026, 5, 12, 2), point(2026, 5, 14, 3), point(2026, 6, 14, 4)))
                .put(HistogramInterval.WEEK, ImmutableList.of(point(2025, 5, 12, 1), point(2026, 5, 11, 5), point(2026, 6, 8, 4)))
                .put(HistogramInterval.MONTH, ImmutableList.of(point(2025, 5, 1, 1), point(2026, 5, 1, 5), point(2026, 6, 1, 4)))
                .put(HistogramInterval.QUARTER, ImmutableList.of(point(2025, 4, 1, 1), point(2026, 4, 1, 9)))
                .put(HistogramInterval.YEAR, ImmutableList.of(point(2025, 1, 1, 1), point(2026, 1, 1, 9)))
                .build()
                .forEach((interval, points) -> assertEquals(points, mysqlUtil.histogram(
                        JooqIdea.IDEA, DSL.noCondition(), JooqIdea.IDEA.CREATED,
                        Optional.empty(), Optional.empty(), Optional.of(interval), Optional.empty()).getPoints()));
        String groupBy = selects.stream().filter(sql -> sql.contains("group by")).findAny().get().replaceAll("(?s).*group by", "");
        for (String part : ImmutableList.of("year", "month", "day")) {
            assertTrue(groupBy, groupBy.contains(part));
        }
    }

    private static HistogramResponsePoints point(int year, int month, int day, long count) {
        return new HistogramResponsePoints(LocalDate.of(year, month, day), count);
    }

    @Test(timeout = 10_000L)
    public void searchTextInAnyLanguage() {
        assertTrue(condition("\u043f\u0440\u0438\u0432\u0435\u0442"), condition("\u043f\u0440\u0438\u0432\u0435\u0442").contains("\u043f\u0440\u0438\u0432\u0435\u0442"));
        assertTrue(condition("C++"), condition("C++").contains("C++"));
        assertTrue(condition("a_b"), condition("a_b").contains("'_', '!_'"));
        assertTrue(condition(" % "), condition(" % ").contains("replace('%', '!', '!!')"));
        assertEquals(DSL.using(SQLDialect.MYSQL).renderInlined(DSL.noCondition()), condition("  "));
    }

    private String condition(String text) {
        Condition condition = mysqlUtil.similarToCondition(text, JooqIdea.IDEA.TITLE, JooqIdea.IDEA.DESCRIPTION);
        return DSL.using(SQLDialect.MYSQL).renderInlined(condition);
    }
}
