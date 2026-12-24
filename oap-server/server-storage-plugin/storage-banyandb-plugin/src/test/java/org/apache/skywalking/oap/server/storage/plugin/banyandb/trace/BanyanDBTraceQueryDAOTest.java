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

package org.apache.skywalking.oap.server.storage.plugin.banyandb.trace;

import java.io.IOException;
import java.time.Duration;
import org.apache.skywalking.banyandb.model.v1.BanyandbModel;
import org.apache.skywalking.banyandb.trace.v1.BanyandbTrace;
import org.apache.skywalking.library.banyandb.v1.client.BanyanDBAPIVersion;
import org.apache.skywalking.library.banyandb.v1.client.BydbQLStream;
import org.apache.skywalking.library.banyandb.v1.client.grpc.HandleExceptionsWith.SupplierWithIO;
import org.apache.skywalking.library.banyandb.v1.client.metadata.Serializable;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.manual.segment.SegmentRecord;
import org.apache.skywalking.oap.server.core.query.input.TraceQueryCondition;
import org.apache.skywalking.oap.server.core.query.stream.QueryStream;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamOptions;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamUnsupportedException;
import org.apache.skywalking.oap.server.core.query.type.Pagination;
import org.apache.skywalking.oap.server.core.query.type.QueryOrder;
import org.apache.skywalking.oap.server.core.query.type.TraceState;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.StoredTrace;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.annotation.Storage;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.core.storage.model.StorageModels;
import org.apache.skywalking.oap.server.library.module.ModuleDefine;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.BanyanDBConfigLoader;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.BanyanDBStorageClient;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.BanyanDBStorageProvider;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.MetadataRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class BanyanDBTraceQueryDAOTest {
    @BeforeAll
    static void registerTheSegmentModel() throws Exception {
        final BanyanDBStorageProvider provider = mock(BanyanDBStorageProvider.class);
        when(provider.getModule()).thenReturn(mock(ModuleDefine.class));
        try (MockedStatic<DefaultScopeDefine> ignored = mockStatic(DefaultScopeDefine.class)) {
            final Model model = new StorageModels().add(
                SegmentRecord.class, DefaultScopeDefine.SEGMENT,
                new Storage(SegmentRecord.INDEX_NAME, false, DownSampling.Second), StorageManipulationOpt.runtimeApply());
            MetadataRegistry.INSTANCE.registerTraceModel(model, new BanyanDBConfigLoader(provider).loadConfig());
        }
    }

    @Test
    void streamsFromTheAPIVersionThatHasTheStreamingQuery() throws Exception {
        final BanyanDBStorageClient client = clientOf("0.12");
        when(client.readStream(any())).thenAnswer(call -> call.<SupplierWithIO<?, ?>>getArgument(0).get());
        final BydbQLStream<BanyandbTrace.Trace> source = mock(BydbQLStream.class);
        when(source.header()).thenReturn(BanyandbModel.StreamHeader.getDefaultInstance());
        when(client.streamTrace(any(), any(), anyString(), any(Serializable[].class))).thenReturn(source);

        try (QueryStream<StoredTrace> stream = streamTraces(client)) {
            assertTrue(stream.header().isIncremental());
        }

        verify(client, never()).queryTrace(anyString(), any(Serializable[].class));
    }

    @Test
    void asksForOneTraceMoreThanThePageToKnowWhetherThereIsANextOne() throws Exception {
        final BanyanDBStorageClient client = clientOf("0.12");
        when(client.readStream(any())).thenAnswer(call -> call.<SupplierWithIO<?, ?>>getArgument(0).get());
        final BydbQLStream<BanyandbTrace.Trace> source = mock(BydbQLStream.class);
        when(source.header()).thenReturn(BanyandbModel.StreamHeader.newBuilder().setEffectiveLimit(21).build());
        final ArgumentCaptor<String> query = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<Serializable[]> params = ArgumentCaptor.forClass(Serializable[].class);
        when(client.streamTrace(any(), any(), query.capture(), params.capture())).thenReturn(source);

        try (QueryStream<StoredTrace> stream = streamTraces(client, 3)) {
            assertEquals(20, stream.header().getLimit());
        }

        assertTrue(query.getValue().endsWith(" LIMIT ? OFFSET ?"), query.getValue());
        final Serializable<?>[] sent = params.getValue();
        assertEquals(BanyandbModel.TagValue.newBuilder().setInt(BanyandbModel.Int.newBuilder().setValue(21)).build(),
                     sent[sent.length - 2].serialize());
        assertEquals(BanyandbModel.TagValue.newBuilder().setInt(BanyandbModel.Int.newBuilder().setValue(40)).build(),
                     sent[sent.length - 1].serialize());
    }

    @Test
    void refusesAnOlderServerWithoutQueryingIt() throws Exception {
        final BanyanDBStorageClient client = clientOf("0.11");

        assertThrows(QueryStreamUnsupportedException.class, () -> streamTraces(client));

        verify(client, never()).streamTrace(any(), any(), anyString(), any(Serializable[].class));
        verify(client, never()).queryTrace(anyString(), any(Serializable[].class));
    }

    private static BanyanDBStorageClient clientOf(final String serverAPIVersion) {
        final BanyanDBStorageClient client = mock(BanyanDBStorageClient.class);
        when(client.isServerCompatibleWith(any())).thenAnswer(
            call -> call.<BanyanDBAPIVersion>getArgument(0).isCompatibleWith(serverAPIVersion));
        return client;
    }

    private static QueryStream<StoredTrace> streamTraces(final BanyanDBStorageClient client) throws IOException {
        return streamTraces(client, 1);
    }

    private static QueryStream<StoredTrace> streamTraces(final BanyanDBStorageClient client,
                                                         final int page) throws IOException {
        final TraceQueryCondition condition = new TraceQueryCondition();
        condition.setTraceId("t-1");
        condition.setTraceState(TraceState.ALL);
        condition.setQueryOrder(QueryOrder.BY_START_TIME);
        condition.setPaging(new Pagination(page, 20));
        return new BanyanDBTraceQueryDAO(client, 200, mock(ModuleManager.class))
            .streamTraces(condition, new QueryStreamOptions(Duration.ofSeconds(30), Duration.ofSeconds(5)));
    }
}
