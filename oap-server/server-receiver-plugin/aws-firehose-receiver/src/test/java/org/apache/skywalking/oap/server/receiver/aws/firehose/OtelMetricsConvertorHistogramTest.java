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

package org.apache.skywalking.oap.server.receiver.aws.firehose;

import io.opentelemetry.proto.collector.metrics.firehose.v0_7.ExportMetricsServiceRequest;
import io.opentelemetry.proto.metrics.firehose.v0_7.DoubleDataPoint;
import io.opentelemetry.proto.metrics.firehose.v0_7.DoubleGauge;
import io.opentelemetry.proto.metrics.firehose.v0_7.DoubleHistogram;
import io.opentelemetry.proto.metrics.firehose.v0_7.DoubleHistogramDataPoint;
import io.opentelemetry.proto.metrics.firehose.v0_7.DoubleSum;
import io.opentelemetry.proto.metrics.firehose.v0_7.DoubleSummary;
import io.opentelemetry.proto.metrics.firehose.v0_7.DoubleSummaryDataPoint;
import io.opentelemetry.proto.metrics.firehose.v0_7.InstrumentationLibraryMetrics;
import io.opentelemetry.proto.metrics.firehose.v0_7.IntDataPoint;
import io.opentelemetry.proto.metrics.firehose.v0_7.IntGauge;
import io.opentelemetry.proto.metrics.firehose.v0_7.IntHistogram;
import io.opentelemetry.proto.metrics.firehose.v0_7.IntHistogramDataPoint;
import io.opentelemetry.proto.metrics.firehose.v0_7.IntSum;
import io.opentelemetry.proto.metrics.firehose.v0_7.Metric;
import io.opentelemetry.proto.metrics.firehose.v0_7.ResourceMetrics;
import java.util.ArrayList;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OtelMetricsConvertorHistogramTest {
    @Test
    void histogramBucketCountsAreCopiedFromTheFirehoseRequest() {
        final IntHistogramDataPoint intPoint = IntHistogramDataPoint.newBuilder()
            .setCount(6).setSum(10).setTimeUnixNano(1000000)
            .addBucketCounts(2).addBucketCounts(3).addBucketCounts(1)
            .addExplicitBounds(1.0).addExplicitBounds(2.0)
            .build();
        final DoubleHistogramDataPoint doublePoint = DoubleHistogramDataPoint.newBuilder()
            .setCount(6).setSum(10.0).setTimeUnixNano(1000000)
            .addBucketCounts(2).addBucketCounts(3).addBucketCounts(1)
            .addExplicitBounds(1.0).addExplicitBounds(2.0)
            .build();
        final InstrumentationLibraryMetrics ilm = InstrumentationLibraryMetrics.newBuilder()
            .addMetrics(Metric.newBuilder().setName("int_hist")
                             .setIntHistogram(IntHistogram.newBuilder().addDataPoints(intPoint).build()).build())
            .addMetrics(Metric.newBuilder().setName("double_hist")
                             .setDoubleHistogram(DoubleHistogram.newBuilder().addDataPoints(doublePoint).build()).build())
            .build();
        final io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest converted =
            convert(ilm);
        final io.opentelemetry.proto.metrics.v1.ScopeMetrics scope =
            converted.getResourceMetrics(0).getScopeMetrics(0);
        assertEquals(2, scope.getMetricsCount());
        for (final io.opentelemetry.proto.metrics.v1.Metric metric : scope.getMetricsList()) {
            final io.opentelemetry.proto.metrics.v1.HistogramDataPoint point = metric.getHistogram().getDataPoints(0);
            assertEquals(Arrays.asList(2L, 3L, 1L), new ArrayList<>(point.getBucketCountsList()), metric.getName());
            assertEquals(Arrays.asList(1.0, 2.0), new ArrayList<>(point.getExplicitBoundsList()), metric.getName());
        }
    }

    @Test
    void intAndDoubleGaugesArePreserved() {
        final InstrumentationLibraryMetrics ilm = InstrumentationLibraryMetrics.newBuilder()
            .addMetrics(Metric.newBuilder().setName("int_gauge")
                             .setIntGauge(IntGauge.newBuilder().addDataPoints(
                                 IntDataPoint.newBuilder().setValue(42).setTimeUnixNano(1000000).build()).build()).build())
            .addMetrics(Metric.newBuilder().setName("double_gauge")
                             .setDoubleGauge(DoubleGauge.newBuilder().addDataPoints(
                                 DoubleDataPoint.newBuilder().setValue(3.5).setTimeUnixNano(1000000).build()).build()).build())
            .build();
        final io.opentelemetry.proto.metrics.v1.ScopeMetrics scope =
            convert(ilm).getResourceMetrics(0).getScopeMetrics(0);
        assertEquals(2, scope.getMetricsCount());
        assertEquals(42L, scope.getMetrics(0).getGauge().getDataPoints(0).getAsInt());
        assertEquals(3.5, scope.getMetrics(1).getGauge().getDataPoints(0).getAsDouble());
    }

    @Test
    void intAndDoubleSumsArePreserved() {
        final InstrumentationLibraryMetrics ilm = InstrumentationLibraryMetrics.newBuilder()
            .addMetrics(Metric.newBuilder().setName("int_sum")
                             .setIntSum(IntSum.newBuilder().addDataPoints(
                                 IntDataPoint.newBuilder().setValue(7).setTimeUnixNano(1000000).build()).build()).build())
            .addMetrics(Metric.newBuilder().setName("double_sum")
                             .setDoubleSum(DoubleSum.newBuilder().addDataPoints(
                                 DoubleDataPoint.newBuilder().setValue(8.5).setTimeUnixNano(1000000).build()).build()).build())
            .build();
        final io.opentelemetry.proto.metrics.v1.ScopeMetrics scope =
            convert(ilm).getResourceMetrics(0).getScopeMetrics(0);
        assertEquals(2, scope.getMetricsCount());
        assertEquals(7L, scope.getMetrics(0).getSum().getDataPoints(0).getAsInt());
        assertEquals(8.5, scope.getMetrics(1).getSum().getDataPoints(0).getAsDouble());
    }

    @Test
    void summaryIsPreserved() {
        final DoubleSummaryDataPoint point = DoubleSummaryDataPoint.newBuilder()
            .setCount(4).setSum(9.0).setTimeUnixNano(1000000)
            .addQuantileValues(DoubleSummaryDataPoint.ValueAtQuantile.newBuilder()
                                   .setQuantile(0.5).setValue(2.5).build())
            .build();
        final InstrumentationLibraryMetrics ilm = InstrumentationLibraryMetrics.newBuilder()
            .addMetrics(Metric.newBuilder().setName("summary")
                             .setDoubleSummary(DoubleSummary.newBuilder().addDataPoints(point).build()).build())
            .build();
        final io.opentelemetry.proto.metrics.v1.Metric metric =
            convert(ilm).getResourceMetrics(0).getScopeMetrics(0).getMetrics(0);
        assertTrue(metric.hasSummary());
        final io.opentelemetry.proto.metrics.v1.SummaryDataPoint converted =
            metric.getSummary().getDataPoints(0);
        assertEquals(4L, converted.getCount());
        assertEquals(9.0, converted.getSum());
        assertEquals(0.5, converted.getQuantileValues(0).getQuantile());
        assertEquals(2.5, converted.getQuantileValues(0).getValue());
    }

    private static io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest convert(
        final InstrumentationLibraryMetrics ilm) {
        final ExportMetricsServiceRequest source = ExportMetricsServiceRequest.newBuilder()
            .addResourceMetrics(ResourceMetrics.newBuilder().addInstrumentationLibraryMetrics(ilm).build())
            .build();
        return OtelMetricsConvertor.convertExportMetricsRequest(source);
    }
}
