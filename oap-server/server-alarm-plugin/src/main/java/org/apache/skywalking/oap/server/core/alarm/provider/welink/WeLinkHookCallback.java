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

package org.apache.skywalking.oap.server.core.alarm.provider.welink;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;

import java.util.Map;

import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.alarm.AlarmHttpDeliveryMetrics;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.apache.skywalking.oap.server.core.alarm.AlarmLogRedactor;
import org.apache.skywalking.oap.server.core.alarm.HttpAlarmCallback;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmHooksType;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmRulesWatcher;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.apache.skywalking.oap.server.library.util.CollectionUtils;
import org.apache.skywalking.oap.server.library.util.StringUtil;

/**
 * Use SkyWalking alarm WeLink webhook API.
 */
@Slf4j
public class WeLinkHookCallback extends HttpAlarmCallback {
    /**
     * Error codes of the access-token API, plus {@code 1000}, {@code 501} and {@code 48503}, which every WeLink API
     * may answer, the group chat API among them. Any other code is {@code rejected}.
     */
    private static final Map<String, String> ERROR_CODE_RESULTS = Map.of(
        "1000", AlarmHttpDeliveryMetrics.RESULT_AUTH_FAILED,
        "501", AlarmHttpDeliveryMetrics.RESULT_AUTH_FAILED,
        "10007", AlarmHttpDeliveryMetrics.RESULT_AUTH_FAILED,
        "41403", AlarmHttpDeliveryMetrics.RESULT_AUTH_FAILED,
        "41579", AlarmHttpDeliveryMetrics.RESULT_AUTH_FAILED,
        "41580", AlarmHttpDeliveryMetrics.RESULT_AUTH_FAILED,
        "48503", AlarmHttpDeliveryMetrics.RESULT_RATE_LIMITED,
        "41500", AlarmHttpDeliveryMetrics.RESULT_SERVER_ERROR,
        "411145", AlarmHttpDeliveryMetrics.RESULT_SERVER_ERROR
    );

    private final AlarmRulesWatcher alarmRulesWatcher;

    public WeLinkHookCallback(final AlarmRulesWatcher alarmRulesWatcher, final HttpClient httpClient,
                              final Duration httpTimeout, final AlarmHttpDeliveryMetrics deliveryMetrics) {
        super(httpClient, httpTimeout, deliveryMetrics, AlarmHooksType.welink.name());
        this.alarmRulesWatcher = alarmRulesWatcher;
    }

    @Override
    protected String classifyAcceptedBody(final String body) {
        return resultOfBodyCode(body, "code", ERROR_CODE_RESULTS);
    }

    /**
     * Send alarm message if the settings not empty
     */
    @Override
    public void doAlarmCallback(List<AlarmMessage> alarmMessages, boolean isRecovery) throws Exception {
        Map<String, WeLinkSettings> settingsMap = alarmRulesWatcher.getWeLinkSettings();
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
                final Optional<String> accessToken;
                try {
                    accessToken = getAccessToken(hookName, webHookUrl);
                } catch (Exception e) {
                    log.error(
                        "Failed to get WeLink access token for hook {} ({})",
                        hookName, AlarmLogRedactor.redactUrl(webHookUrl.getAccessTokenUrl()), e
                    );
                    throw e;
                }
                if (accessToken.isEmpty()) {
                    continue;
                }
                for (final var alarmMessage : messages) {
                    try {
                        final var content = String.format(template, alarmMessage.getAlarmMessage());
                        sendAlarmMessage(hookName, webHookUrl, accessToken.get(), content);
                    } catch (Exception e) {
                        log.error(
                            "Failed to send alarm message for hook {} to WeLink ({})",
                            hookName, AlarmLogRedactor.redactUrl(webHookUrl.getMessageUrl()), e
                        );
                    }
                }
            }
        }
    }

    private String getTemplate(WeLinkSettings setting, boolean isRecovery) {
        return isRecovery ? setting.getRecoveryTextTemplate() : setting.getTextTemplate();
    }

    /**
     * Send alarm message to remote endpoint
     */
    private void sendAlarmMessage(String hookName, WeLinkSettings.WebHookUrl webHookUrl, String accessToken, String content) throws IOException, InterruptedException {
        final var appServiceInfo = new JsonObject();
        appServiceInfo.addProperty("app_service_id", "1");
        appServiceInfo.addProperty("app_service_name", webHookUrl.getRobotName());
        final var groupIds = new JsonArray();
        Arrays.stream(webHookUrl.getGroupIds().split(",")).forEach(groupIds::add);
        final var body = new JsonObject();
        body.add("app_service_info", appServiceInfo);
        body.addProperty("app_msg_id", UUID.randomUUID().toString());
        body.add("group_id", groupIds);
        body.addProperty("content", String.format(
                Locale.US, "<r><n></n><g>0</g><c>&lt;imbody&gt;&lt;imagelist/&gt;" +
                        "&lt;html&gt;&lt;![CDATA[&lt;DIV&gt;%s&lt;/DIV&gt;]]&gt;&lt;/html&gt;&lt;content&gt;&lt;![CDATA[%s]]&gt;&lt;/content&gt;&lt;/imbody&gt;</c></r>",
                content, content
        ));
        body.addProperty("content_type", 0);
        body.addProperty("client_app_id", "1");
        final var requestBody = body.toString();
        post(hookName, webHookUrl.getMessageUrl(), requestBody, Collections.singletonMap("x-wlk-Authorization", accessToken));
    }

    /**
     * Get the access token of {@code webHookUrl}. A token is not an alarm delivery, so a successful request records
     * nothing. A response without a token records one failed delivery of this hook and returns empty, so the messages
     * of this URL are skipped; a request without a response records {@code token_error} and throws.
     */
    private Optional<String> getAccessToken(String hookName, WeLinkSettings.WebHookUrl webHookUrl) throws IOException, InterruptedException {
        final var accessTokenUrl = webHookUrl.getAccessTokenUrl();
        final var clientId = webHookUrl.getClientId();
        final var clientSecret = webHookUrl.getClientSecret();
        final long started = System.nanoTime();
        final HttpResponse<String> response;
        try {
            response = send(
                    accessTokenUrl,
                    String.format(Locale.US, "{\"client_id\":%s,\"client_secret\":%s}", clientId, clientSecret),
                    Collections.emptyMap()
            );
        } catch (IOException | InterruptedException e) {
            record(AlarmHttpDeliveryMetrics.RESULT_TOKEN_ERROR, null, started);
            throw e;
        }
        final int status = response.statusCode();
        String result = AlarmHttpDeliveryMetrics.resultOfStatus(status);
        if (AlarmHttpDeliveryMetrics.RESULT_SUCCESS.equals(result)) {
            try {
                final var accessToken = Optional.ofNullable(new Gson().fromJson(response.body(), JsonObject.class))
                        .map(r -> r.get("access_token"))
                        .filter(JsonElement::isJsonPrimitive)
                        .map(JsonElement::getAsString)
                        .filter(token -> !token.isEmpty());
                if (accessToken.isPresent()) {
                    return accessToken;
                }
                final var codeResult = resultOfBodyCode(response.body(), "code", ERROR_CODE_RESULTS);
                // Neither a token nor an error code: the response cannot be used either.
                result = AlarmHttpDeliveryMetrics.RESULT_SUCCESS.equals(codeResult)
                    ? AlarmHttpDeliveryMetrics.RESULT_REJECTED
                    : codeResult;
            } catch (JsonParseException e) {
                result = AlarmHttpDeliveryMetrics.RESULT_TOKEN_ERROR;
            }
        }
        log.error("WeLink access token request for hook {} ({}) failed. Response code: {}, Response content: {}",
                  hookName, AlarmLogRedactor.redactUrl(accessTokenUrl), status,
                  AlarmLogRedactor.truncateBody(response.body()));
        record(result, AlarmHttpDeliveryMetrics.statusClassOf(status), started);
        return Optional.empty();
    }

}
