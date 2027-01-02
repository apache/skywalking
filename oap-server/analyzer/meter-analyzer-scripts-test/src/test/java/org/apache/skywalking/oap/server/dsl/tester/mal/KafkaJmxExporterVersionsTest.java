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

import com.google.common.collect.ImmutableMap;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.skywalking.oap.meter.analyzer.v2.compiler.MALClassGenerator;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.MalExpression;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Sample;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyBuilder;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.CounterWindow;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterEntity;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.testing.dsl.mal.MalRuleLoader;
import org.apache.skywalking.oap.server.testing.dsl.mal.MalTestRule;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Runs the shipped rules of {@code otel-rules/kafka} whose metrics the JMX Exporter renamed in 1.0, over the names before
 * and since.
 */
class KafkaJmxExporterVersionsTest {

    private static final String ELECTIONS = "kafka_controller_controllerstats_leaderelectionrateandtimems_count";
    private static final int SECONDS = 30;

    private static Map<String, List<MalTestRule>> RULES;

    @BeforeAll
    static void loadShippedRules() throws Exception {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatInstanceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        MeterEntity.setNamingControl(namingControl);

        RULES = MalRuleLoader.loadFromDataFiles(Path.of("src/test/resources/scripts/mal/test-otel-rules/kafka"));
    }

    @BeforeEach
    void forgetEarlierCounters() {
        CounterWindow.INSTANCE.reset();
    }

    @Test
    void heapUsageBefore1() throws Exception {
        assertHeapUsage("jvm_memory_bytes_used", "jvm_memory_bytes_max");
    }

    @Test
    void heapUsageSince1() throws Exception {
        assertHeapUsage("jvm_memory_used_bytes", "jvm_memory_max_bytes");
    }

    @Test
    void leaderElectionsBefore1() throws Exception {
        assertLeaderElectionRate(ELECTIONS);
    }

    @Test
    void leaderElectionsSince1() throws Exception {
        assertLeaderElectionRate(ELECTIONS + "_total");
    }

    private static void assertHeapUsage(final String used, final String max) throws Exception {
        final MalExpression expression = compileShippedRule("kafka-broker.yaml", "memory_usage_percentage");
        // Other labels make it a metric of another type, which the storage of an existing deployment refuses.
        assertEquals(List.of("area"), expression.metadata().getLabels());

        final long now = System.currentTimeMillis();
        final Map<String, SampleFamily> scrape = new HashMap<>();
        scrape.put(used, SampleFamilyBuilder.newBuilder(
            sample(used, Map.of("area", "heap"), 192, now), sample(used, Map.of("area", "nonheap"), 80, now)).build());
        scrape.put(max, SampleFamilyBuilder.newBuilder(
            sample(max, Map.of("area", "heap"), 256, now), sample(max, Map.of("area", "nonheap"), -1, now)).build());
        assertOnlyValue(75, expression.run(scrape));
    }

    private static void assertLeaderElectionRate(final String metric) throws Exception {
        final MalExpression expression = compileShippedRule("kafka-cluster.yaml", "leader_election_rate");
        assertEquals(List.of("broker"), expression.metadata().getLabels());

        final long now = System.currentTimeMillis();
        expression.run(Map.of(metric, SampleFamilyBuilder.newBuilder(
            sample(metric, Map.of(), 10, now - SECONDS * 1000)).build()));
        assertOnlyValue(2, expression.run(Map.of(metric, SampleFamilyBuilder.newBuilder(
            sample(metric, Map.of(), 10 + 2 * SECONDS, now)).build())));
    }

    private static MalExpression compileShippedRule(final String file, final String rule) throws Exception {
        final MalTestRule shipped = RULES.values().stream()
            .flatMap(List::stream)
            .filter(r -> r.getSourceFile().getName().equals(file))
            .filter(r -> r.getName().equals(rule))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException(rule + " not found"));
        return new MALClassGenerator().compile(shipped.getName(), shipped.getFullExpression());
    }

    private static void assertOnlyValue(final double expected, final SampleFamily result) {
        assertEquals(1, result.samples.length, () -> Arrays.toString(result.samples));
        assertEquals(expected, result.samples[0].getValue(), 0.0001);
    }

    private static Sample sample(final String metric, final Map<String, String> labels, final double value,
                                 final long timestamp) {
        return Sample.builder()
                     .name(metric)
                     .labels(ImmutableMap.<String, String>builder()
                                         .put("cluster", "test-cluster")
                                         .put("broker", "test-broker")
                                         .putAll(labels)
                                         .build())
                     .value(value)
                     .timestamp(timestamp)
                     .build();
    }
}
