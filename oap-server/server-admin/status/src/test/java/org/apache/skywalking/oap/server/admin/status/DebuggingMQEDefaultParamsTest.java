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
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.config.ConfigService;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.query.TagAutoCompleteQueryService;
import org.apache.skywalking.oap.server.core.status.ServerStatusService;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code dumpDBRsp} of the MQE debugging API is optional and false by default, as its doc says.
 */
class DebuggingMQEDefaultParamsTest {
    private static final String MQE_PATH = "/debugging/query/mqe?expression=avg(not_existing_metric)"
        + "&startTime=2024-07-03&endTime=2024-07-03&step=DAY&service=mock_a_service&serviceLayer=GENERAL";

    private Server server;
    private WebClient client;

    @BeforeEach
    void setUp() {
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
        when(serviceHolder.getService(TagAutoCompleteQueryService.class))
            .thenReturn(mock(TagAutoCompleteQueryService.class));

        server = Server.builder()
                       .http(0)
                       .annotatedService(new DebuggingHTTPHandler(moduleManager, new StatusModuleConfig()))
                       .build();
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
    void mqeIsExecutedWithoutDumpDBRsp() throws Exception {
        final AggregatedHttpResponse response = get(MQE_PATH);

        assertFalse(response.contentUtf8().contains("dumpDBRsp"), response.contentUtf8());
        assertEquals(HttpStatus.OK, response.status(), response.contentUtf8());
        // The expression reached the MQE engine, which answers for the metric that doesn't exist.
        assertTrue(response.contentUtf8().contains("not_existing_metric"), response.contentUtf8());
    }

    @Test
    void dumpDBRspIsStillAccepted() throws Exception {
        for (final String value : new String[] {"true", "false"}) {
            final AggregatedHttpResponse response = get(MQE_PATH + "&dumpDBRsp=" + value);

            assertEquals(HttpStatus.OK, response.status(), response.contentUtf8());
        }
    }

    private AggregatedHttpResponse get(final String path) throws Exception {
        return client.get(path).aggregate().get(10, TimeUnit.SECONDS);
    }
}
