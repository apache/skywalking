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

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.server.core.alarm.AlarmCallback;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.analysis.ServerClock;
import org.apache.skywalking.oap.server.core.analysis.metrics.IntValueHolder;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.analysis.metrics.MetricsMetaInfo;
import org.apache.skywalking.oap.server.core.analysis.metrics.WithMetadata;
import org.apache.skywalking.oap.server.core.query.enumeration.Scope;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.ValueColumnMetadata;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.telemetry.api.CounterMetrics;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.testing.util.ReflectUtil;
import org.joda.time.DateTimeUtils;
import org.joda.time.LocalDateTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Metrics with an implausible time, from the notification to the windows of the rules.
 */
public class IgnoredMetricsTest {
    private static final String METRIC = "endpoint_percent";
    private static final LocalDateTime START = new LocalDateTime(2026, 1, 1, 10, 0);
    private static final int PERIOD = 10;

    private final Clock clock = mock(Clock.class);
    private final CounterMetrics tooNew = mock(CounterMetrics.class);
    private final CounterMetrics tooOld = mock(CounterMetrics.class);

    private AlarmRulesWatcher rulesWatcher;
    private NotifyHandler notifyHandler;
    private MockedStatic<DefaultScopeDefine> scopes;

    @BeforeEach
    public void setUp() throws Exception {
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            METRIC, "testColumn", Column.ValueDataType.COMMON_VALUE, 0, Scope.Endpoint.getScopeId());

        final MetricsCreator metricsCreator = mock(MetricsCreator.class);
        when(metricsCreator.createCounter(eq("alarm_metrics_too_new_total"), any(), any(), any())).thenReturn(tooNew);
        when(metricsCreator.createCounter(eq("alarm_metrics_too_old_total"), any(), any(), any())).thenReturn(tooOld);
        final IgnoredMetricsCounters counters = new IgnoredMetricsCounters(metricsCreator);

        final ModuleManager moduleManager = mock(ModuleManager.class);
        rulesWatcher = new AlarmRulesWatcher(new Rules(), null, moduleManager);
        rulesWatcher.setIgnoredMetricsCounters(counters);
        notifyHandler = new NotifyHandler(
            rulesWatcher, moduleManager, mock(HttpClient.class), Duration.ofSeconds(12),
            AlarmModuleConfig.DEFAULT_GRPC_TIMEOUT_SECONDS, new ServerClock(clock));
        notifyHandler.setIgnoredMetricsCounters(counters);
        loadRules(PERIOD);

        scopes = mockStatic(DefaultScopeDefine.class);
        scopes.when(() -> DefaultScopeDefine.inEndpointCatalog(DefaultScopeDefine.ENDPOINT)).thenReturn(true);
    }

    @AfterEach
    public void tearDown() {
        scopes.close();
        DateTimeUtils.setCurrentMillisSystem();
    }

    @Test
    public void testCountersAreExportedBeforeTheFirstIgnoredMetric() {
        verify(tooNew).inc(0);
        verify(tooOld).inc(0);
    }

    @Test
    public void testMetricFarAheadDoesNotDelayTheAlarm() {
        for (int minute = 0; minute <= 7; minute++) {
            setClock(START.plusMinutes(minute));
            rule().moveTo(START.plusMinutes(minute));
            notifyAt(START.plusMinutes(minute), minute < 5 ? 99 : 50);
            if (minute == 2) {
                notifyAt(START.plusMinutes(62), 99);
            }
            assertEquals(minute == 7 ? 1 : 0, rule().check().size(), "minute " + minute);
        }
        verify(tooNew).inc();
        verify(tooOld, never()).inc();
    }

    @Test
    public void testFirstMetricOfAnEntityIsFarAhead() {
        setClock(START);
        notifyAt(START.plusMinutes(60), 50);
        assertTrue(rule().getWindows().isEmpty());
        verify(tooNew).inc();

        notifyAt(START, 50);
        assertEquals(START, window().getEndTime());
    }

    @Test
    public void testOneMinuteAheadIsAccepted() {
        setClock(START.plusSeconds(59));
        notifyAt(START.plusMinutes(1), 50);
        assertEquals(START.plusMinutes(1), window().getEndTime());

        notifyAt(START.plusMinutes(2), 50);
        assertEquals(START.plusMinutes(1), window().getEndTime());
        verify(tooNew).inc();

        // the same time is only one minute ahead, once the clock is in the next minute
        setClock(START.plusSeconds(60));
        notifyAt(START.plusMinutes(2), 50);
        assertEquals(START.plusMinutes(2), window().getEndTime());
        verify(tooNew).inc();
    }

    @Test
    public void testMetricsOnTimeAreAcceptedDuringASlowHook() throws Exception {
        final CountDownLatch hookEntered = new CountDownLatch(1);
        final CountDownLatch hookReleased = new CountDownLatch(1);
        // AlarmCore checks the rules after the first quarter of a minute only
        setClock(START.plusSeconds(20));
        final Runnable alarmCoreTask = startAlarmCore(new AlarmCallback() {
            @Override
            public void doAlarm(final List<AlarmMessage> alarmMessages) throws Exception {
                hookEntered.countDown();
                hookReleased.await();
            }

            @Override
            public void doAlarmRecovery(final List<AlarmMessage> alarmRecoveryMessages) {
            }
        });
        for (int minute = 1; minute <= 3; minute++) {
            setClock(START.plusMinutes(minute).plusSeconds(20));
            notifyAt(START.plusMinutes(minute), 50);
        }

        final Thread alarmCoreThread = new Thread(alarmCoreTask, "AlarmCore-slow-hook");
        alarmCoreThread.setDaemon(true);
        alarmCoreThread.start();
        try {
            assertTrue(hookEntered.await(10, TimeUnit.SECONDS), "the alarm is sent to the hook");

            // the windows were moved to minute 3 last
            for (int minute = 6; minute <= 7; minute++) {
                setClock(START.plusMinutes(minute).plusSeconds(20));
                notifyAt(START.plusMinutes(minute), 50);
                assertEquals(START.plusMinutes(minute), window().getEndTime());
            }
            verify(tooNew, never()).inc();

            notifyAt(START.plusMinutes(9), 50);
            assertEquals(START.plusMinutes(7), window().getEndTime());
            verify(tooNew).inc();
            assertTrue(alarmCoreThread.isAlive(), "the hook still holds the thread");
        } finally {
            hookReleased.countDown();
        }
        alarmCoreThread.join(TimeUnit.SECONDS.toMillis(10));
        assertFalse(alarmCoreThread.isAlive());
        verify(tooOld, never()).inc();
    }

    @Test
    public void testMetricBeforeTheWindowIsCountedOncePerRule() throws Exception {
        loadRules(PERIOD, PERIOD + 1, PERIOD + 2);
        setClock(START);
        notifyAt(START, 99);

        // in the windows of the two longer periods only
        notifyAt(START.minusMinutes(PERIOD), 50);
        verify(tooOld).inc();

        notifyAt(START.minusMinutes(60), 50);
        verify(tooOld, times(4)).inc();
        verify(tooNew, never()).inc();
    }

    /**
     * Start AlarmCore without its timer.
     *
     * @param hook to send the alarms to
     * @return the task the timer would run
     */
    private Runnable startAlarmCore(final AlarmCallback hook) {
        final ScheduledExecutorService timer = mock(ScheduledExecutorService.class);
        final AlarmCore alarmCore = ReflectUtil.getInternalState(notifyHandler, "core");
        try (MockedStatic<Executors> executors = mockStatic(Executors.class)) {
            executors.when(() -> Executors.newSingleThreadScheduledExecutor(any())).thenReturn(timer);
            alarmCore.start(List.of(hook));
        }
        final ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(timer).scheduleAtFixedRate(task.capture(), anyLong(), anyLong(), any());
        return task.getValue();
    }

    private void loadRules(final int... periods) throws Exception {
        final List<AlarmRule> alarmRules = new ArrayList<>();
        for (final int period : periods) {
            final AlarmRule alarmRule = new AlarmRule(null);
            alarmRule.setAlarmRuleName("endpoint_percent_rule_" + period);
            alarmRule.setExpression("sum(endpoint_percent < 75) >= 3");
            alarmRule.getIncludeMetrics().add(METRIC);
            alarmRule.setPeriod(period);
            alarmRule.setTags(Collections.emptyMap());
            alarmRules.add(alarmRule);
        }
        final Rules rules = new Rules();
        rules.setRules(alarmRules);
        rulesWatcher.notify(rules);
    }

    private RunningRule rule() {
        return rulesWatcher.getRunningContext().values().iterator().next().get(0);
    }

    private RunningRule.Window window() {
        return rule().getWindows().values().iterator().next();
    }

    private void setClock(final LocalDateTime time) {
        final long millis = time.toDateTime().getMillis();
        when(clock.millis()).thenReturn(millis);
        // the time AlarmCore reads
        DateTimeUtils.setCurrentMillisFixed(millis);
    }

    private void notifyAt(final LocalDateTime time, final int value) {
        final String serviceId = IDManager.ServiceID.buildId("service", true);
        final MetricsMetaInfo meta = new MetricsMetaInfo(
            METRIC, DefaultScopeDefine.ENDPOINT, IDManager.EndpointID.buildId(serviceId, "endpoint"));
        final Metrics metrics = mock(
            Metrics.class, withSettings().extraInterfaces(WithMetadata.class, IntValueHolder.class));
        when(metrics.getTimeBucket()).thenReturn(Long.parseLong(time.toString("yyyyMMddHHmm")));
        when(((WithMetadata) metrics).getMeta()).thenReturn(meta);
        when(((IntValueHolder) metrics).getValue()).thenReturn(value);
        notifyHandler.notify(metrics);
    }
}
