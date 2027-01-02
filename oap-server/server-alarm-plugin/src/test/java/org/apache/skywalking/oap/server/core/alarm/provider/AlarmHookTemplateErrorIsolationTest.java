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
 */

package org.apache.skywalking.oap.server.core.alarm.provider;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.skywalking.oap.server.core.alarm.AlarmHttpDeliveryMetrics;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.apache.skywalking.oap.server.core.alarm.provider.dingtalk.DingtalkHookCallback;
import org.apache.skywalking.oap.server.core.alarm.provider.dingtalk.DingtalkSettings;
import org.apache.skywalking.oap.server.core.alarm.provider.discord.DiscordHookCallback;
import org.apache.skywalking.oap.server.core.alarm.provider.discord.DiscordSettings;
import org.apache.skywalking.oap.server.core.alarm.provider.wechat.WechatHookCallback;
import org.apache.skywalking.oap.server.core.alarm.provider.wechat.WechatSettings;
import org.apache.skywalking.oap.server.core.alarm.provider.welink.WeLinkHookCallback;
import org.apache.skywalking.oap.server.core.alarm.provider.welink.WeLinkSettings;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.telemetry.none.MetricsCreatorNoop;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AlarmHookTemplateErrorIsolationTest {
    private static final String GOOD_TEMPLATE = "{\"msgtype\":\"text\",\"text\":{\"content\":\"%s\"}}";

    @Test
    void dingtalkInvalidTemplateDoesNotStopOtherHooks() {
        final Rules rules = new Rules();
        final DingtalkSettings bad = new DingtalkSettings("bad", AlarmHooksType.dingtalk, false);
        bad.setTextTemplate("%2$s");
        bad.getWebhooks().add(new DingtalkSettings.WebHookUrl("", "http://bad.example/hook"));
        rules.getDingtalkSettingsMap().put(bad.getFormattedName(), bad);
        final DingtalkSettings good = new DingtalkSettings("good", AlarmHooksType.dingtalk, false);
        good.setTextTemplate(GOOD_TEMPLATE);
        good.getWebhooks().add(new DingtalkSettings.WebHookUrl("", "http://good.example/hook"));
        rules.getDingtalkSettingsMap().put(good.getFormattedName(), good);

        final List<String> postedUrls = new ArrayList<>();
        final DingtalkHookCallback callback = new DingtalkHookCallback(
            new AlarmRulesWatcher(rules, null, null), HttpClient.newHttpClient(), Duration.ofSeconds(12),
            new AlarmHttpDeliveryMetrics(new MetricsCreatorNoop())) {
            @Override
            protected String post(final String hookName, final String url, final String body,
                                  final Map<String, String> headers) {
                postedUrls.add(url);
                return "";
            }
        };

        assertDoesNotThrow(() -> callback.doAlarm(List.of(
            message("msg-1", bad.getFormattedName()),
            message("msg-2", good.getFormattedName())
        )));
        assertEquals(List.of("http://good.example/hook"), postedUrls);
    }

    @Test
    void discordInvalidTemplateDoesNotStopOtherHooks() {
        final Rules rules = new Rules();
        final DiscordSettings bad = new DiscordSettings("bad", AlarmHooksType.discord, false);
        bad.setTextTemplate("%2$s");
        bad.getWebhooks().add(new DiscordSettings.WebHookUrl("http://bad.example/hook", "robot"));
        rules.getDiscordSettingsMap().put(bad.getFormattedName(), bad);
        final DiscordSettings good = new DiscordSettings("good", AlarmHooksType.discord, false);
        good.setTextTemplate(GOOD_TEMPLATE);
        good.getWebhooks().add(new DiscordSettings.WebHookUrl("http://good.example/hook", "robot"));
        rules.getDiscordSettingsMap().put(good.getFormattedName(), good);

        final List<String> postedUrls = new ArrayList<>();
        final DiscordHookCallback callback = new DiscordHookCallback(
            new AlarmRulesWatcher(rules, null, null), HttpClient.newHttpClient(), Duration.ofSeconds(12),
            new AlarmHttpDeliveryMetrics(new MetricsCreatorNoop())) {
            @Override
            protected String post(final String hookName, final String url, final String body,
                                  final Map<String, String> headers) {
                postedUrls.add(url);
                return "";
            }
        };

        assertDoesNotThrow(() -> callback.doAlarm(List.of(
            message("msg-1", bad.getFormattedName()),
            message("msg-2", good.getFormattedName())
        )));
        assertEquals(List.of("http://good.example/hook"), postedUrls);
    }

    @Test
    void wechatInvalidTemplateDoesNotStopOtherHooks() {
        final Rules rules = new Rules();
        final WechatSettings bad = new WechatSettings("bad", AlarmHooksType.wechat, false);
        bad.setTextTemplate("%2$s");
        bad.getWebhooks().add("http://bad.example/hook");
        rules.getWechatSettingsMap().put(bad.getFormattedName(), bad);
        final WechatSettings good = new WechatSettings("good", AlarmHooksType.wechat, false);
        good.setTextTemplate(GOOD_TEMPLATE);
        good.getWebhooks().add("http://good.example/hook");
        rules.getWechatSettingsMap().put(good.getFormattedName(), good);

        final List<String> postedUrls = new ArrayList<>();
        final WechatHookCallback callback = new WechatHookCallback(
            new AlarmRulesWatcher(rules, null, null), HttpClient.newHttpClient(), Duration.ofSeconds(12),
            new AlarmHttpDeliveryMetrics(new MetricsCreatorNoop())) {
            @Override
            protected String post(final String hookName, final String url, final String body,
                                  final Map<String, String> headers) {
                postedUrls.add(url);
                return "";
            }
        };

        assertDoesNotThrow(() -> callback.doAlarm(List.of(
            message("msg-1", bad.getFormattedName()),
            message("msg-2", good.getFormattedName())
        )));
        assertEquals(List.of("http://good.example/hook"), postedUrls);
    }

    @SuppressWarnings("unchecked")
    @Test
    void welinkInvalidTemplateDoesNotStopOtherHooks() {
        final Rules rules = new Rules();
        final WeLinkSettings bad = new WeLinkSettings("bad", AlarmHooksType.welink, false);
        bad.setTextTemplate("%2$s");
        bad.getWebhooks().add(webHook("http://bad.example/message"));
        rules.getWeLinkSettingsMap().put(bad.getFormattedName(), bad);
        final WeLinkSettings good = new WeLinkSettings("good", AlarmHooksType.welink, false);
        good.setTextTemplate(GOOD_TEMPLATE);
        good.getWebhooks().add(webHook("http://good.example/message"));
        rules.getWeLinkSettingsMap().put(good.getFormattedName(), good);

        final List<String> postedUrls = new ArrayList<>();
        final WeLinkHookCallback callback = new WeLinkHookCallback(
            new AlarmRulesWatcher(rules, null, null), HttpClient.newHttpClient(), Duration.ofSeconds(12),
            new AlarmHttpDeliveryMetrics(new MetricsCreatorNoop())) {
            @Override
            protected HttpResponse<String> send(final String url, final String body,
                                                final Map<String, String> headers) {
                final HttpResponse<String> response = mock(HttpResponse.class);
                when(response.statusCode()).thenReturn(200);
                when(response.body()).thenReturn("{\"access_token\":\"token\"}");
                return response;
            }

            @Override
            protected String post(final String hookName, final String url, final String body,
                                  final Map<String, String> headers) throws IOException, InterruptedException {
                postedUrls.add(url);
                return "";
            }
        };

        assertDoesNotThrow(() -> callback.doAlarm(List.of(
            message("msg-1", bad.getFormattedName()),
            message("msg-2", good.getFormattedName())
        )));
        assertEquals(List.of("http://good.example/message"), postedUrls);
    }

    private static WeLinkSettings.WebHookUrl webHook(final String messageUrl) {
        return new WeLinkSettings.WebHookUrl(
            "clientId", "clientSecret", "http://auth.example/token", messageUrl, "robot", "1");
    }

    private static AlarmMessage message(final String text, final String hookName) {
        final AlarmMessage message = new AlarmMessage();
        message.setScopeId(DefaultScopeDefine.SERVICE);
        message.setRuleName("rule");
        message.setAlarmMessage(text);
        message.getHooks().add(hookName);
        return message;
    }
}
