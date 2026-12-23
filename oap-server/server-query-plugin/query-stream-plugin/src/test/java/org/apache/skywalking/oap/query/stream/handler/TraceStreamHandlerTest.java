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
import com.linecorp.armeria.client.ClientFactory;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpResponseWriter;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.SplitHttpResponse;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.skywalking.oap.server.core.query.TraceQueryService;
import org.apache.skywalking.oap.server.core.query.input.TraceQueryCondition;
import org.apache.skywalking.oap.server.core.query.stream.QueryStream;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamCompletion;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamHeader;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamOptions;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamTimeoutException;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamUnsupportedException;
import org.apache.skywalking.oap.server.core.query.type.KeyValue;
import org.apache.skywalking.oap.server.core.query.type.QueryOrder;
import org.apache.skywalking.oap.server.core.query.type.Span;
import org.apache.skywalking.oap.server.core.query.type.TraceState;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.RetrievedTimeRange;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.StreamedTrace;
import org.apache.skywalking.oap.server.library.server.http.HTTPServer;
import org.apache.skywalking.oap.server.library.server.http.HTTPServerConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Calls the traces route on OAP's own HTTP server, in both HTTP versions, with a source the test controls.
 */
@Timeout(60)
class TraceStreamHandlerTest {
    private static final int TIMEOUT_SECONDS = 3;
    private static final String CONDITION =
        "{\"queryDuration\":{\"start\":\"2026-12-23 0800\",\"end\":\"2026-12-23 0815\",\"step\":\"MINUTE\"},"
            + "\"traceState\":\"ALL\",\"queryOrder\":\"BY_START_TIME\",\"paging\":{\"pageNum\":1,\"pageSize\":10}}";
    private static final String REQUEST = "{\"condition\":" + CONDITION + "}";
    private static final TraceQueryService TRACES = mock(TraceQueryService.class);
    private static final ClientFactory CLIENTS = ClientFactory.builder().build();

    private static int PORT;

    @BeforeAll
    static void startServer() throws IOException {
        PORT = startServer(100);
    }

    private static int startServer(final int maxStreams) throws IOException {
        final int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        final HTTPServer server = new HTTPServer(
            HTTPServerConfig.builder().host("127.0.0.1").port(port).contextPath("/").idleTimeOut(30000).build());
        server.initialize();
        server.addHandler(
            new TraceStreamHandler(
                new StreamResponder(
                    maxStreams,
                    new QueryStreamOptions(Duration.ofSeconds(TIMEOUT_SECONDS), Duration.ofSeconds(1))),
                TRACES),
            Collections.singletonList(HttpMethod.POST));
        server.start();
        return port;
    }

    @AfterAll
    static void closeClients() {
        CLIENTS.close();
    }

    @BeforeEach
    void resetSource() {
        reset(TRACES);
    }

    @ParameterizedTest
    @ValueSource(strings = {"h1c", "h2c"})
    void writesEachEventAsOneLine(final String protocol) throws Exception {
        final Source source = serve(new Source());
        source.offer(List.of(trace("t-1"), trace("t-2")));
        source.offer(Collections.emptyList());
        source.offer(List.of(trace("t-1")));
        source.complete(QueryStreamCompletion.LIMIT_REACHED);

        final AggregatedHttpResponse response = post(protocol, REQUEST);

        assertEquals(HttpStatus.OK, response.status());
        assertEquals("application/x-ndjson", response.headers().get("content-type"));
        assertEquals("no", response.headers().get("x-accel-buffering"));
        final String[] lines = response.contentUtf8().split("\n", -1);
        assertEquals("{\"header\":{\"source\":\"traces\",\"incremental\":true,\"limit\":10,\"idsMayRepeat\":true,"
                         + "\"retrievedTimeRange\":{\"startTime\":1,\"endTime\":2},\"progressIntervalMs\":1000}}", lines[0]);
        assertEquals("{\"trace\":{\"traceId\":\"t-1\",\"spans\":[{\"traceId\":\"t-1\",\"segmentId\":\"s-1\",\"spanId\":0,"
                         + "\"parentSpanId\":-1,\"refs\":[],\"serviceCode\":null,\"serviceInstanceName\":null,"
                         + "\"startTime\":5,\"endTime\":6,\"endpointName\":\"/\u00fc\\n\",\"type\":null,\"peer\":null,"
                         + "\"component\":null,\"isError\":true,\"layer\":null,\"tags\":[{\"key\":\"k\",\"value\":\"v\"}],"
                         + "\"logs\":[],\"attachedEvents\":[]}]}}", lines[1]);
        assertTrue(lines[2].startsWith("{\"trace\":{\"traceId\":\"t-2\""), lines[2]);
        assertEquals("{\"progress\":{\"rows\":2}}", lines[3]);
        assertTrue(lines[4].startsWith("{\"trace\":{\"traceId\":\"t-1\""), lines[4]);
        assertEquals("{\"trailer\":{\"rows\":3,\"completion\":\"LIMIT_REACHED\"}}", lines[5]);
        assertEquals("", lines[6]);
        assertEquals(7, lines.length);
        assertTrue(source.closed.await(10, TimeUnit.SECONDS));
    }

    @Test
    void passesTheConditionAndTheOptionsOn() throws Exception {
        final Source source = serve(new Source());
        source.complete(QueryStreamCompletion.EXHAUSTED);

        post("h1c", "{\"condition\":{\"serviceId\":\"svc\",\"traceId\":\"t-1\",\"minTraceDuration\":null,"
            + "\"maxTraceDuration\":9,\"traceState\":\"ERROR\",\"queryOrder\":\"BY_DURATION\","
            + "\"tags\":[{\"key\":\"k\",\"value\":\"v\"}],\"paging\":{\"pageSize\":7}},\"follow\":false}");

        final ArgumentCaptor<TraceQueryCondition> condition = ArgumentCaptor.forClass(TraceQueryCondition.class);
        final ArgumentCaptor<QueryStreamOptions> options = ArgumentCaptor.forClass(QueryStreamOptions.class);
        verify(TRACES).streamTraces(condition.capture(), options.capture());
        assertEquals("svc", condition.getValue().getServiceId());
        assertEquals("t-1", condition.getValue().getTraceId());
        assertEquals(0, condition.getValue().getMinTraceDuration());
        assertEquals(9, condition.getValue().getMaxTraceDuration());
        assertEquals(TraceState.ERROR, condition.getValue().getTraceState());
        assertEquals(QueryOrder.BY_DURATION, condition.getValue().getQueryOrder());
        assertEquals("k=v", condition.getValue().getTags().get(0).toString());
        assertEquals(7, condition.getValue().getPaging().getPageSize());
        assertNull(condition.getValue().getQueryDuration());
        final long timeout = options.getValue().getTimeout().toMillis();
        assertTrue(timeout > 1000 && timeout <= TIMEOUT_SECONDS * 1000, "what is left of the timeout: " + timeout);
        assertEquals(Duration.ofSeconds(1), options.getValue().getProgressInterval());
    }

    @ParameterizedTest
    @ValueSource(strings = {"h1c", "h2c"})
    void aRowArrivesBeforeTheSourceHasTheNextOne(final String protocol) throws Exception {
        final Source source = serve(new Source());
        final Lines lines = open(client(protocol, PORT), Long.MAX_VALUE);

        assertTrue(lines.next().has("header"));
        source.offer(List.of(trace("t-1")));
        assertEquals("t-1", lines.next().getAsJsonObject("trace").get("traceId").getAsString());
        source.offer(List.of(trace("t-2")));
        assertEquals("t-2", lines.next().getAsJsonObject("trace").get("traceId").getAsString());
        source.complete(QueryStreamCompletion.EXHAUSTED);
        assertEquals("EXHAUSTED", lines.next().getAsJsonObject("trailer").get("completion").getAsString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"h1c", "h2c"})
    void aClientThatLeavesEndsAReadThatWaitsForTheSource(final String protocol) throws Exception {
        final Source source = serve(new Source());
        final Lines lines = open(client(protocol, PORT), Long.MAX_VALUE);
        assertTrue(lines.next().has("header"));

        lines.subscription.cancel();

        assertTrue(source.closed.await(TIMEOUT_SECONDS - 1, TimeUnit.SECONDS), "closed before its own timeout");
    }

    @ParameterizedTest
    @ValueSource(strings = {"h1c", "h2c"})
    void aClientThatLeavesBeforeTheHeaderEndsTheWaitForIt(final String protocol) throws Exception {
        final WebClient client = client(protocol, startServer(1));
        final CountDownLatch waiting = new CountDownLatch(1);
        final Source source = serve(new Source() {
            @Override
            public QueryStreamHeader header() throws IOException {
                waiting.countDown();
                next();
                return super.header();
            }
        });
        final HttpResponse response = client.post("/query/stream/traces", REQUEST);
        assertTrue(waiting.await(10, TimeUnit.SECONDS));

        response.abort();

        assertTrue(source.closed.await(TIMEOUT_SECONDS - 1, TimeUnit.SECONDS), "closed before its own timeout");
        assertEquals(HttpStatus.OK, postWhenAPermitIsFree(client).status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"h1c", "h2c"})
    void aClientThatDoesNotReadHoldsTheSourceBack(final String protocol) throws Exception {
        final StreamedTrace large = trace("x".repeat(64 * 1024));
        final AtomicInteger read = new AtomicInteger();
        serve(new Source() {
            @Override
            public List<StreamedTrace> next() {
                return read.incrementAndGet() > 20_000 ? null : List.of(large);
            }
        });
        open(client(protocol, PORT), 1);

        // The buffers of the connection take what they hold, then nothing more is read.
        int before;
        do {
            before = read.get();
            TimeUnit.MILLISECONDS.sleep(300);
        }
        while (read.get() != before);
        assertTrue(before > 0 && before < 2_000, "rows read: " + before);
    }

    @Test
    void aFailureBeforeTheHeaderHasItsOwnStatus() throws Exception {
        serve(new Source(new IOException("broken")));
        assertProblem(post("h1c", REQUEST), 500, "broken");

        serve(new Source(new QueryStreamTimeoutException("too slow", null)));
        assertProblem(post("h1c", REQUEST), 503, "too slow");
    }

    @Test
    void aStorageWithoutTheQueryIsNotImplemented() throws Exception {
        reset(TRACES);
        when(TRACES.streamTraces(any(), any())).thenThrow(new QueryStreamUnsupportedException("only BanyanDB"));
        assertProblem(post("h1c", REQUEST), 501, "only BanyanDB");
    }

    @Test
    void aSourceThatIgnoresTheTimeoutIsNotWaitedFor() throws Exception {
        final CountDownLatch answered = new CountDownLatch(1);
        serve(new Source() {
            @Override
            public QueryStreamHeader header() throws IOException {
                try {
                    answered.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                throw new IOException("late");
            }
        });

        final AggregatedHttpResponse response = post("h2c", REQUEST);
        answered.countDown();

        assertProblem(response, 503, "the stream took longer than the 3 seconds allowed");
    }

    @Test
    void aSourceOfManyShortReadsEndsAtTheTimeout() throws Exception {
        serve(new Source() {
            @Override
            public List<StreamedTrace> next() throws IOException {
                try {
                    TimeUnit.MILLISECONDS.sleep(200);
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                return List.of(trace("t-1"));
            }
        });

        final String[] lines = post("h1c", REQUEST).contentUtf8().split("\n");

        assertTrue(lines.length > 3, "lines: " + lines.length);
        final JsonObject last = JsonParser.parseString(lines[lines.length - 1]).getAsJsonObject();
        assertEquals("the stream took longer than the 3 seconds allowed",
                     last.getAsJsonObject("error").get("detail").getAsString());
    }

    @ParameterizedTest
    @CsvSource({"h1c,false,500", "h2c,false,500", "h1c,true,503", "h2c,true,503"})
    void aFailureAfterTheHeaderIsTheLastLine(final String protocol, final boolean timeout,
                                             final int status) throws Exception {
        final Source source = serve(new Source());
        source.offer(List.of(trace("t-1")));
        source.fail(timeout ? new QueryStreamTimeoutException("too slow", null) : new IOException("broken"));

        final AggregatedHttpResponse response = post(protocol, REQUEST);

        assertEquals(HttpStatus.OK, response.status());
        final String[] lines = response.contentUtf8().split("\n");
        assertEquals(3, lines.length);
        final JsonObject error = JsonParser.parseString(lines[2]).getAsJsonObject().getAsJsonObject("error");
        assertEquals(status, error.get("status").getAsInt());
        assertEquals(timeout ? "too slow" : "broken", error.get("detail").getAsString());
        assertTrue(source.closed.await(10, TimeUnit.SECONDS));
    }

    @Test
    void aStreamThatAClientDoesNotReadEndsAtTheTimeout() throws Exception {
        final StreamedTrace large = trace("x".repeat(64 * 1024));
        final Source source = serve(new Source() {
            @Override
            public List<StreamedTrace> next() {
                return List.of(large);
            }
        });
        open(client("h1c", PORT), 1);

        assertFalse(source.closed.await(TIMEOUT_SECONDS - 1, TimeUnit.SECONDS));
        assertTrue(source.closed.await(3, TimeUnit.SECONDS));
    }

    @Test
    void refusesMoreStreamsThanItMayServe() throws Exception {
        final WebClient client = client("h1c", startServer(2));
        final Source source = serve(new Source());
        final List<Lines> streams = List.of(open(client, Long.MAX_VALUE), open(client, Long.MAX_VALUE));
        for (final Lines lines : streams) {
            assertTrue(lines.next().has("header"));
        }

        assertProblem(post(client, REQUEST), 429, "all 2 streams that may run at once are in use");

        source.complete(QueryStreamCompletion.EXHAUSTED);
        source.complete(QueryStreamCompletion.EXHAUSTED);
        for (final Lines lines : streams) {
            assertTrue(lines.next().has("trailer"));
        }
        assertEquals(HttpStatus.OK, postWhenAPermitIsFree(client).status());
    }

    @Test
    void aStreamCountsUntilItsLastRowIsSent() throws Exception {
        final WebClient client = client("h1c", startServer(1));
        final Source source = serve(new Source());
        source.offer(List.of(trace("x".repeat(32 * 1024 * 1024))));
        source.complete(QueryStreamCompletion.EXHAUSTED);
        final Lines lines = open(client, 1);
        assertTrue(source.closed.await(10, TimeUnit.SECONDS), "OAP is done with the source");
        TimeUnit.MILLISECONDS.sleep(300);

        assertProblem(post(client, REQUEST), 429, "all 1 streams that may run at once are in use");

        lines.subscription.cancel();
        assertEquals(HttpStatus.OK, postWhenAPermitIsFree(client).status());
    }

    /**
     * The server's own timeout does not end such a response: over HTTP/1.1 it closes the connection only behind the write
     * that the client does not take.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aClientThatStopsReadingAndStaysDoesNotKeepItsPlace(final boolean allRowsAreWritten) throws Exception {
        final int port = startServer(1);
        final Source source = serve(new Source());
        final StreamedTrace large = trace("x".repeat(16 * 1024 * 1024));
        source.offer(List.of(large));
        if (allRowsAreWritten) {
            source.complete(QueryStreamCompletion.EXHAUSTED);
        } else {
            source.offer(List.of(large));
        }
        final WebClient client = client("h1c", port);
        final Lines lines = open(client, 1);
        TimeUnit.MILLISECONDS.sleep(500);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, post(client, REQUEST).status());

        assertEquals(HttpStatus.OK, postWhenAPermitIsFree(client).status());
        assertFalse(lines.ended, "the client is still there");
        lines.subscription.cancel();
    }

    @Test
    void aRequestThatWaitedTooLongForItsThreadStartsNoQuery() throws Exception {
        final HttpResponseWriter writer = HttpResponse.streaming();
        final StreamResponse<StreamedTrace> response = new StreamResponse<>(
            writer, "traces", "trace", options -> TRACES.streamTraces(new TraceQueryCondition(), options),
            new QueryStreamOptions(Duration.ofMillis(1), Duration.ofSeconds(1)));
        TimeUnit.MILLISECONDS.sleep(10);

        response.run();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, writer.aggregate().join().status());
        verifyNoInteractions(TRACES);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "[]                                                             | the body is not a JSON object",
        "{}                                                             | condition is required, and is an object",
        "{\"condition\":{\"serviceID\":\"a\"}}                          | unknown field condition.serviceID",
        "{\"condition\":{\"paging\":{\"size\":1}}}                      | unknown field condition.paging.size",
        "{\"condition\":{\"traceState\":\"BAD\"}}                       | the value of condition.traceState is not valid",
        "{\"condition\":{\"maxTraceDuration\":\"x\"}}                   | the value of condition.maxTraceDuration is not valid",
        "{\"condition\":{},\"debug\":true}                              | unknown field debug",
        "{\"condition\":{},\"follow\":\"yes\"}                          | follow is neither true nor false",
        "{\"condition\":{},\"follow\":true}                             | traces cannot be followed",
        "{\"condition\":{}}                                             | condition.traceState is required",
        "{\"condition\":{\"traceState\":\"ALL\"}}                       | condition.queryOrder is required"
    })
    void refusesABadRequest(final String body, final String detail) {
        assertProblem(post("h1c", body), 400, detail);
        verifyNoInteractions(TRACES);
    }

    @ParameterizedTest
    @CsvSource({"serviceInstanceId,bad", "serviceInstanceId,c3Zj.1_*", "endpointId,bad", "endpointId,c3Zj.1_*"})
    void refusesAnIdTheStorageCannotRead(final String field, final String id) {
        final AggregatedHttpResponse response = post("h1c", REQUEST.replaceFirst(
            "\\{\"condition\":\\{", "{\"condition\":{\"" + field + "\":\"" + id + "\","));

        assertEquals(400, response.status().code());
        assertTrue(response.contentUtf8().contains("condition." + field + " is not the ID of"), response.contentUtf8());
        verifyNoInteractions(TRACES);
    }

    @Test
    void refusesABodyThatIsNotJson() {
        for (final String body : List.of("", "{", REQUEST + "{}")) {
            assertEquals(400, post("h1c", body).status().code(), body);
        }
        verifyNoInteractions(TRACES);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "\"pageSize\":10      | \"pageSize\":0        | condition.paging is required, with a pageSize greater than 0",
        "\"pageSize\":10      | \"pageSize\":1.5      | the value of condition.paging.pageSize is not valid",
        "\"pageSize\":10      | \"pageSize\":\"10\"     | the value of condition.paging.pageSize is not valid",
        "\"pageNum\":1        | \"pageNum\":-1        | condition.paging.pageNum starts at 1",
        "\"pageNum\":1        | \"pageNum\":214748366 | condition.paging is past the last row a query can reach",
        "2026-12-23 0800      | 1969-12-30 0000       | condition.queryDuration has to start after 1970-01-01",
        "2026-12-23 0815      | 2026-12-23 0700       | condition.queryDuration ends before it starts",
        "2026-12-23 0815      | 2026-12-23 0759       | condition.queryDuration ends before it starts",
        "2026-12-23 0815      | yesterday             | condition.queryDuration is not valid",
        "\"step\":\"MINUTE\"  | \"step\":null         | condition.queryDuration needs start, end and step",
        "\"paging\":          | \"tags\":[null],\"paging\":            | condition.tags needs a key in each tag",
        "\"paging\":          | \"tags\":[{\"value\":\"v\"}],\"paging\": | condition.tags needs a key in each tag"
    })
    void refusesAConditionWithABadValue(final String valid, final String invalid, final String detail) {
        assertTrue(REQUEST.contains(valid));
        final AggregatedHttpResponse response = post("h1c", REQUEST.replace(valid, invalid));
        assertEquals(400, response.status().code());
        assertTrue(response.contentUtf8().contains(detail), response.contentUtf8());
        verifyNoInteractions(TRACES);
    }

    @Test
    void refusesAConditionWithNeitherADurationNorATraceId() {
        assertProblem(
            post("h1c", "{\"condition\":{\"traceState\":\"ALL\",\"queryOrder\":\"BY_START_TIME\",\"paging\":{\"pageSize\":1}}}"),
            400, "condition needs either queryDuration or traceId");
    }

    private static void assertProblem(final AggregatedHttpResponse response, final int status, final String detail) {
        assertEquals(status, response.status().code(), response.contentUtf8());
        assertEquals("application/problem+json", response.headers().get("content-type"));
        final JsonObject problem = JsonParser.parseString(response.contentUtf8()).getAsJsonObject();
        assertEquals("about:blank", problem.get("type").getAsString());
        assertEquals(HttpStatus.valueOf(status).reasonPhrase(), problem.get("title").getAsString());
        assertEquals(status, problem.get("status").getAsInt());
        assertEquals(detail, problem.get("detail").getAsString());
    }

    private static Source serve(final Source source) throws IOException {
        reset(TRACES);
        when(TRACES.streamTraces(any(), any())).thenReturn(source);
        return source;
    }

    private static AggregatedHttpResponse post(final String protocol, final String body) {
        return post(client(protocol, PORT), body);
    }

    private static AggregatedHttpResponse post(final WebClient client, final String body) {
        return client.post("/query/stream/traces", body).aggregate().join();
    }

    /**
     * The permit of a stream is given back right after its end, which the client may see first.
     */
    private static AggregatedHttpResponse postWhenAPermitIsFree(final WebClient client) throws Exception {
        AggregatedHttpResponse response = null;
        for (int i = 0; i < 600 && (response == null || response.status().equals(HttpStatus.TOO_MANY_REQUESTS)); i++) {
            TimeUnit.MILLISECONDS.sleep(20);
            serve(new Source()).complete(QueryStreamCompletion.EXHAUSTED);
            response = post(client, REQUEST);
        }
        return response;
    }

    private static WebClient client(final String protocol, final int port) {
        return WebClient.builder(protocol + "://127.0.0.1:" + port)
                        .factory(CLIENTS)
                        .maxResponseLength(0)
                        .responseTimeout(Duration.ofSeconds(30))
                        .build();
    }

    /**
     * @param demand how much of the body the client asks for
     */
    private static Lines open(final WebClient client, final long demand) {
        final HttpResponse response = client.post("/query/stream/traces", REQUEST);
        final SplitHttpResponse split = response.split();
        assertEquals(HttpStatus.OK, split.headers().join().status());
        final Lines lines = new Lines(demand);
        split.body().subscribe(lines);
        return lines;
    }

    private static StreamedTrace trace(final String traceId) {
        final Span span = new Span();
        span.setTraceId(traceId);
        span.setSegmentId("s-1");
        span.setParentSpanId(-1);
        span.setStartTime(5);
        span.setEndTime(6);
        span.setEndpointName("/\u00fc\n");
        span.setError(true);
        span.setRoot(true);
        span.setSegmentSpanId("s-1S0");
        span.getTags().add(new KeyValue("k", "v"));
        return new StreamedTrace(traceId, List.of(span));
    }

    /**
     * The lines of a response as they arrive.
     */
    private static class Lines implements Subscriber<HttpData> {
        private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        private final StringBuilder unfinished = new StringBuilder();
        private final long demand;
        private volatile Subscription subscription;
        private volatile boolean ended;

        private Lines(final long demand) {
            this.demand = demand;
        }

        JsonObject next() throws InterruptedException {
            final String line = lines.poll(10, TimeUnit.SECONDS);
            assertNotNull(line, "no line within 10 seconds");
            return JsonParser.parseString(line).getAsJsonObject();
        }

        @Override
        public void onSubscribe(final Subscription s) {
            subscription = s;
            s.request(demand);
        }

        @Override
        public void onNext(final HttpData data) {
            unfinished.append(data.toStringUtf8());
            for (int end = unfinished.indexOf("\n"); end >= 0; end = unfinished.indexOf("\n")) {
                lines.add(unfinished.substring(0, end));
                unfinished.delete(0, end + 1);
            }
        }

        @Override
        public void onError(final Throwable t) {
            ended = true;
        }

        @Override
        public void onComplete() {
            ended = true;
        }
    }

    /**
     * A source that returns what the test offers, waits when there is nothing, and fails a waiting read when closed.
     */
    private static class Source implements QueryStream<StreamedTrace> {
        private final BlockingQueue<Object> events = new LinkedBlockingQueue<>();
        private final CountDownLatch closed = new CountDownLatch(1);
        private final IOException refusal;
        private QueryStreamCompletion completion;

        private Source() {
            this(null);
        }

        private Source(final IOException refusal) {
            this.refusal = refusal;
        }

        void offer(final List<StreamedTrace> rows) {
            events.add(rows);
        }

        void complete(final QueryStreamCompletion reason) {
            events.add(reason);
        }

        void fail(final IOException e) {
            events.add(e);
        }

        @Override
        public QueryStreamHeader header() throws IOException {
            if (refusal != null) {
                throw refusal;
            }
            return QueryStreamHeader.builder().incremental(true).limit(10L).idsMayRepeat(true)
                                    .retrievedTimeRange(new RetrievedTimeRange(1, 2))
                                    .progressInterval(Duration.ofSeconds(1)).build();
        }

        @Override
        @SuppressWarnings("unchecked")
        public List<StreamedTrace> next() throws IOException {
            final Object event;
            try {
                event = events.take();
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            if (event instanceof IOException) {
                throw (IOException) event;
            }
            if (event instanceof QueryStreamCompletion) {
                completion = (QueryStreamCompletion) event;
                return null;
            }
            return (List<StreamedTrace>) event;
        }

        @Override
        public QueryStreamCompletion completion() {
            return completion;
        }

        @Override
        public void close() {
            closed.countDown();
            events.add(new IOException("closed"));
        }
    }
}
