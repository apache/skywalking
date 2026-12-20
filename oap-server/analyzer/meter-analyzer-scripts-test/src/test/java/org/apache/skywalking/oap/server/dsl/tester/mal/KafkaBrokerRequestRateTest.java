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
 * Runs the shipped {@code requests_per_second} rule of {@code otel-rules/kafka/kafka-broker.yaml} over two scrapes a
 * minute apart. The rule keeps one series per request type, {@code FetchFollower} included. Kafka counts each fetch
 * request under {@code Fetch} and under either {@code FetchConsumer} or {@code FetchFollower}, so adding the series
 * together would count each fetch twice.
 */
class KafkaBrokerRequestRateTest {
    private static final String REQUESTS = "kafka_network_requestmetrics_requests_total";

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
                Path.of("src/test/resources/scripts/mal/test-otel-rules/kafka"))
            .values().stream().flatMap(List::stream)
            .filter(candidate -> "kafka-broker.yaml".equals(candidate.getSourceFile().getName()))
            .filter(candidate -> "requests_per_second".equals(candidate.getName()))
            .findFirst().orElseThrow();
        EXPRESSION = new MALClassGenerator().compile(rule.getName(), rule.getFullExpression());
    }

    @BeforeEach
    void resetCounterWindow() {
        CounterWindow.INSTANCE.reset();
    }

    @Test
    void retainsFollowerFetchAlongsideExistingRequestSeries() {
        final long t0 = System.currentTimeMillis();
        EXPRESSION.run(input(t0, 0));
        final SampleFamily result = EXPRESSION.run(input(t0 + 60_000, 60));
        final Map<String, Double> rates = Arrays.stream(result.samples)
            .collect(Collectors.toMap(sample -> sample.getLabels().get("request"), Sample::getValue));
        assertEquals(Map.of("Produce", 1.0, "Fetch", 5.0, "FetchConsumer", 2.0, "FetchFollower", 3.0), rates);
    }

    private static Map<String, SampleFamily> input(final long timestamp, final int step) {
        return Map.of(REQUESTS, SampleFamilyBuilder.newBuilder(
            sample("Produce", timestamp, 100 + step),
            sample("Fetch", timestamp, 100 + 5 * step),
            sample("FetchConsumer", timestamp, 100 + 2 * step),
            sample("FetchFollower", timestamp, 100 + 3 * step),
            sample("Metadata", timestamp, 100 + 4 * step)
        ).build());
    }

    private static Sample sample(final String request, final long timestamp, final double value) {
        return Sample.builder()
            .name(REQUESTS)
            .labels(ImmutableMap.of("cluster", "test-cluster", "broker", "test-broker", "request", request))
            .timestamp(timestamp)
            .value(value)
            .build();
    }
}
