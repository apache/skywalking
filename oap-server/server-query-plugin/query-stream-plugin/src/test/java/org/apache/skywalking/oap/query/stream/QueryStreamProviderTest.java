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

import org.apache.skywalking.oap.server.library.module.ModuleStartException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QueryStreamProviderTest {
    @ParameterizedTest
    @CsvSource({"0,60,10,maxConcurrentStreams", "50,-1,10,timeout", "50,60,0,progressInterval"})
    void refusesASettingThatIsNotPositive(final int maxConcurrentStreams, final int timeout, final int progressInterval,
                                          final String refused) {
        final QueryStreamConfig config = new QueryStreamConfig();
        config.setMaxConcurrentStreams(maxConcurrentStreams);
        config.setTimeout(timeout);
        config.setProgressInterval(progressInterval);

        final ModuleStartException e = assertThrows(ModuleStartException.class, provider(config)::prepare);
        assertEquals("query-stream: " + refused, e.getMessage().split(" has to be ")[0]);
    }

    @Test
    void acceptsTheDefaults() {
        assertDoesNotThrow(provider(new QueryStreamConfig())::prepare);
    }

    private static QueryStreamProvider provider(final QueryStreamConfig config) {
        final QueryStreamProvider provider = new QueryStreamProvider();
        provider.newConfigCreator().onInitialized(config);
        return provider;
    }
}
