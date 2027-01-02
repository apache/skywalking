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
import java.util.List;
import java.util.Map;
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

/**
 * Runs the shipped instance rules of Redis and MySQL whose source metric has several series for one instance. The analyzer
 * stores only the first sample of an entity when the metric has no labels, so the rules have to add the series up.
 */
class DatabaseInstanceTotalTest {

    private static final String KEYS = "redis_db_keys";
    private static final String COMMANDS = "mysql_global_status_commands_total";

    @BeforeAll
    static void setNamingControl() {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatInstanceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        MeterEntity.setNamingControl(namingControl);
    }

    @Test
    void redisKeysOfAllDatabasesAreCounted() throws Exception {
        final MalExpression rule = compileShippedRule("redis", "instance_db_keys");

        assertSingleValue(710, rule.run(Map.of(
            KEYS, family(sample(KEYS, "db", "db0", 10, 0), sample(KEYS, "db", "db1", 500, 0), sample(KEYS, "db", "db2", 200, 0)))));
    }

    @Test
    void mysqlRollbacksAreTransactionsToo() throws Exception {
        final MalExpression rule = compileShippedRule("mysql", "instance_tps");
        final long now = System.currentTimeMillis();

        rule.run(commands(0, 0, now - 60_000));
        assertSingleValue(40, rule.run(commands(600, 1800, now)));
    }

    private static Map<String, SampleFamily> commands(final double commits, final double rollbacks, final long time) {
        return Map.of(COMMANDS, family(
            sample(COMMANDS, "command", "commit", commits, time),
            sample(COMMANDS, "command", "rollback", rollbacks, time),
            sample(COMMANDS, "command", "select", commits, time)));
    }

    private static MalExpression compileShippedRule(final String folder, final String name) throws Exception {
        final MalTestRule shipped =
            MalRuleLoader.loadFromDataFiles(Path.of("src/test/resources/scripts/mal/test-otel-rules", folder))
                         .values().stream()
                         .flatMap(List::stream)
                         .filter(r -> r.getName().equals(name))
                         .findFirst()
                         .orElseThrow(() -> new IllegalStateException(name + " not found"));
        final MalExpression rule = new MALClassGenerator().compile(shipped.getName(), shipped.getFullExpression());
        // Labels would make it a metric of another type, which the storage of an existing deployment refuses.
        assertEquals(List.of(), rule.metadata().getLabels());
        return rule;
    }

    private static void assertSingleValue(final double expected, final SampleFamily result) {
        assertEquals(1, result.samples.length, () -> Arrays.toString(result.samples));
        assertEquals(expected, result.samples[0].getValue(), 0.0001);
    }

    private static SampleFamily family(final Sample... samples) {
        return SampleFamilyBuilder.newBuilder(samples).build();
    }

    private static Sample sample(final String metric, final String label, final String labelValue, final double value, final long time) {
        return Sample.builder()
                     .name(metric)
                     .labels(ImmutableMap.of("host_name", "test-host", "service_instance_id", "test-instance", label, labelValue))
                     .value(value)
                     .timestamp(time)
                     .build();
    }
}
