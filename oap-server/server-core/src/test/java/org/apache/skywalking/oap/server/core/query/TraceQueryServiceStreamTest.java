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

package org.apache.skywalking.oap.server.core.query;

import com.google.gson.Gson;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import javax.annotation.Nullable;
import org.apache.skywalking.apm.network.common.v3.KeyStringValuePair;
import org.apache.skywalking.apm.network.language.agent.v3.SegmentObject;
import org.apache.skywalking.apm.network.language.agent.v3.SegmentReference;
import org.apache.skywalking.apm.network.language.agent.v3.SpanAttachedEvent;
import org.apache.skywalking.apm.network.language.agent.v3.SpanObject;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.config.IComponentLibraryCatalogService;
import org.apache.skywalking.oap.server.core.query.input.TraceQueryCondition;
import org.apache.skywalking.oap.server.core.query.stream.QueryStream;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamCompletion;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamHeader;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamOptions;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamUnsupportedException;
import org.apache.skywalking.oap.server.core.query.type.Span;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.RetrievedTimeRange;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.StoredTrace;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.StreamedTrace;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.TracesQueryResult;
import org.apache.skywalking.oap.server.core.storage.StorageModule;
import org.apache.skywalking.oap.server.core.storage.query.ITraceQueryDAO;
import org.apache.skywalking.oap.server.core.storage.query.ITraceQueryV2DAO;
import org.apache.skywalking.oap.server.core.storage.query.proto.Source;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.library.module.Service;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TraceQueryServiceStreamTest {
    private static final QueryStreamOptions OPTIONS =
        new QueryStreamOptions(Duration.ofSeconds(1), Duration.ofSeconds(1));
    private static final RetrievedTimeRange RANGE = new RetrievedTimeRange(1, 2);

    private final TraceQueryCondition condition = new TraceQueryCondition();

    @Test
    void streamsTheSpansThatQueryTracesReturns() throws Exception {
        final ITraceQueryV2DAO dao = mock(ITraceQueryV2DAO.class);
        // The child segment comes first, so the rows prove that the spans were sorted.
        final List<SpanWrapper> stored = List.of(segment("child", "root"), segment("root", null), event("root", 0));
        when(dao.queryTracesDebuggable(condition))
            .thenReturn(new TracesQueryResult(List.of(stored, Collections.emptyList()), RANGE));
        final QueryStreamHeader header = QueryStreamHeader.builder().limit(2L).retrievedTimeRange(RANGE).build();
        final QueryStream<StoredTrace> source = mock(QueryStream.class);
        when(source.map(any())).thenCallRealMethod();
        when(source.header()).thenReturn(header);
        when(source.next())
            .thenReturn(List.of(new StoredTrace("t-1", stored), new StoredTrace("t-2", Collections.emptyList())))
            .thenReturn(null);
        when(source.completion()).thenReturn(QueryStreamCompletion.LIMIT_REACHED);
        when(dao.streamTraces(condition, OPTIONS)).thenReturn(source);
        final TraceQueryService service = service(dao);

        try (QueryStream<StreamedTrace> stream = service.streamTraces(condition, OPTIONS)) {
            assertSame(header, stream.header());

            final List<StreamedTrace> rows = stream.next();
            assertEquals(List.of("t-1", "t-2"),
                         rows.stream().map(StreamedTrace::getTraceId).collect(Collectors.toList()));
            final List<Span> spans = rows.get(0).getSpans();
            assertEquals(new Gson().toJson(service.queryTraces(condition).getTraces().get(0).getSpans()),
                         new Gson().toJson(spans));
            assertEquals(List.of("root", "child"),
                         spans.stream().map(Span::getSegmentId).collect(Collectors.toList()));
            assertEquals(1, spans.get(0).getAttachedEvents().size());

            assertNull(stream.next());
            assertEquals(QueryStreamCompletion.LIMIT_REACHED, stream.completion());
        }
    }

    @Test
    void closesTheStreamOfTheStorage() throws Exception {
        final ITraceQueryV2DAO dao = mock(ITraceQueryV2DAO.class);
        final QueryStream<StoredTrace> stored = mock(QueryStream.class);
        when(stored.map(any())).thenCallRealMethod();
        when(dao.streamTraces(condition, OPTIONS)).thenReturn(stored);

        service(dao).streamTraces(condition, OPTIONS).close();

        verify(stored).close();
    }

    @Test
    void refusesAStorageWithoutTheTraceQuery() {
        final TraceQueryService service = service(mock(ITraceQueryDAO.class));
        assertThrows(QueryStreamUnsupportedException.class, () -> service.streamTraces(condition, OPTIONS));
        assertFalse(service.hasQueryTracesV2Support());
    }

    private static TraceQueryService service(final ITraceQueryDAO dao) {
        final ModuleManager moduleManager = mock(ModuleManager.class);
        provide(moduleManager, StorageModule.NAME, ITraceQueryDAO.class, dao);
        provide(moduleManager, CoreModule.NAME, IComponentLibraryCatalogService.class,
                mock(IComponentLibraryCatalogService.class));
        return new TraceQueryService(moduleManager);
    }

    private static <T extends Service> void provide(final ModuleManager moduleManager, final String module,
                                                    final Class<T> type, final T service) {
        final ModuleProviderHolder provider = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        when(moduleManager.find(module)).thenReturn(provider);
        when(provider.provider()).thenReturn(services);
        when(services.getService(type)).thenReturn(service);
    }

    private static SpanWrapper segment(final String segmentId, @Nullable final String parentSegmentId) {
        final SpanObject.Builder span = SpanObject.newBuilder().setSpanId(0).setParentSpanId(-1);
        if (parentSegmentId != null) {
            span.addRefs(SegmentReference.newBuilder()
                                         .setTraceId("t-1")
                                         .setParentTraceSegmentId(parentSegmentId)
                                         .setParentSpanId(0));
        }
        return SpanWrapper
            .newBuilder()
            .setSource(Source.SKYWALKING)
            .setSpan(SegmentObject.newBuilder()
                                  .setTraceId("t-1")
                                  .setTraceSegmentId(segmentId)
                                  .addSpans(span)
                                  .build()
                                  .toByteString())
            .build();
    }

    private static SpanWrapper event(final String segmentId, final int spanId) {
        return SpanWrapper
            .newBuilder()
            .setSource(Source.SKYWALKING_EVENT)
            .setSpan(SpanAttachedEvent.newBuilder()
                                      .setEvent("sent")
                                      .addTags(KeyStringValuePair.newBuilder().setKey("k").setValue("v"))
                                      .setTraceContext(SpanAttachedEvent.SpanReference.newBuilder()
                                                                                      .setTraceId("t-1")
                                                                                      .setTraceSegmentId(segmentId)
                                                                                      .setSpanId(String.valueOf(spanId)))
                                      .build()
                                      .toByteString())
            .build();
    }
}
