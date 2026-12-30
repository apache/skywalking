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

package org.apache.skywalking.oap.server.storage.plugin.banyandb;

import java.io.FileReader;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.config.DownSamplingConfigService;
import org.apache.skywalking.oap.server.core.storage.annotation.Storage;
import org.apache.skywalking.oap.server.core.storage.StorageModule;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.core.storage.model.StorageModels;
import org.apache.skywalking.oap.server.library.module.ModuleProvider;
import org.apache.skywalking.oap.server.library.util.ResourceUtils;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * The check of each {@code bydb-topn.yml} rule against the tags its measure is sharded by, on the schemas OAP derives
 * for its own metrics: {@code endpoint_cpm} has the sharding key {@code service_id}, and {@code service_resp_time} has
 * none, so it is sharded by its entity, {@code entity_id}.
 */
class MetadataRegistryTopNTest {
    private static final String SHARDED_METRIC = "endpoint_cpm";
    private static final String UNSHARDED_METRIC = "service_resp_time";

    @Test
    void acceptsGroupByTagsWhichAreTheShardingKey() {
        assertDoesNotThrow(() -> register(SHARDED_METRIC, "service_id"));
    }

    @Test
    void acceptsGroupByTagsWhichIncludeTheShardingKey() {
        assertDoesNotThrow(() -> register(SHARDED_METRIC, "attr0", "service_id"));
    }

    @Test
    void rejectsGroupByTagsWithoutTheShardingKey() {
        final IllegalArgumentException e = assertThrows(
            IllegalArgumentException.class, () -> register(SHARDED_METRIC, "attr0"));

        assertEquals("In file [bydb-topn.yml], TopN rule rule of metric endpoint_cpm has groupByTagNames [attr0], which "
                         + "don't include all of the metric's sharding key tags [service_id] (its entity when it has no "
                         + "sharding key). Add [service_id] to its groupByTagNames, or remove the rule, then a top-N "
                         + "query which no rule matches ranks the metric's own data.", e.getMessage());
    }

    @Test
    void rejectsARuleWithoutGroupByTags() {
        for (final String metric : Arrays.asList(SHARDED_METRIC, UNSHARDED_METRIC)) {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> register(metric));

            assertTrue(e.getMessage().contains("has groupByTagNames []"), e.getMessage());
        }
    }

    @Test
    void checksTheEntityOfAMeasureWithoutAShardingKey() {
        assertDoesNotThrow(() -> register(UNSHARDED_METRIC, "entity_id"));
        assertDoesNotThrow(() -> register(UNSHARDED_METRIC, "attr0", "entity_id"));

        final IllegalArgumentException e = assertThrows(
            IllegalArgumentException.class, () -> register(UNSHARDED_METRIC, "attr0"));

        assertTrue(e.getMessage().contains("Add [entity_id] to its groupByTagNames"), e.getMessage());
    }

    @Test
    void acceptsEveryShippedRule() throws Exception {
        final BanyanDBStorageConfig config;
        try (FileReader shipped = new FileReader(OALTestMetrics.shippedFile("bydb-topn.yml"));
             MockedStatic<ResourceUtils> resources = mockStatic(ResourceUtils.class, CALLS_REAL_METHODS)) {
            resources.when(() -> ResourceUtils.read("bydb-topn.yml")).thenReturn(shipped);
            config = loadConfig();
        }
        assertEquals(6, config.getTopNConfigs().values().stream().mapToInt(Map::size).sum());

        for (final Map.Entry<String, Map<String, BanyanDBStorageConfig.TopN>> rules : config.getTopNConfigs().entrySet()) {
            for (final DownSampling downSampling : Arrays.asList(DownSampling.Minute, DownSampling.Hour, DownSampling.Day)) {
                register(config, rules.getKey(), downSampling);

                final MetadataRegistry.Schema schema = MetadataRegistry.INSTANCE.findMetricMetadata(rules.getKey(), downSampling);
                assertNotNull(schema.getTopNSpecs(), rules.getKey());
                assertEquals(rules.getValue().size(), schema.getTopNSpecs().size(), rules.getKey());
            }
        }
    }

    /** Registers the metric's measure with one TopN rule, named {@code rule}, which groups by these tags. */
    private static void register(String metric, String... groupByTagNames) throws Exception {
        final BanyanDBStorageConfig config = loadConfig();
        final BanyanDBStorageConfig.TopN rule = new BanyanDBStorageConfig.TopN();
        rule.setName("rule");
        rule.setGroupByTagNames(groupByTagNames.length == 0 ? null : Arrays.asList(groupByTagNames));
        config.getTopNConfigs().clear();
        config.getTopNConfigs().put(metric, Collections.singletonMap("rule", rule));
        register(config, metric, DownSampling.Minute);
    }

    private static void register(BanyanDBStorageConfig config, String metric, DownSampling downSampling) throws Exception {
        final Class<? extends Metrics> metricsClass = OALTestMetrics.metricsClass(metric);
        final Model model = new StorageModels().add(
            metricsClass, OALTestMetrics.scopeId(metricsClass), new Storage(metric, true, downSampling),
            StorageManipulationOpt.runtimeApply());
        MetadataRegistry.INSTANCE.registerMeasureModel(
            model, config, new DownSamplingConfigService(Arrays.asList("Hour", "Day")));
    }

    private static BanyanDBStorageConfig loadConfig() throws Exception {
        final ModuleProvider provider = mock(ModuleProvider.class);
        when(provider.getModule()).thenReturn(new StorageModule());
        when(provider.name()).thenReturn("banyandb");
        return new BanyanDBConfigLoader(provider).loadConfig();
    }
}
