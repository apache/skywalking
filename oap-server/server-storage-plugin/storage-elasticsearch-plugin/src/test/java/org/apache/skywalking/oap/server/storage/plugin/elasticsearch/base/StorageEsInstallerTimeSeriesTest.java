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

package org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.skywalking.library.elasticsearch.ElasticSearchVersion;
import org.apache.skywalking.library.elasticsearch.response.Index;
import org.apache.skywalking.library.elasticsearch.response.IndexTemplate;
import org.apache.skywalking.library.elasticsearch.response.Mappings;
import org.apache.skywalking.oap.server.core.RunningMode;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.manual.relation.service.ServiceRelationServerSideMetrics;
import org.apache.skywalking.oap.server.core.analysis.manual.service.ServiceTraffic;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.StorageException;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.ElasticSearch;
import org.apache.skywalking.oap.server.core.storage.annotation.Storage;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.core.storage.model.StorageModels;
import org.apache.skywalking.oap.server.library.client.elasticsearch.ElasticSearchClient;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.StorageModuleElasticsearchConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The templates of the time series tables, observed through the templates the installer puts at boot. The client
 * is a mock: a template it returns has the settings values as strings, as Elasticsearch returns them.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class StorageEsInstallerTimeSeriesTest {
    private static final ElasticSearchVersion ES_9_6 = ElasticSearchVersion.of("ElasticSearch", "9.6.0");
    private static final String VALUE = "es_ts_installer_value";
    private static final String DETAIL = "es_ts_installer_detail";
    private static final String TAGS = "es_ts_installer_tags";
    private static final String BINARY = "es_ts_installer_binary";

    private static MockedStatic<DefaultScopeDefine> DEFAULT_SCOPE_DEFINE_MOCKED_STATIC;

    private static final List<String> LOGS = new CopyOnWriteArrayList<>();
    private static final AbstractAppender APPENDER =
        new AbstractAppender("es-ts-installer", null, null, true, Property.EMPTY_ARRAY) {
            @Override
            public void append(final LogEvent event) {
                LOGS.add(event.getLevel() + " " + event.getMessage().getFormattedMessage());
            }
        };

    @Mock
    private ElasticSearchClient client;

    @Mock
    private ModuleManager moduleManager;

    /**
     * The models registered before the storage starts.
     */
    private final List<Model> registeredModels = new ArrayList<>();

    @Captor
    private ArgumentCaptor<Map<String, Object>> settingsCaptor;

    @Captor
    private ArgumentCaptor<Mappings> mappingsCaptor;

    private StorageModuleElasticsearchConfig config;

    @BeforeAll
    static void mockScopes() {
        DEFAULT_SCOPE_DEFINE_MOCKED_STATIC = mockStatic(DefaultScopeDefine.class);
        DEFAULT_SCOPE_DEFINE_MOCKED_STATIC.when(() -> DefaultScopeDefine.nameOf(-1)).thenReturn("any");
        APPENDER.start();
        installerLogger().addAppender(APPENDER);
    }

    @AfterAll
    static void closeScopes() {
        DEFAULT_SCOPE_DEFINE_MOCKED_STATIC.close();
        installerLogger().removeAppender(APPENDER);
        APPENDER.stop();
    }

    private static Logger installerLogger() {
        return (Logger) LoggerContext.getContext(false).getLogger(StorageEsInstaller.class.getName());
    }

    @BeforeEach
    void turnOn() {
        TimeSeriesFixture.clearRegister();
        config = new StorageModuleElasticsearchConfig();
        switchTimeSeries(true);
        when(client.version()).thenReturn(ES_9_6);
        when(client.formatIndexName(anyString())).thenAnswer(i -> i.getArgument(0));
        when(client.createOrUpdateTemplate(anyString(), anyMap(), any(), anyInt())).thenReturn(true);
        when(client.createIndex(anyString())).thenReturn(true);
        registeredModels.clear();
        LOGS.clear();
    }

    @AfterEach
    void turnOff() {
        IndexController.INSTANCE.setEnableMetricsTimeSeries(false);
        IndexController.INSTANCE.setLogicSharding(false);
        TimeSeriesFixture.clearRegister();
    }

    @Test
    void settingsOfATimeSeriesTable() throws Exception {
        final Map<String, List<Object>> merged = flatten(install(metricModel("es_ts_installer_merged")).settings);
        assertEquals(List.of("time_series"), strings(merged, "index.mode"));
        assertEquals(
            List.of(List.of("series_id", "granularity", "metric_table")),
            merged.get("index.routing_path")
        );
        assertEquals(List.of("false"), strings(merged, "index.mapping.synthetic_id"));

        config.setEnableTimeSeriesSyntheticId(true);
        final Map<String, List<Object>> syntheticId = flatten(install(metricModel("es_ts_installer_synthetic")).settings);
        assertEquals(List.of("time_series"), strings(syntheticId, "index.mode"));
        assertFalse(syntheticId.containsKey("index.mapping.synthetic_id"), syntheticId::toString);

        config.setEnableTimeSeriesSyntheticId(false);
        when(client.version()).thenReturn(ElasticSearchVersion.of("ElasticSearch", "9.3.0"));
        final Map<String, List<Object>> es93 = flatten(install(metricModel("es_ts_installer_93")).settings);
        assertEquals(List.of("time_series"), strings(es93, "index.mode"));
        assertFalse(es93.containsKey("index.mapping.synthetic_id"), es93::toString);

        when(client.version()).thenReturn(ES_9_6);
        switchLogicSharding(true);
        final Map<String, List<Object>> standalone = flatten(
            install(metricModel("es_ts_installer_standalone")).settings);
        assertEquals(List.of(List.of("series_id", "granularity")), standalone.get("index.routing_path"));
    }

    @Test
    void storedTextColumnsAreAlsoStoredBeforeElasticsearch89() throws Exception {
        final Map<String, Object> storedText = Map.of(
            "type", "text", "index", false,
            "fields", Map.of("raw", Map.of("type", "keyword", "index", false, "ignore_above", 1))
        );
        final Map<String, Object> dimension = Map.of("type", "keyword", "time_series_dimension", true, "index", true);
        Map<String, Object> first = null;
        for (final String version : List.of("8.9.0", "8.13.4", "8.15.5", "8.17.2", "9.6.0")) {
            final Mappings mappings = mappingsOn(version);
            assertEquals(Map.of("type", "long"), field(mappings, VALUE), version);
            assertEquals(storedText, field(mappings, DETAIL), version);
            assertEquals(storedText, field(mappings, BINARY), version);
            for (final String name : List.of("series_id", "granularity", "metric_table")) {
                assertEquals(dimension, field(mappings, name), version + " " + name);
            }
            assertEquals(Map.of("type", "date"), field(mappings, "@timestamp"), version);
            if (first == null) {
                first = mappings.getProperties();
            }
            assertEquals(first, mappings.getProperties(), version);
        }

        final Map<String, Object> alsoStored = new HashMap<>(storedText);
        alsoStored.put("store", true);
        final Map<String, Object> expected = new HashMap<>(first);
        expected.put(DETAIL, alsoStored);
        expected.put(BINARY, alsoStored);
        for (final String version : List.of("8.5.0", "8.7.1", "8.8.2")) {
            assertEquals(expected, mappingsOn(version).getProperties(), version);
        }
    }

    private Mappings mappingsOn(final String version) throws Exception {
        when(client.version()).thenReturn(ElasticSearchVersion.of("ElasticSearch", version));
        return install(metricModel("es_ts_installer_mappings_" + version.replace('.', '_'))).mappings;
    }

    @Test
    void mappingsOfAPlainTableKeepTheColumnsWithoutDocValues() throws Exception {
        final Model traffic = new StorageModels().add(
            ServiceTraffic.class, -1, new Storage("es_ts_installer_plain", false, DownSampling.Minute),
            StorageManipulationOpt.bootInstall()
        );
        final Map<String, Object> on = install(traffic).mappings.getProperties();
        assertEquals(Map.of("type", "keyword", "doc_values", false), on.get(ServiceTraffic.SERVICE_ID));

        switchTimeSeries(false);
        assertEquals(install(traffic).mappings.getProperties(), on);
    }

    @Test
    void configuredTimeSeriesSettingsFailTheBoot() throws Exception {
        final Map<String, String> specificToKey = new LinkedHashMap<>();
        specificToKey.put("{\"metrics-all\":{\"mode\":\"standard\"}}", "index.mode");
        specificToKey.put("{\"metrics-all\":{\"index.mode\":\"standard\"}}", "index.mode");
        specificToKey.put("{\"metrics-all\":{\"index\":{\"mode\":\"standard\"}}}", "index.mode");
        specificToKey.put("{\"metrics-all\":{\"routing_path\":[\"series_id\"]}}", "index.routing_path");
        specificToKey.put("{\"metrics-all\":{\"index.routing_path\":[\"series_id\"]}}", "index.routing_path");
        specificToKey.put("{\"metrics-all\":{\"mapping\":{\"synthetic_id\":true}}}", "index.mapping.synthetic_id");
        specificToKey.put("{\"metrics-all\":{\"mapping.synthetic_id\":true}}", "index.mapping.synthetic_id");
        specificToKey.put("{\"metrics-all\":{\"index.mapping.synthetic_id\":true}}", "index.mapping.synthetic_id");
        specificToKey.put(
            "{\"metrics-all\":{\"index.mapping\":{\"synthetic_id\":true}}}", "index.mapping.synthetic_id");
        for (final Map.Entry<String, String> specific : specificToKey.entrySet()) {
            config.setSpecificIndexSettings(specific.getKey());
            final StorageException e = assertBootFails(metricModel("es_ts_installer_specific"), specific.getKey());
            assertTrue(e.getMessage().contains("[" + specific.getValue() + "]"), e.getMessage());
        }
        config.setSpecificIndexSettings("");
        config.setAdvanced("{\"number_of_replicas\":\"2\"}");
        final Map<String, List<Object>> unprefixed = flatten(
            install(metricModel("es_ts_installer_unprefixed")).settings);
        assertEquals(List.of("time_series"), strings(unprefixed, "index.mode"));
        assertEquals(List.of("2"), strings(unprefixed, "number_of_replicas"));

        config.setAdvanced("");
        config.setSpecificIndexSettings("{\"metrics-all\":{\"mapping\":{\"total_fields\":{\"limit\":2000}}}}");
        final Map<String, List<Object>> other = flatten(install(metricModel("es_ts_installer_other")).settings);
        assertEquals(List.of("time_series"), strings(other, "index.mode"));
        assertEquals(List.of("false"), strings(other, "index.mapping.synthetic_id"));
        assertEquals(1, strings(other, "index.mapping.total_fields.limit").size(), other::toString);
        assertEquals(
            2000, new BigDecimal(strings(other, "index.mapping.total_fields.limit").get(0)).intValueExact());
    }

    @Test
    void configuredTimeSeriesSettingsOfAdvancedFailTheStart() {
        final Map<String, String> advancedToKey = new LinkedHashMap<>();
        advancedToKey.put("{\"index\":{\"mode\":\"time_series\"}}", "index.mode");
        advancedToKey.put("{\"index.mode\":\"time_series\"}", "index.mode");
        advancedToKey.put("{\"index.mode\":\"standard\"}", "index.mode");
        advancedToKey.put("{\"index.routing_path\":[\"series_id\"]}", "index.routing_path");
        advancedToKey.put("{\"index.mapping\":{\"synthetic_id\":true}}", "index.mapping.synthetic_id");
        advancedToKey.put("{\"index.mapping.synthetic_id\":true}", "index.mapping.synthetic_id");
        advancedToKey.put("{\"mode\":\"time_series\"}", "index.mode");
        advancedToKey.put("{\"routing_path\":[\"series_id\"]}", "index.routing_path");
        advancedToKey.put("{\"mapping\":{\"synthetic_id\":true}}", "index.mapping.synthetic_id");
        advancedToKey.put("{\"mapping.synthetic_id\":true}", "index.mapping.synthetic_id");
        advancedToKey.forEach((advanced, key) -> {
            config.setAdvanced(advanced);
            final Exception e = assertThrows(
                IllegalStateException.class, () -> installer().preInstallCheck(registeredModels), advanced);
            assertTrue(e.getMessage().contains("[" + key + "]"), e.getMessage());
            assertTrue(e.getMessage().contains("remove them from advanced"), e.getMessage());
        });

        switchTimeSeries(false);
        for (final String advanced : advancedToKey.keySet()) {
            config.setAdvanced(advanced);
            assertDoesNotThrow(() -> installer().preInstallCheck(registeredModels), advanced);
        }
    }

    @Test
    void rejectsElasticsearchBefore85() throws Exception {
        for (final String version : List.of("7.10.2", "8.4.3")) {
            assertRejected(
                ElasticSearchVersion.of("ElasticSearch", version), "requires Elasticsearch 8.5+, the cluster is "
                    + ElasticSearchVersion.of("ElasticSearch", version));
        }

        when(client.version()).thenReturn(ElasticSearchVersion.of("ElasticSearch", "8.5.0"));
        final Map<String, List<Object>> es85 = flatten(install(metricModel("es_ts_installer_es85")).settings);
        assertEquals(List.of("time_series"), strings(es85, "index.mode"));

        when(client.version()).thenReturn(ElasticSearchVersion.of("ElasticSearch", "8.4.3"));
        switchTimeSeries(false);
        assertNoTimeSeries(install(metricModel("es_ts_installer_es84_off")));
    }

    @Test
    void modelsOfATableShareTheSpecificMappingSettings() throws Exception {
        config.setSpecificIndexSettings("{\"metrics-all\":{\"mapping\":{\"total_fields\":{\"limit\":2000}}}}");
        storeTemplates();
        final Model first = metricModel("es_ts_installer_shared_first");
        final Model second = metricModel("es_ts_installer_shared_second");
        assertPutOnce(first, second);

        clearInvocations(client);
        final StorageEsInstaller installer = installer();
        installer.preInstallCheck(registeredModels);
        installer.whenCreating(first, StorageManipulationOpt.bootInstall());
        installer.whenCreating(second, StorageManipulationOpt.bootInstall());
        verify(client, never()).createOrUpdateTemplate(anyString(), anyMap(), any(), anyInt());
    }

    @Test
    void syntheticIdOnKeepsTheConfiguredSyntheticId() throws Exception {
        config.setEnableTimeSeriesSyntheticId(true);
        config.setAdvanced("{\"index\":{\"mapping\":{\"synthetic_id\":false}}}");
        final Map<String, List<Object>> nested = flatten(
            install(metricModel("es_ts_installer_synthetic_nested")).settings);
        assertEquals(List.of("time_series"), strings(nested, "index.mode"));
        assertEquals(List.of("false"), strings(nested, "index.mapping.synthetic_id"));

        config.setAdvanced("{\"index.mapping.synthetic_id\":false}");
        final Map<String, List<Object>> flat = flatten(
            install(metricModel("es_ts_installer_synthetic_flat")).settings);
        assertEquals(List.of("false"), strings(flat, "index.mapping.synthetic_id"));
    }

    @Test
    void indexObjectOfAdvancedReplacesTheSpecificSettings() throws Exception {
        config.setAdvanced("{\"index\":{\"codec\":\"best_compression\",\"mapping\":{\"ignore_malformed\":true}}}");
        config.setSpecificIndexSettings("{\"metrics-all\":{\"number_of_replicas\":\"3\"}}");
        final Map<String, List<Object>> settings = flatten(
            install(metricModel("es_ts_installer_advanced_specific")).settings);
        assertFalse(settings.containsKey("index.number_of_replicas"), settings::toString);
        assertEquals(List.of("best_compression"), strings(settings, "index.codec"));
        assertEquals(List.of("true"), strings(settings, "index.mapping.ignore_malformed"));
        assertEquals(List.of("false"), strings(settings, "index.mapping.synthetic_id"));
        assertEquals(List.of("time_series"), strings(settings, "index.mode"));
    }

    @Test
    void rejectsOnlyOpenSearch() throws Exception {
        for (final String version : List.of("3.1.0", "8.16.0", "9.6.0")) {
            assertRejected(ElasticSearchVersion.of("OpenSearch", version), "does not support OpenSearch");
        }

        for (final String version : List.of("8.5.0", "8.7.1", "8.15.5", "8.16.0")) {
            when(client.version()).thenReturn(ElasticSearchVersion.of("ElasticSearch", version));
            final Map<String, List<Object>> settings = flatten(
                install(metricModel("es_ts_installer_" + version.replace('.', '_'))).settings);
            assertEquals(List.of("time_series"), strings(settings, "index.mode"), version);
            assertFalse(settings.containsKey("index.mapping.synthetic_id"), settings::toString);
        }
    }

    @Test
    void bootChecksAndPlainModels() throws Exception {
        when(client.version()).thenReturn(ElasticSearchVersion.of("OpenSearch", "2.4.0"));
        switchTimeSeries(false);
        final Template openSearchOff = install(metricModel("es_ts_installer_opensearch_off"));
        assertNoTimeSeries(openSearchOff);

        switchTimeSeries(true);
        when(client.version()).thenReturn(ES_9_6);
        final Model excludes = new StorageModels().add(
            ExcludingTestMetrics.class, -1, new Storage("es_ts_installer_excludes", true, DownSampling.Minute),
            StorageManipulationOpt.bootInstall()
        );
        clearInvocations(client);
        final IllegalArgumentException e = assertThrows(
            IllegalArgumentException.class, () -> boot(installer(), excludes));
        assertTrue(e.getMessage().contains("_source"), e.getMessage());
        assertTrue(e.getMessage().contains("es_ts_installer_excludes"), e.getMessage());
        verify(client, never()).createOrUpdateTemplate(anyString(), anyMap(), any(), anyInt());

        final Model traffic = new StorageModels().add(
            ServiceTraffic.class, -1, new Storage("es_ts_installer_traffic", false, DownSampling.Minute),
            StorageManipulationOpt.bootInstall()
        );
        assertNoTimeSeries(install(traffic));
    }

    @Test
    void plainMetricsIndicesFailTheStartOfTimeSeries() {
        indices(Map.of(
            "metrics-all-20261201", index(false),
            IndexController.METRICS_META_TABLE_NAME + "-20261228", index(false)
        ));
        final IllegalStateException e = assertStartFails();
        assertTrue(e.getMessage().contains("enableMetricsTimeSeries is true"), e.getMessage());
        assertTrue(e.getMessage().contains("1 plain metrics indices, metrics-all-20261201."), e.getMessage());
        assertTrue(e.getMessage().contains(
            "Set enableMetricsTimeSeries to false or auto, use another namespace, or delete these indices."),
                   e.getMessage());
    }

    @Test
    void timeSeriesMetricsIndicesFailTheStartOfPlain() {
        switchTimeSeries(false);
        indices(Map.of(
            "metrics-all-20261227", index(true),
            "metrics-all-20261101", index(true)
        ));
        final IllegalStateException e = assertStartFails();
        assertTrue(e.getMessage().contains("enableMetricsTimeSeries is false"), e.getMessage());
        assertTrue(
            e.getMessage().contains("2 time series metrics indices, metrics-all-20261101 and others."),
            e.getMessage());
        assertTrue(e.getMessage().contains(
            "Set enableMetricsTimeSeries to true or auto, use another namespace, or delete these indices."),
                   e.getMessage());
    }

    @Test
    void metricsIndicesOfBothModesFailTheStartOfTrueAndFalse() {
        indices(Map.of(
            "metrics-all-20261201", index(true),
            "meter-avg-20261201", index(false)
        ));
        for (final boolean on : List.of(true, false)) {
            switchTimeSeries(on);
            final IllegalStateException e = assertStartFails();
            assertTrue(e.getMessage().contains(
                "enableMetricsTimeSeries is " + on + ", but the namespace has metrics indices of both modes, "
                    + "1 [metrics-all-20261201] time series and 1 [meter-avg-20261201] plain. Delete the metrics "
                    + "indices of one mode, or use another namespace."), e.getMessage());
        }
    }

    @Test
    void rejectionsOfTrueTellTheWayOut() {
        for (final ElasticSearchVersion version : List.of(
            ElasticSearchVersion.of("OpenSearch", "2.11.0"), ElasticSearchVersion.of("ElasticSearch", "8.4.3"))) {
            assertRejected(version, "the cluster is " + version + ". Set enableMetricsTimeSeries to false or auto.");
        }
    }

    @Test
    void metricsIndicesOfTheSwitchKeepTheStart() throws Exception {
        indices(Map.of("metrics-all-20261228", index(true)));
        assertMetricsIndicesChecked();
        // The synthetic _id applies to the indices created from now on.
        config.setEnableTimeSeriesSyntheticId(true);
        assertMetricsIndicesChecked();

        switchTimeSeries(false);
        indices(Map.of("metrics-all-20261228", index(false)));
        assertMetricsIndicesChecked();

        // The index listed is gone when its mode is read.
        when(client.getIndexNames()).thenReturn(Set.of("metrics-all-20261228"));
        when(client.getIndexModes(any())).thenReturn(Map.of());
        assertMetricsIndicesChecked();
        switchTimeSeries(true);
        assertMetricsIndicesChecked();
    }

    @Test
    void clusterWithoutTimeSeriesIndicesIsNotChecked() throws Exception {
        switchTimeSeries(false);
        for (final ElasticSearchVersion version : List.of(
            ElasticSearchVersion.of("OpenSearch", "2.4.0"), ElasticSearchVersion.of("ElasticSearch", "8.4.3"))) {
            when(client.version()).thenReturn(version);
            install(metricModel("es_ts_installer_unchecked"));
            verify(client, never()).getIndexModes(any());
        }
    }

    @Test
    void onlyTheMetricsIndicesWithATimeBucketOfTheNamespaceAreChecked() throws Exception {
        when(client.formatIndexName(anyString())).thenAnswer(i -> "ns_" + i.getArgument(0));
        switchLogicSharding(true);
        registeredModels.add(new Model(
            "es_ts_installer_relation", List.of(), 0, DownSampling.Minute, false,
            ServiceRelationServerSideMetrics.class, true, null, null, null));
        registeredModels.add(new Model(
            "es_ts_installer_traffic", List.of(), 0, DownSampling.Minute, false, ServiceTraffic.class, false, null,
            null, null));
        indices(Map.of(
            "ns_metrics-all-20261228", index(true),
            "ns_metrics-meta-20261228", index(false),
            "ns_es_ts_installer_traffic-20261228", index(false),
            "ns_metrics-cpm", index(false),
            "other_metrics-cpm-20261228", index(false),
            ".ds-metrics-system.cpu-default-2026.12.28-000001", index(false)
        ));
        assertMetricsIndicesChecked();
        verify(client).getIndexModes(argThat(patterns -> new ArrayList<>(patterns).equals(
            List.of("ns_metrics-*", "ns_meter-*", "ns_es_ts_installer_relation-*"))));

        indices(Map.of("ns_es_ts_installer_relation-20261201", index(false)));
        assertTrue(assertStartFails().getMessage().contains("ns_es_ts_installer_relation-20261201"));
        indices(Map.of("ns_meter-avg-20261201", index(false)));
        assertTrue(assertStartFails().getMessage().contains("ns_meter-avg-20261201"));
    }

    @Test
    void updatesTheTemplateOnce() throws Exception {
        final Map<String, IndexTemplate> templates = storeTemplates();
        final Model first = metricModel("es_ts_installer_once_first");
        final Model second = metricModel("es_ts_installer_once_second");
        boot(installer(), first);

        clearInvocations(client);
        boot(installer(), first);
        verify(client, never()).createOrUpdateTemplate(anyString(), anyMap(), any(), anyInt());

        stored(templates).put("number_of_shards", "5");
        assertPutOnce(first, second);
        assertEquals("1", stored(templates).get("number_of_shards"));

        castMap(stored(templates).computeIfAbsent("mapping", k -> new HashMap<String, Object>()))
            .put("synthetic_id", "true");
        assertPutOnce(first, second);
        assertEquals("false", castMap(stored(templates).get("mapping")).get("synthetic_id"));

        stored(templates).put("routing_path", List.of("series_id", "granularity"));
        assertPutOnce(first);
        assertEquals(List.of("series_id", "granularity", "metric_table"), stored(templates).get("routing_path"));
    }

    @Test
    void falseReadsTheModesOfTheListedMetricsIndicesOnly() throws Exception {
        switchTimeSeries(false);
        when(client.version()).thenReturn(ElasticSearchVersion.of("OpenSearch", "2.4.0"));
        indices(Map.of(
            "records-all-20261228", index(true),
            IndexController.METRICS_META_TABLE_NAME + "-20261228", index(true),
            "metrics-all", index(true)
        ));
        assertMode(false);
        verify(client, never()).getIndexModes(any());
        verify(client, never()).version();

        indices(Map.of("metrics-all-20261228", index(false)));
        assertMode(false);
        verify(client, times(1)).getIndexModes(any());
        verify(client, never()).version();
    }

    @Test
    void trueWithoutPlainMetricsIndicesIsTimeSeries() throws Exception {
        assertMode(true);
        verify(client, never()).getIndexModes(any());

        indices(Map.of("metrics-all-20261228", index(true)));
        assertMode(true);
        verify(client, times(1)).getIndexModes(any());
    }

    @Test
    void autoOnAClusterWithoutTimeSeriesIndicesIsPlain() throws Exception {
        config.setEnableMetricsTimeSeries("auto");
        when(client.getIndexNames()).thenReturn(Set.of("metrics-all-20261228"));
        templates(Map.of(IndexController.METRICS_LOGIC_TABLE_NAME, true));
        for (final ElasticSearchVersion version : List.of(
            ElasticSearchVersion.of("OpenSearch", "3.1.0"), ElasticSearchVersion.of("ElasticSearch", "8.4.3"))) {
            when(client.version()).thenReturn(version);
            assertMode(false);
            verify(client, never()).getIndexModes(any());
        }
    }

    @Test
    void autoFollowsTheMetricsIndices() throws Exception {
        config.setEnableMetricsTimeSeries("auto");
        templates(Map.of(IndexController.METRICS_LOGIC_TABLE_NAME, false));
        indices(Map.of("metrics-all-20261228", index(true), "records-all-20261228", index(false)));
        assertMode(true);

        templates(Map.of(IndexController.METRICS_LOGIC_TABLE_NAME, true));
        indices(Map.of("meter-avg-20261228", index(false), "records-all-20261228", index(true)));
        assertMode(false);
        assertTrue(LOGS.contains("INFO enableMetricsTimeSeries is auto: the metrics indices of the namespace are "
                                     + "plain, so metrics are stored in plain indices"), LOGS::toString);
    }

    @Test
    void autoFailsTheStartOnMetricsIndicesOfBothModes() {
        config.setEnableMetricsTimeSeries("auto");
        indices(Map.of(
            "metrics-all-20261201", index(true),
            "metrics-all-20261202", index(true),
            "metrics-all-20261203", index(true),
            "metrics-all-20261204", index(true),
            "meter-avg-20261201", index(false)
        ));
        final IllegalStateException e = assertStartFails();
        assertTrue(e.getMessage().contains(
            "metrics indices of both modes, 4 [metrics-all-20261201, metrics-all-20261202, metrics-all-20261203] and "
                + "others time series and 1 [meter-avg-20261201] plain."), e.getMessage());
    }

    @Test
    void autoWithoutMetricsIndicesFollowsTheMetricsTemplates() throws Exception {
        config.setEnableMetricsTimeSeries("auto");
        final Map<String, Boolean> timeSeries = new HashMap<>();
        timeSeries.put(IndexController.METRICS_LOGIC_TABLE_NAME, true);
        timeSeries.put(IndexController.METRICS_META_TABLE_NAME, false);
        timeSeries.put("records-all", false);
        timeSeries.put("metrics-mappings", false);
        templates(timeSeries);
        assertMode(true);

        templates(Map.of(IndexController.METRICS_LOGIC_TABLE_NAME, false, "metrics-mappings", true));
        assertMode(false);

        switchLogicSharding(true);
        templates(Map.of(IndexController.METRICS_LOGIC_TABLE_NAME, true, "metrics-cpm", false));
        final IllegalStateException e = assertStartFails();
        assertTrue(e.getMessage().contains(
            "templates of both modes, 1 [metrics-all] time series and 1 [metrics-cpm] plain."), e.getMessage());
    }

    @Test
    void autoInACleanNamespaceIsTimeSeries() throws Exception {
        config.setEnableMetricsTimeSeries("auto");
        templates(Map.of("records-all", false));
        assertMode(true);
        assertTrue(LOGS.contains("INFO enableMetricsTimeSeries is auto: the namespace has no metrics index and "
                                     + "the cluster is " + ES_9_6 + ", so metrics are stored in time series indices"),
                   LOGS::toString);
    }

    @Test
    void autoOfANoInitOapInACleanNamespaceIsTimeSeriesWithoutWaiting() {
        config.setEnableMetricsTimeSeries("auto");
        assertNoInitMode(true);
    }

    @Test
    void autoOfANoInitOapFollowsThePlainMetricsTemplate() {
        config.setEnableMetricsTimeSeries("auto");
        templates(Map.of(IndexController.METRICS_LOGIC_TABLE_NAME, false));
        assertNoInitMode(false);
    }

    @Test
    void autoOfANoInitOapTakesANamespaceOfOnlyMetricsMetaForAClean() {
        config.setEnableMetricsTimeSeries("auto");
        templates(Map.of(IndexController.METRICS_META_TABLE_NAME, false));
        assertNoInitMode(true);

        templates(Map.of());
        indices(Map.of(IndexController.METRICS_META_TABLE_NAME + "-20261228", index(false)));
        assertNoInitMode(true);
    }

    /**
     * advanced applies to the templates of the plain indices too, so a no-init OAP checks it before any table.
     */
    @Test
    void noInitFailsOnTimeSeriesSettingsOfAdvanced() throws Exception {
        final Model model = installedTimeSeriesModel();
        config.setAdvanced("{\"index.mode\":\"standard\"}");
        RunningMode.setMode("no-init");
        try {
            final IllegalStateException e = assertThrows(IllegalStateException.class, () -> boot(installer(), model));
            assertTrue(e.getMessage().contains("[index.mode]"), e.getMessage());
        } finally {
            RunningMode.setMode("default");
        }
    }

    /**
     * A no-init OAP doesn't check the settings of the tables, the specific settings included.
     */
    @Test
    void noInitDoesNotCheckTimeSeriesSettingsOfTheSpecificSettings() throws Exception {
        final Model model = installedTimeSeriesModel();
        config.setSpecificIndexSettings("{\"metrics-all\":{\"mode\":\"standard\"}}");
        clearInvocations(client);
        RunningMode.setMode("no-init");
        try {
            boot(installer(), model);
        } finally {
            RunningMode.setMode("default");
        }
        assertTrue(IndexController.INSTANCE.isEnableMetricsTimeSeries());
        verify(client, never()).createOrUpdateTemplate(anyString(), anyMap(), any(), anyInt());
    }

    /**
     * A template of one mode can have every field name of the other, so a no-init OAP of the other mode waits for the
     * init OAP to put the template of its mode, instead of writing to the indices created from the template left.
     */
    @Test
    void plainNoInitWaitsForThePlainMetricsTemplate() throws Exception {
        switchLogicSharding(true);
        final Map<String, IndexTemplate> templates = storeTemplates();
        final Model model = metricModel("es_ts_installer_no_init_plain");
        boot(installer(), model);
        assertTrue(isTimeSeriesTemplate(templates, model));
        assertTrue(isReadyForNoInit(model));

        switchTimeSeries(false);
        assertFalse(isReadyForNoInit(model));
    }

    /**
     * The plain template put over a time series one keeps the time series fields.
     */
    @Test
    void timeSeriesNoInitWaitsForTheTimeSeriesMetricsTemplate() throws Exception {
        switchLogicSharding(true);
        final Map<String, IndexTemplate> templates = storeTemplates();
        final Model model = metricModel("es_ts_installer_no_init_time_series");
        boot(installer(), model);
        switchTimeSeries(false);
        TimeSeriesFixture.clearRegister();
        boot(installer(), model);
        assertFalse(isTimeSeriesTemplate(templates, model));
        assertTrue(isReadyForNoInit(model));

        switchTimeSeries(true);
        assertFalse(isReadyForNoInit(model));
    }

    /**
     * The time series template of a table whose columns all have doc values has the fields of the plain one, and the
     * plain settings don't compare the mode, so the template is put by its mode.
     */
    @Test
    void plainOapPutsItsTemplateOverTheTimeSeriesOneOfTheSameFields() throws Exception {
        switchLogicSharding(true);
        final Map<String, IndexTemplate> templates = storeTemplates();
        final Model model = new StorageModels().add(
            DocValuesTestMetrics.class, -1, new Storage("es_ts_installer_doc_values", true, DownSampling.Minute),
            StorageManipulationOpt.bootInstall()
        );
        boot(installer(), model);
        assertTrue(isTimeSeriesTemplate(templates, model));

        switchTimeSeries(false);
        TimeSeriesFixture.clearRegister();
        assertPutOnce(model);
        assertFalse(isTimeSeriesTemplate(templates, model));
    }

    private boolean isReadyForNoInit(final Model model) throws Exception {
        TimeSeriesFixture.clearRegister();
        final StorageEsInstaller installer = installer();
        RunningMode.setMode("no-init");
        try {
            installer.preInstallCheck(registeredModels);
            return installer.checkCompatible(model, StorageManipulationOpt.bootInstall()).isAllExist();
        } finally {
            RunningMode.setMode("default");
        }
    }

    private static boolean isTimeSeriesTemplate(final Map<String, IndexTemplate> templates, final Model model) {
        final IndexTemplate template = templates.get(IndexController.INSTANCE.getTableName(model));
        return "time_series".equals(castMap(template.getSettings().get("index")).get("mode"));
    }

    /**
     * Installs the time series template of a model, which an auto OAP then lists in the namespace.
     */
    private Model installedTimeSeriesModel() throws Exception {
        final Model model = metricModel("es_ts_installer_no_init_settings");
        registeredModels.add(model);
        final Map<String, IndexTemplate> stored = storeTemplates();
        boot(installer(), model);
        when(client.getTemplates()).thenReturn(new HashMap<>(stored));
        config.setEnableMetricsTimeSeries("auto");
        return model;
    }

    @Test
    void flatSyntheticIdIsComparedWithTheNestedOneOfTheTemplate() throws Exception {
        config.setEnableTimeSeriesSyntheticId(true);
        final Map<String, IndexTemplate> templates = storeTemplates();
        final Model model = metricModel("es_ts_installer_flat_synthetic_id");
        boot(installer(), model);
        assertFalse(stored(templates).containsKey("mapping"), stored(templates)::toString);

        config.setSpecificIndexSettings("{\"metrics-all\":{\"mapping.synthetic_id\":false}}");
        assertPutOnce(model);
        assertEquals("false", castMap(stored(templates).get("mapping")).get("synthetic_id"));
        assertPutNever(model);

        config.setSpecificIndexSettings("");
        config.setAdvanced("{\"index.mapping.synthetic_id\":true}");
        assertPutOnce(model);
        assertEquals("true", castMap(stored(templates).get("mapping")).get("synthetic_id"));
        assertPutNever(model);
    }

    @Test
    void valuesOtherThanAutoTrueAndFalseFailTheStart() throws Exception {
        config.setEnableMetricsTimeSeries("yes");
        final IllegalStateException e = assertThrows(
            IllegalStateException.class, () -> installer().preInstallCheck(registeredModels));
        assertTrue(e.getMessage().contains("enableMetricsTimeSeries is yes, which is none of auto, true and false"),
                   e.getMessage());

        config.setEnableMetricsTimeSeries("AUTO");
        assertMode(true);
        config.setEnableMetricsTimeSeries("False");
        assertMode(false);
    }

    @Test
    void autoFailsTheStartWhenTheNamespaceCantBeRead() {
        config.setEnableMetricsTimeSeries("auto");
        indices(Map.of("metrics-all-20261228", index(true)));
        when(client.getIndexModes(any())).thenThrow(new IllegalStateException("refused"));
        final String settings = assertStartFails().getMessage();
        assertTrue(settings.contains("OAP can't read the settings of its metrics indices [metrics-*, meter-*]: refused. "
                                         + "Grant OAP the permission to do so."), settings);
        assertTrue(settings.contains("check first which mode the existing metrics indices are"), settings);

        when(client.getIndexNames()).thenThrow(new IllegalStateException("refused"));
        final String list = assertStartFails().getMessage();
        assertTrue(list.contains("OAP can't list its index templates and indices: refused. Grant OAP the permission "
                                     + "to do so."), list);
        assertTrue(list.contains("check first which mode the existing metrics indices are"), list);
    }

    @Test
    void trueAndFalseGoOnWhenTheNamespaceCantBeRead() throws Exception {
        indices(Map.of("metrics-all-20261228", index(false)));
        when(client.getIndexModes(any())).thenThrow(new IllegalStateException("refused"));
        assertMode(true);
        switchTimeSeries(false);
        assertMode(false);
        assertTrue(LOGS.contains("WARN enableMetricsTimeSeries is false: can't read the modes of the metrics "
                                     + "indices of namespace [null]."), LOGS::toString);

        when(client.getIndexNames()).thenThrow(new IllegalStateException("refused"));
        assertMode(false);
        switchTimeSeries(true);
        assertMode(true);
    }

    @Test
    void theModeIsDecidedBeforeTheModelsAreGroupedIntoTables() throws Exception {
        config.setEnableMetricsTimeSeries("auto");
        registeredModels.add(new StorageModels().add(
            ServiceTraffic.class, -1, new Storage("es_ts_installer_grouped_traffic", false, DownSampling.Minute),
            StorageManipulationOpt.bootInstall()
        ));
        assertMode(true);
        assertTrue(LOGS.stream().anyMatch(log -> log.contains("clean install, none of the 1 planned tables exists: ["
                                                                  + IndexController.METRICS_META_TABLE_NAME + "]")),
                   LOGS::toString);
    }

    private StorageException assertBootFails(final Model model, final String configured) {
        clearInvocations(client);
        final StorageException e = assertThrows(StorageException.class, () -> boot(installer(), model), configured);
        assertTrue(e.getMessage().contains("remove them"), e.getMessage());
        verify(client, never()).createOrUpdateTemplate(anyString(), anyMap(), any(), anyInt());
        return e;
    }

    /**
     * Boots one installer with the models of one table, and asserts it puts the template once.
     */
    private void assertPutOnce(final Model... models) throws Exception {
        clearInvocations(client);
        final StorageEsInstaller installer = installer();
        installer.preInstallCheck(registeredModels);
        for (final Model model : models) {
            installer.whenCreating(model, StorageManipulationOpt.bootInstall());
        }
        verify(client, times(1)).createOrUpdateTemplate(anyString(), anyMap(), any(), anyInt());
    }

    private void assertPutNever(final Model model) throws Exception {
        clearInvocations(client);
        boot(installer(), model);
        verify(client, never()).createOrUpdateTemplate(anyString(), anyMap(), any(), anyInt());
    }

    private static Map<String, Object> stored(final Map<String, IndexTemplate> templates) {
        return castMap(templates.get(IndexController.METRICS_LOGIC_TABLE_NAME).getSettings().get("index"));
    }

    private IllegalStateException assertStartFails() {
        clearInvocations(client);
        final IllegalStateException e = assertThrows(
            IllegalStateException.class, () -> boot(installer(), metricModel("es_ts_installer_mode")));
        verify(client, never()).createOrUpdateTemplate(anyString(), anyMap(), any(), anyInt());
        verify(client, never()).createIndex(anyString());
        return e;
    }

    /**
     * Asserts the start reads the modes of the metrics indices in one request, and goes on to install the model.
     */
    private void assertMetricsIndicesChecked() throws Exception {
        install(metricModel("es_ts_installer_mode"));
        verify(client, times(1)).getIndexModes(any());
    }

    /**
     * Asserts the boot decides the mode, starting from the other one.
     */
    private void assertMode(final boolean timeSeries) throws StorageException {
        clearInvocations(client);
        LOGS.clear();
        IndexController.INSTANCE.setEnableMetricsTimeSeries(!timeSeries);
        installer().preInstallCheck(registeredModels);
        assertEquals(timeSeries, IndexController.INSTANCE.isEnableMetricsTimeSeries());
    }

    /**
     * Runs the start of a no-init OAP, and asserts it decides the mode, starting from the other one, on one read of
     * the namespace.
     */
    private void assertNoInitMode(final boolean timeSeries) {
        clearInvocations(client);
        IndexController.INSTANCE.setEnableMetricsTimeSeries(!timeSeries);
        RunningMode.setMode("no-init");
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> installer().preInstallCheck(registeredModels));
        } finally {
            RunningMode.setMode("default");
        }
        assertEquals(timeSeries, IndexController.INSTANCE.isEnableMetricsTimeSeries());
        verify(client, times(1)).getTemplates();
        verify(client, times(1)).getIndexNames();
    }

    /**
     * Lists the templates of the namespace, a time series one or a plain one by name.
     */
    private void templates(final Map<String, Boolean> timeSeries) {
        when(client.getTemplates()).thenReturn(templatesOf(timeSeries));
    }

    private static Map<String, IndexTemplate> templatesOf(final Map<String, Boolean> timeSeries) {
        final Map<String, IndexTemplate> templates = new HashMap<>();
        timeSeries.forEach((name, on) -> {
            final IndexTemplate template = new IndexTemplate();
            template.setName(name);
            template.setSettings(index(on).getSettings());
            template.setMappings(new Mappings());
            templates.put(name, template);
        });
        return templates;
    }

    /**
     * Lists the indices of the namespace, and returns the modes of them on a read, as Elasticsearch does.
     */
    private void indices(final Map<String, Index> modes) {
        final String prefix = client.formatIndexName("");
        when(client.getIndexNames()).thenReturn(
            modes.keySet().stream().filter(name -> name.startsWith(prefix))
                 .map(name -> name.substring(prefix.length())).collect(Collectors.toSet()));
        when(client.getIndexModes(any())).thenReturn(modes);
    }

    private static Index index(final boolean timeSeries) {
        final Index index = new Index();
        index.setSettings(Map.of(
            "index", timeSeries ? Map.of("mode", "time_series", "uuid", "a") : Map.of("uuid", "a")));
        return index;
    }

    private void assertRejected(final ElasticSearchVersion version, final String reason) {
        when(client.version()).thenReturn(version);
        clearInvocations(client);
        final StorageEsInstaller installer = installer();
        final Exception e = assertThrows(
            IllegalStateException.class, () -> installer.preInstallCheck(registeredModels), version::toString);
        assertTrue(e.getMessage().contains(reason), e.getMessage());
        verify(client, never()).createOrUpdateTemplate(anyString(), anyMap(), any(), anyInt());
    }

    private void switchTimeSeries(final boolean on) {
        config.setEnableMetricsTimeSeries(on);
        IndexController.INSTANCE.setEnableMetricsTimeSeries(on);
    }

    private void switchLogicSharding(final boolean on) {
        config.setLogicSharding(on);
        IndexController.INSTANCE.setLogicSharding(on);
    }

    private StorageEsInstaller installer() {
        return new StorageEsInstaller(client, moduleManager, config);
    }

    private void boot(final StorageEsInstaller installer, final Model model) throws Exception {
        installer.preInstallCheck(registeredModels);
        installer.whenCreating(model, StorageManipulationOpt.bootInstall());
    }

    /**
     * Boots a fresh installer with the model, no template existing, and returns the template it puts.
     */
    private Template install(final Model model) throws Exception {
        clearInvocations(client);
        boot(installer(), model);
        verify(client, atLeastOnce()).createOrUpdateTemplate(
            anyString(), settingsCaptor.capture(), mappingsCaptor.capture(), anyInt());
        return new Template(settingsCaptor.getValue(), mappingsCaptor.getValue());
    }

    /**
     * Keeps the templates put through the mock, and returns copies of them on reads, as Elasticsearch does.
     */
    private Map<String, IndexTemplate> storeTemplates() {
        final Map<String, IndexTemplate> templates = new HashMap<>();
        when(client.isExistsTemplate(anyString())).thenAnswer(i -> templates.containsKey(i.<String>getArgument(0)));
        when(client.getTemplate(anyString())).thenAnswer(
            i -> Optional.ofNullable(templates.get(i.<String>getArgument(0))).map(t -> template(
                t.getName(), t.getSettings(), t.getMappings(), (int) t.getOrder())));
        when(client.createOrUpdateTemplate(anyString(), anyMap(), any(), anyInt())).thenAnswer(i -> {
            final String name = i.getArgument(0);
            templates.put(name, template(name, i.getArgument(1), i.getArgument(2), i.<Integer>getArgument(3)));
            return true;
        });
        return templates;
    }

    private static IndexTemplate template(final String name, final Map<String, Object> settings,
                                          final Mappings mappings, final int order) {
        final IndexTemplate template = new IndexTemplate();
        template.setName(name);
        template.setComposable(true);
        template.setOrder(Math.max(0, order));
        template.setSettings(asStoredSettings(settings));
        final Mappings copy = new Mappings();
        copy.setType(mappings.getType());
        copy.setProperties(castMap(copyOf(mappings.getProperties())));
        final Mappings.Source source = new Mappings.Source();
        source.setExcludes(new HashSet<>(mappings.getSource().getExcludes()));
        copy.setSource(source);
        template.setMappings(copy);
        return template;
    }

    /**
     * @return the settings as Elasticsearch returns them: nested, with the values as strings
     */
    private static Map<String, Object> asStoredSettings(final Map<String, Object> settings) {
        final Map<String, Object> stored = new LinkedHashMap<>();
        flatten(settings).forEach((key, values) -> {
            final String[] path = key.split("\\.");
            Map<String, Object> parent = stored;
            for (int i = 0; i < path.length - 1; i++) {
                parent = castMap(parent.computeIfAbsent(path[i], k -> new LinkedHashMap<String, Object>()));
            }
            final Object value = values.get(values.size() - 1);
            parent.put(
                path[path.length - 1],
                value instanceof List
                    ? ((List<?>) value).stream().map(String::valueOf).collect(Collectors.toList())
                    : String.valueOf(value)
            );
        });
        return stored;
    }

    private static Object copyOf(final Object value) {
        if (value instanceof Map) {
            final Map<String, Object> copy = new LinkedHashMap<>();
            ((Map<?, ?>) value).forEach((k, v) -> copy.put(String.valueOf(k), copyOf(v)));
            return copy;
        }
        if (value instanceof List) {
            return ((List<?>) value).stream().map(StorageEsInstallerTimeSeriesTest::copyOf).collect(Collectors.toList());
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(final Object map) {
        return (Map<String, Object>) map;
    }

    /**
     * @return every leaf of the settings under its dotted key; a key given both nested and flat has both values
     */
    private static Map<String, List<Object>> flatten(final Map<String, Object> settings) {
        final Map<String, List<Object>> flat = new HashMap<>();
        flatten("", settings, flat);
        return flat;
    }

    private static void flatten(final String prefix, final Map<?, ?> settings, final Map<String, List<Object>> flat) {
        settings.forEach((k, v) -> {
            final String key = prefix + k;
            if (v instanceof Map) {
                flatten(key + ".", (Map<?, ?>) v, flat);
            } else {
                flat.computeIfAbsent(key, x -> new ArrayList<>()).add(v);
            }
        });
    }

    private static List<String> strings(final Map<String, List<Object>> flat, final String key) {
        final List<Object> values = flat.get(key);
        assertNotNull(values, key + " in " + flat);
        return values.stream().map(String::valueOf).collect(Collectors.toList());
    }

    private static Map<?, ?> field(final Mappings mappings, final String name) {
        final Object field = mappings.getProperties().get(name);
        assertNotNull(field, name + " in " + mappings.getProperties());
        return (Map<?, ?>) field;
    }

    private static void assertNoTimeSeries(final Template template) {
        final Map<String, List<Object>> settings = flatten(template.settings);
        for (final String key : List.of("index.mode", "index.routing_path", "index.mapping.synthetic_id")) {
            assertFalse(settings.containsKey(key), key + " in " + settings);
        }
        final Map<String, Object> properties = template.mappings.getProperties();
        for (final String name : List.of("@timestamp", "series_id", "granularity")) {
            assertFalse(properties.containsKey(name), name + " in " + properties);
        }
        properties.forEach(
            (name, field) -> assertFalse(((Map<?, ?>) field).containsKey("time_series_dimension"), name));
    }

    private static Model metricModel(final String name) throws Exception {
        return new StorageModels().add(
            TimeSeriesTestMetrics.class, -1, new Storage(name, true, DownSampling.Minute),
            StorageManipulationOpt.bootInstall()
        );
    }

    private static final class Template {
        private final Map<String, Object> settings;
        private final Mappings mappings;

        private Template(final Map<String, Object> settings, final Mappings mappings) {
            this.settings = settings;
            this.mappings = mappings;
        }
    }

    /**
     * A long column without doc values, a storage-only column long enough to be a text field, and a binary column.
     */
    private abstract static class TimeSeriesTestMetrics extends Metrics {
        @Column(name = VALUE)
        private long value;

        @Column(name = DETAIL, storageOnly = true, length = 50000)
        private String detail;

        @Column(name = BINARY, storageOnly = true)
        private byte[] binary;
    }

    private abstract static class DocValuesTestMetrics extends Metrics {
        @Column(name = VALUE)
        @ElasticSearch.EnableDocValues
        private long value;
    }

    private abstract static class ExcludingTestMetrics extends Metrics {
        @Column(name = TAGS)
        @ElasticSearch.IndexOnly
        private String tags;
    }
}
