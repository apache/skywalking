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
import org.apache.skywalking.oap.server.core.query.MetricsMetadataQueryService;
import org.apache.skywalking.oap.server.library.module.ModuleDefine;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PromQLApiHandlerValidationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private PromQLApiHandler handler;

    @BeforeEach
    void setUp() {
        ModuleManager moduleManager = mock(ModuleManager.class);
        ModuleDefine moduleDefine = mock(ModuleDefine.class);
        ModuleProvider moduleProvider = mock(ModuleProvider.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(moduleDefine);
        when(moduleDefine.provider()).thenReturn(moduleProvider);
        when(moduleProvider.getService(MetricsMetadataQueryService.class))
            .thenReturn(new MetricsMetadataQueryService());
        handler = new PromQLApiHandler(moduleManager, new PromQLConfig());
    }

    @Test
    void metadataRejectsInvalidLimitAndRegex() throws Exception {
        assertBadData(handler.metadata(Optional.of(0), Optional.empty()));
        assertBadData(handler.metadata(Optional.of(-1), Optional.empty()));
        assertBadData(handler.metadata(Optional.of(10001), Optional.empty()));
        assertBadData(handler.metadata(Optional.of(10), Optional.of("(a+)+")));
        assertBadData(handler.metadata(Optional.of(10), Optional.of("[")));
    }

    @Test
    void labelsRejectsInvalidLimitAndTimestamp() throws Exception {
        assertBadData(handler.labels(Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(0)));
        assertBadData(handler.labels(Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(10001)));
        assertBadData(handler.labels(Optional.empty(), Optional.empty(), Optional.of("not-a-timestamp"), Optional.empty()));
        assertBadData(handler.labels(Optional.empty(), Optional.empty(), Optional.of("NaN"), Optional.empty()));
    }

    @Test
    void labelValuesRejectsInvalidLimitAndTimestamp() throws Exception {
        assertBadData(handler.labelValues("service", Optional.empty(), Optional.empty(), Optional.empty(), Optional.of(-5)));
        assertBadData(handler.labelValues("service", Optional.empty(), Optional.empty(), Optional.of("1e309"), Optional.empty()));
    }

    @Test
    void seriesRejectsInvalidLimitTimestampAndRegex() throws Exception {
        assertBadData(handler.series("service_traffic", "bad", "100", Optional.empty()));
        assertBadData(handler.series("service_traffic", "100", "200", Optional.of(0)));
        assertBadData(handler.series("service_traffic", "100", "200", Optional.of(10001)));
        assertBadData(handler.series(
            "service_traffic{layer='GENERAL', service=~'(a+)+'}", "100", "200", Optional.empty()));
        assertBadData(handler.series(
            "service_traffic{layer='GENERAL', limit='abc'}", "100", "200", Optional.empty()));
    }

    @Test
    void seriesPreservesErrorStatus() throws Exception {
        JsonNode body = body(handler.series("service_traffic", "100", "200", Optional.empty()));
        assertEquals("error", body.path("status").asText());
        assertEquals("bad_data", body.path("errorType").asText());
    }

    @Test
    void queryRejectsInvalidTimestamp() throws Exception {
        assertBadData(handler.query("up", Optional.of("NaN"), Optional.empty()));
        assertBadData(handler.query_range("up", "bad", "200", Optional.empty(), Optional.empty()));
    }

    private static void assertBadData(HttpResponse response) throws Exception {
        JsonNode body = body(response);
        assertEquals("error", body.path("status").asText());
        assertEquals("bad_data", body.path("errorType").asText());
    }

    private static JsonNode body(HttpResponse response) throws Exception {
        return MAPPER.readTree(response.aggregate().join().contentUtf8());
    }
}
