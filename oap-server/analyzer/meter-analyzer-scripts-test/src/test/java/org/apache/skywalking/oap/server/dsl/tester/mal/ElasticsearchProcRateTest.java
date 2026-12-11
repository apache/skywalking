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
import java.util.stream.Collectors;
import com.google.common.collect.ImmutableMap;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs the shipped {@code *_proc_rate} rules of {@code otel-rules/elasticsearch}. elasticsearch_exporter
 * reports the time spent in whole milliseconds, so a minute with a few sub-millisecond operations moves
 * the operation count and leaves the time where it was. There is no time to divide by, so the rule must
 * not emit a sample, instead of {@code Infinity}, which is stored as {@code Long.MAX_VALUE}.
 */
class ElasticsearchProcRateTest {

    private static final Map<String, MalExpression> RULES = new HashMap<>();

    @BeforeAll
    static void compileShippedRules() throws Exception {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatEndpointName(ArgumentMatchers.anyString(), ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(1));
        Mockito.when(namingControl.formatInstanceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        MeterEntity.setNamingControl(namingControl);

        final Map<String, List<MalTestRule>> rules = MalRuleLoader.loadFromDataFiles(
            Path.of("src/test/resources/scripts/mal/test-otel-rules/elasticsearch"));
        for (final MalTestRule rule : rules.values().stream().flatMap(List::stream).collect(Collectors.toList())) {
            if (rule.getName().endsWith("_proc_rate")) {
                RULES.put(rule.getSourceFile().getName() + "/" + rule.getName(),
                          new MALClassGenerator().compile(rule.getName(), rule.getFullExpression()));
            }
        }
    }

    @BeforeEach
    void resetCounterWindow() {
        CounterWindow.INSTANCE.reset();
    }

    @ParameterizedTest
    @CsvSource({
        "elasticsearch-index.yaml/stats_indexing_index_total_proc_rate, index",
        "elasticsearch-index.yaml/stats_search_query_total_proc_rate, index",
        "elasticsearch-node.yaml/indices_indexing_index_total_proc_rate, name",
        "elasticsearch-node.yaml/indices_search_query_time_seconds_proc_rate, name"
    })
    void emitsNoSampleWhenNoTimeWasSpent(final String rule, final String entityLabel) {
        final MalExpression expression = RULES.get(rule);
        assertNotNull(expression, rule + " not found");
        final long t0 = System.currentTimeMillis();
        expression.run(input(entityLabel, 100.0, 0.5, t0));
        final SampleFamily result = expression.run(input(entityLabel, 160.0, 0.5, t0 + 60_000));
        final boolean empty = result == SampleFamily.EMPTY || result.samples.length == 0;
        assertTrue(empty, rule + " must give no sample when no time was spent, but got " + describe(result));
    }

    @ParameterizedTest
    @CsvSource({
        "elasticsearch-index.yaml/stats_indexing_index_total_proc_rate, index",
        "elasticsearch-node.yaml/indices_indexing_index_total_proc_rate, name"
    })
    void reportsOperationsPerSecondOfTimeSpent(final String rule, final String entityLabel) {
        final MalExpression expression = RULES.get(rule);
        assertNotNull(expression, rule + " not found");
        final long t0 = System.currentTimeMillis();
        expression.run(input(entityLabel, 100.0, 0.5, t0));
        final SampleFamily result = expression.run(input(entityLabel, 160.0, 0.8, t0 + 60_000));
        assertEquals(1, result.samples.length);
        // 60 operations in 0.3 s of indexing time
        assertEquals(200.0, result.samples[0].getValue(), 1e-6);
    }

    private static Map<String, SampleFamily> input(final String entityLabel, final double count,
                                                   final double seconds, final long timestamp) {
        final String[] counts = {
            "elasticsearch_index_stats_indexing_index_total",
            "elasticsearch_index_stats_search_query_total",
            "elasticsearch_indices_indexing_index_total",
            "elasticsearch_indices_search_query_total"
        };
        final String[] times = {
            "elasticsearch_index_stats_indexing_index_time_seconds_total",
            "elasticsearch_index_stats_search_query_time_seconds_total",
            "elasticsearch_index_stats_search_fetch_time_seconds_total",
            "elasticsearch_index_stats_search_scroll_time_seconds_total",
            "elasticsearch_index_stats_search_suggest_time_seconds_total",
            "elasticsearch_indices_indexing_index_time_seconds_total",
            "elasticsearch_indices_search_query_time_seconds",
            "elasticsearch_indices_search_fetch_time_seconds",
            "elasticsearch_indices_search_scroll_time_seconds",
            "elasticsearch_indices_search_suggest_time_seconds"
        };
        final Map<String, SampleFamily> input = new HashMap<>();
        for (final String name : counts) {
            input.put(name, family(name, entityLabel, count, timestamp));
        }
        for (final String name : times) {
            // Only the indexing time moves in the second test; search time stays at 0.5 s.
            final double value = name.contains("indexing") ? seconds : 0.5;
            input.put(name, family(name, entityLabel, value, timestamp));
        }
        return input;
    }

    private static SampleFamily family(final String name, final String entityLabel, final double value,
                                       final long timestamp) {
        return SampleFamilyBuilder.newBuilder(Sample.builder()
                                                    .name(name)
                                                    .labels(ImmutableMap.of(
                                                        "cluster", "test-cluster",
                                                        entityLabel, "test-value"))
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
