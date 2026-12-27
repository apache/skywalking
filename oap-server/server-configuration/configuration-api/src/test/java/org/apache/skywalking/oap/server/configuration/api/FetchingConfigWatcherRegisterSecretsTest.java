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

package org.apache.skywalking.oap.server.configuration.api;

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

public class FetchingConfigWatcherRegisterSecretsTest {
    @Test
    public void shouldLogTheValueAsTheWatcherShowsIt() {
        final FetchingConfigWatcherRegister register = new FetchingConfigWatcherRegisterTest.MockConfigWatcherRegister();
        register.registerConfigChangeWatcher(new Watcher("prop1"));
        register.registerConfigChangeWatcher(new Watcher("prop2") {
            @Override
            public String valueToLog() {
                return "(hidden)";
            }
        });

        final String logs = logsOf(register::configSync);

        assertTrue(logs.contains("key:MockModule.provider.prop1    module:MockModule    provider:provider    value(current):abc"), logs);
        assertTrue(logs.contains("key:MockModule.provider.prop2    module:MockModule    provider:provider    value(current):(hidden)"), logs);
        assertFalse(logs.contains("abc2"), logs);
    }

    private static class Watcher extends ConfigChangeWatcher {
        private String value;

        Watcher(final String itemName) {
            super("MockModule", new FetchingConfigWatcherRegisterTest.MockProvider(), itemName);
        }

        @Override
        public void notify(final ConfigChangeEvent event) {
            value = event.getNewValue();
        }

        @Override
        public String value() {
            return value;
        }
    }

    private static String logsOf(final Runnable action) {
        final Logger logger = (Logger) LogManager.getLogger(FetchingConfigWatcherRegister.class);
        final Level originalLevel = logger.getLevel();
        final StringWriter logs = new StringWriter();
        final WriterAppender appender = WriterAppender.createAppender(
            PatternLayout.newBuilder().withPattern("%level %msg%n%throwable").build(), null, logs, "logs", false, true);
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(logger.getName(), Level.TRACE);
        try {
            action.run();
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(logger.getName(), originalLevel);
        }
        return logs.toString();
    }
}
