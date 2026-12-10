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

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.apache.skywalking.banyandb.database.v1.BanyandbDatabase.IndexRule;
import org.apache.skywalking.banyandb.database.v1.BanyandbDatabase.TagType;
import org.apache.skywalking.banyandb.database.v1.BanyandbDatabase.TraceTagSpec;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.manual.segment.SegmentRecord;
import org.apache.skywalking.oap.server.core.otlp.OTLPSpanRecord;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.annotation.Storage;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.core.storage.model.StorageModels;
import org.apache.skywalking.oap.server.core.zipkin.ZipkinSpanRecord;
import org.apache.skywalking.oap.server.library.module.ModuleDefine;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * A trace model stores every column as a tag, a {@code storageOnly} one with no index, except the span payload,
 * {@code @BanyanDB.Trace.DataBinary}, and the columns held only inside it, {@code @BanyanDB.Trace.InSpanPayloadOnly}.
 */
class MetadataRegistryTraceModelTest {
    private static BanyanDBStorageConfig CONFIG;

    @BeforeAll
    static void loadConfig() throws Exception {
        final BanyanDBStorageProvider provider = mock(BanyanDBStorageProvider.class);
        when(provider.getModule()).thenReturn(mock(ModuleDefine.class));
        CONFIG = new BanyanDBConfigLoader(provider).loadConfig();
    }

    @Test
    void shouldStoreTheCompactSpanAsAnUnindexedBinaryTag() throws Exception {
        final TraceModel traceModel = register(OTLPSpanRecord.class, DefaultScopeDefine.OTLP_SPAN, OTLPSpanRecord.INDEX_NAME);
        final Map<String, TagType> tags = tags(traceModel);

        assertEquals(TagType.TAG_TYPE_DATA_BINARY, tags.get(OTLPSpanRecord.SPAN_COMPACT));
        // data_binary is the span payload, parent_span_id is held only inside it.
        assertFalse(tags.containsKey(OTLPSpanRecord.DATA_BINARY));
        assertFalse(tags.containsKey(OTLPSpanRecord.PARENT_SPAN_ID));
        assertTrue(tags.containsKey(OTLPSpanRecord.SERVICE_INSTANCE));
        for (final IndexRule rule : traceModel.getIndexRules()) {
            assertFalse(rule.getTagsList().contains(OTLPSpanRecord.SPAN_COMPACT), rule.getMetadata().getName());
        }
    }

    @Test
    void shouldLeaveAModelWithoutACompactColumnUnchanged() throws Exception {
        final Map<String, TagType> tags = tags(
            register(SegmentRecord.class, DefaultScopeDefine.SEGMENT, SegmentRecord.INDEX_NAME));

        assertFalse(tags.containsKey(SegmentRecord.DATA_BINARY));
        assertFalse(tags.containsValue(TagType.TAG_TYPE_DATA_BINARY));
    }

    /**
     * The tags and index rules of every trace model, as they were before a storageOnly trace column became a tag:
     * marking the payload columns keeps each schema as it was, span_compact aside.
     */
    @Test
    void shouldKeepEveryTraceSchema() throws Exception {
        assertSchema(register(SegmentRecord.class, DefaultScopeDefine.SEGMENT, SegmentRecord.INDEX_NAME),
            "segment_id:STRING,trace_id:STRING,service_id:STRING,service_instance_id:STRING,endpoint_id:STRING,"
                + "start_time:TIMESTAMP,latency:INT,is_error:INT,tags:STRING_ARRAY",
            "start_time=service_id,is_error,start_time;latency=service_id,is_error,latency");
        assertSchema(register(ZipkinSpanRecord.class, DefaultScopeDefine.ZIPKIN_SPAN, ZipkinSpanRecord.INDEX_NAME),
            "trace_id:STRING,span_id:STRING,parent_id:STRING,name:STRING,duration:INT,kind:STRING,"
                + "timestamp_millis:TIMESTAMP,local_endpoint_service_name:STRING,remote_endpoint_service_name:STRING,"
                + "debug:INT,shared:INT,query:STRING_ARRAY",
            "timestamp_millis=local_endpoint_service_name,timestamp_millis");
        assertSchema(register(OTLPSpanRecord.class, DefaultScopeDefine.OTLP_SPAN, OTLPSpanRecord.INDEX_NAME),
            "trace_id:STRING,span_id:STRING,service_name:STRING,service_instance:STRING,scope_name:STRING,name:STRING,"
                + "kind:INT,status_code:INT,peer_service:STRING,start_time:TIMESTAMP,duration:INT,tags:STRING_ARRAY,"
                + "span_compact:DATA_BINARY",
            "start_time=service_name,status_code,kind,start_time;duration=service_name,status_code,kind,duration");
    }

    private static void assertSchema(final TraceModel traceModel, final String tags, final String indexRules) {
        assertEquals(tags, traceModel.getTrace().getTagsList().stream()
                                     .map(tag -> tag.getName() + ":" + tag.getType().name().substring("TAG_TYPE_".length()))
                                     .collect(Collectors.joining(",")));
        assertEquals(indexRules, traceModel.getIndexRules().stream()
                                           .map(rule -> rule.getMetadata().getName() + "=" + String.join(",", rule.getTagsList()))
                                           .collect(Collectors.joining(";")));
    }

    private static TraceModel register(final Class<?> recordClass, final int scopeId, final String name) throws Exception {
        try (MockedStatic<DefaultScopeDefine> ignored = mockStatic(DefaultScopeDefine.class)) {
            final Model model = new StorageModels().add(
                recordClass, scopeId, new Storage(name, false, DownSampling.Second), StorageManipulationOpt.runtimeApply());
            return MetadataRegistry.INSTANCE.registerTraceModel(model, CONFIG);
        }
    }

    private static Map<String, TagType> tags(final TraceModel traceModel) {
        final List<TraceTagSpec> specs = traceModel.getTrace().getTagsList();
        return specs.stream().collect(Collectors.toMap(TraceTagSpec::getName, TraceTagSpec::getType));
    }
}
