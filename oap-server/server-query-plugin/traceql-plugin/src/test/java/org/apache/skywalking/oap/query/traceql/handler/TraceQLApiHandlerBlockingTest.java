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

package org.apache.skywalking.oap.query.traceql.handler;

import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.Server;
import com.linecorp.armeria.server.annotation.Blocking;
import com.linecorp.armeria.server.annotation.Get;
import io.netty.util.concurrent.EventExecutor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

class TraceQLApiHandlerBlockingTest {
    private static final List<String> BLOCKING_METHODS = List.of(
        "queryTraceV1", "queryTrace", "search", "searchTags", "searchTagsV2", "searchTagValuesV1", "searchTagValues");

    private final AtomicReference<Thread> handlerThread = new AtomicReference<>();
    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop().join();
        }
    }

    @Test
    void blockingRoutesAreAnnotated() {
        for (Method method : TraceQLApiHandler.class.getDeclaredMethods()) {
            if (method.isAnnotationPresent(Get.class) && BLOCKING_METHODS.contains(method.getName())) {
                Assertions.assertTrue(method.isAnnotationPresent(Blocking.class), method.getName());
            }
        }
    }

    @Test
    void searchRunsOffTheEventLoop() throws Exception {
        TraceQLApiHandler handler = new TraceQLApiHandler() {
            @Override
            protected HttpResponse queryTraceImpl(String traceId, Optional<Long> start, Optional<Long> end,
                                                  Optional<Boolean> coldStage, Optional<String> accept) {
                return HttpResponse.of(HttpStatus.NOT_IMPLEMENTED);
            }

            @Override
            protected HttpResponse searchImpl(Optional<String> query, Optional<String> tags,
                                              Optional<String> minDuration, Optional<String> maxDuration,
                                              Optional<Integer> limit, Optional<Long> start, Optional<Long> end,
                                              Optional<Integer> spss, Optional<Boolean> coldStage) {
                handlerThread.set(Thread.currentThread());
                try {
                    TimeUnit.MILLISECONDS.sleep(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return HttpResponse.of("ok");
            }

            @Override
            protected HttpResponse searchTagsImpl(Optional<String> scope, Optional<Integer> limit,
                                                  Optional<Long> start, Optional<Long> end) {
                return HttpResponse.of(HttpStatus.NOT_IMPLEMENTED);
            }

            @Override
            protected HttpResponse searchTagsV2Impl(Optional<String> q, Optional<String> scope,
                                                    Optional<Integer> limit, Optional<Long> start,
                                                    Optional<Long> end) {
                return HttpResponse.of(HttpStatus.NOT_IMPLEMENTED);
            }

            @Override
            protected HttpResponse searchTagValuesImpl(String tagName, Optional<String> query,
                                                       Optional<Integer> limit, Optional<Long> start,
                                                       Optional<Long> end) {
                return HttpResponse.of(HttpStatus.NOT_IMPLEMENTED);
            }
        };
        server = Server.builder().http(0).annotatedService(handler).build();
        server.start().join();

        AggregatedHttpResponse response = WebClient.of("http://127.0.0.1:" + server.activeLocalPort())
                                                   .get("/api/search")
                                                   .aggregate()
                                                   .get(10, TimeUnit.SECONDS);

        Assertions.assertEquals(HttpStatus.OK, response.status());
        Thread thread = handlerThread.get();
        Assertions.assertNotNull(thread);
        for (EventExecutor eventLoop : server.config().workerGroup()) {
            Assertions.assertFalse(eventLoop.inEventLoop(thread), "handler ran on event loop " + thread.getName());
        }
    }
}
