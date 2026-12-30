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

package org.apache.skywalking.oap.query.promql.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.linecorp.armeria.common.HttpResponse;
import java.util.Optional;
import org.apache.skywalking.oap.query.promql.PromQLConfig;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.query.MetadataQueryService;
import org.apache.skywalking.oap.server.core.query.MetricsMetadataQueryService;
import org.apache.skywalking.oap.server.library.module.ModuleDefine;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PromQLBadRangeValidationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private PromQLApiHandler handler;

    @BeforeEach
    void setUp() {
        final ModuleManager moduleManager = mock(ModuleManager.class);
        final ModuleDefine moduleDefine = mock(ModuleDefine.class);
        final ModuleProvider moduleProvider = mock(ModuleProvider.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(moduleDefine);
        when(moduleDefine.provider()).thenReturn(moduleProvider);
        when(moduleProvider.getService(MetricsMetadataQueryService.class)).thenReturn(new MetricsMetadataQueryService());
        when(moduleProvider.getService(MetadataQueryService.class)).thenReturn(mock(MetadataQueryService.class));
        handler = new PromQLApiHandler(moduleManager, new PromQLConfig());
    }

    @Test
    void rangeOnScalarReturnsBadDataInsteadOfNullPointerException() throws Exception {
        assertBadData(handler.query("avg(5[1m])", Optional.empty(), Optional.empty()));
        assertBadData(handler.query("1+5[1m]", Optional.empty(), Optional.empty()));
        assertBadData(handler.query("5[1m]", Optional.empty(), Optional.empty()));
        assertBadData(handler.query_range("avg(5[1m])", "1000", "2000", Optional.empty(), Optional.empty()));
    }

    private static void assertBadData(final HttpResponse response) throws Exception {
        final JsonNode body = MAPPER.readTree(response.aggregate().join().contentUtf8());
        assertEquals("error", body.path("status").asText(), body.toString());
        assertEquals("bad_data", body.path("errorType").asText(), body.toString());
        assertTrue(body.path("error").asText().contains("Range expression must be applied to a metric selector"),
                   body.toString());
    }
}
