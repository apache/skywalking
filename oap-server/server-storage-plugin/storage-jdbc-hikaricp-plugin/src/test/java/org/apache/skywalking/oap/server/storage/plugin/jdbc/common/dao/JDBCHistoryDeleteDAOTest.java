/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package org.apache.skywalking.oap.server.storage.plugin.jdbc.common.dao;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.metrics.CPMMetrics;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.model.BanyanDBExtension;
import org.apache.skywalking.oap.server.core.storage.model.BanyanDBModelExtension;
import org.apache.skywalking.oap.server.core.storage.model.ColumnName;
import org.apache.skywalking.oap.server.core.storage.model.ElasticSearchModelExtension;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.ModelColumn;
import org.apache.skywalking.oap.server.core.storage.model.SQLDatabaseExtension;
import org.apache.skywalking.oap.server.core.storage.model.SQLDatabaseModelExtension;
import org.apache.skywalking.oap.server.library.client.jdbc.hikaricp.JDBCClient;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.storage.plugin.jdbc.common.JDBCTableInstaller;
import org.apache.skywalking.oap.server.storage.plugin.jdbc.common.TableHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The tables of a day have to exist before its data comes: every insert names the table of its own day, and fails
 * without it. The database of this test is a map of the tables to their columns, filled by the statements of the real
 * {@link JDBCTableInstaller}.
 */
class JDBCHistoryDeleteDAOTest {
    private static final Duration PERIOD = Duration.ofMinutes(5);
    private static final Pattern CREATE_TABLE = Pattern.compile("CREATE TABLE IF NOT EXISTS (\\w+) \\((.*)\\);");
    private static final Pattern ADD_COLUMN = Pattern.compile("ALTER TABLE (\\w+) ADD COLUMN (\\w+) .*");

    // Both are stored in metrics_cpm, with different columns.
    private final Model serviceCpm = model("service_cpm", "entity_id");
    private final Model endpointCpm = model("endpoint_cpm", "entity_id", "service_id");

    private final Map<String, Set<String>> tables = new TreeMap<>();
    private final List<String> statements = new ArrayList<>();
    private boolean readOnly;
    private LocalDateTime now;
    private JDBCClient client;
    private JDBCHistoryDeleteDAO dao;

    @BeforeEach
    void setUp() throws Exception {
        client = mock(JDBCClient.class, Answers.RETURNS_DEEP_STUBS);
        when(client.tableExists(anyString())).thenAnswer(i -> tables.containsKey(i.<String>getArgument(0)));
        when(client.getTableColumns(anyString())).thenAnswer(i -> tables.getOrDefault(i.<String>getArgument(0), Set.of()));
        when(client.indexExists(anyString(), anyString())).thenReturn(false);
        doAnswer(i -> {
            execute(i.getArgument(0));
            return null;
        }).when(client).execute(anyString());
        final Clock clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(i -> now.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
        dao = new JDBCHistoryDeleteDAO(
            client, mock(TableHelper.class), new JDBCTableInstaller(client, mock(ModuleManager.class)), clock);

        // The boot creates the tables of the day it runs in.
        tables.put("metrics_cpm_20261230", new TreeSet<>(Set.of("id", "table_name", "entity_id", "service_id")));
    }

    @Test
    void createsTheTablesOfTheDayTheOAPStartedJustBefore() {
        // Booted at 23:57, so the first run is after midnight.
        now = LocalDateTime.of(2026, 12, 31, 0, 2);

        dao.deleteHistory(serviceCpm, "time_bucket", 7);
        dao.deleteHistory(endpointCpm, "time_bucket", 7);

        assertEquals(Set.of("metrics_cpm_20261230", "metrics_cpm_20261231", "metrics_cpm_20270101"), tables.keySet());
        assertEquals(tables.get("metrics_cpm_20261230"), tables.get("metrics_cpm_20261231"));
        assertEquals(tables.get("metrics_cpm_20261230"), tables.get("metrics_cpm_20270101"));
    }

    @Test
    void createsTheTablesOfEveryDayOnce() {
        now = LocalDateTime.of(2026, 12, 30, 12, 0);

        final LocalDateTime end = now.plusDays(2);
        for (; now.isBefore(end); now = now.plus(PERIOD)) {
            dao.createDayTables(serviceCpm);
        }

        assertEquals(
            Set.of("metrics_cpm_20261230", "metrics_cpm_20261231", "metrics_cpm_20270101", "metrics_cpm_20270102"),
            tables.keySet());
        // indexExists always answers no here, so a second run on the same day would repeat the statements of the indexes.
        assertEquals(Set.copyOf(statements).size(), statements.size());
    }

    @Test
    void addsNoIndexToTheTableInUse() {
        now = LocalDateTime.of(2026, 12, 30, 12, 0);

        dao.createDayTables(serviceCpm);

        assertEquals(List.of(), statements.stream().filter(sql -> sql.contains("20261230")).collect(Collectors.toList()));
    }

    @Test
    void createsTheTablesAsSoonAsTheDatabaseAllowsItAgain() {
        now = LocalDateTime.of(2026, 12, 30, 12, 0);
        readOnly = true;
        assertThrows(SQLException.class, () -> dao.createDayTables(serviceCpm));

        now = LocalDateTime.of(2026, 12, 31, 0, 2);
        readOnly = false;
        dao.createDayTables(serviceCpm);

        assertEquals(Set.of("metrics_cpm_20261230", "metrics_cpm_20261231", "metrics_cpm_20270101"), tables.keySet());
    }

    @Test
    void createsTheTablesWhenAnExpiredOneCannotBeDropped() throws Exception {
        now = LocalDateTime.of(2026, 12, 30, 12, 0);
        final ResultSet expired = mock(ResultSet.class);
        when(expired.next()).thenReturn(true, false);
        when(expired.getString("TABLE_NAME")).thenReturn("metrics_cpm_20261201");
        when(client.getConnection().getMetaData().getTables(any(), any(), anyString(), any())).thenReturn(expired);
        when(client.executeUpdate(contains("metrics_cpm_20261201")))
            .thenThrow(new SQLException("other objects depend on it"));

        assertThrows(SQLException.class, () -> dao.deleteHistory(serviceCpm, "time_bucket", 7));

        assertEquals(Set.of("metrics_cpm_20261230", "metrics_cpm_20261231"), tables.keySet());
    }

    @Test
    void createDayTablesDeletesNothing() throws Exception {
        now = LocalDateTime.of(2026, 12, 30, 12, 0);

        dao.createDayTables(serviceCpm);

        verify(client, never()).executeUpdate(anyString());
    }

    private void execute(final String sql) throws SQLException {
        if (readOnly) {
            throw new SQLException("the database is read-only");
        }
        statements.add(sql);
        final Matcher create = CREATE_TABLE.matcher(sql);
        if (create.matches()) {
            final Set<String> columns = new TreeSet<>();
            for (final String column : create.group(2).split(", ")) {
                columns.add(column.split(" ")[0]);
            }
            tables.put(create.group(1), columns);
        }
        final Matcher addColumn = ADD_COLUMN.matcher(sql);
        if (addColumn.matches()) {
            tables.get(addColumn.group(1)).add(addColumn.group(2));
        }
    }

    private static Model model(final String name, final String... columns) {
        final List<ModelColumn> modelColumns = new ArrayList<>();
        for (final String column : columns) {
            modelColumns.add(new ModelColumn(
                new ColumnName(column(column)), String.class, String.class, false, false, 100,
                new SQLDatabaseExtension(), null, mock(BanyanDBExtension.class)));
        }
        return new Model(
            name, modelColumns, 1, DownSampling.Minute, false, CPMMetrics.class, false,
            new SQLDatabaseModelExtension(), new BanyanDBModelExtension(), new ElasticSearchModelExtension());
    }

    private static Column column(final String name) {
        final Column column = mock(Column.class);
        when(column.name()).thenReturn(name);
        return column;
    }
}
