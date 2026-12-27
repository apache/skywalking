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

package org.apache.skywalking.oap.server.starter.config;

import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.WriterAppender;
import org.apache.logging.log4j.core.config.Configurator;
import org.apache.logging.log4j.core.layout.PatternLayout;
import org.apache.skywalking.oap.server.library.module.ApplicationConfiguration;
import org.apache.skywalking.oap.server.library.module.TerminalFriendlyTable;
import org.apache.skywalking.oap.server.library.util.ResourceUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.yaml.snakeyaml.error.YAMLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;

public class ApplicationConfigLoaderSecretsTest {
    private static final String OVERRIDE = "storage.elasticsearch.password";

    private MockedStatic<ResourceUtils> resources;

    @BeforeEach
    public void setUp() {
        resources = mockStatic(ResourceUtils.class);
    }

    @AfterEach
    public void tearDown() {
        resources.close();
        System.clearProperty(OVERRIDE);
    }

    @Test
    public void shouldNotLogTheValueOfAnOverriddenSetting() {
        System.setProperty(OVERRIDE, "s3cret");
        useApplicationYaml("storage:\n  elasticsearch:\n    password: default\n");

        final StringWriter logs = new StringWriter();
        final Logger logger = (Logger) LogManager.getLogger(ApplicationConfigLoader.class);
        final Level originalLevel = logger.getLevel();
        final WriterAppender appender = WriterAppender.createAppender(
            PatternLayout.newBuilder().withPattern("%level %msg%n%throwable").build(), null, logs, "logs", false, true);
        appender.start();
        logger.addAppender(appender);
        Configurator.setLevel(logger.getName(), Level.INFO);
        final ApplicationConfiguration configuration;
        try {
            configuration = new ApplicationConfigLoader(new TerminalFriendlyTable("test")).load();
        } catch (ConfigFileNotFoundException e) {
            throw new IllegalStateException(e);
        } finally {
            logger.removeAppender(appender);
            Configurator.setLevel(logger.getName(), originalLevel);
        }

        assertEquals("s3cret", configuration.getModuleConfiguration("storage")
                                            .getProviderConfiguration("elasticsearch").get("password"));
        assertFalse(logs.toString().contains("s3cret"), logs.toString());
        assertTrue(
            logs.toString().contains("override by key: password, in elasticsearch provider of storage module"),
            logs.toString()
        );
    }

    @Test
    public void shouldNotQuoteApplicationYamlInTheError() {
        useApplicationYaml("storage:\n  elasticsearch:\n    password: a: s3cret\n");

        final YAMLException e = assertThrows(
            YAMLException.class, () -> new ApplicationConfigLoader(new TerminalFriendlyTable("test")).load());

        final StringWriter logged = new StringWriter();
        e.printStackTrace(new PrintWriter(logged, true));
        assertFalse(logged.toString().contains("s3cret"), logged.toString());
        assertTrue(e.getMessage().startsWith("application.yml is not valid YAML at line 3, column 16"), e.getMessage());
    }

    private void useApplicationYaml(final String content) {
        resources.when(() -> ResourceUtils.read("application.yml")).thenReturn(new StringReader(content));
    }
}
