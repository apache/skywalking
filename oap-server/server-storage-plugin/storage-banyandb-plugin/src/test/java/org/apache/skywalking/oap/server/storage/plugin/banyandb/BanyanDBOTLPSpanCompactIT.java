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

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.banyandb.model.v1.BanyandbModel;
import org.apache.skywalking.banyandb.trace.v1.BanyandbTrace;
import org.apache.skywalking.library.banyandb.v1.client.TraceQueryResponse;
import org.apache.skywalking.library.banyandb.v1.client.Value;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.otlp.OTLPSpanRecord;
import org.apache.skywalking.oap.server.core.query.input.OTLPTraceQueryCondition;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.trace.BanyanDBOTLPTraceQueryDAO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.testcontainers.shaded.org.awaitility.Awaitility.await;

/**
 * {@code span_compact}, a {@code byte[]} column that is not {@code storageOnly}, is written to
 * BanyanDB as a binary tag of the {@code otlp_span} trace and read back as written; a span without one still writes.
 */
@Testcontainers
public class BanyanDBOTLPSpanCompactIT {
    private static final String WITH_COMPACT = "00000000000000000000000000000001";
    private static final String WITHOUT_COMPACT = "00000000000000000000000000000002";
    private static final byte[] COMPACT = "compact span".getBytes(StandardCharsets.UTF_8);

    @Container
    private static final GenericContainer<?> BANYANDB = BanyanDBQueryITSupport.banyanDB();

    private static BanyanDBQueryITSupport SUPPORT;
    private static long START;

    @BeforeAll
    public static void writeSpans() throws Exception {
        SUPPORT = BanyanDBQueryITSupport.connect(BANYANDB);
        final Model model = SUPPORT.install(OTLPSpanRecord.class, DefaultScopeDefine.OTLP_SPAN, OTLPSpanRecord.INDEX_NAME);
        START = System.currentTimeMillis() - 1000L;
        SUPPORT.write(model, new OTLPSpanRecord.Builder(), List.of(
            span(WITH_COMPACT, COMPACT), span(WITHOUT_COMPACT, null)));
        await().atMost(30, TimeUnit.SECONDS)
               .untilAsserted(() -> assertFalse(spans(WITHOUT_COMPACT).isEmpty()));
    }

    @AfterAll
    public static void close() throws Exception {
        if (SUPPORT != null) {
            SUPPORT.close();
        }
    }

    @Test
    public void readsTheCompactSpanBackAsWritten() throws Exception {
        final List<BanyandbTrace.Span> spans = spans(WITH_COMPACT);
        assertEquals(1, spans.size());
        assertArrayEquals(COMPACT, tags(spans.get(0)).get(OTLPSpanRecord.SPAN_COMPACT).getBinaryData().toByteArray());
        assertEquals(WITH_COMPACT, SpanWrapper.parseFrom(spans.get(0).getSpan()).getSpan().toStringUtf8());
    }

    @Test
    public void storesASpanWithoutACompactSpan() throws Exception {
        final List<BanyandbTrace.Span> spans = spans(WITHOUT_COMPACT);
        assertEquals(1, spans.size());
        final BanyandbModel.TagValue compact = tags(spans.get(0)).get(OTLPSpanRecord.SPAN_COMPACT);
        assertFalse(compact != null && compact.hasBinaryData() && !compact.getBinaryData().isEmpty());
    }

    @Test
    public void searchesTheCompactSpansWithTheStoredColumns() throws Exception {
        final Map<String, SpanWrapper> spans = search();

        final SpanWrapper compact = spans.get(WITH_COMPACT);
        assertArrayEquals(COMPACT, compact.getSpan().toByteArray());
        assertEquals("otlp-compact-it", compact.getService());
        assertEquals("checkout-1", compact.getServiceInstance());
        assertEquals("inventory", compact.getPeerService());
        assertTrue(spans.get(WITHOUT_COMPACT).getSpan().isEmpty());
    }

    @Test
    public void readsTheWholeSpanByTraceId() throws Exception {
        final List<SpanWrapper> trace = new BanyanDBOTLPTraceQueryDAO(SUPPORT.getClient()).queryTraceById(
            WITH_COMPACT, BanyanDBQueryITSupport.around(START, START));

        assertEquals(1, trace.size());
        assertEquals(WITH_COMPACT, trace.get(0).getSpan().toStringUtf8());
    }

    /**
     * @return each trace's one span, by trace id: of the two, only the span written with a compact copy is not empty
     */
    private static Map<String, SpanWrapper> search() throws Exception {
        final OTLPTraceQueryCondition condition = new OTLPTraceQueryCondition();
        condition.setQueryDuration(BanyanDBQueryITSupport.around(START, START));
        final Map<String, SpanWrapper> spans = new HashMap<>();
        for (final List<SpanWrapper> trace : new BanyanDBOTLPTraceQueryDAO(SUPPORT.getClient()).queryTraces(condition)) {
            assertEquals(1, trace.size());
            final SpanWrapper span = trace.get(0);
            spans.put(span.getSpan().isEmpty() ? WITHOUT_COMPACT : WITH_COMPACT, span);
        }
        assertEquals(2, spans.size());
        return spans;
    }

    private static List<BanyandbTrace.Span> spans(final String traceId) throws Exception {
        final MetadataRegistry.Schema schema = MetadataRegistry.INSTANCE.findRecordMetadata(OTLPSpanRecord.INDEX_NAME);
        final TraceQueryResponse response = SUPPORT.getClient().queryTrace(
            "SELECT " + OTLPSpanRecord.SPAN_COMPACT + " FROM TRACE " + schema.getMetadata().name()
                + " IN " + schema.getMetadata().getGroup()
                + " TIME BETWEEN ? AND ? WHERE " + OTLPSpanRecord.TRACE_ID + " = ?",
            Value.timestampTagValue(START - 60_000L), Value.timestampTagValue(START + 60_000L),
            Value.stringTagValue(traceId));
        if (response.getTraces().isEmpty()) {
            return List.of();
        }
        return response.getTraces().get(0).getSpansList();
    }

    private static Map<String, BanyandbModel.TagValue> tags(final BanyandbTrace.Span span) {
        final Map<String, BanyandbModel.TagValue> tags = new HashMap<>();
        for (final BanyandbModel.Tag tag : span.getTagsList()) {
            tags.put(tag.getKey(), tag.getValue());
        }
        return tags;
    }

    /**
     * The span payload is the trace id, so a read tells the two spans apart without decoding a {@code SpanWrapper}.
     */
    private static OTLPSpanRecord span(final String traceId, final byte[] compact) {
        final OTLPSpanRecord span = new OTLPSpanRecord();
        span.setTraceId(traceId);
        span.setSpanId("0000000000000001");
        span.setParentSpanId("");
        span.setServiceName("otlp-compact-it");
        span.setServiceInstance("checkout-1");
        span.setScopeName("");
        span.setName("GET /compact");
        span.setKind(2);
        span.setStatusCode(0);
        span.setPeerService("inventory");
        span.setStartTime(START);
        span.setDuration(1_000L);
        span.setTags(List.of());
        span.setDataBinary(traceId.getBytes(StandardCharsets.UTF_8));
        span.setSpanCompact(compact);
        span.setTimeBucket(TimeBucket.getRecordTimeBucket(START));
        return span;
    }
}
