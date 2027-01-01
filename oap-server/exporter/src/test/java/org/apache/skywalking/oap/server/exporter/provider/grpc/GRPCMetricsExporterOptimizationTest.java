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
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import io.grpc.util.MutableHandlerRegistry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.analysis.metrics.MetricsMetaInfo;
import org.apache.skywalking.oap.server.core.analysis.metrics.WithMetadata;
import org.apache.skywalking.oap.server.core.exporter.ExportData;
import org.apache.skywalking.oap.server.core.exporter.ExportEvent;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.exporter.grpc.EventType;
import org.apache.skywalking.oap.server.exporter.grpc.ExportMetricValue;
import org.apache.skywalking.oap.server.exporter.grpc.ExportResponse;
import org.apache.skywalking.oap.server.exporter.grpc.MetricExportServiceGrpc;
import org.apache.skywalking.oap.server.exporter.grpc.SubscriptionMetric;
import org.apache.skywalking.oap.server.exporter.grpc.SubscriptionReq;
import org.apache.skywalking.oap.server.exporter.grpc.SubscriptionsResp;
import org.apache.skywalking.oap.server.exporter.provider.ExporterSetting;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueue;
import org.apache.skywalking.oap.server.library.batchqueue.BatchQueueManager;
import org.apache.skywalking.oap.server.testing.util.ReflectUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(value = 15, unit = TimeUnit.SECONDS)
class GRPCMetricsExporterOptimizationTest {

    private GRPCMetricsExporter exporter;
    private Server server;
    private ManagedChannel channel;
    private MockedStatic<DefaultScopeDefine> defineMockedStatic;
    private final AtomicInteger receivedCount = new AtomicInteger();
    private final AtomicBoolean failExport = new AtomicBoolean(false);
    private final List<SubscriptionMetric> serverSubscriptions = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        final MutableHandlerRegistry serviceRegistry = new MutableHandlerRegistry();
        final String name = UUID.randomUUID().toString();
        server = InProcessServerBuilder.forName(name).fallbackHandlerRegistry(serviceRegistry).build().start();
        channel = InProcessChannelBuilder.forName(name).build();

        final MetricExportServiceGrpc.MetricExportServiceImplBase service =
            new MetricExportServiceGrpc.MetricExportServiceImplBase() {
                @Override
                public StreamObserver<ExportMetricValue> export(final StreamObserver<ExportResponse> responseObserver) {
                    return new StreamObserver<ExportMetricValue>() {
                        @Override
                        public void onNext(final ExportMetricValue value) {
                            receivedCount.incrementAndGet();
                        }

                        @Override
                        public void onError(final Throwable t) {
                            responseObserver.onError(t);
                        }

                        @Override
                        public void onCompleted() {
                            if (failExport.get()) {
                                responseObserver.onError(Status.UNAVAILABLE.asRuntimeException());
                                return;
                            }
                            responseObserver.onNext(ExportResponse.newBuilder().build());
                            responseObserver.onCompleted();
                        }
                    };
                }

                @Override
                public void subscription(final SubscriptionReq request,
                                         final StreamObserver<SubscriptionsResp> responseObserver) {
                    responseObserver.onNext(
                        SubscriptionsResp.newBuilder().addAllMetrics(serverSubscriptions).build()
                    );
                    responseObserver.onCompleted();
                }
            };
        serviceRegistry.addService(service);

        final ExporterSetting setting = new ExporterSetting();
        setting.setGRPCTargetHost("localhost");
        setting.setGRPCTargetPort(9870);
        exporter = new GRPCMetricsExporter(setting);
        exporter.start();
        ReflectUtil.setInternalState(exporter, "blockingStub", MetricExportServiceGrpc.newBlockingStub(channel));
        ReflectUtil.setInternalState(exporter, "exportServiceFutureStub", MetricExportServiceGrpc.newStub(channel));

        defineMockedStatic = Mockito.mockStatic(DefaultScopeDefine.class);
        when(DefaultScopeDefine.inServiceCatalog(DefaultScopeDefine.SERVICE)).thenReturn(true);
    }

    @AfterEach
    void tearDown() throws Exception {
        BatchQueueManager.shutdown("EXPORTER_GRPC_METRICS");
        channel.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
        server.shutdownNow().awaitTermination(10, TimeUnit.SECONDS);
        defineMockedStatic.close();
    }

    @Test
    void wakesImmediatelyOnCompletionAndErrorWithoutPollingFloor() {
        final MetricsMetaInfo meta = new MetricsMetaInfo(
            "svc_resp_time", DefaultScopeDefine.SERVICE, IDManager.ServiceID.buildId("svc-a", true)
        );
        final List<ExportData> batch = Collections.singletonList(
            new ExportData(meta, new MockLongValueMetrics(), ExportEvent.EventType.INCREMENT)
        );

        // Warm up the in-process channel
        exporter.consumeExportData(batch);
        receivedCount.set(0);

        final long startNanos = System.nanoTime();
        for (int i = 0; i < 10; i++) {
            exporter.consumeExportData(batch);
        }
        final long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertEquals(10, receivedCount.get());
        assertTrue(
            elapsedMillis < 800L,
            "10 in-process export batches should finish well below 10x100ms polling floor, took " + elapsedMillis + "ms"
        );

        failExport.set(true);
        final long errorStartNanos = System.nanoTime();
        exporter.consumeExportData(batch);
        final long errorElapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - errorStartNanos);
        assertTrue(
            errorElapsedMillis < 500L,
            "onError should wake consumeExportData immediately, took " + errorElapsedMillis + "ms"
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void matchesIndexedSubscriptionsByMetricNameAndEventType() {
        final List<ExportData> produced = new ArrayList<>();
        final BatchQueue<ExportData> mockQueue = mock(BatchQueue.class);
        doAnswer(inv -> {
            produced.add(inv.getArgument(0));
            return true;
        }).when(mockQueue).produce(any(ExportData.class));
        ReflectUtil.setInternalState(exporter, "queue", mockQueue);

        // Empty subscription list: exports INCREMENT only
        exporter.fetchSubscriptionList();
        exporter.export(new ExportEvent(new NamedMetrics("any_metric"), ExportEvent.EventType.INCREMENT));
        exporter.export(new ExportEvent(new NamedMetrics("any_metric"), ExportEvent.EventType.TOTAL));
        assertEquals(1, produced.size());
        produced.clear();

        // Populate subscriptions for INCREMENT, TOTAL, and both
        serverSubscriptions.add(
            SubscriptionMetric.newBuilder().setMetricName("inc_only").setEventType(EventType.INCREMENT).build()
        );
        serverSubscriptions.add(
            SubscriptionMetric.newBuilder().setMetricName("total_only").setEventType(EventType.TOTAL).build()
        );
        serverSubscriptions.add(
            SubscriptionMetric.newBuilder().setMetricName("both_types").setEventType(EventType.INCREMENT).build()
        );
        serverSubscriptions.add(
            SubscriptionMetric.newBuilder().setMetricName("both_types").setEventType(EventType.TOTAL).build()
        );
        ReflectUtil.setInternalState(exporter, "lastFetchTimestamp", 0L);
        exporter.fetchSubscriptionList();

        exporter.export(new ExportEvent(new NamedMetrics("inc_only"), ExportEvent.EventType.INCREMENT));
        exporter.export(new ExportEvent(new NamedMetrics("inc_only"), ExportEvent.EventType.TOTAL));
        exporter.export(new ExportEvent(new NamedMetrics("total_only"), ExportEvent.EventType.INCREMENT));
        exporter.export(new ExportEvent(new NamedMetrics("total_only"), ExportEvent.EventType.TOTAL));
        exporter.export(new ExportEvent(new NamedMetrics("both_types"), ExportEvent.EventType.INCREMENT));
        exporter.export(new ExportEvent(new NamedMetrics("both_types"), ExportEvent.EventType.TOTAL));
        exporter.export(new ExportEvent(new NamedMetrics("unsubscribed"), ExportEvent.EventType.INCREMENT));

        assertEquals(4, produced.size());
        assertEquals("inc_only", produced.get(0).getMeta().getMetricsName());
        assertEquals(ExportEvent.EventType.INCREMENT, produced.get(0).getEventType());
        assertEquals("total_only", produced.get(1).getMeta().getMetricsName());
        assertEquals(ExportEvent.EventType.TOTAL, produced.get(1).getEventType());
        assertEquals("both_types", produced.get(2).getMeta().getMetricsName());
        assertEquals(ExportEvent.EventType.INCREMENT, produced.get(2).getEventType());
        assertEquals("both_types", produced.get(3).getMeta().getMetricsName());
        assertEquals(ExportEvent.EventType.TOTAL, produced.get(3).getEventType());
    }

    private static class NamedMetrics extends MockLongValueMetrics implements WithMetadata {
        private final MetricsMetaInfo meta;

        NamedMetrics(final String metricName) {
            this.meta = new MetricsMetaInfo(
                metricName, DefaultScopeDefine.SERVICE, IDManager.ServiceID.buildId("svc-a", true)
            );
        }

        @Override
        public MetricsMetaInfo getMeta() {
            return meta;
        }
    }
}
