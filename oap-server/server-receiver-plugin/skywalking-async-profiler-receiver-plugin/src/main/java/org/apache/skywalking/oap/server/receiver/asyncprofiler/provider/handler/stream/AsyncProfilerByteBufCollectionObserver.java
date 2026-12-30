/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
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

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.library.jfr.type.Arguments;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilerCollectionResponse;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilerData;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilingStatus;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.query.type.AsyncProfilerTask;
import org.apache.skywalking.oap.server.core.query.type.AsyncProfilerTaskLogOperationType;
import org.apache.skywalking.oap.server.core.source.JFRProfilingData;
import org.apache.skywalking.oap.server.core.source.SourceReceiver;
import org.apache.skywalking.oap.server.core.storage.profiling.asyncprofiler.IAsyncProfilerTaskQueryDAO;
import org.apache.skywalking.oap.server.library.jfr.type.FrameTree;
import org.apache.skywalking.oap.server.library.jfr.type.JFREventType;
import org.apache.skywalking.oap.server.library.jfr.parser.JFRParser;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Objects;

import static org.apache.skywalking.oap.server.receiver.asyncprofiler.provider.handler.AsyncProfilerServiceHandler.parseMetaData;
import static org.apache.skywalking.oap.server.receiver.asyncprofiler.provider.handler.AsyncProfilerServiceHandler.recordAsyncProfilerTaskLog;

@Slf4j
public class AsyncProfilerByteBufCollectionObserver implements StreamObserver<AsyncProfilerData> {
    private final IAsyncProfilerTaskQueryDAO taskDAO;
    private final SourceReceiver sourceReceiver;
    private final NamingControl namingControl;
    private final int jfrMaxSize;
    private final StreamObserver<AsyncProfilerCollectionResponse> responseObserver;

    private AsyncProfilerCollectionMetaData taskMetaData;
    private ByteBuffer buf;
    private int declaredSize;
    private int receivedBytes;
    private boolean uploadRejected;
    private boolean responseTerminated;

    public AsyncProfilerByteBufCollectionObserver(IAsyncProfilerTaskQueryDAO taskDAO,
                                                  StreamObserver<AsyncProfilerCollectionResponse> responseObserver,
                                                  SourceReceiver sourceReceiver, NamingControl namingControl,
                                                  int jfrMaxSize) {
        this.sourceReceiver = sourceReceiver;
        this.namingControl = namingControl;
        this.taskDAO = taskDAO;
        this.responseObserver = responseObserver;
        this.jfrMaxSize = jfrMaxSize;
    }

    @Override
    public void onNext(AsyncProfilerData asyncProfilerData) {
        if (uploadRejected || responseTerminated) {
            return;
        }
        try {
            if (Objects.isNull(taskMetaData) && asyncProfilerData.hasMetaData()) {
                taskMetaData = parseMetaData(asyncProfilerData.getMetaData(), taskDAO, namingControl);
                handleMetaData();
            } else if (asyncProfilerData.hasContent()) {
                writeContent(asyncProfilerData);
            }
        } catch (IOException | RuntimeException e) {
            log.error("Error processing async profiler data", e);
            terminate(Status.INTERNAL.withDescription("Error processing async profiler data"));
        }
    }

    private void handleMetaData() {
        AsyncProfilerTask task = taskMetaData.getTask();
        if (task == null) {
            uploadRejected = true;
            log.error(
                "AsyncProfiler instanceId:{} has not been assigned a task but still uploaded data",
                taskMetaData.getInstanceId()
            );
            sendStatus(AsyncProfilingStatus.EXECUTION_TASK_ERROR);
            return;
        }
        if (AsyncProfilingStatus.PROFILING_SUCCESS.equals(taskMetaData.getType())) {
            int size = taskMetaData.getContentSize();
            if (size <= 0) {
                uploadRejected = true;
                log.warn("Invalid async profiler contentSize={} for task {}", size, task.getId());
                sendStatus(AsyncProfilingStatus.EXECUTION_TASK_ERROR);
                recordAsyncProfilerTaskLog(
                    task, taskMetaData.getInstanceId(),
                    AsyncProfilerTaskLogOperationType.EXECUTION_TASK_ERROR
                );
                return;
            }
            if (size > jfrMaxSize) {
                uploadRejected = true;
                log.warn("Async profiler contentSize={} exceeds max size {} for task {}", size, jfrMaxSize, task.getId());
                sendStatus(AsyncProfilingStatus.TERMINATED_BY_OVERSIZE);
                recordAsyncProfilerTaskLog(
                    task, taskMetaData.getInstanceId(),
                    AsyncProfilerTaskLogOperationType.JFR_UPLOAD_FILE_TOO_LARGE_ERROR
                );
                return;
            }
            declaredSize = size;
            receivedBytes = 0;
            buf = ByteBuffer.allocate(size);
            // Not setting type means telling the client that it can upload jfr files
            sendStatus(AsyncProfilingStatus.PROFILING_SUCCESS);
        } else {
            uploadRejected = true;
            sendStatus(AsyncProfilingStatus.EXECUTION_TASK_ERROR);
            recordAsyncProfilerTaskLog(
                task, taskMetaData.getInstanceId(),
                AsyncProfilerTaskLogOperationType.EXECUTION_TASK_ERROR
            );
        }
    }

    private void writeContent(AsyncProfilerData asyncProfilerData) {
        if (buf == null) {
            if (!uploadRejected) {
                terminate(Status.INVALID_ARGUMENT.withDescription(
                    "Received JFR content before metadata"));
            }
            return;
        }
        long nextSize = (long) receivedBytes + asyncProfilerData.getContent().size();
        if (nextSize > declaredSize) {
            buf = null;
            uploadRejected = true;
            log.warn(
                "Async profiler content exceeds declared contentSize, taskId={}, declared={}, received={}, currentChunk={}",
                taskMetaData.getTask().getId(), declaredSize, receivedBytes, asyncProfilerData.getContent().size()
            );
            sendStatus(AsyncProfilingStatus.TERMINATED_BY_OVERSIZE);
            recordAsyncProfilerTaskLog(
                taskMetaData.getTask(), taskMetaData.getInstanceId(),
                AsyncProfilerTaskLogOperationType.JFR_UPLOAD_FILE_TOO_LARGE_ERROR
            );
            return;
        }
        asyncProfilerData.getContent().copyTo(buf);
        receivedBytes = (int) nextSize;
    }

    private void sendStatus(AsyncProfilingStatus status) {
        if (responseTerminated) {
            return;
        }
        if (AsyncProfilingStatus.PROFILING_SUCCESS.equals(status)) {
            responseObserver.onNext(AsyncProfilerCollectionResponse.newBuilder().build());
        } else {
            responseObserver.onNext(AsyncProfilerCollectionResponse.newBuilder().setType(status).build());
        }
    }

    private void terminate(Status status) {
        uploadRejected = true;
        buf = null;
        if (!responseTerminated) {
            responseTerminated = true;
            responseObserver.onError(status.asRuntimeException());
        }
    }

    @Override
    public void onError(Throwable throwable) {
        uploadRejected = true;
        buf = null;
        Status status = Status.fromThrowable(throwable);
        if (Status.CANCELLED.getCode() == status.getCode()) {
            if (log.isDebugEnabled()) {
                log.debug(throwable.getMessage(), throwable);
            }
            return;
        }
        log.error("Error in receiving async profiler profiling data", throwable);
    }

    @Override
    public void onCompleted() {
        if (!responseTerminated) {
            responseTerminated = true;
            responseObserver.onCompleted();
        }
        if (uploadRejected || Objects.isNull(buf)) {
            buf = null;
            return;
        }
        buf.flip();
        try {
            parseAndStorageData(taskMetaData, buf);
        } catch (IOException | RuntimeException e) {
            log.error("Failed to parse and store async profiler data", e);
        } finally {
            buf = null;
        }
    }

    private void parseAndStorageData(AsyncProfilerCollectionMetaData taskMetaData, ByteBuffer buf) throws IOException {
        AsyncProfilerTask task = taskMetaData.getTask();
        if (task == null) {
            log.error("AsyncProfiler instanceId:{} has not been assigned a task but still uploaded data", taskMetaData.getInstanceId());
            return;
        }

        recordAsyncProfilerTaskLog(task, taskMetaData.getInstanceId(), AsyncProfilerTaskLogOperationType.EXECUTION_FINISHED);

        parseJFRAndStorage(taskMetaData, buf);
    }

    public void parseJFRAndStorage(AsyncProfilerCollectionMetaData taskMetaData,
                                   ByteBuffer buf) throws IOException {
        AsyncProfilerTask task = taskMetaData.getTask();
        Arguments arguments = new Arguments();
        Map<JFREventType, FrameTree> event2treeMap = JFRParser.dumpTree(buf, arguments);
        for (Map.Entry<JFREventType, FrameTree> entry : event2treeMap.entrySet()) {
            JFREventType event = entry.getKey();
            FrameTree tree = entry.getValue();
            JFRProfilingData data = new JFRProfilingData();
            data.setEventType(event);
            data.setFrameTree(tree);
            data.setTaskId(task.getId());
            data.setInstanceId(taskMetaData.getInstanceId());
            data.setUploadTime(taskMetaData.getUploadTime());
            sourceReceiver.receive(data);
        }
    }
}
