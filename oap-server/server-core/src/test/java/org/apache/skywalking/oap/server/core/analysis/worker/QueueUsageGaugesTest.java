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

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueue;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueueConfig;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueueManager;
import org.apache.skywalking.oap.server.library.batchqueue.PartitionPolicy;
import org.apache.skywalking.oap.server.library.batchqueue.ThreadPolicy;
import org.apache.skywalking.oap.server.telemetry.api.CounterMetrics;
import org.apache.skywalking.oap.server.telemetry.api.GaugeMetrics;
import org.apache.skywalking.oap.server.telemetry.api.HistogramMetrics;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.api.MetricsTag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class QueueUsageGaugesTest {
    private static final String QUEUE_NAME = "queue-usage-gauges-test";
    private static final long INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(QueueUsageGauges.REFRESH_INTERVAL_MS);

    /** Gauges by {@code level/slot}. */
    private final Map<String, GaugeMetrics> gauges = new HashMap<>();
    private BatchQueue<String> queue;
    private QueueUsageGauges queueUsage;

    @BeforeEach
    public void setUp() {
        // The drain task waits a minute before its first pass, so what the test produces stays queued.
        queue = BatchQueueManager.create(QUEUE_NAME, BatchQueueConfig.<String>builder()
            .threads(ThreadPolicy.fixed(1))
            .partitions(PartitionPolicy.fixed(2))
            .partitionSelector((data, count) -> data.startsWith("a") ? 0 : 1)
            .bufferSize(100)
            .minIdleMs(60_000)
            .maxIdleMs(60_000)
            .consumer(data -> {
            })
            .build());
        queueUsage = new QueueUsageGauges(new RecordingMetricsCreator(), "1", "test");
    }

    @AfterEach
    public void tearDown() {
        BatchQueueManager.shutdown(QUEUE_NAME);
    }

    @Test
    public void testRefreshSetsTotalAndFullestPartitions() {
        produce("a", 30);
        produce("b", 10);

        queueUsage.refreshIfDue(queue, System.nanoTime());

        assertEquals(20.0, gauge("total").getValue(), 1e-9);
        assertEquals(30.0, gauge("top1").getValue(), 1e-9);
        assertEquals(10.0, gauge("top2").getValue(), 1e-9);
        for (int i = 3; i <= 10; i++) {
            assertEquals(0.0, gauge("top" + i).getValue(), 1e-9);
        }
    }

    @Test
    public void testRefreshesAtMostOncePerInterval() {
        final long first = System.nanoTime();
        queueUsage.refreshIfDue(queue, first);
        assertEquals(0.0, gauge("total").getValue(), 1e-9);

        produce("a", 50);
        queueUsage.refreshIfDue(queue, first + INTERVAL_NANOS - 1);
        assertEquals(0.0, gauge("total").getValue(), 1e-9);

        queueUsage.refreshIfDue(queue, first + INTERVAL_NANOS);
        assertEquals(25.0, gauge("total").getValue(), 1e-9);
        assertEquals(50.0, gauge("top1").getValue(), 1e-9);
    }

    private void produce(final String prefix, final int count) {
        for (int i = 0; i < count; i++) {
            queue.produce(prefix + i);
        }
    }

    private GaugeMetrics gauge(final String slot) {
        return gauges.get("1/" + slot);
    }

    private class RecordingMetricsCreator implements MetricsCreator {
        @Override
        public CounterMetrics createCounter(final String name, final String tips, final MetricsTag.Keys tagKeys,
                                            final MetricsTag.Values tagValues) {
            throw new UnsupportedOperationException();
        }

        @Override
        public GaugeMetrics createGauge(final String name, final String tips, final MetricsTag.Keys tagKeys,
                                        final MetricsTag.Values tagValues) {
            assertEquals("metrics_aggregation_queue_used_percentage", name);
            final GaugeMetrics gauge = new RecordingGauge();
            gauges.put(String.join("/", tagValues.getValues()), gauge);
            return gauge;
        }

        @Override
        public HistogramMetrics createHistogramMetric(final String name, final String tips,
                                                      final MetricsTag.Keys tagKeys,
                                                      final MetricsTag.Values tagValues, final double... buckets) {
            throw new UnsupportedOperationException();
        }
    }

    private static class RecordingGauge implements GaugeMetrics {
        private double value;

        @Override
        public void inc() {
            value++;
        }

        @Override
        public void inc(final double delta) {
            value += delta;
        }

        @Override
        public void dec() {
            value--;
        }

        @Override
        public void dec(final double delta) {
            value -= delta;
        }

        @Override
        public void setValue(final double value) {
            this.value = value;
        }

        @Override
        public double getValue() {
            return value;
        }
    }
}
