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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import org.apache.skywalking.banyandb.database.v1.BanyandbDatabase.TagType;
import org.apache.skywalking.banyandb.database.v1.BanyandbDatabase.Trace;
import org.apache.skywalking.banyandb.database.v1.BanyandbDatabase.TraceTagSpec;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.config.DownSamplingConfigService;
import org.apache.skywalking.oap.server.core.otlp.OTLPSpanRecord;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The boot path ({@link StorageManipulationOpt#bootInstall()}) on the {@code otlp_span} trace: a live trace without
 * {@code span_compact}, the shape an earlier release created, gains the tag, while a live tag the model no longer
 * declares is refused as a breaking change and kept.
 */
@Testcontainers
public class BanyanDBTraceBootReshapeIT {
    @Container
    private static final GenericContainer<?> BANYANDB = BanyanDBQueryITSupport.banyanDB();

    private static BanyanDBQueryITSupport SUPPORT;
    private static ModuleManager MODULE_MANAGER;

    @BeforeAll
    public static void connect() throws Exception {
        SUPPORT = BanyanDBQueryITSupport.connect(BANYANDB);
        MODULE_MANAGER = mock(ModuleManager.class);
        final ModuleProviderHolder providerHolder = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder serviceHolder = mock(ModuleServiceHolder.class);
        when(MODULE_MANAGER.find(CoreModule.NAME)).thenReturn(providerHolder);
        when(providerHolder.provider()).thenReturn(serviceHolder);
        when(serviceHolder.getService(DownSamplingConfigService.class))
            .thenReturn(new DownSamplingConfigService(Arrays.asList("minute")));
    }

    @AfterAll
    public static void close() throws Exception {
        if (SUPPORT != null) {
            SUPPORT.close();
        }
    }

    @Test
    public void appendsTheNewTagAtBoot() throws Exception {
        final Model model = SUPPORT.install(OTLPSpanRecord.class, DefaultScopeDefine.OTLP_SPAN, OTLPSpanRecord.INDEX_NAME);
        replaceLiveTags(OTLPSpanRecord.INDEX_NAME, tags -> tags.stream()
            .filter(tag -> !OTLPSpanRecord.SPAN_COMPACT.equals(tag.getName()))
            .collect(Collectors.toList()));

        final StorageManipulationOpt boot = boot(model);

        final List<TraceTagSpec> live = liveTrace(OTLPSpanRecord.INDEX_NAME).getTagsList();
        assertEquals(OTLPSpanRecord.SPAN_COMPACT, live.get(live.size() - 1).getName());
        assertEquals(TagType.TAG_TYPE_DATA_BINARY, live.get(live.size() - 1).getType());
        assertTrue(recorded(boot, OTLPSpanRecord.INDEX_NAME, StorageManipulationOpt.Outcome.UPDATED), boot.getOutcomes().toString());
    }

    @Test
    public void refusesALiveTagTheModelNoLongerDeclares() throws Exception {
        final Model model = SUPPORT.install(OTLPSpanRecord.class, DefaultScopeDefine.OTLP_SPAN, OTLPSpanRecord.INDEX_NAME);
        final TraceTagSpec legacy = TraceTagSpec.newBuilder().setName("legacy").setType(TagType.TAG_TYPE_STRING).build();
        replaceLiveTags(OTLPSpanRecord.INDEX_NAME, tags -> {
            final List<TraceTagSpec> withLegacy = new ArrayList<>(tags);
            withLegacy.add(legacy);
            return withLegacy;
        });

        final StorageManipulationOpt boot = boot(model);

        assertTrue(liveTrace(OTLPSpanRecord.INDEX_NAME).getTagsList().contains(legacy));
        assertTrue(recorded(boot, OTLPSpanRecord.INDEX_NAME, StorageManipulationOpt.Outcome.BOOT_REFUSED_BREAKING_CHANGE),
                   boot.getOutcomes().toString());
    }

    private static StorageManipulationOpt boot(final Model model) throws Exception {
        final StorageManipulationOpt boot = StorageManipulationOpt.bootInstall();
        new BanyanDBIndexInstaller(SUPPORT.getClient(), MODULE_MANAGER, SUPPORT.getConfig()).whenCreating(model, boot);
        return boot;
    }

    private static Trace liveTrace(final String modelName) throws Exception {
        final MetadataRegistry.Schema schema = MetadataRegistry.INSTANCE.findRecordMetadata(modelName);
        return SUPPORT.getClient().client.findTrace(schema.getMetadata().getGroup(), schema.getMetadata().name());
    }

    private static void replaceLiveTags(final String modelName,
                                        final UnaryOperator<List<TraceTagSpec>> change) throws Exception {
        final Trace live = liveTrace(modelName);
        SUPPORT.getClient().client.update(live.toBuilder().clearTags().addAllTags(change.apply(live.getTagsList())).build());
    }

    private static boolean recorded(final StorageManipulationOpt opt, final String modelName,
                                    final StorageManipulationOpt.Outcome status) {
        final MetadataRegistry.Schema schema = MetadataRegistry.INSTANCE.findRecordMetadata(modelName);
        final String name = schema.getMetadata().getGroup() + "/" + schema.getMetadata().name();
        return opt.getOutcomes().stream()
                  .anyMatch(o -> "trace".equals(o.getResourceType())
                      && name.equals(o.getResourceName())
                      && o.getStatus() == status);
    }
}
