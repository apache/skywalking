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
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.status.ServerStatusService;
import org.apache.skywalking.oap.server.core.storage.IMetricsDAO;
import org.apache.skywalking.oap.server.core.storage.StorageID;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueueManager;
import org.apache.skywalking.oap.server.library.client.request.PrepareRequest;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.CounterMetrics;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.none.MetricsCreatorNoop;
import org.apache.skywalking.oap.server.testing.util.ReflectUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The counters of the metrics with an implausible time.
 */
public class MetricsPersistentWorkerTimeTest {
    private static final int TTL_DAYS = 7;
    private static final long SESSION_TIMEOUT = TimeUnit.MINUTES.toMillis(1);
    private static final String L2_QUEUE_NAME = "METRICS_L2_PERSISTENCE";

    private final CounterMetrics accepted = mock(CounterMetrics.class);
    private final CounterMetrics expired = mock(CounterMetrics.class);
    private final CounterMetrics tooNew = mock(CounterMetrics.class);
    private final ModuleManager moduleManager = mock(ModuleManager.class);
    private final IMetricsDAO metricsDAO = mock(IMetricsDAO.class);
    // The type registered in the L2 queue, which no other test uses.
    private final Class<? extends Metrics> metricsClass = mock(TimeTestMetrics.class).getClass();

    private boolean isL2QueueShared;
    private MetricsPersistentMinWorker minuteWorker;

    @BeforeEach
    public void setUp() {
        isL2QueueShared = BatchQueueManager.get(L2_QUEUE_NAME) != null;

        final MetricsCreator metricsCreator = spy(new MetricsCreatorNoop());
        doReturn(accepted).when(metricsCreator).createCounter(eq("metrics_aggregation"), any(), any(), any());
        doReturn(expired).when(metricsCreator).createCounter(eq("metrics_persistent_expired_total"), any(), any(), any());
        doReturn(tooNew).when(metricsCreator).createCounter(eq("metrics_persistent_too_new_total"), any(), any(), any());

        final ModuleProviderHolder provider = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        when(moduleManager.find(TelemetryModule.NAME)).thenReturn(provider);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(provider);
        when(provider.provider()).thenReturn(services);
        when(services.getService(MetricsCreator.class)).thenReturn(metricsCreator);
        when(services.getService(ServerStatusService.class)).thenReturn(mock(ServerStatusService.class));
        when(metricsDAO.isExpiredCache(any(), any(), anyLong(), anyInt())).thenCallRealMethod();
    }

    @AfterEach
    public void tearDown() {
        if (minuteWorker != null) {
            minuteWorker.deregisterFromL2Queue(metricsClass);
        }
        if (!isL2QueueShared) {
            BatchQueueManager.shutdown(L2_QUEUE_NAME);
            // The gauges of that queue, created together with it.
            ReflectUtil.setInternalState(MetricsPersistentMinWorker.class, "QUEUE_USAGE_GAUGES", null);
        }
    }

    @Test
    public void testDownSamplingWorkerCountsExpiredMetrics() {
        final MetricsPersistentWorker worker = new MetricsPersistentWorker(
            moduleManager, model(DownSampling.Hour), metricsDAO, true, SESSION_TIMEOUT, TTL_DAYS,
            MetricStreamKind.OAL);
        // exported before the first expired metric
        verify(expired).inc(0);
        final long now = System.currentTimeMillis();

        worker.in(metricsAt(now, DownSampling.Hour));
        verify(expired, never()).inc();
        verify(accepted).inc();

        worker.in(metricsAt(now - TimeUnit.DAYS.toMillis(TTL_DAYS + 1), DownSampling.Hour));
        verify(expired).inc();
        verify(accepted).inc();
    }

    @Test
    public void testMinuteWorkerCountsExpiredAndTooNewMetrics() throws Exception {
        final Model model = model(DownSampling.Minute);
        minuteWorker = new MetricsPersistentMinWorker(
            moduleManager, model, metricsDAO, null, null, null, true, SESSION_TIMEOUT, TTL_DAYS,
            MetricStreamKind.OAL, metricsClass);
        // exported before the first metric with an implausible time
        verify(expired).inc(0);
        verify(tooNew).inc(0);
        final long now = System.currentTimeMillis();

        minuteWorker.in(metricsAt(now, DownSampling.Minute));
        minuteWorker.in(metricsAt(now + TimeUnit.MINUTES.toMillis(1), DownSampling.Minute));
        verify(expired, never()).inc();
        verify(tooNew, never()).inc();
        verify(accepted, times(2)).inc();

        minuteWorker.in(metricsAt(now - TimeUnit.DAYS.toMillis(TTL_DAYS + 1), DownSampling.Minute));
        verify(expired).inc();
        verify(accepted, times(2)).inc();

        final Metrics future = metricsAt(now + TimeUnit.DAYS.toMillis(1), DownSampling.Minute);
        minuteWorker.in(future);
        verify(tooNew).inc();
        verify(accepted, times(3)).inc();
        verify(expired).inc();

        // counted, but still stored
        final List<PrepareRequest> requests = new ArrayList<>();
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (requests.size() < 3 && System.nanoTime() < deadline) {
            requests.addAll(minuteWorker.drainPendingRequests());
            TimeUnit.MILLISECONDS.sleep(10);
        }
        assertEquals(3, requests.size());
        verify(metricsDAO).prepareBatchInsert(same(model), same(future), any());
    }

    private static Model model(final DownSampling downSampling) {
        final Model model = mock(Model.class);
        when(model.getName()).thenReturn("service_cpm");
        when(model.getDownsampling()).thenReturn(downSampling);
        return model;
    }

    private static Metrics metricsAt(final long timestamp, final DownSampling downSampling) {
        final long timeBucket = TimeBucket.getTimeBucket(timestamp, downSampling);
        final Metrics metrics = mock(TimeTestMetrics.class);
        when(metrics.getTimeBucket()).thenReturn(timeBucket);
        when(metrics.id()).thenReturn(new StorageID().append(Metrics.TIME_BUCKET, timeBucket));
        return metrics;
    }

    abstract static class TimeTestMetrics extends Metrics {
    }
}
