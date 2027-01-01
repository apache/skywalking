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

package org.apache.skywalking.oap.server.core.alarm.provider;

import com.google.common.collect.Lists;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import lombok.Getter;
import lombok.Setter;
import org.apache.skywalking.mqe.rt.exception.IllegalExpressionException;
import org.apache.skywalking.oap.server.ai.pipeline.AIPipelineModule;
import org.apache.skywalking.oap.server.ai.pipeline.services.BaselineQueryService;
import org.apache.skywalking.oap.server.ai.pipeline.services.PredictServiceMetrics;
import org.apache.skywalking.oap.server.core.Const;
import org.apache.skywalking.oap.server.core.alarm.AlarmCallback;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.apache.skywalking.oap.server.core.alarm.MetaInAlarm;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.analysis.metrics.DataTable;
import org.apache.skywalking.oap.server.core.analysis.metrics.IntValueHolder;
import org.apache.skywalking.oap.server.core.analysis.metrics.LabeledValueHolder;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.query.enumeration.Scope;
import org.apache.skywalking.oap.server.core.remote.grpc.proto.RemoteData;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.StorageID;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.ValueColumnMetadata;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.joda.time.DateTime;
import org.joda.time.LocalDateTime;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.apache.skywalking.oap.server.testing.util.ReflectUtil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.apache.skywalking.oap.server.core.alarm.provider.AlarmCore.getAlarmFiringMessageList;
import static org.apache.skywalking.oap.server.core.alarm.provider.AlarmCore.getAlarmRecoveryMessageList;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Running rule is the core of how does alarm work.
 * <p>
 * So in this test, we need to simulate a lot of scenario to see the reactions.
 */
public class RunningRuleTest {
    @BeforeEach
    public void setup() {
        ValueColumnMetadata.INSTANCE.putIfAbsent(
                "endpoint_percent", "testColumn", Column.ValueDataType.COMMON_VALUE, 0, Scope.Endpoint.getScopeId());
        ValueColumnMetadata.INSTANCE.putIfAbsent(
                "endpoint_multiple_values", "testColumn", Column.ValueDataType.LABELED_VALUE, 0, Scope.Endpoint.getScopeId());
        ValueColumnMetadata.INSTANCE.putIfAbsent(
                "endpoint_cpm", "testColumn", Column.ValueDataType.COMMON_VALUE, 0, Scope.Endpoint.getScopeId());
    }

    @Test
    public void testInitAndStart() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("mix_rule");
        alarmRule.setExpression("sum((increase(endpoint_cpm,5) + increase(endpoint_percent,2)) > 0) >= 1");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.getIncludeMetrics().add("endpoint_cpm");
        alarmRule.setPeriod(10);
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});
        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();
        long timeInPeriod1 = TimeBucket.getMinuteTimeBucket(startTime.getMillis());
        DateTime targetTime = new DateTime(TimeBucket.getTimestamp(timeInPeriod1));

        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod1, 70));

        Map<AlarmEntity, RunningRule.Window> windows = ReflectUtil.getInternalState(runningRule, "windows");

        RunningRule.Window window = windows.get(getAlarmEntity(123));
        LocalDateTime endTime = ReflectUtil.getInternalState(window, "endTime");
        int additionalPeriod = ReflectUtil.getInternalState(window, "additionalPeriod");
        LinkedList<Metrics> metricsBuffer = ReflectUtil.getInternalState(window, "values");

        Assertions.assertTrue(targetTime.equals(endTime.toDateTime()));
        Assertions.assertEquals(5, additionalPeriod);
        Assertions.assertEquals(15, metricsBuffer.size());
    }

    @Test
    public void testAlarm() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression("sum(endpoint_percent < 75) >= 3");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(15);
        alarmRule.setMessage("Successful rate of endpoint {name} is lower than 75%");
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});
        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();
        long timeInPeriod1 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(6).getMillis());
        long timeInPeriod2 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(4).getMillis());
        long timeInPeriod3 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(2).getMillis());

        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod1, 70));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod2, 71));

        // check at startTime - 4
        List<AlarmMessage> alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(0, alarmMessages.size());

        // check at startTime - 2
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod3, 74));
        alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(1, alarmMessages.size());
    }

    @Test
    public void testAlarmTakesTheLayersResolvedAfterTheFirstMetric() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression("sum(endpoint_percent < 75) >= 3");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(15);
        alarmRule.setMessage("Successful rate of endpoint {name} is lower than 75%");
        alarmRule.setTags(new HashMap<>());
        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();
        // Simulate an initial metadata lookup miss followed by successful layer resolution for later metrics of the
        // same entity.
        runningRule.in(getMetaInAlarm(123, "endpoint_percent", Collections.emptyList()),
            getMetrics(TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(6).getMillis()), 70));
        runningRule.in(getMetaInAlarm(123, "endpoint_percent", List.of("GENERAL")),
            getMetrics(TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(4).getMillis()), 71));
        runningRule.in(getMetaInAlarm(123, "endpoint_percent", List.of("GENERAL")),
            getMetrics(TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(2).getMillis()), 74));

        List<AlarmMessage> alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(1, alarmMessages.size());
        Assertions.assertEquals(List.of("GENERAL"), alarmMessages.get(0).getLayers());
    }

    @Test
    public void testAlarmMetricsOutOfDate() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression("sum(endpoint_percent < 75) >= 3");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(15);
        alarmRule.setMessage("Successful rate of endpoint {name} is lower than 75%");
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});
        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();
        long timeInPeriod1 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(153).getMillis());
        long timeInPeriod2 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(152).getMillis());
        long timeInPeriod3 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(151).getMillis());

        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod1, 70));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod2, 71));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod3, 74));

        // check at startTime
        runningRule.moveTo(startTime.toLocalDateTime());
        List<AlarmMessage> alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(0, alarmMessages.size());
    }

    @Test
    public void testLabeledAlarm() throws IllegalExpressionException {
        ValueColumnMetadata.INSTANCE.putIfAbsent(
                "endpoint_labeled", "testColumn", Column.ValueDataType.LABELED_VALUE, 0, Scope.Endpoint.getScopeId());
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setExpression("sum(endpoint_labeled{p='95,99'} > 10) >= 3");
        alarmRule.getIncludeMetrics().add("endpoint_labeled");
        assertLabeled(alarmRule, "{p=50},17|{p=99},11", "{p=75},15|{p=95},12|{p=99},12", "{p=90},1|{p=99},20", 1);
        alarmRule.setExpression("sum(endpoint_labeled > 10) >= 3");
        assertLabeled(alarmRule, "{p=50},17|{p=99},11", "{p=75},15|{p=95},12|{p=99},12", "{p=90},1|{p=99},20", 1);
        alarmRule.setExpression("sum(endpoint_labeled{_='50'} > 10) >= 3");
        assertLabeled(alarmRule, "{p=50},17|{p=99},11", "{p=75},15|{p=95},12|{p=99},12", "{p=90},1|{p=99},20", 0);
    }

    @Test
    public void testMultipleMetricsAlarm() throws IllegalExpressionException {
        multipleMetricsAlarm("sum((endpoint_percent < 75) * (endpoint_cpm < 100)) >= 3", 1);
    }

    @Test
    public void testMultipleMetricsNoAlarm() throws IllegalExpressionException {
        multipleMetricsAlarm("sum((endpoint_percent < 75) * (endpoint_cpm < 99)) >= 3", 0);
    }

    @Test
    public void testMetricBesideTrendIsEvaluatedInPeriod() throws IllegalExpressionException {
        // The period is 5 minutes, the window keeps 5 more for increase(endpoint_cpm, 5).
        String expression = "sum(endpoint_percent < 75) >= 3 && sum(increase(endpoint_cpm, 5) > 0) >= 1";
        // 2 of the 3 matched values are older than the period
        Assertions.assertEquals(0, checkBesideTrend(expression, 7, 5, 1).size());
        // the oldest minute of the period is included
        Assertions.assertEquals(1, checkBesideTrend(expression, 4, 2, 1).size());
    }

    @Test
    public void testMetricBesideTrendSnapshotCoversPeriod() throws IllegalExpressionException {
        List<AlarmMessage> alarmMessages = checkBesideTrend(
            "sum(endpoint_percent < 75) >= 1 && sum(increase(endpoint_cpm, 5) > 0) >= 1", 7, 1);
        Assertions.assertEquals(1, alarmMessages.size());
        JsonObject snapshot = alarmMessages.get(0).getMqeMetricsSnapshot();
        Assertions.assertEquals(5, countSnapshotValues(snapshot, "endpoint_percent"));
        // the trend is calculated from the values of the whole window
        Assertions.assertEquals(10, countSnapshotValues(snapshot, "endpoint_cpm"));

        // the same metric in and outside the trend keeps the values of the trend, whichever comes first
        for (String expression : List.of(
            "sum(increase(endpoint_cpm, 5) > 0) >= 1 && sum(endpoint_cpm > 100) >= 1",
            "sum(endpoint_cpm > 100) >= 1 && sum(increase(endpoint_cpm, 5) > 0) >= 1")) {
            alarmMessages = checkBesideTrend(expression);
            Assertions.assertEquals(1, alarmMessages.size());
            Assertions.assertEquals(
                10, countSnapshotValues(alarmMessages.get(0).getMqeMetricsSnapshot(), "endpoint_cpm"));
        }
    }

    @Test
    public void testNoAlarmWithTrendAfterMetricsStop() throws IllegalExpressionException {
        RunningRule runningRule = createBesideTrendRule(
            "sum(endpoint_percent) < 10 || sum(increase(endpoint_cpm, 5) > 1000) >= 1");

        DateTime now = DateTime.now();
        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(now.getMillis()), 70));
        RunningRule.Window window = getWindow(runningRule, 123);
        // the window has values for 5 minutes more than the period
        for (int minutes = 0; minutes <= 10; minutes++) {
            runningRule.moveTo(now.plusMinutes(minutes).toLocalDateTime());
            Assertions.assertEquals(0, runningRule.check().size());
            // the snapshot is of the current data, there is none after the period
            Assertions.assertEquals(minutes >= 5, window.getMqeMetricsSnapshot() == null);
        }
    }

    @Test
    public void testLabelStoppedBeforePeriodIsNotSorted() throws IllegalExpressionException {
        Assertions.assertEquals(1, checkLabelStoppedBeforePeriod(
            "sum(sort_values(endpoint_multiple_values, 1, asc, avg)) > 10 && sum(increase(endpoint_cpm, 5) > 0) >= 1"
        ).size());
    }

    @Test
    public void testSelectedLabelStoppedBeforePeriodIsNotMatched() throws IllegalExpressionException {
        // the selected label has no value in the period
        Assertions.assertEquals(0, checkLabelStoppedBeforePeriod(
            "sum(endpoint_multiple_values{p='50'}) < 1 && sum(increase(endpoint_cpm, 5) > 0) >= 1").size());
    }

    @Test
    public void testTrendLabelStoppedBeforePeriodIsNotMatched() throws IllegalExpressionException {
        // the trend has the same labels as the metric beside it
        Assertions.assertEquals(0, checkLabelStoppedBeforePeriod(
            "sum(increase(endpoint_multiple_values, 5)) < 1 && sum(endpoint_multiple_values) > 1000").size());
        // the label which still reports is evaluated in both
        Assertions.assertEquals(1, checkLabelStoppedBeforePeriod(
            "sum(increase(endpoint_multiple_values, 5)) < 1 && sum(endpoint_multiple_values) >= 100").size());
    }

    @Test
    public void testBaselineLabelStoppedBeforePeriodIsNotMatched() throws IllegalExpressionException {
        // the prediction of the hour before the period has one label more
        BaselineQueryService baselineQueryService = mock(BaselineQueryService.class);
        when(baselineQueryService.queryPredictMetricsFromCache(any(), any())).thenAnswer(invocation -> {
            List<PredictServiceMetrics.PredictLabelValue> labels = Lists.newArrayList(predictLabel("99"));
            if (invocation.getArgument(1).equals("2026010109")) {
                labels.add(predictLabel("50"));
            }
            return Map.of("endpoint_multiple_values",
                PredictServiceMetrics.PredictMetricsValue.builder().labeledValue(labels).build());
        });
        ModuleManager moduleManager = mock(ModuleManager.class);
        ModuleProviderHolder providerHolder = mock(ModuleProviderHolder.class);
        ModuleServiceHolder serviceHolder = mock(ModuleServiceHolder.class);
        when(moduleManager.find(AIPipelineModule.NAME)).thenReturn(providerHolder);
        when(providerHolder.provider()).thenReturn(serviceHolder);
        when(serviceHolder.getService(BaselineQueryService.class)).thenReturn(baselineQueryService);

        Assertions.assertEquals(0, checkBaseline(
            "sum(baseline(endpoint_multiple_values, value)) < 1 && sum(increase(endpoint_cpm, 5) > 0) >= 1",
            moduleManager));
        Assertions.assertEquals(1, checkBaseline(
            "sum(baseline(endpoint_multiple_values, value)) == 500 && sum(increase(endpoint_cpm, 5) > 0) >= 1",
            moduleManager));
    }

    private int checkBaseline(String expression, ModuleManager moduleManager) throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(moduleManager);
        alarmRule.setAlarmRuleName("baseline_beside_trend_rule");
        alarmRule.setExpression(expression);
        alarmRule.setPeriod(5);
        alarmRule.setMessage("");
        alarmRule.setTags(new HashMap<>());
        RunningRule runningRule = new RunningRule(alarmRule, moduleManager);
        // the period starts at 10:00
        runningRule.in(getMetaInAlarm(123, "endpoint_cpm"), getMetrics(202601011004L, 200));
        runningRule.in(getMetaInAlarm(123, "endpoint_cpm"), getMetrics(202601010959L, 100));
        return getAlarmFiringMessageList(runningRule.check()).size();
    }

    private PredictServiceMetrics.PredictLabelValue predictLabel(String percentile) {
        return PredictServiceMetrics.PredictLabelValue
            .builder()
            .labels(Map.of("p", percentile))
            .value(PredictServiceMetrics.PredictSingleValue.builder().value(100).build())
            .build();
    }

    /**
     * Check a rule whose period is 5 minutes. endpoint_cpm grows from 100 to 200 in the latest 5 minutes,
     * endpoint_multiple_values{p='99'} is 20 at every minute, {p='50'} is 50 until it stops before the period.
     */
    private List<AlarmMessage> checkLabelStoppedBeforePeriod(String expression) throws IllegalExpressionException {
        RunningRule runningRule = createBesideTrendRule(expression);

        DateTime now = DateTime.now();
        runningRule.in(getMetaInAlarm(123, "endpoint_cpm"),
            getMetrics(TimeBucket.getMinuteTimeBucket(now.getMillis()), 200));
        runningRule.in(getMetaInAlarm(123, "endpoint_cpm"),
            getMetrics(TimeBucket.getMinuteTimeBucket(now.minusMinutes(5).getMillis()), 100));
        for (int minutes = 9; minutes >= 0; minutes--) {
            runningRule.in(getMetaInAlarm(123, "endpoint_multiple_values"), getLabeledValueMetrics(
                TimeBucket.getMinuteTimeBucket(now.minusMinutes(minutes).getMillis()),
                minutes >= 5 ? "{p=99},20|{p=50},50" : "{p=99},20"));
        }
        return getAlarmFiringMessageList(runningRule.check());
    }

    @Test
    public void testLabeledMetricBesideTrendIsEvaluatedInPeriod() throws IllegalExpressionException {
        String expression =
            "sum(endpoint_multiple_values{p='99'} > 10) >= 2 && sum(increase(endpoint_cpm, 5) > 0) >= 1";
        Assertions.assertEquals(0, checkBesideTrend(expression, 7, 1).size());
        Assertions.assertEquals(1, checkBesideTrend(expression, 4, 1).size());
    }

    /**
     * Check a rule whose period is 5 minutes. endpoint_cpm grows from 100 to 200 in the latest 5 minutes,
     * endpoint_percent is 70 and endpoint_multiple_values{p='99'} is 20 at each of the given minutes.
     */
    private List<AlarmMessage> checkBesideTrend(String expression,
                                                int... minutesAgo) throws IllegalExpressionException {
        RunningRule runningRule = createBesideTrendRule(expression);

        DateTime now = DateTime.now();
        runningRule.in(getMetaInAlarm(123, "endpoint_cpm"),
            getMetrics(TimeBucket.getMinuteTimeBucket(now.getMillis()), 200));
        runningRule.in(getMetaInAlarm(123, "endpoint_cpm"),
            getMetrics(TimeBucket.getMinuteTimeBucket(now.minusMinutes(5).getMillis()), 100));
        for (int minutes : minutesAgo) {
            long timeBucket = TimeBucket.getMinuteTimeBucket(now.minusMinutes(minutes).getMillis());
            runningRule.in(getMetaInAlarm(123), getMetrics(timeBucket, 70));
            runningRule.in(getMetaInAlarm(123, "endpoint_multiple_values"),
                getLabeledValueMetrics(timeBucket, "{p=99},20"));
        }
        return getAlarmFiringMessageList(runningRule.check());
    }

    private RunningRule createBesideTrendRule(String expression) throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("beside_trend_rule");
        alarmRule.setExpression(expression);
        alarmRule.setPeriod(5);
        alarmRule.setMessage("");
        alarmRule.setTags(new HashMap<>());
        return new RunningRule(alarmRule, null);
    }

    private int countSnapshotValues(JsonObject snapshot, String metricName) {
        return JsonParser.parseString(snapshot.get(metricName).getAsString())
                         .getAsJsonArray().get(0)
                         .getAsJsonObject().getAsJsonArray("values")
                         .size();
    }

    private void multipleMetricsAlarm(String expression, int alarmMsgSize) throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression(expression);
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.getIncludeMetrics().add("endpoint_cpm");
        alarmRule.setPeriod(15);
        alarmRule.setMessage("Successful rate of endpoint {name} is lower than 75% and cpm is lower than 100");
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});
        RunningRule runningRule = new RunningRule(alarmRule, null);
        DateTime startTime = DateTime.now();
        long timeInPeriod1 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(6).getMillis());
        long timeInPeriod2 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(4).getMillis());
        long timeInPeriod3 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(2).getMillis());

        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod1, 70));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod2, 71));
        runningRule.in(getMetaInAlarm(123, "endpoint_cpm"), getMetrics(timeInPeriod1, 50));
        runningRule.in(getMetaInAlarm(123, "endpoint_cpm"), getMetrics(timeInPeriod2, 99));

        List<AlarmMessage> alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(0, alarmMessages.size());

        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod3, 74));
        runningRule.in(getMetaInAlarm(123, "endpoint_cpm"), getMetrics(timeInPeriod3, 60));

        alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(alarmMsgSize, alarmMessages.size());
    }

    @Test
    public void testNoAlarm() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression("sum(endpoint_percent > 75) >= 3");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(15);
        //alarmRule.setSilencePeriod(0);
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});
        RunningRule runningRule = new RunningRule(alarmRule, null);

        final boolean[] isAlarm = {false};
        AlarmCallback assertCallback = new AlarmCallback() {
            @Override
            public void doAlarm(List<AlarmMessage> alarmMessage) {
                isAlarm[0] = true;
            }

            @Override
            public void doAlarmRecovery(List<AlarmMessage> alarmResolvedMessages) {
                isAlarm[0] = false;
            }
        };
        LinkedList<AlarmCallback> callbackList = new LinkedList<>();
        callbackList.add(assertCallback);

        DateTime startTime = DateTime.now();
        long timeInPeriod1 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(7).getMillis());
        long timeInPeriod2 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(5).getMillis());
        long timeInPeriod3 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(3).getMillis());
        long timeInPeriod4 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(9).getMillis());
        long timeInPeriod5 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(1).getMillis());

        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod1, 70));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod2, 71));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod3, 74));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod4, 90));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod5, 95));

        // check at startTime - 1
        Assertions.assertEquals(0, getAlarmFiringMessageList(runningRule.check()).size());

        // check at startTime
        runningRule.moveTo(startTime.toLocalDateTime());
        Assertions.assertEquals(0, getAlarmFiringMessageList(runningRule.check()).size());

        // check at startTime + 1
        runningRule.moveTo(startTime.plusMinutes(1).toLocalDateTime());
        Assertions.assertEquals(0, getAlarmFiringMessageList(runningRule.check()).size());
    }

    @Test
    public void testSilence() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression("sum(endpoint_percent < 75) >= 3");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(15);
        alarmRule.setSilencePeriod(2);
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});
        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();
        long timeInPeriod1 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(6).getMillis());
        long timeInPeriod2 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(4).getMillis());
        long timeInPeriod3 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(2).getMillis());

        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod1, 70));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod2, 71));

        // check at startTime - 4
        Assertions.assertEquals(0, getAlarmFiringMessageList(runningRule.check()).size()); //check matches, no alarm

        // check at startTime
        runningRule.moveTo(startTime.toLocalDateTime());
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod3, 74));
        Assertions.assertEquals(1, getAlarmFiringMessageList(runningRule.check()).size()); //alarm

        // check at starTime + 1
        runningRule.moveTo(startTime.plusMinutes(1).toLocalDateTime());
        Assertions.assertEquals(0, getAlarmFiringMessageList(runningRule.check()).size()); //silence, no alarm
        Assertions.assertEquals(0, getAlarmFiringMessageList(runningRule.check()).size()); //silence, no alarm
        Assertions.assertNotEquals(0, getAlarmFiringMessageList(runningRule.check()).size()); //alarm
        Assertions.assertEquals(0, getAlarmFiringMessageList(runningRule.check()).size()); //silence, no alarm
        Assertions.assertEquals(0, getAlarmFiringMessageList(runningRule.check()).size()); //silence, no alarm
        Assertions.assertNotEquals(0, getAlarmFiringMessageList(runningRule.check()).size()); //alarm
    }

    @Test
    public void testRecoverObservation() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression("sum(endpoint_percent < 75) >= 3");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(15);
        alarmRule.setRecoveryObservationPeriod(2);
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});
        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();
        long timeInPeriod1 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(6).getMillis());
        long timeInPeriod2 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(4).getMillis());
        long timeInPeriod3 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(2).getMillis());

        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod1, 70));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod2, 71));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod3, 74));
        runningRule.moveTo(startTime.toLocalDateTime());
        Assertions.assertEquals(1, getAlarmFiringMessageList(runningRule.check()).size()); //alarm
        runningRule.moveTo(startTime.plusMinutes(8).toLocalDateTime());
        Assertions.assertEquals(0, getAlarmRecoveryMessageList(runningRule.check()).size()); //no recovery
        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(9).getMillis()), 90));
        runningRule.moveTo(startTime.plusMinutes(9).toLocalDateTime());
        Assertions.assertEquals(0, getAlarmRecoveryMessageList(runningRule.check()).size()); //recoverObserving
        Assertions.assertEquals(0, getAlarmRecoveryMessageList(runningRule.check()).size()); //recoverObserving
        Assertions.assertEquals(1, getAlarmRecoveryMessageList(runningRule.check()).size()); //recovered
    }

    @Test
    public void testRecover() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression("sum(endpoint_percent < 75) >= 3");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(15);
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});
        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();
        long timeInPeriod1 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(6).getMillis());
        long timeInPeriod2 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(4).getMillis());
        long timeInPeriod3 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(2).getMillis());

        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod1, 70));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod2, 71));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod3, 74));
        runningRule.moveTo(startTime.toLocalDateTime());
        Assertions.assertEquals(1, getAlarmFiringMessageList(runningRule.check()).size()); //alarm
        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(9).getMillis()), 90));
        runningRule.moveTo(startTime.plusMinutes(9).toLocalDateTime());
        Assertions.assertEquals(1, getAlarmRecoveryMessageList(runningRule.check()).size()); //recovery
    }

    @Test
    public void testNoRecoveryAfterMetricsStop() throws IllegalExpressionException {
        // The only values, of the minutes 0 to 2, leave the window one by one. It is empty at the minute 7.
        // Matches until the last value leaves.
        assertNoRecoveryAfterMetricsStop("sum(endpoint_percent < 75) >= 1", 0, 0, 7);
        assertNoRecoveryAfterMetricsStop("avg(endpoint_percent) < 75", 3, 0, 2);
        // False from the minute 5, when the window still has values.
        assertNoRecoveryAfterMetricsStop("sum(endpoint_percent < 75) >= 3", 0, 0, 3);
        assertNoRecoveryAfterMetricsStop("sum(endpoint_percent < 75) >= 3", 1, 0, 2);
        assertNoRecoveryAfterMetricsStop("sum(endpoint_percent < 75) >= 3", 0, 1, 3);
        // The additional minutes of the trend keep the window for longer than the period.
        assertNoRecoveryAfterMetricsStop("sum(abs(increase(endpoint_percent,2)) >= 0) >= 1", 0, 0, 5);
    }

    private void assertNoRecoveryAfterMetricsStop(final String expression,
                                                  final int silencePeriod,
                                                  final int recoveryObservationPeriod,
                                                  final int expectedFirings) throws IllegalExpressionException {
        final RunningRule runningRule = createEndpointPercentRule(expression, 5, silencePeriod, recoveryObservationPeriod);
        final DateTime now = DateTime.now();
        int firings = 0;
        int minute = 0;
        do {
            if (minute <= 2) {
                reportEndpointPercent(runningRule, now.plusMinutes(minute), 70);
            }
            runningRule.moveTo(now.plusMinutes(minute).toLocalDateTime());
            final List<AlarmMessage> messages = runningRule.check();
            firings += getAlarmFiringMessageList(messages).size();
            Assertions.assertEquals(0, getAlarmRecoveryMessageList(messages).size(),
                                    expression + " recovers at minute " + minute);
            minute++;
        }
        while (!runningRule.getWindows().isEmpty() && minute < 20);
        Assertions.assertTrue(runningRule.getWindows().isEmpty(), "The window is removed although its alarm is open");
        Assertions.assertEquals(expectedFirings, firings, expression);
    }

    @Test
    public void testRecoverWithTheFirstHealthyValueAfterAGap() throws IllegalExpressionException {
        // The values of the minutes 0 to 2 match. The expression is false from the minute 5.
        final RunningRule runningRule = createEndpointPercentRule("sum(endpoint_percent < 75) >= 3", 5, 0, 0);
        final DateTime now = DateTime.now();
        for (int minute = 0; minute <= 7; minute++) {
            if (minute <= 2) {
                reportEndpointPercent(runningRule, now.plusMinutes(minute), 70);
            }
            if (minute == 6) {
                reportEndpointPercent(runningRule, now.plusMinutes(minute), 90);
            }
            runningRule.moveTo(now.plusMinutes(minute).toLocalDateTime());
            Assertions.assertEquals(minute == 6 ? 1 : 0, getAlarmRecoveryMessageList(runningRule.check()).size(),
                                    "Recovery at minute " + minute);
        }
    }

    @Test
    public void testLateValueOfAnEarlierMinuteIsNoRecovery() throws IllegalExpressionException {
        final RunningRule runningRule = createEndpointPercentRule("sum(endpoint_percent < 75) >= 2", 3, 0, 0);
        final DateTime now = DateTime.now();
        reportEndpointPercent(runningRule, now, 70);
        reportEndpointPercent(runningRule, now.plusMinutes(2), 70);
        runningRule.moveTo(now.plusMinutes(2).toLocalDateTime());
        Assertions.assertEquals(1, getAlarmFiringMessageList(runningRule.check()).size());

        // Healthy, but older than the latest value that matched.
        reportEndpointPercent(runningRule, now.plusMinutes(1), 90);
        runningRule.moveTo(now.plusMinutes(3).toLocalDateTime());
        Assertions.assertTrue(runningRule.check().isEmpty());
        reportEndpointPercent(runningRule, now.plusMinutes(4), 90);
        runningRule.moveTo(now.plusMinutes(4).toLocalDateTime());
        Assertions.assertEquals(1, getAlarmRecoveryMessageList(runningRule.check()).size());
    }

    @Test
    public void testLateValueBeforeThePeriodIsNoRecovery() throws IllegalExpressionException {
        assertNoRecoveryWithALateValueBeforeThePeriod(false);
        assertNoRecoveryWithALateValueBeforeThePeriod(true);
    }

    private void assertNoRecoveryWithALateValueBeforeThePeriod(
        final boolean addedBeforeTheMove) throws IllegalExpressionException {
        // The window has 2 more minutes for the trend before the period of 1 minute.
        final RunningRule runningRule = createEndpointPercentRule("sum(abs(increase(endpoint_percent,2)) >= 0) >= 1", 1, 0, 0);
        final DateTime now = DateTime.now();
        for (int minute = 0; minute <= 2; minute++) {
            reportEndpointPercent(runningRule, now.plusMinutes(minute), 70);
        }
        runningRule.moveTo(now.plusMinutes(2).toLocalDateTime());
        Assertions.assertEquals(1, getAlarmFiringMessageList(runningRule.check()).size());

        // The value of the minute 3 comes after the check of this minute.
        runningRule.moveTo(now.plusMinutes(3).toLocalDateTime());
        Assertions.assertTrue(runningRule.check().isEmpty());
        if (addedBeforeTheMove) {
            reportEndpointPercent(runningRule, now.plusMinutes(3), 70);
        }
        runningRule.moveTo(now.plusMinutes(4).toLocalDateTime());
        if (!addedBeforeTheMove) {
            reportEndpointPercent(runningRule, now.plusMinutes(3), 70);
        }
        // The period is the minute 4. The value of the minute 3 is newer, but the expression isn't calculated for it.
        Assertions.assertTrue(runningRule.check().isEmpty(), "Added before the move: " + addedBeforeTheMove);
    }

    @Test
    public void testRecoverWhenMetricsStopDuringTheObservation() throws IllegalExpressionException {
        // The value of the minute 1 makes the expression false. The observation goes on without new values.
        final RunningRule runningRule = createEndpointPercentRule("avg(endpoint_percent) < 75", 5, 0, 2);
        final DateTime now = DateTime.now();
        for (int minute = 0; minute <= 3; minute++) {
            if (minute <= 1) {
                reportEndpointPercent(runningRule, now.plusMinutes(minute), minute == 0 ? 70 : 90);
            }
            runningRule.moveTo(now.plusMinutes(minute).toLocalDateTime());
            Assertions.assertEquals(minute == 3 ? 1 : 0, getAlarmRecoveryMessageList(runningRule.check()).size(),
                                    "Recovery at minute " + minute);
        }
    }

    @Test
    public void testAlarmStaysOpenDuringAGap() throws IllegalExpressionException {
        assertFiringsWithAGap(0, List.of(2, 3, 4, 6, 7));
        // The silence goes on during the gap.
        assertFiringsWithAGap(4, List.of(2, 7));
    }

    /**
     * The expression is true from the minute 2 to 4, false at the minute 5 without a new value, and true again with the
     * value of the minute 6.
     */
    private void assertFiringsWithAGap(final int silencePeriod,
                                       final List<Integer> expectedFirings) throws IllegalExpressionException {
        final RunningRule runningRule = createEndpointPercentRule(
            "sum(endpoint_percent < 75) >= 2", 5, silencePeriod, 0);
        final List<Integer> firings = new ArrayList<>();
        final DateTime now = DateTime.now();
        for (int minute = 0; minute <= 7; minute++) {
            if (minute == 0 || minute == 2 || minute >= 6) {
                reportEndpointPercent(runningRule, now.plusMinutes(minute), 70);
            }
            runningRule.moveTo(now.plusMinutes(minute).toLocalDateTime());
            final List<AlarmMessage> messages = runningRule.check();
            if (!getAlarmFiringMessageList(messages).isEmpty()) {
                firings.add(minute);
            }
            Assertions.assertEquals(0, getAlarmRecoveryMessageList(messages).size(), "Recovery at minute " + minute);
        }
        Assertions.assertEquals(expectedFirings, firings);
    }

    private RunningRule createEndpointPercentRule(final String expression,
                                                  final int period,
                                                  final int silencePeriod,
                                                  final int recoveryObservationPeriod) throws IllegalExpressionException {
        final AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression(expression);
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(period);
        alarmRule.setSilencePeriod(silencePeriod);
        alarmRule.setRecoveryObservationPeriod(recoveryObservationPeriod);
        alarmRule.setTags(Collections.emptyMap());
        return new RunningRule(alarmRule, null);
    }

    private void reportEndpointPercent(final RunningRule runningRule, final DateTime time, final int value) {
        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(time.getMillis()), value));
    }

    @Test
    public void testWindowWithoutAlarmIsRemovedAfterMetricsStop() throws IllegalExpressionException {
        final AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression("sum(endpoint_percent < 75) >= 1");
        alarmRule.setPeriod(3);
        alarmRule.setTags(Collections.emptyMap());
        final RunningRule runningRule = new RunningRule(alarmRule, null);

        final DateTime now = DateTime.now();
        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(now.getMillis()), 80));
        for (int minute = 0; minute <= 3; minute++) {
            runningRule.moveTo(now.plusMinutes(minute).toLocalDateTime());
            Assertions.assertTrue(runningRule.check().isEmpty());
            Assertions.assertEquals(minute == 3, runningRule.getWindows().isEmpty());
        }
    }

    @Test
    public void testExclude() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression("sum(endpoint_percent < 75) >= 3");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(15);
        alarmRule.setMessage("Successful rate of endpoint {name} is lower than 75%");
        alarmRule.setExcludeNames(Lists.newArrayList("Service_123"));
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});
        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();
        long timeInPeriod1 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(6).getMillis());
        long timeInPeriod2 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(4).getMillis());
        long timeInPeriod3 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(2).getMillis());

        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod1, 70));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod2, 71));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod3, 74));

        // check at startTime - 2
        Assertions.assertEquals(0, getAlarmFiringMessageList(runningRule.check()).size());

        // check at startTime
        runningRule.moveTo(startTime.toLocalDateTime());
        Assertions.assertEquals(0, getAlarmFiringMessageList(runningRule.check()).size());

        // check at startTime + 1
        runningRule.moveTo(startTime.plusMinutes(1).toLocalDateTime());
        Assertions.assertEquals(0, getAlarmFiringMessageList(runningRule.check()).size());
    }

    @Test
    public void testIncludeNamesRegex() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression("sum(endpoint_percent < 1000) >= 1");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(10);
        alarmRule.setMessage(
                "Response time of service instance {name} is more than 1000ms in 2 minutes of last 10 minutes");
        alarmRule.setIncludeNamesRegex("Service\\_1(\\d)+");
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});
        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();
        long timeInPeriod1 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(6).getMillis());
        long timeInPeriod2 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(4).getMillis());
        long timeInPeriod3 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(1).getMillis());

        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod1, 70));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod2, 70));
        runningRule.in(getMetaInAlarm(223), getMetrics(timeInPeriod3, 74));

        // check at startTime - 1
        Assertions.assertEquals(1, getAlarmFiringMessageList(runningRule.check()).size());

        // check at startTime
        runningRule.moveTo(startTime.toLocalDateTime());
        Assertions.assertEquals(1, getAlarmFiringMessageList(runningRule.check()).size());

        // check at startTime + 6
        runningRule.moveTo(startTime.plusMinutes(6).toLocalDateTime());
        Assertions.assertEquals(0, getAlarmFiringMessageList(runningRule.check()).size());
    }

    @Test
    public void testExcludeNamesRegex() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression("sum(endpoint_percent < 1000) >= 1");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(10);
        alarmRule.setMessage(
                "Response time of service instance {name} is more than 1000ms in 2 minutes of last 10 minutes");
        alarmRule.setExcludeNamesRegex("Service\\_2(\\d)+");
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});
        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();
        long timeInPeriod1 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(6).getMillis());
        long timeInPeriod2 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(4).getMillis());
        long timeInPeriod3 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(1).getMillis());

        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod1, 70));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeInPeriod2, 70));
        runningRule.in(getMetaInAlarm(223), getMetrics(timeInPeriod3, 74));

        // check at startTime - 1
        Assertions.assertEquals(1, getAlarmFiringMessageList(runningRule.check()).size());

        // check at startTime
        runningRule.moveTo(startTime.toLocalDateTime());
        Assertions.assertEquals(1, getAlarmFiringMessageList(runningRule.check()).size());

        // check at startTime + 6
        runningRule.moveTo(startTime.plusMinutes(6).toLocalDateTime());
        Assertions.assertEquals(0, getAlarmFiringMessageList(runningRule.check()).size());
    }

    @Test
    public void testBoolOpWithLabelsOfOneMetricOnly() throws IllegalExpressionException {
        String and = "sum(endpoint_labeled) > 100 && sum(endpoint_multiple_values) > 10";
        // no label matches both sides, whether the second metric has the label a or not
        Assertions.assertEquals(0, checkTwoLabeledMetrics(and, "{group=a},200|{group=b},200", "{group=a},0|{group=b},5"));
        Assertions.assertEquals(0, checkTwoLabeledMetrics(and, "{group=a},200|{group=b},200", "{group=b},5"));
        Assertions.assertEquals(0, checkTwoLabeledMetrics(and, "{group=a},200", null));
        Assertions.assertEquals(1, checkTwoLabeledMetrics(and, "{group=a},200|{group=b},200", "{group=b},50"));

        String or = "sum(endpoint_labeled) > 100 || sum(endpoint_multiple_values) > 10";
        Assertions.assertEquals(1, checkTwoLabeledMetrics(or, "{group=a},200", "{group=b},5"));
        Assertions.assertEquals(1, checkTwoLabeledMetrics(or, "{group=a},1", "{group=b},50"));
        Assertions.assertEquals(1, checkTwoLabeledMetrics(or, null, "{group=b},50"));
        Assertions.assertEquals(0, checkTwoLabeledMetrics(or, "{group=a},1", "{group=b},5"));
        // the selected label does not exist
        String selected = "sum(endpoint_multiple_values{group='c'}) > 10";
        Assertions.assertEquals(1, checkTwoLabeledMetrics(
            "sum(endpoint_cpm) >= 1 || " + selected, "{group=a},1", "{group=b},50"));
        Assertions.assertEquals(0, checkTwoLabeledMetrics(
            "sum(endpoint_cpm) >= 1 && " + selected, "{group=a},1", "{group=b},50"));
    }

    @Test
    public void testBoolOpWithALabeledMetricWithoutData() throws IllegalExpressionException {
        // avg() of no data has no value, unlike sum()
        Assertions.assertEquals(1, checkTwoLabeledMetrics(
            "avg(endpoint_labeled) > 100 || avg(endpoint_multiple_values) > 10", null, "{group=b},50"));
        Assertions.assertEquals(1, checkTwoLabeledMetrics(
            "avg(endpoint_multiple_values) > 10 || avg(endpoint_labeled) > 100", null, "{group=b},50"));
        Assertions.assertEquals(0, checkTwoLabeledMetrics(
            "avg(endpoint_labeled) > 100 && avg(endpoint_multiple_values) > 10", null, "{group=b},50"));
        // the metric without data doesn't hide endpoint_cpm from the labels of the other metric
        String nested = "(avg(endpoint_labeled) > 100 || avg(endpoint_cpm) >= 1) && avg(endpoint_multiple_values) > 10";
        Assertions.assertEquals(1, checkTwoLabeledMetrics(nested, null, "{group=b},50"));
        Assertions.assertEquals(0, checkTwoLabeledMetrics(nested, null, "{group=b},5"));
        // sum() of no data is 0, for a labeled metric too
        String none = "sum(endpoint_labeled) < 1 && sum(endpoint_multiple_values) > 10";
        Assertions.assertEquals(1, checkTwoLabeledMetrics(none, null, "{group=b},50"));
        Assertions.assertEquals(0, checkTwoLabeledMetrics(none, null, "{group=b},5"));
        // it is still a labeled result for the operations on labels
        for (String metric : List.of("endpoint_labeled", "endpoint_multiple_values{group='c'}")) {
            Assertions.assertEquals(1, checkTwoLabeledMetrics(
                "sum(aggregate_labels((" + metric + " > 100 || endpoint_cpm >= 1), sum)) >= 1", null, "{group=b},50"));
        }
    }

    @Test
    public void testBoolOpOfASingleValueWithASeries() throws IllegalExpressionException {
        // the result is the series of endpoint_cpm for the label a
        Assertions.assertEquals(1, checkTwoLabeledMetrics(
            "sum((avg(endpoint_labeled) > 0 && endpoint_cpm > 0) * endpoint_labeled) > 0", "{group=a},5", null));
    }

    @Test
    public void testCompareWithLabelsOfOneMetricOnly() throws IllegalExpressionException {
        // the label a has nothing to compare with, its own value 1 is not a match
        Assertions.assertEquals(0, checkTwoLabeledMetrics(
            "avg(endpoint_labeled) > avg(endpoint_multiple_values)", "{group=a},1|{group=b},1", "{group=b},5"));
        Assertions.assertEquals(1, checkTwoLabeledMetrics(
            "avg(endpoint_labeled) > avg(endpoint_multiple_values)", "{group=a},1|{group=b},9", "{group=b},5"));
        // a metric without data has no label to compare with, whether another label of it has data or not
        String less = "sum(endpoint_labeled) < sum(endpoint_multiple_values)";
        Assertions.assertEquals(0, checkTwoLabeledMetrics(less, null, "{group=b},50"));
        Assertions.assertEquals(0, checkTwoLabeledMetrics(less, "{group=a},1", "{group=b},50"));
        Assertions.assertEquals(1, checkTwoLabeledMetrics(less, "{group=b},1", "{group=b},50"));
    }

    @Test
    public void testSeriesWithTheSingleValueOfItsLabel() throws IllegalExpressionException {
        for (String expression : List.of(
            "sum(endpoint_labeled > avg(endpoint_multiple_values)) >= 1",
            "sum(avg(endpoint_multiple_values) < endpoint_labeled) >= 1")) {
            // 200 of the label b is more than 50 of the label a, but not than its own 300
            Assertions.assertEquals(0, checkTwoLabeledMetrics(
                expression, "{group=a},10|{group=b},200", "{group=a},50|{group=b},300"));
            Assertions.assertEquals(1, checkTwoLabeledMetrics(
                expression, "{group=a},10|{group=b},200", "{group=a},50|{group=b},100"));
        }
    }

    @Test
    public void testSeriesWithTheSingleValueOfAMetricWithoutData() throws IllegalExpressionException {
        // endpoint_labeled has no data and so no labels, the result is endpoint_cpm and applies to every label
        for (String expression : List.of(
            "avg(endpoint_labeled) > 0 || endpoint_cpm > 0", "endpoint_cpm > 0 || avg(endpoint_labeled) > 0",
            "sum(endpoint_labeled) + endpoint_cpm", "endpoint_cpm + sum(endpoint_labeled)")) {
            Assertions.assertEquals(1, checkTwoLabeledMetrics(
                "sum((" + expression + ") * endpoint_multiple_values) == 50", null, "{group=b},50"), expression);
        }
        String single = "(avg(endpoint_labeled) > 0 || avg(endpoint_cpm) > 0)";
        String series = "(endpoint_labeled > 0 || endpoint_cpm > 0)";
        Assertions.assertEquals(1, checkTwoLabeledMetrics(
            "sum(" + single + " * endpoint_multiple_values) == 50", null, "{group=b},50"));
        Assertions.assertEquals(1, checkTwoLabeledMetrics(
            "sum(" + series + " * avg(endpoint_multiple_values)) == 50", null, "{group=b},50"));
    }

    @Test
    public void testLogicalOperationReadsAllItsMetrics() throws IllegalExpressionException {
        // the selected label does not exist, so the next expression is taken
        String first = "sum(endpoint_multiple_values{group='c'})";
        Assertions.assertEquals(1, checkTwoLabeledMetrics(
            "view_as_seq(" + first + ", sum(endpoint_cpm)) == 1", null, "{group=b},50"));
        Assertions.assertEquals(1, checkTwoLabeledMetrics(
            "is_present(" + first + ", avg(endpoint_cpm)) == 1", null, "{group=b},50"));
        Assertions.assertEquals(0, checkTwoLabeledMetrics(
            "is_present(" + first + ", avg(endpoint_labeled)) == 1", null, "{group=b},50"));
    }

    @Test
    public void testDivisionByZeroIsNotMatched() throws IllegalExpressionException {
        String expression = "avg(endpoint_labeled / endpoint_multiple_values) > 1";
        Assertions.assertEquals(0, checkTwoLabeledMetrics(expression, "{group=a},5", "{group=a},0"));
        Assertions.assertEquals(0, checkTwoLabeledMetrics(expression, "{group=a},0", "{group=a},0"));
        Assertions.assertEquals(1, checkTwoLabeledMetrics(expression, "{group=a},5", "{group=a},2"));
    }

    @Test
    public void testAndBindsTighterThanOr() throws IllegalExpressionException {
        String expression = "avg(endpoint_cpm) >= 1 || avg(endpoint_cpm) >= 1 && avg(endpoint_cpm) > 100";
        Assertions.assertEquals(1, checkTwoLabeledMetrics(expression, null, null));
        Assertions.assertEquals(0, checkTwoLabeledMetrics(
            "(avg(endpoint_cpm) >= 1 || avg(endpoint_cpm) >= 1) && avg(endpoint_cpm) > 100", null, null));
    }

    @Test
    public void testTrendWithMetric() throws IllegalExpressionException {
        // endpoint_cpm increases by 100 and endpoint_percent is 70 at the latest minute
        Assertions.assertEquals(1, checkBesideTrend("sum(increase(endpoint_cpm, 5) > endpoint_percent) >= 1", 0).size());
        Assertions.assertEquals(0, checkBesideTrend("sum(increase(endpoint_cpm, 5) < endpoint_percent) >= 1", 0).size());
        Assertions.assertEquals(0, checkBesideTrend("sum(increase(endpoint_cpm, 5) > endpoint_percent) >= 1", 1).size());
    }

    /**
     * Check a rule on the latest minute. endpoint_cpm is 1, a null is a metric without data.
     */
    private int checkTwoLabeledMetrics(String expression, String labeled, String multipleValues) throws IllegalExpressionException {
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            "endpoint_labeled", "testColumn", Column.ValueDataType.LABELED_VALUE, 0, Scope.Endpoint.getScopeId());
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("two_labeled_metrics_rule");
        alarmRule.setExpression(expression);
        alarmRule.setPeriod(5);
        alarmRule.setMessage("");
        alarmRule.setTags(new HashMap<>());
        RunningRule runningRule = new RunningRule(alarmRule, null);
        long timeBucket = TimeBucket.getMinuteTimeBucket(DateTime.now().getMillis());
        runningRule.in(getMetaInAlarm(123, "endpoint_cpm"), getMetrics(timeBucket, 1));
        if (labeled != null) {
            runningRule.in(getMetaInAlarm(123, "endpoint_labeled"), getLabeledValueMetrics(timeBucket, labeled));
        }
        if (multipleValues != null) {
            runningRule.in(
                getMetaInAlarm(123, "endpoint_multiple_values"), getLabeledValueMetrics(timeBucket, multipleValues));
        }
        return getAlarmFiringMessageList(runningRule.check()).size();
    }

    private MetaInAlarm getMetaInAlarm(int id) {
        return getMetaInAlarm(id, "endpoint_percent");
    }

    private MetaInAlarm getMetaInAlarm(int id, String metricName) {
        return getMetaInAlarm(id, metricName, Collections.emptyList());
    }

    private MetaInAlarm getMetaInAlarm(int id, String metricName, List<String> layers) {
        return new MetaInAlarm() {
            @Override
            public List<String> getLayers() {
                return layers;
            }

            @Override
            public String getScope() {
                return "SERVICE";
            }

            @Override
            public int getScopeId() {
                return DefaultScopeDefine.SERVICE;
            }

            @Override
            public String getName() {
                return "Service_" + id;
            }

            @Override
            public String getMetricsName() {
                return metricName;
            }

            @Override
            public String getId0() {
                return "" + id;
            }

            @Override
            public String getId1() {
                return Const.EMPTY_STRING;
            }

            @Override
            public boolean equals(Object o) {
                MetaInAlarm target = (MetaInAlarm) o;
                return (id + "").equals(target.getId0());
            }

            @Override
            public int hashCode() {
                return Objects.hash(id);
            }
        };
    }

    private Metrics getMetrics(long timeBucket, int value) {
        MockMetrics mockMetrics = new MockMetrics();
        mockMetrics.setValue(value);
        mockMetrics.setTimeBucket(timeBucket);
        return mockMetrics;
    }

    private Metrics getLabeledValueMetrics(long timeBucket, String values) {
        MockLabeledValueMetrics mockLabeledValueMetrics = new MockLabeledValueMetrics();
        mockLabeledValueMetrics.setValue(new DataTable(values));
        mockLabeledValueMetrics.setTimeBucket(timeBucket);
        return mockLabeledValueMetrics;
    }

    private AlarmEntity getAlarmEntity(int id) {
        MetaInAlarm metaInAlarm = getMetaInAlarm(id);
        return new AlarmEntity(metaInAlarm.getScope(), metaInAlarm.getScopeId(), metaInAlarm.getName(),
                metaInAlarm.getId0(), metaInAlarm.getId1()
        );
    }

    private class MockMetrics extends Metrics implements IntValueHolder {
        private int value;

        @Override
        protected StorageID id0() {
            return null;
        }

        @Override
        public boolean combine(Metrics metrics) {
            return true;
        }

        @Override
        public void calculate() {

        }

        @Override
        public Metrics toHour() {
            return null;
        }

        @Override
        public Metrics toDay() {
            return null;
        }

        @Override
        public int getValue() {
            return value;
        }

        @Override
        public void deserialize(RemoteData remoteData) {

        }

        @Override
        public RemoteData.Builder serialize() {
            return null;
        }

        public void setValue(int value) {
            this.value = value;
        }

        @Override
        public int remoteHashCode() {
            return 0;
        }
    }

    private class MockLabeledValueMetrics extends Metrics implements LabeledValueHolder {

        @Getter
        @Setter
        private DataTable value;

        @Override
        protected StorageID id0() {
            return null;
        }

        @Override
        public boolean combine(Metrics metrics) {
            return true;
        }

        @Override
        public void calculate() {

        }

        @Override
        public Metrics toHour() {
            return null;
        }

        @Override
        public Metrics toDay() {
            return null;
        }

        @Override
        public int remoteHashCode() {
            return 0;
        }

        @Override
        public void deserialize(RemoteData remoteData) {

        }

        @Override
        public RemoteData.Builder serialize() {
            return null;
        }
    }

    private void assertLabeled(AlarmRule alarmRule, String value1, String value2, String value3, int alarmMsgSize) {
        alarmRule.setAlarmRuleName("endpoint_labeled_alarm_rule");
        alarmRule.setPeriod(15);
        alarmRule.setMessage("response percentile of endpoint {name} is lower than expected value");
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});
        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();
        long timeInPeriod1 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(6).getMillis());
        long timeInPeriod2 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(4).getMillis());
        long timeInPeriod3 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(2).getMillis());

        runningRule.in(getMetaInAlarm(123, "endpoint_labeled"), getLabeledValueMetrics(timeInPeriod1, value1));
        runningRule.in(getMetaInAlarm(123, "endpoint_labeled"), getLabeledValueMetrics(timeInPeriod2, value2));

        // check at startTime - 4
        List<AlarmMessage> alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(0, alarmMessages.size());

        // check at startTime
        runningRule.moveTo(startTime.toLocalDateTime());
        runningRule.in(getMetaInAlarm(123, "endpoint_labeled"), getLabeledValueMetrics(timeInPeriod3, value3));
        alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(alarmMsgSize, alarmMessages.size());
    }

    @Test
    public void testAlarmStateMachine_NoSilenceNoRecoveryObservation() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("test_no_silence_no_recovery");
        alarmRule.setExpression("sum(endpoint_percent < 75) >= 2");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(3);
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});
        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();
        long timeBucket1 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(2).getMillis());
        long timeBucket2 = TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(1).getMillis());

        runningRule.in(getMetaInAlarm(123), getMetrics(timeBucket1, 70));
        runningRule.in(getMetaInAlarm(123), getMetrics(timeBucket2, 71));

        runningRule.moveTo(startTime.toLocalDateTime());
        List<AlarmMessage> alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(1, alarmMessages.size(), "Should trigger alarm");

        RunningRule.Window window = getWindow(runningRule, 123);
        RunningRule.Window.AlarmStateMachine stateMachine = window.getStateMachine();
        Assertions.assertEquals(RunningRule.State.FIRING, stateMachine.getCurrentState());

        long timeBucket3 = TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(1).getMillis());
        runningRule.in(getMetaInAlarm(123), getMetrics(timeBucket3, 80));
        runningRule.moveTo(startTime.plusMinutes(1).toLocalDateTime());

        List<AlarmMessage> recoveryMessages = getAlarmRecoveryMessageList(runningRule.check());
        Assertions.assertEquals(1, recoveryMessages.size(), "Should recover immediately");
        Assertions.assertEquals(RunningRule.State.RECOVERED, stateMachine.getCurrentState());

        long timeBucket4 = TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(2).getMillis());
        runningRule.in(getMetaInAlarm(123), getMetrics(timeBucket4, 80));
        runningRule.moveTo(startTime.plusMinutes(2).toLocalDateTime());
        List<AlarmMessage> messages = getAlarmRecoveryMessageList(runningRule.check());
        Assertions.assertEquals(0, messages.size(), "Should be empty");
        Assertions.assertEquals(RunningRule.State.NORMAL, stateMachine.getCurrentState());
    }

    @Test
    public void testAlarmStateMachine_OnlySilencePeriod() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("test_only_silence");
        alarmRule.setExpression("sum(endpoint_percent < 75) >= 1");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(3);
        alarmRule.setSilencePeriod(2);
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});

        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();
        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(2).getMillis()), 70));

        runningRule.moveTo(startTime.toLocalDateTime());
        List<AlarmMessage> alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(1, alarmMessages.size(), "Should trigger alarm");
        RunningRule.Window window = getWindow(runningRule, 123);
        RunningRule.Window.AlarmStateMachine stateMachine = window.getStateMachine();
        Assertions.assertEquals(RunningRule.State.FIRING, stateMachine.getCurrentState());

        runningRule.moveTo(startTime.plusMinutes(1).toLocalDateTime());
        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(1).getMillis()), 72));
        alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(0, alarmMessages.size(), "Should be silenced");
        Assertions.assertEquals(RunningRule.State.SILENCED_FIRING, stateMachine.getCurrentState());

        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(2).getMillis()), 72));
        runningRule.moveTo(startTime.plusMinutes(2).toLocalDateTime());
        alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(0, alarmMessages.size(), "Should be silenced");
        Assertions.assertEquals(RunningRule.State.SILENCED_FIRING, stateMachine.getCurrentState());

        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(3).getMillis()), 80));
        runningRule.moveTo(startTime.plusMinutes(3).toLocalDateTime());
        alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(1, alarmMessages.size(), "Should trigger alarm after silence");
        Assertions.assertEquals(RunningRule.State.FIRING, stateMachine.getCurrentState());

        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(4).getMillis()), 80));
        runningRule.moveTo(startTime.plusMinutes(4).toLocalDateTime());
        alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(0, alarmMessages.size(), "Should be silenced");
        Assertions.assertEquals(RunningRule.State.SILENCED_FIRING, stateMachine.getCurrentState());

        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(5).getMillis()), 80));
        runningRule.moveTo(startTime.plusMinutes(5).toLocalDateTime());
        alarmMessages = getAlarmRecoveryMessageList(runningRule.check());
        Assertions.assertEquals(0, alarmMessages.size(), "Should not recover immediately");
        Assertions.assertEquals(RunningRule.State.OBSERVING_RECOVERY, stateMachine.getCurrentState());

        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(6).getMillis()), 80));
        runningRule.moveTo(startTime.plusMinutes(6).toLocalDateTime());
        alarmMessages = getAlarmRecoveryMessageList(runningRule.check());
        Assertions.assertEquals(1, alarmMessages.size(), "Should recover after silence period");
        Assertions.assertEquals(RunningRule.State.RECOVERED, stateMachine.getCurrentState());

        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(7).getMillis()), 80));
        runningRule.moveTo(startTime.plusMinutes(7).toLocalDateTime());
        alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(0, alarmMessages.size(), "Should be normal");
        Assertions.assertEquals(RunningRule.State.NORMAL, stateMachine.getCurrentState());
    }

    @Test
    public void testAlarmStateMachine_OnlyRecoveryObservationPeriod() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("test_only_recovery_observation");
        alarmRule.setExpression("sum(endpoint_percent < 75) >= 1");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(3);
        alarmRule.setRecoveryObservationPeriod(1);
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});

        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();

        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(2).getMillis()), 70));
        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(1).getMillis()), 72));

        runningRule.moveTo(startTime.toLocalDateTime());
        List<AlarmMessage> alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(1, alarmMessages.size(), "Should trigger alarm");
        RunningRule.Window window = getWindow(runningRule, 123);
        RunningRule.Window.AlarmStateMachine stateMachine = window.getStateMachine();
        Assertions.assertEquals(RunningRule.State.FIRING, stateMachine.getCurrentState());

        runningRule.moveTo(startTime.plusMinutes(1).toLocalDateTime());
        alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(1, alarmMessages.size(), "Should trigger alarm");
        Assertions.assertEquals(RunningRule.State.FIRING, stateMachine.getCurrentState());

        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(2).getMillis()), 80));
        runningRule.moveTo(startTime.plusMinutes(2).toLocalDateTime());
        List<AlarmMessage> recoveryMessages = getAlarmRecoveryMessageList(runningRule.check());
        Assertions.assertEquals(0, recoveryMessages.size(), "Should not recover yet");
        Assertions.assertEquals(RunningRule.State.OBSERVING_RECOVERY, stateMachine.getCurrentState());

        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(2).getMillis()), 80));
        runningRule.moveTo(startTime.plusMinutes(2).toLocalDateTime());
        recoveryMessages = getAlarmRecoveryMessageList(runningRule.check());
        Assertions.assertEquals(1, recoveryMessages.size(), "Should recover after observation");
        Assertions.assertEquals(RunningRule.State.RECOVERED, stateMachine.getCurrentState());

        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(3).getMillis()), 80));
        runningRule.moveTo(startTime.plusMinutes(3).toLocalDateTime());
        recoveryMessages = getAlarmRecoveryMessageList(runningRule.check());
        Assertions.assertEquals(0, recoveryMessages.size(), "Should be normal");
        Assertions.assertEquals(RunningRule.State.NORMAL, stateMachine.getCurrentState());
    }

    @Test
    public void testAlarmStateMachine_SilenceGreaterThanRecovery() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("test_silence_gt_recovery");
        alarmRule.setExpression("sum(endpoint_percent < 75) >= 1");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(5);
        alarmRule.setSilencePeriod(3);
        alarmRule.setRecoveryObservationPeriod(2);
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});

        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();

        runningRule.in(getMetaInAlarm(123), getMetrics(
                TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(2).getMillis()), 70));
        RunningRule.Window window = getWindow(runningRule, 123);
        RunningRule.Window.AlarmStateMachine stateMachine = window.getStateMachine();

        runningRule.moveTo(startTime.toLocalDateTime());
        List<AlarmMessage> alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(1, alarmMessages.size());
        Assertions.assertEquals(RunningRule.State.FIRING, stateMachine.getCurrentState());

        for (int i = 0; i <= 3; i++) {
            runningRule.moveTo(startTime.plusMinutes(i).toLocalDateTime());
            runningRule.in(getMetaInAlarm(123), getMetrics(
                    TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(i).getMillis()), 72));

            alarmMessages = getAlarmFiringMessageList(runningRule.check());
            if (i < 3) {
                Assertions.assertEquals(0, alarmMessages.size(), "Should be silenced at minute " + i);
                Assertions.assertEquals(RunningRule.State.SILENCED_FIRING, stateMachine.getCurrentState());
            } else {
                Assertions.assertEquals(1, alarmMessages.size(), "Should fire after silence period");
                Assertions.assertEquals(RunningRule.State.FIRING, stateMachine.getCurrentState());
            }
        }
        for (int i = 0; i <= 3; i++) {
            runningRule.moveTo(startTime.plusMinutes(8 + i).toLocalDateTime());
            runningRule.in(getMetaInAlarm(123), getMetrics(
                    TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(8 + i).getMillis()), 80));
            if (i < 3) {
                List<AlarmMessage> recoveryMessages = getAlarmRecoveryMessageList(runningRule.check());
                Assertions.assertEquals(0, recoveryMessages.size(), "Should not recover immediately");
                Assertions.assertEquals(RunningRule.State.OBSERVING_RECOVERY, stateMachine.getCurrentState());
            } else {
                List<AlarmMessage> recoveryMessages = getAlarmRecoveryMessageList(runningRule.check());
                Assertions.assertEquals(1, recoveryMessages.size(), "Should recover after silence period");
                Assertions.assertEquals(RunningRule.State.RECOVERED, stateMachine.getCurrentState());
            }
        }
        runningRule.moveTo(startTime.plusMinutes(11).toLocalDateTime());
        List<AlarmMessage> recoveryMessages = getAlarmRecoveryMessageList(runningRule.check());
        Assertions.assertEquals(0, recoveryMessages.size(), "Should recover after observation period");
        Assertions.assertEquals(RunningRule.State.NORMAL, stateMachine.getCurrentState());
    }

    @Test
    public void testAlarmStateMachine_SilencedMatchRestartsRecoveryObservation() throws IllegalExpressionException {
        assertRecoveryAfterSilence(RunningRule.State.OBSERVING_RECOVERY, 70, 90, 90, 70, 90, 90, 90);
    }

    @Test
    public void testAlarmStateMachine_ContinuousMatchesDuringSilence() throws IllegalExpressionException {
        assertRecoveryAfterSilence(RunningRule.State.SILENCED_FIRING, 70, 70, 70, 70, 90, 90, 90);
    }

    private void assertRecoveryAfterSilence(final RunningRule.State stateAtMinutesOneAndTwo,
                                            final int... values) throws IllegalExpressionException {
        final AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression("sum(endpoint_percent < 75) >= 1");
        alarmRule.setPeriod(1);
        alarmRule.setSilencePeriod(3);
        alarmRule.setRecoveryObservationPeriod(2);
        alarmRule.setTags(Collections.emptyMap());
        final RunningRule runningRule = new RunningRule(alarmRule, null);
        final RunningRule.State[] expectedStates = {
            RunningRule.State.FIRING, stateAtMinutesOneAndTwo, stateAtMinutesOneAndTwo, RunningRule.State.SILENCED_FIRING,
            RunningRule.State.OBSERVING_RECOVERY, RunningRule.State.OBSERVING_RECOVERY, RunningRule.State.RECOVERED
        };
        for (int minute = 0; minute < expectedStates.length; minute++) {
            runningRule.in(getMetaInAlarm(123), getMetrics(202601011000L + minute, values[minute]));
            final List<AlarmMessage> messages = runningRule.check();
            final RunningRule.State state = getWindow(runningRule, 123).getStateMachine().getCurrentState();
            Assertions.assertEquals(expectedStates[minute], state, "State at minute " + minute);
            Assertions.assertEquals(minute == 0 ? 1 : 0, getAlarmFiringMessageList(messages).size(),
                                    "Firing at minute " + minute);
            Assertions.assertEquals(minute == 6 ? 1 : 0, getAlarmRecoveryMessageList(messages).size(),
                                    "Recovery at minute " + minute);
        }
    }

    @Test
    public void testAlarmStateMachine_RecoveryGreaterThanSilence() throws IllegalExpressionException {
        AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("test_recovery_gt_silence");
        alarmRule.setExpression("sum(endpoint_percent < 75) >= 1");
        alarmRule.getIncludeMetrics().add("endpoint_percent");
        alarmRule.setPeriod(3);
        alarmRule.setSilencePeriod(2);
        alarmRule.setRecoveryObservationPeriod(3);
        alarmRule.setTags(new HashMap<String, String>() {{
            put("key", "value");
        }});

        RunningRule runningRule = new RunningRule(alarmRule, null);

        DateTime startTime = DateTime.now();

        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.minusMinutes(2).getMillis()), 70));

        runningRule.moveTo(startTime.toLocalDateTime());
        List<AlarmMessage> alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(1, alarmMessages.size());
        RunningRule.Window window = getWindow(runningRule, 123);
        RunningRule.Window.AlarmStateMachine stateMachine = window.getStateMachine();
        Assertions.assertEquals(RunningRule.State.FIRING, stateMachine.getCurrentState());

        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(1).getMillis()), 72));
        runningRule.moveTo(startTime.plusMinutes(1).toLocalDateTime());
        alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(0, alarmMessages.size(), "Should be silenced");
        Assertions.assertEquals(RunningRule.State.SILENCED_FIRING, stateMachine.getCurrentState());

        runningRule.moveTo(startTime.plusMinutes(2).toLocalDateTime());
        alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(0, alarmMessages.size(), "Should be silenced");
        Assertions.assertEquals(RunningRule.State.SILENCED_FIRING, stateMachine.getCurrentState());

        runningRule.moveTo(startTime.plusMinutes(3).toLocalDateTime());
        alarmMessages = getAlarmFiringMessageList(runningRule.check());
        Assertions.assertEquals(1, alarmMessages.size(), "Should fire after silence period");
        Assertions.assertEquals(RunningRule.State.FIRING, stateMachine.getCurrentState());

        runningRule.moveTo(startTime.plusMinutes(4).toLocalDateTime());
        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(4).getMillis()), 80));
        List<AlarmMessage> recoveryMessages = getAlarmRecoveryMessageList(runningRule.check());
        Assertions.assertEquals(0, recoveryMessages.size(), "Should not recover immediately");
        Assertions.assertEquals(RunningRule.State.OBSERVING_RECOVERY, stateMachine.getCurrentState());

        runningRule.moveTo(startTime.plusMinutes(5).toLocalDateTime());
        recoveryMessages = getAlarmRecoveryMessageList(runningRule.check());
        Assertions.assertEquals(0, recoveryMessages.size(), "Should still in observation");

        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(6).getMillis()), 80));
        runningRule.moveTo(startTime.plusMinutes(6).toLocalDateTime());
        recoveryMessages = getAlarmRecoveryMessageList(runningRule.check());
        Assertions.assertEquals(0, recoveryMessages.size(), "Should still in observation");

        runningRule.in(getMetaInAlarm(123), getMetrics(TimeBucket.getMinuteTimeBucket(startTime.plusMinutes(7).getMillis()), 80));
        runningRule.moveTo(startTime.plusMinutes(7).toLocalDateTime());
        recoveryMessages = getAlarmRecoveryMessageList(runningRule.check());
        Assertions.assertEquals(1, recoveryMessages.size(), "Should recover after full observation period");
        Assertions.assertEquals(RunningRule.State.RECOVERED, stateMachine.getCurrentState());

        runningRule.moveTo(startTime.plusMinutes(8).toLocalDateTime());
        recoveryMessages = getAlarmRecoveryMessageList(runningRule.check());
        Assertions.assertEquals(0, recoveryMessages.size(), "Should be normal");
        Assertions.assertEquals(RunningRule.State.NORMAL, stateMachine.getCurrentState());
    }

    private RunningRule.Window getWindow(RunningRule runningRule, int entityId) {
        Map<AlarmEntity, RunningRule.Window> windows = runningRule.getWindows();
        AlarmEntity entity = getAlarmEntity(entityId);
        return windows.get(entity);
    }
}
