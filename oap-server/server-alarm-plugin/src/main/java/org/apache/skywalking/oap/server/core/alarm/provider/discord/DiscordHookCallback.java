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

package org.apache.skywalking.oap.server.core.alarm.provider.discord;

import com.google.gson.JsonObject;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.alarm.AlarmHttpDeliveryMetrics;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.apache.skywalking.oap.server.core.alarm.AlarmLogRedactor;
import org.apache.skywalking.oap.server.core.alarm.HttpAlarmCallback;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmHooksType;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmRulesWatcher;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.apache.skywalking.oap.server.library.util.CollectionUtils;
import org.apache.skywalking.oap.server.library.util.StringUtil;

/**
 * Use SkyWalking alarm Discord webhook API.
 */
@Slf4j
public class DiscordHookCallback extends HttpAlarmCallback {
    private final AlarmRulesWatcher alarmRulesWatcher;

    public DiscordHookCallback(final AlarmRulesWatcher alarmRulesWatcher, final HttpClient httpClient,
                               final Duration httpTimeout, final AlarmHttpDeliveryMetrics deliveryMetrics) {
        super(httpClient, httpTimeout, deliveryMetrics, AlarmHooksType.discord.name());
        this.alarmRulesWatcher = alarmRulesWatcher;
    }

    public void doAlarmCallback(List<AlarmMessage> alarmMessages, boolean isRecovery) throws Exception {
        Map<String, DiscordSettings> settingsMap = alarmRulesWatcher.getDiscordSettings();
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
            for (final var webHookUrl : setting.getWebhooks()) {
                for (final var alarmMessage : messages) {
                    try {
                        final var content = String.format(template, alarmMessage.getAlarmMessage());
                        sendAlarmMessage(hookName, webHookUrl, content);
                    } catch (Exception e) {
                        log.error(
                            "Failed to send alarm message for hook {} to Discord ({})",
                            hookName, AlarmLogRedactor.redactUrl(webHookUrl.getUrl()), e
                        );
                    }
                }
            }
        }
    }

    private String getTemplate(DiscordSettings setting, boolean isRecovery) {
        return isRecovery ? setting.getRecoveryTextTemplate() : setting.getTextTemplate();
    }

    /**
     * Send alarm message to remote endpoint
     */
    private void sendAlarmMessage(String hookName, DiscordSettings.WebHookUrl webHookUrl, String content) throws IOException, InterruptedException {
        final var body = new JsonObject();
        body.addProperty("username", webHookUrl.getUsername());
        body.addProperty("content", content);
        final var requestBody = body.toString();
        post(hookName, webHookUrl.getUrl(), requestBody, Map.of());
    }

}
