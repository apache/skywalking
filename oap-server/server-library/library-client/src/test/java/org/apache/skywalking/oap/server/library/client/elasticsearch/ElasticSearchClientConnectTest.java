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

import com.linecorp.armeria.common.HttpHeaderNames;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.auth.AuthToken;
import com.linecorp.armeria.server.Server;
import io.netty.channel.Channel;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.library.util.HealthChecker;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.none.MetricsCreatorNoop;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ElasticSearchClientConnectTest {
    private final Set<String> acceptedPasswords = ConcurrentHashMap.newKeySet();
    private final AtomicReference<Channel> refusedConnection = new AtomicReference<>();
    private final HealthChecker healthChecker = mock(HealthChecker.class);
    private Server server;
    private ElasticSearchClient client;

    @BeforeEach
    public void setUp() {
        acceptedPasswords.add("old");
        // A real server refuses the health check too, and then a failed attempt to connect takes more than 20 seconds.
        server = Server.builder()
                       .service("/_cluster/health", (ctx, req) -> HttpResponse.of(HttpStatus.OK))
                       .service("/", (ctx, req) -> {
                           if (isAccepted(req)) {
                               return HttpResponse.of(
                                   HttpStatus.OK, MediaType.JSON, "{\"version\":{\"number\":\"8.18.8\"}}");
                           }
                           refusedConnection.set(ctx.log().partial().channel());
                           return HttpResponse.of(HttpStatus.UNAUTHORIZED);
                       })
                       .service("/index", (ctx, req) -> HttpResponse.of(
                           isAccepted(req) ? HttpStatus.OK : HttpStatus.UNAUTHORIZED))
                       .build();
        server.start().join();

        final ModuleManager moduleManager = mock(ModuleManager.class);
        final ModuleProviderHolder telemetry = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        when(moduleManager.find(TelemetryModule.NAME)).thenReturn(telemetry);
        when(telemetry.provider()).thenReturn(services);
        when(services.getService(MetricsCreator.class)).thenReturn(new MetricsCreatorNoop());
        client = new ElasticSearchClient(
            moduleManager, "127.0.0.1:" + server.activeLocalPort(), "http", "", "", "", "", "user", "old",
            name -> name, 500, 6000, 6000, 1
        );
        client.registerChecker(healthChecker);
        client.connect();
    }

    private boolean isAccepted(final HttpRequest request) {
        return acceptedPasswords.stream().anyMatch(
            password -> AuthToken.ofBasic("user", password).asHeaderValue()
                                 .equals(request.headers().get(HttpHeaderNames.AUTHORIZATION)));
    }

    @AfterEach
    public void tearDown() {
        client.shutdown();
        server.stop().join();
    }

    @Test
    public void shouldCloseTheNewClientWhenItCannotConnect() throws InterruptedException {
        client.setPassword("new");

        assertThrows(CompletionException.class, () -> client.connect());

        assertTrue(refusedConnection.get().closeFuture().await(3, TimeUnit.SECONDS));
    }

    @Test
    public void shouldKeepTheOldClientWhenTheNewOneCannotConnect() {
        client.setPassword("new");

        assertThrows(CompletionException.class, () -> client.connect());

        assertTrue(client.isExistsIndex("index"));
        verify(healthChecker, never()).unHealth(anyString());
    }

    @Test
    public void shouldBeHealthyWithTheNewClient() {
        acceptedPasswords.add("new");
        client.setPassword("new");
        clearInvocations(healthChecker);

        client.connect();

        verify(healthChecker).health();
        acceptedPasswords.remove("old");
        assertTrue(client.isExistsIndex("index"));
    }
}
