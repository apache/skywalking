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

package org.apache.skywalking.oap.server.core.alarm.provider.slack;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.alarm.AlarmHttpDeliveryMetrics;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.apache.skywalking.oap.server.core.alarm.AlarmLogRedactor;
import org.apache.skywalking.oap.server.core.alarm.HttpAlarmCallback;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmHooksType;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmRulesWatcher;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.apache.skywalking.oap.server.library.util.CollectionUtils;
import org.apache.skywalking.oap.server.library.util.StringUtil;

/**
 * Use SkyWalking alarm slack webhook API calls a remote endpoints.
 */
@Slf4j
public class SlackhookCallback extends HttpAlarmCallback {
    private static final Gson GSON = new Gson();

    private final AlarmRulesWatcher alarmRulesWatcher;

    public SlackhookCallback(final AlarmRulesWatcher alarmRulesWatcher, final HttpClient httpClient,
                             final Duration httpTimeout, final AlarmHttpDeliveryMetrics deliveryMetrics) {
        super(httpClient, httpTimeout, deliveryMetrics, AlarmHooksType.slack.name());
        this.alarmRulesWatcher = alarmRulesWatcher;
    }

    @Override
    public void doAlarmCallback(List<AlarmMessage> alarmMessages, boolean isRecovery) throws Exception {
        Map<String, SlackSettings> settingsMap = alarmRulesWatcher.getSlackSettings();
        if (settingsMap == null || settingsMap.isEmpty()) {
            return;
        }

        Map<String, List<AlarmMessage>> groupedMessages = groupMessagesByHook(alarmMessages);
        for (Map.Entry<String, List<AlarmMessage>> entry : groupedMessages.entrySet()) {
            var hookName = entry.getKey();
            var messages = entry.getValue();
            var setting = settingsMap.get(hookName);
            if (setting == null || CollectionUtils.isEmpty(setting.getWebhooks()) || CollectionUtils.isEmpty(
                    messages)) {
                continue;
            }
            String template = getTemplate(setting, isRecovery);
            if (StringUtil.isBlank(template)) {
                continue;
            }
            final String body;
            try {
                final var jsonObject = new JsonObject();
                final var jsonElements = new JsonArray();
                for (AlarmMessage item : messages) {
                    jsonElements.add(GSON.fromJson(
                        String.format(template, escapeJsonString(item.getAlarmMessage())), JsonObject.class));
                }
                jsonObject.add("blocks", jsonElements);
                body = GSON.toJson(jsonObject);
            } catch (Exception e) {
                log.error("Failed to build alarm message for hook {} to Slack", hookName, e);
                continue;
            }
            for (final var url : setting.getWebhooks()) {
                try {
                    post(hookName, url, body, Map.of());
                } catch (Exception e) {
                    log.error(
                        "Failed to send alarm message for hook {} to Slack ({})",
                        hookName, AlarmLogRedactor.redactUrl(url), e
                    );
                }
            }
        }
    }

    private String getTemplate(SlackSettings setting, boolean isRecovery) {
        return isRecovery ? setting.getRecoveryTextTemplate() : setting.getTextTemplate();
    }
}
