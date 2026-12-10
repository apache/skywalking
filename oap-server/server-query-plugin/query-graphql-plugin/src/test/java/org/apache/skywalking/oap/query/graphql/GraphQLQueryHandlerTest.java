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

package org.apache.skywalking.oap.query.graphql;

import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.Flags;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpRequestWriter;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.server.RequestTimeoutException;
import com.linecorp.armeria.server.Server;
import com.linecorp.armeria.server.ServerBuilder;
import com.linecorp.armeria.server.ServiceRequestContext;
import graphql.Scalars;
import graphql.schema.DataFetcher;
import graphql.schema.FieldCoordinates;
import graphql.schema.GraphQLCodeRegistry;
import graphql.schema.GraphQLFieldDefinition;
import graphql.schema.GraphQLObjectType;
import graphql.schema.GraphQLSchema;
import io.netty.util.concurrent.EventExecutor;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.none.MetricsCreatorNoop;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class GraphQLQueryHandlerTest {
    private static final long SHORT_TIMEOUT_MILLIS = 500;
    private static final long SLOW_QUERY_MILLIS = 1500;

    private final AtomicReference<Thread> fetcherThread = new AtomicReference<>();
    private final CountDownLatch slowStarted = new CountDownLatch(1);
    private Server server;

    @AfterEach
    public void tearDown() {
        if (server != null) {
            server.stop().join();
        }
    }

    /**
     * GraphqlService aggregates the request body on the event loop and runs the query in that callback,
     * so without the blocking executor nearly every query, whatever its size, ran on the event loop and
     * stalled every other request it served.
     */
    @Test
    public void resolversOfALateBodyRunOffTheEventLoop() throws Exception {
        startServer(Flags.defaultRequestTimeoutMillis(), new GraphQLQueryConfig().getQueryTimeout());
        final byte[] body = "{\"query\":\"{ probe }\"}".getBytes(StandardCharsets.UTF_8);
        final HttpRequestWriter request = streamingQuery();
        final CompletableFuture<AggregatedHttpResponse> response = client().execute(request).aggregate();

        request.write(HttpData.wrap(body, 0, 5));
        TimeUnit.MILLISECONDS.sleep(200);
        request.write(HttpData.wrap(body, 5, body.length - 5));
        request.close();

        final AggregatedHttpResponse aggregated = response.get(10, TimeUnit.SECONDS);
        assertEquals(HttpStatus.OK, aggregated.status());
        assertEquals("{\"data\":{\"probe\":\"ok\"}}", aggregated.contentUtf8());

        final Thread thread = fetcherThread.get();
        assertNotNull(thread);
        for (final EventExecutor eventLoop : server.config().workerGroup()) {
            assertFalse(eventLoop.inEventLoop(thread), "resolver ran on event loop " + thread.getName());
        }
    }

    /**
     * Synchronous resolvers used to run on the event loop, where the timeout could not fire; asynchronous ones
     * (AsyncQueryUtils.queryAsync: MQE, logs, traces, topology) were already cut off. Both now get queryTimeout.
     */
    @Test
    public void queriesSlowerThanTheQueryTimeoutAreCutOff() throws Exception {
        startServer(Flags.defaultRequestTimeoutMillis(), SHORT_TIMEOUT_MILLIS);

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, query("{ slow }").status());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, query("{ slowAsync }").status());
        assertEquals(HttpStatus.OK, query("{ probe }").status());
    }

    @Test
    public void byDefaultQueriesGetTheServersRequestTimeout() throws Exception {
        startServer(SHORT_TIMEOUT_MILLIS, new GraphQLQueryConfig().getQueryTimeout());

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, query("{ slow }").status());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, query("{ slowAsync }").status());
        assertEquals(HttpStatus.OK, query("{ probe }").status());
    }

    @Test
    public void aZeroQueryTimeoutLetsQueriesFinish() throws Exception {
        startServer(SHORT_TIMEOUT_MILLIS, 0);

        assertEquals("{\"data\":{\"slow\":\"done\"}}", query("{ slow }").contentUtf8());
        assertEquals("{\"data\":{\"slowAsync\":\"done\"}}", query("{ slowAsync }").contentUtf8());
    }

    @Test
    public void aQueryTimeoutLongerThanTheServersExtendsIt() throws Exception {
        startServer(SHORT_TIMEOUT_MILLIS, SLOW_QUERY_MILLIS * 4);

        assertEquals(HttpStatus.OK, query("{ slowAsync }").status());
    }

    /**
     * The query timeout counts from the start of the request, as the server's own timeout does: a slow body
     * leaves the query less time.
     */
    @Test
    public void theQueryTimeoutCountsFromTheStartOfTheRequest() throws Exception {
        startServer(Flags.defaultRequestTimeoutMillis(), 1_000);
        final byte[] body = "{\"query\":\"{ medium }\"}".getBytes(StandardCharsets.UTF_8);
        final HttpRequestWriter request = streamingQuery();
        final CompletableFuture<AggregatedHttpResponse> response = client().execute(request).aggregate();

        request.write(HttpData.wrap(body, 0, 5));
        TimeUnit.MILLISECONDS.sleep(800);
        request.write(HttpData.wrap(body, 5, body.length - 5));
        request.close();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.get(10, TimeUnit.SECONDS).status());
    }

    @Test
    public void aBodyThatArrivesAfterTheDeadlineDoesNotRunItsQuery() throws Exception {
        startServer(Flags.defaultRequestTimeoutMillis(), 300);
        final byte[] body = "{\"query\":\"{ probe }\"}".getBytes(StandardCharsets.UTF_8);
        final HttpRequestWriter request = streamingQuery();
        final CompletableFuture<AggregatedHttpResponse> response = client().execute(request).aggregate();

        request.write(HttpData.wrap(body, 0, 5));
        TimeUnit.MILLISECONDS.sleep(600);
        request.write(HttpData.wrap(body, 5, body.length - 5));
        request.close();

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.get(10, TimeUnit.SECONDS).status());
        TimeUnit.MILLISECONDS.sleep(200);
        assertNull(fetcherThread.get());
    }

    /**
     * The handler runs once the whole body is in. When that is already past the deadline, GraphqlService would
     * still hand the query to the blocking executor, which runs it whether or not the request has timed out.
     */
    @Test
    public void aRequestAlreadyPastItsDeadlineNeverRunsItsQuery() throws Exception {
        final GraphQLQueryHandler handler = newHandler(300);
        final HttpRequest request = HttpRequest.of(HttpMethod.POST, "/graphql", MediaType.JSON_UTF_8,
                                                   "{\"query\":\"{ probe }\"}");
        final ServiceRequestContext ctx = ServiceRequestContext.builder(request)
            .requestStartTime(System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(600),
                              TimeUnit.MILLISECONDS.toMicros(System.currentTimeMillis() - 600))
            .build();

        final HttpResponse response = handler.graphql(ctx, request.aggregate().join());

        final CompletionException failure = assertThrows(CompletionException.class, () -> response.aggregate().join());
        assertTrue(failure.getCause() instanceof RequestTimeoutException, String.valueOf(failure.getCause()));
        assertTrue(ctx.isTimedOut());
        TimeUnit.MILLISECONDS.sleep(300);
        assertNull(fetcherThread.get());
    }

    /**
     * With every blocking thread busy, a query waits; if its request times out meanwhile, it must not run once a
     * thread frees up.
     */
    @Test
    public void aQueryThatTimesOutWhileWaitingForAThreadNeverRuns() throws Exception {
        startServer(Flags.defaultRequestTimeoutMillis(), SHORT_TIMEOUT_MILLIS, 1);
        final CompletableFuture<AggregatedHttpResponse> slow = client().execute(
            HttpRequest.of(HttpMethod.POST, "/graphql", MediaType.JSON_UTF_8, "{\"query\":\"{ slow }\"}")).aggregate();
        assertTrue(slowStarted.await(10, TimeUnit.SECONDS));

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, query("{ probe }").status());
        slow.get(10, TimeUnit.SECONDS);
        TimeUnit.MILLISECONDS.sleep(SLOW_QUERY_MILLIS);
        assertNull(fetcherThread.get());
    }

    @Test
    public void aBodyThatNeverFinishesTimesOutUnderTheServersTimeout() throws Exception {
        startServer(SHORT_TIMEOUT_MILLIS, SLOW_QUERY_MILLIS * 4);
        final HttpRequestWriter request = streamingQuery();
        final long start = System.nanoTime();
        final CompletableFuture<AggregatedHttpResponse> response = client().execute(request).aggregate();

        try {
            request.write(HttpData.ofUtf8("{\"query\":"));
            assertEquals(HttpStatus.REQUEST_TIMEOUT, response.get(10, TimeUnit.SECONDS).status());
            final long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMillis < SLOW_QUERY_MILLIS * 2, "timed out after " + elapsedMillis + " ms");
        } finally {
            request.abort();
        }
    }

    /**
     * Without a query timeout, a request whose body never finishes still times out.
     */
    @Test
    public void aBodyThatNeverFinishesStillTimesOut() throws Exception {
        startServer(SHORT_TIMEOUT_MILLIS, 0);
        final HttpRequestWriter request = streamingQuery();
        final CompletableFuture<AggregatedHttpResponse> response = client().execute(request).aggregate();

        try {
            request.write(HttpData.ofUtf8("{\"query\":"));
            assertEquals(HttpStatus.REQUEST_TIMEOUT, response.get(10, TimeUnit.SECONDS).status());
        } finally {
            request.abort();
        }
    }

    private AggregatedHttpResponse query(final String query) throws Exception {
        return client().execute(HttpRequest.of(HttpMethod.POST, "/graphql", MediaType.JSON_UTF_8,
                                               "{\"query\":\"" + query + "\"}"))
                       .aggregate()
                       .get(10, TimeUnit.SECONDS);
    }

    private void startServer(final long requestTimeoutMillis, final long queryTimeoutMillis) {
        start(serverBuilder(requestTimeoutMillis, queryTimeoutMillis));
    }

    private void startServer(final long requestTimeoutMillis, final long queryTimeoutMillis,
                             final int blockingThreads) {
        start(serverBuilder(requestTimeoutMillis, queryTimeoutMillis).blockingTaskExecutor(blockingThreads));
    }

    private ServerBuilder serverBuilder(final long requestTimeoutMillis, final long queryTimeoutMillis) {
        return Server.builder()
                     .http(0)
                     .requestTimeoutMillis(requestTimeoutMillis)
                     .annotatedService(newHandler(queryTimeoutMillis));
    }

    private void start(final ServerBuilder builder) {
        server = builder.build();
        server.start().join();
    }

    private GraphQLQueryHandler newHandler(final long queryTimeoutMillis) {
        final GraphQLObjectType queryType = GraphQLObjectType.newObject()
            .name("Query")
            .field(stringField("probe"))
            .field(stringField("slow"))
            .field(stringField("slowAsync"))
            .field(stringField("medium"))
            .build();
        final GraphQLSchema schema = GraphQLSchema.newSchema()
            .query(queryType)
            .codeRegistry(GraphQLCodeRegistry.newCodeRegistry()
                .dataFetcher(FieldCoordinates.coordinates("Query", "probe"), (DataFetcher<String>) env -> {
                    fetcherThread.set(Thread.currentThread());
                    return "ok";
                })
                .dataFetcher(FieldCoordinates.coordinates("Query", "slow"), (DataFetcher<String>) env -> {
                    slowStarted.countDown();
                    TimeUnit.MILLISECONDS.sleep(SLOW_QUERY_MILLIS);
                    return "done";
                })
                .dataFetcher(FieldCoordinates.coordinates("Query", "slowAsync"),
                             (DataFetcher<CompletableFuture<String>>) env -> AsyncQueryUtils.queryAsync(() -> {
                                 TimeUnit.MILLISECONDS.sleep(SLOW_QUERY_MILLIS);
                                 return "done";
                             }))
                .dataFetcher(FieldCoordinates.coordinates("Query", "medium"), (DataFetcher<String>) env -> {
                    TimeUnit.MILLISECONDS.sleep(600);
                    return "done";
                })
                .build())
            .build();

        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        when(services.getService(MetricsCreator.class)).thenReturn(new MetricsCreatorNoop());
        final ModuleProviderHolder provider = mock(ModuleProviderHolder.class);
        when(provider.provider()).thenReturn(services);
        final ModuleManager moduleManager = mock(ModuleManager.class);
        when(moduleManager.find(TelemetryModule.NAME)).thenReturn(provider);
        final GraphQLQueryConfig config = new GraphQLQueryConfig();
        config.setQueryTimeout(queryTimeoutMillis);
        return new GraphQLQueryHandler(moduleManager, config, schema);
    }

    private static GraphQLFieldDefinition stringField(final String name) {
        return GraphQLFieldDefinition.newFieldDefinition().name(name).type(Scalars.GraphQLString).build();
    }

    private WebClient client() {
        return WebClient.of("http://127.0.0.1:" + server.activeLocalPort());
    }

    private static HttpRequestWriter streamingQuery() {
        return HttpRequest.streaming(RequestHeaders.builder(HttpMethod.POST, "/graphql")
                                                   .contentType(MediaType.JSON_UTF_8)
                                                   .build());
    }
}
