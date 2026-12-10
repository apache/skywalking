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

package org.apache.skywalking.oap.server.storage.plugin.jdbc.common.dao;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.otlp.OTLPSpanRecord;
import org.apache.skywalking.oap.server.core.query.enumeration.Step;
import org.apache.skywalking.oap.server.core.query.input.OTLPTraceQueryCondition;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.JdbcDatabaseContainer;

import static org.apache.skywalking.oap.server.storage.plugin.jdbc.common.dao.JDBCQueryITSupport.MIDNIGHT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link JDBCOTLPTraceQueryDAO#queryTraces} returns each span as its {@code span_compact}, empty for a span stored
 * without one, with the stored service, instance and peer service; {@code queryTraceById} still returns the
 * {@code data_binary}. A subclass names the server.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class JDBCOTLPSpanCompactQueryITBase {
    private static final String WITH_COMPACT = "4bf92f3577b34da6a3ce929d0e0e0c01";
    private static final String WITHOUT_COMPACT = "4bf92f3577b34da6a3ce929d0e0e0c02";
    private static final byte[] COMPACT = "compact span".getBytes(StandardCharsets.UTF_8);
    private static final long START = MIDNIGHT + 30_000L;

    private final JdbcDatabaseContainer<?> server;
    private final JDBCQueryITSupport.Target target;
    private JDBCQueryITSupport support;
    private JDBCOTLPTraceQueryDAO dao;

    JDBCOTLPSpanCompactQueryITBase(final JdbcDatabaseContainer<?> server, final JDBCQueryITSupport.Target target) {
        this.server = server;
        this.target = target;
    }

    @BeforeAll
    public void writeSpans() throws Exception {
        support = JDBCQueryITSupport.connect(server, target);
        final Model spans = support.install(
            OTLPSpanRecord.class, DefaultScopeDefine.OTLP_SPAN, OTLPSpanRecord.INDEX_NAME, DownSampling.Second);
        support.writeRecords(spans, new OTLPSpanRecord.Builder(), Arrays.asList(
            span(WITH_COMPACT, COMPACT), span(WITHOUT_COMPACT, null)));
        dao = new JDBCOTLPTraceQueryDAO(support.getClient(), support.getTableHelper());
    }

    @AfterAll
    public void close() {
        if (support != null) {
            support.close();
        }
    }

    @Test
    public void readsTheCompactSpanAndTheStoredColumns() {
        final Map<String, SpanWrapper> spans = search();

        final SpanWrapper compact = spans.get(WITH_COMPACT);
        assertEquals("compact span", compact.getSpan().toStringUtf8());
        assertEquals("checkout", compact.getService());
        assertEquals("checkout-1", compact.getServiceInstance());
        assertEquals("inventory", compact.getPeerService());
        assertTrue(spans.get(WITHOUT_COMPACT).getSpan().isEmpty());
    }

    @Test
    public void readsTheWholeSpanByTraceId() throws Exception {
        final List<SpanWrapper> trace = dao.queryTraceById(WITH_COMPACT, JDBCQueryITSupport.duration(START - 60_000L, START + 60_000L, Step.SECOND));

        assertEquals(1, trace.size());
        assertEquals(WITH_COMPACT, trace.get(0).getSpan().toStringUtf8());
    }

    /**
     * @return each trace's one span, by trace id: of the two, only the span written with a compact copy is not empty
     */
    private Map<String, SpanWrapper> search() {
        final OTLPTraceQueryCondition condition = new OTLPTraceQueryCondition();
        condition.setQueryDuration(JDBCQueryITSupport.duration(START - 60_000L, START + 60_000L, Step.SECOND));
        final Map<String, SpanWrapper> spans = new HashMap<>();
        for (final List<SpanWrapper> trace : dao.queryTraces(condition)) {
            assertEquals(1, trace.size());
            final SpanWrapper span = trace.get(0);
            spans.put(span.getSpan().isEmpty() ? WITHOUT_COMPACT : WITH_COMPACT, span);
        }
        assertEquals(2, spans.size());
        return spans;
    }

    /**
     * The payload is the trace id, which the trace-by-id read returns.
     */
    private static OTLPSpanRecord span(final String traceId, final byte[] compact) {
        final OTLPSpanRecord record = new OTLPSpanRecord();
        record.setTraceId(traceId);
        record.setSpanId("00f067aa0ba902b7");
        record.setParentSpanId("");
        record.setServiceName("checkout");
        record.setServiceInstance("checkout-1");
        record.setScopeName("io.opentelemetry.okhttp-3.0");
        record.setName("POST /stock");
        record.setKind(3);
        record.setStatusCode(0);
        record.setPeerService("inventory");
        record.setStartTime(START);
        record.setDuration(1_000_000L);
        record.setTags(Arrays.asList(OTLPSpanRecord.RESOURCE_TAG_PREFIX + "service.name=checkout"));
        record.setDataBinary(traceId.getBytes(StandardCharsets.UTF_8));
        record.setSpanCompact(compact);
        record.setTimeBucket(TimeBucket.getRecordTimeBucket(START));
        return record;
    }
}
