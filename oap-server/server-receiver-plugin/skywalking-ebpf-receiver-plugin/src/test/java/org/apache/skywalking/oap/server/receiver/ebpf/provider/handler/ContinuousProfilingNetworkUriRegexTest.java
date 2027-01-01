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

package org.apache.skywalking.oap.server.receiver.ebpf.provider.handler;

import com.google.gson.Gson;
import io.grpc.stub.StreamObserver;
import java.util.List;
import org.apache.skywalking.apm.network.ebpf.profiling.v3.ContinuousNetworkProfilingTask;
import org.apache.skywalking.apm.network.ebpf.profiling.v3.ContinuousProfilingReport;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.config.NoneStream;
import org.apache.skywalking.oap.server.core.analysis.worker.NoneStreamProcessor;
import org.apache.skywalking.oap.server.core.command.CommandService;
import org.apache.skywalking.oap.server.core.profiling.ebpf.storage.EBPFProfilingTargetType;
import org.apache.skywalking.oap.server.core.profiling.ebpf.storage.EBPFProfilingTaskRecord;
import org.apache.skywalking.oap.server.core.query.input.EBPFNetworkSamplingRule;
import org.apache.skywalking.oap.server.core.query.type.EBPFProfilingTaskExtension;
import org.apache.skywalking.oap.server.core.storage.StorageModule;
import org.apache.skywalking.oap.server.core.storage.profiling.continuous.IContinuousProfilingPolicyDAO;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.receiver.ebpf.provider.EBPFReceiverModuleConfig;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContinuousProfilingNetworkUriRegexTest {

    @Test
    @SuppressWarnings("unchecked")
    void preservesSamplingUriRegexesInPersistedNetworkTaskExtension() {
        final ModuleManager moduleManager = mock(ModuleManager.class);
        final ModuleProviderHolder storage = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder storageServices = mock(ModuleServiceHolder.class);
        when(moduleManager.find(StorageModule.NAME)).thenReturn(storage);
        when(storage.provider()).thenReturn(storageServices);
        when(storageServices.getService(IContinuousProfilingPolicyDAO.class))
            .thenReturn(mock(IContinuousProfilingPolicyDAO.class));

        final ModuleProviderHolder core = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder coreServices = mock(ModuleServiceHolder.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(core);
        when(core.provider()).thenReturn(coreServices);
        when(coreServices.getService(CommandService.class)).thenReturn(new CommandService(moduleManager));

        final ContinuousProfilingServiceHandler handler =
            new ContinuousProfilingServiceHandler(moduleManager, new EBPFReceiverModuleConfig());

        final NoneStreamProcessor tasks = mock(NoneStreamProcessor.class);
        try (MockedStatic<NoneStreamProcessor> processor = mockStatic(NoneStreamProcessor.class)) {
            processor.when(NoneStreamProcessor::getInstance).thenReturn(tasks);
            handler.reportProfilingTask(
                ContinuousProfilingReport.newBuilder()
                    .setServiceName("checkout")
                    .setInstanceName("checkout-1")
                    .setProcessName("checkout")
                    .setDuration(60)
                    .setNetwork(
                        ContinuousNetworkProfilingTask.newBuilder()
                            .addSamplingURIRegexes("/api/v1/orders/.*")
                            .addSamplingURIRegexes("/api/v1/payments/.*")
                            .build()
                    )
                    .build(),
                mock(StreamObserver.class)
            );
        }

        final ArgumentCaptor<NoneStream> written = ArgumentCaptor.forClass(NoneStream.class);
        verify(tasks).in(written.capture());
        final EBPFProfilingTaskRecord task = (EBPFProfilingTaskRecord) written.getValue();
        assertEquals(EBPFProfilingTargetType.NETWORK.value(), task.getTargetType());

        final EBPFProfilingTaskExtension extension =
            new Gson().fromJson(task.getExtensionConfigJson(), EBPFProfilingTaskExtension.class);
        assertNotNull(extension);
        final List<EBPFNetworkSamplingRule> samplings = extension.getNetworkSamplings();
        assertNotNull(samplings);
        assertEquals(2, samplings.size());
        assertEquals("/api/v1/orders/.*", samplings.get(0).getUriRegex());
        assertEquals("/api/v1/payments/.*", samplings.get(1).getUriRegex());
    }
}
