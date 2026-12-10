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

package org.apache.skywalking.oap.server.dsl.tester.mal;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import com.google.common.collect.ImmutableMap;
import org.apache.skywalking.oap.meter.analyzer.v2.compiler.MALClassGenerator;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.MalExpression;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Sample;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyBuilder;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterEntity;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.testing.dsl.mal.MalRuleLoader;
import org.apache.skywalking.oap.server.testing.dsl.mal.MalTestRule;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the shipped {@code instance_memory_usage} rule of {@code otel-rules/redis/redis-instance.yaml}
 * with {@code maxmemory} unset. Redis defaults to {@code maxmemory 0} (no limit), and redis_exporter
 * then reports {@code redis_memory_max_bytes} as 0. There is no limit to take a percentage of, so the
 * rule must not emit a sample.
 */
class RedisMemoryUsageTest {

    private static MalExpression MEMORY_USAGE;

    @BeforeAll
    static void compileShippedRule() throws Exception {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatInstanceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        MeterEntity.setNamingControl(namingControl);

        final Map<String, List<MalTestRule>> rules =
            MalRuleLoader.loadFromDataFiles(Path.of("src/test/resources/scripts/mal/test-otel-rules/redis"));
        final MalTestRule rule = rules.values().stream()
            .flatMap(List::stream)
            .filter(r -> r.getSourceFile().getName().equals("redis-instance.yaml"))
            .filter(r -> r.getName().equals("instance_memory_usage"))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("instance_memory_usage not found in redis-instance.yaml"));
        MEMORY_USAGE = new MALClassGenerator().compile(rule.getName(), rule.getFullExpression());
    }

    @Test
    void emitsNoSampleWhenMaxMemoryIsUnset() {
        final SampleFamily result = MEMORY_USAGE.run(input(1024.0, 0.0));
        final boolean empty = result == SampleFamily.EMPTY || result.samples.length == 0;
        assertTrue(empty, "maxmemory 0 must give no memory usage sample, but got " + describe(result));
    }

    @Test
    void reportsPercentageWhenMaxMemoryIsSet() {
        final SampleFamily result = MEMORY_USAGE.run(input(25.0, 100.0));
        assertEquals(1, result.samples.length);
        assertEquals(25.0, result.samples[0].getValue(), 1e-9);
    }

    private static Map<String, SampleFamily> input(final double usedBytes, final double maxBytes) {
        final long now = System.currentTimeMillis();
        final Map<String, SampleFamily> input = new HashMap<>();
        input.put("redis_memory_used_bytes", family("redis_memory_used_bytes", usedBytes, now));
        input.put("redis_memory_max_bytes", family("redis_memory_max_bytes", maxBytes, now));
        return input;
    }

    private static SampleFamily family(final String name, final double value, final long timestamp) {
        return SampleFamilyBuilder.newBuilder(Sample.builder()
                                                    .name(name)
                                                    .labels(ImmutableMap.of(
                                                        "host_name", "test-host",
                                                        "service_instance_id", "test-instance"))
                                                    .value(value)
                                                    .timestamp(timestamp)
                                                    .build())
                                  .build();
    }

    private static String describe(final SampleFamily result) {
        if (result == SampleFamily.EMPTY) {
            return "EMPTY";
        }
        final StringBuilder sb = new StringBuilder();
        for (final Sample sample : result.samples) {
            sb.append(sample.getValue()).append(' ');
        }
        return sb.toString().trim();
    }
}
