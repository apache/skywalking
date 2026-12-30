/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package org.apache.skywalking.oap.server.receiver.asyncprofiler.provider.handler.stream;

import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilerCollectionResponse;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilerData;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilerMetaData;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilingStatus;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.core.query.type.AsyncProfilerTask;
import org.apache.skywalking.oap.server.core.source.SourceReceiver;
import org.apache.skywalking.oap.server.core.storage.profiling.asyncprofiler.IAsyncProfilerTaskQueryDAO;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class AsyncProfilerFileCollectionObserverTest {

    private final NamingControl namingControl = new NamingControl(70, 70, 150, new EndpointNameGrouping());

    @Test
    public void createTempFileWithLongTaskIdAndPathSensitiveInstanceId() throws Exception {
        String taskId = "task-" + "x".repeat(250);
        IAsyncProfilerTaskQueryDAO taskDAO = mock(IAsyncProfilerTaskQueryDAO.class);
        StreamObserver<AsyncProfilerCollectionResponse> responseObserver = mock(StreamObserver.class);
        SourceReceiver sourceReceiver = mock(SourceReceiver.class);
        when(taskDAO.getById(taskId)).thenReturn(AsyncProfilerTask.builder().id(taskId).build());
        AsyncProfilerFileCollectionObserver observer = new AsyncProfilerFileCollectionObserver(
            taskDAO, responseObserver, sourceReceiver, namingControl, 1024);

        observer.onNext(metadata(taskId, "instance/with/path-sensitive-characters", 10));
        Path tempFile = getTempFile(observer);

        assertNotNull(tempFile);
        assertTrue(Files.exists(tempFile));
        assertTrue(tempFile.getFileName().toString().startsWith("async-profiler-"));
        ArgumentCaptor<AsyncProfilerCollectionResponse> captor =
            ArgumentCaptor.forClass(AsyncProfilerCollectionResponse.class);
        verify(responseObserver).onNext(captor.capture());
        assertEquals(AsyncProfilingStatus.PROFILING_SUCCESS, captor.getValue().getType());

        observer.onError(Status.CANCELLED.asRuntimeException());
        assertFalse(Files.exists(tempFile));
    }

    @Test
    public void rejectContentExceedingDeclaredSizeAndDeleteTempFile() throws Exception {
        IAsyncProfilerTaskQueryDAO taskDAO = mock(IAsyncProfilerTaskQueryDAO.class);
        StreamObserver<AsyncProfilerCollectionResponse> responseObserver = mock(StreamObserver.class);
        SourceReceiver sourceReceiver = mock(SourceReceiver.class);
        when(taskDAO.getById("task-1")).thenReturn(asyncProfilerTask());
        AsyncProfilerFileCollectionObserver observer = new AsyncProfilerFileCollectionObserver(
            taskDAO, responseObserver, sourceReceiver, namingControl, 1024);

        observer.onNext(metadata("task-1", 10));
        Path tempFile = getTempFile(observer);
        assertNotNull(tempFile);
        observer.onNext(content(new byte[500]));
        observer.onCompleted();

        ArgumentCaptor<AsyncProfilerCollectionResponse> captor =
            ArgumentCaptor.forClass(AsyncProfilerCollectionResponse.class);
        verify(responseObserver, times(2)).onNext(captor.capture());
        assertEquals(AsyncProfilingStatus.PROFILING_SUCCESS, captor.getAllValues().get(0).getType());
        assertEquals(AsyncProfilingStatus.TERMINATED_BY_OVERSIZE, captor.getAllValues().get(1).getType());
        assertFalse(Files.exists(tempFile));
        verify(sourceReceiver, never()).receive(any());
        verify(responseObserver).onCompleted();
    }

    @Test
    public void rejectUnknownTaskWithoutNullPointerException() throws Exception {
        IAsyncProfilerTaskQueryDAO taskDAO = mock(IAsyncProfilerTaskQueryDAO.class);
        StreamObserver<AsyncProfilerCollectionResponse> responseObserver = mock(StreamObserver.class);
        SourceReceiver sourceReceiver = mock(SourceReceiver.class);
        when(taskDAO.getById("unknown")).thenReturn(null);
        AsyncProfilerFileCollectionObserver observer = new AsyncProfilerFileCollectionObserver(
            taskDAO, responseObserver, sourceReceiver, namingControl, 1024);

        observer.onNext(metadata("unknown", 10));

        ArgumentCaptor<AsyncProfilerCollectionResponse> captor =
            ArgumentCaptor.forClass(AsyncProfilerCollectionResponse.class);
        verify(responseObserver).onNext(captor.capture());
        assertEquals(AsyncProfilingStatus.EXECUTION_TASK_ERROR, captor.getValue().getType());
        assertNull(getTempFile(observer));
    }

    @Test
    public void ignoreContentBeforeMetadata() {
        IAsyncProfilerTaskQueryDAO taskDAO = mock(IAsyncProfilerTaskQueryDAO.class);
        StreamObserver<AsyncProfilerCollectionResponse> responseObserver = mock(StreamObserver.class);
        SourceReceiver sourceReceiver = mock(SourceReceiver.class);
        AsyncProfilerFileCollectionObserver observer = new AsyncProfilerFileCollectionObserver(
            taskDAO, responseObserver, sourceReceiver, namingControl, 1024);

        observer.onNext(content(new byte[]{1, 2, 3}));
        observer.onCompleted();

        verify(sourceReceiver, never()).receive(any());
        verify(responseObserver).onCompleted();
    }

    @Test
    public void cleanupTempFileOnCancellation() throws Exception {
        IAsyncProfilerTaskQueryDAO taskDAO = mock(IAsyncProfilerTaskQueryDAO.class);
        StreamObserver<AsyncProfilerCollectionResponse> responseObserver = mock(StreamObserver.class);
        SourceReceiver sourceReceiver = mock(SourceReceiver.class);
        when(taskDAO.getById("task-1")).thenReturn(asyncProfilerTask());
        AsyncProfilerFileCollectionObserver observer = new AsyncProfilerFileCollectionObserver(
            taskDAO, responseObserver, sourceReceiver, namingControl, 1024);

        observer.onNext(metadata("task-1", 10));
        Path tempFile = getTempFile(observer);
        observer.onError(Status.CANCELLED.asRuntimeException());

        assertFalse(Files.exists(tempFile));
        assertNull(getField(observer, "fileOutputStream"));
    }

    @Test
    public void cleanupTempFileWhenParsingFails() throws Exception {
        IAsyncProfilerTaskQueryDAO taskDAO = mock(IAsyncProfilerTaskQueryDAO.class);
        StreamObserver<AsyncProfilerCollectionResponse> responseObserver = mock(StreamObserver.class);
        SourceReceiver sourceReceiver = mock(SourceReceiver.class);
        when(taskDAO.getById("task-1")).thenReturn(asyncProfilerTask());
        AsyncProfilerFileCollectionObserver observer = new AsyncProfilerFileCollectionObserver(
            taskDAO, responseObserver, sourceReceiver, namingControl, 1024);

        observer.onNext(metadata("task-1", 5));
        Path tempFile = getTempFile(observer);
        observer.onNext(content(new byte[]{1, 2, 3, 4, 5}));
        observer.onCompleted();

        assertFalse(Files.exists(tempFile));
        verify(sourceReceiver, never()).receive(any());
    }

    private static AsyncProfilerTask asyncProfilerTask() {
        return AsyncProfilerTask.builder().id("task-1").build();
    }

    private static AsyncProfilerData metadata(String taskId, int contentSize) {
        return metadata(taskId, "instance", contentSize);
    }

    private static AsyncProfilerData metadata(String taskId, String instanceId, int contentSize) {
        return AsyncProfilerData.newBuilder()
                                .setMetaData(AsyncProfilerMetaData.newBuilder()
                                                                  .setService("service")
                                                                  .setServiceInstance(instanceId)
                                                                  .setTaskId(taskId)
                                                                  .setType(AsyncProfilingStatus.PROFILING_SUCCESS)
                                                                  .setContentSize(contentSize)
                                                                  .build())
                                .build();
    }

    private static AsyncProfilerData content(byte[] content) {
        return AsyncProfilerData.newBuilder().setContent(ByteString.copyFrom(content)).build();
    }

    private static Path getTempFile(AsyncProfilerFileCollectionObserver observer) throws Exception {
        return getField(observer, "tempFile");
    }

    @SuppressWarnings("unchecked")
    private static <T> T getField(Object target, String fieldName) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return (T) field.get(target);
    }
}
