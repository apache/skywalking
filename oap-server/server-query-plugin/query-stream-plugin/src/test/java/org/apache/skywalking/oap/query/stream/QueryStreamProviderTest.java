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

package org.apache.skywalking.oap.query.stream;

import org.apache.skywalking.oap.query.stream.handler.PodLogStreamHandler;
import org.apache.skywalking.oap.query.stream.handler.TraceStreamHandler;
import org.apache.skywalking.oap.server.core.server.HTTPHandlerRegister;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.library.module.ModuleStartException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class QueryStreamProviderTest {
    @ParameterizedTest
    @CsvSource({"0,60,10,50,1800,maxConcurrentStreams", "50,-1,10,50,1800,timeout", "50,60,0,50,1800,progressInterval",
        "50,60,10,0,1800,maxFollowStreams", "50,60,10,50,0,maxFollowTime"})
    void refusesASettingThatIsNotPositive(final int maxConcurrentStreams, final int timeout, final int progressInterval,
                                          final int maxFollowStreams, final int maxFollowTime, final String refused) {
        final QueryStreamConfig config = new QueryStreamConfig();
        config.setMaxConcurrentStreams(maxConcurrentStreams);
        config.setTimeout(timeout);
        config.setProgressInterval(progressInterval);
        config.setMaxFollowStreams(maxFollowStreams);
        config.setMaxFollowTime(maxFollowTime);

        final ModuleStartException e = assertThrows(ModuleStartException.class, provider(config)::prepare);
        assertEquals("query-stream: " + refused, e.getMessage().split(" has to be ")[0]);
    }

    @Test
    void acceptsTheDefaults() {
        assertDoesNotThrow(provider(new QueryStreamConfig())::prepare);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void servesPodLogsOnlyWhenEnabled(final boolean enabled) {
        final HTTPHandlerRegister server = mock(HTTPHandlerRegister.class);
        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        when(services.getService(HTTPHandlerRegister.class)).thenReturn(server);
        final ModuleProviderHolder module = mock(ModuleProviderHolder.class);
        when(module.provider()).thenReturn(services);
        final ModuleManager manager = mock(ModuleManager.class);
        when(manager.find(any())).thenReturn(module);
        final QueryStreamConfig config = new QueryStreamConfig();
        config.setEnableOnDemandPodLog(enabled);
        final QueryStreamProvider provider = provider(config);
        provider.setManager(manager);

        provider.start();

        verify(server).addHandler(any(TraceStreamHandler.class), any());
        verify(server, times(enabled ? 1 : 0)).addHandler(any(PodLogStreamHandler.class), any());
    }

    private static QueryStreamProvider provider(final QueryStreamConfig config) {
        final QueryStreamProvider provider = new QueryStreamProvider();
        provider.newConfigCreator().onInitialized(config);
        return provider;
    }
}
