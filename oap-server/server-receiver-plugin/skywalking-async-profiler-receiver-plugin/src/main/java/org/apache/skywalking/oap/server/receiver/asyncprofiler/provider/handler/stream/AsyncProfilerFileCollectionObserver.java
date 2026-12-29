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

import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilerCollectionResponse;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilerData;
import org.apache.skywalking.apm.network.language.asyncprofiler.v10.AsyncProfilingStatus;
import org.apache.skywalking.oap.server.core.query.type.AsyncProfilerTask;
import org.apache.skywalking.oap.server.core.query.type.AsyncProfilerTaskLogOperationType;
import org.apache.skywalking.oap.server.core.source.JFRProfilingData;
import org.apache.skywalking.oap.server.core.source.SourceReceiver;
import org.apache.skywalking.oap.server.core.storage.profiling.asyncprofiler.IAsyncProfilerTaskQueryDAO;
import org.apache.skywalking.oap.server.library.jfr.parser.JFRParser;
import org.apache.skywalking.oap.server.library.jfr.type.Arguments;
import org.apache.skywalking.oap.server.library.jfr.type.FrameTree;
import org.apache.skywalking.oap.server.library.jfr.type.JFREventType;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

import static org.apache.skywalking.oap.server.receiver.asyncprofiler.provider.handler.AsyncProfilerServiceHandler.parseMetaData;
import static org.apache.skywalking.oap.server.receiver.asyncprofiler.provider.handler.AsyncProfilerServiceHandler.recordAsyncProfilerTaskLog;

@Slf4j
public class AsyncProfilerFileCollectionObserver implements StreamObserver<AsyncProfilerData> {
    private final IAsyncProfilerTaskQueryDAO taskDAO;
    private final SourceReceiver sourceReceiver;
    private final int jfrMaxSize;
    private final StreamObserver<AsyncProfilerCollectionResponse> responseObserver;

    private AsyncProfilerCollectionMetaData taskMetaData;
    private Path tempFile;
    private FileOutputStream fileOutputStream;
    private long declaredContentSize;
    private long receivedBytes;
    private boolean uploadRejected;
    private boolean responseTerminated;

    public AsyncProfilerFileCollectionObserver(IAsyncProfilerTaskQueryDAO taskDAO,
                                               StreamObserver<AsyncProfilerCollectionResponse> responseObserver,
                                               SourceReceiver sourceReceiver, int jfrMaxSize) {
        this.sourceReceiver = sourceReceiver;
        this.taskDAO = taskDAO;
        this.responseObserver = responseObserver;
        this.jfrMaxSize = jfrMaxSize;
    }

    @Override
    public void onNext(AsyncProfilerData asyncProfilerData) {
        if (uploadRejected) {
            // Every rejection and response termination sets uploadRejected; the upload is over.
            return;
        }
        if (Objects.isNull(taskMetaData) && asyncProfilerData.hasMetaData()) {
            try {
                taskMetaData = parseMetaData(asyncProfilerData.getMetaData(), taskDAO);
            } catch (IOException e) {
                uploadRejected = true;
                log.error("Error parsing async profiler metadata", e);
                terminateResponse(Status.INTERNAL.withDescription("Error parsing async profiler metadata").asRuntimeException());
                return;
            }
            handleMetaData();
        } else if (asyncProfilerData.hasContent()) {
            writeContent(asyncProfilerData.getContent());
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
                sendStatus(AsyncProfilingStatus.TERMINATED_BY_OVERSIZE);
                recordAsyncProfilerTaskLog(
                    task, taskMetaData.getInstanceId(),
                    AsyncProfilerTaskLogOperationType.JFR_UPLOAD_FILE_TOO_LARGE_ERROR
                );
                return;
            }
            try {
                tempFile = Files.createTempFile(
                    task.getId() + taskMetaData.getInstanceId() + System.currentTimeMillis(), ".jfr");
                fileOutputStream = new FileOutputStream(tempFile.toFile());
            } catch (IOException e) {
                uploadRejected = true;
                log.error("Failed to create temp JFR file for task {}", task.getId(), e);
                cleanupTempFile();
                terminateResponse(Status.INTERNAL.withDescription("Failed to create temp JFR file").asRuntimeException());
                return;
            }
            declaredContentSize = size;
            receivedBytes = 0;
            // Not setting type means telling the client that it can upload jfr files
            sendStatus(AsyncProfilingStatus.PROFILING_SUCCESS);
        } else {
            uploadRejected = true;
            recordAsyncProfilerTaskLog(
                task, taskMetaData.getInstanceId(),
                AsyncProfilerTaskLogOperationType.EXECUTION_TASK_ERROR
            );
        }
    }

    private void writeContent(ByteString content) {
        if (fileOutputStream == null) {
            log.warn("Ignoring async profiler content received before metadata");
            return;
        }
        int size = content.size();
        if (size > declaredContentSize - receivedBytes) {
            uploadRejected = true;
            log.warn(
                "Async profiler content exceeds declared contentSize, taskId={}, declared={}, received={}, currentChunk={}",
                taskMetaData.getTask().getId(), declaredContentSize, receivedBytes, size
            );
            cleanupTempFile();
            sendStatus(AsyncProfilingStatus.TERMINATED_BY_OVERSIZE);
            recordAsyncProfilerTaskLog(
                taskMetaData.getTask(), taskMetaData.getInstanceId(),
                AsyncProfilerTaskLogOperationType.JFR_UPLOAD_FILE_TOO_LARGE_ERROR
            );
            return;
        }
        try {
            content.writeTo(fileOutputStream);
        } catch (IOException e) {
            uploadRejected = true;
            log.error("Failed to write async profiler content", e);
            cleanupTempFile();
            terminateResponse(Status.INTERNAL.withDescription("Failed to write async profiler content").asRuntimeException());
            return;
        }
        receivedBytes += size;
        if (log.isDebugEnabled()) {
            log.debug("Received {} bytes of async profiler data", size);
        }
    }

    @Override
    public void onError(Throwable throwable) {
        uploadRejected = true;
        Status status = Status.fromThrowable(throwable);
        if (Status.CANCELLED.getCode() == status.getCode()) {
            if (log.isDebugEnabled()) {
                log.debug(throwable.getMessage(), throwable);
            }
        } else {
            log.error("Error in receiving async profiler profiling data", throwable);
        }
        cleanupTempFile();
    }

    @Override
    public void onCompleted() {
        Path fileToParse = tempFile;
        try {
            if (Objects.nonNull(fileToParse)) {
                if (closeFileStream()) {
                    parseAndStorageData(taskMetaData, fileToParse.toAbsolutePath().toString());
                } else {
                    sendStatus(AsyncProfilingStatus.EXECUTION_TASK_ERROR);
                }
            }
        } catch (Exception e) {
            log.error("Failed to parse and store async profiler data", e);
            sendStatus(AsyncProfilingStatus.EXECUTION_TASK_ERROR);
        } finally {
            try {
                if (Objects.nonNull(fileToParse)) {
                    deleteTempFile(fileToParse);
                    tempFile = null;
                }
            } finally {
                if (!responseTerminated) {
                    responseTerminated = true;
                    responseObserver.onCompleted();
                }
            }
        }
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

    private void terminateResponse(RuntimeException exception) {
        if (!responseTerminated) {
            responseTerminated = true;
            responseObserver.onError(exception);
        }
    }

    /**
     * Closes the output stream of the temp file.
     *
     * @return false when closing failed, as the file may then be incomplete
     */
    private boolean closeFileStream() {
        if (fileOutputStream == null) {
            return true;
        }
        try {
            fileOutputStream.close();
            return true;
        } catch (IOException e) {
            log.error("Failed to close file output stream", e);
            return false;
        } finally {
            // writeContent drops chunks once the stream is gone, even if close failed.
            fileOutputStream = null;
        }
    }

    private void cleanupTempFile() {
        closeFileStream();
        deleteTempFile(tempFile);
        tempFile = null;
    }

    private void deleteTempFile(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            log.warn("Failed to delete temp JFR file {}", file.toAbsolutePath(), e);
        }
    }

    private void parseAndStorageData(AsyncProfilerCollectionMetaData taskMetaData, String fileName) throws IOException {
        AsyncProfilerTask task = taskMetaData.getTask();
        if (task == null) {
            log.error("AsyncProfiler instanceId:{} has not been assigned a task but still uploaded data", taskMetaData.getInstanceId());
            return;
        }

        recordAsyncProfilerTaskLog(task, taskMetaData.getInstanceId(), AsyncProfilerTaskLogOperationType.EXECUTION_FINISHED);

        parseJFRAndStorage(taskMetaData, fileName);
    }

    public void parseJFRAndStorage(AsyncProfilerCollectionMetaData taskMetaData,
                                   String fileName) throws IOException {
        AsyncProfilerTask task = taskMetaData.getTask();
        Arguments arguments = new Arguments();
        Map<JFREventType, FrameTree> event2treeMap = JFRParser.dumpTree(fileName, arguments);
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
