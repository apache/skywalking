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

import com.google.protobuf.Timestamp;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.skywalking.banyandb.database.v1.BanyandbDatabase.Measure;
import org.apache.skywalking.library.banyandb.v1.client.BanyanDBClient;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.TagAutocompleteData;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.TagAutocompleteDispatcher;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.TagType;
import org.apache.skywalking.oap.server.core.analysis.manual.service.ServiceTraffic;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.analysis.worker.MetricsStreamProcessor;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.source.TagAutocomplete;
import org.apache.skywalking.oap.server.core.storage.annotation.Storage;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.core.storage.model.StorageModels;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.testing.util.ReflectUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit coverage for the local schema-cache self-heal on {@link MetadataRegistry}. A read/persist
 * path that finds the cache empty for a model whose dispatch worker is already live (e.g. a
 * {@code runtimeLocalOnly} peer apply or a runtime-rule bundled fall-over that rebuilt the
 * worker but skipped the populate) must be able to re-derive the schema locally with no server
 * RPC, instead of throwing {@code "<model> is not registered"} forever.
 */
class MetadataRegistryTest {

    @Test
    void autocompleteMeasureIntervalMatchesDispatchedDayBuckets() throws Exception {
        try (MockedStatic<DefaultScopeDefine> scopes = mockStatic(DefaultScopeDefine.class);
             MockedStatic<MetricsStreamProcessor> processors = mockStatic(MetricsStreamProcessor.class)) {
            final Model model = new StorageModels().add(
                TagAutocompleteData.class, DefaultScopeDefine.TAG_AUTOCOMPLETE,
                new Storage(TagAutocompleteData.INDEX_NAME, false, DownSampling.Minute),
                StorageManipulationOpt.runtimeLocalOnly());
            final Measure measure = MetadataRegistry.INSTANCE.registerMeasureModel(
                model, new BanyanDBStorageConfig(), null).getMeasure();
            final MetricsStreamProcessor processor = mock(MetricsStreamProcessor.class);
            processors.when(MetricsStreamProcessor::getInstance).thenReturn(processor);
            final TagAutocomplete source = new TagAutocomplete();
            source.setTimeBucket(202611301005L);
            source.setTagType(TagType.ZIPKIN);
            source.setTagKey("http.method");
            source.setTagValue("GET");

            new TagAutocompleteDispatcher().dispatch(source);

            final ArgumentCaptor<Metrics> dispatched = ArgumentCaptor.forClass(Metrics.class);
            verify(processor).in(dispatched.capture());
            assertEquals(TimeBucket.getTimestamp(202611300000L),
                         TimeBucket.getTimestamp(dispatched.getValue().getTimeBucket()));
            assertEquals("1d", measure.getInterval());
            assertEquals("tag_autocomplete_minute", measure.getMetadata().getName());
            assertEquals("sw_metadata", measure.getMetadata().getGroup());
            assertEquals(DownSampling.Minute, model.getDownsampling());
        }
    }

    @ParameterizedTest
    @CsvSource({"Minute, 1m", "Hour, 1h", "Day, 1d"})
    void indexModeWithoutIntervalOverrideKeepsModelDownsampling(final DownSampling downsampling, final String interval) throws Exception {
        try (MockedStatic<DefaultScopeDefine> scopes = mockStatic(DefaultScopeDefine.class)) {
            final Model model = new StorageModels().add(
                ServiceTraffic.class, DefaultScopeDefine.SERVICE,
                new Storage(ServiceTraffic.INDEX_NAME, false, downsampling),
                StorageManipulationOpt.runtimeLocalOnly());

            final Measure measure = MetadataRegistry.INSTANCE.registerMeasureModel(
                model, new BanyanDBStorageConfig(), null).getMeasure();

            assertEquals(interval, measure.getInterval());
        }
    }

    @ParameterizedTest
    @EnumSource(value = StorageManipulationOpt.Mode.class, names = {"BOOT_INSTALL", "RUNTIME_PEER_VERIFY"})
    void existingMinuteAutocompleteRequiresExplicitMigration(final StorageManipulationOpt.Mode mode) throws Exception {
        try (MockedStatic<DefaultScopeDefine> scopes = mockStatic(DefaultScopeDefine.class)) {
            final BanyanDBStorageConfig config = new BanyanDBStorageConfig();
            final Model model = new StorageModels().add(
                TagAutocompleteData.class, DefaultScopeDefine.TAG_AUTOCOMPLETE,
                new Storage(TagAutocompleteData.INDEX_NAME, false, DownSampling.Minute),
                StorageManipulationOpt.runtimeLocalOnly());
            final Measure declared = MetadataRegistry.INSTANCE.registerMeasureModel(model, config, null)
                .getMeasure().toBuilder().setInterval("1d").build();
            final Measure live = declared.toBuilder()
                .setInterval("1m")
                .setMetadata(declared.getMetadata().toBuilder().setId(42).setModRevision(123))
                .setCreatedAt(Timestamp.newBuilder().setSeconds(1793491200))
                .build();
            final BanyanDBClient client = mock(BanyanDBClient.class);
            when(client.findMeasure("sw_metadata", "tag_autocomplete_minute")).thenReturn(live);
            final BanyanDBIndexInstaller installer = new BanyanDBIndexInstaller(
                mock(BanyanDBStorageClient.class), mock(ModuleManager.class), config);
            final StorageManipulationOpt opt = mode == StorageManipulationOpt.Mode.RUNTIME_PEER_VERIFY
                ? StorageManipulationOpt.runtimePeerVerify() : StorageManipulationOpt.bootInstall();

            final boolean matches = ReflectUtil.invokeMethod(installer, "checkMeasure", declared, client, opt);

            assertFalse(matches);
            assertEquals(mode == StorageManipulationOpt.Mode.BOOT_INSTALL
                ? StorageManipulationOpt.Outcome.BOOT_REFUSED_BREAKING_CHANGE
                : StorageManipulationOpt.Outcome.RUNTIME_PEER_SCHEMA_DIFFERENT,
                         opt.getOutcomes().get(0).getStatus());
            verify(client).findMeasure("sw_metadata", "tag_autocomplete_minute");
            verifyNoMoreInteractions(client);
            assertEquals(42, live.getMetadata().getId());
            assertEquals(1793491200, live.getCreatedAt().getSeconds());
            assertEquals("1m", live.getInterval());
        }
    }

    @AfterEach
    void clearPopulator() {
        // MetadataRegistry is an enum singleton; clear the populator so global state set by a test
        // does not leak into others.
        MetadataRegistry.INSTANCE.registerLocalSchemaPopulator(null);
    }

    @Test
    void repopulateLocallyInvokesRegisteredPopulator() {
        final Model model = mock(Model.class);
        when(model.getName()).thenReturn("meter_test_metric");
        final AtomicInteger calls = new AtomicInteger();
        MetadataRegistry.INSTANCE.registerLocalSchemaPopulator(m -> calls.incrementAndGet());

        MetadataRegistry.INSTANCE.repopulateLocally(model);

        assertEquals(1, calls.get(), "a registered populator must be invoked on a self-heal attempt");
    }

    @Test
    void repopulateLocallyIsNoOpWhenNoPopulatorRegistered() {
        MetadataRegistry.INSTANCE.registerLocalSchemaPopulator(null);
        final Model model = mock(Model.class);
        assertDoesNotThrow(() -> MetadataRegistry.INSTANCE.repopulateLocally(model),
            "self-heal with no populator (e.g. a non-BanyanDB context) must be a no-op");
    }

    @Test
    void repopulateLocallySwallowsPopulatorError() {
        final Model model = mock(Model.class);
        when(model.getName()).thenReturn("meter_test_metric");
        MetadataRegistry.INSTANCE.registerLocalSchemaPopulator(m -> {
            throw new RuntimeException("derivation boom");
        });

        // A failed re-derivation must never be worse than the pre-existing throw: the caller
        // re-reads and surfaces its own not-registered error, so repopulateLocally itself must
        // not propagate.
        assertDoesNotThrow(() -> MetadataRegistry.INSTANCE.repopulateLocally(model),
            "a throwing populator must be swallowed so self-heal never worsens the failure");
    }

    @Test
    void evictExercisesEveryFindMetadataKeyBranchSafely() {
        // evict() must key its removal exactly as findMetadata() looks an entry up — across
        // management (name), record (name) and metric (formatName(name, downSampling)) kinds.
        // Exercise all three so a wrong-branch or formatName regression surfaces, and confirm
        // evicting an absent entry is a safe no-op (the registry is otherwise insert-only).
        final Model management = mock(Model.class);
        when(management.isTimeSeries()).thenReturn(false);
        when(management.getName()).thenReturn("management_model");

        final Model record = mock(Model.class);
        when(record.isTimeSeries()).thenReturn(true);
        when(record.isRecord()).thenReturn(true);
        when(record.getName()).thenReturn("record_model");

        final Model metric = mock(Model.class);
        when(metric.isTimeSeries()).thenReturn(true);
        when(metric.isRecord()).thenReturn(false);
        when(metric.getName()).thenReturn("metric_model");
        when(metric.getDownsampling()).thenReturn(DownSampling.Minute);

        assertDoesNotThrow(() -> {
            MetadataRegistry.INSTANCE.evict(management);
            MetadataRegistry.INSTANCE.evict(record);
            MetadataRegistry.INSTANCE.evict(metric);
        }, "evict must be a safe no-op for an absent entry across all model kinds");
    }
}
