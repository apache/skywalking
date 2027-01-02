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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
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
 * Runs the shipped rules of {@code otel-rules/postgresql} whose counters PostgreSQL 17 moved from
 * {@code pg_stat_bgwriter} to {@code pg_stat_checkpointer} and {@code pg_stat_io}, over what postgres_exporter sends for
 * each version. The same work gives the same rates.
 */
class PostgreSQLVersionsTest {

    private static final int SECONDS = 30;

    private static final Series BLOCK_SIZE = new Series("pg_settings_block_size", Map.of(), 8192, 0);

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
    void checkpointsBefore17() throws Exception {
        assertCheckpointRates(ImmutableMap.<String, Integer>builder()
            .put("pg_stat_bgwriter_checkpoint_write_time_total", 600)
            .put("pg_stat_bgwriter_checkpoint_sync_time_total", 90)
            .put("pg_stat_bgwriter_checkpoints_req_total", 6)
            .put("pg_stat_bgwriter_checkpoints_timed_total", 3)
            .put("pg_stat_bgwriter_buffers_checkpoint_total", 1200)
            .build());
    }

    @Test
    void checkpointsOfPrimarySince17() throws Exception {
        assertCheckpointRates(ImmutableMap.<String, Integer>builder()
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
    void checkpointsOfStandbySince17() throws Exception {
        assertCheckpointRates(ImmutableMap.<String, Integer>builder()
            .put("pg_stat_checkpointer_write_time_total", 600)
            .put("pg_stat_checkpointer_sync_time_total", 90)
            .put("pg_stat_checkpointer_num_requested_total", 0)
            .put("pg_stat_checkpointer_num_timed_total", 0)
            .put("pg_stat_checkpointer_restartpoints_req_total", 6)
            .put("pg_stat_checkpointer_restartpoints_timed_total", 3)
            .put("pg_stat_checkpointer_buffers_written_total", 1200)
            .build());
    }

    @Test
    void backendBuffersBefore16() throws Exception {
        assertBackendRates(List.of(
            version("15.20.0"),
            BLOCK_SIZE,
            counter("pg_stat_bgwriter_buffers_backend_total", 1500),
            counter("pg_stat_bgwriter_buffers_backend_fsync_total", 15)
        ));
    }

    /**
     * 16 has both views, and they count the same buffers.
     */
    @Test
    void backendBuffersOf16AreCountedOnce() throws Exception {
        final List<Series> series = new ArrayList<>(ioOperations(600, 900));
        series.add(version("16.16.0"));
        series.add(BLOCK_SIZE);
        series.add(counter("pg_stat_bgwriter_buffers_backend_total", 1500));
        series.add(counter("pg_stat_bgwriter_buffers_backend_fsync_total", 15));
        assertBackendRates(series);
    }

    @Test
    void backendBuffersOf17() throws Exception {
        final List<Series> series = new ArrayList<>(ioOperations(600, 900));
        series.add(version("17.12.0"));
        series.add(BLOCK_SIZE);
        assertBackendRates(series);
    }

    /**
     * Since 18, an operation can cover several blocks: here 300 write 600 blocks, and 100 extend a table by 900.
     */
    @Test
    void backendBuffersSince18() throws Exception {
        for (final String version : List.of("18.7.0", "19.0.0")) {
            CounterWindow.INSTANCE.reset();
            final List<Series> series = new ArrayList<>(ioOperations(300, 100));
            series.addAll(ioCounters("write_bytes", 600 * 8192, 7 * 8192));
            series.addAll(ioCounters("extend_bytes", 900 * 8192, 7 * 8192));
            series.add(version(version));
            series.add(BLOCK_SIZE);
            assertBackendRates(series);
        }
    }

    private static List<Series> ioOperations(final int writes, final int extensions) {
        final List<Series> series = new ArrayList<>(ioCounters("writes", writes, 7));
        series.addAll(ioCounters("extends", extensions, 7));
        series.addAll(ioCounters("fsyncs", 15, 7));
        return series;
    }

    /**
     * @param ofBackends the increase over all rows that the old counter covered
     * @param ofOthers   the increase of each row that it didn't
     * @return the rows of one column of {@code pg_stat_io}. They differ by column, because a row leaves out what its
     * processes never do.
     */
    private static List<Series> ioCounters(final String column, final int ofBackends, final int ofOthers) {
        final String name = "pg_stat_io_" + column + "_total";
        final int ofAutovacuum = ofBackends / 3;
        return List.of(
            ioCounter(name, ofBackends - ofAutovacuum, "client backend", "relation",
                      column.startsWith("write") ? "bulkread" : "normal"),
            ioCounter(name, ofAutovacuum, "autovacuum worker", "relation", "vacuum"),
            ioCounter(name, ofOthers, "checkpointer", "relation", "normal"),
            ioCounter(name, ofOthers, "background writer", "relation", "normal"),
            ioCounter(name, ofOthers, "client backend", "temp relation", "normal"),
            ioCounter(name, ofOthers, "client backend", "wal", "normal")
        );
    }

    private static void assertBackendRates(final List<Series> series) throws Exception {
        assertRates(ImmutableMap.of("buffers_backend", 50D, "buffers_backend_fsync", 0.5), series);
    }

    private static void assertCheckpointRates(final Map<String, Integer> increases) throws Exception {
        assertRates(
            ImmutableMap.of(
                "checkpoint_write_time_rate", 20D,
                "checkpoint_sync_time_rate", 3D,
                "checkpoint_req_rate", 0.2,
                "checkpoints_timed_rate", 0.1,
                "buffers_checkpoint", 40D
            ),
            increases.entrySet().stream().map(e -> counter(e.getKey(), e.getValue())).collect(Collectors.toList())
        );
    }

    private static void assertRates(final Map<String, Double> expected, final List<Series> series) throws Exception {
        for (final Map.Entry<String, Double> rule : expected.entrySet()) {
            assertRate(rule.getValue(), "postgresql-service.yaml", rule.getKey(), series);
            assertRate(rule.getValue(), "postgresql-instance.yaml", "instance_" + rule.getKey(), series);
        }
    }

    private static void assertRate(final double expected, final String file, final String rule,
                                   final List<Series> series) throws Exception {
        final MalTestRule shipped = RULES.values().stream()
            .flatMap(List::stream)
            .filter(r -> r.getSourceFile().getName().equals(file))
            .filter(r -> r.getName().equals(rule))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException(rule + " not found"));
        final MalExpression expression = new MALClassGenerator().compile(rule, shipped.getFullExpression());

        final long now = System.currentTimeMillis();
        expression.run(scrape(series, 0, now - SECONDS * 1000));
        final SampleFamily result = expression.run(scrape(series, 1, now));

        assertEquals(1, result.samples.length, () -> rule + ": " + Arrays.toString(result.samples));
        assertEquals(expected, result.samples[0].getValue(), 0.0001, rule);
    }

    private static Map<String, SampleFamily> scrape(final List<Series> series, final int times, final long timestamp) {
        final Map<String, List<Sample>> samples = new HashMap<>();
        for (final Series one : series) {
            samples.computeIfAbsent(one.name, name -> new ArrayList<>()).add(
                Sample.builder()
                      .name(one.name)
                      .labels(ImmutableMap.<String, String>builder()
                          .put("host_name", "pg")
                          .put("service_instance_id", "pg-exporter:9187")
                          .putAll(one.labels)
                          .build())
                      .value(one.start + one.increase * times)
                      .timestamp(timestamp)
                      .build());
        }
        final Map<String, SampleFamily> families = new HashMap<>();
        samples.forEach((name, all) -> families.put(
            name, SampleFamilyBuilder.newBuilder(all.toArray(new Sample[0])).build()));
        return families;
    }

    private static Series counter(final String name, final int increase) {
        return new Series(name, Map.of(), 1000, increase);
    }

    private static Series ioCounter(final String name, final int increase, final String backendType,
                                    final String object, final String context) {
        return new Series(
            name, Map.of("backend_type", backendType, "object", object, "context", context), 1000, increase);
    }

    private static Series version(final String version) {
        return new Series("pg_static", Map.of("version", "PostgreSQL " + version, "short_version", version), 1, 0);
    }

    @RequiredArgsConstructor
    private static class Series {
        private final String name;
        private final Map<String, String> labels;
        private final double start;
        private final double increase;
    }
}
