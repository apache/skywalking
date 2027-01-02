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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.apache.skywalking.oap.server.library.util.prometheus.metrics.Gauge;
import org.apache.skywalking.oap.server.library.util.prometheus.metrics.Metric;
import org.junit.jupiter.api.Test;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.profile.GCProfiler;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.OptionsBuilder;

/**
 * Converts gauges that share a few metric names, as a service that reports a metric for each of its routes does.
 */
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class PrometheusMetricConverterBenchmark {
    @Param({"1024", "8192"})
    private int gauges;
    @Param({"1", "64"})
    private int names;

    private List<Metric> metrics;

    @Setup
    public void createMetrics() {
        metrics = new ArrayList<>(gauges);
        for (int i = 0; i < gauges; i++) {
            metrics.add(new Gauge("route.requests." + i % names, Map.of("route", "/r/" + i), i, 1L));
        }
    }

    @Benchmark
    public ImmutableMap<String, SampleFamily> convert() {
        return PrometheusMetricConverter.convertPromMetricToSampleFamily(metrics.stream());
    }

    @Test
    public void run() throws Exception {
        new Runner(new OptionsBuilder()
                .include(".*" + getClass().getSimpleName() + ".*")
                .addProfiler(GCProfiler.class)
                .jvmArgsAppend("-Xmx512m", "-Xms512m")
                .build()).run();
    }
}
