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

package org.apache.skywalking.oap.meter.analyzer.v2.dsl;

import com.google.common.collect.ImmutableMap;
import java.util.concurrent.TimeUnit;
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
 * Combines two {@link SampleFamily} instances by label equality, as binary MAL arithmetic expressions do.
 */
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class SampleFamilyCombineBenchmark {
    @Param({"1", "5", "25", "500", "2000"})
    private int series;

    private SampleFamily left;
    private SampleFamily right;

    @Setup
    public void setUp() {
        final Sample[] leftSamples = new Sample[series];
        final Sample[] rightSamples = new Sample[series];
        for (int i = 0; i < series; i++) {
            final ImmutableMap<String, String> labels = ImmutableMap.of(
                "service", "svc-" + i,
                "instance", "inst-" + (i % 50),
                "code", "200"
            );
            leftSamples[i] = Sample.builder().name("lhs").labels(labels).value(i + 1.0).build();
            rightSamples[series - 1 - i] = Sample.builder().name("rhs").labels(labels).value(2.0).build();
        }
        left = SampleFamilyBuilder.newBuilder(leftSamples).build();
        right = SampleFamilyBuilder.newBuilder(rightSamples).build();
    }

    @Benchmark
    public SampleFamily combine() {
        return left.plus(right);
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
