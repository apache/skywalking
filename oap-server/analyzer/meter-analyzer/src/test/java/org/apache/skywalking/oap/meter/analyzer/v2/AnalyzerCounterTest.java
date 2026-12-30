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

package org.apache.skywalking.oap.meter.analyzer.v2;

import com.google.common.collect.ImmutableMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Sample;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyBuilder;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.debug.MALDebugRecorder;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterEntity;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterSystem;
import org.apache.skywalking.oap.server.core.analysis.meter.function.AcceptableValue;
import org.apache.skywalking.oap.server.core.analysis.meter.function.BucketedValues;
import org.apache.skywalking.oap.server.core.analysis.meter.function.PercentileArgument;
import org.apache.skywalking.oap.server.core.analysis.metrics.DataTable;
import org.apache.skywalking.oap.server.core.analysis.worker.MetricsStreamProcessor;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.core.dsl.debug.DSLDebugCodegenSwitch;
import org.apache.skywalking.oap.server.core.dsl.debug.GateHolder;
import org.apache.skywalking.oap.server.core.dsl.debug.RuleKey;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a rule with a counter function stores, and what it does not store because there was nothing to compare with.
 */
class AnalyzerCounterTest {
    private static final long START = 1_700_000_040_000L;
    private static final String SERVICE = ".service(['svc'], Layer.GENERAL)";

    private final List<Object> stored = new ArrayList<>();
    private MeterSystem meterSystem;
    private MockedStatic<MetricsStreamProcessor> processors;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        MeterEntity.setNamingControl(new NamingControl(512, 512, 512, new EndpointNameGrouping()));
        final MetricsStreamProcessor processor = mock(MetricsStreamProcessor.class);
        processors = Mockito.mockStatic(MetricsStreamProcessor.class);
        processors.when(MetricsStreamProcessor::getInstance).thenReturn(processor);
        meterSystem = mock(MeterSystem.class);
        when(meterSystem.buildMetrics(anyString(), any())).thenAnswer(ignored -> {
            final AcceptableValue sink = mock(AcceptableValue.class);
            Mockito.doAnswer(call -> stored.add(call.getArgument(1))).when(sink).accept(any(), any());
            return sink;
        });
    }

    @AfterEach
    void tearDown() {
        processors.close();
        MeterEntity.setNamingControl(null);
    }

    @Test
    void theFirstPushStoresNothing() {
        final Analyzer analyzer = analyzer("r.sum(['svc']).increase('PT1M')");
        assertEquals(List.of(), push(analyzer, 0, sample("r", 1000, "svc", "a")));
        assertEquals(List.of(60L), push(analyzer, 60, sample("r", 1060, "svc", "a")));
        // No growth is a result.
        assertEquals(List.of(0L), push(analyzer, 120, sample("r", 1060, "svc", "a")));
    }

    @Test
    void onlyTheLabelsWithAResultAreStored() {
        final Analyzer analyzer = analyzer("r.sum(['svc', 'pod']).increase('PT1M')");
        push(analyzer, 0, sample("r", 1000, "svc", "a", "pod", "1"));
        final List<Object> values = push(
            analyzer, 60, sample("r", 1060, "svc", "a", "pod", "1"), sample("r", 5000, "svc", "a", "pod", "2"));
        assertEquals(1, values.size());
        final DataTable table = (DataTable) values.get(0);
        assertEquals(Set.of("{pod=1}"), table.keys());
        assertEquals(60, table.get("{pod=1}"));
    }

    @Test
    void anInfiniteResultIsNotStored() {
        final Analyzer analyzer = analyzer("t.sum(['svc']).rate('PT1M') / r.sum(['svc']).rate('PT1M')");
        push(analyzer, 0, sample("t", 10, "svc", "a"), sample("r", 10, "svc", "a"));
        assertEquals(List.of(), push(analyzer, 60, sample("t", 70, "svc", "a"), sample("r", 10, "svc", "a")));
        assertEquals(List.of(2L), push(analyzer, 120, sample("t", 190, "svc", "a"), sample("r", 70, "svc", "a")));
    }

    @Test
    void aHistogramIsStoredWithTheGrowthOfItsBuckets() {
        final Analyzer analyzer = analyzer(
            "h.sum(['svc', 'le']).increase('PT1M').histogram().histogram_percentile([50])");
        assertEquals(List.of(), push(analyzer, 0, buckets(100, 200, 300)));
        assertEquals(List.of(List.of(6L, 12L, 18L)), push(analyzer, 60, buckets(106, 212, 318)));
        // The process restarts between the pushes.
        assertEquals(List.of(), push(analyzer, 120, buckets(1, 2, 3)));
        assertEquals(List.of(List.of(6L, 12L, 18L)), push(analyzer, 180, buckets(7, 14, 21)));
    }

    @Test
    void aHistogramWithABucketOfARestartedProcessIsNotStored() {
        final Analyzer analyzer = analyzer(
            "h.sum(['svc', 'le']).increase('PT1M').histogram().histogram_percentile([50])");
        push(analyzer, 0, buckets(1, 200, 300));
        // The first bucket has passed its old value again, the others have not.
        assertEquals(List.of(), push(analyzer, 60, buckets(2, 20, 30)));
        assertEquals(List.of(List.of(6L, 12L, 18L)), push(analyzer, 120, buckets(8, 32, 48)));
    }

    @Test
    void aHistogramOfARestartedPodIsLeftOutAsAWhole() {
        final Analyzer analyzer = analyzer(
            "h.sum(['svc', 'le']).increase('PT1M').histogram().histogram_percentile([50])");
        final double[][] restarting = {{1, 200, 300}, {2, 20, 30}, {8, 32, 48}};
        final List<List<Object>> results = new ArrayList<>();
        for (int minute = 0; minute < restarting.length; minute++) {
            final List<Sample> push = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                final String le = String.valueOf(i + 1);
                push.add(sample("h", (i + 1) * (100 + minute * 6), "svc", "a", "pod", "1", "le", le));
                push.add(sample("h", restarting[minute][i], "svc", "a", "pod", "2", "le", le));
            }
            results.add(push(analyzer, minute * 60, push.toArray(new Sample[0])));
        }
        assertEquals(List.of(List.of(), List.of(List.of(6L, 12L, 18L)), List.of(List.of(12L, 24L, 36L))), results);
    }

    @Test
    void aRuleThatIsReplacedAndRestoredStartsWithoutHistoryEachTime() {
        final String rule = "r.sum(['svc']).increase('PT1M')" + SERVICE;
        final Analyzer before = Analyzer.build("m", "{ tags -> tags.id == '1' }", rule, meterSystem);
        final Analyzer after = Analyzer.build("m", "{ tags -> tags.id == '2' }", rule, meterSystem);
        final Analyzer restored = Analyzer.build("m", "{ tags -> tags.id == '1' }", rule, meterSystem);
        final Sample[][] pushes = new Sample[6][];
        for (int minute = 0; minute < pushes.length; minute++) {
            pushes[minute] = new Sample[] {
                sample("r", 100 + minute * 60, "svc", "a", "id", "1"),
                sample("r", 900_000 + minute * 6, "svc", "a", "id", "2")
            };
        }
        assertEquals(List.of(), push(before, 0, pushes[0]));
        assertEquals(List.of(60L), push(before, 60, pushes[1]));
        assertEquals(List.of(), push(after, 120, pushes[2]));
        assertEquals(List.of(6L), push(after, 180, pushes[3]));
        assertEquals(List.of(), push(restored, 240, pushes[4]));
        assertEquals(List.of(60L), push(restored, 300, pushes[5]));
    }

    @Test
    void debuggingShowsEveryWrittenStepAndDoesNotChangeTheResult() {
        DSLDebugCodegenSwitch.enableInjection();
        final Analyzer analyzer;
        try {
            analyzer = analyzer("r.sum(['svc']).rate('PT1M') * 60");
        } finally {
            DSLDebugCodegenSwitch.resetInjection();
        }
        final GateHolder holder = analyzer.getExpression().debugHolder();
        assertNotNull(holder);
        final StageRecorder recorder = new StageRecorder();
        holder.addRecorder(recorder);
        assertEquals(List.of(), push(analyzer, 0, sample("r", 1000, "svc", "a")));
        recorder.stages.clear();
        assertEquals(List.of(60L), push(analyzer, 60, sample("r", 1060, "svc", "a")));
        assertEquals(1060D, recorder.stages.get("sum(['svc'])"), "" + recorder.stages);
        assertEquals(1D, recorder.stages.get("rate('PT1M')"), "" + recorder.stages);
        assertNull(recorder.stages.get("readWindows"));
        holder.removeRecorder(recorder);
        assertEquals(List.of(60L), push(analyzer, 120, sample("r", 1120, "svc", "a")));
    }

    /** As in a rule file, the scope is applied to the whole expression. */
    private Analyzer analyzer(final String expression) {
        return Analyzer.build("m", null, "(" + expression + ")" + SERVICE, meterSystem);
    }

    private List<Object> push(final Analyzer analyzer, final int second, final Sample... samples) {
        stored.clear();
        final ImmutableMap.Builder<String, SampleFamily> families = ImmutableMap.builder();
        Arrays.stream(samples)
              .map(it -> it.toBuilder().timestamp(START + second * 1000L).build())
              .collect(Collectors.groupingBy(Sample::getName))
              .forEach((name, all) -> families.put(
                  name, SampleFamilyBuilder.newBuilder(all.toArray(new Sample[0])).build()));
        analyzer.analyse(families.build());
        return stored.stream().map(AnalyzerCounterTest::readable).collect(Collectors.toList());
    }

    private static Object readable(final Object value) {
        if (!(value instanceof PercentileArgument)) {
            return value;
        }
        final BucketedValues buckets = ((PercentileArgument) value).getBucketedValues();
        return Arrays.stream(buckets.getValues()).boxed().collect(Collectors.toList());
    }

    private static Sample[] buckets(final double... counts) {
        final String[] bounds = {"0.1", "1", "+Inf"};
        final Sample[] samples = new Sample[bounds.length];
        for (int i = 0; i < bounds.length; i++) {
            samples[i] = sample("h", counts[i], "svc", "a", "le", bounds[i]);
        }
        return samples;
    }

    private static Sample sample(final String name, final double value, final String... labels) {
        final Map<String, String> map = new TreeMap<>();
        for (int i = 0; i < labels.length; i += 2) {
            map.put(labels[i], labels[i + 1]);
        }
        return Sample.builder().name(name).labels(ImmutableMap.copyOf(map)).value(value).build();
    }

    private static final class StageRecorder implements MALDebugRecorder {
        private final Map<String, Double> stages = new TreeMap<>();

        @Override
        public String sessionId() {
            return "test";
        }

        @Override
        public RuleKey ruleKey() {
            return null;
        }

        @Override
        public boolean matches(final RuleKey candidate) {
            return true;
        }

        @Override
        public boolean isCaptured() {
            return false;
        }

        @Override
        public void appendInput(final String rule, final String metricRef, final SampleFamily family) {
        }

        @Override
        public void appendFilter(final String rule, final String filterText,
                                 final Map<String, SampleFamily> surviving, final boolean kept) {
        }

        @Override
        public void appendStage(final String rule, final String sourceText, final SampleFamily family) {
            stages.put(sourceText, family.samples[0].getValue());
        }

        @Override
        public void appendDownsample(final String rule, final String function, final String origin,
                                     final SampleFamily family) {
            stages.put(function, family.samples[0].getValue());
        }

        @Override
        public void appendMeterEmit(final String rule, final MeterEntity entity, final String metricName,
                                    final AcceptableValue<?> value, final long timeBucket) {
        }
    }
}
