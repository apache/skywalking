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

import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.apm.network.pprof.v10.PprofCollectionResponse;
import org.apache.skywalking.apm.network.pprof.v10.PprofData;
import org.apache.skywalking.apm.network.pprof.v10.PprofProfilingStatus;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.query.type.PprofEventType;
import org.apache.skywalking.oap.server.core.query.type.PprofTask;
import org.apache.skywalking.oap.server.core.query.type.PprofTaskLogOperationType;
import org.apache.skywalking.oap.server.core.source.PprofProfilingData;
import org.apache.skywalking.oap.server.core.source.SourceReceiver;
import org.apache.skywalking.oap.server.core.storage.profiling.pprof.IPprofTaskQueryDAO;
import org.apache.skywalking.oap.server.library.pprof.parser.PprofParser;
import org.apache.skywalking.oap.server.library.pprof.type.FrameTree;

import static org.apache.skywalking.oap.server.receiver.pprof.provider.handler.PprofServiceHandler.parseMetaData;
import static org.apache.skywalking.oap.server.receiver.pprof.provider.handler.PprofServiceHandler.recordPprofTaskLog;

@Slf4j
public class PprofFileCollectionObserver implements StreamObserver<PprofData> {
    private final IPprofTaskQueryDAO taskDAO;
    private final StreamObserver<PprofCollectionResponse> responseObserver;
    private final SourceReceiver sourceReceiver;
    private final NamingControl namingControl;
    private final int pprofMaxSize;
    private PprofCollectionMetaData taskMetaData;
    private Path tempFile;
    private FileOutputStream fileOutputStream;
    private long declaredContentSize;
    private long receivedBytes;
    private boolean uploadRejected;
    private boolean responseTerminated;

    public PprofFileCollectionObserver(IPprofTaskQueryDAO taskDAO,
                                       StreamObserver<PprofCollectionResponse> responseObserver,
                                       SourceReceiver sourceReceiver, NamingControl namingControl,
                                       int pprofMaxSize) {
        this.taskDAO = taskDAO;
        this.responseObserver = responseObserver;
        this.sourceReceiver = sourceReceiver;
        this.namingControl = namingControl;
        this.pprofMaxSize = pprofMaxSize;
    }

    @Override
    public void onNext(PprofData pprofData) {
        if (uploadRejected) {
            // Every rejection and response termination sets uploadRejected; the upload is over.
            return;
        }
        if (Objects.isNull(taskMetaData) && pprofData.hasMetadata()) {
            try {
                taskMetaData = parseMetaData(pprofData.getMetadata(), taskDAO, namingControl);
            } catch (IOException e) {
                uploadRejected = true;
                log.error("Error parsing pprof metadata", e);
                terminateResponse(Status.INTERNAL.withDescription("Error parsing pprof metadata").asRuntimeException());
                return;
            }
            handleMetaData();
        } else if (pprofData.hasContent()) {
            writeContent(pprofData.getContent());
        }
    }

    private void handleMetaData() {
        PprofTask task = taskMetaData.getTask();
        if (task == null) {
            uploadRejected = true;
            log.error(
                "Pprof instanceId:{} has not been assigned a task but still uploaded data",
                taskMetaData.getInstanceId()
            );
            sendStatus(PprofProfilingStatus.PPROF_EXECUTION_TASK_ERROR);
            return;
        }
        if (PprofProfilingStatus.PPROF_PROFILING_SUCCESS.equals(taskMetaData.getType())) {
            int size = taskMetaData.getContentSize();
            if (size <= 0) {
                uploadRejected = true;
                log.warn("Invalid pprof contentSize={} for task {}", size, task.getId());
                sendStatus(PprofProfilingStatus.PPROF_EXECUTION_TASK_ERROR);
                recordPprofTaskLog(
                    task, taskMetaData.getInstanceId(),
                    PprofTaskLogOperationType.EXECUTION_TASK_ERROR
                );
                return;
            }
            if (size > pprofMaxSize) {
                uploadRejected = true;
                sendStatus(PprofProfilingStatus.PPROF_TERMINATED_BY_OVERSIZE);
                recordPprofTaskLog(
                    task, taskMetaData.getInstanceId(),
                    PprofTaskLogOperationType.PPROF_UPLOAD_FILE_TOO_LARGE_ERROR
                );
                return;
            }
            try {
                // Create temporary file for pprof data
                tempFile = Files.createTempFile(
                    "pprof-",
                    ".pprof"
                );
                fileOutputStream = new FileOutputStream(tempFile.toFile());
            } catch (IOException e) {
                uploadRejected = true;
                log.error("Failed to create temp pprof file for task {}", task.getId(), e);
                cleanupTempFile();
                terminateResponse(Status.INTERNAL.withDescription("Failed to create temp pprof file").asRuntimeException());
                return;
            }
            declaredContentSize = size;
            receivedBytes = 0;
            // Send success response to allow client to continue uploading
            sendStatus(PprofProfilingStatus.PPROF_PROFILING_SUCCESS);
        } else {
            uploadRejected = true;
            sendStatus(PprofProfilingStatus.PPROF_EXECUTION_TASK_ERROR);
            recordPprofTaskLog(
                task, taskMetaData.getInstanceId(),
                PprofTaskLogOperationType.EXECUTION_TASK_ERROR
            );
        }
    }

    private void writeContent(ByteString content) {
        if (fileOutputStream == null) {
            log.warn("Ignoring pprof content received before metadata");
            return;
        }
        int size = content.size();
        if (size > declaredContentSize - receivedBytes) {
            uploadRejected = true;
            log.warn(
                "Pprof content exceeds declared contentSize, taskId={}, declared={}, received={}, currentChunk={}",
                taskMetaData.getTask().getId(), declaredContentSize, receivedBytes, size
            );
            cleanupTempFile();
            sendStatus(PprofProfilingStatus.PPROF_TERMINATED_BY_OVERSIZE);
            recordPprofTaskLog(
                taskMetaData.getTask(), taskMetaData.getInstanceId(),
                PprofTaskLogOperationType.PPROF_UPLOAD_FILE_TOO_LARGE_ERROR
            );
            return;
        }
        try {
            content.writeTo(fileOutputStream);
        } catch (IOException e) {
            uploadRejected = true;
            log.error("Failed to write pprof content", e);
            cleanupTempFile();
            terminateResponse(Status.INTERNAL.withDescription("Failed to write pprof content").asRuntimeException());
            return;
        }
        receivedBytes += size;
        if (log.isDebugEnabled()) {
            log.debug("Received {} bytes of pprof data", size);
        }
    }

    @Override
    public void onError(Throwable throwable) {
        uploadRejected = true;
        Status status = Status.fromThrowable(throwable);
        if (Status.CANCELLED.getCode() == status.getCode()) {
            if (log.isDebugEnabled()) {
                log.debug("Pprof data collection cancelled: {}", throwable.getMessage());
            }
        } else {
            log.error("Error in receiving pprof profiling data", throwable);
        }
        cleanupTempFile();
    }

    @Override
    public void onCompleted() {
        if (!responseTerminated) {
            responseObserver.onCompleted();
        }
        Path fileToParse = tempFile;
        if (Objects.isNull(fileToParse)) {
            return;
        }
        try {
            if (closeFileStream()) {
                parseAndStorageData(taskMetaData, fileToParse.toAbsolutePath().toString());
            }
        } catch (Exception e) {
            log.error("Failed to parse and store pprof data", e);
        } finally {
            deleteTempFile(fileToParse);
            tempFile = null;
        }
    }

    private void sendStatus(PprofProfilingStatus status) {
        if (!responseTerminated) {
            responseObserver.onNext(PprofCollectionResponse.newBuilder().setStatus(status).build());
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
            log.warn("Failed to delete temp pprof file {}", file.toAbsolutePath(), e);
        }
    }

    private void parseAndStorageData(PprofCollectionMetaData taskMetaData, String fileName) throws IOException {
        PprofTask task = taskMetaData.getTask();
        if (task == null) {
            log.error(
                "Pprof instanceId:{} has not been assigned a task but still uploaded data",
                taskMetaData.getInstanceId()
            );
            return;
        }
        recordPprofTaskLog(task, taskMetaData.getInstanceId(), PprofTaskLogOperationType.EXECUTION_FINISHED);
        parsePprofAndStorage(taskMetaData, fileName);
    }

    public void parsePprofAndStorage(PprofCollectionMetaData taskMetaData,
                                     String fileName) throws IOException {
        PprofTask task = taskMetaData.getTask();
        FrameTree tree = PprofParser.dumpTree(fileName);
        PprofProfilingData data = new PprofProfilingData();
        data.setEventType(PprofEventType.valueOfString(task.getEvents().name()));
        data.setFrameTree(tree);
        data.setTaskId(task.getId());
        data.setInstanceId(taskMetaData.getInstanceId());
        data.setUploadTime(taskMetaData.getUploadTime());
        sourceReceiver.receive(data);
    }
}
