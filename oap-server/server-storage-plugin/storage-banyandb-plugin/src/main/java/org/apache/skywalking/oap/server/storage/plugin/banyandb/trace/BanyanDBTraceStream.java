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

import io.grpc.Status;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.apache.skywalking.banyandb.model.v1.BanyandbModel;
import org.apache.skywalking.banyandb.trace.v1.BanyandbTrace;
import org.apache.skywalking.library.banyandb.v1.client.BydbQLStream;
import org.apache.skywalking.library.banyandb.v1.client.grpc.exception.BanyanDBException;
import org.apache.skywalking.oap.server.core.query.stream.QueryStream;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamCompletion;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamHeader;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamTimeoutException;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.RetrievedTimeRange;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.StoredTrace;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.BanyanDBStorageClient;

/**
 * The traces of a BanyanDB streaming query.
 */
@RequiredArgsConstructor
class BanyanDBTraceStream implements QueryStream<StoredTrace> {
    private final BanyanDBStorageClient client;
    private final BydbQLStream<BanyandbTrace.Trace> stream;
    private final RetrievedTimeRange retrievedTimeRange;

    @Override
    public QueryStreamHeader header() throws IOException {
        final BanyandbModel.StreamHeader accepted;
        try {
            accepted = client.readStream(stream::header);
        } catch (BanyanDBException e) {
            throw translate(e);
        }
        return QueryStreamHeader
            .builder()
            .incremental(true)
            .limit(accepted.getEffectiveLimit())
            .idsMayRepeat(accepted.getResultSemantics()
                              == BanyandbModel.StreamResultSemantics.STREAM_RESULT_SEMANTICS_TRACE_EQUAL_KEY_RUNS)
            .retrievedTimeRange(retrievedTimeRange)
            .progressInterval(Duration.ofMillis(accepted.getEffectiveOptions().getProgressIntervalMs()))
            .build();
    }

    @Override
    public List<StoredTrace> next() throws IOException {
        final List<BanyandbTrace.Trace> traces;
        try {
            traces = client.readStream(stream::next);
        } catch (BanyanDBException e) {
            throw translate(e);
        }
        if (traces == null) {
            return null;
        }
        final List<StoredTrace> rows = new ArrayList<>(traces.size());
        for (final BanyandbTrace.Trace trace : traces) {
            rows.add(new StoredTrace(trace.getTraceId(), parseSpans(trace)));
        }
        return rows;
    }

    /**
     * @param trace a trace of the stream
     * @return its spans, here from the payload of each
     * @throws IOException if a span cannot be read
     */
    List<SpanWrapper> parseSpans(final BanyandbTrace.Trace trace) throws IOException {
        return BanyanDBTraceQueryDAO.parseSpans(trace);
    }

    @Override
    public QueryStreamCompletion completion() {
        return stream.completion() == BanyandbModel.StreamCompletion.STREAM_COMPLETION_LIMIT_REACHED
            ? QueryStreamCompletion.LIMIT_REACHED
            : QueryStreamCompletion.EXHAUSTED;
    }

    @Override
    public void close() {
        stream.close();
    }

    private static IOException translate(final BanyanDBException e) {
        return e.getStatus() == Status.Code.DEADLINE_EXCEEDED
            ? new QueryStreamTimeoutException("BanyanDB did not complete the trace stream in time", e)
            : new IOException("BanyanDB failed to stream the traces: " + e.getMessage(), e);
    }
}
