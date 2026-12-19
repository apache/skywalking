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
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.apache.skywalking.apm.network.common.v3.Commands;
import org.apache.skywalking.apm.network.language.profile.v3.GoProfileData;
import org.apache.skywalking.oap.server.core.cache.ProfileTaskCache;
import org.apache.skywalking.oap.server.core.command.CommandService;
import org.apache.skywalking.oap.server.core.query.type.ProfileTask;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class ProfileTaskServiceHandlerTest {

    @Test
    @SuppressWarnings("unchecked")
    public void acceptChunkedProfileWithinLimit() throws Exception {
        ProfileTaskCache profileTaskCache = mock(ProfileTaskCache.class);
        CommandService commandService = mock(CommandService.class);
        StreamObserver<Commands> responseObserver = mock(StreamObserver.class);
        when(profileTaskCache.getProfileTaskById("task-1")).thenReturn(new ProfileTask());

        ProfileTaskServiceHandler handler = new ProfileTaskServiceHandler(profileTaskCache, commandService, 1024);
        StreamObserver<GoProfileData> requestObserver = handler.goProfileReport(responseObserver);

        byte[] payload = ProfileProto.Profile.newBuilder().addStringTable("").build().toByteArray();
        requestObserver.onNext(profileData("task-1", new byte[]{payload[0]}, false));
        requestObserver.onNext(profileData("task-1", new byte[]{payload[1]}, true));
        requestObserver.onCompleted();

        verify(responseObserver).onNext(any(Commands.class));
        verify(responseObserver).onCompleted();
        verify(responseObserver, never()).onError(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void rejectStreamExceedingMaxSize() {
        ProfileTaskCache profileTaskCache = mock(ProfileTaskCache.class);
        CommandService commandService = mock(CommandService.class);
        StreamObserver<Commands> responseObserver = mock(StreamObserver.class);
        when(profileTaskCache.getProfileTaskById("task-1")).thenReturn(new ProfileTask());

        ProfileTaskServiceHandler handler = new ProfileTaskServiceHandler(profileTaskCache, commandService, 16);
        StreamObserver<GoProfileData> requestObserver = handler.goProfileReport(responseObserver);

        requestObserver.onNext(profileData("task-1", new byte[17], false));

        ArgumentCaptor<Throwable> captor = ArgumentCaptor.forClass(Throwable.class);
        verify(responseObserver).onError(captor.capture());
        assertEquals(Status.Code.RESOURCE_EXHAUSTED, Status.fromThrowable(captor.getValue()).getCode());
        verify(responseObserver, never()).onCompleted();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void rejectUnknownTaskId() {
        ProfileTaskCache profileTaskCache = mock(ProfileTaskCache.class);
        CommandService commandService = mock(CommandService.class);
        StreamObserver<Commands> responseObserver = mock(StreamObserver.class);
        when(profileTaskCache.getProfileTaskById("unknown")).thenReturn(null);

        ProfileTaskServiceHandler handler = new ProfileTaskServiceHandler(profileTaskCache, commandService, 1024);
        StreamObserver<GoProfileData> requestObserver = handler.goProfileReport(responseObserver);

        requestObserver.onNext(profileData("unknown", new byte[]{1}, true));

        ArgumentCaptor<Throwable> captor = ArgumentCaptor.forClass(Throwable.class);
        verify(responseObserver).onError(captor.capture());
        assertEquals(Status.Code.INVALID_ARGUMENT, Status.fromThrowable(captor.getValue()).getCode());
    }

    @Test
    public void rejectNonPositiveMaxSize() {
        ProfileTaskCache profileTaskCache = mock(ProfileTaskCache.class);
        CommandService commandService = mock(CommandService.class);
        assertThrows(
            IllegalArgumentException.class,
            () -> new ProfileTaskServiceHandler(profileTaskCache, commandService, 0)
        );
    }

    private static GoProfileData profileData(String taskId, byte[] payload, boolean last) {
        return GoProfileData.newBuilder()
                            .setTaskId(taskId)
                            .setPayload(ByteString.copyFrom(payload))
                            .setIsLast(last)
                            .build();
    }
}
