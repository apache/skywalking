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
 */

package org.apache.skywalking.library.elasticsearch.bulk;

import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.ClosedSessionException;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpResponseWriter;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.ResponseHeaders;
import com.linecorp.armeria.server.Server;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.apache.skywalking.library.elasticsearch.ElasticSearch;
import org.apache.skywalking.library.elasticsearch.requests.IndexRequest;
import org.apache.skywalking.library.elasticsearch.requests.factory.v7plus.codec.V78Codec;
import org.apache.skywalking.oap.server.telemetry.api.HistogramMetrics;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A failed bulk fails the requests it carries and nothing else: {@link BulkProcessor#add} keeps accepting requests, and
 * the following bulks are sent. The server answers each bulk by the ids of its documents.
 */
@Timeout(60)
class BulkProcessorFailureTest {
    private static final Pattern ID = Pattern.compile("^\\{\"index\":.*\"_id\":\"(\\d+)\"", Pattern.MULTILINE);
    private static final int BULK_ACTIONS = 10;
    private static final int NO_SPLIT = 10 * 1024 * 1024;

    private static final List<List<Integer>> BULKS = new CopyOnWriteArrayList<>();
    private static Server SERVER;
    private static ElasticSearch ES;
    private static volatile Function<List<Integer>, HttpResponse> ON_BULK;

    private BulkProcessor processor;

    private enum Answer {
        OK, UNAVAILABLE, ALL_REJECTED, ODD_REJECTED, DISCONNECTED, NEVER;

        boolean fails(final int id) {
            return this != OK && (this != ODD_REJECTED || id % 2 == 1);
        }

        /** Elasticsearch answered the bulk with HTTP 200, whatever it did to the items. */
        boolean isHttpOk() {
            return this == OK || this == ALL_REJECTED || this == ODD_REJECTED;
        }
    }

    @BeforeAll
    static void startServer() {
        SERVER = Server.builder()
                       .http(0)
                       .requestTimeout(Duration.ZERO)
                       .service("/", (ctx, req) -> HttpResponse.of(
                           HttpStatus.OK, MediaType.JSON,
                           "{\"version\":{\"number\":\"8.11.0\"},\"tagline\":\"You Know, for Search\"}"))
                       .service("/_cluster/health", (ctx, req) -> HttpResponse.of(HttpStatus.OK))
                       .service("/_bulk", (ctx, req) -> HttpResponse.of(req.aggregate().thenApply(body -> {
                           final List<Integer> ids = new ArrayList<>();
                           final Matcher matcher = ID.matcher(body.contentUtf8());
                           while (matcher.find()) {
                               ids.add(Integer.valueOf(matcher.group(1)));
                           }
                           BULKS.add(ids);
                           return ON_BULK.apply(ids);
                       })))
                       .build();
        SERVER.start().join();
        // The first request of a JVM is slow. Spend it here, not in the time limit to find a healthy endpoint.
        WebClient.of("http://127.0.0.1:" + SERVER.activeLocalPort()).get("/_cluster/health").aggregate().join();
        ES = ElasticSearch.builder()
                          .endpoints("127.0.0.1:" + SERVER.activeLocalPort())
                          .responseTimeout(3000)
                          .build();
        ES.connect().join();
    }

    @AfterAll
    static void stopServer() {
        ES.close();
        SERVER.stop().join();
    }

    @AfterEach
    void close() {
        BulkProcessorITExt.close(processor);
        BULKS.clear();
    }

    static Stream<Arguments> answers() {
        return Stream.of(
            Arguments.of("healthy", List.of(Answer.OK, Answer.OK, Answer.OK, Answer.OK)),
            Arguments.of("first", List.of(Answer.UNAVAILABLE, Answer.OK, Answer.OK, Answer.OK)),
            Arguments.of("middle", List.of(Answer.OK, Answer.UNAVAILABLE, Answer.OK, Answer.OK)),
            Arguments.of("partial last", List.of(Answer.OK, Answer.OK, Answer.OK, Answer.UNAVAILABLE)),
            Arguments.of("recovery", List.of(Answer.UNAVAILABLE, Answer.UNAVAILABLE, Answer.OK, Answer.OK)),
            Arguments.of("items rejected", List.of(Answer.ALL_REJECTED, Answer.ODD_REJECTED, Answer.OK, Answer.OK)),
            Arguments.of("disconnected", List.of(Answer.DISCONNECTED, Answer.OK, Answer.OK, Answer.OK)),
            Arguments.of("timeout", List.of(Answer.NEVER, Answer.OK, Answer.OK, Answer.OK))
        );
    }

    /**
     * 3 full bulks and a partial one. The only permit is taken again after each bulk, so a failure must return it.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("answers")
    void failsOnlyTheRequestsOfTheFailedBulk(final String name, final List<Answer> answers) throws Exception {
        start(1, NO_SPLIT, ids -> answer(answers.get(ids.get(0) / BULK_ACTIONS), ids));
        stopPeriodicalFlush();

        final List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (int id = 0; id < 35; id++) {
            futures.add(processor.add(request(id)));
            // A full bulk is sent by the request that fills it, and not earlier.
            assertEquals((id + 1) / BULK_ACTIONS, BULKS.size());
        }
        // The caller of an explicit flush is still told that the bulk failed.
        if (answers.get(3).isHttpOk()) {
            processor.flush();
        } else {
            assertThrows(CompletionException.class, processor::flush);
        }

        assertEquals(List.of(ids(0, 10), ids(10, 20), ids(20, 30), ids(30, 35)), BULKS);
        for (int id = 0; id < futures.size(); id++) {
            assertOutcome(answers.get(id / BULK_ACTIONS).fails(id), futures.get(id), id);
        }
    }

    @Test
    void failsOnlyTheRequestsOfTheFailedChunk() throws Exception {
        final int bytesOfRequest = V78Codec.INSTANCE.encode(request(0)).length + 1;
        start(1, bytesOfRequest * 5, ids -> answer(ids.contains(0) ? Answer.UNAVAILABLE : Answer.OK, ids));
        stopPeriodicalFlush();

        final List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (int id = 0; id < BULK_ACTIONS; id++) {
            futures.add(processor.add(request(id)));
        }

        for (int id = 0; id < futures.size(); id++) {
            assertOutcome(id < 5, futures.get(id), id);
        }
        // The chunks of a bulk are sent at the same time, in no order.
        assertEquals(2, BULKS.size());
        assertTrue(BULKS.containsAll(List.of(ids(0, 5), ids(5, 10))), BULKS.toString());
    }

    @Test
    void waitsForTheAnswerOfABulkThatFails() throws Exception {
        final CompletableFuture<HttpResponse> held = new CompletableFuture<>();
        start(1, NO_SPLIT, ids -> HttpResponse.of(held));
        stopPeriodicalFlush();
        for (int id = 0; id < BULK_ACTIONS - 1; id++) {
            processor.add(request(id));
        }

        final CompletableFuture<CompletableFuture<Void>> add =
            CompletableFuture.supplyAsync(() -> processor.add(request(BULK_ACTIONS - 1)));
        await().until(() -> BULKS.size() == 1);
        assertFalse(add.isDone());

        held.complete(HttpResponse.of(HttpStatus.SERVICE_UNAVAILABLE));
        assertOutcome(true, add.get(10, TimeUnit.SECONDS), BULK_ACTIONS - 1);
    }

    /**
     * Every third document fails the bulk that starts with it. The requests left at the end are only sent by the
     * periodical flush.
     */
    @Test
    void sendsEveryRequestOnceWithConcurrentProducersAndThePeriodicalFlush() throws Exception {
        final int producers = 8;
        final int requestsOfProducer = 501;
        final Function<List<Integer>, Answer> script = ids -> ids.get(0) % 3 == 0 ? Answer.UNAVAILABLE : Answer.OK;
        start(2, NO_SPLIT, ids -> answer(script.apply(ids), ids));

        final Map<Integer, CompletableFuture<Void>> futures = new ConcurrentHashMap<>();
        final ExecutorService executor = Executors.newFixedThreadPool(producers);
        try {
            final List<CompletableFuture<Void>> runs = IntStream.range(0, producers).mapToObj(
                producer -> CompletableFuture.runAsync(() -> {
                    for (int i = 0; i < requestsOfProducer; i++) {
                        final int id = producer * requestsOfProducer + i;
                        futures.put(id, processor.add(request(id)));
                    }
                }, executor)).collect(Collectors.toList());
            for (final CompletableFuture<Void> run : runs) {
                assertDoesNotThrow(() -> run.get(30, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdownNow();
        }

        await().until(() -> futures.values().stream().allMatch(CompletableFuture::isDone));
        assertEquals(
            ids(0, producers * requestsOfProducer),
            BULKS.stream().flatMap(List::stream).sorted().collect(Collectors.toList()));
        for (final List<Integer> ids : BULKS) {
            for (final int id : ids) {
                assertOutcome(script.apply(ids).fails(id), futures.get(id), id);
            }
        }
    }

    private void start(final int concurrentRequests,
                       final int batchOfBytes,
                       final Function<List<Integer>, HttpResponse> answers) {
        ON_BULK = answers;
        processor = BulkProcessor.builder()
                                 .bulkActions(BULK_ACTIONS)
                                 .batchOfBytes(batchOfBytes)
                                 .flushInterval(Duration.ofSeconds(1))
                                 .concurrentRequests(concurrentRequests)
                                 .bulkMetrics(new NoopHistogram())
                                 .build(new AtomicReference<>(ES));
    }

    /** Leaves the bulks to {@code add} and {@code flush}, so their content is known. */
    private void stopPeriodicalFlush() {
        BulkProcessorITExt.close(processor);
    }

    private static HttpResponse answer(final Answer answer, final List<Integer> ids) {
        if (answer == Answer.NEVER) {
            return HttpResponse.streaming();
        }
        if (answer == Answer.DISCONNECTED) {
            final HttpResponseWriter response = HttpResponse.streaming();
            response.write(ResponseHeaders.of(HttpStatus.OK));
            response.close(ClosedSessionException.get());
            return response;
        }
        if (answer == Answer.UNAVAILABLE) {
            return HttpResponse.of(HttpStatus.SERVICE_UNAVAILABLE);
        }
        final String items = ids.stream().map(
            id -> answer.fails(id)
                ? "{\"index\":{\"status\":429,\"error\":{\"type\":\"es_rejected_execution_exception\"}}}"
                : "{\"index\":{\"status\":201}}"
        ).collect(Collectors.joining(","));
        return HttpResponse.of(
            HttpStatus.OK, MediaType.JSON,
            "{\"errors\":" + ids.stream().anyMatch(answer::fails) + ",\"items\":[" + items + "]}");
    }

    private static void assertOutcome(final boolean fails, final CompletableFuture<Void> future, final int id) {
        if (fails) {
            assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS), "request " + id);
        } else {
            assertDoesNotThrow(() -> future.get(10, TimeUnit.SECONDS), "request " + id);
        }
    }

    private static IndexRequest request(final int id) {
        return IndexRequest.builder()
                           .index("test-index")
                           .type("_doc")
                           .id(String.valueOf(id))
                           .doc(Collections.singletonMap("key", "value"))
                           .build();
    }

    private static List<Integer> ids(final int from, final int to) {
        return IntStream.range(from, to).boxed().collect(Collectors.toList());
    }

    private static class NoopHistogram extends HistogramMetrics {
        @Override
        public void observe(final double value) {
        }
    }
}
