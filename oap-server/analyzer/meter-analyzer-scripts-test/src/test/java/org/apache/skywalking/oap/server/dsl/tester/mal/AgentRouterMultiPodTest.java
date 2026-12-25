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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Runs the shipped rules of Agent Router over the pushes of two gateway pods. Each pod pushes its own metrics and the
 * rules run on one push at a time, so each result must come from the counters of the pod that pushed.
 */
class AgentRouterMultiPodTest {
    private static final Set<String> SERVICE_FILES = Set.of("gateway-service.yaml", "gateway-mcp-service.yaml");
    private static final Set<String> PLAIN_AVERAGES = Set.of(
        "request_latency_avg", "ttft_avg", "tpot_avg", "initialization_latency_avg");
    private static final String POD = "service_instance_id";

    @BeforeAll
    static void setNamingControl() {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatInstanceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatEndpointName(ArgumentMatchers.anyString(), ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(1));
        MeterEntity.setNamingControl(namingControl);
    }

    @BeforeEach
    void resetCounterWindow() {
        CounterWindow.INSTANCE.reset();
    }

    static Stream<Arguments> serviceRules() throws Exception {
        return rules(rule -> SERVICE_FILES.contains(rule.getSourceFile().getName()));
    }

    static Stream<Arguments> averages() throws Exception {
        return rules(rule -> rule.getName().endsWith("_avg"));
    }

    static Stream<Arguments> failures() throws Exception {
        return rules(rule -> rule.getName().contains("error_cpm") || rule.getName().contains("failed_cpm"));
    }

    private static Stream<Arguments> rules(final Predicate<MalTestRule> filter) throws Exception {
        return MalRuleLoader.loadFromDataFiles(
                Path.of("src/test/resources/scripts/mal/test-otel-rules/envoy-ai-gateway"))
            .values().stream().flatMap(List::stream).filter(filter)
            .map(rule -> Arguments.of(rule.getSourceFile().getName() + " " + rule.getName(), rule));
    }

    /**
     * The pods' counters are far apart, and both push at the same time, so a value taken from the other pod is off by
     * hundreds.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("serviceRules")
    void readsOnlyTheCountersOfThePushingPod(final String title, final MalTestRule rule) throws Exception {
        final String name = rule.getName();
        final MalExpression expression = new MALClassGenerator().compile(name, rule.getFullExpression());

        final long start = System.currentTimeMillis();
        expression.run(push("pod-a", start, 1000, 0.5));
        expression.run(push("pod-b", start, 10, 0.25));
        assertResult(name, "pod-a", 4, 500, expression.run(push("pod-a", start + 60_000, 1004, 0.5)));
        assertResult(name, "pod-b", 3, 250, expression.run(push("pod-b", start + 60_000, 13, 0.25)));

        // The labels of the sums decide the stored type. These averages stay plain numbers, whose name and stored type
        // a deployment already has.
        if (!name.endsWith("_percentile")) {
            assertEquals(!PLAIN_AVERAGES.contains(name), expression.metadata().getLabels().contains(POD));
        }
    }

    /**
     * A zero for a pod without requests would pull down the average of the gateway, and the lower counters of a
     * restarted pod would give a made-up one.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("averages")
    void hasNoAverageWithoutRequests(final String title, final MalTestRule rule) throws Exception {
        final MalExpression expression = new MALClassGenerator().compile(rule.getName(), rule.getFullExpression());

        final long start = System.currentTimeMillis();
        expression.run(push("idle", start, 1000, 0.5));
        expression.run(push("restarted", start, 1000, 0.5));
        assertEquals(SampleFamily.EMPTY, expression.run(push("idle", start + 60_000, 1000, 0.5)));
        assertEquals(SampleFamily.EMPTY, expression.run(push("restarted", start + 60_000, 4, 0.5)));
    }

    /**
     * The counter of the failures does not exist before the first one.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("failures")
    void countsTheFirstFailure(final String title, final MalTestRule rule) throws Exception {
        final MalExpression expression = new MALClassGenerator().compile(rule.getName(), rule.getFullExpression());

        final long start = System.currentTimeMillis();
        for (final int failed : new int[] {0, 1}) {
            final SampleFamily result = expression.run(pushOutcomes("pod-a", start + failed * 60_000, 5, failed));
            assertEquals(1, result.samples.length);
            assertEquals(failed, result.samples[0].getValue());
        }
    }

    private static void assertResult(final String rule, final String pod, final double requests,
                                     final double latencyMillis, final SampleFamily result) {
        assertNotEquals(SampleFamily.EMPTY, result);
        for (final Sample sample : result.samples) {
            final boolean merged = PLAIN_AVERAGES.contains(rule) || rule.endsWith("_percentile");
            assertEquals(merged ? null : pod, sample.getLabels().get(POD));
            assertEquals(rule.endsWith("_avg") ? latencyMillis : requests, sample.getValue(), 1e-6);
        }
    }

    /**
     * One push of a pod that has served {@code requests} requests so far, each of which took {@code seconds}.
     */
    private static Map<String, SampleFamily> push(final String pod, final long timestamp, final double requests,
                                                  final double seconds) {
        final Map<String, SampleFamily> families = new HashMap<>();
        for (final String histogram : List.of(
            "gen_ai_server_request_duration", "gen_ai_server_time_to_first_token",
            "gen_ai_server_time_per_output_token", "mcp_request_duration", "mcp_initialization_duration")) {
            add(families, sample(histogram, pod, timestamp, requests, "le", "0.5"));
            add(families, sample(histogram + "_count", pod, timestamp, requests, "mcp_backend", "docs",
                                 "gen_ai_backend", "default/openai", "error_type", "_OTHER"));
            add(families, sample(histogram + "_sum", pod, timestamp, requests * seconds, "mcp_backend", "docs",
                                 "gen_ai_backend", "default/openai", "error_type", "_OTHER"));
        }
        add(families,
            sample("gen_ai_client_token_usage_sum", pod, timestamp, requests, "gen_ai_token_type", "input",
                   "gen_ai_backend", "default/openai"),
            sample("gen_ai_client_token_usage_sum", pod, timestamp, requests, "gen_ai_token_type", "output",
                   "gen_ai_backend", "default/openai"));
        add(families,
            sample("mcp_method_count", pod, timestamp, requests, "mcp_method_name", "tools/list", "status", "error"),
            sample("mcp_method_count", pod, timestamp, requests, "mcp_method_name", "tools/call", "status", "failed"));
        add(families, sample("mcp_capabilities_negotiated", pod, timestamp, requests, "capability_type", "tools"));
        return families;
    }

    /**
     * One push of a pod that has served {@code succeeded} requests and {@code failed} ones of each kind of failure.
     */
    private static Map<String, SampleFamily> pushOutcomes(final String pod, final long timestamp, final int succeeded,
                                                          final int failed) {
        final String llm = "gen_ai_server_request_duration_count";
        final String mcp = "mcp_method_count";
        final Sample llmSucceeded = sample(llm, pod, timestamp, succeeded, "gen_ai_backend", "default/openai");
        final Sample mcpSucceeded = sample(mcp, pod, timestamp, succeeded, "mcp_backend", "docs", "status", "success");
        final Map<String, SampleFamily> families = new HashMap<>();
        if (failed == 0) {
            add(families, llmSucceeded);
            add(families, mcpSucceeded);
        } else {
            add(families, llmSucceeded, sample(llm, pod, timestamp, failed, "gen_ai_backend", "default/openai",
                                               "error_type", "_OTHER"));
            add(families, mcpSucceeded,
                sample(mcp, pod, timestamp, failed, "mcp_backend", "docs", "status", "error"),
                sample(mcp, pod, timestamp, failed, "mcp_backend", "docs", "status", "failed"));
        }
        return families;
    }

    private static void add(final Map<String, SampleFamily> families, final Sample... samples) {
        families.put(samples[0].getName(), SampleFamilyBuilder.newBuilder(samples).build());
    }

    private static Sample sample(final String name, final String pod, final long timestamp, final double value,
                                 final String... labels) {
        final ImmutableMap.Builder<String, String> all = ImmutableMap.<String, String>builder()
            .put("service_name", "gateway")
            .put(POD, pod);
        for (int i = 0; i < labels.length; i += 2) {
            all.put(labels[i], labels[i + 1]);
        }
        return Sample.builder().name(name).labels(all.build()).timestamp(timestamp).value(value).build();
    }
}
