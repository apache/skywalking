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

package org.apache.skywalking.oap.server.core.alarm.provider.pagerduty;

import com.google.common.hash.Hashing;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.alarm.AlarmHttpDeliveryMetrics;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.apache.skywalking.oap.server.core.alarm.AlarmLogRedactor;
import org.apache.skywalking.oap.server.core.alarm.HttpAlarmCallback;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmHooksType;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmRulesWatcher;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.apache.skywalking.oap.server.library.util.CollectionUtils;
import org.apache.skywalking.oap.server.library.util.StringUtil;

@Slf4j
public class PagerDutyHookCallback extends HttpAlarmCallback {
    private static final Gson GSON = new Gson();

    private final AlarmRulesWatcher alarmRulesWatcher;

    public PagerDutyHookCallback(final AlarmRulesWatcher alarmRulesWatcher, final HttpClient httpClient,
                                 final Duration httpTimeout, final AlarmHttpDeliveryMetrics deliveryMetrics) {
        super(httpClient, httpTimeout, deliveryMetrics, AlarmHooksType.pagerduty.name());
        this.alarmRulesWatcher = alarmRulesWatcher;
    }

    @Override
    protected void doAlarmCallback(List<AlarmMessage> alarmMessages, boolean isRecovery) throws Exception {
        Map<String, PagerDutySettings> settingsMap = alarmRulesWatcher.getPagerDutySettings();
        if (settingsMap == null || settingsMap.isEmpty()) {
            return;
        }

        Map<String, List<AlarmMessage>> groupedMessages = groupMessagesByHook(alarmMessages);
        for (Map.Entry<String, List<AlarmMessage>> entry : groupedMessages.entrySet()) {
            var hookName = entry.getKey();
            var messages = entry.getValue();
            var setting = settingsMap.get(hookName);
            if (setting == null || CollectionUtils.isEmpty(setting.getIntegrationKeys()) || CollectionUtils.isEmpty(
                    messages)) {
                continue;
            }
            String template = getTemplate(isRecovery, setting);
            if (StringUtil.isBlank(template)) {
                continue;
            }
            for (final var integrationKey : setting.getIntegrationKeys()) {
                for (final var alarmMessage : messages) {
                    try {
                        post(
                            hookName,
                            setting.getEventsApiUrl(),
                            getMessageBody(alarmMessage, integrationKey, setting, isRecovery), Map.of()
                        );
                    } catch (Exception e) {
                        log.error(
                            "Failed to send alarm message for hook {} to PagerDuty ({})",
                            hookName, AlarmLogRedactor.redactUrl(setting.getEventsApiUrl()), e
                        );
                    }
                }
            }
        }
    }

    private String getTemplate(boolean isRecovery, PagerDutySettings setting) {
        return isRecovery ? setting.getRecoveryTextTemplate() : setting.getTextTemplate();
    }

    private String getMessageBody(AlarmMessage alarmMessage, String integrationKey, PagerDutySettings setting,
                                  boolean isRecovery) {
        final var body = new JsonObject();
        final var payload = new JsonObject();
        payload.add("summary", new JsonPrimitive(getFormattedMessage(alarmMessage, getTemplate(isRecovery, setting))));
        payload.add("severity", new JsonPrimitive("warning"));
        payload.add("source", new JsonPrimitive("Skywalking"));
        body.add("payload", payload);
        body.add("routing_key", new JsonPrimitive(integrationKey));
        body.add("dedup_key", new JsonPrimitive(getDedupKey(alarmMessage, setting)));
        body.add("event_action", new JsonPrimitive(isRecovery ? "resolve" : "trigger"));

        return GSON.toJson(body);
    }

    /**
     * PagerDuty adds an alarm to the open incident with the same key, and a recovery resolves that incident. An alarm
     * that still fires after the silence period has a new uuid, so the key is made of the rule and the entity. It is
     * hashed because PagerDuty accepts at most 255 characters.
     * <p>
     * A hook without a recovery template never resolves an incident, which would collect all later alarms. It uses the
     * uuid, so that every alarm opens its own incident.
     */
    private String getDedupKey(AlarmMessage alarmMessage, PagerDutySettings setting) {
        if (StringUtil.isBlank(setting.getRecoveryTextTemplate())) {
            return alarmMessage.getUuid();
        }
        final String ruleAndEntity = String.join(
            "|", String.valueOf(alarmMessage.getScopeId()), alarmMessage.getId0(), alarmMessage.getId1(),
            alarmMessage.getRuleName()
        );
        return Hashing.sha256().hashString(ruleAndEntity, StandardCharsets.UTF_8).toString();
    }

    private String getFormattedMessage(AlarmMessage alarmMessage, String textTemplate) {
        return String.format(textTemplate, alarmMessage.getAlarmMessage()
        );
    }
}
