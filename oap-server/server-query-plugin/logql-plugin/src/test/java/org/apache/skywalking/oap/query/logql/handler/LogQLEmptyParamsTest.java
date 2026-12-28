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
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.query.LogQueryService;
import org.apache.skywalking.oap.server.core.query.TagAutoCompleteQueryService;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LogQLEmptyParamsTest {
    private Server server;
    private WebClient client;

    @BeforeEach
    void setUp() throws Exception {
        final LogQueryService logQueryService = mock(LogQueryService.class);
        final TagAutoCompleteQueryService tagQueryService = mock(TagAutoCompleteQueryService.class);
        when(tagQueryService.queryTagAutocompleteKeys(anyList(), any())).thenReturn(Collections.emptySet());
        when(tagQueryService.queryTagAutocompleteValues(anyList(), anyString(), any())).thenReturn(Collections.emptySet());
        final ModuleManager moduleManager = mock(ModuleManager.class);
        final ModuleProviderHolder providerHolder = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder serviceHolder = mock(ModuleServiceHolder.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(providerHolder);
        when(providerHolder.provider()).thenReturn(serviceHolder);
        when(serviceHolder.getService(LogQueryService.class)).thenReturn(logQueryService);
        when(serviceHolder.getService(TagAutoCompleteQueryService.class)).thenReturn(tagQueryService);

        server = Server.builder().http(0)
                       .annotatedService(new LogQLApiHandler(moduleManager)).build();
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
    void emptyNumericAndEnumParametersAreBadRequests() throws Exception {
        for (final String path : new String[] {
            "/loki/api/v1/labels?start=&end=",
            "/loki/api/v1/label/service/values?start=&end=",
            "/loki/api/v1/query_range?query=%7Bservice%3D%22svc%22%7D&start=1000000000&end=2000000000&limit=&direction=BACKWARD",
            "/loki/api/v1/query_range?query=%7Bservice%3D%22svc%22%7D&start=1000000000&end=2000000000&limit=10&direction=",
            "/loki/api/v1/query_range?query=%7Bservice%3D%22svc%22%7D&start=&end=2000000000&limit=10&direction=BACKWARD",
            "/loki/api/v1/query_range?query=%7Bservice%3D%22svc%22%7D&start=1000000000&end=2000000000&limit=0&direction=BACKWARD",
            "/loki/api/v1/query_range?query=%7Bservice%3D%22svc%22%7D&start=1000000000&end=2000000000&limit=-1&direction=BACKWARD"
        }) {
            final AggregatedHttpResponse response = get(path);
            assertEquals(HttpStatus.BAD_REQUEST, response.status(), path);
        }
        assertEquals(HttpStatus.OK, get("/loki/api/v1/labels?start=1000000000&end=2000000000").status());
    }

    private AggregatedHttpResponse get(final String path) throws Exception {
        return client.get(path).aggregate().get(10, TimeUnit.SECONDS);
    }
}
