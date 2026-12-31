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

package org.apache.skywalking.oap.server.receiver.profile.provider.handler;

import com.google.perftools.profiles.ProfileProto;
import com.google.protobuf.ByteString;
import io.grpc.stub.StreamObserver;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.skywalking.apm.network.common.v3.Commands;
import org.apache.skywalking.apm.network.language.profile.v3.GoProfileData;
import org.apache.skywalking.apm.network.language.profile.v3.ProfileTaskCommandQuery;
import org.apache.skywalking.apm.network.language.profile.v3.ProfileTaskFinishReport;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.analysis.worker.RecordStreamProcessor;
import org.apache.skywalking.oap.server.core.cache.ProfileTaskCache;
import org.apache.skywalking.oap.server.core.command.CommandService;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.core.profiling.trace.ProfileTaskLogRecord;
import org.apache.skywalking.oap.server.core.query.type.ProfileTask;
import org.apache.skywalking.oap.server.library.pprof.parser.PprofParser;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ProfileTaskServiceHandlerTest {
    private static final byte[] PROFILE = ProfileProto.Profile.newBuilder().addStringTable("").build().toByteArray();
    private static final int MAX_LENGTH = 10;
    private static final String SERVICE_ID = IDManager.ServiceID.buildId("checkout-s", true);
    private static final String INSTANCE_ID = IDManager.ServiceInstanceID.buildId(SERVICE_ID, "pod-123456");

    private final ProfileTaskCache profileTaskCache = mock(ProfileTaskCache.class);
    @SuppressWarnings("unchecked")
    private final StreamObserver<Commands> responseObserver = mock(StreamObserver.class);

    @Test
    public void parseChunkedProfileWithinLimit() {
        when(profileTaskCache.getProfileTaskById("task-1")).thenReturn(task("task-1"));
        AtomicReference<byte[]> parsedBytes = new AtomicReference<>();
        try (MockedStatic<PprofParser> parser = mockStatic(PprofParser.class)) {
            parser.when(() -> PprofParser.parseProfile(any(InputStream.class), eq(1024))).thenAnswer(invocation -> {
                parsedBytes.set(invocation.<InputStream>getArgument(0).readAllBytes());
                return ProfileProto.Profile.parseFrom(parsedBytes.get());
            });
            StreamObserver<GoProfileData> stream = handler(1024).goProfileReport(responseObserver);
            stream.onNext(profileData("task-1", new byte[] {PROFILE[0]}, false));
            stream.onNext(profileData("task-1", new byte[] {PROFILE[1]}, true));
            stream.onCompleted();
        }
        assertArrayEquals(PROFILE, parsedBytes.get());
        verify(responseObserver).onNext(any(Commands.class));
        verify(responseObserver).onCompleted();
        verify(responseObserver, never()).onError(any());
    }

    @Test
    public void startOverWhenAnotherTaskBeginsBeforeTheLastChunk() {
        when(profileTaskCache.getProfileTaskById(anyString())).thenAnswer(invocation -> task(invocation.getArgument(0)));
        try (MockedStatic<PprofParser> parser = mockStatic(PprofParser.class, CALLS_REAL_METHODS)) {
            StreamObserver<GoProfileData> stream = handler(PROFILE.length).goProfileReport(responseObserver);
            stream.onNext(profileData("task-1", new byte[PROFILE.length + 1], false));
            stream.onNext(profileData("task-2", new byte[] {9}, false));
            // Exactly profileMaxSize: it fits only when nothing of task-2 is kept.
            stream.onNext(profileData("task-3", PROFILE, true));

            parser.verify(() -> PprofParser.parseProfile(any(InputStream.class), anyInt()), times(1));
        }
    }

    @Test
    public void dropProfileLargerThanMaxSizeAndKeepStream() throws Exception {
        when(profileTaskCache.getProfileTaskById(anyString())).thenAnswer(invocation -> task(invocation.getArgument(0)));
        try (MockedStatic<PprofParser> parser = mockStatic(PprofParser.class, CALLS_REAL_METHODS)) {
            StreamObserver<GoProfileData> stream = handler(16).goProfileReport(responseObserver);
            stream.onNext(profileData("task-1", new byte[10], false));
            stream.onNext(profileData("task-1", new byte[10], false));
            assertEquals(0, buffered(stream).size());
            stream.onNext(profileData("task-1", new byte[1], true));
            assertEquals(0, buffered(stream).size());
            stream.onNext(profileData("task-2", PROFILE, true));
            stream.onCompleted();

            // Only the profile of task-2 is parsed.
            parser.verify(() -> PprofParser.parseProfile(any(InputStream.class), anyInt()), times(1));
        }
        verify(responseObserver, never()).onError(any());
        verify(responseObserver).onCompleted();
    }

    @Test
    public void dropProfileOfUnknownTaskAndKeepStream() {
        when(profileTaskCache.getProfileTaskById("task-1")).thenReturn(task("task-1"));
        try (MockedStatic<PprofParser> parser = mockStatic(PprofParser.class, CALLS_REAL_METHODS)) {
            StreamObserver<GoProfileData> stream = handler(1024).goProfileReport(responseObserver);
            stream.onNext(profileData("unknown", new byte[] {1}, false));
            stream.onNext(profileData("unknown", new byte[] {2}, false));
            stream.onNext(profileData("unknown", new byte[] {3}, true));
            stream.onNext(profileData("task-1", PROFILE, true));
            stream.onCompleted();

            // Only the profile of task-1 is parsed.
            parser.verify(() -> PprofParser.parseProfile(any(InputStream.class), anyInt()), times(1));
        }
        verify(profileTaskCache, times(1)).getProfileTaskById("unknown");
        verify(responseObserver, never()).onError(any());
        verify(responseObserver).onCompleted();
    }

    @Test
    public void dropProfileWhenTheTaskLookupFailsAndKeepStream() {
        when(profileTaskCache.getProfileTaskById("task-1")).thenThrow(new IllegalStateException("storage is down"));
        when(profileTaskCache.getProfileTaskById("task-2")).thenReturn(task("task-2"));
        try (MockedStatic<PprofParser> parser = mockStatic(PprofParser.class, CALLS_REAL_METHODS)) {
            StreamObserver<GoProfileData> stream = handler(1024).goProfileReport(responseObserver);
            stream.onNext(profileData("task-1", PROFILE, true));
            stream.onNext(profileData("task-2", PROFILE, true));
            stream.onCompleted();

            // Only the profile of task-2 is parsed.
            parser.verify(() -> PprofParser.parseProfile(any(InputStream.class), anyInt()), times(1));
        }
        verify(responseObserver, never()).onError(any());
        verify(responseObserver).onCompleted();
    }

    @Test
    public void lastChunkWithEmptyTaskIdEndsTheProfile() {
        when(profileTaskCache.getProfileTaskById("task-1")).thenReturn(task("task-1"));
        try (MockedStatic<PprofParser> parser = mockStatic(PprofParser.class, CALLS_REAL_METHODS)) {
            StreamObserver<GoProfileData> stream = handler(PROFILE.length).goProfileReport(responseObserver);
            stream.onNext(profileData("task-1", new byte[PROFILE.length + 1], false));
            stream.onNext(profileData("", new byte[0], true));
            // The next profile of the same task is not taken for the rest of the dropped one.
            stream.onNext(profileData("task-1", PROFILE, true));

            parser.verify(() -> PprofParser.parseProfile(any(InputStream.class), anyInt()), times(1));
        }
    }

    @Test
    public void dropProfileWhenTheFoundTaskIdDiffersInCase() {
        when(profileTaskCache.getProfileTaskById("Task-1")).thenReturn(task("task-1"));
        try (MockedStatic<PprofParser> parser = mockStatic(PprofParser.class, CALLS_REAL_METHODS)) {
            StreamObserver<GoProfileData> stream = handler(1024).goProfileReport(responseObserver);
            stream.onNext(profileData("Task-1", PROFILE, true));

            parser.verify(() -> PprofParser.parseProfile(any(InputStream.class), anyInt()), never());
        }
    }

    @Test
    public void rejectNonPositiveMaxSize() {
        assertThrows(IllegalArgumentException.class, () -> handler(0));
    }

    /**
     * The service and the instance are registered, and the task is created, under the names cut to the length limit.
     */
    @Test
    public void sendTheTaskToAnAgentWithLongNames() {
        when(profileTaskCache.getProfileTaskList(SERVICE_ID)).thenReturn(List.of(task("task-1", 1)));

        assertEquals(INSTANCE_ID, instanceOfTheTaskLog(() -> handler(1024).getProfileTaskCommands(
            ProfileTaskCommandQuery.newBuilder()
                                   .setService("checkout-service")
                                   .setServiceInstance("pod-1234567890")
                                   .build(),
            responseObserver
        )));

        final ArgumentCaptor<Commands> commands = ArgumentCaptor.forClass(Commands.class);
        verify(responseObserver).onNext(commands.capture());
        assertEquals(1, commands.getValue().getCommandsCount());
    }

    @Test
    public void logTheFinishedTaskOfAnAgentWithLongNames() {
        when(profileTaskCache.getProfileTaskById("task-1")).thenReturn(task("task-1", 1));

        assertEquals(INSTANCE_ID, instanceOfTheTaskLog(() -> handler(1024).reportTaskFinish(
            ProfileTaskFinishReport.newBuilder()
                                   .setService("checkout-service")
                                   .setServiceInstance("pod-1234567890")
                                   .setTaskId("task-1")
                                   .build(),
            responseObserver
        )));
    }

    private static String instanceOfTheTaskLog(final Runnable request) {
        final RecordStreamProcessor processor = mock(RecordStreamProcessor.class);
        try (MockedStatic<RecordStreamProcessor> mocked = mockStatic(RecordStreamProcessor.class)) {
            mocked.when(RecordStreamProcessor::getInstance).thenReturn(processor);
            request.run();
        }
        final ArgumentCaptor<ProfileTaskLogRecord> log = ArgumentCaptor.forClass(ProfileTaskLogRecord.class);
        verify(processor).in(log.capture());
        return log.getValue().getInstanceId();
    }

    private ProfileTaskServiceHandler handler(int profileMaxSize) {
        return new ProfileTaskServiceHandler(
            profileTaskCache, new CommandService(null),
            new NamingControl(MAX_LENGTH, MAX_LENGTH, MAX_LENGTH, new EndpointNameGrouping()), profileMaxSize
        );
    }

    private static ByteString buffered(StreamObserver<GoProfileData> stream) throws Exception {
        Field field = stream.getClass().getDeclaredField("profileBytes");
        field.setAccessible(true);
        return (ByteString) field.get(stream);
    }

    private static ProfileTask task(String id) {
        return ProfileTask.builder().id(id).build();
    }

    private static ProfileTask task(final String id, final long createTime) {
        return ProfileTask.builder().id(id).endpointName("/checkout").createTime(createTime).build();
    }

    private static GoProfileData profileData(String taskId, byte[] payload, boolean last) {
        return GoProfileData.newBuilder()
                            .setTaskId(taskId)
                            .setPayload(ByteString.copyFrom(payload))
                            .setIsLast(last)
                            .build();
    }
}
