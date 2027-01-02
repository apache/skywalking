/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.skywalking.oap.meter.analyzer.v2.prometheus;

import com.google.common.collect.ImmutableMap;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.apache.skywalking.oap.server.library.util.prometheus.metrics.Gauge;
import org.apache.skywalking.oap.server.library.util.prometheus.metrics.Histogram;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class PrometheusMetricConverterTest {
    private static final long TIMESTAMP = 1L;

    @Test
    public void escapedNameReplacesDotsAndSlashes() {
        assertEquals(
            "cluster_outbound|9080||reviews_default_svc_cluster_local_upstream_rq_total",
            PrometheusMetricConverter.escapedName("cluster.outbound|9080||reviews.default.svc.cluster.local.upstream_rq_total"));
        assertEquals("a_b_c", PrometheusMetricConverter.escapedName("a/b.c"));
        assertEquals("plain_name", PrometheusMetricConverter.escapedName("plain_name"));
    }

    @Test
    public void samplesOfTheSameNameAreMergedInOrder() {
        final ImmutableMap<String, SampleFamily> families = PrometheusMetricConverter.convertPromMetricToSampleFamily(
            Stream.of(
                gauge("http.requests", "/a", 1),
                gauge("cpu", "/", 2),
                gauge("http.requests", "/b", Double.NaN),
                gauge("http/requests", "/c", 3),
                gauge("only_nan", "/", Double.NaN),
                gauge("http.requests", "/a", 4)
            ));

        assertEquals(List.of("http_requests", "cpu"), families.keySet().asList());
        assertEquals(
            List.of("http_requests{route=/a} 1.0", "http_requests{route=/c} 3.0", "http_requests{route=/a} 4.0"),
            samplesOf(families.get("http_requests")));
        assertEquals(List.of("cpu{route=/} 2.0"), samplesOf(families.get("cpu")));
    }

    @Test
    public void histogramsOfTheSameNameAreMergedInOrder() {
        final ImmutableMap<String, SampleFamily> families = PrometheusMetricConverter.convertPromMetricToSampleFamily(
            Stream.of(
                histogram("/a", 3, 30, Map.of(1.0, 1L, 5.0, 2L)),
                histogram("/b", 4, 40, Map.of()),
                histogram("/c", 5, 50, Map.of(1.0, 5L))
            ));

        assertEquals(List.of("latency_count", "latency_sum", "latency"), families.keySet().asList());
        assertEquals(
            List.of("latency_count{route=/a} 3.0", "latency_count{route=/b} 4.0", "latency_count{route=/c} 5.0"),
            samplesOf(families.get("latency_count")));
        assertEquals(
            List.of("latency_sum{route=/a} 30.0", "latency_sum{route=/b} 40.0", "latency_sum{route=/c} 50.0"),
            samplesOf(families.get("latency_sum")));
        assertEquals(
            List.of("latency{route=/a, le=1.0} 1.0", "latency{route=/a, le=5.0} 2.0", "latency{route=/c, le=1.0} 5.0"),
            samplesOf(families.get("latency")));
    }

    private static Gauge gauge(final String name, final String route, final double value) {
        return new Gauge(name, Map.of("route", route), value, TIMESTAMP);
    }

    private static Histogram histogram(final String route, final long count, final double sum,
                                       final Map<Double, Long> buckets) {
        return new Histogram("latency", Map.of("route", route), count, sum, new TreeMap<>(buckets), TIMESTAMP);
    }

    private static List<String> samplesOf(final SampleFamily family) {
        return Arrays.stream(family.samples)
                     .map(sample -> sample.getName() + sample.getLabels() + " " + sample.getValue())
                     .collect(Collectors.toList());
    }
}
