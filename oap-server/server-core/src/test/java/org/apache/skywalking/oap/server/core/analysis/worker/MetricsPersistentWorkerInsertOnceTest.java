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

package org.apache.skywalking.oap.server.core.analysis.worker;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.analysis.manual.relation.instance.ServiceInstanceRelationServerSideMetrics;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.status.BootingStatus;
import org.apache.skywalking.oap.server.core.storage.IMetricsDAO;
import org.apache.skywalking.oap.server.core.storage.SessionCacheCallback;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.library.client.request.InsertRequest;
import org.apache.skywalking.oap.server.library.client.request.PrepareRequest;
import org.apache.skywalking.oap.server.library.module.ModuleDefineHolder;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.none.MetricsCreatorNoop;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A metric that is not updatable is stored by one insert. The flushes after it, in which the same metric comes in
 * again, must not insert it again: a JDBC database refuses the second insert as a duplicate key.
 */
public class MetricsPersistentWorkerInsertOnceTest {
    private static final long SESSION_TIMEOUT = TimeUnit.SECONDS.toMillis(70);

    private final List<SessionCacheCallback> insertCallbacks = new ArrayList<>();
    private ModuleDefineHolder moduleDefineHolder;
    private IMetricsDAO metricsDAO;
    private Model model;

    @BeforeEach
    public void setUp() throws Exception {
        final ModuleServiceHolder serviceHolder = mock(ModuleServiceHolder.class);
        when(serviceHolder.getService(MetricsCreator.class)).thenReturn(new MetricsCreatorNoop());
        final ModuleProviderHolder providerHolder = mock(ModuleProviderHolder.class);
        when(providerHolder.provider()).thenReturn(serviceHolder);
        moduleDefineHolder = mock(ModuleDefineHolder.class);
        when(moduleDefineHolder.find(TelemetryModule.NAME)).thenReturn(providerHolder);

        model = mock(Model.class);
        when(model.getName()).thenReturn(ServiceInstanceRelationServerSideMetrics.INDEX_NAME);
        when(model.getDownsampling()).thenReturn(DownSampling.Minute);

        metricsDAO = mock(IMetricsDAO.class);
        when(metricsDAO.multiGet(same(model), anyList())).thenReturn(List.of());
        when(metricsDAO.prepareBatchInsert(same(model), any(Metrics.class), any(SessionCacheCallback.class)))
            .thenAnswer(invocation -> {
                insertCallbacks.add(invocation.getArgument(2));
                return mock(InsertRequest.class);
            });
    }

    @Test
    public void insertsARelationOfANewMinuteOnce() throws Exception {
        when(model.isTimeRelativeID()).thenReturn(true);
        final MetricsPersistentWorker worker = bootedWorker();

        assertEquals(1, flush(worker).size());
        assertEquals(0, flush(worker).size());
        assertEquals(0, flush(worker).size());

        verify(metricsDAO, times(1)).prepareBatchInsert(same(model), any(Metrics.class), any());
        // A minute after the boot is not read from the database, so the cache is all the worker has.
        verify(metricsDAO, times(0)).multiGet(same(model), anyList());
    }

    /**
     * The hour row is read from the database before the insert, so the answer of the insert doesn't cache it. When
     * the database answered and lost the row, the next flush of the hour worker, which runs in every 4th round,
     * writes it again.
     */
    @Test
    public void insertsARelationOfAnHourAgainWhenTheDatabaseDoesNotHaveIt() throws Exception {
        when(model.isTimeRelativeID()).thenReturn(true);
        when(model.getDownsampling()).thenReturn(DownSampling.Hour);
        final MetricsPersistentWorker worker = new MetricsPersistentWorker(
            moduleDefineHolder, model, metricsDAO, false, SESSION_TIMEOUT, 3, MetricStreamKind.OAL);
        final long hour = TimeBucket.getTimeBucket(System.currentTimeMillis(), DownSampling.Hour);

        assertEquals(1, flush(worker, hour).size());
        assertEquals(0, flush(worker, hour).size());
        assertEquals(0, flush(worker, hour).size());
        assertEquals(0, flush(worker, hour).size());
        assertEquals(1, flush(worker, hour).size());

        verify(metricsDAO, times(2)).multiGet(same(model), anyList());
    }

    /**
     * The fail-safe of a metric written once in the whole TTL: it is not cached by the answer of the insert, and
     * every flush reads it from the database.
     */
    @Test
    public void readsAMetricWithoutTimeRelativeIDFromTheDatabaseInEveryFlush() throws Exception {
        when(model.isTimeRelativeID()).thenReturn(false);
        final MetricsPersistentWorker worker = bootedWorker();

        flush(worker);
        flush(worker);
        flush(worker);

        verify(metricsDAO, times(3)).multiGet(same(model), anyList());
    }

    /**
     * A worker of a metric that is not updatable, in an OAP that finished booting five minutes ago.
     */
    private MetricsPersistentWorker bootedWorker() {
        final MetricsPersistentWorker worker = new MetricsPersistentWorker(
            moduleDefineHolder, model, metricsDAO, null, null, null, false, SESSION_TIMEOUT, 3,
            MetricStreamKind.OAL
        ) {
        };
        final BootingStatus bootingStatus = mock(BootingStatus.class);
        when(bootingStatus.getUptime()).thenReturn(System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(5));
        worker.onServerBooted(bootingStatus);
        return worker;
    }

    /**
     * Brings the relation of the given time bucket in, builds the requests of one flush, and answers every insert as
     * stored, as the storage does after a successful write.
     */
    private List<PrepareRequest> flush(final MetricsPersistentWorker worker) {
        return flush(worker, TimeBucket.getMinuteTimeBucket(System.currentTimeMillis()));
    }

    private List<PrepareRequest> flush(final MetricsPersistentWorker worker, final long timeBucket) {
        final ServiceInstanceRelationServerSideMetrics relation = new ServiceInstanceRelationServerSideMetrics();
        relation.setTimeBucket(timeBucket);
        relation.setEntityId("VXNlcg==.0_VXNlcg==-c2hvcA==.1_cG9kLTE=");
        relation.setSourceServiceId("VXNlcg==.0");
        relation.setSourceServiceInstanceId("VXNlcg==.0_VXNlcg==");
        relation.setDestServiceId("c2hvcA==.1");
        relation.setDestServiceInstanceId("c2hvcA==.1_cG9kLTE=");
        worker.in(relation);

        insertCallbacks.clear();
        final List<PrepareRequest> requests = worker.buildBatchRequests();
        insertCallbacks.forEach(SessionCacheCallback::onInsertCompleted);
        return requests;
    }
}
