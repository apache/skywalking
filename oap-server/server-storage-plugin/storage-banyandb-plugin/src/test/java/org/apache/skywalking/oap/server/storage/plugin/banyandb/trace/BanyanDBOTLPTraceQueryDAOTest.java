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

import com.google.protobuf.ByteString;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.apache.skywalking.banyandb.model.v1.BanyandbModel;
import org.apache.skywalking.banyandb.trace.v1.BanyandbTrace;
import org.apache.skywalking.library.banyandb.v1.client.BanyanDBAPIVersion;
import org.apache.skywalking.library.banyandb.v1.client.BydbQLStream;
import org.apache.skywalking.library.banyandb.v1.client.MeasureQueryResponse;
import org.apache.skywalking.library.banyandb.v1.client.TimestampRange;
import org.apache.skywalking.library.banyandb.v1.client.TraceQueryResponse;
import org.apache.skywalking.library.banyandb.v1.client.grpc.HandleExceptionsWith.SupplierWithIO;
import org.apache.skywalking.library.banyandb.v1.client.metadata.Serializable;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.otlp.OTLPSpanRecord;
import org.apache.skywalking.oap.server.core.query.enumeration.Step;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.input.OTLPTraceQueryCondition;
import org.apache.skywalking.oap.server.core.query.stream.QueryStream;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamOptions;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamUnsupportedException;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.StoredTrace;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.annotation.Storage;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.core.storage.model.StorageModels;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;
import org.apache.skywalking.oap.server.library.module.ModuleDefine;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.BanyanDBConfigLoader;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.BanyanDBStorageClient;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.BanyanDBStorageProvider;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.MetadataRegistry;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.stream.Conditions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class BanyanDBOTLPTraceQueryDAOTest {
    @BeforeAll
    static void registerTheSpanModel() throws Exception {
        final BanyanDBStorageProvider provider = mock(BanyanDBStorageProvider.class);
        when(provider.getModule()).thenReturn(mock(ModuleDefine.class));
        try (MockedStatic<DefaultScopeDefine> ignored = mockStatic(DefaultScopeDefine.class)) {
            final Model model = new StorageModels().add(
                OTLPSpanRecord.class, DefaultScopeDefine.OTLP_SPAN,
                new Storage(OTLPSpanRecord.INDEX_NAME, false, DownSampling.Second), StorageManipulationOpt.runtimeApply());
            MetadataRegistry.INSTANCE.registerTraceModel(model, new BanyanDBConfigLoader(provider).loadConfig());
        }
    }

    @Test
    public void shouldSearchWithoutTheSpanPayloadOnAServerThatParsesExcludeSpan() throws IOException {
        assertTrue(searchQl(true).endsWith(" ORDER BY start_time DESC WITH EXCLUDE_SPAN LIMIT ?"), searchQl(true));
    }

    /**
     * A server older than API version 0.12 fails a query carrying {@code EXCLUDE_SPAN}, so it gets the old query.
     */
    @Test
    public void shouldSearchWithTheSpanPayloadOnAnOlderServer() throws IOException {
        assertTrue(searchQl(false).endsWith(" ORDER BY start_time DESC LIMIT ?"), searchQl(false));
    }

    /**
     * A span stored before span_compact existed, read from a server older than API version 0.12, which returned its
     * payload: the whole span stands in for the copy, beside the stored service the tags carry.
     */
    @Test
    public void shouldUseThePayloadOfASpanWithoutACopyFromAnOlderServer() throws IOException {
        final SpanWrapper payload = SpanWrapper.newBuilder().setSpan(ByteString.copyFromUtf8("whole span")).build();
        final List<SpanWrapper> trace = search(BanyandbTrace.Span.newBuilder()
            .setSpan(payload.toByteString())
            .addTags(BanyandbModel.Tag.newBuilder().setKey(OTLPSpanRecord.SERVICE_NAME).setValue(
                BanyandbModel.TagValue.newBuilder().setStr(BanyandbModel.Str.newBuilder().setValue("checkout"))))
            .build());

        assertEquals("whole span", trace.get(0).getSpan().toStringUtf8());
        assertEquals("checkout", trace.get(0).getService());
        assertFalse(trace.get(0).getCompact());
    }

    @Test
    public void shouldPreferTheCopyToThePayload() throws IOException {
        final SpanWrapper payload = SpanWrapper.newBuilder().setSpan(ByteString.copyFromUtf8("whole span")).build();
        final List<SpanWrapper> trace = search(BanyandbTrace.Span.newBuilder()
            .setSpan(payload.toByteString())
            .addTags(BanyandbModel.Tag.newBuilder().setKey(OTLPSpanRecord.SPAN_COMPACT).setValue(
                BanyandbModel.TagValue.newBuilder().setBinaryData(ByteString.copyFromUtf8("copy"))))
            .build());

        assertEquals("copy", trace.get(0).getSpan().toStringUtf8());
        assertTrue(trace.get(0).getCompact());
    }

    private static List<SpanWrapper> search(final BanyandbTrace.Span span) throws IOException {
        final BanyanDBStorageClient client = mock(BanyanDBStorageClient.class);
        final TraceQueryResponse response = mock(TraceQueryResponse.class);
        when(response.getTraces()).thenReturn(List.of(BanyandbTrace.Trace.newBuilder().addSpans(span).build()));
        when(client.queryTrace(anyString(), any(Serializable[].class))).thenReturn(response);
        final OTLPTraceQueryCondition condition = new OTLPTraceQueryCondition();
        condition.setTraceId("trace-1");

        final List<List<SpanWrapper>> traces = new BanyanDBOTLPTraceQueryDAO(client).queryTraces(condition);
        assertEquals(1, traces.size());
        return traces.get(0);
    }

    private static String searchQl(final boolean serverParsesExcludeSpan) throws IOException {
        final BanyanDBStorageClient client = mock(BanyanDBStorageClient.class);
        when(client.isServerCompatibleWith(BanyanDBAPIVersion.V0_12)).thenReturn(serverParsesExcludeSpan);
        final TraceQueryResponse response = mock(TraceQueryResponse.class);
        when(response.getTraces()).thenReturn(Collections.emptyList());
        when(client.queryTrace(anyString(), any(Serializable[].class))).thenReturn(response);
        final OTLPTraceQueryCondition condition = new OTLPTraceQueryCondition();
        condition.setTraceId("trace-1");

        new BanyanDBOTLPTraceQueryDAO(client).queryTraces(condition);

        final ArgumentCaptor<String> ql = ArgumentCaptor.forClass(String.class);
        verify(client).queryTrace(ql.capture(), any(Serializable[].class));
        return ql.getValue();
    }

    /**
     * The catalog rows keep the minute their name was first seen, so a bounded read would hide every name older
     * than the window; every catalog must be read over all time.
     */
    @Test
    public void shouldReadTheNameCatalogsWithoutATimeRange() throws IOException {
        final CapturingDAO dao = new CapturingDAO();

        dao.getServices(null);
        dao.getSpanNames("frontend");
        dao.getPeerServiceNames("frontend");

        assertEquals(3, dao.ranges.size());
        for (final TimestampRange range : dao.ranges) {
            assertNull(range);
        }
    }

    private static class CapturingDAO extends BanyanDBOTLPTraceQueryDAO {
        private final List<TimestampRange> ranges = new ArrayList<>();

        CapturingDAO() {
            super(mock(BanyanDBStorageClient.class));
        }

        @Override
        protected MeasureQueryResponse queryDebuggable(final boolean isColdStage,
                                                       final MetadataRegistry.Schema schema,
                                                       final Set<String> tags,
                                                       final Set<String> fields,
                                                       final TimestampRange timestampRange,
                                                       final Conditions where) {
            ranges.add(timestampRange);
            final MeasureQueryResponse response = mock(MeasureQueryResponse.class);
            when(response.getDataPoints()).thenReturn(Collections.emptyList());
            return response;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void shouldStreamTheCompactCopiesOfOneTraceMoreThanTheLimit(final boolean coldStage) throws Exception {
        final BanyanDBStorageClient client = mock(BanyanDBStorageClient.class);
        when(client.isServerCompatibleWith(BanyanDBAPIVersion.V0_12)).thenReturn(true);
        final BydbQLStream<BanyandbTrace.Trace> source = mock(BydbQLStream.class);
        when(source.header()).thenReturn(BanyandbModel.StreamHeader.newBuilder().setEffectiveLimit(8).build());
        when(source.next()).thenReturn(List.of(
            BanyandbTrace.Trace.newBuilder().setTraceId("trace-1").addSpans(BanyandbTrace.Span.newBuilder().addTags(
                BanyandbModel.Tag.newBuilder().setKey(OTLPSpanRecord.SPAN_COMPACT).setValue(
                    BanyandbModel.TagValue.newBuilder().setBinaryData(ByteString.copyFromUtf8("copy"))))).build()));
        when(client.readStream(any())).thenAnswer(call -> call.<SupplierWithIO<?, ?>>getArgument(0).get());
        final ArgumentCaptor<String> ql = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<Serializable[]> params = ArgumentCaptor.forClass(Serializable[].class);
        when(client.streamTrace(any(), any(), ql.capture(), params.capture())).thenReturn(source);

        try (QueryStream<StoredTrace> stream = streamTraces(client, "2026-12-23 0800", coldStage)) {
            assertEquals(7, stream.header().getLimit());
            final StoredTrace trace = stream.next().get(0);
            assertEquals("trace-1", trace.getTraceId());
            assertEquals("copy", trace.getSpans().get(0).getSpan().toStringUtf8());
            assertTrue(trace.getSpans().get(0).getCompact());
        }
        assertTrue(ql.getValue().startsWith(
            "SELECT span_compact, service_name, service_instance, peer_service FROM TRACE "), ql.getValue());
        assertEquals(coldStage, ql.getValue().contains(" ON cold STAGES "), ql.getValue());
        assertTrue(ql.getValue().endsWith(" ORDER BY start_time DESC WITH EXCLUDE_SPAN LIMIT ?"), ql.getValue());
        final Serializable<?>[] sent = params.getValue();
        assertEquals(BanyandbModel.TagValue.newBuilder().setInt(BanyandbModel.Int.newBuilder().setValue(8)).build(),
                     sent[sent.length - 1].serialize());
    }

    @Test
    public void shouldRefuseToStreamFromAnOlderServer() throws Exception {
        final BanyanDBStorageClient client = mock(BanyanDBStorageClient.class);

        assertThrows(QueryStreamUnsupportedException.class, () -> streamTraces(client, "2026-12-23 0800", false));
        verify(client, never()).streamTrace(any(), any(), anyString(), any(Serializable[].class));
    }

    @Test
    public void shouldNotStartAStreamWithoutATimeRange() throws Exception {
        final BanyanDBStorageClient client = mock(BanyanDBStorageClient.class);
        when(client.isServerCompatibleWith(BanyanDBAPIVersion.V0_12)).thenReturn(true);

        assertThrows(IllegalArgumentException.class, () -> streamTraces(client, "1969-12-30 0000", false));
        verify(client, never()).streamTrace(any(), any(), anyString(), any(Serializable[].class));
    }

    private static QueryStream<StoredTrace> streamTraces(final BanyanDBStorageClient client, final String start,
                                                         final boolean coldStage) throws IOException {
        final Duration duration = new Duration();
        duration.setStart(start);
        duration.setEnd("2026-12-23 0815");
        duration.setStep(Step.MINUTE);
        duration.setColdStage(coldStage);
        final OTLPTraceQueryCondition condition = new OTLPTraceQueryCondition();
        condition.setQueryDuration(duration);
        condition.setLimit(7);
        return new BanyanDBOTLPTraceQueryDAO(client).streamTraces(
            condition, new QueryStreamOptions(java.time.Duration.ofSeconds(30), java.time.Duration.ofSeconds(5)));
    }
}
