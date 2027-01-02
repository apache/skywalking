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

package org.apache.skywalking.oap.server.storage.plugin.jdbc.common;

import com.google.gson.JsonObject;
import lombok.Getter;
import lombok.Setter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.Layer;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.config.ConfigService;
import org.apache.skywalking.oap.server.core.profiling.trace.ProfileLanguageType;
import org.apache.skywalking.oap.server.core.storage.StorageData;
import org.apache.skywalking.oap.server.core.storage.StorageException;
import org.apache.skywalking.oap.server.core.storage.model.ColumnName;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.ModelColumn;
import org.apache.skywalking.oap.server.core.storage.model.ModelInstaller;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.core.storage.type.StorageDataComplexObject;
import org.apache.skywalking.oap.server.library.client.Client;
import org.apache.skywalking.oap.server.library.client.jdbc.hikaricp.JDBCClient;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.storage.plugin.jdbc.SQLBuilder;
import org.apache.skywalking.oap.server.storage.plugin.jdbc.TableMetaInfo;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static java.util.function.Predicate.not;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toCollection;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toSet;

/**
 * JDBC table installer, uses standard SQL to create tables, indices, and views.
 */
@Slf4j
public class JDBCTableInstaller extends ModelInstaller {
    public static final String ID_COLUMN = StorageData.ID;
    public static final String TABLE_COLUMN = "table_name";
    /**
     * Added to the period of the data keeper: the rest of the boot before its timer starts, and its first run until the
     * last table is created.
     */
    private static final int DATA_KEEPER_MARGIN_MINUTES = 10;

    public JDBCTableInstaller(Client client, ModuleManager moduleManager) {
        super(client, moduleManager);
    }

    /**
     * Also creates the tables of the next day if they are absent, when OAP boots shortly before that day. Otherwise the
     * data keeper creates them a day ahead, see {@code JDBCHistoryDeleteDAO}. But its first run is one period after the
     * boot. After midnight, it only creates the tables of the day that follows, and the new day would have none.
     */
    @Override
    public void whenCreating(final Model model, final StorageManipulationOpt opt) throws StorageException {
        final long now = System.currentTimeMillis();
        super.whenCreating(model, opt);
        if (opt.isBootInstall() && !deferDDLToInitNode(opt) && model.isTimeSeries() && isDataKeeperTooLate(now)) {
            createNextDayTable(model, TimeBucket.getTimeBucket(now + TimeUnit.DAYS.toMillis(1), DownSampling.Day));
        }
    }

    private void createNextDayTable(final Model model, final long nextDay) {
        try {
            // Many metrics share one table, so it is complete for most of them.
            final String table = TableHelper.getTable(model, nextDay);
            if (!((JDBCClient) client).tableExists(table) || lacksColumns(table, model.getColumns())) {
                createTable(model, nextDay, null);
                log.info("Model {}: installed table {} now, because OAP boots shortly before that day", model.getName(), table);
            }
        } catch (SQLException e) {
            // Not a reason to stop the boot: today's tables are there. Another OAP node that boots at the same time may
            // also have created this one.
            log.warn("Failed to create the table of {} for model {}", nextDay, model.getName(), e);
        }
    }

    private boolean isDataKeeperTooLate(final long now) {
        final ConfigService configService =
            moduleManager.find(CoreModule.NAME).provider().getService(ConfigService.class);
        // With the data keeper off, the user manages the tables.
        return configService.isEnableDataKeeperExecutor()
            && isNextDayWithin(now, configService.getDataKeeperExecutePeriod() + DATA_KEEPER_MARGIN_MINUTES);
    }

    static boolean isNextDayWithin(final long now, final int minutes) {
        return TimeBucket.getTimeBucket(now, DownSampling.Day)
            != TimeBucket.getTimeBucket(now + TimeUnit.MINUTES.toMillis(minutes), DownSampling.Day);
    }

    @Override
    @SneakyThrows
    public InstallInfo checkCompatible(Model model, StorageManipulationOpt opt) {
        InstallInfoJDBC installInfo = new InstallInfoJDBC(model);
        TableMetaInfo.addModel(model);

        final var table = TableHelper.getLatestTableForWrite(model);
        installInfo.setTableName(table);
        installInfo.setResourceType("table");
        installInfo.setResourceName(table);
        final var jdbcClient = (JDBCClient) client;
        if (!jdbcClient.tableExists(table)) {
            installInfo.setAllExist(false);
            return installInfo;
        }

        final var databaseColumns = getDatabaseColumns(table);
        final var isAnyColumnNotCreated =
            model
                .getColumns().stream()
                .map(ModelColumn::getColumnName)
                .map(ColumnName::getStorageName)
                .anyMatch(not(databaseColumns::contains));
        installInfo.setTableExist(true);
        installInfo.setAllColumnsExist(!isAnyColumnNotCreated);
        installInfo.setAllExist(!isAnyColumnNotCreated);
        if (!isAnyColumnNotCreated) {
            opt.recordOutcome("table", table, StorageManipulationOpt.Outcome.MATCHED,
                "every declared column is present (checked by name)");
        }
        return installInfo;
    }

    @Override
    @SneakyThrows
    public void install(Model model, InstallInfo info, StorageManipulationOpt opt) {
        final boolean addsColumnsToToday = model.isTimeSeries()
            && lacksColumns(TableHelper.getTable(model, todayTimeBucket()), model.getColumns());
        createTable(model, todayTimeBucket(), opt);
        if (addsColumnsToToday) {
            addColumnsToOtherDayTables(model, opt);
        }
    }

    /**
     * Adds the columns today's table lacked to the model's other existing day tables too: the ones within the TTL,
     * which still take writes, as a row goes to the table of its own time bucket and every insert names every column
     * (a late record, or one stored just after an upgrade near midnight), and tomorrow's, which the history-delete
     * job of the release before may have created. That job adds the columns to tomorrow's table too, but only one
     * {@code dataKeeperExecutePeriod} after boot, and not at all when the data keeper is off. Runs only when today's
     * table exists and lacks a column, the boot after a schema change, so a new install or a new day costs nothing.
     */
    private void addColumnsToOtherDayTables(final Model model, final StorageManipulationOpt opt) throws SQLException {
        final ConfigService configService =
            moduleManager.find(CoreModule.NAME).provider().getService(ConfigService.class);
        final int ttl = model.isRecord() ? configService.getRecordDataTTL() : configService.getMetricsDataTTL();
        final long now = System.currentTimeMillis();
        final long today = todayTimeBucket();
        final var jdbcClient = (JDBCClient) client;
        // -1 is tomorrow.
        for (int daysAgo = -1; daysAgo < ttl; daysAgo++) {
            final long timeBucket = TimeBucket.getTimeBucket(now - TimeUnit.DAYS.toMillis(daysAgo), DownSampling.Day);
            if (timeBucket != today && jdbcClient.tableExists(TableHelper.getTable(model, timeBucket))) {
                createTable(model, timeBucket, opt);
            }
        }
    }

    private boolean lacksColumns(final String table, final List<ModelColumn> columns) throws SQLException {
        if (!((JDBCClient) client).tableExists(table)) {
            return false;
        }
        final Set<String> databaseColumns = getDatabaseColumns(table);
        return columns.stream()
                      .map(ModelColumn::getColumnName)
                      .map(ColumnName::getStorageName)
                      .anyMatch(not(databaseColumns::contains));
    }

    @SneakyThrows
    public void createTable(Model model, long timeBucket) {
        createTable(model, timeBucket, null);
    }

    /**
     * Creates the model's table (and its additional tables) for the day of {@code timeBucket}, or adds the columns
     * they lack. Records each table's outcome on {@code opt}; {@code null} records nothing (the history-delete job
     * creating the next day's tables runs outside model installation).
     */
    private void createTable(final Model model, final long timeBucket,
                             final StorageManipulationOpt opt) throws SQLException {
        installTable(TableHelper.getTable(model, timeBucket), model.getColumns(), false, opt);
        createAdditionalTable(model, timeBucket, opt);
    }

    public void createAdditionalTable(Model model, long timeBucket) throws SQLException {
        createAdditionalTable(model, timeBucket, null);
    }

    private void createAdditionalTable(final Model model, final long timeBucket,
                                       final StorageManipulationOpt opt) throws SQLException {
        for (final var table : model.getSqlDBModelExtension().getAdditionalTables().values()) {
            installTable(TableHelper.getTable(table.getName(), timeBucket), table.getColumns(), true, opt);
        }
    }

    /**
     * Creates or extends one table and its indexes, then records what this call committed — on a failure too, since
     * a later statement failing doesn't undo an earlier one.
     */
    private void installTable(final String table, final List<ModelColumn> columns, final boolean isAdditionalTable,
                              final StorageManipulationOpt opt) throws SQLException {
        final TableChanges changes = new TableChanges();
        boolean completed = false;
        try {
            createOrUpdateTable(table, columns, isAdditionalTable, changes);
            createOrUpdateTableIndexes(table, columns, isAdditionalTable, changes);
            completed = true;
        } finally {
            changes.record(opt, isAdditionalTable ? "additionalTable" : "table", table, completed);
        }
    }

    private static long todayTimeBucket() {
        return TimeBucket.getTimeBucket(System.currentTimeMillis(), DownSampling.Day);
    }

    /**
     * What one call did to one table, filled as each statement succeeds.
     */
    private static final class TableChanges {
        private boolean created;
        private final List<String> addedColumns = new ArrayList<>();
        private final List<String> addedIndexes = new ArrayList<>();

        private void record(final StorageManipulationOpt opt, final String resourceType, final String table,
                            final boolean completed) {
            if (opt == null) {
                return;
            }
            if (created) {
                opt.recordOutcome(resourceType, table, StorageManipulationOpt.Outcome.CREATED,
                    completed ? null : "a later statement failed");
                return;
            }
            final List<String> parts = new ArrayList<>();
            if (!addedColumns.isEmpty()) {
                parts.add("adds columns " + addedColumns);
            }
            if (!addedIndexes.isEmpty()) {
                parts.add("adds indexes " + addedIndexes);
            }
            if (!parts.isEmpty()) {
                opt.recordOutcome(resourceType, table, StorageManipulationOpt.Outcome.UPDATED,
                    String.join("; ", parts) + (completed ? "" : "; a later statement failed"));
            } else if (completed) {
                opt.recordOutcome(resourceType, table, StorageManipulationOpt.Outcome.MATCHED, "nothing to add");
            }
        }
    }

    public String getColumnDefinition(ModelColumn column) {
        return getColumnDefinition(column, column.getType(), column.getGenericType());
    }

    protected String getColumnDefinition(ModelColumn column, Class<?> type, Type genericType) {
        final String storageName = column.getColumnName().getStorageName();
        if (Integer.class.equals(type) || int.class.equals(type) || Layer.class.equals(type) || ProfileLanguageType.class.equals(type)) {
            return storageName + " INT";
        } else if (Long.class.equals(type) || long.class.equals(type)) {
            return storageName + " BIGINT";
        } else if (Double.class.equals(type) || double.class.equals(type)) {
            return storageName + " DOUBLE";
        } else if (String.class.equals(type)) {
            return storageName + " VARCHAR(" + column.getLength() + ")";
        } else if (StorageDataComplexObject.class.isAssignableFrom(type)) {
            return storageName + " VARCHAR(20000)";
        } else if (byte[].class.equals(type)) {
            return storageName + " MEDIUMTEXT";
        } else if (JsonObject.class.equals(type)) {
            return storageName + " VARCHAR(" + column.getLength() + ")";
        } else if (List.class.isAssignableFrom(type)) {
            final Type elementType = ((ParameterizedType) genericType).getActualTypeArguments()[0];
            return getColumnDefinition(column, (Class<?>) elementType, elementType);
        } else {
            throw new IllegalArgumentException("Unsupported data type: " + type.getName());
        }
    }

    public void createOrUpdateTableIndexes(String table, List<ModelColumn> columns,
                                           boolean isAdditionalTable) throws SQLException {
        createOrUpdateTableIndexes(table, columns, isAdditionalTable, new TableChanges());
    }

    private void createOrUpdateTableIndexes(String table, List<ModelColumn> columns,
                                            boolean isAdditionalTable, TableChanges changes) throws SQLException {
        final var jdbcClient = (JDBCClient) client;

        // Additional table's id is a many-to-one relation to the main table's id,
        // and thus can not be primary key, but a simple index.
        if (isAdditionalTable) {
            final var index = "idx_" + Math.abs((table + "_" + JDBCTableInstaller.ID_COLUMN).hashCode());
            if (!jdbcClient.indexExists(table, index)) {
                createIndex(changes, index,
                    new SQLBuilder("CREATE INDEX ")
                        .append(index)
                        .append(" ON ").append(table)
                        .append("(")
                        .append(ID_COLUMN)
                        .append(")")
                );
            }
        }

        if (!isAdditionalTable) {
            final var index = "idx_" + Math.abs((table + "_" + JDBCTableInstaller.TABLE_COLUMN).hashCode());
            if (!jdbcClient.indexExists(table, index)) {
                createIndex(changes, index,
                    new SQLBuilder("CREATE INDEX ")
                        .append(index)
                        .append(" ON ")
                        .append(table)
                        .append("(")
                        .append(JDBCTableInstaller.TABLE_COLUMN)
                        .append(")")
                );
            }
        }

        final var columnsMissingIndex =
            columns
                .stream()
                .filter(ModelColumn::shouldIndex)
                .filter(it -> it.getLength() < 256)
                .map(ModelColumn::getColumnName)
                .map(ColumnName::getStorageName)
                .collect(toList());
        for (var column : columnsMissingIndex) {
            final var index = "idx_" + Math.abs((table + "_" + column).hashCode());
            if (!jdbcClient.indexExists(table, index)) {
                createIndex(changes, index,
                    new SQLBuilder("CREATE INDEX ")
                        .append(index)
                        .append(" ON ").append(table).append("(")
                        .append(column)
                        .append(")")
                );
            }
        }

        final var columnNames =
            columns
                .stream()
                .map(ModelColumn::getColumnName)
                .map(ColumnName::getStorageName)
                .collect(toSet());
        for (final var modelColumn : columns) {
            for (final var compositeIndex : modelColumn.getSqlDatabaseExtension().getIndices()) {
                final var multiColumns = Arrays.asList(compositeIndex.getColumns());
                // Don't create composite index on the additional table if it doesn't contain all needed columns.
                if (isAdditionalTable && !columnNames.containsAll(multiColumns)) {
                    continue;
                }
                final var index = "idx_" + Math.abs((table + "_" + String.join("_", multiColumns)).hashCode());
                if (jdbcClient.indexExists(table, index)) {
                    continue;
                }
                createIndex(changes, index,
                    new SQLBuilder("CREATE INDEX ")
                        .append(index)
                        .append(" ON ")
                        .append(table)
                        .append(multiColumns.stream().collect(joining(", ", " (", ")")))
                );
            }
        }
    }

    public void executeSQL(SQLBuilder sql) throws SQLException {
        final var c = (JDBCClient) client;
        c.execute(sql.toString());
    }

    private void createIndex(final TableChanges changes, final String index, final SQLBuilder sql) throws SQLException {
        executeSQL(sql);
        changes.addedIndexes.add(index);
    }

    @SneakyThrows
    public void createOrUpdateTable(String table, List<ModelColumn> columns, boolean isAdditionalTable) {
        createOrUpdateTable(table, columns, isAdditionalTable, new TableChanges());
    }

    /**
     * Creates {@code table}, or adds the columns it lacks. JDBC only ever adds: a column of another type or one
     * the model no longer declares is left as it is.
     */
    private void createOrUpdateTable(String table, List<ModelColumn> columns, boolean isAdditionalTable,
                                     TableChanges changes) throws SQLException {
        // Some SQL implementations don't have the syntax "alter table <table> add column if not exists",
        // we have to query the columns and filter out the existing ones.
        final var columnsToBeAdded = new ArrayList<>(columns);
        final var existingColumns = getDatabaseColumns(table);
        columnsToBeAdded.removeIf(it -> existingColumns.contains(it.getColumnName().getStorageName()));

        final var jdbcClient = (JDBCClient) client;
        if (!jdbcClient.tableExists(table)) {
            createTable(table, columnsToBeAdded, isAdditionalTable);
            changes.created = true;
        } else {
            updateTable(table, columnsToBeAdded, changes);
        }
    }

    protected Set<String> getDatabaseColumns(String table) throws SQLException {
        final var jdbcClient = (JDBCClient) client;
        return jdbcClient.getTableColumns(table);
    }

    private void updateTable(String table, List<ModelColumn> columns, TableChanges changes) throws SQLException {
        for (final ModelColumn column : columns) {
            executeSQL(new SQLBuilder("ALTER TABLE " + table + " ADD COLUMN " + getColumnDefinition(column) + "; "));
            changes.addedColumns.add(column.getColumnName().getStorageName());
        }
    }

    private void createTable(String table, List<ModelColumn> columns, boolean isAdditionalTable) throws SQLException {
        final var columnDefinitions = new ArrayList<String>();
        columnDefinitions.add(ID_COLUMN + " VARCHAR(512)" + (!isAdditionalTable ? " PRIMARY KEY" : ""));
        if (!isAdditionalTable) {
            columnDefinitions.add(TABLE_COLUMN + " VARCHAR(512)");
        }
        columns
            .stream()
            .map(this::getColumnDefinition)
            .collect(toCollection(() -> columnDefinitions));

        final var sql =
            new SQLBuilder("CREATE TABLE IF NOT EXISTS " + table)
                .append(columnDefinitions.stream().collect(joining(", ", " (", ");")));

        executeSQL(sql);
    }

    @Getter
    @Setter
    private static class InstallInfoJDBC extends InstallInfo {
        private String tableName;
        private boolean allColumnsExist;

        protected InstallInfoJDBC(Model model) {
            super(model);
        }

        @Override
        public String buildInstallInfoMsg() {
            return "InstallInfoJDBC{" +
                "modelName=" + getModelName() +
                ", modelType=" + getModelType() +
                ", timeSeries=" + isTimeSeries() +
                ", superDataset=" + isSuperDataset() +
                ", tableName=" + tableName +
                ", allResourcesExist=" + isAllExist() +
                " [tableExist=" + isTableExist() +
                ", allColumnsExist=" + allColumnsExist +
                "]}";
        }
    }
}
