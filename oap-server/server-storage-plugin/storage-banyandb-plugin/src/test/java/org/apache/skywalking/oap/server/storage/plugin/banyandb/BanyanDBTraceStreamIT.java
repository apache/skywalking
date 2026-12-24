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

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.skywalking.apm.network.language.agent.v3.SegmentObject;
import org.apache.skywalking.apm.network.language.agent.v3.SpanObject;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.analysis.manual.segment.SegmentRecord;
import org.apache.skywalking.oap.server.core.query.input.TraceQueryCondition;
import org.apache.skywalking.oap.server.core.query.stream.QueryStream;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamCompletion;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamOptions;
import org.apache.skywalking.oap.server.core.query.type.Pagination;
import org.apache.skywalking.oap.server.core.query.type.QueryOrder;
import org.apache.skywalking.oap.server.core.query.type.TraceState;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.StoredTrace;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.trace.BanyanDBTraceQueryDAO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.testcontainers.shaded.org.awaitility.Awaitility.await;

/**
 * Streams traces from a real BanyanDB and compares them with what the ordinary query returns for the same condition.
 */
@Testcontainers
public class BanyanDBTraceStreamIT {
    /** More than two of BanyanDB's chunks, which hold 256 traces by default. */
    private static final int TRACES = 600;
    private static final String SERVICE_ID = IDManager.ServiceID.buildId("trace-stream-it", true);
    private static final QueryStreamOptions OPTIONS =
        new QueryStreamOptions(Duration.ofSeconds(30), Duration.ofSeconds(1));

    @Container
    private static final GenericContainer<?> BANYANDB = BanyanDBQueryITSupport.banyanDB();

    private static BanyanDBQueryITSupport SUPPORT;
    private static BanyanDBTraceQueryDAO QUERY_DAO;
    private static org.apache.skywalking.oap.server.core.query.input.Duration DURATION;

    @BeforeAll
    public static void writeSegments() throws Exception {
        SUPPORT = BanyanDBQueryITSupport.connect(BANYANDB);
        final Model model = SUPPORT.install(SegmentRecord.class, DefaultScopeDefine.SEGMENT, SegmentRecord.INDEX_NAME);
        final long first = System.currentTimeMillis() - TRACES * 100L;
        final List<SegmentRecord> segments = new ArrayList<>();
        for (int i = 0; i < TRACES; i++) {
            // Each start time and each latency occurs once, so both orders are total and two queries agree on them.
            segments.add(segment("segment-" + i, "trace-" + i, first + i * 100L, 1 + (i * 7) % TRACES, i % 3 == 0));
        }
        SUPPORT.write(model, new SegmentRecord.Builder(), segments);

        QUERY_DAO = new BanyanDBTraceQueryDAO(SUPPORT.getClient(), TRACES, mock(ModuleManager.class));
        DURATION = BanyanDBQueryITSupport.around(first, first + TRACES * 100L);
        await().atMost(30, TimeUnit.SECONDS)
               .untilAsserted(() -> assertEquals(
                   TRACES, QUERY_DAO.queryTraces(condition(TraceState.ALL, QueryOrder.BY_START_TIME, 1, TRACES * 2))
                                    .getTraces().size()));
    }

    @AfterAll
    public static void close() throws IOException {
        if (SUPPORT != null) {
            SUPPORT.close();
        }
    }

    static Stream<Arguments> searches() {
        return Stream.of(
            Arguments.of(condition(TraceState.ALL, QueryOrder.BY_START_TIME, 1, TRACES * 2), TRACES),
            Arguments.of(condition(TraceState.ALL, QueryOrder.BY_DURATION, 1, TRACES * 2), TRACES),
            Arguments.of(condition(TraceState.ERROR, QueryOrder.BY_START_TIME, 1, TRACES), TRACES / 3),
            Arguments.of(condition(TraceState.ALL, QueryOrder.BY_START_TIME, 1, 400), 400),
            Arguments.of(condition(TraceState.ALL, QueryOrder.BY_DURATION, 2, 400), TRACES - 400),
            Arguments.of(condition(TraceState.ALL, QueryOrder.BY_START_TIME, 5, 400), 0)
        );
    }

    @ParameterizedTest
    @MethodSource("searches")
    public void streamsTheResultOfTheOrdinaryQuery(final TraceQueryCondition condition,
                                                   final int expected) throws IOException {
        final int limit = condition.getPaging().getPageSize();
        try (QueryStream<StoredTrace> stream = QUERY_DAO.streamTraces(condition, OPTIONS)) {
            assertTrue(stream.header().isIncremental());
            assertFalse(stream.header().isIdsMayRepeat());
            assertEquals(limit, stream.header().getLimit());
            final List<StoredTrace> streamed = readAll(stream);

            assertEquals(expected, streamed.size());
            assertEquals(QUERY_DAO.queryTraces(condition).getTraces(),
                         streamed.stream().map(StoredTrace::getSpans).collect(Collectors.toList()));
            for (final StoredTrace trace : streamed) {
                assertEquals(SegmentObject.parseFrom(trace.getSpans().get(0).getSpan()).getTraceId(), trace.getTraceId());
            }
            assertEquals(expected == limit ? QueryStreamCompletion.LIMIT_REACHED : QueryStreamCompletion.EXHAUSTED,
                         stream.completion());
        }
    }

    @Test
    public void onlyAPageWithANextOneReachesTheLimit() throws IOException {
        for (int page = 1; page <= 2; page++) {
            final TraceQueryCondition condition =
                condition(TraceState.ALL, QueryOrder.BY_START_TIME, page, TRACES / 2);
            try (QueryStream<StoredTrace> stream = QUERY_DAO.streamTraces(condition, OPTIONS)) {
                assertEquals(TRACES / 2, stream.header().getLimit());
                assertEquals(OPTIONS.getProgressInterval(), stream.header().getProgressInterval());
                assertEquals(QUERY_DAO.queryTraces(condition).getTraces(),
                             readAll(stream).stream().map(StoredTrace::getSpans).collect(Collectors.toList()));
                assertEquals(page == 1 ? QueryStreamCompletion.LIMIT_REACHED : QueryStreamCompletion.EXHAUSTED,
                             stream.completion());
            }
        }
    }

    @Test
    public void streamsOneTraceByItsIdWithoutADuration() throws IOException {
        final TraceQueryCondition condition = condition(TraceState.ALL, QueryOrder.BY_START_TIME, 1, 10);
        condition.setQueryDuration(null);
        condition.setTraceId("trace-7");

        try (QueryStream<StoredTrace> stream = QUERY_DAO.streamTraces(condition, OPTIONS)) {
            assertEquals(0, stream.header().getRetrievedTimeRange().getStartTime());
            assertEquals(List.of("trace-7"),
                         readAll(stream).stream().map(StoredTrace::getTraceId).collect(Collectors.toList()));
        }
    }

    @Test
    public void closingStopsTheStreamAndTheNextQueryWorks() throws IOException {
        final TraceQueryCondition condition = condition(TraceState.ALL, QueryOrder.BY_START_TIME, 1, TRACES);
        final QueryStream<StoredTrace> stream = QUERY_DAO.streamTraces(condition, OPTIONS);
        stream.header();
        final List<StoredTrace> first = stream.next();
        assertTrue(first.size() < TRACES, "the first of several chunks, but it has " + first.size() + " traces");
        stream.close();
        assertThrows(IOException.class, () -> readAll(stream));

        try (QueryStream<StoredTrace> next = QUERY_DAO.streamTraces(condition, OPTIONS)) {
            next.header();
            assertEquals(TRACES, readAll(next).size());
        }
    }

    private static List<StoredTrace> readAll(final QueryStream<StoredTrace> stream) throws IOException {
        final List<StoredTrace> traces = new ArrayList<>();
        for (List<StoredTrace> rows = stream.next(); rows != null; rows = stream.next()) {
            traces.addAll(rows);
        }
        assertNull(stream.next());
        return traces;
    }

    private static TraceQueryCondition condition(final TraceState state, final QueryOrder order, final int page,
                                                 final int pageSize) {
        final TraceQueryCondition condition = new TraceQueryCondition();
        condition.setServiceId(SERVICE_ID);
        condition.setQueryDuration(DURATION);
        condition.setTraceState(state);
        condition.setQueryOrder(order);
        condition.setPaging(new Pagination(page, pageSize));
        return condition;
    }

    private static SegmentRecord segment(final String segmentId, final String traceId, final long startTime,
                                         final int latency, final boolean error) {
        final SegmentRecord segment = new SegmentRecord();
        segment.setSegmentId(segmentId);
        segment.setTraceId(traceId);
        segment.setServiceId(SERVICE_ID);
        segment.setServiceInstanceId(IDManager.ServiceInstanceID.buildId(SERVICE_ID, "instance"));
        segment.setEndpointId(IDManager.EndpointID.buildId(SERVICE_ID, "GET:/"));
        segment.setStartTime(startTime);
        segment.setLatency(latency);
        segment.setIsError(error ? 1 : 0);
        segment.setTimeBucket(TimeBucket.getRecordTimeBucket(startTime));
        segment.setDataBinary(SegmentObject.newBuilder()
                                           .setTraceId(traceId)
                                           .setTraceSegmentId(segmentId)
                                           .addSpans(SpanObject.newBuilder()
                                                               .setSpanId(0)
                                                               .setParentSpanId(-1)
                                                               .setStartTime(startTime)
                                                               .setEndTime(startTime + latency)
                                                               .setIsError(error))
                                           .build()
                                           .toByteArray());
        segment.setTags(Collections.emptyList());
        return segment;
    }
}
