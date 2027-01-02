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

package org.apache.skywalking.oap.query.logql.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.Server;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.Tag;
import org.apache.skywalking.oap.server.core.config.ConfigService;
import org.apache.skywalking.oap.server.core.query.LogQueryService;
import org.apache.skywalking.oap.server.core.query.TagAutoCompleteQueryService;
import org.apache.skywalking.oap.server.core.query.type.Log;
import org.apache.skywalking.oap.server.core.query.type.Logs;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LogQLApiHandlerTest {
    private static final String QUERY_PATH = "/loki/api/v1/query_range?query=%7Bservice%3D%22svc%22%7D"
        + "&start=1000000000&end=2000000000&limit=10&direction=BACKWARD";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Server server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop().join();
        }
    }

    @Test
    void keepsStreamsWhoseConcatenatedFieldsWouldCollideSeparate() throws Exception {
        final String traceId = "0123456789abcdef0123456789abcdef";
        final Log first = log("/api/users/", traceId, 1_000L, "log-from-endpoint-root-with-trace");
        final Log second = log("/api/users/" + traceId, "", 2_000L, "log-from-other-endpoint-without-trace");

        final JsonNode results = query(first, second);

        Assertions.assertEquals(2, results.size());
        final Map<String, JsonNode> byEndpoint = new HashMap<>();
        results.forEach(result -> byEndpoint.put(result.path("stream").path("endpoint").asText(), result));
        final JsonNode firstStream = byEndpoint.get("/api/users/");
        final JsonNode secondStream = byEndpoint.get("/api/users/" + traceId);
        Assertions.assertNotNull(firstStream);
        Assertions.assertNotNull(secondStream);
        Assertions.assertEquals(traceId, firstStream.path("stream").path("trace_id").asText());
        Assertions.assertEquals("", secondStream.path("stream").path("trace_id").asText());
        Assertions.assertEquals(1, firstStream.path("values").size());
        Assertions.assertEquals(1, secondStream.path("values").size());
        Assertions.assertEquals("log-from-endpoint-root-with-trace", firstStream.path("values").get(0).get(1).asText());
        Assertions.assertEquals("log-from-other-endpoint-without-trace", secondStream.path("values").get(0).get(1).asText());
    }

    @Test
    void keepsLogsOfTheSameStreamTogether() throws Exception {
        final String traceId = "0123456789abcdef0123456789abcdef";
        final Log first = log("/api/users/", traceId, 1_000L, "first");
        final Log second = log("/api/users/", traceId, 2_000L, "second");

        final JsonNode results = query(first, second);

        Assertions.assertEquals(1, results.size());
        Assertions.assertEquals(2, results.get(0).path("values").size());
    }

    @ParameterizedTest
    @CsvSource({
        "http_status_code, http.status_code, http.status_code",
        "http_status_code, http.status_code|http-status-code|http_status_code, http_status_code",
        "http_status_code, http.status_code|http-status-code, http-status-code",
        "_2xx_status, 2xx_status, 2xx_status",
        "level, level, level"
    })
    void resolvesTagLabelsConsistentlyAcrossApi(String label, String keys, String expectedKey) throws Exception {
        final LogQueryService logQueryService = Mockito.mock(LogQueryService.class);
        final TagAutoCompleteQueryService tagQueryService = Mockito.mock(TagAutoCompleteQueryService.class);
        final Set<String> storedTags = new LinkedHashSet<>(List.of(keys.split("[|]")));
        storedTags.addAll(List.of("service", "service.instance", "endpoint", "trace.id", "trace_id"));
        final ConfigService configService = Mockito.mock(ConfigService.class);
        when(configService.getSearchableLogsTagKeys()).thenReturn(storedTags);
        when(tagQueryService.queryTagAutocompleteKeys(anyList(), any())).thenReturn(storedTags);
        when(tagQueryService.queryTagAutocompleteValues(anyList(), eq(expectedKey), any()))
            .thenReturn(new LinkedHashSet<>(List.of("200", "500")));
        when(logQueryService.queryLogs(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
            .thenReturn(new Logs());

        final ModuleManager moduleManager = Mockito.mock(ModuleManager.class);
        final ModuleProviderHolder providerHolder = Mockito.mock(ModuleProviderHolder.class);
        final ModuleServiceHolder serviceHolder = Mockito.mock(ModuleServiceHolder.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(providerHolder);
        when(providerHolder.provider()).thenReturn(serviceHolder);
        when(serviceHolder.getService(ConfigService.class)).thenReturn(configService);
        when(serviceHolder.getService(LogQueryService.class)).thenReturn(logQueryService);
        when(serviceHolder.getService(TagAutoCompleteQueryService.class)).thenReturn(tagQueryService);

        server = Server.builder()
                       .http(0)
                       .annotatedService(new LogQLApiHandler(moduleManager))
                       .build();
        server.start().join();
        final WebClient client = WebClient.of("http://127.0.0.1:" + server.activeLocalPort());

        final AggregatedHttpResponse labelsRsp = client
            .get("/loki/api/v1/labels?start=1000000000&end=2000000000")
            .aggregate()
            .get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(HttpStatus.OK, labelsRsp.status());
        final JsonNode labelsData = MAPPER.readTree(labelsRsp.contentUtf8()).path("data");
        Assertions.assertEquals(1, labelsData.size());
        Assertions.assertEquals(label, labelsData.get(0).asText());

        final AggregatedHttpResponse reserved = client
            .get("/loki/api/v1/label/trace_id/values?start=1000000000&end=2000000000")
            .aggregate()
            .get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(HttpStatus.OK, reserved.status());
        Assertions.assertEquals(0, MAPPER.readTree(reserved.contentUtf8()).path("data").size());

        final AggregatedHttpResponse valuesRsp = client
            .get("/loki/api/v1/label/" + label + "/values?start=1000000000&end=2000000000")
            .aggregate()
            .get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(HttpStatus.OK, valuesRsp.status());
        final JsonNode valuesData = MAPPER.readTree(valuesRsp.contentUtf8()).path("data");
        Assertions.assertEquals(2, valuesData.size());
        Assertions.assertEquals("200", valuesData.get(0).asText());
        Assertions.assertEquals("500", valuesData.get(1).asText());

        final AggregatedHttpResponse rangeRsp = client
            .get("/loki/api/v1/query_range?query=%7Bservice%3D%22shop%22%2C%20" + label + "%3D%22500%22%7D"
                + "&start=1000000000&end=2000000000&limit=10&direction=BACKWARD")
            .aggregate()
            .get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(HttpStatus.OK, rangeRsp.status());
        verify(tagQueryService).queryTagAutocompleteKeys(anyList(), any());
        verify(tagQueryService).queryTagAutocompleteValues(anyList(), eq(expectedKey), any());
        Mockito.verifyNoMoreInteractions(tagQueryService);

        @SuppressWarnings("unchecked")
        final ArgumentCaptor<List<Tag>> tagsCaptor = ArgumentCaptor.forClass(List.class);
        verify(logQueryService).queryLogs(
            any(), any(), any(), any(), any(), any(), any(), tagsCaptor.capture(), any(), any());
        Assertions.assertEquals(List.of(new Tag(expectedKey, "500")), tagsCaptor.getValue());
    }

    private JsonNode query(final Log first, final Log second) throws Exception {
        final LogQueryService logQueryService = Mockito.mock(LogQueryService.class);
        final TagAutoCompleteQueryService tagQueryService = Mockito.mock(TagAutoCompleteQueryService.class);
        final Logs logs = new Logs();
        logs.getLogs().add(first);
        logs.getLogs().add(second);
        when(logQueryService.queryLogs(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
            .thenReturn(logs);

        final ModuleManager moduleManager = Mockito.mock(ModuleManager.class);
        final ModuleProviderHolder providerHolder = Mockito.mock(ModuleProviderHolder.class);
        final ModuleServiceHolder serviceHolder = Mockito.mock(ModuleServiceHolder.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(providerHolder);
        when(providerHolder.provider()).thenReturn(serviceHolder);
        when(serviceHolder.getService(LogQueryService.class)).thenReturn(logQueryService);
        when(serviceHolder.getService(TagAutoCompleteQueryService.class)).thenReturn(tagQueryService);

        server = Server.builder()
                       .http(0)
                       .annotatedService(new LogQLApiHandler(moduleManager))
                       .build();
        server.start().join();
        final AggregatedHttpResponse response = WebClient.of("http://127.0.0.1:" + server.activeLocalPort())
                                                         .get(QUERY_PATH)
                                                         .aggregate()
                                                         .get(10, TimeUnit.SECONDS);
        Assertions.assertEquals(HttpStatus.OK, response.status());
        return MAPPER.readTree(response.contentUtf8()).path("data").path("result");
    }

    private static Log log(final String endpoint, final String traceId, final long timestamp, final String content) {
        final Log log = new Log();
        log.setServiceId("svc");
        log.setServiceName("svc");
        log.setServiceInstanceId("inst");
        log.setServiceInstanceName("inst");
        log.setEndpointName(endpoint);
        log.setTraceId(traceId);
        log.setTimestamp(timestamp);
        log.setContent(content);
        return log;
    }
}
