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
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.ServerClock;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.exporter.ExportEvent;
import org.apache.skywalking.oap.server.core.status.ServerStatusService;
import org.apache.skywalking.oap.server.core.storage.IMetricsDAO;
import org.apache.skywalking.oap.server.core.storage.model.Model;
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
 * MetricsPersistentMinWorker is an extension of {@link MetricsPersistentWorker} and focuses on the
 * Minute Metrics data persistent.
 *
 * <p>All metric types (OAL and MAL) share a single {@link BatchQueue} with adaptive partitioning.
 * The {@code typeHash()} partition selector ensures same metric class lands on the same partition,
 * so each handler's {@link org.apache.skywalking.oap.server.core.analysis.data.ReadWriteSafeCache}
 * is only accessed by one drain thread.
 */
@Slf4j
public class MetricsPersistentMinWorker extends MetricsPersistentWorker {
    private static final String L2_QUEUE_NAME = "METRICS_L2_PERSISTENCE";
    private static final BatchQueueConfig<Metrics> L2_QUEUE_CONFIG =
        BatchQueueConfig.<Metrics>builder()
            .threads(ThreadPolicy.cpuCoresWithBase(1, 0.25))
            .partitions(PartitionPolicy.adaptive())
            .balancer(DrainBalancer.throughputWeighted(), 10_000)
            .bufferSize(2_000)
            .strategy(BufferStrategy.BLOCKING)
            .minIdleMs(1)
            .maxIdleMs(50)
            // onIdle() only refreshes the queue usage gauges, which refresh at most every 5 s.
            .absentTypeNotifyIntervalMs(100)
            .build();

    private static QueueUsageGauges QUEUE_USAGE_GAUGES;

    private final BatchQueue<Metrics> l2Queue;

    /**
     * The counter of the metrics too far ahead of the OAP clock when they reach this worker. They are persisted anyway.
     * L1 has aggregated them before, so this isn't the number of telemetry samples received by OAP.
     */
    private final CounterMetrics tooNewMetricsCounter;

    /**
     * @since 9.4.0
     */
    private final ServerStatusService serverStatusService;

    // Not going to expose this as a configuration, only for testing purpose
    private final boolean isTestingTTL = "true".equalsIgnoreCase(System.getenv("TESTING_TTL"));

    MetricsPersistentMinWorker(ModuleDefineHolder moduleDefineHolder, Model model, IMetricsDAO metricsDAO,
                               AbstractWorker<Metrics> nextAlarmWorker, AbstractWorker<ExportEvent> nextExportWorker,
                               MetricsTransWorker transWorker, boolean supportUpdate,
                               long storageSessionTimeout, int metricsDataTTL, MetricStreamKind kind,
                               Class<? extends Metrics> metricsClass) {
        super(
            moduleDefineHolder, model, metricsDAO, nextAlarmWorker, nextExportWorker, transWorker, supportUpdate,
            storageSessionTimeout, metricsDataTTL, kind
        );

        this.l2Queue = BatchQueueManager.getOrCreate(L2_QUEUE_NAME, L2_QUEUE_CONFIG);

        serverStatusService = moduleDefineHolder.find(CoreModule.NAME).provider().getService(ServerStatusService.class);
        serverStatusService.registerWatcher(this);

        final MetricsCreator metricsCreator = moduleDefineHolder.find(TelemetryModule.NAME)
                                                                .provider()
                                                                .getService(MetricsCreator.class);
        tooNewMetricsCounter = metricsCreator.createCounter(
            "metrics_persistent_too_new_total",
            "The number of metrics too far ahead of the OAP clock when they reach the minute persistence worker, "
                + "after the L1 aggregation. They are persisted anyway.",
            MetricsTag.EMPTY_KEY, MetricsTag.EMPTY_VALUE
        );
        // Export the series from the start, or increase() misses the first count.
        tooNewMetricsCounter.inc(0);
        if (QUEUE_USAGE_GAUGES == null) {
            QUEUE_USAGE_GAUGES = new QueueUsageGauges(
                metricsCreator, "2", "The percentage of queue used in L2 persistence.");
        }

        // No weight differentiation at L2. After L1 pre-aggregation, both OAL and MAL
        // produce one item per (metric_type × entity) per minute — similar burst patterns
        // and throughput. The OAL per-request amplification is absorbed by L1, so at L2
        // there is no meaningful throughput difference to justify partition weight tuning.
        // L2 buffer is also much smaller (2,000 vs 20,000), so the memory overhead of
        // extra partitions is modest (~16 MB total vs L1's ~167 MB).
        l2Queue.addHandler(metricsClass, new L2Handler());
    }

    /**
     * Accept all metrics data and push them into the queue for serial processing
     */
    @Override
    public void in(Metrics metrics) {
        final var isExpired = getMetricsDAO().isExpiredCache(getModel(), metrics, System.currentTimeMillis(), getMetricsDataTTL());
        if (isExpired && !isTestingTTL) {
            getExpiredMetricsCounter().inc();
            log.debug("Receiving expired metrics: {}, time: {}, ignored", metrics.id(), metrics.getTimeBucket());
            return;
        }
        if (ServerClock.SYSTEM.isAhead(metrics.getTimeBucket(), ServerClock.TOLERATED_MINUTES_AHEAD)) {
            tooNewMetricsCounter.inc();
        }
        getAggregationCounter().inc();
        l2Queue.produce(metrics);
    }

    /**
     * Deregister this worker's L2 handler for runtime-rule hot-remove. Does not flush pending
     * data — callers must invoke {@link #drainPendingRequests()} and submit the returned requests
     * via {@code IBatchDAO.flush} first if they want the L2 cache drained to storage.
     *
     * <p>Any samples still buffered in the L2 queue partition for this metric class after this
     * call will hit the null-handler path and be dropped (logged once). Callers must have already
     * unregistered from {@code MetricsStreamProcessor.entryWorkers} and drained the L1 side
     * ({@link MetricsAggregateWorker#drainAndDeregister()}) so no new samples enter the L2 queue.
     *
     * <p>Not safe to call concurrently with {@code addHandler}/{@code removeHandler} on the same
     * L2 queue — the runtime-rule module serializes via its per-file lock.
     *
     * @param metricsClass the metrics class whose handler should be removed; must match the class
     *                     this worker was constructed with.
     */
    public void deregisterFromL2Queue(final Class<? extends Metrics> metricsClass) {
        l2Queue.removeHandler(metricsClass);
    }

    private class L2Handler implements HandlerConsumer<Metrics> {
        @Override
        public void consume(List<Metrics> data) {
            QUEUE_USAGE_GAUGES.refreshIfDue(l2Queue, System.nanoTime());
            onWork(data);
        }

        @Override
        public void onIdle() {
            // Refreshed here too, or the gauges would keep their last busy reading once traffic stops.
            QUEUE_USAGE_GAUGES.refreshIfDue(l2Queue, System.nanoTime());
        }
    }
}
