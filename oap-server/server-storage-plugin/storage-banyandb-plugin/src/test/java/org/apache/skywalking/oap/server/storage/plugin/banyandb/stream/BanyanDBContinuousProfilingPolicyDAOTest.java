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

package org.apache.skywalking.oap.server.storage.plugin.banyandb.stream;

import java.io.IOException;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.skywalking.banyandb.property.v1.BanyandbProperty.Property;
import org.apache.skywalking.library.banyandb.v1.client.TagAndValue;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.profiling.continuous.storage.ContinuousProfilingPolicy;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.annotation.Storage;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.core.storage.model.StorageModels;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.BanyanDBStorageClient;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.BanyanDBStorageConfig;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.MetadataRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

class BanyanDBContinuousProfilingPolicyDAOTest {
    private BanyanDBStorageClient client;
    private BanyanDBContinuousProfilingPolicyDAO dao;
    private Model model;

    @BeforeEach
    void setUp() throws Exception {
        try (MockedStatic<DefaultScopeDefine> scopes = mockStatic(DefaultScopeDefine.class)) {
            scopes.when(() -> DefaultScopeDefine.nameOf(DefaultScopeDefine.CONTINUOUS_PROFILING_POLICY))
                  .thenReturn("ContinuousProfilingPolicy");
            model = new StorageModels().add(
                ContinuousProfilingPolicy.class, DefaultScopeDefine.CONTINUOUS_PROFILING_POLICY,
                new Storage(ContinuousProfilingPolicy.INDEX_NAME, false, DownSampling.None),
                StorageManipulationOpt.runtimeApply());
        }
        MetadataRegistry.INSTANCE.registerPropertyModel(model, new BanyanDBStorageConfig());
        client = mock(BanyanDBStorageClient.class);
        dao = new BanyanDBContinuousProfilingPolicyDAO(client);
    }

    @AfterEach
    void tearDown() {
        MetadataRegistry.INSTANCE.evict(model);
    }

    @Test
    void leavesOutOnlyTheServicesWithoutAPolicy() throws IOException {
        when(client.queryProperty(ContinuousProfilingPolicy.INDEX_NAME, "with-policy")).thenReturn(property("with-policy"));
        when(client.queryProperty(ContinuousProfilingPolicy.INDEX_NAME, "without-policy")).thenReturn(null);

        assertEquals(List.of("with-policy|v1|{}"),
                     dao.queryPolicies(List.of("without-policy", "with-policy"))
                        .stream()
                        .map(p -> p.getServiceId() + "|" + p.getUuid() + "|" + p.getConfigurationJson())
                        .collect(Collectors.toList()));
    }

    /**
     * The callers take a service that is missing in the result as one without a policy.
     */
    @Test
    void reportsAFailedRead() throws IOException {
        final IOException failure = new IOException("fail to query property");
        when(client.queryProperty(ContinuousProfilingPolicy.INDEX_NAME, "readable")).thenReturn(property("readable"));
        when(client.queryProperty(ContinuousProfilingPolicy.INDEX_NAME, "unreadable")).thenThrow(failure);

        assertSame(failure, assertThrows(IOException.class, () -> dao.queryPolicies(List.of("readable", "unreadable"))));
    }

    @Test
    void reportsAFailedWrite() throws IOException {
        final IOException failure = new IOException("fail to create property");
        when(client.apply(any(Property.class))).thenThrow(failure);
        final ContinuousProfilingPolicy policy = new ContinuousProfilingPolicy();
        policy.setServiceId("service");
        policy.setUuid("v1");
        policy.setConfigurationJson("{}");

        assertSame(failure, assertThrows(IOException.class, () -> dao.savePolicy(policy)));
    }

    private static Property property(final String serviceId) {
        return Property.newBuilder()
                       .setId(serviceId)
                       .addTags(TagAndValue.newStringTag(ContinuousProfilingPolicy.UUID, "v1").build())
                       .addTags(TagAndValue.newStringTag(ContinuousProfilingPolicy.CONFIGURATION_JSON, "{}").build())
                       .build();
    }
}
