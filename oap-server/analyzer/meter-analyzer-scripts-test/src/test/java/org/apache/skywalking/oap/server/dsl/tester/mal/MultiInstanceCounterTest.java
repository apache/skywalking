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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.apache.skywalking.oap.meter.analyzer.v2.compiler.MALClassGenerator;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.MalExpression;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Sample;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyBuilder;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.CounterWindow;
import org.apache.skywalking.oap.meter.analyzer.v2.k8s.K8sInfoRegistry;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterEntity;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.testing.dsl.mal.MalRuleLoader;
import org.apache.skywalking.oap.server.testing.dsl.mal.MalTestRule;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Runs every shipped rule that reads a counter over the pushes of two instances. Each instance pushes its own metrics
 * and the rules run on one push at a time, so a rule that sums the instance label away before {@code increase()},
 * {@code rate()} or {@code irate()} compares the counter of one instance with the counter of another.
 */
class MultiInstanceCounterTest {
    private static final Path DATA_DIR = Path.of("src/test/resources/scripts/mal");
    private static final Pattern READS_COUNTER = Pattern.compile("\\.(increase|rate|irate)\\(");

    /**
     * One exporter reports the whole cluster, so there is no second push to mix with.
     */
    private static final Pattern ONE_PUSH_PER_CLUSTER = Pattern.compile("test-otel-rules/(banyandb|elasticsearch)/.+");

    /**
     * The label that tells the instances apart, for the rules that do not use the default of their protocol.
     */
    private static final Map<Pattern, String> INSTANCE_LABELS = new LinkedHashMap<>();

    static {
        INSTANCE_LABELS.put(Pattern.compile("test-otel-rules/(airflow/.+|oap\\.yaml)"), "host_name");
        INSTANCE_LABELS.put(Pattern.compile("test-otel-rules/kafka/.+"), "broker");
        INSTANCE_LABELS.put(Pattern.compile("test-otel-rules/k8s/k8s-service.yaml"), "pod");
        INSTANCE_LABELS.put(Pattern.compile("test-otel-rules/(bookkeeper|k8s|pulsar|rabbitmq)/.+"), "node");
        INSTANCE_LABELS.put(Pattern.compile("test-otel-rules/(vm|windows).yaml"), "node_identifier_host_name");
        INSTANCE_LABELS.put(Pattern.compile("test-otel-rules/flink/flink-jobManager.yaml"), "jobManager_node");
        INSTANCE_LABELS.put(Pattern.compile("test-otel-rules/flink/flink-taskManager.yaml"), "taskManager_node");
        INSTANCE_LABELS.put(Pattern.compile("test-telegraf-rules/.+"), "host");
    }

    private static MockedStatic<K8sInfoRegistry> K8S;

    @BeforeAll
    static void mockNamingAndK8s() {
        final NamingControl namingControl = Mockito.mock(NamingControl.class);
        Mockito.when(namingControl.formatServiceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatInstanceName(ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(0));
        Mockito.when(namingControl.formatEndpointName(ArgumentMatchers.anyString(), ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(1));
        MeterEntity.setNamingControl(namingControl);

        final K8sInfoRegistry registry = Mockito.mock(K8sInfoRegistry.class);
        Mockito.when(registry.findServiceName(ArgumentMatchers.anyString(), ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(1) + "." + invocation.getArgument(0));
        K8S = Mockito.mockStatic(K8sInfoRegistry.class);
        K8S.when(K8sInfoRegistry::getInstance).thenReturn(registry);
    }

    @AfterAll
    static void closeK8sMock() {
        K8S.close();
    }

    static Stream<Arguments> counterRules() throws Exception {
        return MalRuleLoader.loadFromDataFiles(DATA_DIR).entrySet().stream()
            .filter(file -> !ONE_PUSH_PER_CLUSTER.matcher(file.getKey()).matches())
            .flatMap(file -> file.getValue().stream()
                .filter(rule -> rule.getSourceFile().getPath().contains("server-starter"))
                .filter(rule -> READS_COUNTER.matcher(rule.getFullExpression()).find())
                .map(rule -> Arguments.of(file.getKey() + " " + rule.getName(), instanceLabel(file.getKey()), rule)));
    }

    /**
     * What an instance's push gives must not depend on the pushes of the other instance.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("counterRules")
    void readsOnlyTheCountersOfThePushingInstance(final String title, final String instanceLabel,
                                                  final MalTestRule rule) throws Exception {
        final MalExpression expression = new MALClassGenerator().compile(rule.getName(), rule.getFullExpression());
        final long start = System.currentTimeMillis();
        final Push lowBefore = new Push(rule, instanceLabel, "low", start, 1);
        final Push lowAfter = new Push(rule, instanceLabel, "low", start + 60_000, 1.5);
        final Push highBefore = new Push(rule, instanceLabel, "high", start, 1000);
        final Push highAfter = new Push(rule, instanceLabel, "high", start + 60_000, 1700);

        final Map<Map<String, String>, Double> low = lastResult(expression, lowBefore, lowAfter);
        final Map<Map<String, String>, Double> high = lastResult(expression, highBefore, highAfter);
        assertFalse(low.isEmpty(), title + ": no result");
        assertFalse(high.isEmpty(), title + ": no result");

        assertEquals(low, lastResult(expression, lowBefore, highBefore, lowAfter),
                     title + ": the instance with low counters");
        assertEquals(high, lastResult(expression, lowBefore, highBefore, lowAfter, highAfter),
                     title + ": the instance with high counters");
    }

    private static Map<Map<String, String>, Double> lastResult(final MalExpression expression, final Push... pushes) {
        CounterWindow.INSTANCE.reset();
        SampleFamily result = SampleFamily.EMPTY;
        for (final Push push : pushes) {
            result = expression.run(push.families());
        }
        final Map<Map<String, String>, Double> values = new HashMap<>();
        for (final Sample sample : result.samples) {
            values.put(sample.getLabels(), sample.getValue());
        }
        return values;
    }

    private static String instanceLabel(final String file) {
        for (final Map.Entry<Pattern, String> entry : INSTANCE_LABELS.entrySet()) {
            if (entry.getKey().matcher(file).matches()) {
                return entry.getValue();
            }
        }
        return file.startsWith("test-otel-rules/") ? "service_instance_id" : "instance";
    }

    /**
     * The input of a rule's data file as the push of one instance, with every counter multiplied by {@code factor}.
     */
    private static final class Push {
        private final MalTestRule rule;
        private final String instanceLabel;
        private final String instance;
        private final long timestamp;
        private final double factor;

        private Push(final MalTestRule rule, final String instanceLabel, final String instance, final long timestamp,
                     final double factor) {
            this.rule = rule;
            this.instanceLabel = instanceLabel;
            this.instance = instance;
            this.timestamp = timestamp;
            this.factor = factor;
        }

        @SuppressWarnings("unchecked")
        private Map<String, SampleFamily> families() {
            final Map<String, SampleFamily> families = new HashMap<>();
            final Map<String, List<Map<String, Object>>> input =
                (Map<String, List<Map<String, Object>>>) rule.getInputConfig().get("input");
            input.forEach((name, samples) -> families.put(
                name,
                SampleFamilyBuilder.newBuilder(
                    samples.stream().map(sample -> sample(name, sample)).toArray(Sample[]::new)).build()
            ));
            return families;
        }

        @SuppressWarnings("unchecked")
        private Sample sample(final String name, final Map<String, Object> input) {
            final Map<String, String> labels = new LinkedHashMap<>();
            if (input.get("labels") != null) {
                ((Map<String, Object>) input.get("labels")).forEach(
                    (key, value) -> labels.put(key, value == null ? "" : String.valueOf(value)));
            }
            // Appended, as a data file can already hold two instances.
            labels.merge(instanceLabel, instance, (old, added) -> old + "-" + added);
            // Plus one, so that a counter that is zero in the data file moves as well.
            final double value = (((Number) input.get("value")).doubleValue() + 1) * factor;
            return Sample.builder().name(name).labels(ImmutableMap.copyOf(labels)).timestamp(timestamp).value(value)
                         .build();
        }
    }
}
