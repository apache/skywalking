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

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.analysis.metrics.SumMetrics;
import org.apache.skywalking.oap.server.core.remote.grpc.proto.RemoteData;
import org.apache.skywalking.oap.server.core.storage.IMetricsDAO;
import org.apache.skywalking.oap.server.core.storage.SessionCacheCallback;
import org.apache.skywalking.oap.server.core.storage.StorageID;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.library.client.request.InsertRequest;
import org.apache.skywalking.oap.server.library.client.request.UpdateRequest;
import org.apache.skywalking.oap.server.library.module.ModuleDefineHolder;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.CounterMetrics;
import org.apache.skywalking.oap.server.telemetry.api.GaugeMetrics;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class MetricsPersistentWorkerTest {
    private static final long SESSION_TIMEOUT = TimeUnit.MINUTES.toMillis(5);
    private static final long TIME_BUCKET = TimeBucket.getMinuteTimeBucket(System.currentTimeMillis());

    private ModuleDefineHolder moduleDefineHolder;
    private Model model;
    private InMemoryMetricsDAO storage;

    @BeforeEach
    public void setUp() {
        final MetricsCreator metricsCreator = mock(MetricsCreator.class);
        when(metricsCreator.createCounter(any(), any(), any(), any())).thenReturn(mock(CounterMetrics.class));
        when(metricsCreator.createGauge(any(), any(), any(), any())).thenReturn(mock(GaugeMetrics.class));
        final ModuleServiceHolder telemetryProvider = mock(ModuleServiceHolder.class);
        when(telemetryProvider.getService(MetricsCreator.class)).thenReturn(metricsCreator);
        final ModuleProviderHolder telemetryModule = mock(ModuleProviderHolder.class);
        when(telemetryModule.provider()).thenReturn(telemetryProvider);
        moduleDefineHolder = mock(ModuleDefineHolder.class);
        when(moduleDefineHolder.find(TelemetryModule.NAME)).thenReturn(telemetryModule);

        model = mock(Model.class);
        when(model.getName()).thenReturn("test_sum");
        when(model.getDownsampling()).thenReturn(DownSampling.Minute);
        when(model.isTimeRelativeID()).thenReturn(true);

        storage = new InMemoryMetricsDAO();
    }

    @Test
    public void shouldNotOverwriteStoredMetricsWhenReadFails() {
        storage.values.put("a", 1_000_000L);
        final MetricsPersistentWorker worker = createWorker(null, SESSION_TIMEOUT);

        storage.readFails = true;
        worker.in(sum("a", 5));
        assertTrue(worker.buildBatchRequests().isEmpty());
        assertEquals(1_000_000L, storage.values.get("a"));

        storage.readFails = false;
        worker.in(sum("a", 7));
        assertEquals(1, worker.buildBatchRequests().size());
        assertEquals(1_000_012L, storage.values.get("a"));
    }

    @Test
    public void shouldRetryFailedReadWithoutNewMetrics() {
        storage.values.put("a", 1_000_000L);
        final MetricsPersistentWorker worker = createWorker(null, SESSION_TIMEOUT);

        storage.readFails = true;
        worker.in(sum("a", 5));
        worker.in(sum("new", 3));
        worker.buildBatchRequests();

        storage.readFails = false;
        assertEquals(2, worker.buildBatchRequests().size());
        assertEquals(1_000_005L, storage.values.get("a"));
        assertEquals(3L, storage.values.get("new"));

        assertTrue(worker.buildBatchRequests().isEmpty());
    }

    @Test
    public void shouldPersistCachedMetricsWhenReadOfOthersFails() {
        final MetricsPersistentWorker worker = createWorker(null, SESSION_TIMEOUT);
        worker.in(sum("cached", 10));
        worker.buildBatchRequests();

        storage.values.put("a", 1_000_000L);
        storage.readFails = true;
        worker.in(sum("cached", 1));
        worker.in(sum("a", 5));

        assertEquals(1, worker.buildBatchRequests().size());
        assertEquals(11L, storage.values.get("cached"));
        assertEquals(1_000_000L, storage.values.get("a"));
    }

    @Test
    public void shouldSendMetricsToDownSamplingOnceWhenReadFails() {
        final List<Long> hourValues = new ArrayList<>();
        final MetricsTransWorker transWorker = new MetricsTransWorker(moduleDefineHolder, null, null) {
            @Override
            public void in(final Metrics metrics) {
                hourValues.add(((TestSumMetrics) metrics).getValue());
            }
        };
        final MetricsPersistentWorker worker = createWorker(transWorker, SESSION_TIMEOUT);

        storage.readFails = true;
        worker.in(sum("a", 5));
        worker.buildBatchRequests();
        worker.in(sum("a", 7));
        worker.buildBatchRequests();
        storage.readFails = false;
        worker.buildBatchRequests();

        assertEquals(List.of(5L, 7L), hourValues);
        assertEquals(12L, storage.values.get("a"));
    }

    @Test
    public void shouldDropUnreadMetricsAfterSessionTimeout() {
        storage.values.put("a", 1_000_000L);
        // Every metric that waits for a second read is over this timeout already.
        final MetricsPersistentWorker worker = createWorker(null, -1);

        storage.readFails = true;
        worker.in(sum("a", 5));
        worker.buildBatchRequests();
        worker.buildBatchRequests();

        storage.readFails = false;
        assertTrue(worker.buildBatchRequests().isEmpty());
        assertEquals(1_000_000L, storage.values.get("a"));
    }

    private MetricsPersistentWorker createWorker(final MetricsTransWorker transWorker, final long sessionTimeout) {
        return new MetricsPersistentWorker(
            moduleDefineHolder, model, storage, null, null, transWorker, true, sessionTimeout, 7,
            MetricStreamKind.OAL
        );
    }

    private static TestSumMetrics sum(final String entityId, final long value) {
        final TestSumMetrics metrics = new TestSumMetrics(entityId);
        metrics.setTimeBucket(TIME_BUCKET);
        metrics.setValue(value);
        return metrics;
    }

    /**
     * Writes when a request is built, and answers it at once.
     */
    private static class InMemoryMetricsDAO implements IMetricsDAO {
        private final Map<String, Long> values = new HashMap<>();
        private boolean readFails;

        @Override
        public List<Metrics> multiGet(final Model model, final List<Metrics> metrics) throws Exception {
            if (readFails) {
                throw new IOException("storage is not available");
            }
            final List<Metrics> found = new ArrayList<>();
            for (final Metrics each : metrics) {
                final String entityId = ((TestSumMetrics) each).entityId;
                if (values.containsKey(entityId)) {
                    found.add(sum(entityId, values.get(entityId)));
                }
            }
            return found;
        }

        @Override
        public InsertRequest prepareBatchInsert(final Model model, final Metrics metrics,
                                                final SessionCacheCallback callback) {
            write(metrics);
            callback.onInsertCompleted();
            return mock(InsertRequest.class);
        }

        @Override
        public UpdateRequest prepareBatchUpdate(final Model model, final Metrics metrics,
                                                final SessionCacheCallback callback) {
            write(metrics);
            return mock(UpdateRequest.class);
        }

        private void write(final Metrics metrics) {
            final TestSumMetrics sum = (TestSumMetrics) metrics;
            values.put(sum.entityId, sum.getValue());
        }
    }

    private static class TestSumMetrics extends SumMetrics {
        private final String entityId;

        private TestSumMetrics(final String entityId) {
            this.entityId = entityId;
        }

        @Override
        protected StorageID id0() {
            return new StorageID().append(Metrics.TIME_BUCKET, getTimeBucket()).append(ENTITY_ID, entityId);
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof TestSumMetrics && id().equals(((TestSumMetrics) other).id());
        }

        @Override
        public int hashCode() {
            return id().hashCode();
        }

        @Override
        public Metrics toHour() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Metrics toDay() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void deserialize(final RemoteData remoteData) {
            throw new UnsupportedOperationException();
        }

        @Override
        public RemoteData.Builder serialize() {
            throw new UnsupportedOperationException();
        }

        @Override
        public int remoteHashCode() {
            return hashCode();
        }
    }
}
