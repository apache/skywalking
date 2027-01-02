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
 * Runs the shipped checkpoint rules of {@code otel-rules/postgresql} over the counters that postgres_exporter sends for
 * a server before PostgreSQL 17 and for one since, where they are in {@code pg_stat_checkpointer}.
 */
class PostgreSQLCheckpointTest {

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

        RULES = MalRuleLoader.loadFromDataFiles(Path.of("src/test/resources/scripts/mal/test-otel-rules/postgresql"));
    }

    @BeforeEach
    void forgetEarlierCounters() {
        CounterWindow.INSTANCE.reset();
    }

    @Test
    void serverBefore17() throws Exception {
        assertRates(ImmutableMap.<String, Integer>builder()
            .put("pg_stat_bgwriter_checkpoint_write_time_total", 600)
            .put("pg_stat_bgwriter_checkpoint_sync_time_total", 90)
            .put("pg_stat_bgwriter_checkpoints_req_total", 6)
            .put("pg_stat_bgwriter_checkpoints_timed_total", 3)
            .put("pg_stat_bgwriter_buffers_checkpoint_total", 1200)
            .build());
    }

    @Test
    void primarySince17() throws Exception {
        assertRates(ImmutableMap.<String, Integer>builder()
            .put("pg_stat_checkpointer_write_time_total", 600)
            .put("pg_stat_checkpointer_sync_time_total", 90)
            .put("pg_stat_checkpointer_num_requested_total", 6)
            .put("pg_stat_checkpointer_num_timed_total", 3)
            .put("pg_stat_checkpointer_restartpoints_req_total", 0)
            .put("pg_stat_checkpointer_restartpoints_timed_total", 0)
            .put("pg_stat_checkpointer_buffers_written_total", 1200)
            .build());
    }

    /**
     * A standby makes restartpoints instead of checkpoints. Before 17, they were in the counters of the checkpoints.
     */
    @Test
    void standbySince17() throws Exception {
        assertRates(ImmutableMap.<String, Integer>builder()
            .put("pg_stat_checkpointer_write_time_total", 600)
            .put("pg_stat_checkpointer_sync_time_total", 90)
            .put("pg_stat_checkpointer_num_requested_total", 0)
            .put("pg_stat_checkpointer_num_timed_total", 0)
            .put("pg_stat_checkpointer_restartpoints_req_total", 6)
            .put("pg_stat_checkpointer_restartpoints_timed_total", 3)
            .put("pg_stat_checkpointer_buffers_written_total", 1200)
            .build());
    }

    private static void assertRates(final Map<String, Integer> increases) throws Exception {
        final Map<String, Double> expected = ImmutableMap.of(
            "checkpoint_write_time_rate", 20D,
            "checkpoint_sync_time_rate", 3D,
            "checkpoint_req_rate", 0.2,
            "checkpoints_timed_rate", 0.1,
            "buffers_checkpoint", 40D
        );
        for (final Map.Entry<String, Double> rule : expected.entrySet()) {
            assertRate(rule.getValue(), "postgresql-service.yaml", rule.getKey(), increases);
            assertRate(rule.getValue(), "postgresql-instance.yaml", "instance_" + rule.getKey(), increases);
        }
    }

    private static void assertRate(final double expected, final String file, final String rule,
                                   final Map<String, Integer> increases) throws Exception {
        final MalTestRule shipped = RULES.values().stream()
            .flatMap(List::stream)
            .filter(r -> r.getSourceFile().getName().equals(file))
            .filter(r -> r.getName().equals(rule))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException(rule + " not found"));
        final MalExpression expression = new MALClassGenerator().compile(rule, shipped.getFullExpression());

        final long now = System.currentTimeMillis();
        expression.run(scrape(increases, 0, now - SECONDS * 1000));
        final SampleFamily result = expression.run(scrape(increases, 1, now));

        assertEquals(1, result.samples.length, () -> rule + ": " + Arrays.toString(result.samples));
        assertEquals(expected, result.samples[0].getValue(), 0.0001, rule);
    }

    private static Map<String, SampleFamily> scrape(final Map<String, Integer> increases, final int times,
                                                    final long timestamp) {
        final Map<String, SampleFamily> families = new HashMap<>();
        increases.forEach((metric, increase) -> families.put(metric, SampleFamilyBuilder.newBuilder(
            Sample.builder()
                  .name(metric)
                  .labels(ImmutableMap.of("host_name", "pg", "service_instance_id", "pg-exporter:9187"))
                  .value(1000 + increase * times)
                  .timestamp(timestamp)
                  .build()
        ).build()));
        return families;
    }
}
