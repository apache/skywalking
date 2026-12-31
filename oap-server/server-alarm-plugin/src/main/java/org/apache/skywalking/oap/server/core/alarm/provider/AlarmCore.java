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

import org.apache.skywalking.oap.server.core.alarm.AlarmCallback;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.apache.skywalking.oap.server.core.alarm.AlarmRecoveryMessage;
import org.joda.time.LocalDateTime;
import org.joda.time.Minutes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Alarm core includes metrics values in certain time windows based on alarm settings. By using its internal timer
 * trigger and the alarm rules to decide whether send the alarm to database and webhook(s)
 */
public class AlarmCore {
    private static final Logger LOGGER = LoggerFactory.getLogger(AlarmCore.class);

    private LocalDateTime lastExecuteTime;
    private AlarmRulesWatcher alarmRulesWatcher;

    AlarmCore(AlarmRulesWatcher alarmRulesWatcher) {
        this.alarmRulesWatcher = alarmRulesWatcher;
    }

    /**
     * Find the running rules by the metrics name.
     *
     * @param metricsName to be found
     * @return the matched running rule list, or null if not found.
     */
    public List<RunningRule> findRunningRule(String metricsName) {
        List<RunningRule> runningRules = new ArrayList<>();
        for (Map.Entry<String, Set<String>> entry : alarmRulesWatcher.getExprMetricsMap().entrySet()) {
            if (entry.getValue().contains(metricsName)) {
                List<RunningRule> found = alarmRulesWatcher.getRunningContext().get(entry.getKey());
                if (found != null) {
                    runningRules.addAll(found);
                }
            }
        }
        return runningRules.size() > 0 ? runningRules : null;
    }

    public void start(List<AlarmCallback> allCallbacks) {
        LocalDateTime now = LocalDateTime.now();
        lastExecuteTime = now;
        Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "AlarmCore")).scheduleAtFixedRate(() -> {
            try {
                final List<AlarmMessage> alarmMessageList = new ArrayList<>(30);
                LocalDateTime checkTime = LocalDateTime.now();
                followLocalTimeBack(checkTime);
                int minutes = Minutes.minutesBetween(lastExecuteTime, checkTime).getMinutes();
                boolean[] hasExecute = new boolean[]{false};
                alarmRulesWatcher.getRunningContext().values().forEach(ruleList -> ruleList.forEach(runningRule -> {
                    if (minutes > 0) {
                        runningRule.moveTo(checkTime);
                        /*
                         * Don't run in the first quarter per min, avoid to trigger false alarm.
                         */
                        if (checkTime.getSecondOfMinute() > 15) {
                            hasExecute[0] = true;
                            alarmMessageList.addAll(runningRule.check());
                        }
                    }
                }));
                // Set the last execute time, and make sure the second is `00`, such as: 18:30:00
                if (hasExecute[0]) {
                    lastExecuteTime = checkTime.withSecondOfMinute(0).withMillisOfSecond(0);
                }

                if (!alarmMessageList.isEmpty()) {
                    List<AlarmMessage> alarmFiringMessageList = getAlarmFiringMessageList(alarmMessageList);
                    List<AlarmMessage> alarmRecoveryMessageList = getAlarmRecoveryMessageList(alarmMessageList);
                    for (AlarmCallback callback : allCallbacks) {
                        try {
                            if (!alarmFiringMessageList.isEmpty()) {
                                callback.doAlarm(alarmFiringMessageList);
                            }
                            if (!alarmRecoveryMessageList.isEmpty()) {
                                callback.doAlarmRecovery(alarmRecoveryMessageList);
                            }
                        } catch (Exception e) {
                            LOGGER.error(e.getMessage(), e);
                        }
                    }
                }
            } catch (Exception e) {
                LOGGER.error(e.getMessage(), e);
            } catch (Throwable e) {
                LOGGER.error(e.getMessage(), e);
            } finally {
                if (LOGGER.isDebugEnabled()) {
                    LOGGER.debug("move to new time and check");
                }
            }
        }, 10, 10, TimeUnit.SECONDS);
    }

    /**
     * The local time goes back when the daylight saving time ends, or when the clock of the OAP server is corrected.
     * Go on from the new local time then, otherwise no rule is checked until it has passed the last execute time again.
     */
    private void followLocalTimeBack(final LocalDateTime checkTime) {
        if (Minutes.minutesBetween(lastExecuteTime, checkTime).getMinutes() >= 0) {
            return;
        }
        final LocalDateTime previousMinute = checkTime.withSecondOfMinute(0).withMillisOfSecond(0).minusMinutes(1);
        LOGGER.info("The local time went back from {} to {}, the alarm rules follow it", lastExecuteTime, checkTime);
        alarmRulesWatcher.getRunningContext().values().forEach(
            ruleList -> ruleList.forEach(runningRule -> runningRule.moveBackTo(previousMinute)));
        lastExecuteTime = previousMinute;
    }

    public static List<AlarmMessage> getAlarmFiringMessageList(List<AlarmMessage> alarmMessageList) {
        return alarmMessageList
                .stream()
                .filter(msg -> !(msg instanceof AlarmRecoveryMessage))
                .collect(Collectors.toList());
    }

    public static List<AlarmMessage> getAlarmRecoveryMessageList(List<AlarmMessage> alarmMessageList) {
        return alarmMessageList
                .stream()
                .filter(msg -> msg instanceof AlarmRecoveryMessage)
                .collect(Collectors.toList());
    }
}
