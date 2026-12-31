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

package org.apache.skywalking.oap.server.receiver.pprof.provider.handler.stream;

import com.google.perftools.profiles.ProfileProto;
import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;
import org.apache.skywalking.apm.network.pprof.v10.PprofCollectionResponse;
import org.apache.skywalking.apm.network.pprof.v10.PprofData;
import org.apache.skywalking.apm.network.pprof.v10.PprofMetaData;
import org.apache.skywalking.apm.network.pprof.v10.PprofProfilingStatus;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.core.query.type.PprofEventType;
import org.apache.skywalking.oap.server.core.query.type.PprofTask;
import org.apache.skywalking.oap.server.core.source.SourceReceiver;
import org.apache.skywalking.oap.server.core.storage.profiling.pprof.IPprofTaskQueryDAO;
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

public class PprofFileCollectionObserverTest {

    private final NamingControl namingControl = new NamingControl(70, 70, 150, new EndpointNameGrouping());

    @Test
    public void createTempFileWithLongTaskIdAndPathSensitiveInstanceId() throws Exception {
        String taskId = "task-" + "x".repeat(250);
        IPprofTaskQueryDAO taskDAO = mock(IPprofTaskQueryDAO.class);
        StreamObserver<PprofCollectionResponse> responseObserver = mock(StreamObserver.class);
        SourceReceiver sourceReceiver = mock(SourceReceiver.class);
        when(taskDAO.getById(taskId)).thenReturn(PprofTask.builder().id(taskId).events(PprofEventType.CPU).build());
        PprofFileCollectionObserver observer = new PprofFileCollectionObserver(
            taskDAO, responseObserver, sourceReceiver, namingControl, 1024);

        observer.onNext(metadata(taskId, "instance/with/path-sensitive-characters", 10));
        Path tempFile = getTempFile(observer);

        assertNotNull(tempFile);
        assertTrue(Files.exists(tempFile));
        assertTrue(tempFile.getFileName().toString().startsWith("pprof-"));
        ArgumentCaptor<PprofCollectionResponse> captor = ArgumentCaptor.forClass(PprofCollectionResponse.class);
        verify(responseObserver).onNext(captor.capture());
        assertEquals(PprofProfilingStatus.PPROF_PROFILING_SUCCESS, captor.getValue().getStatus());

        observer.onError(Status.CANCELLED.asRuntimeException());
        assertFalse(Files.exists(tempFile));
    }

    @Test
    public void parseValidProfileAndDeleteTempFile() throws Exception {
        IPprofTaskQueryDAO taskDAO = mock(IPprofTaskQueryDAO.class);
        StreamObserver<PprofCollectionResponse> responseObserver = mock(StreamObserver.class);
        SourceReceiver sourceReceiver = mock(SourceReceiver.class);
        when(taskDAO.getById("task-1")).thenReturn(pprofTask());
        PprofFileCollectionObserver observer = new PprofFileCollectionObserver(
            taskDAO, responseObserver, sourceReceiver, namingControl, 1024);

        byte[] content = gzip(ProfileProto.Profile.newBuilder().addStringTable("").build().toByteArray());
        observer.onNext(metadata("task-1", content.length));
        Path tempFile = getTempFile(observer);
        assertNotNull(tempFile);
        observer.onNext(content(content));
        observer.onCompleted();

        verify(sourceReceiver).receive(any());
        verify(responseObserver).onCompleted();
        assertFalse(Files.exists(tempFile));
    }

    @Test
    public void rejectContentExceedingDeclaredSizeAndDeleteTempFile() throws Exception {
        IPprofTaskQueryDAO taskDAO = mock(IPprofTaskQueryDAO.class);
        StreamObserver<PprofCollectionResponse> responseObserver = mock(StreamObserver.class);
        SourceReceiver sourceReceiver = mock(SourceReceiver.class);
        when(taskDAO.getById("task-1")).thenReturn(pprofTask());
        PprofFileCollectionObserver observer = new PprofFileCollectionObserver(
            taskDAO, responseObserver, sourceReceiver, namingControl, 1024);

        observer.onNext(metadata("task-1", 10));
        Path tempFile = getTempFile(observer);
        observer.onNext(content(new byte[500]));
        observer.onCompleted();

        ArgumentCaptor<PprofCollectionResponse> captor = ArgumentCaptor.forClass(PprofCollectionResponse.class);
        verify(responseObserver, times(2)).onNext(captor.capture());
        assertEquals(PprofProfilingStatus.PPROF_PROFILING_SUCCESS, captor.getAllValues().get(0).getStatus());
        assertEquals(PprofProfilingStatus.PPROF_TERMINATED_BY_OVERSIZE, captor.getAllValues().get(1).getStatus());
        assertFalse(Files.exists(tempFile));
        verify(sourceReceiver, never()).receive(any());
        verify(responseObserver).onCompleted();
    }

    @Test
    public void rejectUnknownTaskWithoutNullPointerException() throws Exception {
        IPprofTaskQueryDAO taskDAO = mock(IPprofTaskQueryDAO.class);
        StreamObserver<PprofCollectionResponse> responseObserver = mock(StreamObserver.class);
        SourceReceiver sourceReceiver = mock(SourceReceiver.class);
        when(taskDAO.getById("unknown")).thenReturn(null);
        PprofFileCollectionObserver observer = new PprofFileCollectionObserver(
            taskDAO, responseObserver, sourceReceiver, namingControl, 1024);

        observer.onNext(metadata("unknown", 10));

        ArgumentCaptor<PprofCollectionResponse> captor = ArgumentCaptor.forClass(PprofCollectionResponse.class);
        verify(responseObserver).onNext(captor.capture());
        assertEquals(PprofProfilingStatus.PPROF_EXECUTION_TASK_ERROR, captor.getValue().getStatus());
        assertNull(getTempFile(observer));
    }

    @Test
    public void ignoreContentBeforeMetadata() {
        IPprofTaskQueryDAO taskDAO = mock(IPprofTaskQueryDAO.class);
        StreamObserver<PprofCollectionResponse> responseObserver = mock(StreamObserver.class);
        SourceReceiver sourceReceiver = mock(SourceReceiver.class);
        PprofFileCollectionObserver observer = new PprofFileCollectionObserver(
            taskDAO, responseObserver, sourceReceiver, namingControl, 1024);

        observer.onNext(content(new byte[]{1, 2, 3}));
        observer.onCompleted();

        verify(sourceReceiver, never()).receive(any());
        verify(responseObserver).onCompleted();
    }

    @Test
    public void cleanupTempFileOnCancellation() throws Exception {
        IPprofTaskQueryDAO taskDAO = mock(IPprofTaskQueryDAO.class);
        StreamObserver<PprofCollectionResponse> responseObserver = mock(StreamObserver.class);
        SourceReceiver sourceReceiver = mock(SourceReceiver.class);
        when(taskDAO.getById("task-1")).thenReturn(pprofTask());
        PprofFileCollectionObserver observer = new PprofFileCollectionObserver(
            taskDAO, responseObserver, sourceReceiver, namingControl, 1024);

        observer.onNext(metadata("task-1", 10));
        Path tempFile = getTempFile(observer);
        observer.onError(Status.CANCELLED.asRuntimeException());

        assertFalse(Files.exists(tempFile));
        assertNull(getField(observer, "fileOutputStream"));
    }

    @Test
    public void cleanupTempFileWhenParsingFails() throws Exception {
        IPprofTaskQueryDAO taskDAO = mock(IPprofTaskQueryDAO.class);
        StreamObserver<PprofCollectionResponse> responseObserver = mock(StreamObserver.class);
        SourceReceiver sourceReceiver = mock(SourceReceiver.class);
        when(taskDAO.getById("task-1")).thenReturn(pprofTask());
        PprofFileCollectionObserver observer = new PprofFileCollectionObserver(
            taskDAO, responseObserver, sourceReceiver, namingControl, 1024);

        observer.onNext(metadata("task-1", 5));
        Path tempFile = getTempFile(observer);
        observer.onNext(content(new byte[]{1, 2, 3, 4, 5}));
        observer.onCompleted();

        assertFalse(Files.exists(tempFile));
        verify(sourceReceiver, never()).receive(any());
    }

    private static PprofTask pprofTask() {
        return PprofTask.builder().id("task-1").events(PprofEventType.CPU).build();
    }

    private static PprofData metadata(String taskId, int contentSize) {
        return metadata(taskId, "instance", contentSize);
    }

    private static PprofData metadata(String taskId, String instanceId, int contentSize) {
        return PprofData.newBuilder()
                        .setMetadata(PprofMetaData.newBuilder()
                                                  .setService("service")
                                                  .setServiceInstance(instanceId)
                                                  .setTaskId(taskId)
                                                  .setType(PprofProfilingStatus.PPROF_PROFILING_SUCCESS)
                                                  .setContentSize(contentSize)
                                                  .build())
                        .build();
    }

    private static PprofData content(byte[] content) {
        return PprofData.newBuilder().setContent(ByteString.copyFrom(content)).build();
    }

    private static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
            gzip.write(data);
        }
        return output.toByteArray();
    }

    private static Path getTempFile(PprofFileCollectionObserver observer) throws Exception {
        return getField(observer, "tempFile");
    }

    @SuppressWarnings("unchecked")
    private static <T> T getField(Object target, String fieldName) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return (T) field.get(target);
    }
}
