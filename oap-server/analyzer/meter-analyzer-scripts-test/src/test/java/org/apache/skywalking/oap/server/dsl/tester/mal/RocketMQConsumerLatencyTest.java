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
 * Runs the shipped rule {@code consumer_latency} of {@code otel-rules/rocketmq/rocketmq-topic.yaml} over a topic on several
 * brokers. The exporter sends the latency of a consumer group for each of them.
 */
class RocketMQConsumerLatencyTest {

    private static final String LATENCY = "rocketmq_group_get_latency_by_storetime";

    @Test
    void latencyOfATopicIsTheLatencyOfItsSlowestBroker() throws Exception {
        final MalTestRule shipped =
            MalRuleLoader.loadFromDataFiles(Path.of("src/test/resources/scripts/mal/test-otel-rules/rocketmq"))
                         .values().stream()
                         .flatMap(List::stream)
                         .filter(r -> r.getName().equals("consumer_latency"))
                         .findFirst()
                         .orElseThrow(() -> new IllegalStateException("consumer_latency not found"));
        final MalExpression rule = new MALClassGenerator().compile(shipped.getName(), shipped.getFullExpression());
        // Other labels would make it a metric of another type, which the storage of an existing deployment refuses.
        assertEquals(List.of("group"), rule.metadata().getLabels());

        final SampleFamily result = rule.run(Map.of(LATENCY, SampleFamilyBuilder.newBuilder(
            latency("broker-a", 20000), latency("broker-b", 18000), latency("broker-c", 0)).build()));

        assertEquals(1, result.samples.length, () -> Arrays.toString(result.samples));
        assertEquals(20000, result.samples[0].getValue(), 0.0001);
    }

    @BeforeAll
    static void setNamingControl() {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatEndpointName(ArgumentMatchers.anyString(), ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(1));
        MeterEntity.setNamingControl(namingControl);
    }

    private static Sample latency(final String broker, final double value) {
        return Sample.builder()
                     .name(LATENCY)
                     .labels(ImmutableMap.of("cluster", "test-cluster", "broker", broker, "topic", "orders", "group", "billing"))
                     .value(value)
                     .timestamp(System.currentTimeMillis())
                     .build();
    }
}
