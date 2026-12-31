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

package org.apache.skywalking.oap.server.core.alarm.provider.slack;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.skywalking.oap.server.core.alarm.AlarmHttpDeliveryMetrics;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmHooksType;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmRulesWatcher;
import org.apache.skywalking.oap.server.core.alarm.provider.Rules;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.telemetry.none.MetricsCreatorNoop;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

class SlackTemplateErrorIsolationTest {
    @Test
    void invalidTemplateDoesNotStopOtherHooks() {
        final List<String> postedUrls = new ArrayList<>();
        final SlackhookCallback callback = new SlackhookCallback(
            new AlarmRulesWatcher(rules(), null, null), HttpClient.newHttpClient(), Duration.ofSeconds(12),
            new AlarmHttpDeliveryMetrics(new MetricsCreatorNoop())) {
            @Override
            protected String post(final String hookName, final String url, final String body,
                                  final Map<String, String> headers) throws IOException, InterruptedException {
                postedUrls.add(url);
                return "";
            }
        };

        assertDoesNotThrow(() -> callback.doAlarm(List.of(
            message("msg-1", "bad"),
            message("msg-2", "good")
        )));
        assertEquals(List.of("http://good.example/hook"), postedUrls);
    }

    private static Rules rules() {
        final Rules rules = new Rules();
        final SlackSettings bad = new SlackSettings("bad", AlarmHooksType.slack, false);
        bad.setTextTemplate("not-json %s");
        bad.getWebhooks().add("http://bad.example/hook");
        rules.getSlackSettingsMap().put(bad.getFormattedName(), bad);
        final SlackSettings good = new SlackSettings("good", AlarmHooksType.slack, false);
        good.setTextTemplate("{\"type\":\"section\",\"text\":{\"type\":\"mrkdwn\",\"text\":\"%s\"}}");
        good.getWebhooks().add("http://good.example/hook");
        rules.getSlackSettingsMap().put(good.getFormattedName(), good);
        return rules;
    }

    private static AlarmMessage message(final String text, final String name) {
        final AlarmMessage message = new AlarmMessage();
        message.setScopeId(DefaultScopeDefine.SERVICE);
        message.setRuleName("rule");
        message.setAlarmMessage(text);
        message.getHooks().add(new SlackSettings(name, AlarmHooksType.slack, false).getFormattedName());
        return message;
    }
}
