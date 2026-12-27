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

package org.apache.skywalking.oap.server.library.util;

import java.io.StringWriter;
import java.util.Properties;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.WriterAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.Yaml;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class YamlConfigLoaderUtilsTest {
    @ParameterizedTest
    @ValueSource(strings = {"@s3cret", "`s3cret", "*s3cret", "'s3cret", "[s3cret", "a: s3cret: b"})
    public void shouldNotLogTheValue(final String password) {
        final Properties properties = new Properties();
        properties.put("password", password);

        final String logs = logsOf(() -> YamlConfigLoaderUtils.replacePropertyAndLog(
            "password", password, properties, "elasticsearch", new Yaml()));

        assertEquals(password, properties.get("password"));
        assertFalse(logs.contains("s3cret"), logs);
        assertTrue(logs.contains("Provider=elasticsearch config=password"), logs);
    }

    @Test
    public void shouldNotLogTheValueWithoutItsName() {
        final String logs = logsOf(
            () -> assertEquals("@s3cret", YamlConfigLoaderUtils.convertValueString("@s3cret", new Yaml())));

        assertFalse(logs.contains("s3cret"), logs);
        assertTrue(logs.contains("not valid YAML"), logs);
    }

    private static String logsOf(final Runnable action) {
        final Logger logger = (Logger) LogManager.getLogger(YamlConfigLoaderUtils.class);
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
