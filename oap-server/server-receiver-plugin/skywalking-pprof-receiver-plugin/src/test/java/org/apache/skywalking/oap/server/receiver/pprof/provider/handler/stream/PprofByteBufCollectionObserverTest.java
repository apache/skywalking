/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import org.apache.skywalking.apm.network.pprof.v10.PprofCollectionResponse;
import org.apache.skywalking.apm.network.pprof.v10.PprofData;
import org.apache.skywalking.apm.network.pprof.v10.PprofMetaData;
import org.apache.skywalking.apm.network.pprof.v10.PprofProfilingStatus;
import org.apache.skywalking.oap.server.core.analysis.worker.RecordStreamProcessor;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.core.profiling.pprof.storage.PprofTaskLogRecord;
import org.apache.skywalking.oap.server.core.query.type.PprofEventType;
import org.apache.skywalking.oap.server.core.query.type.PprofTask;
import org.apache.skywalking.oap.server.core.query.type.PprofTaskLogOperationType;
import org.apache.skywalking.oap.server.core.source.PprofProfilingData;
import org.apache.skywalking.oap.server.core.source.SourceReceiver;
import org.apache.skywalking.oap.server.core.storage.profiling.pprof.IPprofTaskQueryDAO;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

class PprofByteBufCollectionObserverTest {
    private final NamingControl namingControl = new NamingControl(70, 70, 150, new EndpointNameGrouping());
    private IPprofTaskQueryDAO taskDAO;
    private RecordingObserver responseObserver;
    private SourceReceiver sourceReceiver;
    private PprofByteBufCollectionObserver observer;

    @BeforeEach
    void setUp() throws Exception {
        taskDAO = Mockito.mock(IPprofTaskQueryDAO.class);
        responseObserver = new RecordingObserver();
        sourceReceiver = Mockito.mock(SourceReceiver.class);
        PprofTask task = PprofTask.builder().id("task-1").events(PprofEventType.CPU).build();
        Mockito.when(taskDAO.getById("task-1")).thenReturn(task);
        observer = new PprofByteBufCollectionObserver(taskDAO, responseObserver, sourceReceiver, namingControl, 1024);
    }

    @Test
    void acceptsContentSplitIntoChunksMatchingDeclaredSize() throws Exception {
        byte[] payload = gzip(ProfileProto.Profile.newBuilder().addStringTable("").build().toByteArray());
        observer.onNext(metadata("task-1", payload.length));
        observer.onNext(content(Arrays.copyOfRange(payload, 0, payload.length / 3)));
        observer.onNext(content(Arrays.copyOfRange(payload, payload.length / 3, payload.length * 2 / 3)));
        observer.onNext(content(Arrays.copyOfRange(payload, payload.length * 2 / 3, payload.length)));
        observer.onCompleted();

        Assertions.assertEquals(1, responseObserver.responses.size());
        Assertions.assertEquals(
            PprofProfilingStatus.PPROF_PROFILING_SUCCESS, responseObserver.responses.get(0).getStatus());
        Assertions.assertNull(responseObserver.error);
        Assertions.assertEquals(1, responseObserver.completedCount);
        ArgumentCaptor<PprofProfilingData> dataCaptor = ArgumentCaptor.forClass(PprofProfilingData.class);
        Mockito.verify(sourceReceiver).receive(dataCaptor.capture());
        Assertions.assertEquals("task-1", dataCaptor.getValue().getTaskId());
        Assertions.assertEquals(PprofEventType.CPU, dataCaptor.getValue().getEventType());
    }

    @Test
    void rejectsUnknownTaskBeforeAllocatingBuffer() {
        observer.onNext(metadata("missing", 1024));
        observer.onNext(content(ByteString.copyFromUtf8("abc")));
        observer.onCompleted();

        Assertions.assertEquals(1, responseObserver.responses.size());
        Assertions.assertEquals(PprofProfilingStatus.PPROF_EXECUTION_TASK_ERROR, responseObserver.responses.get(0).getStatus());
        Assertions.assertNull(responseObserver.error);
        Assertions.assertEquals(1, responseObserver.completedCount);
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    @Test
    void rejectsEmptyTaskIdWithoutQueryingDao() throws Exception {
        Mockito.when(taskDAO.getById(Mockito.anyString())).thenReturn(
            PprofTask.builder().id("task-1").events(PprofEventType.CPU).build());
        observer.onNext(metadata("", 4));
        observer.onNext(content(new byte[] {1, 2, 3, 4}));
        observer.onCompleted();

        Assertions.assertEquals(1, responseObserver.responses.size());
        Assertions.assertEquals(PprofProfilingStatus.PPROF_EXECUTION_TASK_ERROR, responseObserver.responses.get(0).getStatus());
        Assertions.assertNull(responseObserver.error);
        Assertions.assertEquals(1, responseObserver.completedCount);
        Mockito.verify(taskDAO, Mockito.never()).getById(Mockito.anyString());
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    @Test
    void rejectsNegativeContentSize() {
        observer.onNext(metadata("task-1", -1));
        observer.onCompleted();

        Assertions.assertEquals(1, responseObserver.responses.size());
        Assertions.assertEquals(PprofProfilingStatus.PPROF_EXECUTION_TASK_ERROR, responseObserver.responses.get(0).getStatus());
        Assertions.assertNull(responseObserver.error);
        Assertions.assertEquals(1, responseObserver.completedCount);
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    @Test
    void rejectsContentBeforeMetadata() {
        observer.onNext(content(ByteString.copyFromUtf8("abc")));

        Assertions.assertNotNull(responseObserver.error);
        Assertions.assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(responseObserver.error).getCode());
    }

    @Test
    void rejectsContentLargerThanDeclaredSize() {
        ArgumentCaptor<PprofTaskLogRecord> logCaptor = ArgumentCaptor.forClass(PprofTaskLogRecord.class);
        RecordStreamProcessor processor = Mockito.mock(RecordStreamProcessor.class);
        try (MockedStatic<RecordStreamProcessor> mocked = Mockito.mockStatic(RecordStreamProcessor.class)) {
            mocked.when(RecordStreamProcessor::getInstance).thenReturn(processor);
            observer.onNext(metadata("task-1", 4));
            observer.onNext(content(ByteString.copyFromUtf8("abc")));
            observer.onNext(content(ByteString.copyFromUtf8("def")));
            observer.onNext(content(ByteString.copyFromUtf8("gh")));
            observer.onCompleted();

            Mockito.verify(processor).in(logCaptor.capture());
            Assertions.assertEquals(
                PprofTaskLogOperationType.PPROF_UPLOAD_FILE_TOO_LARGE_ERROR.getCode(),
                logCaptor.getValue().getOperationType()
            );
        }

        Assertions.assertEquals(2, responseObserver.responses.size());
        Assertions.assertEquals(
            PprofProfilingStatus.PPROF_PROFILING_SUCCESS, responseObserver.responses.get(0).getStatus());
        Assertions.assertEquals(
            PprofProfilingStatus.PPROF_TERMINATED_BY_OVERSIZE, responseObserver.responses.get(1).getStatus());
        Assertions.assertNull(responseObserver.error);
        Assertions.assertEquals(1, responseObserver.completedCount);
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    @Test
    void rejectsOversizedMetadataAndCompletesResponseStream() {
        observer.onNext(metadata("task-1", 2048));
        observer.onNext(content(ByteString.copyFromUtf8("abc")));
        observer.onCompleted();

        Assertions.assertEquals(1, responseObserver.responses.size());
        Assertions.assertEquals(
            PprofProfilingStatus.PPROF_TERMINATED_BY_OVERSIZE,
            responseObserver.responses.get(0).getStatus()
        );
        Assertions.assertNull(responseObserver.error);
        Assertions.assertEquals(1, responseObserver.completedCount);
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    @Test
    void rejectsUnsuccessfulMetadataAndCompletesResponseStream() {
        observer.onNext(metadata("task-1", 4, PprofProfilingStatus.PPROF_EXECUTION_TASK_ERROR));
        observer.onNext(content(ByteString.copyFromUtf8("abc")));
        observer.onCompleted();

        Assertions.assertEquals(1, responseObserver.responses.size());
        Assertions.assertEquals(
            PprofProfilingStatus.PPROF_EXECUTION_TASK_ERROR,
            responseObserver.responses.get(0).getStatus()
        );
        Assertions.assertNull(responseObserver.error);
        Assertions.assertEquals(1, responseObserver.completedCount);
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    @Test
    void returnsInternalOnDaoRuntimeFailure() throws Exception {
        Mockito.when(taskDAO.getById("task-1")).thenThrow(new IllegalStateException("storage down"));
        observer.onNext(metadata("task-1", 4));

        Assertions.assertNotNull(responseObserver.error);
        Status status = Status.fromThrowable(responseObserver.error);
        Assertions.assertEquals(Status.Code.INTERNAL, status.getCode());
        Assertions.assertEquals("Error processing pprof data", status.getDescription());
        observer.onCompleted();
        Assertions.assertEquals(0, responseObserver.completedCount);
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    @Test
    void returnsInternalOnDaoIoFailure() throws Exception {
        Mockito.when(taskDAO.getById("task-1")).thenThrow(new IOException("dao read failed"));
        observer.onNext(metadata("task-1", 4));

        Assertions.assertNotNull(responseObserver.error);
        Status status = Status.fromThrowable(responseObserver.error);
        Assertions.assertEquals(Status.Code.INTERNAL, status.getCode());
        Assertions.assertEquals("Error processing pprof data", status.getDescription());
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void releasesBufferWhenResponseFails() throws Exception {
        StreamObserver<PprofCollectionResponse> failingResponseObserver = Mockito.mock(StreamObserver.class);
        Mockito.doThrow(new IllegalStateException("send failed")).when(failingResponseObserver).onNext(Mockito.any());
        PprofByteBufCollectionObserver failingObserver = new PprofByteBufCollectionObserver(
            taskDAO, failingResponseObserver, sourceReceiver, namingControl, 1024);

        failingObserver.onNext(metadata("task-1", 4));

        ArgumentCaptor<Throwable> errorCaptor = ArgumentCaptor.forClass(Throwable.class);
        Mockito.verify(failingResponseObserver).onError(errorCaptor.capture());
        Status status = Status.fromThrowable(errorCaptor.getValue());
        Assertions.assertEquals(Status.Code.INTERNAL, status.getCode());
        Assertions.assertEquals("Error processing pprof data", status.getDescription());
        Assertions.assertNull(getField(failingObserver, "buf"));
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    private static PprofData metadata(String taskId, int contentSize) {
        return metadata(taskId, contentSize, PprofProfilingStatus.PPROF_PROFILING_SUCCESS);
    }

    private static PprofData metadata(String taskId,
                                      int contentSize,
                                      PprofProfilingStatus type) {
        return PprofData.newBuilder()
                        .setMetadata(PprofMetaData.newBuilder()
                                                  .setTaskId(taskId)
                                                  .setService("service")
                                                  .setServiceInstance("instance")
                                                  .setType(type)
                                                  .setContentSize(contentSize)
                                                  .build())
                        .build();
    }

    private static PprofData content(ByteString content) {
        return PprofData.newBuilder().setContent(content).build();
    }

    private static PprofData content(byte[] content) {
        return content(ByteString.copyFrom(content));
    }

    private static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
            gzip.write(data);
        }
        return output.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private static <T> T getField(Object target, String fieldName) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return (T) field.get(target);
    }

    private static final class RecordingObserver implements StreamObserver<PprofCollectionResponse> {
        private final List<PprofCollectionResponse> responses = new ArrayList<>();
        private Throwable error;
        private int completedCount;

        @Override
        public void onNext(PprofCollectionResponse value) {
            responses.add(value);
        }

        @Override
        public void onError(Throwable throwable) {
            error = throwable;
        }

        @Override
        public void onCompleted() {
            completedCount++;
        }
    }
}
