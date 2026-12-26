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

package org.apache.skywalking.oap.query.stream.handler;

import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpMethod;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.ServiceRequestContext;
import com.linecorp.armeria.server.annotation.Blocking;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.skywalking.oap.server.core.query.MetadataQueryService;
import org.apache.skywalking.oap.server.core.query.TraceQueryService;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamOptions;
import org.apache.skywalking.oap.server.library.server.http.HTTPServer;
import org.apache.skywalking.oap.server.library.server.http.HTTPServerConfig;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.Mockito;

class QueryStreamHandlersBlockingTest {
    private static final String TRACE_REQUEST =
        "{\"condition\":{\"traceId\":\"t-1\",\"traceState\":\"ALL\",\"queryOrder\":\"BY_START_TIME\","
            + "\"paging\":{\"pageNum\":1,\"pageSize\":10}}}";
    private static final String POD_REQUEST =
        "{\"condition\":{\"serviceInstanceId\":\"i-1\",\"container\":\"app\","
            + "\"duration\":{\"start\":\"2026-12-23 0800\",\"end\":\"2026-12-23 0815\",\"step\":\"MINUTE\"}}}";

    /**
     * Parsing the request body and compiling content-filter patterns happen before the stream runs; they must not
     * occupy the shared HTTP event loop.
     */
    @Test
    void handlersAreBlocking() {
        Assertions.assertTrue(PodLogStreamHandler.class.isAnnotationPresent(Blocking.class));
        Assertions.assertTrue(TraceStreamHandler.class.isAnnotationPresent(Blocking.class));
        Assertions.assertTrue(OTLPTraceStreamHandler.class.isAnnotationPresent(Blocking.class));
    }

    @Test
    @Timeout(60)
    void requestsAreHandledOffTheEventLoop() throws Exception {
        final int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        final CapturingResponder responder = new CapturingResponder();
        final HTTPServer server = new HTTPServer(
            HTTPServerConfig.builder().host("127.0.0.1").port(port).contextPath("/").idleTimeOut(30000).build());
        server.initialize();
        server.addHandler(
            new TraceStreamHandler(responder, Mockito.mock(TraceQueryService.class)),
            Collections.singletonList(HttpMethod.POST));
        server.addHandler(
            new PodLogStreamHandler(responder, Mockito.mock(MetadataQueryService.class), () -> null),
            Collections.singletonList(HttpMethod.POST));
        server.start();

        final WebClient client = WebClient.of("http://127.0.0.1:" + port);
        responder.onEventLoop.set(true);
        final AggregatedHttpResponse traceResponse = client.post("/query/stream/traces", TRACE_REQUEST)
                                                           .aggregate()
                                                           .get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(HttpStatus.OK, traceResponse.status());
        Assertions.assertFalse(responder.onEventLoop.get(), "TraceStreamHandler ran on the event loop");

        responder.onEventLoop.set(true);
        final AggregatedHttpResponse podResponse = client.post("/query/stream/pod-logs", POD_REQUEST)
                                                         .aggregate()
                                                         .get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(HttpStatus.OK, podResponse.status());
        Assertions.assertFalse(responder.onEventLoop.get(), "PodLogStreamHandler ran on the event loop");
    }

    private static final class CapturingResponder extends StreamResponder {
        private final AtomicBoolean onEventLoop = new AtomicBoolean(true);

        private CapturingResponder() {
            super(10, new QueryStreamOptions(Duration.ofSeconds(3), Duration.ofSeconds(1)), 1, Duration.ofSeconds(3));
        }

        @Override
        <T> HttpResponse respond(final ServiceRequestContext ctx, final String source, final String rowEvent,
                                 final boolean follow, final Query<T> query) {
            onEventLoop.set(ServiceRequestContext.current().eventLoop().inEventLoop());
            return HttpResponse.of(HttpStatus.OK);
        }
    }
}
