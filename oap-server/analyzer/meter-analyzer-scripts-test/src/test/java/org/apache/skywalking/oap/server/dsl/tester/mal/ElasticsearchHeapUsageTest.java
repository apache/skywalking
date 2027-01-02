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
 * Runs the shipped rule {@code jvm_memory_used_avg} of {@code otel-rules/elasticsearch/elasticsearch-cluster.yaml} over the
 * samples of elasticsearch_exporter: the used bytes of both areas, and the max bytes of the heap only.
 */
class ElasticsearchHeapUsageTest {

    private static final String USED = "elasticsearch_jvm_memory_used_bytes";
    private static final String MAX = "elasticsearch_jvm_memory_max_bytes";

    private static MalExpression RULE;

    @BeforeAll
    static void compileShippedRule() throws Exception {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        MeterEntity.setNamingControl(namingControl);

        final MalTestRule shipped =
            MalRuleLoader.loadFromDataFiles(Path.of("src/test/resources/scripts/mal/test-otel-rules/elasticsearch"))
                         .values().stream()
                         .flatMap(List::stream)
                         .filter(r -> r.getName().equals("jvm_memory_used_avg"))
                         .findFirst()
                         .orElseThrow(() -> new IllegalStateException("jvm_memory_used_avg not found"));
        RULE = new MALClassGenerator().compile(shipped.getName(), shipped.getFullExpression());
    }

    @Test
    void nonHeapMemoryIsNotHeapUsage() throws Exception {
        // Labels would make it a metric of another type, which the storage of an existing deployment refuses.
        assertEquals(List.of(), RULE.metadata().getLabels());

        final SampleFamily result = RULE.run(Map.of(
            USED, family(
                sample(USED, "node-1", "heap", 256), sample(USED, "node-1", "non-heap", 300),
                sample(USED, "node-2", "heap", 512), sample(USED, "node-2", "non-heap", 300)),
            MAX, family(
                sample(MAX, "node-1", "heap", 1024), sample(MAX, "node-2", "heap", 1024))));

        assertEquals(1, result.samples.length, () -> Arrays.toString(result.samples));
        assertEquals(37.5, result.samples[0].getValue(), 0.0001);
    }

    private static SampleFamily family(final Sample... samples) {
        return SampleFamilyBuilder.newBuilder(samples).build();
    }

    private static Sample sample(final String metric, final String node, final String area, final double value) {
        return Sample.builder()
                     .name(metric)
                     .labels(ImmutableMap.of("cluster", "test-cluster", "name", node, "area", area))
                     .value(value)
                     .timestamp(System.currentTimeMillis())
                     .build();
    }
}
