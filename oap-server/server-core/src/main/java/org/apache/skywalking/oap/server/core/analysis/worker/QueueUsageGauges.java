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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueue;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueueStats;
import org.apache.skywalking.oap.server.telemetry.api.GaugeMetrics;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.api.MetricsTag;

/**
 * The {@code metrics_aggregation_queue_used_percentage} gauges of one metrics queue level: the whole
 * queue ({@code slot=total}) and its {@value #TOP_N} fullest partitions ({@code slot=top1..top10}).
 *
 * <p>A refresh locks every partition to read its size and sorts the partitions. The drain threads
 * call {@link #refreshIfDue} after every batch and from {@code onIdle()}, so it reads the queue at
 * most once per {@link #REFRESH_INTERVAL_MS} for the level, on whichever drain thread gets there first.
 * Only the owner of a type the queue has received gets {@code onIdle()}, so once runtime-rule hot-remove
 * takes away every such type and no other traffic arrives, the gauges keep their last reading.
 */
final class QueueUsageGauges {
    static final long REFRESH_INTERVAL_MS = 5_000;
    private static final long REFRESH_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(REFRESH_INTERVAL_MS);
    private static final int TOP_N = 10;

    private final GaugeMetrics total;
    private final GaugeMetrics[] top = new GaugeMetrics[TOP_N];
    private final AtomicLong nextRefreshNanos = new AtomicLong(System.nanoTime());

    /**
     * @param metricsCreator creates the gauges
     * @param level          the {@code level} label: {@code 1} for L1 aggregation, {@code 2} for L2 persistence
     * @param tips           the gauges' help text
     */
    QueueUsageGauges(final MetricsCreator metricsCreator, final String level, final String tips) {
        final MetricsTag.Keys keys = new MetricsTag.Keys("level", "slot");
        total = metricsCreator.createGauge(
            "metrics_aggregation_queue_used_percentage", tips, keys, new MetricsTag.Values(level, "total"));
        for (int i = 0; i < TOP_N; i++) {
            top[i] = metricsCreator.createGauge(
                "metrics_aggregation_queue_used_percentage", tips, keys, new MetricsTag.Values(level, "top" + (i + 1)));
        }
    }

    /**
     * Set the gauges from the queue's current usage, unless they were set less than
     * {@link #REFRESH_INTERVAL_MS} before {@code nowNanos}.
     *
     * @param queue    the queue of this level
     * @param nowNanos the caller's {@link System#nanoTime()}
     */
    void refreshIfDue(final BatchQueue<?> queue, final long nowNanos) {
        final long due = nextRefreshNanos.get();
        if (nowNanos - due < 0 || !nextRefreshNanos.compareAndSet(due, nowNanos + REFRESH_INTERVAL_NANOS)) {
            return;
        }
        final BatchQueueStats stats = queue.stats();
        total.setValue(stats.totalUsedPercentage());
        final List<BatchQueueStats.PartitionUsage> topPartitions = stats.topN(TOP_N);
        for (int i = 0; i < TOP_N; i++) {
            top[i].setValue(i < topPartitions.size() ? topPartitions.get(i).getUsedPercentage() : 0);
        }
    }
}
