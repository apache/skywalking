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

package org.apache.skywalking.oap.server.receiver.envoy;

import io.prometheus.client.Metrics;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.server.library.util.prometheus.metrics.Metric;
import org.apache.skywalking.oap.server.receiver.envoy.metrics.adapters.ClusterManagerMetricsAdapter;
import org.apache.skywalking.oap.server.receiver.envoy.metrics.adapters.ListenerMetricsAdapter;
import org.apache.skywalking.oap.server.receiver.envoy.metrics.adapters.ProtoMetricFamily2MetricsAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class ProtoMetricFamily2MetricsAdapterTest {
    private static final long TIME = 1_700_000_040_000L;

    @ParameterizedTest
    @EnumSource(value = Metrics.MetricType.class, names = {"COUNTER", "GAUGE", "HISTOGRAM"})
    void everyTypeKeepsItsTime(final Metrics.MetricType type) {
        assertEquals(List.of(TIME), timesOf(type, TIME));
    }

    @Test
    void aTimeInNanosecondsIsConverted() {
        assertEquals(List.of(TIME), timesOf(Metrics.MetricType.HISTOGRAM, TIME * 1_000_000));
    }

    private static List<Long> timesOf(final Metrics.MetricType type, final long time) {
        final Metrics.MetricFamily family = Metrics.MetricFamily.newBuilder()
            .setName("server.requests")
            .setType(type)
            .addMetric(Metrics.Metric.newBuilder().setTimestampMs(time))
            .build();
        return new ProtoMetricFamily2MetricsAdapter(
            family, mock(ClusterManagerMetricsAdapter.class), mock(ListenerMetricsAdapter.class))
            .adapt().map(Metric::getTimestamp).collect(Collectors.toList());
    }
}
