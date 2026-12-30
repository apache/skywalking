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

package org.apache.skywalking.oap.server.admin.status;

import com.linecorp.armeria.client.WebClient;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.Server;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.Tag;
import org.apache.skywalking.oap.server.core.config.ConfigService;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.query.LogQueryService;
import org.apache.skywalking.oap.server.core.query.TagAutoCompleteQueryService;
import org.apache.skywalking.oap.server.core.query.TraceQueryService;
import org.apache.skywalking.oap.server.core.query.type.Logs;
import org.apache.skywalking.oap.server.core.query.type.TraceBrief;
import org.apache.skywalking.oap.server.core.status.ServerStatusService;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DebuggingHTTPHandlerTest {
    private static final String TRACE_PATH = "/debugging/query/trace/queryBasicTraces";
    private static final String LOG_PATH = "/debugging/query/log/queryLogs";
    private static final String TRACE_PARAMS =
        "startTime=2024-06-26%200900&endTime=2024-06-26%200915&step=MINUTE&traceState=ALL&queryOrder=BY_DURATION&pageNum=1&pageSize=15";
    private static final String LOG_PARAMS =
        "startTime=2024-07-09&endTime=2024-07-09&step=DAY&pageNum=1&pageSize=15&queryOrder=ASC";

    private final AtomicReference<List<Tag>> capturedTags = new AtomicReference<>();
    private TraceQueryService traceQueryService;
    private LogQueryService logQueryService;
    private Server server;
    private WebClient client;

    @BeforeEach
    void setUp() throws Exception {
        final ModuleManager moduleManager = mock(ModuleManager.class);
        final ModuleProviderHolder providerHolder = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder serviceHolder = mock(ModuleServiceHolder.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(providerHolder);
        when(providerHolder.provider()).thenReturn(serviceHolder);
        when(serviceHolder.getService(ServerStatusService.class)).thenReturn(mock(ServerStatusService.class));
        when(serviceHolder.getService(NamingControl.class)).thenReturn(mock(NamingControl.class));
        final ConfigService configService = mock(ConfigService.class);
        when(configService.getOtlpSpanCompactTagKeys()).thenReturn(Collections.emptySet());
        when(serviceHolder.getService(ConfigService.class)).thenReturn(configService);
        when(serviceHolder.getService(TagAutoCompleteQueryService.class)).thenReturn(mock(TagAutoCompleteQueryService.class));
        traceQueryService = mock(TraceQueryService.class);
        logQueryService = mock(LogQueryService.class);
        when(serviceHolder.getService(TraceQueryService.class)).thenReturn(traceQueryService);
        when(serviceHolder.getService(LogQueryService.class)).thenReturn(logQueryService);
        when(traceQueryService.queryBasicTraces(
            any(), any(), any(), any(), anyInt(), anyInt(), any(), any(), any(), any(), any()
        )).thenAnswer(invocation -> {
            capturedTags.set(invocation.getArgument(10));
            return new TraceBrief();
        });
        when(logQueryService.queryLogs(
            any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
        )).thenAnswer(invocation -> {
            capturedTags.set(invocation.getArgument(7));
            return new Logs();
        });

        final DebuggingHTTPHandler handler = new DebuggingHTTPHandler(moduleManager, new StatusModuleConfig());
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
    void serviceInstanceOrEndpointWithoutServiceReturnsBadRequest() throws Exception {
        for (final String path : new String[] {TRACE_PATH, LOG_PATH}) {
            final String params = TRACE_PATH.equals(path) ? TRACE_PARAMS : LOG_PARAMS;
            for (final String suffix : new String[] {"&serviceInstance=inst", "&endpoint=ep"}) {
                final AggregatedHttpResponse response = get(path + "?" + params + suffix);
                assertEquals(HttpStatus.BAD_REQUEST, response.status(), path + suffix);
                assertTrue(response.contentUtf8().contains(
                    "service is required when serviceInstance or endpoint is specified"), response.contentUtf8());
            }
        }
        verifyNoInteractions(traceQueryService, logQueryService);
    }

    @Test
    void malformedTagsReturnBadRequest() throws Exception {
        for (final String path : new String[] {TRACE_PATH, LOG_PATH}) {
            final String params = TRACE_PATH.equals(path) ? TRACE_PARAMS : LOG_PARAMS;
            for (final String tags : new String[] {
                "tags=broken",
                "tags=key=value,",
                "tags==value",
                "tags=key=value,,other=x"
            }) {
                final AggregatedHttpResponse response = get(path + "?" + params + "&service=svc&" + tags);
                assertEquals(HttpStatus.BAD_REQUEST, response.status(), path + " " + tags);
                assertTrue(response.contentUtf8().contains("Invalid tag format"), response.contentUtf8());
            }
        }
        verifyNoInteractions(traceQueryService, logQueryService);
    }

    @Test
    void tagValueContainingEqualsIsKeptWhole() throws Exception {
        final AggregatedHttpResponse traceResponse = get(
            TRACE_PATH + "?" + TRACE_PARAMS + "&service=svc&tags=key=value=extra,level=INFO");
        assertEquals(HttpStatus.OK, traceResponse.status());
        assertEquals(Arrays.asList(new Tag("key", "value=extra"), new Tag("level", "INFO")), capturedTags.get());

        capturedTags.set(null);
        final AggregatedHttpResponse logResponse = get(
            LOG_PATH + "?" + LOG_PARAMS + "&service=svc&tags=key=value=extra");
        assertEquals(HttpStatus.OK, logResponse.status());
        assertEquals(Collections.singletonList(new Tag("key", "value=extra")), capturedTags.get());
    }

    @Test
    void emptyTagValueAndWhitespaceArePreserved() throws Exception {
        final AggregatedHttpResponse traceResponse = get(
            TRACE_PATH + "?" + TRACE_PARAMS + "&service=svc&tags=empty=,spaced=%20value%20");
        assertEquals(HttpStatus.OK, traceResponse.status());
        assertEquals(Arrays.asList(new Tag("empty", ""), new Tag("spaced", " value ")), capturedTags.get());

        capturedTags.set(null);
        final AggregatedHttpResponse logResponse = get(
            LOG_PATH + "?" + LOG_PARAMS + "&service=svc&tags=empty=");
        assertEquals(HttpStatus.OK, logResponse.status());
        assertEquals(Collections.singletonList(new Tag("empty", "")), capturedTags.get());
    }

    private AggregatedHttpResponse get(final String path) throws Exception {
        return client.get(path).aggregate().get(10, TimeUnit.SECONDS);
    }
}
