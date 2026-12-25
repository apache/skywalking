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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.alarm.provider.status.AlarmRuleDetail;
import org.apache.skywalking.oap.server.core.alarm.provider.status.AlarmRuleList;
import org.apache.skywalking.oap.server.core.alarm.provider.status.AlarmRunningContext;
import org.apache.skywalking.oap.server.core.alarm.provider.status.InstanceAlarmStatus;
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
import org.junit.jupiter.api.Timeout;
import org.mockito.Mockito;

class AlarmStatusQueryServiceTest {

    private static final String RULE_ID = "rule-1";
    private static final String ENTITY_NAME = "svc";

    private final List<Server> servers = new ArrayList<>();
    private final List<ManagedChannel> channels = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (final ManagedChannel channel : channels) {
            channel.shutdownNow().awaitTermination(1, TimeUnit.SECONDS);
        }
        for (final Server server : servers) {
            server.shutdownNow().awaitTermination(1, TimeUnit.SECONDS);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void aNodeThatNeverAnswersIsReportedWithinTheDeadline() throws Exception {
        final CountDownLatch neverAnswered = new CountDownLatch(1);
        final AlarmStatusQueryService service = serviceWithNodes(
            Collections.singletonList(stuckNode(neverAnswered)));
        try {
            final long start = System.nanoTime();
            final InstanceAlarmStatus<AlarmRuleList> node = service.getAlarmRules().getOapInstances().get(0);
            final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            // The deadline fails the call instead of holding the blocking thread for as long as the node hangs.
            Assertions.assertNotNull(node.getErrorMsg());
            Assertions.assertTrue(elapsedMs >= 2_000L, "waited for the deadline, not a fast failure: " + elapsedMs + "ms");
            Assertions.assertTrue(elapsedMs < 10_000L, "answered in " + elapsedMs + "ms, within the request timeout");
        } finally {
            neverAnswered.countDown();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void aStuckNodeDoesNotBreakAlarmRulesFromTheHealthyNodeAfterIt() throws Exception {
        final CountDownLatch neverAnswered = new CountDownLatch(1);
        final AlarmStatusQueryService service = serviceWithNodes(
            Arrays.asList(stuckNode(neverAnswered), healthyNode()));
        try {
            final long start = System.nanoTime();
            final List<InstanceAlarmStatus<AlarmRuleList>> instances = service.getAlarmRules().getOapInstances();
            final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertStuckNode(instances.get(0));
            assertHealthyNode(instances.get(1));
            Assertions.assertEquals(RULE_ID, instances.get(1).getStatus().getRuleList().get(0).getId());
            Assertions.assertTrue(elapsedMs < 10_000L, "answered in " + elapsedMs + "ms, within one deadline");
        } finally {
            neverAnswered.countDown();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void aStuckNodeDoesNotBreakAlarmRuleDetailFromTheHealthyNodeAfterIt() throws Exception {
        final CountDownLatch neverAnswered = new CountDownLatch(1);
        final AlarmStatusQueryService service = serviceWithNodes(
            Arrays.asList(stuckNode(neverAnswered), healthyNode()));
        try {
            final long start = System.nanoTime();
            final List<InstanceAlarmStatus<AlarmRuleDetail>> instances =
                service.getAlarmRuleById(RULE_ID).getOapInstances();
            final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertStuckNode(instances.get(0));
            assertHealthyNode(instances.get(1));
            Assertions.assertEquals(RULE_ID, instances.get(1).getStatus().getRuleId());
            Assertions.assertEquals("sum(x) > 1", instances.get(1).getStatus().getExpression());
            Assertions.assertTrue(elapsedMs < 10_000L, "answered in " + elapsedMs + "ms, within one deadline");
        } finally {
            neverAnswered.countDown();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void aStuckNodeDoesNotBreakAlarmRuleContextFromTheHealthyNodeAfterIt() throws Exception {
        final CountDownLatch neverAnswered = new CountDownLatch(1);
        final AlarmStatusQueryService service = serviceWithNodes(
            Arrays.asList(stuckNode(neverAnswered), healthyNode()));
        try {
            final long start = System.nanoTime();
            final List<InstanceAlarmStatus<AlarmRunningContext>> instances =
                service.getAlarmRuleContext(RULE_ID, ENTITY_NAME).getOapInstances();
            final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertStuckNode(instances.get(0));
            assertHealthyNode(instances.get(1));
            Assertions.assertEquals(RULE_ID, instances.get(1).getStatus().getRuleId());
            Assertions.assertEquals(ENTITY_NAME, instances.get(1).getStatus().getEntityName());
            Assertions.assertTrue(elapsedMs < 10_000L, "answered in " + elapsedMs + "ms, within one deadline");
        } finally {
            neverAnswered.countDown();
        }
    }

    private static void assertStuckNode(final InstanceAlarmStatus<?> node) {
        Assertions.assertNotNull(node.getErrorMsg());
        Assertions.assertNull(node.getStatus());
    }

    private static void assertHealthyNode(final InstanceAlarmStatus<?> node) {
        Assertions.assertNull(node.getErrorMsg());
        Assertions.assertNotNull(node.getStatus());
    }

    private RemoteClient stuckNode(final CountDownLatch neverAnswered) throws Exception {
        final String name = InProcessServerBuilder.generateName();
        // No directExecutor on the server: the handler must hold its own thread, not the caller's, or the
        // deadline could never fire while the call waits.
        servers.add(InProcessServerBuilder.forName(name)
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
                                          .build().start());
        return node(name, "10.0.0.1");
    }

    private RemoteClient healthyNode() throws Exception {
        final String name = InProcessServerBuilder.generateName();
        servers.add(InProcessServerBuilder.forName(name)
                                          .addService(new RemoteServiceGrpc.RemoteServiceImplBase() {
                                              @Override
                                              public void syncStatus(final StatusRequest request,
                                                                     final StreamObserver<StatusResponse> responseObserver) {
                                                  final String status;
                                                  switch (request.getAlarmRequest().getRequestType()) {
                                                      case GET_ALARM_RULES:
                                                          status = "{\"ruleList\":[{\"id\":\"" + RULE_ID + "\"}]}";
                                                          break;
                                                      case GET_ALARM_RULE_BY_ID:
                                                          status = "{\"ruleId\":\""
                                                              + request.getAlarmRequest().getRuleId()
                                                              + "\",\"expression\":\"sum(x) > 1\"}";
                                                          break;
                                                      case GET_ALARM_RULE_CONTEXT:
                                                          status = "{\"ruleId\":\""
                                                              + request.getAlarmRequest().getRuleId()
                                                              + "\",\"entityName\":\""
                                                              + request.getAlarmRequest().getEntityName() + "\"}";
                                                          break;
                                                      default:
                                                          status = "{}";
                                                  }
                                                  responseObserver.onNext(
                                                      StatusResponse.newBuilder().setAlarmStatus(status).build());
                                                  responseObserver.onCompleted();
                                              }
                                          })
                                          .build().start());
        return node(name, "10.0.0.2");
    }

    private RemoteClient node(final String serverName, final String address) {
        final ManagedChannel channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();
        channels.add(channel);
        final RemoteClient remoteClient = Mockito.mock(RemoteClient.class);
        Mockito.when(remoteClient.getAddress()).thenReturn(new Address(address, 11800, false));
        Mockito.when(remoteClient.getChannel()).thenReturn(channel);
        return remoteClient;
    }

    private AlarmStatusQueryService serviceWithNodes(final List<RemoteClient> nodes) {
        final ModuleManager moduleManager = Mockito.mock(ModuleManager.class);
        final ModuleProviderHolder providerHolder = Mockito.mock(ModuleProviderHolder.class);
        final ModuleServiceHolder serviceHolder = Mockito.mock(ModuleServiceHolder.class);
        final RemoteClientManager remoteClientManager = Mockito.mock(RemoteClientManager.class);
        Mockito.when(moduleManager.find(CoreModule.NAME)).thenReturn(providerHolder);
        Mockito.when(providerHolder.provider()).thenReturn(serviceHolder);
        Mockito.when(serviceHolder.getService(RemoteClientManager.class)).thenReturn(remoteClientManager);
        Mockito.when(remoteClientManager.getRemoteClient()).thenReturn(nodes);
        return new AlarmStatusQueryService(moduleManager);
    }
}
