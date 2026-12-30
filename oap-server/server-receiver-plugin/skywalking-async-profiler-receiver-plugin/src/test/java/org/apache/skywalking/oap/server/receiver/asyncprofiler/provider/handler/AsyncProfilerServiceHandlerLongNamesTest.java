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

package org.apache.skywalking.oap.server.receiver.asyncprofiler.provider.handler;

import io.grpc.stub.StreamObserver;
import java.util.List;
import org.apache.skywalking.apm.network.common.v3.Commands;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilerCollectionResponse;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilerData;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilerMetaData;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilerTaskCommandQuery;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilingStatus;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.analysis.worker.RecordStreamProcessor;
import org.apache.skywalking.oap.server.core.cache.AsyncProfilerTaskCache;
import org.apache.skywalking.oap.server.core.command.CommandService;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.core.profiling.asyncprofiler.storage.AsyncProfilerTaskLogRecord;
import org.apache.skywalking.oap.server.core.query.type.AsyncProfilerEventType;
import org.apache.skywalking.oap.server.core.query.type.AsyncProfilerTask;
import org.apache.skywalking.oap.server.core.storage.StorageModule;
import org.apache.skywalking.oap.server.core.storage.profiling.asyncprofiler.IAsyncProfilerTaskQueryDAO;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The service and the instance are registered, and the task is created, under the names cut to the length limit.
 */
public class AsyncProfilerServiceHandlerLongNamesTest {
    private static final int MAX_LENGTH = 10;
    private static final String SERVICE_ID = IDManager.ServiceID.buildId("checkout-s", true);
    private static final String INSTANCE_ID = IDManager.ServiceInstanceID.buildId(SERVICE_ID, "pod-123456");
    private static final AsyncProfilerTask TASK = AsyncProfilerTask.builder()
                                                                   .id("task-1")
                                                                   .serviceInstanceIds(List.of(INSTANCE_ID))
                                                                   .createTime(1)
                                                                   .events(List.of(AsyncProfilerEventType.CPU))
                                                                   .build();

    private final AsyncProfilerTaskCache taskCache = mock(AsyncProfilerTaskCache.class);
    private final IAsyncProfilerTaskQueryDAO taskDAO = mock(IAsyncProfilerTaskQueryDAO.class);
    private final ModuleManager moduleManager = mock(ModuleManager.class);

    @BeforeEach
    public void setUp() {
        final ModuleServiceHolder core = mockModule(CoreModule.NAME);
        when(core.getService(AsyncProfilerTaskCache.class)).thenReturn(taskCache);
        when(core.getService(CommandService.class)).thenReturn(new CommandService(moduleManager));
        when(core.getService(NamingControl.class)).thenReturn(
            new NamingControl(MAX_LENGTH, MAX_LENGTH, MAX_LENGTH, new EndpointNameGrouping()));
        final ModuleServiceHolder storage = mockModule(StorageModule.NAME);
        when(storage.getService(IAsyncProfilerTaskQueryDAO.class)).thenReturn(taskDAO);
    }

    @Test
    public void sendTheTask() {
        when(taskCache.getAsyncProfilerTask(SERVICE_ID)).thenReturn(TASK);
        final StreamObserver<Commands> responseObserver = mockResponseObserver();

        assertEquals(INSTANCE_ID, instanceOfTheTaskLog(() -> handler(false).getAsyncProfilerTaskCommands(
            AsyncProfilerTaskCommandQuery.newBuilder()
                                         .setService("checkout-service")
                                         .setServiceInstance("pod-1234567890")
                                         .build(),
            responseObserver
        )));

        final ArgumentCaptor<Commands> commands = ArgumentCaptor.forClass(Commands.class);
        verify(responseObserver).onNext(commands.capture());
        assertEquals(1, commands.getValue().getCommandsCount());
    }

    @ParameterizedTest(name = "memoryParserEnabled: {0}")
    @ValueSource(booleans = {true, false})
    public void logTheUpload(final boolean memoryParserEnabled) throws Exception {
        when(taskDAO.getById("task-1")).thenReturn(TASK);
        final StreamObserver<AsyncProfilerCollectionResponse> responseObserver = mockResponseObserver();
        final StreamObserver<AsyncProfilerData> upload = handler(memoryParserEnabled).collect(responseObserver);

        assertEquals(INSTANCE_ID, instanceOfTheTaskLog(() -> upload.onNext(
            AsyncProfilerData.newBuilder()
                             .setMetaData(AsyncProfilerMetaData.newBuilder()
                                                               .setService("checkout-service")
                                                               .setServiceInstance("pod-1234567890")
                                                               .setTaskId("task-1")
                                                               .setType(AsyncProfilingStatus.EXECUTION_TASK_ERROR))
                             .build()
        )));
    }

    private AsyncProfilerServiceHandler handler(final boolean memoryParserEnabled) {
        return new AsyncProfilerServiceHandler(moduleManager, 1024, memoryParserEnabled);
    }

    private ModuleServiceHolder mockModule(final String name) {
        final ModuleProviderHolder provider = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        when(moduleManager.find(name)).thenReturn(provider);
        when(provider.provider()).thenReturn(services);
        return services;
    }

    @SuppressWarnings("unchecked")
    private static <T> StreamObserver<T> mockResponseObserver() {
        return mock(StreamObserver.class);
    }

    private static String instanceOfTheTaskLog(final Runnable request) {
        final RecordStreamProcessor processor = mock(RecordStreamProcessor.class);
        try (MockedStatic<RecordStreamProcessor> mocked = mockStatic(RecordStreamProcessor.class)) {
            mocked.when(RecordStreamProcessor::getInstance).thenReturn(processor);
            request.run();
        }
        final ArgumentCaptor<AsyncProfilerTaskLogRecord> log =
            ArgumentCaptor.forClass(AsyncProfilerTaskLogRecord.class);
        verify(processor).in(log.capture());
        return log.getValue().getInstanceId();
    }
}
