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

package org.apache.skywalking.oap.server.receiver.asyncprofiler.provider.handler.stream;

import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilerCollectionResponse;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilerData;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilerMetaData;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilingStatus;
import org.apache.skywalking.oap.server.core.analysis.worker.RecordStreamProcessor;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.core.profiling.asyncprofiler.storage.AsyncProfilerTaskLogRecord;
import org.apache.skywalking.oap.server.core.query.type.AsyncProfilerTask;
import org.apache.skywalking.oap.server.core.query.type.AsyncProfilerTaskLogOperationType;
import org.apache.skywalking.oap.server.core.source.JFRProfilingData;
import org.apache.skywalking.oap.server.core.source.SourceReceiver;
import org.apache.skywalking.oap.server.core.storage.profiling.asyncprofiler.IAsyncProfilerTaskQueryDAO;
import org.apache.skywalking.oap.server.library.jfr.parser.JFRParser;
import org.apache.skywalking.oap.server.library.jfr.type.Arguments;
import org.apache.skywalking.oap.server.library.jfr.type.FrameTree;
import org.apache.skywalking.oap.server.library.jfr.type.JFREventType;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

class AsyncProfilerByteBufCollectionObserverTest {
    private final NamingControl namingControl = new NamingControl(70, 70, 150, new EndpointNameGrouping());
    private IAsyncProfilerTaskQueryDAO taskDAO;
    private RecordingObserver responseObserver;
    private SourceReceiver sourceReceiver;
    private AsyncProfilerByteBufCollectionObserver observer;

    @BeforeEach
    void setUp() throws Exception {
        taskDAO = Mockito.mock(IAsyncProfilerTaskQueryDAO.class);
        responseObserver = new RecordingObserver();
        sourceReceiver = Mockito.mock(SourceReceiver.class);
        Mockito.when(taskDAO.getById("task-1")).thenReturn(
            AsyncProfilerTask.builder().id("task-1").build());
        observer = new AsyncProfilerByteBufCollectionObserver(
            taskDAO, responseObserver, sourceReceiver, namingControl, 1024);
    }

    @Test
    void acceptsContentSplitIntoChunksMatchingDeclaredSize() {
        byte[] payload = new byte[] {1, 2, 3, 4, 5, 6};
        Map<JFREventType, FrameTree> trees = new EnumMap<>(JFREventType.class);
        trees.put(JFREventType.EXECUTION_SAMPLE, Mockito.mock(FrameTree.class));
        try (MockedStatic<JFRParser> parser = Mockito.mockStatic(JFRParser.class)) {
            parser.when(() -> JFRParser.dumpTree(Mockito.any(ByteBuffer.class), Mockito.any(Arguments.class)))
                  .thenReturn(trees);
            observer.onNext(metadata("task-1", payload.length));
            observer.onNext(content(Arrays.copyOfRange(payload, 0, 2)));
            observer.onNext(content(Arrays.copyOfRange(payload, 2, 5)));
            observer.onNext(content(Arrays.copyOfRange(payload, 5, payload.length)));
            observer.onCompleted();

            ArgumentCaptor<ByteBuffer> bufferCaptor = ArgumentCaptor.forClass(ByteBuffer.class);
            parser.verify(() -> JFRParser.dumpTree(bufferCaptor.capture(), Mockito.any(Arguments.class)));
            ByteBuffer received = bufferCaptor.getValue();
            byte[] receivedBytes = new byte[received.remaining()];
            received.duplicate().get(receivedBytes);
            Assertions.assertArrayEquals(payload, receivedBytes);
        }

        Assertions.assertEquals(1, responseObserver.responses.size());
        Assertions.assertEquals(AsyncProfilingStatus.PROFILING_SUCCESS, responseObserver.responses.get(0).getType());
        Assertions.assertNull(responseObserver.error);
        Assertions.assertEquals(1, responseObserver.completedCount);
        ArgumentCaptor<JFRProfilingData> dataCaptor = ArgumentCaptor.forClass(JFRProfilingData.class);
        Mockito.verify(sourceReceiver).receive(dataCaptor.capture());
        Assertions.assertEquals("task-1", dataCaptor.getValue().getTaskId());
        Assertions.assertEquals(JFREventType.EXECUTION_SAMPLE, dataCaptor.getValue().getEventType());
    }

    @Test
    void rejectsUnknownTaskBeforeAllocatingBuffer() {
        observer.onNext(metadata("missing", 1024));
        observer.onNext(AsyncProfilerData.newBuilder().setContent(ByteString.copyFromUtf8("abc")).build());
        observer.onCompleted();

        Assertions.assertEquals(1, responseObserver.responses.size());
        Assertions.assertEquals(AsyncProfilingStatus.EXECUTION_TASK_ERROR, responseObserver.responses.get(0).getType());
        Assertions.assertNull(responseObserver.error);
        Assertions.assertEquals(1, responseObserver.completedCount);
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    @Test
    void rejectsEmptyTaskIdWithoutQueryingDao() throws Exception {
        Mockito.when(taskDAO.getById(Mockito.anyString())).thenReturn(
            AsyncProfilerTask.builder().id("task-1").build());
        observer.onNext(metadata("", 4));
        observer.onNext(content(new byte[] {1, 2, 3, 4}));
        observer.onCompleted();

        Assertions.assertEquals(1, responseObserver.responses.size());
        Assertions.assertEquals(AsyncProfilingStatus.EXECUTION_TASK_ERROR, responseObserver.responses.get(0).getType());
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
        Assertions.assertEquals(AsyncProfilingStatus.EXECUTION_TASK_ERROR, responseObserver.responses.get(0).getType());
        Assertions.assertNull(responseObserver.error);
        Assertions.assertEquals(1, responseObserver.completedCount);
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    @Test
    void rejectsContentBeforeMetadata() {
        observer.onNext(AsyncProfilerData.newBuilder().setContent(ByteString.copyFromUtf8("abc")).build());

        Assertions.assertNotNull(responseObserver.error);
        Assertions.assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(responseObserver.error).getCode());
    }

    @Test
    void rejectsContentLargerThanDeclaredSize() {
        ArgumentCaptor<AsyncProfilerTaskLogRecord> logCaptor =
            ArgumentCaptor.forClass(AsyncProfilerTaskLogRecord.class);
        RecordStreamProcessor processor = Mockito.mock(RecordStreamProcessor.class);
        try (MockedStatic<RecordStreamProcessor> mocked = Mockito.mockStatic(RecordStreamProcessor.class)) {
            mocked.when(RecordStreamProcessor::getInstance).thenReturn(processor);
            observer.onNext(metadata("task-1", 4));
            observer.onNext(AsyncProfilerData.newBuilder().setContent(ByteString.copyFromUtf8("abc")).build());
            observer.onNext(AsyncProfilerData.newBuilder().setContent(ByteString.copyFromUtf8("def")).build());
            observer.onNext(AsyncProfilerData.newBuilder().setContent(ByteString.copyFromUtf8("gh")).build());
            observer.onCompleted();

            Mockito.verify(processor).in(logCaptor.capture());
            Assertions.assertEquals(
                AsyncProfilerTaskLogOperationType.JFR_UPLOAD_FILE_TOO_LARGE_ERROR.getCode(),
                logCaptor.getValue().getOperationType()
            );
        }

        Assertions.assertEquals(2, responseObserver.responses.size());
        Assertions.assertEquals(AsyncProfilingStatus.PROFILING_SUCCESS, responseObserver.responses.get(0).getType());
        Assertions.assertEquals(
            AsyncProfilingStatus.TERMINATED_BY_OVERSIZE, responseObserver.responses.get(1).getType());
        Assertions.assertNull(responseObserver.error);
        Assertions.assertEquals(1, responseObserver.completedCount);
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    @Test
    void rejectsOversizedMetadataAndCompletesResponseStream() {
        observer.onNext(metadata("task-1", 2048));
        observer.onNext(AsyncProfilerData.newBuilder().setContent(ByteString.copyFromUtf8("abc")).build());
        observer.onCompleted();

        Assertions.assertEquals(1, responseObserver.responses.size());
        Assertions.assertEquals(
            AsyncProfilingStatus.TERMINATED_BY_OVERSIZE,
            responseObserver.responses.get(0).getType()
        );
        Assertions.assertNull(responseObserver.error);
        Assertions.assertEquals(1, responseObserver.completedCount);
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    @Test
    void rejectsUnsuccessfulMetadataAndCompletesResponseStream() {
        observer.onNext(metadata("task-1", 4, AsyncProfilingStatus.EXECUTION_TASK_ERROR));
        observer.onNext(AsyncProfilerData.newBuilder().setContent(ByteString.copyFromUtf8("abc")).build());
        observer.onCompleted();

        Assertions.assertEquals(1, responseObserver.responses.size());
        Assertions.assertEquals(
            AsyncProfilingStatus.EXECUTION_TASK_ERROR,
            responseObserver.responses.get(0).getType()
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
        Assertions.assertEquals("Error processing async profiler data", status.getDescription());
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
        Assertions.assertEquals("Error processing async profiler data", status.getDescription());
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void releasesBufferWhenResponseFails() throws Exception {
        StreamObserver<AsyncProfilerCollectionResponse> failingResponseObserver =
            Mockito.mock(StreamObserver.class);
        Mockito.doThrow(new IllegalStateException("send failed")).when(failingResponseObserver).onNext(Mockito.any());
        AsyncProfilerByteBufCollectionObserver failingObserver = new AsyncProfilerByteBufCollectionObserver(
            taskDAO, failingResponseObserver, sourceReceiver, namingControl, 1024);

        failingObserver.onNext(metadata("task-1", 4));

        ArgumentCaptor<Throwable> errorCaptor = ArgumentCaptor.forClass(Throwable.class);
        Mockito.verify(failingResponseObserver).onError(errorCaptor.capture());
        Status status = Status.fromThrowable(errorCaptor.getValue());
        Assertions.assertEquals(Status.Code.INTERNAL, status.getCode());
        Assertions.assertEquals("Error processing async profiler data", status.getDescription());
        Assertions.assertNull(getField(failingObserver, "buf"));
        Mockito.verify(sourceReceiver, Mockito.never()).receive(Mockito.any());
    }

    private static AsyncProfilerData metadata(String taskId, int contentSize) {
        return metadata(taskId, contentSize, AsyncProfilingStatus.PROFILING_SUCCESS);
    }

    private static AsyncProfilerData metadata(String taskId,
                                              int contentSize,
                                              AsyncProfilingStatus type) {
        return AsyncProfilerData.newBuilder()
                                .setMetaData(AsyncProfilerMetaData.newBuilder()
                                                                  .setTaskId(taskId)
                                                                  .setService("service")
                                                                  .setServiceInstance("instance")
                                                                  .setType(type)
                                                                  .setContentSize(contentSize)
                                                                  .build())
                                .build();
    }

    private static AsyncProfilerData content(byte[] content) {
        return AsyncProfilerData.newBuilder().setContent(ByteString.copyFrom(content)).build();
    }

    @SuppressWarnings("unchecked")
    private static <T> T getField(Object target, String fieldName) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        return (T) field.get(target);
    }

    private static final class RecordingObserver implements StreamObserver<AsyncProfilerCollectionResponse> {
        private final List<AsyncProfilerCollectionResponse> responses = new ArrayList<>();
        private Throwable error;
        private int completedCount;

        @Override
        public void onNext(AsyncProfilerCollectionResponse value) {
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
