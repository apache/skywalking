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
import java.util.stream.Collectors;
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
 * The search by a tag needs an index on the tag table. Without it, the query reads all tags of the day.
 */
class JDBCTagIndexTest {
    @ParameterizedTest
    @ValueSource(classes = {SegmentRecord.class, LogRecord.class})
    void hasOneIndexForTheTags(final Class<?> record) throws Exception {
        final JDBCClient client = mock(JDBCClient.class);
        final Model model;
        try (MockedStatic<DefaultScopeDefine> scopes = mockStatic(DefaultScopeDefine.class)) {
            scopes.when(() -> DefaultScopeDefine.nameOf(anyInt())).thenReturn("any");
            model = new StorageModels().add(
                record, -1, new Storage("index_test", true, DownSampling.Second),
                StorageManipulationOpt.bootInstall());
        }

        new JDBCTableInstaller(client, mock(ModuleManager.class))
            .install(model, null, StorageManipulationOpt.bootInstall());

        final ArgumentCaptor<String> statements = ArgumentCaptor.forClass(String.class);
        verify(client, atLeastOnce()).execute(statements.capture());
        final List<String> indexes = statements.getAllValues().stream()
                                               .filter(it -> it.startsWith("CREATE INDEX"))
                                               .collect(Collectors.toList());
        final String table = record == SegmentRecord.class
            ? SegmentRecord.ADDITIONAL_TAG_TABLE : LogRecord.ADDITIONAL_TAG_TABLE;
        final String pattern = "CREATE INDEX idx_\\d+ ON " + table + "_\\d{8} ?\\(tags, time_bucket\\)";
        assertEquals(1, indexes.stream().filter(it -> it.matches(pattern)).count(), () -> pattern + " in " + indexes);
    }
}
