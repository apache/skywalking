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

package org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base;

import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.server.Server;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.skywalking.library.elasticsearch.ElasticSearch;
import org.apache.skywalking.library.elasticsearch.bulk.BulkProcessor;
import org.apache.skywalking.oap.server.library.client.elasticsearch.ElasticSearchClient;
import org.apache.skywalking.oap.server.library.client.elasticsearch.IndexRequestWrapper;
import org.apache.skywalking.oap.server.library.client.elasticsearch.UpdateRequestWrapper;
import org.apache.skywalking.oap.server.library.client.request.PrepareRequest;
import org.apache.skywalking.oap.server.telemetry.api.HistogramMetrics;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The first bulk fails as a whole. The requests after it are still sent, and the failure is reported for its own.
 */
@Timeout(60)
class BatchProcessEsDAOTest {
    private static final Pattern ID =
        Pattern.compile("^\\{\"(?:index|update)\":.*\"_id\":\"(\\d+)\"", Pattern.MULTILINE);
    private static final String INDEX = "test-index";
    private static final int BULK_ACTIONS = 5_000;

    private static final Queue<Integer> SENT = new ConcurrentLinkedQueue<>();
    private static Server SERVER;
    private static ElasticSearch ES;

    private BatchProcessEsDAO dao;

    @BeforeAll
    static void startServer() {
        SERVER = Server.builder()
                       .http(0)
                       .service("/", (ctx, req) -> HttpResponse.of(
                           HttpStatus.OK, MediaType.JSON,
                           "{\"version\":{\"number\":\"8.11.0\"},\"tagline\":\"You Know, for Search\"}"))
                       .service("/_cluster/health", (ctx, req) -> HttpResponse.of(HttpStatus.OK))
                       .service("/_bulk", (ctx, req) -> HttpResponse.of(
                           req.aggregate().thenApply(body -> answer(body.contentUtf8()))))
                       .build();
        SERVER.start().join();
        // The first request of a JVM is slow. Spend it here, not in the time limit to find a healthy endpoint.
        WebClient.of("http://127.0.0.1:" + SERVER.activeLocalPort()).get("/_cluster/health").aggregate().join();
        ES = ElasticSearch.builder().endpoints("127.0.0.1:" + SERVER.activeLocalPort()).build();
        ES.connect().join();
    }

    @AfterAll
    static void stopServer() {
        ES.close();
        SERVER.stop().join();
    }

    @BeforeEach
    void createDAO() {
        SENT.clear();
        final ElasticSearchClient client = mock(ElasticSearchClient.class);
        when(client.createBulkProcessor(anyInt(), anyInt(), anyInt(), anyInt())).thenAnswer(
            call -> BulkProcessor.builder()
                                 .bulkActions(call.getArgument(0))
                                 .flushInterval(Duration.ofSeconds(call.<Integer>getArgument(1)))
                                 .concurrentRequests(call.getArgument(2))
                                 .batchOfBytes(call.getArgument(3))
                                 .bulkMetrics(mock(HistogramMetrics.class, CALLS_REAL_METHODS))
                                 .build(new AtomicReference<>(ES)));
        dao = new BatchProcessEsDAO(client, BULK_ACTIONS, 5, 2, 10 * 1024 * 1024);
        // Without the periodical flush, a bulk is sent only when it is full.
        dao.flush(Collections.emptyList());
        BatchProcessEsDAOITExt.close(dao);
    }

    @Test
    void flushSendsTheRequestsAfterAFailedBulk() {
        final Queue<Integer> inserted = new ConcurrentLinkedQueue<>();
        final Queue<Integer> updateFailed = new ConcurrentLinkedQueue<>();
        final List<PrepareRequest> requests = new ArrayList<>();
        for (int id = 0; id < 20_000; id++) {
            requests.add(id % 2 == 0 ? insert(id, inserted) : update(id, updateFailed));
        }

        final CompletableFuture<Void> flush = dao.flush(requests);

        assertThrows(ExecutionException.class, () -> flush.get(10, TimeUnit.SECONDS));
        assertEquals(ids(0, 20_000, 1), sorted(SENT));
        assertEquals(ids(BULK_ACTIONS, 20_000, 2), sorted(inserted));
        assertEquals(ids(1, BULK_ACTIONS, 2), sorted(updateFailed));
    }

    @Test
    void insertAcceptsTheRecordsAfterAFailedBulk() {
        for (int id = 0; id < 2 * BULK_ACTIONS; id++) {
            dao.insert(insert(id, new ConcurrentLinkedQueue<>()));
        }

        assertEquals(ids(0, 2 * BULK_ACTIONS, 1), sorted(SENT));
    }

    private static HttpResponse answer(final String body) {
        final boolean first = SENT.isEmpty();
        final Matcher matcher = ID.matcher(body);
        while (matcher.find()) {
            SENT.add(Integer.valueOf(matcher.group(1)));
        }
        return first
            ? HttpResponse.of(HttpStatus.SERVICE_UNAVAILABLE)
            : HttpResponse.of(HttpStatus.OK, MediaType.JSON, "{\"errors\":false,\"items\":[]}");
    }

    private static IndexRequestWrapper insert(final int id, final Queue<Integer> completed) {
        return new IndexRequestWrapper(INDEX, "_doc", String.valueOf(id), Map.of("value", id)) {
            @Override
            public void onInsertCompleted() {
                completed.add(id);
            }
        };
    }

    private static UpdateRequestWrapper update(final int id, final Queue<Integer> failed) {
        return new UpdateRequestWrapper(INDEX, "_doc", String.valueOf(id), Map.of("value", id)) {
            @Override
            public void onUpdateFailure() {
                failed.add(id);
            }
        };
    }

    private static List<Integer> ids(final int from, final int to, final int step) {
        return IntStream.iterate(from, id -> id < to, id -> id + step).boxed().collect(Collectors.toList());
    }

    private static List<Integer> sorted(final Queue<Integer> ids) {
        return ids.stream().sorted().collect(Collectors.toList());
    }
}
