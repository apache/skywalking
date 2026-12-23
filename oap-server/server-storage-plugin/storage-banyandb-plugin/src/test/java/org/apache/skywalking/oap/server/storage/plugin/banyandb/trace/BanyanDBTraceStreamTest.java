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
import io.grpc.Status;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import org.apache.skywalking.banyandb.model.v1.BanyandbModel;
import org.apache.skywalking.banyandb.trace.v1.BanyandbTrace;
import org.apache.skywalking.library.banyandb.v1.client.BydbQLStream;
import org.apache.skywalking.library.banyandb.v1.client.grpc.exception.BanyanDBException;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamCompletion;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamTimeoutException;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.RetrievedTimeRange;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.StoredTrace;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;
import org.apache.skywalking.oap.server.library.module.ModuleDefine;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.util.HealthChecker;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.BanyanDBConfigLoader;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.BanyanDBStorageClient;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.BanyanDBStorageProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class BanyanDBTraceStreamTest {
    private static final RetrievedTimeRange RANGE = new RetrievedTimeRange(1, 2);

    private final BydbQLStream<BanyandbTrace.Trace> source = mock(BydbQLStream.class);
    private final HealthChecker health = mock(HealthChecker.class);
    private BanyanDBStorageClient client;
    private BanyanDBTraceStream stream;

    @BeforeEach
    void setUp() throws Exception {
        final BanyanDBStorageProvider provider = mock(BanyanDBStorageProvider.class);
        when(provider.getModule()).thenReturn(mock(ModuleDefine.class));
        client = new BanyanDBStorageClient(mock(ModuleManager.class), new BanyanDBConfigLoader(provider).loadConfig());
        client.registerChecker(health);
        stream = new BanyanDBTraceStream(client, source, RANGE);
    }

    @Test
    void returnsTheTracesOfTheStream() throws Exception {
        when(source.header()).thenReturn(accepted(BanyandbModel.StreamResultSemantics.STREAM_RESULT_SEMANTICS_QUERY_EQUIVALENT));
        final SpanWrapper span = SpanWrapper.newBuilder().setSpan(ByteString.copyFromUtf8("span")).build();
        when(source.next())
            .thenReturn(List.of(BanyandbTrace.Trace
                                    .newBuilder()
                                    .setTraceId("t-1")
                                    .addSpans(BanyandbTrace.Span.newBuilder().setSpan(span.toByteString()))
                                    .build()))
            .thenReturn(Collections.emptyList())
            .thenReturn(null);
        when(source.completion()).thenReturn(BanyandbModel.StreamCompletion.STREAM_COMPLETION_LIMIT_REACHED);

        assertTrue(stream.header().isIncremental());
        assertFalse(stream.header().isIdsMayRepeat());
        assertEquals(7, stream.header().getLimit());
        assertSame(RANGE, stream.header().getRetrievedTimeRange());
        final List<StoredTrace> rows = stream.next();
        assertEquals(1, rows.size());
        assertEquals("t-1", rows.get(0).getTraceId());
        assertEquals(List.of(span), rows.get(0).getSpans());
        assertEquals(Collections.emptyList(), stream.next());
        assertNull(stream.next());
        assertEquals(QueryStreamCompletion.LIMIT_REACHED, stream.completion());
        stream.close();
        verify(source).close();
    }

    @Test
    void tellsWhenATraceMayBeInTwoRows() throws Exception {
        when(source.header()).thenReturn(accepted(BanyandbModel.StreamResultSemantics.STREAM_RESULT_SEMANTICS_TRACE_EQUAL_KEY_RUNS));

        assertTrue(stream.header().isIdsMayRepeat());
    }

    @Test
    void anEmptyResultThatWasNotScannedIsExhausted() throws Exception {
        when(source.completion()).thenReturn(BanyandbModel.StreamCompletion.STREAM_COMPLETION_SHORT_CIRCUITED);

        assertEquals(QueryStreamCompletion.EXHAUSTED, stream.completion());
    }

    @Test
    void aServerThatFailsIsUnhealthy() throws Exception {
        when(source.header()).thenThrow(failure(Status.Code.UNAVAILABLE));

        assertFalse(assertThrows(IOException.class, stream::header) instanceof QueryStreamTimeoutException);
        verify(health).unHealth(any(Throwable.class));
    }

    @ParameterizedTest
    @EnumSource(value = Status.Code.class, names = {"DEADLINE_EXCEEDED", "CANCELLED", "INVALID_ARGUMENT"})
    void aFailureTheServerDidNotCauseDoesNotMakeItUnhealthy(final Status.Code code) throws Exception {
        when(source.next()).thenThrow(failure(code));

        final IOException e = assertThrows(IOException.class, stream::next);

        assertEquals(code == Status.Code.DEADLINE_EXCEEDED, e instanceof QueryStreamTimeoutException);
        assertInstanceOf(BanyanDBException.class, e.getCause());
        verify(health, never()).unHealth(any(Throwable.class));
    }

    private static BanyandbModel.StreamHeader accepted(final BanyandbModel.StreamResultSemantics semantics) {
        return BanyandbModel.StreamHeader.newBuilder().setResultSemantics(semantics).setEffectiveLimit(7).build();
    }

    private static BanyanDBException failure(final Status.Code code) {
        return new BanyanDBException("test", null, code, false);
    }
}
