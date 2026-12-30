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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.grpc.stub.StreamObserver;
import org.apache.skywalking.apm.network.common.v3.Command;
import org.apache.skywalking.apm.network.common.v3.Commands;
import org.apache.skywalking.apm.network.common.v3.KeyStringValuePair;
import org.apache.skywalking.apm.network.ebpf.profiling.v3.ContinuousOnCPUProfilingTask;
import org.apache.skywalking.apm.network.ebpf.profiling.v3.ContinuousProfilingPolicyQuery;
import org.apache.skywalking.apm.network.ebpf.profiling.v3.ContinuousProfilingReport;
import org.apache.skywalking.apm.network.ebpf.profiling.v3.ContinuousProfilingServicePolicyQuery;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.analysis.config.NoneStream;
import org.apache.skywalking.oap.server.core.analysis.worker.NoneStreamProcessor;
import org.apache.skywalking.oap.server.core.command.CommandService;
import org.apache.skywalking.oap.server.core.profiling.continuous.storage.ContinuousProfilingPolicy;
import org.apache.skywalking.oap.server.core.profiling.ebpf.storage.EBPFProfilingTaskRecord;
import org.apache.skywalking.oap.server.core.storage.StorageModule;
import org.apache.skywalking.oap.server.core.storage.profiling.continuous.IContinuousProfilingPolicyDAO;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.receiver.ebpf.provider.EBPFReceiverModuleConfig;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ContinuousProfilingServiceHandlerTest {
    private static final String SERVICE = "checkout";
    private static final String SERVICE_ID = IDManager.ServiceID.buildId(SERVICE, true);

    /**
     * The task model has minute downsampling, and Elasticsearch writes a task into the daily index of its time bucket,
     * which the TTL deletes with its day.
     */
    @Test
    @SuppressWarnings("unchecked")
    public void storesATriggeredTaskInTheMinuteItIsTriggeredIn() {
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
        final long before;
        final long after;
        try (MockedStatic<NoneStreamProcessor> processor = mockStatic(NoneStreamProcessor.class)) {
            processor.when(NoneStreamProcessor::getInstance).thenReturn(tasks);
            before = System.currentTimeMillis();
            handler.reportProfilingTask(
                ContinuousProfilingReport.newBuilder()
                                         .setServiceName("checkout")
                                         .setInstanceName("checkout-1")
                                         .setProcessName("checkout")
                                         .setDuration(60)
                                         .setOnCPU(ContinuousOnCPUProfilingTask.newBuilder())
                                         .build(),
                mock(StreamObserver.class));
            after = System.currentTimeMillis();
        }

        final ArgumentCaptor<NoneStream> written = ArgumentCaptor.forClass(NoneStream.class);
        verify(tasks).in(written.capture());
        final EBPFProfilingTaskRecord task = (EBPFProfilingTaskRecord) written.getValue();
        assertTrue(task.getCreateTime() >= before && task.getCreateTime() <= after,
                   "created at " + task.getCreateTime());
        assertEquals(TimeBucket.getMinuteTimeBucket(task.getCreateTime()), task.getTimeBucket());
    }

    /**
     * Each node runs its own rover, and the rovers of one service share the cached policy.
     */
    @Test
    public void sendsACachedPolicyToEveryRoverWithoutIt() throws IOException {
        final List<List<String>> storageQueries = new ArrayList<>();
        final ContinuousProfilingServiceHandler handler = handlerWithStoredPolicies(List.of(policy("v1")), storageQueries);

        assertEquals(Map.of(SERVICE, "v1"), queryPolicyUpdates(handler, ""));
        assertEquals(Map.of(SERVICE, "v1"), queryPolicyUpdates(handler, ""));
        assertEquals(Map.of(SERVICE, "v1"), queryPolicyUpdates(handler, "v0"));
        assertEquals(Map.of(), queryPolicyUpdates(handler, "v1"));

        assertEquals(List.of(List.of(SERVICE_ID)), storageQueries);
    }

    /**
     * An empty UUID makes the rover drop the policy it has.
     */
    @Test
    public void clearsThePolicyOfARoverWhenTheServiceIsCachedWithoutOne() throws IOException {
        final List<List<String>> storageQueries = new ArrayList<>();
        final ContinuousProfilingServiceHandler handler = handlerWithStoredPolicies(List.of(), storageQueries);

        assertEquals(Map.of(), queryPolicyUpdates(handler, ""));
        assertEquals(Map.of(SERVICE, ""), queryPolicyUpdates(handler, "v0"));
        assertEquals(Map.of(), queryPolicyUpdates(handler, ""));

        assertEquals(List.of(List.of(SERVICE_ID)), storageQueries);
    }

    /**
     * A failed read doesn't tell whether the service has a policy, so it must be neither sent nor cached as "no policy".
     */
    @Test
    public void keepsThePolicyOfARoverWhenTheReadFails() throws IOException {
        final IContinuousProfilingPolicyDAO policyDAO = mock(IContinuousProfilingPolicyDAO.class);
        when(policyDAO.queryPolicies(anyList())).thenThrow(new IOException("the storage is down"))
                                                .thenReturn(List.of(policy("v1")));
        final ContinuousProfilingServiceHandler handler = handlerWithStorage(policyDAO);

        assertEquals(Map.of(), queryPolicyUpdates(handler, "v1"));

        assertEquals(Map.of(SERVICE, "v1"), queryPolicyUpdates(handler, ""));
        assertEquals(Map.of(), queryPolicyUpdates(handler, "v1"));
        verify(policyDAO, times(2)).queryPolicies(anyList());
    }

    private static ContinuousProfilingPolicy policy(final String uuid) {
        final ContinuousProfilingPolicy policy = new ContinuousProfilingPolicy();
        policy.setServiceId(SERVICE_ID);
        policy.setUuid(uuid);
        policy.setConfigurationJson("{}");
        return policy;
    }

    private static ContinuousProfilingServiceHandler handlerWithStoredPolicies(
        final List<ContinuousProfilingPolicy> policies, final List<List<String>> storageQueries) throws IOException {
        final IContinuousProfilingPolicyDAO policyDAO = mock(IContinuousProfilingPolicyDAO.class);
        when(policyDAO.queryPolicies(anyList())).thenAnswer(invocation -> {
            // A copy, as the handler changes the list after the query.
            storageQueries.add(new ArrayList<>(invocation.<List<String>>getArgument(0)));
            return policies;
        });
        return handlerWithStorage(policyDAO);
    }

    private static ContinuousProfilingServiceHandler handlerWithStorage(final IContinuousProfilingPolicyDAO policyDAO) {
        final ModuleManager moduleManager = mock(ModuleManager.class);
        final ModuleProviderHolder storage = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder storageServices = mock(ModuleServiceHolder.class);
        when(moduleManager.find(StorageModule.NAME)).thenReturn(storage);
        when(storage.provider()).thenReturn(storageServices);
        when(storageServices.getService(IContinuousProfilingPolicyDAO.class)).thenReturn(policyDAO);
        final ModuleProviderHolder core = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder coreServices = mock(ModuleServiceHolder.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(core);
        when(core.provider()).thenReturn(coreServices);
        when(coreServices.getService(CommandService.class)).thenReturn(new CommandService(moduleManager));
        return new ContinuousProfilingServiceHandler(moduleManager, new EBPFReceiverModuleConfig());
    }

    /**
     * @param uuid the UUID of the policy the rover has, empty when it has none
     * @return the UUIDs of the policies sent to the rover, by service name
     */
    @SuppressWarnings("unchecked")
    private static Map<String, String> queryPolicyUpdates(final ContinuousProfilingServiceHandler handler,
                                                          final String uuid) {
        final StreamObserver<Commands> rover = mock(StreamObserver.class);
        handler.queryPolicies(
            ContinuousProfilingPolicyQuery.newBuilder()
                                          .addPolicies(ContinuousProfilingServicePolicyQuery.newBuilder()
                                                                                            .setServiceName(SERVICE)
                                                                                            .setUuid(uuid))
                                          .build(),
            rover);
        final ArgumentCaptor<Commands> sent = ArgumentCaptor.forClass(Commands.class);
        verify(rover).onNext(sent.capture());
        verify(rover).onCompleted();

        final Map<String, String> updates = new HashMap<>();
        for (final Command command : sent.getValue().getCommandsList()) {
            for (final KeyStringValuePair arg : command.getArgsList()) {
                if (!"ServiceWithPolicyJSON".equals(arg.getKey())) {
                    continue;
                }
                JsonParser.parseString(arg.getValue()).getAsJsonArray().forEach(element -> {
                    final JsonObject policy = element.getAsJsonObject();
                    updates.put(policy.get("ServiceName").getAsString(), policy.get("UUID").getAsString());
                });
            }
        }
        return updates;
    }
}
