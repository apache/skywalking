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
 * Runs the shipped oplog buffer rules of {@code otel-rules/mongodb/mongodb-node.yaml} over the one buffer of MongoDB before
 * 8.0, and over the write buffer and the apply buffer since.
 */
class MongoDBReplBufferTest {

    private static final String BUFFER = "mongodb_ss_metrics_repl_buffer_";

    private static Map<String, List<MalTestRule>> RULES;

    @BeforeAll
    static void loadShippedRules() throws Exception {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatInstanceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        MeterEntity.setNamingControl(namingControl);

        RULES = MalRuleLoader.loadFromDataFiles(Path.of("src/test/resources/scripts/mal/test-otel-rules/mongodb"));
    }

    @Test
    void oneBufferBefore8() throws Exception {
        final Map<String, SampleFamily> scrape = new HashMap<>();
        addSample(scrape, BUFFER + "count", 2100);
        addSample(scrape, BUFFER + "sizeBytes", 890_000);
        addSample(scrape, BUFFER + "maxSizeBytes", 268_435_456);

        assertBuffer(2100, 890_000, 268_435_456, scrape);
    }

    @Test
    void writeAndApplyBufferSince8() throws Exception {
        final Map<String, SampleFamily> scrape = new HashMap<>();
        addSample(scrape, BUFFER + "write_count", 100);
        addSample(scrape, BUFFER + "write_sizeBytes", 40_000);
        addSample(scrape, BUFFER + "write_maxSizeBytes", 268_435_456);
        addSample(scrape, BUFFER + "apply_count", 2000);
        addSample(scrape, BUFFER + "apply_sizeBytes", 850_000);
        addSample(scrape, BUFFER + "apply_maxSizeBytes", 104_857_600);
        addSample(scrape, BUFFER + "apply_maxCount", 10_000);

        assertBuffer(2100, 890_000, 373_293_056, scrape);
    }

    private static void assertBuffer(final double count, final double size, final double maxSize,
                                     final Map<String, SampleFamily> scrape) throws Exception {
        assertOnlyValue(count, "repl_buffer_count", scrape);
        assertOnlyValue(size, "repl_buffer_size", scrape);
        assertOnlyValue(maxSize, "repl_buffer_size_max", scrape);
    }

    private static void assertOnlyValue(final double expected, final String rule,
                                        final Map<String, SampleFamily> scrape) throws Exception {
        final MalTestRule shipped = RULES.values().stream()
            .flatMap(List::stream)
            .filter(r -> r.getSourceFile().getName().equals("mongodb-node.yaml"))
            .filter(r -> r.getName().equals(rule))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException(rule + " not found"));
        final MalExpression expression = new MALClassGenerator().compile(shipped.getName(), shipped.getFullExpression());
        // Labels would make it a metric of another type, which the storage of an existing deployment refuses.
        assertEquals(List.of(), expression.metadata().getLabels());

        final SampleFamily result = expression.run(scrape);
        assertEquals(1, result.samples.length, () -> rule + " " + Arrays.toString(result.samples));
        assertEquals(expected, result.samples[0].getValue(), 0.0001, rule);
    }

    private static void addSample(final Map<String, SampleFamily> scrape, final String metric, final double value) {
        scrape.put(metric, SampleFamilyBuilder.newBuilder(
            Sample.builder()
                  .name(metric)
                  .labels(ImmutableMap.<String, String>builder()
                                      .put("cluster", "test-cluster")
                                      .put("service_instance_id", "test-node:9216")
                                      .put("cl_id", "6b39057a9c84a6095eb6fdc8")
                                      .put("cl_role", "")
                                      .put("rs_nm", "rs0")
                                      .put("rs_state", "2")
                                      .build())
                  .value(value)
                  .timestamp(System.currentTimeMillis())
                  .build()).build());
    }
}
