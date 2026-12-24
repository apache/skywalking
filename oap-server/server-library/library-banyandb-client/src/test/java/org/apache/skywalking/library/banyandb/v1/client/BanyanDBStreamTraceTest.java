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

package org.apache.skywalking.library.banyandb.v1.client;

import io.grpc.Status;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.apache.skywalking.banyandb.bydbql.v1.BanyandbBydbql;
import org.apache.skywalking.banyandb.bydbql.v1.BanyandbBydbql.StreamQueryResponse;
import org.apache.skywalking.banyandb.bydbql.v1.BanyandbBydbql.StreamQueryResultType;
import org.apache.skywalking.banyandb.bydbql.v1.BydbQLServiceGrpc;
import org.apache.skywalking.banyandb.measure.v1.BanyandbMeasure;
import org.apache.skywalking.banyandb.model.v1.BanyandbModel;
import org.apache.skywalking.banyandb.model.v1.BanyandbModel.StreamCompletion;
import org.apache.skywalking.banyandb.model.v1.BanyandbModel.StreamResultSemantics;
import org.apache.skywalking.banyandb.trace.v1.BanyandbTrace;
import org.apache.skywalking.library.banyandb.v1.client.grpc.exception.BanyanDBException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
public class BanyanDBStreamTraceTest extends AbstractBanyanDBClientTest {
    private static final String QL = "SELECT () FROM TRACE t IN g TIME BETWEEN ? AND ?";

    private final CountDownLatch cancelledOnServer = new CountDownLatch(1);
    private BanyandbBydbql.StreamQueryRequest lastRequest;
    // What the fake service does with the next call.
    private Consumer<StreamObserver<StreamQueryResponse>> script;

    @BeforeEach
    public void setUp() throws IOException {
        super.setUp(bindService(new BydbQLServiceGrpc.BydbQLServiceImplBase() {
            @Override
            public void streamQuery(final BanyandbBydbql.StreamQueryRequest request,
                                    final StreamObserver<StreamQueryResponse> observer) {
                lastRequest = request;
                ((ServerCallStreamObserver<StreamQueryResponse>) observer)
                    .setOnCancelHandler(cancelledOnServer::countDown);
                script.accept(observer);
            }
        }));
    }

    @AfterEach
    public void tearDown() {
        if (this.channel != null) {
            this.channel.shutdownNow();
        }
    }

    @Test
    public void readsRowsInOrderAndReportsWhyTheResultIsComplete() throws Exception {
        script = send(header(), traces("a", "b"), progress(), traces("c"),
                      trailer(StreamCompletion.STREAM_COMPLETION_LIMIT_REACHED, 3));

        try (BydbQLStream<BanyandbTrace.Trace> stream = open()) {
            assertEquals(3, stream.header().getEffectiveLimit());
            assertEquals(List.of("a", "b"), ids(stream.next()));
            assertEquals(List.of(), ids(stream.next()));
            assertEquals(List.of("c"), ids(stream.next()));
            assertThrows(IllegalStateException.class, stream::completion);
            assertNull(stream.next());
            assertNull(stream.next());
            assertEquals(StreamCompletion.STREAM_COMPLETION_LIMIT_REACHED, stream.completion());
        }
        assertEquals(QL, lastRequest.getQuery().getQuery());
        assertEquals(2, lastRequest.getQuery().getParamsCount());
        assertEquals(2000, lastRequest.getOptions().getProgressIntervalMs());
    }

    @Test
    public void reportsAStatementThatTheServerRefusesOnTheFirstRead() throws Exception {
        script = observer -> observer.onError(Status.INVALID_ARGUMENT.asRuntimeException());

        try (BydbQLStream<BanyandbTrace.Trace> stream = open()) {
            assertEquals(
                Status.Code.INVALID_ARGUMENT, assertThrows(BanyanDBException.class, stream::header).getStatus());
        }
    }

    @Test
    public void failsWhenTheStreamEndsWithoutATrailer() throws Exception {
        script = send(header(), traces("a"));

        assertRowsThenFailure(Status.Code.INTERNAL);
    }

    @Test
    public void failsWhenTheServerFailsAfterRows() throws Exception {
        script = observer -> {
            observer.onNext(header());
            observer.onNext(traces("a"));
            observer.onError(Status.UNAVAILABLE.asRuntimeException());
        };

        assertRowsThenFailure(Status.Code.UNAVAILABLE);
    }

    @Test
    public void failsWhenTheServerFailsAfterTheTrailer() throws Exception {
        script = observer -> {
            observer.onNext(header());
            observer.onNext(traces("a"));
            observer.onNext(trailer(StreamCompletion.STREAM_COMPLETION_EXHAUSTED, 1));
            observer.onError(Status.INTERNAL.asRuntimeException());
        };

        assertRowsThenFailure(Status.Code.INTERNAL);
    }

    @Test
    public void failsWhenRowsFollowTheTrailer() throws Exception {
        script = send(
            header(), traces("a"), trailer(StreamCompletion.STREAM_COMPLETION_EXHAUSTED, 1), traces("b"));

        assertRowsThenFailure(Status.Code.INTERNAL);
    }

    @Test
    public void failsWhenTheServerSentMoreRowsThanArrived() throws Exception {
        script = send(header(), traces("a"), trailer(StreamCompletion.STREAM_COMPLETION_EXHAUSTED, 2));

        assertRowsThenFailure(Status.Code.INTERNAL);
    }

    @Test
    public void failsOnACompletionItDoesNotKnow() throws Exception {
        script = send(header(), traces("a"), StreamQueryResponse.newBuilder().setTrailer(
            BanyandbModel.StreamTrailer.newBuilder()
                                       .setCompletionValue(99)
                                       .setStats(BanyandbModel.StreamStats.newBuilder().setRows(1))).build());

        assertRowsThenFailure(Status.Code.INTERNAL);
    }

    @Test
    public void failsOnRowsOfAnotherModel() throws Exception {
        script = send(header(), traces("a"), StreamQueryResponse.newBuilder().setMeasureChunk(
            BanyandbMeasure.DataPointChunk.getDefaultInstance()).build());

        assertRowsThenFailure(Status.Code.INTERNAL);
    }

    @Test
    public void refusesAHeaderItCannotInterpret() throws Exception {
        final BanyandbModel.StreamHeader valid = header().getHeader().getHeader();
        final StreamQueryResultType trace = StreamQueryResultType.STREAM_QUERY_RESULT_TYPE_TRACE;
        for (final StreamQueryResponse first : List.of(
            traces("a"),
            header(StreamQueryResultType.STREAM_QUERY_RESULT_TYPE_MEASURE, valid),
            header(trace, valid.toBuilder().setResultSemanticsValue(99).build()),
            header(trace, valid.toBuilder().clearResultSemantics().build()),
            header(trace, valid.toBuilder()
                               .setShortCircuit(true)
                               .putGroupStatuses("g", BanyandbModel.Status.STATUS_NOT_FOUND)
                               .build())
        )) {
            script = send(first, trailer(StreamCompletion.STREAM_COMPLETION_EXHAUSTED, 0));
            try (BydbQLStream<BanyandbTrace.Trace> stream = open()) {
                assertEquals(
                    Status.Code.INTERNAL, assertThrows(BanyanDBException.class, stream::header).getStatus());
            }
        }
    }

    @Test
    public void aShortCircuitWhoseGroupsAreFineIsAnEmptyResult() throws Exception {
        script = send(
            header(StreamQueryResultType.STREAM_QUERY_RESULT_TYPE_TRACE,
                   header().getHeader().getHeader().toBuilder()
                           .setShortCircuit(true)
                           .putGroupStatuses("g", BanyandbModel.Status.STATUS_SUCCEED)
                           .build()),
            trailer(StreamCompletion.STREAM_COMPLETION_SHORT_CIRCUITED, 0));

        try (BydbQLStream<BanyandbTrace.Trace> stream = open()) {
            stream.header();
            assertNull(stream.next());
            assertEquals(StreamCompletion.STREAM_COMPLETION_SHORT_CIRCUITED, stream.completion());
        }
    }

    @Test
    public void closeFromAnotherThreadEndsAWaitingReadAndTheScan() throws Exception {
        script = observer -> observer.onNext(header());

        final BydbQLStream<BanyandbTrace.Trace> stream = open();
        stream.header();
        final CountDownLatch reading = new CountDownLatch(1);
        final CompletableFuture<List<BanyandbTrace.Trace>> read = CompletableFuture.supplyAsync(() -> {
            reading.countDown();
            try {
                return stream.next();
            } catch (BanyanDBException e) {
                throw new IllegalStateException(e);
            }
        });
        assertTrue(reading.await(10, TimeUnit.SECONDS));
        // Let the reader get from the latch into the read. A close that comes before the read ends it as well.
        TimeUnit.MILLISECONDS.sleep(100);
        stream.close();

        final Throwable failure =
            assertThrows(ExecutionException.class, () -> read.get(10, TimeUnit.SECONDS)).getCause().getCause();
        assertEquals(Status.Code.CANCELLED, assertInstanceOf(BanyanDBException.class, failure).getStatus());
        assertTrue(cancelledOnServer.await(10, TimeUnit.SECONDS));
    }

    @Test
    public void endsAtItsOwnTimeoutAndNotAtTheClientsDeadline() throws Exception {
        script = observer -> observer.onNext(header());

        try (BydbQLStream<BanyandbTrace.Trace> stream =
                 client.streamTrace(Duration.ofMillis(300), Duration.ZERO, QL)) {
            stream.header();
            assertEquals(
                Status.Code.DEADLINE_EXCEEDED, assertThrows(BanyanDBException.class, stream::next).getStatus());
        }
    }

    private void assertRowsThenFailure(final Status.Code code) throws BanyanDBException {
        try (BydbQLStream<BanyandbTrace.Trace> stream = open()) {
            stream.header();
            assertEquals(List.of("a"), ids(stream.next()));
            assertEquals(code, assertThrows(BanyanDBException.class, stream::next).getStatus());
            assertThrows(IllegalStateException.class, stream::completion);
        }
    }

    private BydbQLStream<BanyandbTrace.Trace> open() throws BanyanDBException {
        return client.streamTrace(Duration.ofSeconds(20), Duration.ofSeconds(2), QL,
                                  Value.timestampTagValue(1000L), Value.timestampTagValue(2000L));
    }

    private static Consumer<StreamObserver<StreamQueryResponse>> send(final StreamQueryResponse... events) {
        return observer -> {
            for (final StreamQueryResponse event : events) {
                observer.onNext(event);
            }
            observer.onCompleted();
        };
    }

    private static StreamQueryResponse header() {
        return header(
            StreamQueryResultType.STREAM_QUERY_RESULT_TYPE_TRACE,
            BanyandbModel.StreamHeader
                .newBuilder()
                .setResultSemantics(StreamResultSemantics.STREAM_RESULT_SEMANTICS_QUERY_EQUIVALENT)
                .setEffectiveLimit(3)
                .build());
    }

    private static StreamQueryResponse header(final StreamQueryResultType type,
                                              final BanyandbModel.StreamHeader header) {
        return StreamQueryResponse.newBuilder().setHeader(
            BanyandbBydbql.StreamQueryHeader.newBuilder().setResultType(type).setHeader(header)).build();
    }

    private static StreamQueryResponse traces(final String... ids) {
        final List<BanyandbTrace.Trace> traces = new ArrayList<>();
        for (final String id : ids) {
            traces.add(BanyandbTrace.Trace.newBuilder().setTraceId(id).build());
        }
        return StreamQueryResponse.newBuilder().setTraceChunk(
            BanyandbTrace.TraceChunk.newBuilder().addAllTraces(traces)).build();
    }

    private static StreamQueryResponse progress() {
        return StreamQueryResponse.newBuilder().setProgress(BanyandbModel.StreamProgress.getDefaultInstance()).build();
    }

    private static StreamQueryResponse trailer(final StreamCompletion completion, final int rows) {
        return StreamQueryResponse.newBuilder().setTrailer(
            BanyandbModel.StreamTrailer.newBuilder()
                                       .setCompletion(completion)
                                       .setStats(BanyandbModel.StreamStats.newBuilder().setRows(rows))).build();
    }

    private static List<String> ids(final List<BanyandbTrace.Trace> traces) {
        return traces.stream().map(BanyandbTrace.Trace::getTraceId).collect(Collectors.toList());
    }
}
