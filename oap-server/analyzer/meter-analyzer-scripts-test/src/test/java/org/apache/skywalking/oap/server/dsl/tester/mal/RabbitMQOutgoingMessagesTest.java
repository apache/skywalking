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
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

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

class RabbitMQOutgoingMessagesTest {
    private static final String DELIVERED = "rabbitmq_global_messages_delivered_total";
    private static MalExpression EXPRESSION;

    @BeforeAll
    static void compileShippedRule() throws Exception {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatInstanceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        MeterEntity.setNamingControl(namingControl);

        final MalTestRule rule = MalRuleLoader.loadFromDataFiles(
                Path.of("src/test/resources/scripts/mal/test-otel-rules/rabbitmq"))
            .values().stream().flatMap(List::stream)
            .filter(candidate -> "rabbitmq-node.yaml".equals(candidate.getSourceFile().getName()))
            .filter(candidate -> "outgoing_messages_total".equals(candidate.getName()))
            .findFirst().orElseThrow();
        EXPRESSION = new MALClassGenerator().compile(rule.getName(), rule.getFullExpression());
    }

    @BeforeEach
    void resetCounterWindow() {
        CounterWindow.INSTANCE.reset();
    }

    @Test
    void countsRedeliveriesOnlyOnce() {
        assertRate(9.0, step -> withCategories(step, sample(DELIVERED, "amqp091", 540, step)));
    }

    @Test
    void countsDeliveriesWithoutCategoryCounters() {
        assertRate(3.0, step -> Map.of(DELIVERED, SampleFamilyBuilder.newBuilder(
            sample(DELIVERED, "stream", 180, step)).build()));
    }

    @Test
    void sumsDeliveriesAcrossProtocolsOnTheSameNode() {
        assertRate(12.0, step -> withCategories(step,
            sample(DELIVERED, "amqp091", 540, step), sample(DELIVERED, "amqp10", 180, step)));
    }

    private static void assertRate(final double expected, final IntFunction<Map<String, SampleFamily>> input) {
        EXPRESSION.run(input.apply(0));
        final SampleFamily result = EXPRESSION.run(input.apply(1));
        assertEquals(1, result.samples.length);
        assertEquals(expected, result.samples[0].getValue(), 1e-6);
    }

    private static Map<String, SampleFamily> withCategories(final int step, final Sample... totals) {
        return Map.of(
            DELIVERED, SampleFamilyBuilder.newBuilder(totals).build(),
            "rabbitmq_global_messages_delivered_consume_auto_ack_total",
            counter("delivered_consume_auto_ack", 120, step),
            "rabbitmq_global_messages_delivered_consume_manual_ack_total",
            counter("delivered_consume_manual_ack", 180, step),
            "rabbitmq_global_messages_delivered_get_auto_ack_total",
            counter("delivered_get_auto_ack", 60, step),
            "rabbitmq_global_messages_delivered_get_manual_ack_total",
            counter("delivered_get_manual_ack", 180, step),
            // These redeliveries were already counted under manual-ack consume deliveries.
            "rabbitmq_global_messages_redelivered_total", counter("redelivered", 60, step)
        );
    }

    private static SampleFamily counter(final String type, final int increase, final int step) {
        return SampleFamilyBuilder.newBuilder(
            sample("rabbitmq_global_messages_" + type + "_total", "amqp091", increase, step)).build();
    }

    private static Sample sample(final String name, final String protocol, final int increase, final int step) {
        return Sample.builder()
            .name(name)
            .labels(ImmutableMap.of("cluster", "test-cluster", "node", "test-node", "protocol", protocol))
            .timestamp(step * 60_000L)
            .value(step * increase)
            .build();
    }
}
