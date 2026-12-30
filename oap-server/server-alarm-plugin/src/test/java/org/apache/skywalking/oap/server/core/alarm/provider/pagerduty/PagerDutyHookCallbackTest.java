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

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import org.apache.skywalking.oap.server.core.alarm.AlarmHttpDeliveryMetrics;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.apache.skywalking.oap.server.core.alarm.AlarmRecoveryMessage;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmHooksType;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmRulesWatcher;
import org.apache.skywalking.oap.server.core.alarm.provider.Rules;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.testing.junit5.server.ServerExtension;
import org.apache.skywalking.oap.server.telemetry.none.MetricsCreatorNoop;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

public class PagerDutyHookCallbackTest {

    private static final List<JsonObject> RECEIVED = new CopyOnWriteArrayList<>();

    @RegisterExtension
    public static final ServerExtension SERVER = new ServerExtension() {
        @Override
        protected void configure(ServerBuilder sb) {
            sb.service("/v2/enqueue", (ctx, req) -> HttpResponse.from(
                req.aggregate().thenApply(r -> {
                    RECEIVED.add(new Gson().fromJson(r.contentUtf8(), JsonObject.class));
                    return HttpResponse.of(HttpStatus.OK);
                })
            ));
        }
    };

    /**
     * The endpoint shipped as {@code http://} from 9.2.0 until this guard was added, putting the integration key —
     * which {@code getMessageBody} places in the request body — in the clear on every alarm.
     */
    @Test
    public void defaultEndpointMustUseTls() {
        Assertions.assertTrue(
            PagerDutySettings.DEFAULT_EVENTS_API_URL.startsWith("https://"),
            "PagerDuty endpoint must use https, the routing key is sent in the request body, but was: "
                + PagerDutySettings.DEFAULT_EVENTS_API_URL
        );
        PagerDutySettings settings = new PagerDutySettings("s", AlarmHooksType.pagerduty, true);
        Assertions.assertEquals(
            PagerDutySettings.DEFAULT_EVENTS_API_URL, settings.getEventsApiUrl(),
            "a hook that does not configure events-api-url must fall back to the TLS default"
        );
    }

    @Test
    public void testDoAlarmPostsToConfiguredEndpoint() throws Exception {
        RECEIVED.clear();
        Rules rules = new Rules();
        PagerDutySettings setting = new PagerDutySettings("setting1", AlarmHooksType.pagerduty, true);
        setting.setEventsApiUrl("http://127.0.0.1:" + SERVER.httpPort() + "/v2/enqueue");
        setting.setIntegrationKeys(Arrays.asList("key-1", "key-2"));
        setting.setTextTemplate("Apache SkyWalking Alarm: \\n %s.");
        rules.getPagerDutySettingsMap().put(setting.getFormattedName(), setting);

        AlarmMessage alarmMessage = new AlarmMessage();
        alarmMessage.setScopeId(DefaultScopeDefine.SERVICE);
        alarmMessage.setRuleName("service_resp_time_rule");
        alarmMessage.setAlarmMessage("alarmMessage with [DefaultScopeDefine.All]");
        alarmMessage.getHooks().add(setting.getFormattedName());

        new PagerDutyHookCallback(new AlarmRulesWatcher(rules, null, null), HttpClient.newHttpClient(), Duration.ofSeconds(12), new AlarmHttpDeliveryMetrics(new MetricsCreatorNoop()))
            .doAlarm(new ArrayList<>(List.of(alarmMessage)));

        // one request per integration key
        Assertions.assertEquals(2, RECEIVED.size());
        List<String> routingKeys = new ArrayList<>();
        for (JsonObject body : RECEIVED) {
            routingKeys.add(body.get("routing_key").getAsString());
            Assertions.assertEquals("trigger", body.get("event_action").getAsString());
            Assertions.assertTrue(
                body.getAsJsonObject("payload").get("summary").getAsString()
                    .contains("alarmMessage with [DefaultScopeDefine.All]"));
        }
        Assertions.assertTrue(routingKeys.containsAll(Arrays.asList("key-1", "key-2")));
    }

    /**
     * An alarm that still fires after the silence period is a new message with another uuid.
     */
    @Test
    public void recoveryResolvesTheIncidentOfAllAlarmsOfItsRuleAndEntity() throws Exception {
        final PagerDutyHookCallback callback = callback("Recovered: %s", "key-1", "key-2");
        final AlarmMessage lastAlarm = alarm("rule", 1, "order", "");

        callback.doAlarm(List.of(alarm("rule", 1, "order", "")));
        callback.doAlarm(List.of(lastAlarm));
        callback.doAlarmRecovery(List.of(new AlarmRecoveryMessage(lastAlarm)));

        Assertions.assertEquals(
            List.of(
                "key-1 trigger", "key-2 trigger",
                "key-1 trigger", "key-2 trigger",
                "key-1 resolve", "key-2 resolve"),
            RECEIVED.stream()
                    .map(e -> e.get("routing_key").getAsString() + " " + e.get("event_action").getAsString())
                    .collect(Collectors.toList()));
        Assertions.assertEquals(1, dedupKeys().size());
        Assertions.assertEquals(
            "Recovered: rule", RECEIVED.get(4).getAsJsonObject("payload").get("summary").getAsString());
    }

    @Test
    public void everyRuleAndEntityHasItsOwnIncident() throws Exception {
        final String longId = "a".repeat(300);

        callback("Recovered: %s", "key-1").doAlarm(List.of(
            alarm("rule", 1, "order", ""),
            alarm("another_rule", 1, "order", ""),
            alarm("rule", 2, "order", ""),
            alarm("rule", 1, "payment", ""),
            alarm("rule", 1, "order", "payment"),
            alarm("rule", 1, longId, ""),
            alarm("rule", 1, longId + "b", "")
        ));

        Assertions.assertEquals(7, dedupKeys().size());
        dedupKeys().forEach(key -> Assertions.assertTrue(key.length() <= 255, key));
    }

    /**
     * Nothing resolves the incidents then, so a shared one would collect all later alarms.
     */
    @Test
    public void everyAlarmHasItsOwnIncidentWithoutARecoveryTemplate() throws Exception {
        final PagerDutyHookCallback callback = callback("", "key-1");
        final AlarmMessage lastAlarm = alarm("rule", 1, "order", "");

        callback.doAlarm(List.of(alarm("rule", 1, "order", "")));
        callback.doAlarm(List.of(lastAlarm));
        callback.doAlarmRecovery(List.of(new AlarmRecoveryMessage(lastAlarm)));

        Assertions.assertEquals(2, RECEIVED.size());
        Assertions.assertEquals(2, dedupKeys().size());
    }

    private static PagerDutyHookCallback callback(final String recoveryTextTemplate, final String... integrationKeys) {
        RECEIVED.clear();
        final PagerDutySettings setting = new PagerDutySettings("setting1", AlarmHooksType.pagerduty, true);
        setting.setEventsApiUrl("http://127.0.0.1:" + SERVER.httpPort() + "/v2/enqueue");
        setting.setIntegrationKeys(Arrays.asList(integrationKeys));
        setting.setTextTemplate("Alarm: %s");
        setting.setRecoveryTextTemplate(recoveryTextTemplate);
        final Rules rules = new Rules();
        rules.getPagerDutySettingsMap().put(setting.getFormattedName(), setting);
        return new PagerDutyHookCallback(
            new AlarmRulesWatcher(rules, null, null), HttpClient.newHttpClient(), Duration.ofSeconds(12),
            new AlarmHttpDeliveryMetrics(new MetricsCreatorNoop()));
    }

    private static AlarmMessage alarm(final String ruleName, final int scopeId, final String id0, final String id1) {
        final AlarmMessage alarmMessage = new AlarmMessage();
        alarmMessage.setRuleName(ruleName);
        alarmMessage.setScopeId(scopeId);
        alarmMessage.setId0(id0);
        alarmMessage.setId1(id1);
        alarmMessage.setAlarmMessage(ruleName);
        alarmMessage.getHooks().add("pagerduty.setting1");
        return alarmMessage;
    }

    private static Set<String> dedupKeys() {
        return RECEIVED.stream().map(e -> e.get("dedup_key").getAsString()).collect(Collectors.toSet());
    }

    @Test
    @Disabled
    public void testWithRealAccount() throws Exception {
        // replace this with your actual integration key(s) and run this test manually
        List<String> integrationKeys = Arrays.asList(
                "dummy-integration-key"
        );

        Rules rules = new Rules();
        PagerDutySettings setting1 = new PagerDutySettings("setting1", AlarmHooksType.pagerduty, true);
        setting1.setIntegrationKeys(integrationKeys);
        setting1.setTextTemplate("Apache SkyWalking Alarm: \\n %s.");
        PagerDutySettings setting2 = new PagerDutySettings("setting2", AlarmHooksType.pagerduty, false);
        setting2.setIntegrationKeys(integrationKeys);
        setting2.setTextTemplate("Apache SkyWalking Alarm: \\n %s.");
        rules.getPagerDutySettingsMap().put(setting1.getFormattedName(), setting1);
        rules.getPagerDutySettingsMap().put(setting2.getFormattedName(), setting2);
        PagerDutyHookCallback pagerDutyHookCallback = new PagerDutyHookCallback(
            new AlarmRulesWatcher(rules, null, null), HttpClient.newHttpClient(), Duration.ofSeconds(12), new AlarmHttpDeliveryMetrics(new MetricsCreatorNoop()));
        List<AlarmMessage> alarmMessages = new ArrayList<>(2);
        AlarmMessage alarmMessage = new AlarmMessage();
        alarmMessage.setScopeId(DefaultScopeDefine.SERVICE);
        alarmMessage.setRuleName("service_resp_time_rule");
        alarmMessage.setAlarmMessage("alarmMessage with [DefaultScopeDefine.All]");
        alarmMessage.getHooks().add(setting1.getFormattedName());
        alarmMessages.add(alarmMessage);
        AlarmMessage anotherAlarmMessage = new AlarmMessage();
        anotherAlarmMessage.setRuleName("service_resp_time_rule_2");
        anotherAlarmMessage.setScopeId(DefaultScopeDefine.ENDPOINT);
        anotherAlarmMessage.setAlarmMessage("anotherAlarmMessage with [DefaultScopeDefine.Endpoint]");
        anotherAlarmMessage.getHooks().add(setting2.getFormattedName());
        alarmMessages.add(anotherAlarmMessage);

        pagerDutyHookCallback.doAlarm(alarmMessages);

        // please check your pagerduty account to see if the alarm is sent
    }
}
