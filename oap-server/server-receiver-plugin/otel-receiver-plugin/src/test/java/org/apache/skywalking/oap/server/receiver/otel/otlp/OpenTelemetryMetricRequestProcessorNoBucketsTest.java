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

package org.apache.skywalking.oap.server.receiver.otel.otlp;

import com.google.common.collect.ImmutableMap;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.metrics.v1.AggregationTemporality;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogram;
import io.opentelemetry.proto.metrics.v1.ExponentialHistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Histogram;
import io.opentelemetry.proto.metrics.v1.HistogramDataPoint;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.metrics.v1.ResourceMetrics;
import io.opentelemetry.proto.metrics.v1.ScopeMetrics;
import io.opentelemetry.proto.metrics.v1.Sum;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.skywalking.oap.meter.analyzer.v2.MetricConvert;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Sample;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.receiver.otel.OtelMetricReceiverConfig;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.none.MetricsCreatorNoop;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A histogram can come without buckets, such as a timer of Micrometer 1.17 with its default settings. Its count and
 * sum, and the other metrics of the request, must still reach the MAL rules.
 */
public class OpenTelemetryMetricRequestProcessorNoBucketsTest {
    private static final long TIME_NANOS = 1_767_225_600_000_000_000L;
    private static final Metric ORDERS =
        Metric.newBuilder()
              .setName("orders.created")
              .setSum(Sum.newBuilder()
                         .setAggregationTemporality(AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE)
                         .setIsMonotonic(true)
                         .addDataPoints(NumberDataPoint.newBuilder().setTimeUnixNano(TIME_NANOS).setAsInt(7)))
              .build();

    private final MetricConvert convert = mock(MetricConvert.class);
    private OpenTelemetryMetricRequestProcessor processor;

    @BeforeEach
    public void setUp() {
        final ModuleManager manager = mock(ModuleManager.class);
        final ModuleProviderHolder holder = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder provider = mock(ModuleServiceHolder.class);
        when(manager.find(TelemetryModule.NAME)).thenReturn(holder);
        when(holder.provider()).thenReturn(provider);
        when(provider.getService(MetricsCreator.class)).thenReturn(new MetricsCreatorNoop());
        processor = new OpenTelemetryMetricRequestProcessor(manager, new OtelMetricReceiverConfig());
        processor.addOrReplaceConverter("otel-rules:shop", convert);
    }

    @Test
    public void histogramWithoutBucketsKeepsItsCountAndSum() {
        final HistogramDataPoint withoutBuckets = HistogramDataPoint.newBuilder()
                                                                    .setTimeUnixNano(TIME_NANOS)
                                                                    .setCount(3)
                                                                    .setSum(120.5)
                                                                    .build();
        final Map<String, Map<String, Double>> samples = process(
            Metric.newBuilder()
                  .setName("http.server.requests")
                  .setHistogram(Histogram.newBuilder().addDataPoints(withoutBuckets))
                  .build());

        assertEquals(
            Map.of(
                "orders_created", Map.of("", 7.0),
                "http_server_requests_count", Map.of("", 3.0),
                "http_server_requests_sum", Map.of("", 120.5)
            ), samples);
    }

    /**
     * The zeros are only in the zero_count of an exponential histogram, which has no buckets then.
     */
    @Test
    public void exponentialHistogramOfZerosKeepsItsCountAndSum() {
        final Map<String, Map<String, Double>> samples = process(
            exponentialHistogram(ExponentialHistogramDataPoint.newBuilder().setCount(3).setZeroCount(3)));

        assertEquals(
            Map.of(
                "orders_created", Map.of("", 7.0),
                "retries_count", Map.of("", 3.0),
                "retries_sum", Map.of("", 0.0)
            ), samples);
    }

    @Test
    public void exponentialHistogramOfNegativeValuesKeepsItsBuckets() {
        // with scale 0 the buckets end at powers of 2: one value in [-2, -1) and two values in [-4, -2)
        final Map<String, Map<String, Double>> samples = process(
            exponentialHistogram(
                ExponentialHistogramDataPoint.newBuilder()
                                             .setCount(3)
                                             .setSum(-7.5)
                                             .setNegative(ExponentialHistogramDataPoint.Buckets.newBuilder()
                                                                                               .addBucketCounts(1)
                                                                                               .addBucketCounts(2))));

        assertEquals(
            Map.of(
                "orders_created", Map.of("", 7.0),
                "retries_count", Map.of("", 3.0),
                "retries_sum", Map.of("", -7.5),
                "retries", Map.of("-1.0", 1.0, "-2.0", 2.0)
            ), samples);
    }

    private static Metric exponentialHistogram(final ExponentialHistogramDataPoint.Builder point) {
        return Metric.newBuilder()
                     .setName("retries")
                     .setExponentialHistogram(
                         ExponentialHistogram.newBuilder().addDataPoints(point.setTimeUnixNano(TIME_NANOS)))
                     .build();
    }

    /**
     * Sends the histogram together with a counter.
     *
     * @return what the MAL rules get, as metric name -> le label, empty if there is none -> value
     */
    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Double>> process(final Metric histogram) {
        processor.processMetricsRequest(
            ExportMetricsServiceRequest.newBuilder()
                                       .addResourceMetrics(ResourceMetrics.newBuilder().addScopeMetrics(
                                           ScopeMetrics.newBuilder().addMetrics(histogram).addMetrics(ORDERS)))
                                       .build());
        final ArgumentCaptor<ImmutableMap<String, SampleFamily>> captor = ArgumentCaptor.forClass(ImmutableMap.class);
        verify(convert).toMeter(captor.capture());
        return captor.getValue().entrySet().stream().collect(Collectors.toMap(
            Map.Entry::getKey,
            family -> Stream.of(family.getValue().samples).collect(Collectors.toMap(
                sample -> sample.getLabels().getOrDefault("le", ""), Sample::getValue))
        ));
    }
}
