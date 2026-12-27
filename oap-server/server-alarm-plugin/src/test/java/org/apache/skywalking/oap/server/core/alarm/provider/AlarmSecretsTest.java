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

import java.io.StringReader;
import java.io.StringWriter;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.WriterAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.apache.skywalking.oap.server.configuration.api.ConfigChangeWatcher;
import org.apache.skywalking.oap.server.configuration.api.ConfigTable;
import org.apache.skywalking.oap.server.configuration.api.ConfigWatcherRegister;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every secret in the settings of this test contains "s3cret".
 */
public class AlarmSecretsTest {
    private static final String SETTINGS = String.join(
        "\n",
        "hooks:",
        "  webhook:",
        "    default:",
        "      urls: ['https://hooks.example/s3cret']",
        "      recovery-urls: ['https://hooks.example/recovery/s3cret']",
        "      headers: {Authorization: Bearer s3cret}",
        "  slack:",
        "    default: {text-template: slack-text, webhooks: ['https://hooks.example/s3cret']}",
        "  wechat:",
        "    default: {text-template: wechat-text, webhooks: ['https://hooks.example/s3cret']}",
        "  dingtalk:",
        "    default: {text-template: dingtalk-text, webhooks: [{url: 'https://hooks.example/s3cret', secret: s3cret}]}",
        "  feishu:",
        "    default: {text-template: feishu-text, webhooks: [{url: 'https://hooks.example/s3cret', secret: s3cret}]}",
        "  welink:",
        "    default:",
        "      text-template: welink-text",
        "      webhooks: [{client-id: welink-id, client-secret: s3cret, access-token-url: 'https://a', message-url: 'https://b', group-ids: g}]",
        "  pagerduty:",
        "    default: {text-template: pagerduty-text, integration-keys: [s3cret]}",
        "  discord:",
        "    default: {text-template: discord-text, webhooks: [{url: 'https://hooks.example/s3cret', username: robot}]}",
        ""
    );

    @Test
    public void shouldNotLogTheSecretsOfTheHooks() {
        final Rules rules = new RulesReader(new StringReader(SETTINGS), null).readRules();

        final String logs = logsOf(AlarmRulesWatcher.class, () -> new AlarmRulesWatcher(rules, null, null));

        assertFalse(logs.contains("s3cret"), logs);
        for (final AlarmHooksType type : AlarmHooksType.values()) {
            if (type != AlarmHooksType.gRPC) {
                assertTrue(logs.contains(type.name() + ".default="), logs);
            }
        }
        assertTrue(logs.contains("welink-id"), logs);
    }

    @Test
    public void shouldNotShowTheSettingsInTheListOfConfigItems() {
        final AlarmRulesWatcher watcher = new AlarmRulesWatcher(new Rules(), null, null);
        assertNull(watcher.valueToLog());

        watcher.notify(new ConfigChangeWatcher.ConfigChangeEvent(SETTINGS, ConfigChangeWatcher.EventType.MODIFY));

        assertEquals(SETTINGS, watcher.value());
        assertNotNull(watcher.valueToLog());
        assertFalse(watcher.valueToLog().contains("s3cret"), watcher.valueToLog());
    }

    @Test
    public void shouldNotQuoteInvalidSettingsInTheLoggedError() {
        final AlarmRulesWatcher watcher = new AlarmRulesWatcher(new Rules(), null, null);

        final String logs = logsOf(ConfigWatcherRegister.class, () -> new Notifier().notifySettings(
            watcher, "hooks:\n  slack:\n    default:\n      webhooks: https: //hooks.example/s3cret\n"));

        assertFalse(logs.contains("s3cret"), logs);
        assertTrue(logs.contains("notify config change watcher"), logs);
        assertTrue(logs.contains("alarm-settings is not valid YAML at line 4, column 22"), logs);
    }

    private static class Notifier extends ConfigWatcherRegister {
        private void notifySettings(final AlarmRulesWatcher watcher, final String settings) {
            notifySingleValue(watcher, new ConfigTable.ConfigItem("alarm.default.alarm-settings", settings));
        }

        @Override
        public void registerConfigChangeWatcher(final ConfigChangeWatcher watcher) {
        }

        @Override
        public void start() {
        }
    }

    private static String logsOf(final Class<?> loggerClass, final Runnable action) {
        final Logger logger = (Logger) LogManager.getLogger(loggerClass);
        final Level originalLevel = logger.getLevel();
        final StringWriter logs = new StringWriter();
        final WriterAppender appender = WriterAppender.createAppender(
            PatternLayout.newBuilder().withPattern("%level %msg%n%throwable").build(), null, logs, "logs", false, true);
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(logger.getName(), Level.DEBUG);
        try {
            action.run();
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(logger.getName(), originalLevel);
        }
        return logs.toString();
    }
}
