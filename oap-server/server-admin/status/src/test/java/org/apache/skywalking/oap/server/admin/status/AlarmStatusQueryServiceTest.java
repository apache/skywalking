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

package org.apache.skywalking.oap.server.admin.status;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.alarm.provider.status.InstanceAlarmStatus;
import org.apache.skywalking.oap.server.core.alarm.provider.status.AlarmRuleList;
import org.apache.skywalking.oap.server.core.remote.client.Address;
import org.apache.skywalking.oap.server.core.remote.client.RemoteClient;
import org.apache.skywalking.oap.server.core.remote.client.RemoteClientManager;
import org.apache.skywalking.oap.server.core.remote.grpc.proto.RemoteServiceGrpc;
import org.apache.skywalking.oap.server.core.remote.grpc.proto.StatusRequest;
import org.apache.skywalking.oap.server.core.remote.grpc.proto.StatusResponse;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class AlarmStatusQueryServiceTest {

    private Server server;
    private ManagedChannel channel;

    @AfterEach
    void tearDown() throws Exception {
        if (channel != null) {
            channel.shutdownNow().awaitTermination(1, TimeUnit.SECONDS);
        }
        if (server != null) {
            server.shutdownNow().awaitTermination(1, TimeUnit.SECONDS);
        }
    }

    @Test
    void aNodeThatNeverAnswersIsReportedWithinTheDeadline() throws Exception {
        final CountDownLatch neverAnswered = new CountDownLatch(1);
        final String name = InProcessServerBuilder.generateName();
        // No directExecutor on the server: the handler must hold its own thread, not the caller's, or the
        // deadline could never fire while the call waits.
        server = InProcessServerBuilder.forName(name)
                                       .addService(new RemoteServiceGrpc.RemoteServiceImplBase() {
                                           @Override
                                           public void syncStatus(final StatusRequest request,
                                                                  final StreamObserver<StatusResponse> responseObserver) {
                                               // Hold the response, as a stuck OAP node would, until the test ends.
                                               try {
                                                   neverAnswered.await();
                                               } catch (InterruptedException e) {
                                                   Thread.currentThread().interrupt();
                                               }
                                           }
                                       })
                                       .build().start();
        channel = InProcessChannelBuilder.forName(name).directExecutor().build();

        final RemoteClient remoteClient = Mockito.mock(RemoteClient.class);
        Mockito.when(remoteClient.getAddress()).thenReturn(new Address("10.0.0.1", 11800, false));
        Mockito.when(remoteClient.getChannel()).thenReturn(channel);

        final ModuleManager moduleManager = Mockito.mock(ModuleManager.class);
        final ModuleProviderHolder providerHolder = Mockito.mock(ModuleProviderHolder.class);
        final ModuleServiceHolder serviceHolder = Mockito.mock(ModuleServiceHolder.class);
        final RemoteClientManager remoteClientManager = Mockito.mock(RemoteClientManager.class);
        Mockito.when(moduleManager.find(CoreModule.NAME)).thenReturn(providerHolder);
        Mockito.when(providerHolder.provider()).thenReturn(serviceHolder);
        Mockito.when(serviceHolder.getService(RemoteClientManager.class)).thenReturn(remoteClientManager);
        Mockito.when(remoteClientManager.getRemoteClient()).thenReturn(Collections.singletonList(remoteClient));

        final AlarmStatusQueryService service = new AlarmStatusQueryService(moduleManager);
        final long start = System.nanoTime();
        final InstanceAlarmStatus<AlarmRuleList> node = service.getAlarmRules().getOapInstances().get(0);
        final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        // The deadline fails the call instead of holding the blocking thread for as long as the node hangs.
        Assertions.assertNotNull(node.getErrorMsg());
        Assertions.assertTrue(elapsedMs >= 2_000L, "waited for the deadline, not a fast failure: " + elapsedMs + "ms");
        Assertions.assertTrue(elapsedMs < 10_000L, "answered in " + elapsedMs + "ms, within the request timeout");
        neverAnswered.countDown();
    }
}
