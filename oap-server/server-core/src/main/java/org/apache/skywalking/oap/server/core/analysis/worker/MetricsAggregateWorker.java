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

import java.util.List;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.analysis.data.MergableBufferedData;
import org.apache.skywalking.oap.server.core.analysis.meter.Meter;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.worker.AbstractWorker;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueue;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueueConfig;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueueManager;
import org.apache.skywalking.oap.server.library.batchqueue.BufferStrategy;
import org.apache.skywalking.oap.server.library.batchqueue.DrainBalancer;
import org.apache.skywalking.oap.server.library.batchqueue.HandlerConsumer;
import org.apache.skywalking.oap.server.library.batchqueue.PartitionPolicy;
import org.apache.skywalking.oap.server.library.batchqueue.ThreadPolicy;
import org.apache.skywalking.oap.server.library.module.ModuleDefineHolder;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.CounterMetrics;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.api.MetricsTag;

/**
 * MetricsAggregateWorker provides an in-memory metrics merging capability. This aggregation is called L1 aggregation,
 * it merges the data just after the receiver analysis. The metrics belonging to the same entity, metrics type and time
 * bucket, the L1 aggregation will merge them into one metrics object to reduce the unnecessary memory and network
 * payload.
 *
 * <p>All metric types share a single {@link BatchQueue} with adaptive partitioning.
 * The {@code typeHash()} partition selector ensures same metric class lands on the same partition,
 * so each worker's {@link MergableBufferedData} is only accessed by one drain thread.
 */
@Slf4j
public class MetricsAggregateWorker extends AbstractWorker<Metrics> {
    private static final String L1_QUEUE_NAME = "METRICS_L1_AGGREGATION";
    private static final BatchQueueConfig<Metrics> L1_QUEUE_CONFIG =
        BatchQueueConfig.<Metrics>builder()
            .threads(ThreadPolicy.cpuCores(1.0))
            .partitions(PartitionPolicy.adaptive())
            .balancer(DrainBalancer.throughputWeighted(), 10_000)
            .bufferSize(20_000)
            .strategy(BufferStrategy.IF_POSSIBLE)
            .minIdleMs(1)
            .maxIdleMs(50)
            // onIdle() flushes at most every l1FlushPeriod (500 ms by default), so a busy task need not
            // walk every handler after each batch to find the absent types.
            .absentTypeNotifyIntervalMs(100)
            .build();

    private static QueueUsageGauges QUEUE_USAGE_GAUGES;

    private final BatchQueue<Metrics> l1Queue;
    private final long l1FlushPeriod;
    private final AbstractWorker<Metrics> nextWorker;
    private final MergableBufferedData<Metrics> mergeDataCache;
    private final CounterMetrics abandonCounter;
    private final CounterMetrics aggregationCounter;
    private final Class<? extends Metrics> metricsClass;
    /** Stream/model name — exposed to {@link MetricsStreamProcessor#removeMetric} so it can
     *  match this aggregate worker to its down-sampling persistent workers. */
    @Getter
    private final String modelName;
    private long lastSendTime = 0;

    MetricsAggregateWorker(final ModuleDefineHolder moduleDefineHolder,
                           final AbstractWorker<Metrics> nextWorker,
                           final String modelName,
                           final long l1FlushPeriod,
                           final Class<? extends Metrics> metricsClass) {
        super(moduleDefineHolder);
        this.nextWorker = nextWorker;
        this.mergeDataCache = new MergableBufferedData<>();
        this.l1FlushPeriod = l1FlushPeriod;
        this.metricsClass = metricsClass;
        this.modelName = modelName;
        this.l1Queue = BatchQueueManager.getOrCreate(L1_QUEUE_NAME, L1_QUEUE_CONFIG);

        final MetricsCreator metricsCreator = moduleDefineHolder.find(TelemetryModule.NAME)
                                                                .provider()
                                                                .getService(MetricsCreator.class);
        abandonCounter = metricsCreator.createCounter(
            "metrics_aggregator_abandon", "The abandon number of rows received in aggregation.",
            new MetricsTag.Keys("metricName", "level", "dimensionality"),
            new MetricsTag.Values(modelName, "1", "minute")
        );
        aggregationCounter = metricsCreator.createCounter(
            "metrics_aggregation", "The number of rows in aggregation.",
            new MetricsTag.Keys("metricName", "level", "dimensionality"),
            new MetricsTag.Values(modelName, "1", "minute")
        );

        if (QUEUE_USAGE_GAUGES == null) {
            QUEUE_USAGE_GAUGES = new QueueUsageGauges(
                metricsCreator, "1", "The percentage of queue used in L1 aggregation.");
        }

        // OAL metrics receive items on every incoming request (high, continuous throughput),
        // so each type benefits from a dedicated partition — weight 1.0.
        // MAL metrics receive items only once per scrape interval (typically 1 emit/min),
        // producing at most ~500 items per type per burst. With a 20,000-slot buffer,
        // ~40 MAL types can safely share one partition (20,000 / 500 = 40). We use
        // weight 0.05 (≈ 1/20) to give 2x headroom over the theoretical sharing limit.
        // This significantly reduces partition count and memory overhead when many MAL
        // metric types are registered (e.g., from otel-rules).
        final double weight = Meter.class.isAssignableFrom(metricsClass) ? 0.05 : 1.0;
        l1Queue.addHandler(metricsClass, new L1Handler(), weight);
    }

    @Override
    public void in(final Metrics metrics) {
        if (!l1Queue.produce(metrics)) {
            abandonCounter.inc();
        }
    }

    private void onWork(final List<Metrics> metricsList) {
        for (final Metrics metrics : metricsList) {
            aggregationCounter.inc();
            mergeDataCache.accept(metrics);
        }
        QUEUE_USAGE_GAUGES.refreshIfDue(l1Queue, System.nanoTime());
        flush();
    }

    private void flush() {
        final long currentTime = System.currentTimeMillis();
        if (currentTime - lastSendTime > l1FlushPeriod) {
            mergeDataCache.read().forEach(nextWorker::in);
            lastSendTime = currentTime;
        }
    }

    /**
     * Drain and deregister this worker's L1 handler for hot-remove (MAL/LAL runtime rule
     * removal). Flushes any in-flight merged metrics from {@link #mergeDataCache} to the next
     * stage unconditionally (bypassing the {@link #l1FlushPeriod} guard), then unregisters this
     * metric class from the shared L1 queue.
     *
     * <p>After this call, any samples still buffered in the L1 queue partitions for this class
     * will hit the null-handler path and be dropped (logged once by {@code BatchQueue}). Callers
     * must have already removed the route from {@code MetricsStreamProcessor.entryWorkers} so no
     * new samples arrive here during the window.
     *
     * <p>Not safe to call concurrently with other {@code addHandler}/{@code removeHandler} on the
     * same L1 queue — the runtime-rule module serializes via its per-file lock.
     */
    public void drainAndDeregister() {
        // Unconditional flush: ignore lastSendTime so no merged data is left behind.
        mergeDataCache.read().forEach(nextWorker::in);
        lastSendTime = System.currentTimeMillis();
        l1Queue.removeHandler(metricsClass);
    }

    private class L1Handler implements HandlerConsumer<Metrics> {
        @Override
        public void consume(final List<Metrics> data) {
            onWork(data);
        }

        @Override
        public void onIdle() {
            // Refreshed here too, or the gauges would keep their last busy reading once traffic stops.
            QUEUE_USAGE_GAUGES.refreshIfDue(l1Queue, System.nanoTime());
            flush();
        }
    }
}
