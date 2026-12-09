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
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.RequestHeaders;
import com.linecorp.armeria.server.Server;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class GraphQLQueryHandlerTest {
    private static final long SHORT_REQUEST_TIMEOUT_MILLIS = 500;
    private static final long SLOW_QUERY_MILLIS = 1500;

    private final AtomicReference<Thread> fetcherThread = new AtomicReference<>();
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
        startServer(Flags.defaultRequestTimeoutMillis());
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
     * Slow queries completed however long they took while they ran on the event loop, where the request
     * timeout could not fire. Running them on the blocking executor must not turn them into timeouts.
     */
    @Test
    public void aQuerySlowerThanTheRequestTimeoutStillCompletes() throws Exception {
        startServer(SHORT_REQUEST_TIMEOUT_MILLIS);

        final AggregatedHttpResponse response =
            client().execute(HttpRequest.of(HttpMethod.POST, "/graphql", MediaType.JSON_UTF_8,
                                            "{\"query\":\"{ slow }\"}"))
                    .aggregate()
                    .get(10, TimeUnit.SECONDS);

        assertEquals(HttpStatus.OK, response.status());
        assertEquals("{\"data\":{\"slow\":\"done\"}}", response.contentUtf8());
    }

    /**
     * Only the query runs without a deadline: a request whose body never finishes still times out.
     */
    @Test
    public void aBodyThatNeverFinishesStillTimesOut() throws Exception {
        startServer(SHORT_REQUEST_TIMEOUT_MILLIS);
        final HttpRequestWriter request = streamingQuery();
        final CompletableFuture<AggregatedHttpResponse> response = client().execute(request).aggregate();

        try {
            request.write(HttpData.ofUtf8("{\"query\":"));
            assertEquals(HttpStatus.REQUEST_TIMEOUT, response.get(10, TimeUnit.SECONDS).status());
        } finally {
            request.abort();
        }
    }

    private void startServer(final long requestTimeoutMillis) {
        final GraphQLFieldDefinition probe = GraphQLFieldDefinition.newFieldDefinition()
                                                                   .name("probe")
                                                                   .type(Scalars.GraphQLString)
                                                                   .build();
        final GraphQLFieldDefinition slow = GraphQLFieldDefinition.newFieldDefinition()
                                                                  .name("slow")
                                                                  .type(Scalars.GraphQLString)
                                                                  .build();
        final GraphQLSchema schema = GraphQLSchema.newSchema()
            .query(GraphQLObjectType.newObject().name("Query").field(probe).field(slow).build())
            .codeRegistry(GraphQLCodeRegistry.newCodeRegistry()
                .dataFetcher(FieldCoordinates.coordinates("Query", "probe"), (DataFetcher<String>) env -> {
                    fetcherThread.set(Thread.currentThread());
                    return "ok";
                })
                .dataFetcher(FieldCoordinates.coordinates("Query", "slow"), (DataFetcher<String>) env -> {
                    TimeUnit.MILLISECONDS.sleep(SLOW_QUERY_MILLIS);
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

        server = Server.builder()
                       .http(0)
                       .requestTimeoutMillis(requestTimeoutMillis)
                       .annotatedService(new GraphQLQueryHandler(moduleManager, new GraphQLQueryConfig(), schema))
                       .build();
        server.start().join();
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
