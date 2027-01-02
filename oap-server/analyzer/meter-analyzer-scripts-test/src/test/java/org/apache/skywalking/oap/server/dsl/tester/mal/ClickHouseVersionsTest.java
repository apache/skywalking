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
import java.util.stream.Collectors;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Runs the shipped rules for the outstanding requests of ClickHouse Keeper over the name of the metric before and since
 * ClickHouse 24.7. A server sends only one of the two.
 */
class ClickHouseVersionsTest {

    private static Map<String, MalTestRule> RULES;

    @BeforeAll
    static void loadShippedRules() throws Exception {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatInstanceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        MeterEntity.setNamingControl(namingControl);

        RULES = MalRuleLoader.loadFromDataFiles(Path.of("src/test/resources/scripts/mal/test-otel-rules/clickhouse"))
                             .values().stream()
                             .flatMap(List::stream)
                             .filter(r -> r.getName().endsWith("keeper_outstanding_requests"))
                             .collect(Collectors.toMap(MalTestRule::getName, r -> r));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "ClickHouseMetrics_KeeperOutstandingRequets",
        "ClickHouseMetrics_KeeperOutstandingRequests"
    })
    void outstandingRequestsOfKeeper(final String name) throws Exception {
        assertValue("keeper_outstanding_requests", name);
        assertValue("instance_keeper_outstanding_requests", name);
    }

    private static void assertValue(final String ruleName, final String sampleName) throws Exception {
        final MalExpression rule = new MALClassGenerator().compile(ruleName, RULES.get(ruleName).getFullExpression());

        final SampleFamily result = rule.run(Map.of(sampleName, SampleFamilyBuilder.newBuilder(
            Sample.builder()
                  .name(sampleName)
                  .labels(ImmutableMap.of("host_name", "test-host", "service_instance_id", "test-instance"))
                  .value(18)
                  .timestamp(System.currentTimeMillis())
                  .build()).build()));

        assertEquals(1, result.samples.length, () -> ruleName + Arrays.toString(result.samples));
        assertEquals(18, result.samples[0].getValue(), 0.0001, ruleName);
    }
}
