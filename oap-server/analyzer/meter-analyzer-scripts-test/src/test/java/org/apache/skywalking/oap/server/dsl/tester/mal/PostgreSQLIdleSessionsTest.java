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
 */

package org.apache.skywalking.oap.server.dsl.tester.mal;

import java.nio.file.Path;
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

/**
 * Runs the shipped idle-session rules, {@code idle_sessions} of {@code otel-rules/postgresql/postgresql-service.yaml}
 * and {@code instance_idle_sessions} of {@code postgresql-instance.yaml}, over the three idle session states and
 * three others. Both count {@code idle}, {@code idle in transaction} and {@code idle in transaction (aborted)}, and
 * nothing else.
 */
class PostgreSQLIdleSessionsTest {

    private static Map<String, List<MalTestRule>> RULES;

    @BeforeAll
    static void loadShippedRules() throws Exception {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatInstanceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        MeterEntity.setNamingControl(namingControl);

        RULES = MalRuleLoader.loadFromDataFiles(
            Path.of("src/test/resources/scripts/mal/test-otel-rules/postgresql"));
    }

    @Test
    void serviceIdleSessionsIncludeSessionsIdleInAnAbortedTransaction() throws Exception {
        assertIdleSessions(compile("postgresql-service.yaml", "idle_sessions"));
    }

    @Test
    void instanceIdleSessionsIncludeSessionsIdleInAnAbortedTransaction() throws Exception {
        assertIdleSessions(compile("postgresql-instance.yaml", "instance_idle_sessions"));
    }

    private static MalExpression compile(final String file, final String name) throws Exception {
        final MalTestRule rule = RULES.values().stream()
            .flatMap(List::stream)
            .filter(r -> r.getSourceFile().getName().equals(file))
            .filter(r -> r.getName().equals(name))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException(name + " not found in " + file));
        return new MALClassGenerator().compile(rule.getName(), rule.getFullExpression());
    }

    /**
     * The counts are chosen so that only the three idle states add up to 127.
     */
    private static void assertIdleSessions(final MalExpression rule) {
        final SampleFamily result = rule.run(ImmutableMap.of(
            "pg_stat_activity_count", SampleFamilyBuilder.newBuilder(
                session("idle", 100),
                session("idle in transaction", 20),
                session("idle in transaction (aborted)", 7),
                session("active", 1000),
                session("fastpath function call", 3000),
                session("disabled", 5000)
            ).build()));
        assertEquals(1, result.samples.length);
        assertEquals(127, result.samples[0].getValue(), 0);
    }

    private static Sample session(final String state, final double count) {
        return Sample.builder()
                     .name("pg_stat_activity_count")
                     .labels(ImmutableMap.of(
                         "host_name", "test-host",
                         "service_instance_id", "test-instance",
                         "datname", "test-db",
                         "state", state))
                     .value(count)
                     .timestamp(System.currentTimeMillis())
                     .build();
    }
}
