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

package org.apache.skywalking.oap.server.exporter.provider.grpc;

import io.grpc.ManagedChannel;
import io.grpc.stub.StreamObserver;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.analysis.metrics.DataLabel;
import org.apache.skywalking.oap.server.core.analysis.metrics.DataTable;
import org.apache.skywalking.oap.server.core.analysis.metrics.IntValueHolder;
import org.apache.skywalking.oap.server.core.analysis.metrics.LabeledValueHolder;
import org.apache.skywalking.oap.server.core.analysis.metrics.LongValueHolder;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.analysis.metrics.MetricsMetaInfo;
import org.apache.skywalking.oap.server.core.analysis.metrics.WithMetadata;
import org.apache.skywalking.oap.server.core.exporter.ExportData;
import org.apache.skywalking.oap.server.core.exporter.ExportEvent;
import org.apache.skywalking.oap.server.core.exporter.MetricValuesExportService;
import org.apache.skywalking.oap.server.exporter.grpc.EventType;
import org.apache.skywalking.oap.server.exporter.grpc.ExportMetricValue;
import org.apache.skywalking.oap.server.exporter.grpc.ExportResponse;
import org.apache.skywalking.oap.server.exporter.grpc.KeyValue;
import org.apache.skywalking.oap.server.exporter.grpc.MetricExportServiceGrpc;
import org.apache.skywalking.oap.server.exporter.grpc.MetricValue;
import org.apache.skywalking.oap.server.exporter.grpc.SubscriptionMetric;
import org.apache.skywalking.oap.server.exporter.grpc.SubscriptionReq;
import org.apache.skywalking.oap.server.exporter.grpc.SubscriptionsResp;
import org.apache.skywalking.oap.server.exporter.provider.ExporterSetting;
import org.apache.skywalking.oap.server.exporter.provider.MetricFormatter;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueue;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueueConfig;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueueManager;
import org.apache.skywalking.oap.server.library.batchqueue.BufferStrategy;
import org.apache.skywalking.oap.server.library.batchqueue.ThreadPolicy;
import org.apache.skywalking.oap.server.library.client.grpc.GRPCClient;
import org.apache.skywalking.oap.server.library.util.CollectionUtils;

@Slf4j
public class GRPCMetricsExporter extends MetricFormatter implements MetricValuesExportService {
    /**
     * The period of subscription list fetching is hardcoded as 30s.
     */
    private static final long FETCH_SUBSCRIPTION_PERIOD = 30_000;
    private final ExporterSetting setting;
    private MetricExportServiceGrpc.MetricExportServiceStub exportServiceFutureStub;
    private MetricExportServiceGrpc.MetricExportServiceBlockingStub blockingStub;
    private BatchQueue<ExportData> queue;
    private ReentrantLock fetchListLock;
    private volatile List<SubscriptionMetric> subscriptionList;
    /**
     * Null when {@link #subscriptionList} is empty (meaning all INCREMENT metrics are exported);
     * otherwise maps subscribed metric names to their allowed event types.
     */
    private volatile Map<String, Set<ExportEvent.EventType>> subscriptionIndex;
    private volatile long lastFetchTimestamp = 0;

    public GRPCMetricsExporter(ExporterSetting setting) {
        this.setting = setting;
    }

    public void start() {
        GRPCClient client = new GRPCClient(setting.getGRPCTargetHost(), setting.getGRPCTargetPort());
        client.connect();
        ManagedChannel channel = client.getChannel();
        exportServiceFutureStub = MetricExportServiceGrpc.newStub(channel);
        blockingStub = MetricExportServiceGrpc.newBlockingStub(channel);
        this.queue = BatchQueueManager.create(
            "EXPORTER_GRPC_METRICS",
            BatchQueueConfig.<ExportData>builder()
                .threads(ThreadPolicy.fixed(1))
                .bufferSize(setting.getBufferSize())
                .strategy(BufferStrategy.BLOCKING)
                .consumer(this::consumeExportData)
                .maxIdleMs(200)
                .build()
        );
        subscriptionList = new ArrayList<>();
        subscriptionIndex = null;
        fetchListLock = new ReentrantLock();
    }

    @Override
    public void export(ExportEvent event) {
        Metrics metrics = event.getMetrics();
        if (metrics instanceof WithMetadata) {
            MetricsMetaInfo meta = ((WithMetadata) metrics).getMeta();
            final Map<String, Set<ExportEvent.EventType>> currentIndex = subscriptionIndex;
            if (currentIndex == null) {
                if (ExportEvent.EventType.INCREMENT.equals(event.getType())) {
                    queue.produce(new ExportData(meta, metrics, event.getType()));
                }
            } else {
                final Set<ExportEvent.EventType> subscribedTypes = currentIndex.get(meta.getMetricsName());
                if (subscribedTypes != null && subscribedTypes.contains(event.getType())) {
                    queue.produce(new ExportData(meta, metrics, event.getType()));
                }
            }

            fetchSubscriptionList();
        }
    }

    @Override
    public boolean isEnabled() {
        return setting.isEnableGRPCMetrics();
    }

    /**
     * Read the subscription list.
     */
    public void fetchSubscriptionList() {
        final long currentTimeMillis = System.currentTimeMillis();
        if (currentTimeMillis - lastFetchTimestamp > FETCH_SUBSCRIPTION_PERIOD) {
            fetchListLock.lock();
            try {
                if (currentTimeMillis - lastFetchTimestamp > FETCH_SUBSCRIPTION_PERIOD) {
                    lastFetchTimestamp = currentTimeMillis;
                    SubscriptionsResp subscription = blockingStub.withDeadlineAfter(10, TimeUnit.SECONDS)
                                                                 .subscription(SubscriptionReq.newBuilder().build());
                    final List<SubscriptionMetric> metricsList = subscription.getMetricsList();
                    subscriptionIndex = buildSubscriptionIndex(metricsList);
                    subscriptionList = metricsList;
                    log.debug("Get exporter subscription list, {}", subscriptionList);
                }
            } catch (Throwable e) {
                log.error("Getting exporter subscription list fails.", e);
            } finally {
                fetchListLock.unlock();
            }
        }
    }

    void consumeExportData(List<ExportData> data) {
        if (CollectionUtils.isNotEmpty(data)) {
            CountDownLatch completionLatch = new CountDownLatch(1);
            StreamObserver<ExportMetricValue> streamObserver =
                exportServiceFutureStub.withDeadlineAfter(10, TimeUnit.SECONDS)
                                       .export(
                                           new StreamObserver<ExportResponse>() {
                                               @Override
                                               public void onNext(
                                                   ExportResponse response) {

                                               }

                                               @Override
                                               public void onError(
                                                   Throwable throwable) {
                                                   log.error("Export metrics to {}:{} fails.",
                                                             setting.getGRPCTargetHost(),
                                                             setting.getGRPCTargetPort(), throwable
                                                   );
                                                   completionLatch.countDown();
                                               }

                                               @Override
                                               public void onCompleted() {
                                                   completionLatch.countDown();
                                               }
                                           });
            AtomicInteger exportNum = new AtomicInteger();

            data.forEach(row -> {
                ExportMetricValue.Builder builder = ExportMetricValue.newBuilder();

                Metrics metrics = row.getMetrics();
                if (metrics instanceof LongValueHolder) {
                    long value = ((LongValueHolder) metrics).getValue();
                    MetricValue.Builder valueBuilder = MetricValue.newBuilder();
                    valueBuilder.setLongValue(value);
                    builder.addMetricValues(valueBuilder);
                } else if (metrics instanceof IntValueHolder) {
                    long value = ((IntValueHolder) metrics).getValue();
                    MetricValue.Builder valueBuilder = MetricValue.newBuilder();
                    valueBuilder.setLongValue(value);
                    builder.addMetricValues(valueBuilder);
                } else if (metrics instanceof LabeledValueHolder) {
                    DataTable values = ((LabeledValueHolder) metrics).getValue();
                    values.keys().forEach(key -> {
                        MetricValue.Builder valueBuilder = MetricValue.newBuilder();
                        valueBuilder.setLongValue(values.get(key));
                        DataLabel labels = new DataLabel();
                        labels.put(key);
                        labels.forEach((labelName, LabelValue) -> {
                            KeyValue.Builder kvBuilder = KeyValue.newBuilder();
                            kvBuilder.setKey(labelName);
                            kvBuilder.setValue(LabelValue);
                            valueBuilder.addLabels(kvBuilder);
                        });
                        builder.addMetricValues(valueBuilder);
                    });
                } else {
                    return;
                }

                MetricsMetaInfo meta = row.getMeta();
                builder.setMetricName(meta.getMetricsName());
                builder.setEventType(
                    ExportEvent.EventType.INCREMENT.equals(row.getEventType()) ? EventType.INCREMENT : EventType.TOTAL);
                String entityName = getEntityName(meta);
                if (entityName == null) {
                    return;
                }
                builder.setEntityName(entityName);
                builder.setEntityId(meta.getId());

                builder.setTimeBucket(metrics.getTimeBucket());

                streamObserver.onNext(builder.build());
                exportNum.getAndIncrement();
            });

            streamObserver.onCompleted();

            final long startNanos = System.nanoTime();

            //For memory safe of oap, we must wait for the peer confirmation.
            while (true) {
                try {
                    if (completionLatch.await(2000L, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }

                final long waitMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                log.warn(
                    "Export {} metrics to {}:{}, wait {} milliseconds.", exportNum.get(),
                    setting.getGRPCTargetHost(),
                    setting.getGRPCTargetPort(), waitMillis
                );
            }

            final long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            log.debug(
                "Exported {} metrics to {}:{} in {} milliseconds.", exportNum.get(), setting.getGRPCTargetHost(),
                setting.getGRPCTargetPort(), elapsedMillis
            );
        }
        fetchSubscriptionList();
    }

    private static Map<String, Set<ExportEvent.EventType>> buildSubscriptionIndex(
            final List<SubscriptionMetric> metricsList) {
        if (CollectionUtils.isEmpty(metricsList)) {
            return null;
        }
        final Map<String, Set<ExportEvent.EventType>> index =
            new HashMap<>(Math.max(16, (int) (metricsList.size() / 0.75f) + 1));
        for (final SubscriptionMetric metric : metricsList) {
            final ExportEvent.EventType mappedType = mapEventType(metric.getEventType());
            if (mappedType != null) {
                index.computeIfAbsent(metric.getMetricName(), k -> EnumSet.noneOf(ExportEvent.EventType.class))
                     .add(mappedType);
            }
        }
        return index;
    }

    private static ExportEvent.EventType mapEventType(
            final org.apache.skywalking.oap.server.exporter.grpc.EventType subscriptionType) {
        if (EventType.INCREMENT.equals(subscriptionType)) {
            return ExportEvent.EventType.INCREMENT;
        }
        if (EventType.TOTAL.equals(subscriptionType)) {
            return ExportEvent.EventType.TOTAL;
        }
        return null;
    }
}
