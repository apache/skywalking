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

package org.apache.skywalking.oap.query.logql.handler;

import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.Server;
import com.linecorp.armeria.server.annotation.Blocking;
import com.linecorp.armeria.server.annotation.Get;
import io.netty.util.concurrent.EventExecutor;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.query.LogQueryService;
import org.apache.skywalking.oap.server.core.query.TagAutoCompleteQueryService;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class LogQLApiHandlerBlockingTest {
    private static final List<String> BLOCKING_METHODS = List.of("labels", "labelValues", "rangeQuery");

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
        for (Method method : LogQLApiHandler.class.getDeclaredMethods()) {
            if (method.isAnnotationPresent(Get.class) && BLOCKING_METHODS.contains(method.getName())) {
                Assertions.assertTrue(method.isAnnotationPresent(Blocking.class), method.getName());
            }
        }
    }

    @Test
    void labelQueryRunsOffTheEventLoop() throws Exception {
        ModuleManager moduleManager = Mockito.mock(ModuleManager.class);
        ModuleProviderHolder providerHolder = Mockito.mock(ModuleProviderHolder.class);
        ModuleServiceHolder serviceHolder = Mockito.mock(ModuleServiceHolder.class);
        TagAutoCompleteQueryService tagQueryService = Mockito.mock(TagAutoCompleteQueryService.class);
        Mockito.when(moduleManager.find(CoreModule.NAME)).thenReturn(providerHolder);
        Mockito.when(providerHolder.provider()).thenReturn(serviceHolder);
        Mockito.when(serviceHolder.getService(LogQueryService.class)).thenReturn(Mockito.mock(LogQueryService.class));
        Mockito.when(serviceHolder.getService(TagAutoCompleteQueryService.class)).thenReturn(tagQueryService);
        Mockito.when(tagQueryService.queryTagAutocompleteKeys(Mockito.anyList(), Mockito.any()))
               .thenAnswer(invocation -> {
                   handlerThread.set(Thread.currentThread());
                   TimeUnit.MILLISECONDS.sleep(50);
                   return Collections.emptySet();
               });
        server = Server.builder()
                       .http(0)
                       .annotatedService(new LogQLApiHandler(moduleManager))
                       .build();
        server.start().join();

        AggregatedHttpResponse response = WebClient.of("http://127.0.0.1:" + server.activeLocalPort())
                                                   .get("/loki/api/v1/labels?start=1000000000&end=2000000000")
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
