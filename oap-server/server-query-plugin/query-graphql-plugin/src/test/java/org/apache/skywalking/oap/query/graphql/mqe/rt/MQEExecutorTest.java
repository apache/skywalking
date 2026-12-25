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

package org.apache.skywalking.oap.query.graphql.mqe.rt;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.server.ai.pipeline.AIPipelineModule;
import org.apache.skywalking.oap.server.ai.pipeline.services.BaselineQueryService;
import org.apache.skywalking.oap.server.ai.pipeline.services.PredictServiceMetrics;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.query.MetricsQueryService;
import org.apache.skywalking.oap.server.core.query.enumeration.Scope;
import org.apache.skywalking.oap.server.core.query.enumeration.Step;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.input.Entity;
import org.apache.skywalking.oap.server.core.query.mqe.ExpressionResult;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValue;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValues;
import org.apache.skywalking.oap.server.core.query.type.IntValues;
import org.apache.skywalking.oap.server.core.query.type.KVInt;
import org.apache.skywalking.oap.server.core.query.type.KeyValue;
import org.apache.skywalking.oap.server.core.query.type.MetricsValues;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.ValueColumnMetadata;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class MQEExecutorTest {
    private static final String COMMON_METRIC = "mqe_executor_test_cpm";
    private static final String LABELED_METRIC = "mqe_executor_test_percentile";

    private final List<Duration> queriedDurations = new ArrayList<>();
    private MQEExecutor executor;

    @BeforeEach
    public void setUp() throws Exception {
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            COMMON_METRIC, "value", Column.ValueDataType.COMMON_VALUE, 0, Scope.Service.getScopeId());
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            LABELED_METRIC, "value", Column.ValueDataType.LABELED_VALUE, 0, Scope.Service.getScopeId());

        MetricsQueryService queryService = mock(MetricsQueryService.class);
        when(queryService.readMetricsValues(any(), any())).thenAnswer(
            invocation -> mockValues(invocation.getArgument(1)));
        when(queryService.readLabeledMetricsValues(any(), any(), any())).thenAnswer(invocation -> {
            MetricsValues values = mockValues(invocation.getArgument(2));
            values.setLabel("{p=99}");
            return Collections.singletonList(values);
        });
        BaselineQueryService baselineQueryService = mock(BaselineQueryService.class);
        when(baselineQueryService.queryPredictMetricsFromCache(any(), any())).thenReturn(Map.of(
            LABELED_METRIC, PredictServiceMetrics.PredictMetricsValue
                .builder().labeledValue(List.of(predictLabel("50", 10), predictLabel("99", 100))).build()));
        ModuleServiceHolder serviceHolder = mock(ModuleServiceHolder.class);
        when(serviceHolder.getService(MetricsQueryService.class)).thenReturn(queryService);
        when(serviceHolder.getService(BaselineQueryService.class)).thenReturn(baselineQueryService);
        ModuleProviderHolder providerHolder = mock(ModuleProviderHolder.class);
        when(providerHolder.provider()).thenReturn(serviceHolder);
        ModuleManager moduleManager = mock(ModuleManager.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(providerHolder);
        when(moduleManager.find(AIPipelineModule.NAME)).thenReturn(providerHolder);
        executor = new MQEExecutor(moduleManager);
    }

    @Test
    public void trendReadsTheSameStage() throws Exception {
        for (String metric : new String[] {COMMON_METRIC, LABELED_METRIC}) {
            for (boolean coldStage : new boolean[] {true, false}) {
                for (String expression : new String[] {metric, "increase(" + metric + ", 2)", "rate(" + metric + ", 2)"}) {
                    queriedDurations.clear();
                    assertNull(execute(expression, coldStage).getError());
                    assertEquals(1, queriedDurations.size());
                    assertEquals(coldStage, queriedDurations.get(0).isColdStage(), expression);
                }
            }
        }
    }

    @Test
    public void topNOfALabeledMetricIsAnError() throws Exception {
        assertEquals(
            "Metric: [" + LABELED_METRIC + "] is labeled value, does not support top_n query.",
            execute("top_n(" + LABELED_METRIC + ", 10, des)", false).getError());
        assertTrue(queriedDurations.isEmpty());
    }

    @Test
    public void textAfterTheExpressionIsAnError() throws Exception {
        ExpressionResult result = execute(COMMON_METRIC + " > 1 and " + COMMON_METRIC + " > 1000", false);
        assertNotNull(result.getError());
        assertTrue(result.getError().contains("'and'"), result.getError());
        assertTrue(queriedDurations.isEmpty());
    }

    @Test
    public void labeledBaselineIsJoinedByLabel() throws Exception {
        String baseline = "baseline(" + LABELED_METRIC + ", value)";
        for (String expression : new String[] {
            baseline + " - " + LABELED_METRIC + "{p='99'}", baseline + " - avg(" + LABELED_METRIC + "{p='99'})"}) {
            ExpressionResult result = execute(expression, false);
            assertNull(result.getError());
            assertTrue(result.isLabeledResult());
            assertEquals(2, result.getResults().size());
            for (MQEValues values : result.getResults()) {
                boolean isP99 = values.getMetric().getLabels().contains(new KeyValue("p", "99"));
                for (MQEValue value : values.getValues()) {
                    // the baseline of p=50 has nothing to be calculated with
                    assertEquals(!isP99, value.isEmptyValue(), expression);
                    assertEquals(isP99 ? "93" : null, value.getValue(), expression);
                }
            }
        }
    }

    @Test
    public void baselineHasTheTimestampsOfTheMetric() throws Exception {
        for (String metric : new String[] {COMMON_METRIC, LABELED_METRIC}) {
            List<String> timestamps = getIds(execute(metric, false));
            assertEquals(2, timestamps.size());
            assertEquals(60_000, Long.parseLong(timestamps.get(1)) - Long.parseLong(timestamps.get(0)));
            assertEquals(timestamps, getIds(execute("baseline(" + metric + ", value)", false)));
        }
    }

    private List<String> getIds(ExpressionResult result) {
        assertNull(result.getError());
        return result.getResults().get(0).getValues().stream().map(MQEValue::getId).collect(Collectors.toList());
    }

    @Test
    public void divisionByZeroHasNoValue() throws Exception {
        ExpressionResult result = execute(COMMON_METRIC + " / (" + COMMON_METRIC + " - 7)", false);
        assertNull(result.getError());
        assertEquals(2, result.getResults().get(0).getValues().size());
        assertTrue(result.getResults().get(0).getValues().stream().allMatch(MQEValue::isEmptyValue));
    }

    private ExpressionResult execute(String expression, boolean coldStage) throws Exception {
        Entity entity = new Entity();
        entity.setServiceName("service");
        entity.setNormal(true);
        Duration duration = new Duration();
        duration.setStart("2026-12-24 1000");
        duration.setEnd("2026-12-24 1001");
        duration.setStep(Step.MINUTE);
        duration.setColdStage(coldStage);
        return executor.execute(expression, entity, duration, null);
    }

    private PredictServiceMetrics.PredictLabelValue predictLabel(String percentile, long value) {
        return PredictServiceMetrics.PredictLabelValue
            .builder()
            .labels(Map.of("p", percentile))
            .value(PredictServiceMetrics.PredictSingleValue.builder().value(value).build())
            .build();
    }

    private MetricsValues mockValues(Duration duration) {
        queriedDurations.add(duration);
        IntValues intValues = new IntValues();
        duration.assembleDurationPoints().forEach(point -> {
            KVInt value = new KVInt();
            value.setValue(7);
            value.setEmptyValue(false);
            intValues.addKVInt(value);
        });
        MetricsValues values = new MetricsValues();
        values.setValues(intValues);
        return values;
    }
}
