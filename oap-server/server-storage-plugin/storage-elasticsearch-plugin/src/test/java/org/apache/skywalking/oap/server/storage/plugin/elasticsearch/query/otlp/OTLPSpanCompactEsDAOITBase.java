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

package org.apache.skywalking.oap.server.storage.plugin.elasticsearch.query.otlp;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.otlp.OTLPSpanRecord;
import org.apache.skywalking.oap.server.core.query.enumeration.Step;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.input.OTLPTraceQueryCondition;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.ElasticSearchQueryITSupport;
import org.joda.time.DateTime;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.elasticsearch.ElasticsearchContainer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link OTLPTraceQueryEsDAO#queryTraces} returns each span as its {@code span_compact}, with the stored service,
 * instance and peer service, and a span without a copy as its {@code data_binary}; {@code queryTraceById} still
 * returns the {@code data_binary}. A nested class of an IT names the server and the storage mode.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public abstract class OTLPSpanCompactEsDAOITBase {
    private static final String WITH_COMPACT = "4bf92f3577b34da6a3ce929d0e0e0c01";
    private static final String WITHOUT_COMPACT = "4bf92f3577b34da6a3ce929d0e0e0c02";
    private static final byte[] COMPACT = "compact span".getBytes(StandardCharsets.UTF_8);
    private static final long START = System.currentTimeMillis() - 60_000L;

    private final ElasticsearchContainer server;
    private final ElasticSearchQueryITSupport.Mode mode;
    private ElasticSearchQueryITSupport support;
    private OTLPTraceQueryEsDAO dao;

    protected OTLPSpanCompactEsDAOITBase(final ElasticsearchContainer server,
                                         final ElasticSearchQueryITSupport.Mode mode) {
        this.server = server;
        this.mode = mode;
    }

    @BeforeAll
    public void writeSpans() throws Exception {
        support = ElasticSearchQueryITSupport.connect(server, mode, getClass());
        final Model spans = support.installRecord(OTLPSpanRecord.class);
        support.writeRecords(spans, new OTLPSpanRecord.Builder(), Arrays.asList(
            span(WITH_COMPACT, COMPACT), span(WITHOUT_COMPACT, null)));
        dao = new OTLPTraceQueryEsDAO(support.getClient());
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
        assertTrue(compact.getCompact());
    }

    @Test
    public void readsTheWholeSpanOfASpanWithoutACopy() {
        final SpanWrapper whole = search().get(WITHOUT_COMPACT);

        assertEquals(WITHOUT_COMPACT, whole.getSpan().toStringUtf8());
        assertEquals("checkout-1", whole.getServiceInstance());
        assertFalse(whole.getCompact());
    }

    @Test
    public void readsTheWholeSpanByTraceId() throws Exception {
        final List<SpanWrapper> trace = dao.queryTraceById(WITH_COMPACT, duration(START - 60_000L, START + 60_000L));

        assertEquals(1, trace.size());
        assertEquals(WITH_COMPACT, trace.get(0).getSpan().toStringUtf8());
    }

    /**
     * @return each trace's one span, by trace id: a copy is the compact span, a span without one is its payload, the
     * trace id
     */
    private Map<String, SpanWrapper> search() {
        final OTLPTraceQueryCondition condition = new OTLPTraceQueryCondition();
        condition.setQueryDuration(duration(START - 60_000L, START + 60_000L));
        final Map<String, SpanWrapper> spans = new HashMap<>();
        for (final List<SpanWrapper> trace : dao.queryTraces(condition)) {
            assertEquals(1, trace.size());
            final SpanWrapper span = trace.get(0);
            spans.put(span.getCompact() ? WITH_COMPACT : span.getSpan().toStringUtf8(), span);
        }
        assertEquals(Set.of(WITH_COMPACT, WITHOUT_COMPACT), spans.keySet());
        return spans;
    }

    private static Duration duration(final long start, final long end) {
        final Duration duration = new Duration();
        duration.setStep(Step.SECOND);
        duration.setStart(new DateTime(start).toString("yyyy-MM-dd HHmmss"));
        duration.setEnd(new DateTime(end).toString("yyyy-MM-dd HHmmss"));
        return duration;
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
