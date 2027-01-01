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

package org.apache.skywalking.oap.server.library.client.elasticsearch;

import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.server.Server;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.none.MetricsCreatorNoop;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class ElasticSearchClientConnectTest {
    private final AtomicBoolean refusesLogin = new AtomicBoolean();
    private Server server;
    private ElasticSearchClient client;

    @BeforeEach
    public void setUp() {
        server = Server.builder()
                       .service("/_cluster/health", (ctx, req) -> HttpResponse.of(HttpStatus.OK))
                       .service("/", (ctx, req) -> refusesLogin.get()
                           ? HttpResponse.of(HttpStatus.UNAUTHORIZED)
                           : HttpResponse.of(HttpStatus.OK, MediaType.JSON, "{\"version\":{\"number\":\"8.18.8\"}}"))
                       .service("/index", (ctx, req) -> HttpResponse.of(HttpStatus.OK))
                       .build();
        server.start().join();

        final ModuleManager moduleManager = mock(ModuleManager.class);
        final ModuleProviderHolder telemetry = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        when(moduleManager.find(TelemetryModule.NAME)).thenReturn(telemetry);
        when(telemetry.provider()).thenReturn(services);
        when(services.getService(MetricsCreator.class)).thenReturn(new MetricsCreatorNoop());
        client = new ElasticSearchClient(
            moduleManager, "127.0.0.1:" + server.activeLocalPort(), "http", "", "", "", "", "user", "password",
            name -> name, 500, 6000, 6000, 1
        );
    }

    @AfterEach
    public void tearDown() {
        server.stop().join();
    }

    @Test
    public void shouldCloseTheNewClientWhenItCannotConnect() throws InterruptedException {
        refusesLogin.set(true);

        assertThrows(CompletionException.class, () -> client.connect());

        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (server.numConnections() > 0 && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(20);
        }
        assertEquals(0, server.numConnections());
    }

    @Test
    public void shouldKeepTheOldClientWhenTheNewOneCannotConnect() {
        client.connect();
        refusesLogin.set(true);

        assertThrows(CompletionException.class, () -> client.connect());

        assertTrue(client.isExistsIndex("index"));
        client.shutdown();
    }
}
