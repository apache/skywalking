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

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.nio.ByteBuffer;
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
public class PprofByteBufCollectionObserver implements StreamObserver<PprofData> {
    private final IPprofTaskQueryDAO taskDAO;
    private final StreamObserver<PprofCollectionResponse> responseObserver;
    private final SourceReceiver sourceReceiver;
    private final NamingControl namingControl;
    private final int pprofMaxSize;
    private PprofCollectionMetaData taskMetaData;
    private ByteBuffer buf;
    private int declaredSize;
    private int receivedBytes;
    private boolean uploadRejected;
    private boolean responseTerminated;

    public PprofByteBufCollectionObserver(IPprofTaskQueryDAO taskDAO,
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
        if (uploadRejected || responseTerminated) {
            return;
        }
        try {
            if (Objects.isNull(taskMetaData) && pprofData.hasMetadata()) {
                taskMetaData = parseMetaData(pprofData.getMetadata(), taskDAO, namingControl);
                handleMetaData();
            } else if (pprofData.hasContent()) {
                writeContent(pprofData);
            }
        } catch (IOException | RuntimeException e) {
            log.error("Error processing pprof data", e);
            terminate(Status.INTERNAL.withDescription("Error processing pprof data"));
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
                log.warn("Pprof contentSize={} exceeds max size {} for task {}", size, pprofMaxSize, task.getId());
                sendStatus(PprofProfilingStatus.PPROF_TERMINATED_BY_OVERSIZE);
                recordPprofTaskLog(
                    task, taskMetaData.getInstanceId(),
                    PprofTaskLogOperationType.PPROF_UPLOAD_FILE_TOO_LARGE_ERROR
                );
                return;
            }
            declaredSize = size;
            receivedBytes = 0;
            buf = ByteBuffer.allocate(size);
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

    private void writeContent(PprofData pprofData) {
        if (buf == null) {
            if (!uploadRejected) {
                terminate(Status.INVALID_ARGUMENT.withDescription(
                    "Received pprof content before metadata"));
            }
            return;
        }
        long nextSize = (long) receivedBytes + pprofData.getContent().size();
        if (nextSize > declaredSize) {
            buf = null;
            uploadRejected = true;
            log.warn(
                "Pprof content exceeds declared contentSize, taskId={}, declared={}, received={}, currentChunk={}",
                taskMetaData.getTask().getId(), declaredSize, receivedBytes, pprofData.getContent().size()
            );
            sendStatus(PprofProfilingStatus.PPROF_TERMINATED_BY_OVERSIZE);
            recordPprofTaskLog(
                taskMetaData.getTask(), taskMetaData.getInstanceId(),
                PprofTaskLogOperationType.PPROF_UPLOAD_FILE_TOO_LARGE_ERROR
            );
            return;
        }
        pprofData.getContent().copyTo(buf);
        receivedBytes = (int) nextSize;
    }

    private void sendStatus(PprofProfilingStatus status) {
        if (!responseTerminated) {
            responseObserver.onNext(PprofCollectionResponse.newBuilder().setStatus(status).build());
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
        log.error("Error in receiving pprof profiling data", throwable);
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
            log.error("Failed to parse and store pprof data", e);
        } finally {
            buf = null;
        }
    }

    private void parseAndStorageData(PprofCollectionMetaData taskMetaData, ByteBuffer buf) throws IOException {
        PprofTask task = taskMetaData.getTask();
        if (task == null) {
            log.error(
                "Pprof instanceId:{} has not been assigned a task but still uploaded data",
                taskMetaData.getInstanceId()
            );
            return;
        }
        recordPprofTaskLog(task, taskMetaData.getInstanceId(), PprofTaskLogOperationType.EXECUTION_FINISHED);
        parsePprofAndStorage(taskMetaData, buf);
    }

    public void parsePprofAndStorage(PprofCollectionMetaData taskMetaData, ByteBuffer buf) throws IOException {
        PprofTask task = taskMetaData.getTask();
        FrameTree tree = PprofParser.dumpTree(buf);
        PprofProfilingData data = new PprofProfilingData();
        data.setEventType(PprofEventType.valueOfString(task.getEvents().name()));
        data.setFrameTree(tree);
        data.setTaskId(task.getId());
        data.setInstanceId(taskMetaData.getInstanceId());
        data.setUploadTime(taskMetaData.getUploadTime());
        sourceReceiver.receive(data);
    }
}
