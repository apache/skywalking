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

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.server.core.CoreModule;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The boot that adds a column to today's day table adds it to the model's other existing day tables within the TTL,
 * and to tomorrow's, since a row goes to the table of its own day.
 */
class JDBCTableInstallerDayTablesTest {
    private static final String TABLE = "jdbc_installer_day_test";
    private static final int TTL = 3;

    private static MockedStatic<DefaultScopeDefine> DEFAULT_SCOPE_DEFINE_MOCKED_STATIC;

    private JDBCClient client;
    private ModuleManager moduleManager;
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
        client = mock(JDBCClient.class);
        moduleManager = mock(ModuleManager.class);
        final ModuleProviderHolder coreHolder = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder coreServices = mock(ModuleServiceHolder.class);
        final ConfigService configService = mock(ConfigService.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(coreHolder);
        when(coreHolder.provider()).thenReturn(coreServices);
        when(coreServices.getService(ConfigService.class)).thenReturn(configService);
        when(configService.getMetricsDataTTL()).thenReturn(TTL);
        when(client.getTableColumns(anyString())).thenReturn(Set.of("id", "table_name", "a"));
        when(client.indexExists(anyString(), anyString())).thenReturn(true);
        doAnswer(i -> statements.add(i.getArgument(0))).when(client).execute(anyString());
    }

    @Test
    void addsTheColumnToEveryExistingDayTableWithinTheTTLAndTomorrow() throws Exception {
        // Today, tomorrow, yesterday and one past the TTL exist; two days ago does not.
        existing(0, -1, 1, TTL + 2);

        new JDBCTableInstaller(client, moduleManager).install(model(), null, StorageManipulationOpt.bootInstall());

        assertEquals(Set.of(table(0), table(-1), table(1)), alteredTables());
    }

    @Test
    void leavesTheOtherDayTablesAloneWhenTodaysTableIsNew() throws Exception {
        existing(-1, 1);

        new JDBCTableInstaller(client, moduleManager).install(model(), null, StorageManipulationOpt.bootInstall());

        assertEquals(Set.of(), alteredTables());
        verify(moduleManager, never()).find(CoreModule.NAME);
    }

    @Test
    void leavesTheOtherDayTablesAloneWhenTodaysTableHasEveryColumn() throws Exception {
        existing(0, -1, 1);
        when(client.getTableColumns(table(0))).thenReturn(Set.of("id", "table_name", "a", "b"));

        new JDBCTableInstaller(client, moduleManager).install(model(), null, StorageManipulationOpt.bootInstall());

        assertEquals(Set.of(), alteredTables());
        verify(moduleManager, never()).find(eq(CoreModule.NAME));
    }

    private void existing(final int... daysAgo) throws Exception {
        when(client.tableExists(anyString())).thenReturn(false);
        for (final int day : daysAgo) {
            when(client.tableExists(table(day))).thenReturn(true);
        }
    }

    private Set<String> alteredTables() {
        return statements.stream()
                         .filter(sql -> sql.startsWith("ALTER TABLE "))
                         .map(sql -> sql.split(" ")[2])
                         .collect(Collectors.toSet());
    }

    private static String table(final int daysAgo) {
        return TABLE + "_" + TimeBucket.getTimeBucket(
            System.currentTimeMillis() - TimeUnit.DAYS.toMillis(daysAgo), DownSampling.Day);
    }

    private static Model model() throws Exception {
        return new StorageModels().add(TestDayModel.class, -1,
            new Storage(TABLE, false, DownSampling.Day), StorageManipulationOpt.bootInstall());
    }

    @Stream(name = TABLE, scopeId = -1, builder = TestDayModel.Builder.class, processor = ManagementStreamProcessor.class)
    private static class TestDayModel {
        @Column(name = "a", storageOnly = true)
        private String a;

        @Column(name = "b", storageOnly = true)
        private String b;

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
