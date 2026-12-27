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
import io.opentelemetry.proto.metrics.firehose.v0_7.DoubleHistogram;
import io.opentelemetry.proto.metrics.firehose.v0_7.DoubleHistogramDataPoint;
import io.opentelemetry.proto.metrics.firehose.v0_7.InstrumentationLibraryMetrics;
import io.opentelemetry.proto.metrics.firehose.v0_7.IntHistogram;
import io.opentelemetry.proto.metrics.firehose.v0_7.IntHistogramDataPoint;
import io.opentelemetry.proto.metrics.firehose.v0_7.Metric;
import io.opentelemetry.proto.metrics.firehose.v0_7.ResourceMetrics;
import java.util.ArrayList;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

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
        final ExportMetricsServiceRequest source = ExportMetricsServiceRequest.newBuilder()
            .addResourceMetrics(ResourceMetrics.newBuilder().addInstrumentationLibraryMetrics(ilm).build())
            .build();

        final io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest converted =
            OtelMetricsConvertor.convertExportMetricsRequest(source);
        final io.opentelemetry.proto.metrics.v1.ScopeMetrics scope =
            converted.getResourceMetrics(0).getScopeMetrics(0);
        assertEquals(2, scope.getMetricsCount());
        for (final io.opentelemetry.proto.metrics.v1.Metric metric : scope.getMetricsList()) {
            final io.opentelemetry.proto.metrics.v1.HistogramDataPoint point = metric.getHistogram().getDataPoints(0);
            assertEquals(Arrays.asList(2L, 3L, 1L), new ArrayList<>(point.getBucketCountsList()), metric.getName());
            assertEquals(Arrays.asList(1.0, 2.0), new ArrayList<>(point.getExplicitBoundsList()), metric.getName());
        }
    }
}
