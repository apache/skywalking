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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.IntUnaryOperator;
import org.apache.skywalking.oap.server.core.alarm.AlarmCallback;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.apache.skywalking.oap.server.core.alarm.EndpointMetaInAlarm;
import org.apache.skywalking.oap.server.core.analysis.metrics.IntValueHolder;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.query.enumeration.Scope;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.ValueColumnMetadata;
import org.joda.time.DateTimeUtils;
import org.joda.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * The alarm rules when the local time goes back. The minutes are counted from this moment, the minutes before it are
 * negative.
 */
public class AlarmLocalTimeTest {
    private static final String METRIC = "endpoint_percent";
    private static final LocalDateTime CHANGE = new LocalDateTime(2026, 11, 1, 2, 0);

    private final List<Integer> firingMinutes = new ArrayList<>();
    private final List<Integer> recoveryMinutes = new ArrayList<>();
    private int currentMinute;

    @BeforeEach
    public void setUp() {
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            METRIC, "testColumn", Column.ValueDataType.COMMON_VALUE, 0, Scope.Endpoint.getScopeId());
    }

    @AfterEach
    public void tearDown() {
        DateTimeUtils.setCurrentMillisSystem();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2, 10, 30, 60})
    public void testRulesAreCheckedEveryMinute(final int minutesBack) throws Exception {
        run("sum(endpoint_percent < 75) >= 1", 1, 0, minutesBack, minute -> minute >= 5 && minute < 9 ? 50 : 99);
        assertEquals(List.of(5, 6, 7, 8), firingMinutes);
        assertEquals(List.of(9), recoveryMinutes);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 30, 60})
    public void testOpenAlarmRecovers(final int minutesBack) throws Exception {
        run("sum(endpoint_percent < 75) >= 1", 3, 5, minutesBack, minute -> minute == -1 ? 50 : 99);
        assertEquals(List.of(-1), firingMinutes);
        assertEquals(List.of(5), recoveryMinutes);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 30, 60})
    public void testValuesBeforeTheChangeAreCounted(final int minutesBack) throws Exception {
        run("sum(endpoint_percent < 75) >= 3", 5, 20, minutesBack, minute -> minute >= -2 && minute < 9 ? 50 : 99);
        assertEquals(List.of(0), firingMinutes);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 30, 60})
    public void testNoFalseAlarmOfALowerLimit(final int minutesBack) throws Exception {
        // The window is not filled in the first minutes, so they need higher values.
        run("sum(endpoint_percent) < 400", 5, 0, minutesBack, minute -> minute < -70 ? 500 : 99);
        assertEquals(Collections.emptyList(), firingMinutes);
    }

    @Test
    public void testPeriodLongerThanTheRepeatedHour() throws Exception {
        run("sum(endpoint_percent < 75) >= 1", 70, 200, 60, minute -> minute == -1 ? 50 : 99);
        assertEquals(List.of(-1), firingMinutes);
        run("sum(endpoint_percent < 75) >= 40", 70, 200, 60, minute -> minute >= -20 ? 50 : 99);
        assertEquals(List.of(19), firingMinutes);
    }

    /**
     * Run AlarmCore every 10 seconds, from 75 minutes before the local time goes back to 75 minutes after it.
     */
    private void run(final String expression, final int period, final int silencePeriod, final int minutesBack,
                     final IntUnaryOperator values) throws Exception {
        firingMinutes.clear();
        recoveryMinutes.clear();
        final AlarmRule alarmRule = new AlarmRule(null);
        alarmRule.setAlarmRuleName("endpoint_percent_rule");
        alarmRule.setExpression(expression);
        alarmRule.getIncludeMetrics().add(METRIC);
        alarmRule.setPeriod(period);
        alarmRule.setSilencePeriod(silencePeriod);
        alarmRule.setTags(Collections.emptyMap());
        final Rules rules = new Rules();
        rules.setRules(List.of(alarmRule));
        final AlarmCore alarmCore = new AlarmCore(new AlarmRulesWatcher(rules, null, null));

        DateTimeUtils.setCurrentMillisFixed(CHANGE.minusMinutes(76).toDateTime().getMillis());
        final Runnable alarmCoreTask = startAlarmCore(alarmCore);
        for (currentMinute = -75; currentMinute < 75; currentMinute++) {
            final LocalDateTime localTime =
                CHANGE.plusMinutes(currentMinute < 0 ? currentMinute : currentMinute - minutesBack);
            for (int second = 5; second < 60; second += 10) {
                DateTimeUtils.setCurrentMillisFixed(localTime.plusSeconds(second).toDateTime().getMillis());
                alarmCoreTask.run();
                if (second == 5) {
                    addMetric(alarmCore, localTime, values.applyAsInt(currentMinute));
                }
            }
        }
    }

    /**
     * Start AlarmCore without its timer.
     *
     * @return the task the timer would run
     */
    private Runnable startAlarmCore(final AlarmCore alarmCore) {
        final ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
        try (MockedStatic<Executors> executors = mockStatic(Executors.class)) {
            executors.when(() -> Executors.newSingleThreadScheduledExecutor(any())).thenReturn(timer);
            alarmCore.start(List.of(new AlarmCallback() {
                @Override
                public void doAlarm(final List<AlarmMessage> alarmMessages) {
                    firingMinutes.add(currentMinute);
                }

                @Override
                public void doAlarmRecovery(final List<AlarmMessage> alarmRecoveryMessages) {
                    recoveryMinutes.add(currentMinute);
                }
            }));
        }
        final ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(timer).scheduleAtFixedRate(task.capture(), anyLong(), anyLong(), any());
        return task.getValue();
    }

    private void addMetric(final AlarmCore alarmCore, final LocalDateTime time, final int value) {
        final EndpointMetaInAlarm meta = new EndpointMetaInAlarm();
        meta.setMetricsName(METRIC);
        meta.setId("endpoint");
        meta.setName("endpoint");
        meta.setLayers(Collections.emptyList());
        final Metrics metrics = mock(Metrics.class, withSettings().extraInterfaces(IntValueHolder.class));
        when(metrics.getTimeBucket()).thenReturn(Long.parseLong(time.toString("yyyyMMddHHmm")));
        when(((IntValueHolder) metrics).getValue()).thenReturn(value);
        alarmCore.findRunningRule(METRIC).forEach(rule -> rule.in(meta, metrics));
    }
}
