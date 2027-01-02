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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.skywalking.oap.server.core.alarm.AlarmHttpDeliveryMetrics;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.apache.skywalking.oap.server.core.alarm.HttpAlarmCallback;
import org.apache.skywalking.oap.server.core.alarm.provider.dingtalk.DingtalkHookCallback;
import org.apache.skywalking.oap.server.core.alarm.provider.dingtalk.DingtalkSettings;
import org.apache.skywalking.oap.server.core.alarm.provider.feishu.FeishuHookCallback;
import org.apache.skywalking.oap.server.core.alarm.provider.feishu.FeishuSettings;
import org.apache.skywalking.oap.server.core.alarm.provider.slack.SlackSettings;
import org.apache.skywalking.oap.server.core.alarm.provider.slack.SlackhookCallback;
import org.apache.skywalking.oap.server.core.alarm.provider.wechat.WechatHookCallback;
import org.apache.skywalking.oap.server.core.alarm.provider.wechat.WechatSettings;
import org.apache.skywalking.oap.server.telemetry.none.MetricsCreatorNoop;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The hooks whose text template is a JSON document must deliver an alarm text with a quote, a backslash or a line
 * break as it is, and must not lose the other alarms of the same round because of it.
 */
public class TextTemplateEscapingTest {
    private static final String HOOK = "default";
    private static final String NOT_JSON = "<not JSON>";
    private static final List<String> ALARM_TEXTS = List.of(
        "Response time of service \"checkout\" is more than 1000ms in 3 minutes of last 10 minutes.",
        "Successful rate of endpoint GET:/files/C:\\data\\report in win-gateway is lower than 80%",
        "Service payment is slow.\nCheck the database first.",
        "Response time of service cart is more than 1000ms in 3 minutes of last 10 minutes."
    );
    private static final List<String> RECEIVED = new CopyOnWriteArrayList<>();

    @RegisterExtension
    public static final ServerExtension SERVER = new ServerExtension() {
        @Override
        protected void configure(final ServerBuilder sb) {
            sb.service("/slack", (ctx, req) -> HttpResponse.from(req.aggregate().thenApply(r -> {
                final JsonObject body = parse(r.contentUtf8());
                if (body == null) {
                    return HttpResponse.of(HttpStatus.BAD_REQUEST);
                }
                for (final JsonElement block : body.getAsJsonArray("blocks")) {
                    RECEIVED.add(block.getAsJsonObject().getAsJsonObject("text").get("text").getAsString());
                }
                return HttpResponse.of(HttpStatus.OK);
            })));
            sb.service("/feishu", (ctx, req) -> HttpResponse.from(req.aggregate().thenApply(
                r -> receive(r.contentUtf8(), "content", "text"))));
            sb.service("/wechat", (ctx, req) -> HttpResponse.from(req.aggregate().thenApply(
                r -> receive(r.contentUtf8(), "text", "content"))));
            sb.service("/dingtalk", (ctx, req) -> HttpResponse.from(req.aggregate().thenApply(
                r -> receive(r.contentUtf8(), "text", "content"))));
        }
    };

    /**
     * @return the document, or null when {@code body} is not JSON. A control character inside a string, which Gson
     *         reads without complaint, is refused as RFC 8259 demands.
     */
    private static JsonObject parse(final String body) {
        boolean inString = false;
        for (int i = 0; i < body.length(); i++) {
            final char c = body.charAt(i);
            if (inString && c == '\\') {
                i++;
            } else if (c == '"') {
                inString = !inString;
            } else if (inString && c < 0x20) {
                return null;
            }
        }
        try {
            return JsonParser.parseString(body).getAsJsonObject();
        } catch (JsonParseException | IllegalStateException e) {
            return null;
        }
    }

    private static HttpResponse receive(final String body, final String object, final String field) {
        final JsonObject document = parse(body);
        if (document == null) {
            RECEIVED.add(NOT_JSON);
            return HttpResponse.of(HttpStatus.BAD_REQUEST);
        }
        RECEIVED.add(document.getAsJsonObject(object).get(field).getAsString());
        return HttpResponse.of(HttpStatus.OK);
    }

    @BeforeEach
    public void clearReceived() {
        RECEIVED.clear();
    }

    @Test
    public void slackReceivesEveryAlarmText() {
        final SlackSettings setting = new SlackSettings(HOOK, AlarmHooksType.slack, true);
        setting.setWebhooks(List.of(url("/slack")));
        setting.setTextTemplate("{\"type\":\"section\",\"text\":{\"type\":\"mrkdwn\",\"text\":\"%s\"}}");
        final Rules rules = new Rules();
        rules.getSlackSettingsMap().put(setting.getFormattedName(), setting);

        final SlackhookCallback callback = new SlackhookCallback(
            new AlarmRulesWatcher(rules, null, null), HttpClient.newHttpClient(), Duration.ofSeconds(12),
            new AlarmHttpDeliveryMetrics(new MetricsCreatorNoop()));
        send(callback, setting.getFormattedName());

        assertEquals(ALARM_TEXTS, RECEIVED);
    }

    @Test
    public void feishuReceivesEveryAlarmText() {
        final FeishuSettings setting = new FeishuSettings(HOOK, AlarmHooksType.feishu, true);
        setting.setWebhooks(List.of(new FeishuSettings.WebHookUrl("", url("/feishu"))));
        setting.setTextTemplate("{\"msg_type\":\"text\",\"content\":{\"text\":\"%s\"}}");
        final Rules rules = new Rules();
        rules.getFeishuSettingsMap().put(setting.getFormattedName(), setting);

        final FeishuHookCallback callback = new FeishuHookCallback(
            new AlarmRulesWatcher(rules, null, null), HttpClient.newHttpClient(), Duration.ofSeconds(12),
            new AlarmHttpDeliveryMetrics(new MetricsCreatorNoop()));
        send(callback, setting.getFormattedName());

        assertEquals(ALARM_TEXTS, RECEIVED);
    }

    @Test
    public void wechatReceivesEveryAlarmText() {
        final WechatSettings setting = new WechatSettings(HOOK, AlarmHooksType.wechat, true);
        setting.setWebhooks(List.of(url("/wechat")));
        setting.setTextTemplate("{\"msgtype\":\"text\",\"text\":{\"content\":\"%s\"}}");
        final Rules rules = new Rules();
        rules.getWechatSettingsMap().put(setting.getFormattedName(), setting);

        final WechatHookCallback callback = new WechatHookCallback(
            new AlarmRulesWatcher(rules, null, null), HttpClient.newHttpClient(), Duration.ofSeconds(12),
            new AlarmHttpDeliveryMetrics(new MetricsCreatorNoop()));
        send(callback, setting.getFormattedName());

        assertEquals(ALARM_TEXTS, RECEIVED);
    }

    @Test
    public void dingtalkReceivesEveryAlarmText() {
        final DingtalkSettings setting = new DingtalkSettings(HOOK, AlarmHooksType.dingtalk, true);
        setting.setWebhooks(List.of(new DingtalkSettings.WebHookUrl("", url("/dingtalk"))));
        setting.setTextTemplate("{\"msgtype\":\"text\",\"text\":{\"content\":\"%s\"}}");
        final Rules rules = new Rules();
        rules.getDingtalkSettingsMap().put(setting.getFormattedName(), setting);

        final DingtalkHookCallback callback = new DingtalkHookCallback(
            new AlarmRulesWatcher(rules, null, null), HttpClient.newHttpClient(), Duration.ofSeconds(12),
            new AlarmHttpDeliveryMetrics(new MetricsCreatorNoop()));
        send(callback, setting.getFormattedName());

        assertEquals(ALARM_TEXTS, RECEIVED);
    }

    /**
     * Sends {@link #ALARM_TEXTS} as one round. A hook that fails on one of them throws like it does in the alarm
     * core, which logs the exception and goes on, so the received texts are checked either way.
     */
    private static void send(final HttpAlarmCallback callback, final String hookName) {
        final List<AlarmMessage> alarmMessages = new ArrayList<>();
        for (final String text : ALARM_TEXTS) {
            final AlarmMessage alarmMessage = new AlarmMessage();
            alarmMessage.setRuleName("service_resp_time_rule");
            alarmMessage.setAlarmMessage(text);
            alarmMessage.getHooks().add(hookName);
            alarmMessages.add(alarmMessage);
        }
        try {
            callback.doAlarm(alarmMessages);
        } catch (Exception ignored) {
            // The assertion on the received texts reports what is missing.
        }
    }

    private static String url(final String path) {
        return "http://127.0.0.1:" + SERVER.httpPort() + path;
    }
}
