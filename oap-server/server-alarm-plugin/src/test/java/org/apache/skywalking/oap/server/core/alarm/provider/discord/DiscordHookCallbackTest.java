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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.skywalking.oap.server.core.alarm.AlarmHttpDeliveryMetrics;
import org.apache.skywalking.oap.server.core.alarm.AlarmMessage;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmHooksType;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmRulesWatcher;
import org.apache.skywalking.oap.server.core.alarm.provider.Rules;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.telemetry.none.MetricsCreatorNoop;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public class DiscordHookCallbackTest {

    @Test
    public void continuesSendingAfterEarlierPostFails() throws Exception {
        final AtomicInteger posts = new AtomicInteger();
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            try (InputStream in = exchange.getRequestBody()) {
                in.readAllBytes();
            }
            final int n = posts.incrementAndGet();
            if (n == 1) {
                exchange.close();
                return;
            }
            respond(exchange, 200, "ok");
        });
        server.start();
        try {
            final String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/hook";
            final List<DiscordSettings.WebHookUrl> webHooks = new ArrayList<>();
            webHooks.add(new DiscordSettings.WebHookUrl(base, "robot"));
            final Rules rules = new Rules();
            final String template = "%s";
            final DiscordSettings setting = new DiscordSettings("setting1", AlarmHooksType.discord, true);
            setting.setWebhooks(webHooks);
            setting.setTextTemplate(template);
            rules.getDiscordSettingsMap().put(setting.getFormattedName(), setting);
            final DiscordHookCallback callback = new DiscordHookCallback(
                new AlarmRulesWatcher(rules, null, null), HttpClient.newHttpClient(), Duration.ofSeconds(12),
                new AlarmHttpDeliveryMetrics(new MetricsCreatorNoop()));
            final List<AlarmMessage> alarmMessages = new ArrayList<>(2);
            for (int i = 0; i < 2; i++) {
                final AlarmMessage message = new AlarmMessage();
                message.setScopeId(DefaultScopeDefine.SERVICE);
                message.setRuleName("rule_" + i);
                message.setAlarmMessage("alarm-" + i);
                message.getHooks().add(setting.getFormattedName());
                alarmMessages.add(message);
            }
            callback.doAlarm(alarmMessages);
            Assertions.assertEquals(2, posts.get());
        } finally {
            server.stop(0);
        }
    }

    private static void respond(final HttpExchange exchange, final int status, final String body) throws IOException {
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}