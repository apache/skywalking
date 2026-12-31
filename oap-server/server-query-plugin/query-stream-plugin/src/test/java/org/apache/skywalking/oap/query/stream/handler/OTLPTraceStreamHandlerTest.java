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

package org.apache.skywalking.oap.query.stream.handler;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.protobuf.ByteString;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.ServiceRequestContext;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Status;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.skywalking.oap.server.core.config.ConfigService;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.query.OTLPTraceQueryService;
import org.apache.skywalking.oap.server.core.query.input.OTLPTraceQueryCondition;
import org.apache.skywalking.oap.server.core.query.stream.QueryStream;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamCompletion;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamHeader;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamOptions;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamUnsupportedException;
import org.apache.skywalking.oap.server.core.query.type.QueryOrder;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.RetrievedTimeRange;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.StoredTrace;
import org.apache.skywalking.oap.server.core.storage.query.proto.Source;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;
import org.apache.skywalking.oap.server.library.server.http.HTTPServer;
import org.apache.skywalking.oap.server.library.server.http.HTTPServerConfig;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * What is particular to the OTLP traces. {@link TraceStreamHandlerTest} covers how a stream is served.
 */
@SuppressWarnings("unchecked")
class OTLPTraceStreamHandlerTest {
    private static final String DURATION =
        "\"queryDuration\":{\"start\":\"2026-12-23 0800\",\"end\":\"2026-12-23 0815\",\"step\":\"MINUTE\"}";
    private static final String REQUEST =
        "{\"condition\":{\"query\":\"{ resource.service.name = \\\"checkout\\\" && status = ok }\"," + DURATION
            + ",\"queryOrder\":\"BY_DURATION\",\"limit\":10,\"spansPerSpanSet\":1}}";
    private static final OTLPTraceQueryService TRACES = mock(OTLPTraceQueryService.class);

    /**
     * Whether the handler prepared the last query on the event loop, which serves other requests too.
     */
    private static final AtomicBoolean ON_EVENT_LOOP = new AtomicBoolean(true);

    private static WebClient CLIENT;

    @BeforeAll
    static void startServer() throws IOException {
        final int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        final NamingControl namingControl = mock(NamingControl.class);
        when(namingControl.formatServiceName(anyString())).thenAnswer(call -> call.getArgument(0));
        final ConfigService configService = mock(ConfigService.class);
        when(configService.getOtlpSpanCompactTagKeys()).thenAnswer(call -> {
            ON_EVENT_LOOP.set(ServiceRequestContext.current().eventLoop().inEventLoop());
            return Set.of("span.http.response.status_code");
        });
        final HTTPServer server = new HTTPServer(
            HTTPServerConfig.builder().host("127.0.0.1").port(port).contextPath("/").idleTimeOut(30000).build());
        server.initialize();
        server.addHandler(
            new OTLPTraceStreamHandler(
                new StreamResponder(
                    10, new QueryStreamOptions(Duration.ofSeconds(10), Duration.ofSeconds(1)), 1, Duration.ofSeconds(10)),
                TRACES, namingControl, configService),
            Collections.singletonList(HttpMethod.POST));
        server.start();
        CLIENT = WebClient.of("http://127.0.0.1:" + port);
    }

    @BeforeEach
    void resetSource() {
        reset(TRACES);
    }

    @Test
    void writesEachTraceAsTheSearchReturnsIt() throws Exception {
        // The second trace has no span of the service, so the search would leave it out.
        serve(List.of(trace(1, span("checkout", 1, 0), span("checkout", 2, 1), span("frontend", 3, 1)),
                      trace(2, span("frontend", 1, 0))),
              List.of(trace(3, span("checkout", 2, 1))));

        final AggregatedHttpResponse response = post(REQUEST);

        assertEquals(HttpStatus.OK, response.status());
        assertEquals("application/x-ndjson", response.headers().get("content-type"));
        final String[] lines = response.contentUtf8().split("\n", -1);
        assertEquals("{\"header\":{\"source\":\"otlp-traces\",\"incremental\":true,\"limit\":10,\"idsMayRepeat\":false,"
                         + "\"retrievedTimeRange\":{\"startTime\":1,\"endTime\":2},\"progressIntervalMs\":1000}}", lines[0]);
        assertEquals("{\"otlpTrace\":{\"traceID\":\"00000000000000000000000000000001\",\"rootFound\":true,"
                         + "\"rootServiceName\":\"checkout\",\"rootTraceName\":\"span-1\","
                         + "\"startTimeUnixNano\":\"1000000\",\"durationMs\":3,\"spanSets\":[{\"spans\":[{"
                         + "\"spanID\":\"0000000000000001\",\"name\":\"span-1\",\"startTimeUnixNano\":\"1000000\",\"durationNanos\":\"1000000\","
                         + "\"attributes\":[{\"key\":\"http.response.status_code\",\"value\":{\"intValue\":\"200\"}},"
                         + "{\"key\":\"service.name\",\"value\":{\"stringValue\":\"checkout\"}},"
                         + "{\"key\":\"span.kind\",\"value\":{\"stringValue\":\"SPAN_KIND_UNSPECIFIED\"}},"
                         + "{\"key\":\"status\",\"value\":{\"stringValue\":\"ok\"}}]}],\"matched\":2}],"
                         + "\"serviceStats\":{\"checkout\":{\"spanCount\":2,\"errorCount\":0},"
                         + "\"frontend\":{\"spanCount\":1,\"errorCount\":0}}}}", lines[1]);
        final JsonObject second = JsonParser.parseString(lines[2]).getAsJsonObject().getAsJsonObject("otlpTrace");
        assertEquals("00000000000000000000000000000003", second.get("traceID").getAsString());
        assertEquals("false", second.get("rootFound").getAsString());
        assertEquals("{\"trailer\":{\"rows\":2,\"completion\":\"EXHAUSTED\"}}", lines[3]);
        assertEquals("", lines[4]);
        assertEquals(5, lines.length);
    }

    @Test
    void endsAtTheLimitWithFewerTracesWhenTheSearchLeavesSomeOut() throws Exception {
        serve(QueryStreamCompletion.LIMIT_REACHED, List.of(trace(1, span("checkout", 1, 0)), trace(2, span("frontend", 1, 0))));

        final String[] lines = post(REQUEST.replace("\"limit\":10", "\"limit\":2")).contentUtf8().split("\n");

        assertEquals(3, lines.length);
        assertEquals("{\"trailer\":{\"rows\":1,\"completion\":\"LIMIT_REACHED\"}}", lines[2]);
    }

    @Test
    void passesTheConditionOn() throws Exception {
        serve();

        assertEquals(200, post(REQUEST.replace("\"step\":", "\"coldStage\":true,\"step\":")).status().code());

        assertFalse(ON_EVENT_LOOP.get());
        final OTLPTraceQueryCondition condition = queriedCondition();
        assertEquals("checkout", condition.getServiceName());
        assertEquals(1, condition.getStatusCode());
        assertEquals("2026-12-23 0800", condition.getQueryDuration().getStart());
        assertTrue(condition.getQueryDuration().isColdStage());
        assertEquals(QueryOrder.BY_DURATION, condition.getQueryOrder());
        assertEquals(10, condition.getLimit());
    }

    @ParameterizedTest
    @CsvSource(value = {"NULL", "null", "\"\"", "\"{}\""}, nullValues = "NULL")
    void searchesTheTimeRangeWithoutAQuery(final String query) throws Exception {
        serve();

        assertEquals(200, post("{\"condition\":{" + (query == null ? "" : "\"query\":" + query + ",") + DURATION
                                   + ",\"limit\":5}}").status().code());

        final OTLPTraceQueryCondition condition = queriedCondition();
        assertNull(condition.getServiceName());
        assertTrue(condition.getTags().isEmpty());
        assertEquals(QueryOrder.BY_START_TIME, condition.getQueryOrder());
        assertEquals(5, condition.getLimit());
    }

    @Test
    void aStorageWithoutTheQueryIsNotImplemented() throws Exception {
        when(TRACES.streamTraces(any(), any())).thenThrow(new QueryStreamUnsupportedException("only BanyanDB"));

        assertProblem(post(REQUEST), 501, "only BanyanDB");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "\"limit\":10            | \"limit\":0           | condition.limit is required, and is greater than 0",
        "\"limit\":10,           | ''                     | condition.limit is required, and is greater than 0",
        "\"limit\":10            | \"limit\":\"10\"      | the value of condition.limit is not valid",
        "\"spansPerSpanSet\":1   | \"spansPerSpanSet\":0 | condition.spansPerSpanSet has to be greater than 0",
        "\"BY_DURATION\"         | null                   | condition.queryOrder is either BY_START_TIME or BY_DURATION",
        "\"BY_DURATION\"         | \"BY_NAME\"            | the value of condition.queryOrder is not valid",
        "\"queryDuration\":{     | \"queryDuration\":null,\"queryDuration2\":{ | unknown field condition.queryDuration2",
        "2026-12-23 0815         | 2026-12-23 0700        | condition.queryDuration ends before it starts",
        "2026-12-23 0800         | 1969-12-30 0000        | condition.queryDuration has to start after 1970-01-01",
        "\"step\":\"MINUTE\"     | \"step\":null          | condition.queryDuration needs start, end and step",
        "status = ok             | status = broken        | condition.query is not supported: Unsupported status value",
        "status = ok }           | status = ok            | condition.query is not supported: Invalid TraceQL",
        "&&                      | '||'                   | condition.query is not supported: Invalid TraceQL: line 1",
        "}}                      | },\"follow\":true}      | traces cannot be followed"
    })
    void refusesABadRequest(final String valid, final String invalid, final String detail) {
        assertTrue(REQUEST.contains(valid), valid);

        final AggregatedHttpResponse response = post(REQUEST.replace(valid, invalid));

        assertEquals(400, response.status().code(), response.contentUtf8());
        assertTrue(response.contentUtf8().contains(detail), response.contentUtf8());
        verifyNoInteractions(TRACES);
    }

    @Test
    void refusesAConditionWithoutADuration() {
        assertProblem(post("{\"condition\":{\"limit\":10}}"), 400, "condition.queryDuration is required");
        verifyNoInteractions(TRACES);
    }

    private static AggregatedHttpResponse post(final String body) {
        return CLIENT.post("/query/stream/otlp-traces", body).aggregate().join();
    }

    private static void assertProblem(final AggregatedHttpResponse response, final int status, final String detail) {
        assertEquals(status, response.status().code(), response.contentUtf8());
        assertEquals("application/problem+json", response.headers().get("content-type"));
        assertEquals(detail, JsonParser.parseString(response.contentUtf8()).getAsJsonObject().get("detail").getAsString());
    }

    private static OTLPTraceQueryCondition queriedCondition() throws IOException {
        final ArgumentCaptor<OTLPTraceQueryCondition> condition = ArgumentCaptor.forClass(OTLPTraceQueryCondition.class);
        verify(TRACES).streamTraces(condition.capture(), any());
        return condition.getValue();
    }

    private static void serve(final List<StoredTrace>... batches) throws IOException {
        serve(QueryStreamCompletion.EXHAUSTED, batches);
    }

    private static void serve(final QueryStreamCompletion completion, final List<StoredTrace>... batches) throws IOException {
        final QueryStream<StoredTrace> source = mock(QueryStream.class);
        when(source.map(any())).thenCallRealMethod();
        when(source.header()).thenReturn(
            QueryStreamHeader.builder().incremental(true).limit(10L).retrievedTimeRange(new RetrievedTimeRange(1, 2))
                             .progressInterval(Duration.ofSeconds(1)).build());
        final int[] read = {0};
        when(source.next()).thenAnswer(call -> read[0] < batches.length ? batches[read[0]++] : null);
        when(source.completion()).thenReturn(completion);
        when(TRACES.streamTraces(any(), any())).thenReturn(source);
    }

    private static StoredTrace trace(final int id, final SpanWrapper.Builder... spans) throws IOException {
        final List<SpanWrapper> stored = new ArrayList<>();
        for (final SpanWrapper.Builder span : spans) {
            final ResourceSpans.Builder copy = ResourceSpans.parseFrom(span.getSpan()).toBuilder();
            copy.getScopeSpansBuilder(0).getSpansBuilder(0).setTraceId(bytes(16, id));
            stored.add(span.setSpan(copy.build().toByteString()).build());
        }
        return new StoredTrace("trace-" + id, stored);
    }

    /**
     * @param parent the ID of the parent span, or 0 for a root span
     */
    private static SpanWrapper.Builder span(final String service, final int id, final int parent) {
        final Span span = Span.newBuilder()
                              .setSpanId(bytes(8, id))
                              .setParentSpanId(parent == 0 ? ByteString.EMPTY : bytes(8, parent))
                              .setName("span-" + id)
                              .setStartTimeUnixNano(id * 1_000_000L)
                              .setEndTimeUnixNano(id * 1_000_000L + 1_000_000L)
                              .setStatus(Status.newBuilder().setCodeValue(1))
                              .addAttributes(KeyValue.newBuilder()
                                                     .setKey("http.response.status_code")
                                                     .setValue(AnyValue.newBuilder().setIntValue(200)))
                              .build();
        return SpanWrapper.newBuilder()
                          .setSource(Source.OTLP)
                          .setService(service)
                          .setCompact(true)
                          .setSpan(ResourceSpans.newBuilder()
                                                .addScopeSpans(ScopeSpans.newBuilder().addSpans(span))
                                                .build()
                                                .toByteString());
    }

    private static ByteString bytes(final int length, final int last) {
        final byte[] bytes = new byte[length];
        bytes[length - 1] = (byte) last;
        return ByteString.copyFrom(bytes);
    }
}
