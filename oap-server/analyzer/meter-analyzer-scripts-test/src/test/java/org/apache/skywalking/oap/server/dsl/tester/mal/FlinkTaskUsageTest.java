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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Runs the shipped rules of {@code otel-rules/flink} over a task with several parallel subtasks. Flink sends one series for
 * each subtask, and the usage or the time per second of the task is not the sum of them.
 */
class FlinkTaskUsageTest {

    @BeforeAll
    static void setNamingControl() {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatInstanceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        MeterEntity.setNamingControl(namingControl);
    }

    @ParameterizedTest
    @CsvSource({
        "inPoolUsage, Shuffle_Netty_Input_Buffers_inPoolUsage, 0.5, 1, 75",
        "outPoolUsage, Shuffle_Netty_Output_Buffers_outPoolUsage, 0.5, 1, 75",
        "idleTimeMsPerSecond, idleTimeMsPerSecond, 400, 1000, 700",
        "busyTimeMsPerSecond, busyTimeMsPerSecond, 400, 1000, 700",
        "softBackPressuredTimeMsPerSecond, softBackPressuredTimeMsPerSecond, 400, 1000, 700",
        "hardBackPressuredTimeMsPerSecond, hardBackPressuredTimeMsPerSecond, 400, 1000, 700",
    })
    void usageOfATaskIsTheAverageOfItsSubtasks(final String rule, final String metric, final double first, final double second,
                                               final double expected) throws Exception {
        final double usage = run(rule, "flink_taskmanager_job_task_" + metric, first, second);
        assertEquals(expected, usage, 0.0001);
    }

    private static double run(final String ruleName, final String metric, final double... subtasks) throws Exception {
        final MalTestRule shipped =
            MalRuleLoader.loadFromDataFiles(Path.of("src/test/resources/scripts/mal/test-otel-rules/flink"))
                         .values().stream()
                         .flatMap(List::stream)
                         .filter(r -> r.getName().equals(ruleName))
                         .findFirst()
                         .orElseThrow(() -> new IllegalStateException(ruleName + " not found"));
        final MalExpression rule = new MALClassGenerator().compile(shipped.getName(), shipped.getFullExpression());
        // Other labels would make it a metric of another type, which the storage of an existing deployment refuses.
        assertEquals(List.of("flink_job_name", "task_name"), rule.metadata().getLabels());

        final Sample[] samples = new Sample[subtasks.length];
        for (int i = 0; i < subtasks.length; i++) {
            samples[i] = Sample.builder()
                               .name(metric)
                               .labels(ImmutableMap.<String, String>builder()
                                                   .put("cluster", "test-cluster")
                                                   .put("taskManager_node", "test-node")
                                                   .put("flink_job_name", "test-job")
                                                   .put("task_name", "test-task")
                                                   .put("subtask_index", String.valueOf(i))
                                                   .build())
                               .value(subtasks[i])
                               .timestamp(System.currentTimeMillis())
                               .build();
        }
        final SampleFamily result = rule.run(Map.of(metric, SampleFamilyBuilder.newBuilder(samples).build()));

        assertEquals(1, result.samples.length, () -> Arrays.toString(result.samples));
        return result.samples[0].getValue();
    }
}
