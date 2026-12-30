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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.Server;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.query.traceql.TraceQLConfig;
import org.apache.skywalking.oap.query.traceql.converter.SkyWalkingOTLPConverter;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.query.MetadataQueryService;
import org.apache.skywalking.oap.server.core.query.TagAutoCompleteQueryService;
import org.apache.skywalking.oap.server.core.query.TraceQueryService;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SkyWalkingTraceQLApiHandlerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TraceQueryService traceQueryService;
    private Server server;
    private WebClient client;

    @BeforeEach
    void setUp() {
        final ModuleManager moduleManager = mock(ModuleManager.class);
        final ModuleProviderHolder providerHolder = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder serviceHolder = mock(ModuleServiceHolder.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(providerHolder);
        when(providerHolder.provider()).thenReturn(serviceHolder);
        traceQueryService = mock(TraceQueryService.class);
        when(serviceHolder.getService(TraceQueryService.class)).thenReturn(traceQueryService);
        when(serviceHolder.getService(TagAutoCompleteQueryService.class)).thenReturn(mock(TagAutoCompleteQueryService.class));
        when(serviceHolder.getService(MetadataQueryService.class)).thenReturn(mock(MetadataQueryService.class));
        when(serviceHolder.getService(NamingControl.class)).thenReturn(mock(NamingControl.class));

        final SkyWalkingTraceQLApiHandler handler = new SkyWalkingTraceQLApiHandler(moduleManager, new TraceQLConfig());
        server = Server.builder().http(0).annotatedService(handler).build();
        server.start().join();
        client = WebClient.of("http://127.0.0.1:" + server.activeLocalPort());
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop().join();
        }
    }

    @Test
    void invalidTraceIdIsRefusedWithBadRequest() throws Exception {
        for (final String path : new String[] {
            "/api/v2/traces/zzzz",
            "/api/v2/traces/abc",
            "/api/traces/zzzz"
        }) {
            final AggregatedHttpResponse response = get(path);
            assertEquals(HttpStatus.BAD_REQUEST, response.status(), path);
            final JsonNode body = MAPPER.readTree(response.contentUtf8());
            assertTrue(body.get("error").asText().contains("Invalid trace ID"), body.toString());
        }
        verify(traceQueryService, never()).queryTrace(anyString(), any());
    }

    @Test
    void validHexTraceIdIsDecodedBeforeTheLookup() throws Exception {
        final AggregatedHttpResponse response = get("/api/v2/traces/" + SkyWalkingOTLPConverter.encodeTraceId("trace-1"));

        assertEquals(HttpStatus.NOT_FOUND, response.status());
        verify(traceQueryService).queryTrace(eq("trace-1"), any(Duration.class));
    }

    private AggregatedHttpResponse get(final String path) throws Exception {
        return client.get(path).aggregate().get(10, TimeUnit.SECONDS);
    }
}
