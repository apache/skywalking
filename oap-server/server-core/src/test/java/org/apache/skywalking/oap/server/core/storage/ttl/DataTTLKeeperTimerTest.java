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

package org.apache.skywalking.oap.server.core.storage.ttl;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.apache.skywalking.oap.server.core.CoreModuleConfig;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.cluster.ClusterNodesQuery;
import org.apache.skywalking.oap.server.core.cluster.RemoteInstance;
import org.apache.skywalking.oap.server.core.remote.client.Address;
import org.apache.skywalking.oap.server.core.storage.IHistoryDeleteDAO;
import org.apache.skywalking.oap.server.core.storage.model.IModelManager;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DataTTLKeeperTimerTest {
    private final Model metrics = model("metrics", true, false);
    private final Model record = model("record", true, true);
    private final Model notTimeSeries = model("not_time_series", false, false);

    private final List<RemoteInstance> nodes = new ArrayList<>();
    private final CoreModuleConfig config = mock(CoreModuleConfig.class);
    private IHistoryDeleteDAO historyDeleteDAO;
    private ModuleManager moduleManager;

    @BeforeEach
    void setUp() {
        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        final ModuleProviderHolder provider = mock(ModuleProviderHolder.class);
        final IModelManager modelManager = mock(IModelManager.class);
        final ClusterNodesQuery clusterNodesQuery = mock(ClusterNodesQuery.class);
        moduleManager = mock(ModuleManager.class);
        historyDeleteDAO = mock(IHistoryDeleteDAO.class);
        when(moduleManager.find(anyString())).thenReturn(provider);
        when(provider.provider()).thenReturn(services);
        when(services.getService(IModelManager.class)).thenReturn(modelManager);
        when(services.getService(ClusterNodesQuery.class)).thenReturn(clusterNodesQuery);
        when(services.getService(IHistoryDeleteDAO.class)).thenReturn(historyDeleteDAO);
        when(modelManager.allModels()).thenReturn(List.of(metrics, notTimeSeries, record));
        when(clusterNodesQuery.queryRemoteNodes()).thenReturn(nodes);

        // The tests call the task themselves.
        when(config.getDataKeeperExecutePeriod()).thenReturn(Integer.MAX_VALUE);
        when(config.isEnableDataKeeperExecutor()).thenReturn(true);
        when(config.getMetricsDataTTL()).thenReturn(7);
        when(config.getRecordDataTTL()).thenReturn(3);
    }

    @Test
    void deletesTheHistoryOfEveryTimeSeriesModel() throws Exception {
        runKeeper();

        verify(historyDeleteDAO).deleteHistory(metrics, Metrics.TIME_BUCKET, 7);
        verify(historyDeleteDAO).deleteHistory(record, Metrics.TIME_BUCKET, 3);
        verify(historyDeleteDAO, never()).deleteHistory(notTimeSeries, Metrics.TIME_BUCKET, 7);
    }

    @Test
    void createsTheDayTablesAndDeletesNothingWhenTheDataKeeperIsOff() throws Exception {
        when(config.isEnableDataKeeperExecutor()).thenReturn(false);

        runKeeper();

        verify(historyDeleteDAO).createDayTables(metrics);
        verify(historyDeleteDAO).createDayTables(record);
        verify(historyDeleteDAO, never()).createDayTables(notTimeSeries);
        verify(historyDeleteDAO, never()).deleteHistory(any(), anyString(), anyInt());
    }

    @Test
    void goesOnWithTheOtherModelsWhenOneFails() throws Exception {
        // The JDBC storage throws it without declaring it.
        doAnswer(i -> {
            throw new SQLException("cannot drop table");
        }).when(historyDeleteDAO).deleteHistory(metrics, Metrics.TIME_BUCKET, 7);

        runKeeper();

        verify(historyDeleteDAO).deleteHistory(record, Metrics.TIME_BUCKET, 3);
    }

    @Test
    void leavesTheWorkToTheFirstNodeOfTheCluster() {
        nodes.add(new RemoteInstance(new Address("10.0.0.2", 11800, true)));
        nodes.add(new RemoteInstance(new Address("10.0.0.1", 11800, false)));

        runKeeper();

        verifyNoInteractions(historyDeleteDAO);
    }

    private void runKeeper() {
        DataTTLKeeperTimer.INSTANCE.start(moduleManager, config);
        DataTTLKeeperTimer.INSTANCE.maintainStorage();
    }

    private static Model model(final String name, final boolean timeSeries, final boolean record) {
        final Model model = mock(Model.class);
        when(model.getName()).thenReturn(name);
        when(model.isTimeSeries()).thenReturn(timeSeries);
        when(model.isRecord()).thenReturn(record);
        return model;
    }
}
