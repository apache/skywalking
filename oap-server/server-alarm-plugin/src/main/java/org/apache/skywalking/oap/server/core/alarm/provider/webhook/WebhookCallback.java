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

package org.apache.skywalking.oap.server.core.alarm.provider.webhook;

import com.google.gson.Gson;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.alarm.AlarmHttpDeliveryMetrics;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.apache.skywalking.oap.server.core.alarm.AlarmLogRedactor;
import org.apache.skywalking.oap.server.core.alarm.HttpAlarmCallback;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.apache.skywalking.oap.server.core.alarm.provider.AlarmHooksType;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmRulesWatcher;
import org.apache.skywalking.oap.server.library.util.CollectionUtils;

/**
 * Use SkyWalking alarm webhook API calls a remote endpoints.
 */
@Slf4j
public class WebhookCallback extends HttpAlarmCallback {
    private final AlarmRulesWatcher alarmRulesWatcher;
    private final Gson gson = new Gson();

    public WebhookCallback(final AlarmRulesWatcher alarmRulesWatcher, final HttpClient httpClient,
                           final Duration httpTimeout, final AlarmHttpDeliveryMetrics deliveryMetrics) {
        super(httpClient, httpTimeout, deliveryMetrics, AlarmHooksType.webhook.name());
        this.alarmRulesWatcher = alarmRulesWatcher;
    }

    @Override
    public void doAlarmCallback(List<AlarmMessage> alarmMessages, boolean isRecovery) throws Exception {
        Map<String, WebhookSettings> settingsMap = alarmRulesWatcher.getWebHooks();
        if (settingsMap == null || settingsMap.isEmpty()) {
            return;
        }

        Map<String, List<AlarmMessage>> groupedMessages = groupMessagesByHook(alarmMessages);
        for (Map.Entry<String, List<AlarmMessage>> entry : groupedMessages.entrySet()) {
            var hookName = entry.getKey();
            var messages = entry.getValue();
            // Skip foreign hooks (gRPC, slack, …) before reading webhook settings.
            var setting = settingsMap.get(hookName);
            if (setting == null || CollectionUtils.isEmpty(messages)) {
                continue;
            }
            List<String> urls = getUrls(setting, isRecovery);
            if (CollectionUtils.isEmpty(urls)) {
                continue;
            }
            for (final var url : urls) {
                try {
                    post(hookName, url, gson.toJson(messages), setting.getHeaders());
                } catch (Exception e) {
                    log.error(
                        "Failed to send alarm message for hook {} to Webhook ({})",
                        hookName, AlarmLogRedactor.redactUrl(url), e
                    );
                }
            }
        }
    }

    private static List<String> getUrls(WebhookSettings setting, boolean isRecovery) {
        return isRecovery ? setting.getRecoveryUrls() : setting.getUrls();
    }
}
