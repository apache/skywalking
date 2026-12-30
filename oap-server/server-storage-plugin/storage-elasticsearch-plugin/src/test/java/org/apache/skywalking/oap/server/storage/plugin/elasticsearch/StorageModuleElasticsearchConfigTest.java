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

package org.apache.skywalking.oap.server.storage.plugin.elasticsearch;

import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import static org.apache.skywalking.oap.server.library.util.YamlConfigLoaderUtils.copyProperties;
import static org.apache.skywalking.oap.server.library.util.YamlConfigLoaderUtils.replacePropertyAndLog;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Loads the config the way the OAP loads its application.yml: the placeholder is replaced, YAML converts the value,
 * and the value is set into the field.
 */
class StorageModuleElasticsearchConfigTest {
    private static final String NAME = "enableMetricsTimeSeries";

    @Test
    void enableMetricsTimeSeriesTakesEachOfItsValues() throws Exception {
        assertEquals(Boolean.FALSE, load("${SW_STORAGE_ES_ENABLE_METRICS_TIME_SERIES_UNSET:false}"));
        for (final String value : List.of("false", "true", "auto", "AUTO")) {
            assertEquals(value, String.valueOf(load(value)));
        }
        assertEquals(Boolean.TRUE, load("true"));
        assertEquals("auto", load("auto"));
    }

    @Test
    void enableMetricsTimeSeriesIsAutoByDefault() throws Exception {
        assertEquals("auto", new StorageModuleElasticsearchConfig().getEnableMetricsTimeSeries());

        final Map<String, Map<String, Map<String, Object>>> application;
        try (Reader reader = Files.newBufferedReader(
            Path.of("../../server-starter/src/main/resources/application.yml"))) {
            application = new Yaml().load(reader);
        }
        final Object yamlValue = application.get("storage").get("elasticsearch").get(NAME);
        assertEquals("${SW_STORAGE_ES_ENABLE_METRICS_TIME_SERIES:\"auto\"}", yamlValue);
        assertEquals("auto", load(String.valueOf(yamlValue)));
    }

    /**
     * A system property overrides a setting by the type of the value application.yml loaded, as
     * ApplicationConfigLoader#overrideModuleSettings does, which is in server-starter: a String is replaced as it is,
     * a Boolean by Boolean.valueOf, which turns auto into false. The quoted default of application.yml loads a String.
     */
    @Test
    void systemPropertyOverridesTheQuotedDefaultWithAuto() throws Exception {
        final Properties properties = replace("${SW_STORAGE_ES_ENABLE_METRICS_TIME_SERIES_UNSET:\"false\"}");
        assertEquals("false", properties.get(NAME));
        assertEquals(String.class, properties.get(NAME).getClass());

        properties.put(NAME, "auto");
        assertEquals("auto", copy(properties));
    }

    private static Object load(final String yamlValue) throws Exception {
        return copy(replace(yamlValue));
    }

    private static Properties replace(final String yamlValue) {
        final Properties properties = new Properties();
        properties.put(NAME, yamlValue);
        replacePropertyAndLog(NAME, yamlValue, properties, "elasticsearch", new Yaml());
        return properties;
    }

    private static Object copy(final Properties properties) throws Exception {
        final StorageModuleElasticsearchConfig config = new StorageModuleElasticsearchConfig();
        copyProperties(config, properties, "storage", "elasticsearch");
        return config.getEnableMetricsTimeSeries();
    }
}
