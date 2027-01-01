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

package org.apache.skywalking.oap.server.storage.plugin.jdbc.common;

import java.util.List;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.manual.log.LogRecord;
import org.apache.skywalking.oap.server.core.analysis.manual.segment.SegmentRecord;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.annotation.Storage;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.core.storage.model.StorageModels;
import org.apache.skywalking.oap.server.library.client.jdbc.hikaricp.JDBCClient;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;

/**
 * The traces and the logs are queried by the instance and the endpoint. Both columns are longer than the columns
 * {@link JDBCTableInstaller} creates an index for, so they need a composite index.
 */
class JDBCTraceAndLogIndexTest {
    private static final int SCOPE_ID = -1;

    @ParameterizedTest
    @ValueSource(classes = {SegmentRecord.class, LogRecord.class})
    void createsAnIndexForTheInstanceAndTheEndpoint(final Class<?> record) throws Exception {
        final JDBCClient client = mock(JDBCClient.class);
        final Model model;
        try (MockedStatic<DefaultScopeDefine> scopes = mockStatic(DefaultScopeDefine.class)) {
            scopes.when(() -> DefaultScopeDefine.nameOf(anyInt())).thenReturn("any");
            model = new StorageModels().add(
                record, SCOPE_ID, new Storage("index_test", true, DownSampling.Second),
                StorageManipulationOpt.bootInstall());
        }

        new JDBCTableInstaller(client, mock(ModuleManager.class))
            .install(model, null, StorageManipulationOpt.bootInstall());

        final ArgumentCaptor<String> statements = ArgumentCaptor.forClass(String.class);
        verify(client, atLeastOnce()).execute(statements.capture());
        for (final String column : List.of("service_instance_id", "endpoint_id")) {
            final long indexes = statements.getAllValues().stream()
                                           .filter(it -> it.startsWith("CREATE INDEX"))
                                           .filter(it -> it.endsWith("(" + column + ", time_bucket)"))
                                           .count();
            assertEquals(1, indexes, () -> "index of " + column + " in " + statements.getAllValues());
        }
    }
}
