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

package org.apache.skywalking.oap.server.configuration.nacos;

import com.alibaba.nacos.api.exception.NacosException;
import java.io.StringWriter;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.WriterAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class NacosSecretsTest {
    @Test
    public void shouldNotPrintTheSecretsOfTheSettings() {
        final NacosServerSettings settings = new NacosServerSettings();
        settings.setServerAddr("nacos.example");
        settings.setPassword("s3cret-1");
        settings.setAccessKey("s3cret-2");
        settings.setSecretKey("s3cret-3");

        assertFalse(settings.toString().contains("s3cret"), settings.toString());
        assertTrue(settings.toString().contains("nacos.example"), settings.toString());
    }

    @Test
    public void shouldNotLogTheConfigValue() throws NacosException {
        final NacosServerSettings settings = new NacosServerSettings();
        settings.setServerAddr("127.0.0.1");
        final NacosConfigWatcherRegister register = new NacosConfigWatcherRegister(settings);

        final String logs = logsOf(() -> {
            register.onDataIdValueChanged("alarm.default.alarm-settings", "https://hooks.example/s3cret");
            register.onDataIdValueChanged("core.default.apdexThreshold", null);
        });

        assertFalse(logs.contains("s3cret"), logs);
        assertTrue(logs.contains("alarm.default.alarm-settings, has value: true"), logs);
        assertTrue(logs.contains("core.default.apdexThreshold, has value: false"), logs);
    }

    private static String logsOf(final Runnable action) {
        final Logger logger = (Logger) LogManager.getLogger(NacosConfigWatcherRegister.class);
        final Level originalLevel = logger.getLevel();
        final StringWriter logs = new StringWriter();
        final WriterAppender appender = WriterAppender.createAppender(
            PatternLayout.newBuilder().withPattern("%level %msg%n%throwable").build(), null, logs, "logs", false, true);
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(logger.getName(), Level.INFO);
        try {
            action.run();
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(logger.getName(), originalLevel);
        }
        return logs.toString();
    }
}
