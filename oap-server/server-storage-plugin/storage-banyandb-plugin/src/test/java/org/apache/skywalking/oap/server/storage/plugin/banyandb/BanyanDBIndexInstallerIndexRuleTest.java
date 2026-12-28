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

package org.apache.skywalking.oap.server.storage.plugin.banyandb;

import io.grpc.Status;
import java.util.Arrays;
import java.util.List;
import org.apache.skywalking.banyandb.common.v1.BanyandbCommon.Group;
import org.apache.skywalking.banyandb.database.v1.BanyandbDatabase.IndexRule;
import org.apache.skywalking.banyandb.database.v1.BanyandbDatabase.IndexRuleBinding;
import org.apache.skywalking.library.banyandb.v1.client.BanyanDBClient;
import org.apache.skywalking.library.banyandb.v1.client.grpc.exception.BanyanDBException;
import org.apache.skywalking.library.banyandb.v1.client.metadata.ResourceExist;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.manual.relation.service.ServiceRelationServerSideMetrics;
import org.apache.skywalking.oap.server.core.config.DownSamplingConfigService;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.StorageException;
import org.apache.skywalking.oap.server.core.storage.annotation.Storage;
import org.apache.skywalking.oap.server.core.storage.model.Model;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.core.storage.model.StorageModels;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.testing.util.ReflectUtil;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An apply that fails between the check of the index rules and their creation leaves the missing ones to the next apply
 * on the same installer, which must create them although it already found another rule of the measure in place.
 */
public class BanyanDBIndexInstallerIndexRuleTest {
    @Test
    public void createsTheMissingIndexRuleWhenAnApplyIsRetried() throws Exception {
        final BanyanDBClient banyanDB = mock(BanyanDBClient.class);
        final BanyanDBStorageClient client = mock(BanyanDBStorageClient.class);
        ReflectUtil.setInternalState(client, "client", banyanDB);
        final ModuleManager moduleManager = mock(ModuleManager.class);
        final ModuleProviderHolder core = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(core);
        when(core.provider()).thenReturn(services);
        final DownSamplingConfigService downSampling = new DownSamplingConfigService(Arrays.asList("Hour", "Day"));
        when(services.getService(DownSamplingConfigService.class)).thenReturn(downSampling);
        final BanyanDBStorageConfig config = new BanyanDBStorageConfig();
        final BanyanDBIndexInstaller installer = new BanyanDBIndexInstaller(client, moduleManager, config);
        final Model model;
        try (MockedStatic<DefaultScopeDefine> ignored = mockStatic(DefaultScopeDefine.class)) {
            model = new StorageModels().add(
                ServiceRelationServerSideMetrics.class, DefaultScopeDefine.SERVICE_RELATION,
                new Storage(ServiceRelationServerSideMetrics.INDEX_NAME, false, DownSampling.Minute),
                StorageManipulationOpt.runtimeApply());
        }
        final MeasureModel declared = MetadataRegistry.INSTANCE.registerMeasureModel(model, config, downSampling);
        final String group = declared.getMeasure().getMetadata().getGroup();
        final String measure = declared.getMeasure().getMetadata().getName();
        final List<IndexRule> rules = declared.getIndexRules();
        assertTrue(rules.size() >= 2, "the measure needs two index rules for this test, got " + rules);
        final IndexRule installed = rules.get(0);
        final IndexRule missing = rules.get(1);

        when(banyanDB.existMeasure(group, measure)).thenReturn(ResourceExist.builder().hasGroup(true).hasResource(true).build());
        when(banyanDB.findGroup(group)).thenReturn(Group.getDefaultInstance());
        when(banyanDB.findMeasure(group, measure)).thenReturn(declared.getMeasure());
        for (final IndexRule rule : rules) {
            when(banyanDB.findIndexRule(group, rule.getMetadata().getName())).thenReturn(rule);
        }
        when(banyanDB.findIndexRule(group, missing.getMetadata().getName())).thenReturn(null);
        when(banyanDB.findIndexRuleBinding(group, measure))
            .thenThrow(new BanyanDBException("unavailable", null, Status.Code.UNAVAILABLE, true))
            .thenReturn(null);

        assertThrows(StorageException.class, () -> installer.whenCreating(model, StorageManipulationOpt.runtimeApply()));
        verify(banyanDB, never()).define(any(IndexRule.class));

        installer.whenCreating(model, StorageManipulationOpt.runtimeApply());

        verify(banyanDB).define(missing);
        verify(banyanDB, never()).define(installed);
        verify(banyanDB).define(any(IndexRuleBinding.class));
    }
}
