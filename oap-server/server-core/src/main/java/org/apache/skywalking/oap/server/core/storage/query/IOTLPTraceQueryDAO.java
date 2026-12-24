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

package org.apache.skywalking.oap.server.core.storage.query;

import java.io.IOException;
import java.util.List;
import javax.annotation.Nullable;
import org.apache.skywalking.oap.server.core.otlp.OTLPServiceTraffic;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.input.OTLPTraceQueryCondition;
import org.apache.skywalking.oap.server.core.query.stream.QueryStream;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamOptions;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamUnsupportedException;
import org.apache.skywalking.oap.server.core.query.type.debugging.DebuggingSpan;
import org.apache.skywalking.oap.server.core.query.type.debugging.DebuggingTraceContext;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.StoredTrace;
import org.apache.skywalking.oap.server.core.storage.DAO;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;

/**
 * Reads natively stored OTLP spans, {@code otlp_span}, and their name catalogs. Every storage returns the spans
 * as {@link SpanWrapper} carrying the stored single-span {@code ResourceSpans} bytes, so {@code server-core}
 * never decodes the OTLP protobuf.
 */
public interface IOTLPTraceQueryDAO extends DAO {
    /**
     * The three catalogs list every name the storage retains and take no time range: their traffic rows are
     * insert-only ({@code supportUpdate = false}), so each keeps the minute its name was first seen, and a
     * time-bounded read would drop every name older than the window.
     *
     * @param layer a {@code resource.service.layer}, or null for every row
     * @return one row per service name and layer it arrived with, so a name stored with two layers is two rows; a
     * caller that wants the names alone de-duplicates them. With a layer, only that layer's rows
     */
    List<OTLPServiceTraffic> getServices(@Nullable String layer) throws IOException;

    List<String> getSpanNames(String serviceName) throws IOException;

    List<String> getPeerServiceNames(String serviceName) throws IOException;

    /**
     * @param duration nullable: the lookup then searches everything the storage retains; a non-null one bounds it to
     *                 the spans that started in the range on Elasticsearch and JDBC, and to the day segments the
     *                 range touches on BanyanDB, whose trace model resolves a trace id per segment. Its
     *                 {@code coldStage} flag targets the BanyanDB cold stage instead of the hot and warm stages.
     */
    List<SpanWrapper> queryTraceById(String traceId, @Nullable Duration duration) throws IOException;

    /**
     * The conditions match the whole stored span, but each returned wrapper carries the span's compact copy,
     * {@code span_compact}, not {@code data_binary}: the TraceQL search and its filtered tag lookups read only the
     * attributes the copy keeps. {@link #queryTraceById} returns the whole spans.
     *
     * @return the spans of every matched trace, grouped by trace, newest trace first for
     * {@code QueryOrder.BY_START_TIME} and longest first for {@code QueryOrder.BY_DURATION}. Each wrapper is
     * {@code OTLPSpanRecord#getCompactSpanWrapper}. A span stored before {@code span_compact} existed has no copy:
     * Elasticsearch and JDBC read its {@code data_binary} for it, BanyanDB returns an empty span.
     */
    List<List<SpanWrapper>> queryTraces(OTLPTraceQueryCondition condition) throws IOException;

    /**
     * The traces of {@link #queryTraces} in the same order, handed over while the storage still searches. Only BanyanDB
     * can do so.
     *
     * @param condition the condition, whose limit is that of the stream
     * @param options   how the stream runs
     * @return the traces, which the caller has to close
     * @throws QueryStreamUnsupportedException if the storage cannot stream
     * @throws IOException                     if the query cannot be started
     */
    default QueryStream<StoredTrace> streamTraces(final OTLPTraceQueryCondition condition,
                                                  final QueryStreamOptions options) throws IOException {
        throw new QueryStreamUnsupportedException("the storage cannot stream OTLP traces, only BanyanDB can");
    }

    default List<SpanWrapper> queryTraceByIdDebuggable(final String traceId,
                                                       @Nullable final Duration duration) throws IOException {
        final DebuggingTraceContext traceContext = DebuggingTraceContext.TRACE_CONTEXT.get();
        DebuggingSpan span = null;
        try {
            if (traceContext != null) {
                span = traceContext.createSpan("Query Dao: queryTraceById");
                span.setMsg("Condition: TraceId: " + traceId + ", Duration: " + duration);
            }
            return queryTraceById(traceId, duration);
        } finally {
            if (traceContext != null && span != null) {
                traceContext.stopSpan(span);
            }
        }
    }

    default List<List<SpanWrapper>> queryTracesDebuggable(final OTLPTraceQueryCondition condition) throws IOException {
        final DebuggingTraceContext traceContext = DebuggingTraceContext.TRACE_CONTEXT.get();
        DebuggingSpan span = null;
        try {
            if (traceContext != null) {
                span = traceContext.createSpan("Query Dao: queryTraces");
                span.setMsg("Condition: " + condition);
            }
            return queryTraces(condition);
        } finally {
            if (traceContext != null && span != null) {
                traceContext.stopSpan(span);
            }
        }
    }
}
