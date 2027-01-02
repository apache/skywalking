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

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.RunningMode;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.Stream;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.analysis.worker.ManagementStreamProcessor;
import org.apache.skywalking.oap.server.core.config.ConfigService;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.StorageData;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.Storage;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.core.storage.model.StorageModels;
import org.apache.skywalking.oap.server.core.storage.type.Convert2Entity;
import org.apache.skywalking.oap.server.core.storage.type.Convert2Storage;
import org.apache.skywalking.oap.server.core.storage.type.StorageBuilder;
import org.apache.skywalking.oap.server.library.client.jdbc.hikaricp.JDBCClient;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.joda.time.DateTime;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A boot shortly before midnight creates the tables of the next day, because the first run of the data keeper is too
 * late for them.
 */
class JDBCTableInstallerNextDayTest {
    private static final String TABLE = "jdbc_installer_next_day_test";
    /**
     * With this period, the first run of the data keeper is on the next day, whenever this test runs.
     */
    private static final int A_DAY_IN_MINUTES = 24 * 60;

    private static MockedStatic<DefaultScopeDefine> DEFAULT_SCOPE_DEFINE_MOCKED_STATIC;

    private JDBCClient client;
    private ModuleManager moduleManager;
    private ConfigService configService;
    private final List<String> statements = new ArrayList<>();

    @BeforeAll
    static void setup() {
        DEFAULT_SCOPE_DEFINE_MOCKED_STATIC = mockStatic(DefaultScopeDefine.class);
        DEFAULT_SCOPE_DEFINE_MOCKED_STATIC.when(() -> DefaultScopeDefine.nameOf(-1)).thenReturn("any");
    }

    @AfterAll
    static void tearDown() {
        DEFAULT_SCOPE_DEFINE_MOCKED_STATIC.close();
    }

    @BeforeEach
    void mockStorage() throws Exception {
        // The installer reads the clock itself, so no test may run across midnight.
        final DateTime now = new DateTime();
        final long untilMidnight = now.withTimeAtStartOfDay().plusDays(1).getMillis() - now.getMillis();
        if (untilMidnight < 10_000) {
            Thread.sleep(untilMidnight);
        }
        client = mock(JDBCClient.class);
        moduleManager = mock(ModuleManager.class);
        final ModuleProviderHolder coreHolder = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder coreServices = mock(ModuleServiceHolder.class);
        configService = mock(ConfigService.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(coreHolder);
        when(coreHolder.provider()).thenReturn(coreServices);
        when(coreServices.getService(ConfigService.class)).thenReturn(configService);
        when(configService.isEnableDataKeeperExecutor()).thenReturn(true);
        when(configService.getDataKeeperExecutePeriod()).thenReturn(A_DAY_IN_MINUTES);
        when(client.getTableColumns(anyString())).thenReturn(Set.of());
        when(client.indexExists(anyString(), anyString())).thenReturn(true);
        doAnswer(i -> statements.add(i.getArgument(0))).when(client).execute(anyString());
    }

    @AfterEach
    void resetRunningMode() {
        RunningMode.setMode("default");
    }

    @Test
    void createsTodayAndTomorrowAtTheFirstBoot() throws Exception {
        whenCreating(StorageManipulationOpt.bootInstall());

        assertEquals(Set.of(table(0), table(1)), createdTables());
    }

    @Test
    void createsOnlyTomorrowWhenTodayIsThere() throws Exception {
        existing(0);

        whenCreating(StorageManipulationOpt.bootInstall());

        assertEquals(Set.of(table(1)), createdTables());
    }

    @Test
    void createsNothingWhenBothAreThere() throws Exception {
        existing(0, 1);

        whenCreating(StorageManipulationOpt.bootInstall());

        assertEquals(List.of(), statements);
        verify(client, never()).indexExists(anyString(), anyString());
    }

    @Test
    void addsTheColumnThatTomorrowLacks() throws Exception {
        existing(0, 1);
        when(client.getTableColumns(table(1))).thenReturn(Set.of("id", "table_name"));

        whenCreating(StorageManipulationOpt.bootInstall());

        assertEquals(1, statements.size());
        assertTrue(statements.get(0).startsWith("ALTER TABLE " + table(1) + " ADD COLUMN a "), statements.get(0));
    }

    @Test
    void bootsWhenTomorrowCannotBeCreated() throws Exception {
        existing(0);
        doThrow(new SQLException("already exists")).when(client).execute(anyString());

        assertDoesNotThrow(() -> whenCreating(StorageManipulationOpt.bootInstall()));

        verify(client).execute(contains(table(1)));
    }

    @Test
    void createsOneTableWhenTheModelHasNoDays() throws Exception {
        new JDBCTableInstaller(client, moduleManager)
            .whenCreating(model(DownSampling.None), StorageManipulationOpt.bootInstall());

        assertEquals(Set.of(TABLE), createdTables());
    }

    @Test
    void leavesTomorrowToTheUserWhenTheDataKeeperIsOff() throws Exception {
        when(configService.isEnableDataKeeperExecutor()).thenReturn(false);

        whenCreating(StorageManipulationOpt.bootInstall());

        assertEquals(Set.of(table(0)), createdTables());
    }

    @Test
    void createsNothingInNoInitMode() throws Exception {
        existing(0);
        RunningMode.setMode("no-init");

        whenCreating(StorageManipulationOpt.bootInstall());

        assertEquals(List.of(), statements);
    }

    @Test
    void createsOnlyTodayAfterTheBoot() throws Exception {
        whenCreating(StorageManipulationOpt.runtimeApply());

        assertEquals(Set.of(table(0)), createdTables());
    }

    @Test
    void findsTheNextDayOnlyShortlyBeforeMidnight() {
        assertFalse(JDBCTableInstaller.isNextDayWithin(time("2027-01-01T12:00:00"), 15));
        assertFalse(JDBCTableInstaller.isNextDayWithin(time("2027-01-01T23:44:59"), 15));
        assertTrue(JDBCTableInstaller.isNextDayWithin(time("2027-01-01T23:45:00"), 15));
        assertTrue(JDBCTableInstaller.isNextDayWithin(time("2027-01-01T23:59:59"), 15));
        assertFalse(JDBCTableInstaller.isNextDayWithin(time("2027-01-02T00:00:00"), 15));
    }

    private void whenCreating(final StorageManipulationOpt opt) throws Exception {
        new JDBCTableInstaller(client, moduleManager).whenCreating(model(DownSampling.Day), opt);
    }

    private void existing(final int... days) throws Exception {
        for (final int day : days) {
            when(client.tableExists(table(day))).thenReturn(true);
            when(client.getTableColumns(table(day))).thenReturn(Set.of("id", "table_name", "a"));
        }
    }

    private Set<String> createdTables() {
        return statements.stream()
                         .filter(sql -> sql.startsWith("CREATE TABLE IF NOT EXISTS "))
                         .map(sql -> sql.split(" ")[5])
                         .collect(Collectors.toSet());
    }

    private static String table(final int daysFromToday) {
        return TABLE + "_" + TimeBucket.getTimeBucket(
            System.currentTimeMillis() + TimeUnit.DAYS.toMillis(daysFromToday), DownSampling.Day);
    }

    private static long time(final String localTime) {
        return new DateTime(localTime).getMillis();
    }

    private static Model model(final DownSampling downSampling) throws Exception {
        return new StorageModels().add(TestDayModel.class, -1,
            new Storage(TABLE, false, downSampling), StorageManipulationOpt.bootInstall());
    }

    @Stream(name = TABLE, scopeId = -1, builder = TestDayModel.Builder.class, processor = ManagementStreamProcessor.class)
    private static class TestDayModel {
        @Column(name = "a", storageOnly = true)
        private String a;

        static class Builder implements StorageBuilder<StorageData> {
            @Override
            public StorageData storage2Entity(final Convert2Entity converter) {
                return null;
            }

            @Override
            public void entity2Storage(final StorageData entity, final Convert2Storage converter) {
            }
        }
    }
}
