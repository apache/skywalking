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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.apache.skywalking.oap.meter.analyzer.v2.compiler.MALClassGenerator;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.MalExpression;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Sample;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyBuilder;
import org.apache.skywalking.oap.meter.analyzer.v2.k8s.K8sInfoRegistry;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterEntity;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.testing.dsl.mal.MalRuleLoader;
import org.apache.skywalking.oap.server.testing.dsl.mal.MalTestRule;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every bundled rule with a counter function gives a sender the same results, whether the rule runs alone with this
 * sender, or together with all the other rules and with a second sender that pushes in between. That the results are
 * the right ones is tested with known numbers in {@code CounterRuleTest}.
 */
class BundledCounterRulesTest {
    private static final Path DATA_DIR = Path.of("src/test/resources/scripts/mal");
    private static final Pattern READS_COUNTER = Pattern.compile("\\.(increase|rate|irate)\\(");
    private static final long START = 1_700_000_040_000L;
    /** Six minutes, as the longest range of a bundled rule is five. */
    private static final int PUSHES = 24;
    /** No bundled rule reads it, and closures that copy all labels keep it. */
    private static final String SENDER_LABEL = "test_sender";

    private static MockedStatic<K8sInfoRegistry> K8S;

    @BeforeAll
    static void setUp() {
        MeterEntity.setNamingControl(new NamingControl(512, 512, 512, new EndpointNameGrouping()));
        final K8sInfoRegistry registry = Mockito.mock(K8sInfoRegistry.class);
        Mockito.when(registry.findServiceName(ArgumentMatchers.anyString(), ArgumentMatchers.anyString()))
               .thenAnswer(invocation -> invocation.getArgument(1) + "." + invocation.getArgument(0));
        K8S = Mockito.mockStatic(K8sInfoRegistry.class);
        K8S.when(K8sInfoRegistry::getInstance).thenReturn(registry);
    }

    @AfterAll
    static void tearDown() {
        K8S.close();
        MeterEntity.setNamingControl(null);
    }

    @Test
    void otherRulesAndSendersDoNotChangeAResult() throws Exception {
        final List<MalTestRule> rules = new ArrayList<>();
        final Map<String, List<Map<String, Object>>> input = new LinkedHashMap<>();
        for (final List<MalTestRule> file : MalRuleLoader.loadFromDataFiles(DATA_DIR).values()) {
            for (final MalTestRule rule : file) {
                if (rule.getSourceFile().getPath().contains("server-starter")
                    && READS_COUNTER.matcher(rule.getFullExpression()).find()) {
                    rules.add(rule);
                    inputOf(rule).forEach((metric, samples) -> {
                        final List<Map<String, Object>> all = input.computeIfAbsent(metric, ignored -> new ArrayList<>());
                        samples.stream().filter(sample -> !all.contains(sample)).forEach(all::add);
                    });
                }
            }
        }
        assertTrue(rules.size() >= 594, "Only " + rules.size() + " rules were found");

        final Random random = new Random(594);
        final Sender one = new Sender("1", 1, input, random);
        final Sender two = new Sender("2", 1000, input, random);
        final List<MalExpression> together = new ArrayList<>();
        for (final MalTestRule rule : rules) {
            together.add(compile(rule));
        }
        final Map<String, String> results = new HashMap<>();
        int nextOfOne = 0;
        int nextOfTwo = 0;
        while (nextOfOne < PUSHES || nextOfTwo < PUSHES) {
            final boolean isOne = nextOfTwo == PUSHES
                || nextOfOne < PUSHES && one.times[nextOfOne] <= two.times[nextOfTwo];
            final Sender sender = isOne ? one : two;
            final int push = isOne ? nextOfOne++ : nextOfTwo++;
            for (int i = 0; i < rules.size(); i++) {
                results.put(i + "/" + sender.name + "/" + push, resultOf(together.get(i), sender.pushes.get(push)));
            }
        }

        for (int i = 0; i < rules.size(); i++) {
            for (final Sender sender : List.of(one, two)) {
                final MalExpression alone = compile(rules.get(i));
                String last = "";
                for (int push = 0; push < PUSHES; push++) {
                    last = resultOf(alone, sender.pushes.get(push));
                    assertEquals(last, results.get(i + "/" + sender.name + "/" + push),
                                 rules.get(i).getName() + ", sender " + sender.name + ", push " + push);
                }
                assertNotEquals("{}", last, rules.get(i).getName() + " gives no result");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<Map<String, Object>>> inputOf(final MalTestRule rule) {
        return (Map<String, List<Map<String, Object>>>) rule.getInputConfig().get("input");
    }

    private static MalExpression compile(final MalTestRule rule) throws Exception {
        return new MALClassGenerator().compile(rule.getName(), rule.getFullExpression());
    }

    /** The labels and values that are stored. */
    private static String resultOf(final MalExpression expression, final Map<String, SampleFamily> families) {
        final SampleFamily result = expression.run(families);
        final Map<String, Double> values = new TreeMap<>();
        Arrays.stream(result.samples).filter(it -> !it.isMissing()).forEach(
            it -> values.put(new TreeMap<>(it.getLabels()).toString(), it.getValue()));
        return values.toString();
    }

    /** Pushes the input of all data files, at irregular times and with counters that grow at random. */
    private static final class Sender {
        private final String name;
        private final long[] times = new long[PUSHES];
        private final List<Map<String, SampleFamily>> pushes = new ArrayList<>();

        @SuppressWarnings("unchecked")
        private Sender(final String name, final double size, final Map<String, List<Map<String, Object>>> input,
                       final Random random) {
            this.name = name;
            final Map<String, Double> grown = new HashMap<>();
            for (int i = 0; i < PUSHES; i++) {
                times[i] = START + i * 15_000L + random.nextInt(14_000);
                final long time = times[i];
                final Map<String, SampleFamily> families = new LinkedHashMap<>();
                input.forEach((metric, samples) -> {
                    final Sample[] received = new Sample[samples.size()];
                    for (int s = 0; s < received.length; s++) {
                        final Map<String, String> labels = new LinkedHashMap<>();
                        if (samples.get(s).get("labels") != null) {
                            ((Map<String, Object>) samples.get(s).get("labels")).forEach(
                                (key, value) -> labels.put(key, value == null ? "" : String.valueOf(value)));
                        }
                        labels.put(SENDER_LABEL, name);
                        final double value = grown.merge(
                            metric + "/" + s, random.nextInt(100) * size, Double::sum)
                            + ((Number) samples.get(s).get("value")).doubleValue() * size;
                        received[s] = Sample.builder().name(metric).labels(ImmutableMap.copyOf(labels))
                                            .timestamp(time).value(value).build();
                    }
                    families.put(metric, SampleFamilyBuilder.newBuilder(received).build());
                });
                pushes.add(families);
            }
        }
    }
}
