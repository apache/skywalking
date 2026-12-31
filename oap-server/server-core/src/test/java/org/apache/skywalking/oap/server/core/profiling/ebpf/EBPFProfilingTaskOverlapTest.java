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

package org.apache.skywalking.oap.server.core.profiling.ebpf;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.server.core.analysis.worker.NoneStreamProcessor;
import org.apache.skywalking.oap.server.core.profiling.ebpf.storage.EBPFProfilingTargetType;
import org.apache.skywalking.oap.server.core.profiling.ebpf.storage.EBPFProfilingTaskRecord;
import org.apache.skywalking.oap.server.core.profiling.ebpf.storage.EBPFProfilingTriggerType;
import org.apache.skywalking.oap.server.core.query.input.EBPFProfilingTaskFixedTimeCreationRequest;
import org.apache.skywalking.oap.server.core.query.type.EBPFProfilingTaskCreationResult;
import org.apache.skywalking.oap.server.core.storage.StorageModule;
import org.apache.skywalking.oap.server.core.storage.profiling.ebpf.IEBPFProfilingTaskDAO;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The rover stops the running task of a process when it gets another one with the same target type.
 */
class EBPFProfilingTaskOverlapTest {
    private static final String SERVICE_ID = "Y2hlY2tvdXQ=.1";
    private static final String OTHER_SERVICE_ID = "cGF5bWVudA==.1";
    private static final long NOON = 1_798_632_000_000L;

    private final List<EBPFProfilingTaskRecord> tasks = new ArrayList<>();
    private final ModuleManager moduleManager = mock(ModuleManager.class);
    private final NoneStreamProcessor processor = mock(NoneStreamProcessor.class);

    @BeforeEach
    void setUp() {
        final ModuleProviderHolder providerHolder = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder serviceHolder = mock(ModuleServiceHolder.class);
        when(moduleManager.find(StorageModule.NAME)).thenReturn(providerHolder);
        when(providerHolder.provider()).thenReturn(serviceHolder);
        when(serviceHolder.getService(IEBPFProfilingTaskDAO.class)).thenReturn(new TaskDAO());
    }

    @Test
    void refusesATaskWhileAnotherOneRuns() throws Exception {
        addTask(SERVICE_ID, EBPFProfilingTargetType.ON_CPU, minutes(0), 600);

        assertRefused(create(EBPFProfilingTargetType.ON_CPU, minutes(5), 600));
        assertRefused(create(EBPFProfilingTargetType.ON_CPU, minutes(5), 60));
        assertRefused(create(EBPFProfilingTargetType.ON_CPU, minutes(0), 600));
    }

    @Test
    void refusesATaskThatStillRunsWhenAnotherOneStarts() throws Exception {
        addTask(SERVICE_ID, EBPFProfilingTargetType.ON_CPU, minutes(10), 60);

        assertRefused(create(EBPFProfilingTargetType.ON_CPU, minutes(5), 301));
        assertRefused(create(EBPFProfilingTargetType.ON_CPU, minutes(5), 3600));
    }

    @Test
    void refusesATaskThatOverlapsOnlyOneOfTheOthers() throws Exception {
        addTask(SERVICE_ID, EBPFProfilingTargetType.ON_CPU, minutes(0), 3600);
        addTask(SERVICE_ID, EBPFProfilingTargetType.ON_CPU, minutes(120), 60);

        assertRefused(create(EBPFProfilingTargetType.ON_CPU, minutes(30), 60));
    }

    @Test
    void acceptsATaskBeforeAndAfterAnotherOne() throws Exception {
        addTask(SERVICE_ID, EBPFProfilingTargetType.ON_CPU, minutes(10), 600);

        assertAccepted(create(EBPFProfilingTargetType.ON_CPU, minutes(0), 600));
        assertAccepted(create(EBPFProfilingTargetType.ON_CPU, minutes(20), 600));
    }

    @Test
    void acceptsATaskOfAnotherTargetTypeOrService() throws Exception {
        addTask(SERVICE_ID, EBPFProfilingTargetType.OFF_CPU, minutes(0), 600);
        addTask(OTHER_SERVICE_ID, EBPFProfilingTargetType.ON_CPU, minutes(0), 600);

        assertAccepted(create(EBPFProfilingTargetType.ON_CPU, minutes(5), 600));
    }

    private static long minutes(final int minutes) {
        return NOON + TimeUnit.MINUTES.toMillis(minutes);
    }

    private void addTask(final String serviceId, final EBPFProfilingTargetType targetType, final long startTime,
                         final int durationSeconds) {
        final EBPFProfilingTaskRecord task = new EBPFProfilingTaskRecord();
        task.setServiceId(serviceId);
        task.setTargetType(targetType.value());
        task.setTriggerType(EBPFProfilingTriggerType.FIXED_TIME.value());
        task.setStartTime(startTime);
        task.setFixedTriggerDuration(durationSeconds);
        tasks.add(task);
    }

    private EBPFProfilingTaskCreationResult create(final EBPFProfilingTargetType targetType, final long startTime,
                                                   final int durationSeconds) throws Exception {
        try (MockedStatic<NoneStreamProcessor> mocked = mockStatic(NoneStreamProcessor.class)) {
            mocked.when(NoneStreamProcessor::getInstance).thenReturn(processor);
            return new EBPFProfilingMutationService(moduleManager).createTask(
                new EBPFProfilingTaskFixedTimeCreationRequest(
                    SERVICE_ID, null, startTime, durationSeconds, targetType));
        }
    }

    private void assertRefused(final EBPFProfilingTaskCreationResult result) {
        assertFalse(result.isStatus());
        assertEquals("Task's time range overlaps with other tasks", result.getErrorReason());
        verify(processor, never()).in(any());
    }

    private static void assertAccepted(final EBPFProfilingTaskCreationResult result) {
        assertTrue(result.isStatus(), result.getErrorReason());
    }

    /**
     * Filters the tasks as the storages do.
     */
    private class TaskDAO implements IEBPFProfilingTaskDAO {
        @Override
        public List<EBPFProfilingTaskRecord> queryTasksByTargets(final String serviceId, final String serviceInstanceId,
                                                                 final List<EBPFProfilingTargetType> targetTypes,
                                                                 final EBPFProfilingTriggerType triggerType,
                                                                 final long taskStartTime,
                                                                 final long latestUpdateTime) {
            return tasks.stream()
                        .filter(task -> task.getServiceId().equals(serviceId))
                        .filter(task -> targetTypes.contains(EBPFProfilingTargetType.valueOf(task.getTargetType())))
                        .filter(task -> task.getTriggerType() == triggerType.value())
                        .filter(task -> taskStartTime <= 0 || task.getStartTime() >= taskStartTime)
                        .collect(Collectors.toList());
        }

        @Override
        public List<EBPFProfilingTaskRecord> queryTasksByServices(final List<String> serviceIdList,
                                                                  final EBPFProfilingTriggerType triggerType,
                                                                  final long taskStartTime,
                                                                  final long latestUpdateTime) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<EBPFProfilingTaskRecord> getTaskRecord(final String id) {
            throw new UnsupportedOperationException();
        }
    }
}
