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

import com.google.common.util.concurrent.ListenableFuture;
import com.google.gson.Gson;
import io.grpc.ManagedChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.alarm.AlarmModule;
import org.apache.skywalking.oap.server.core.alarm.AlarmRulesWatcherService;
import org.apache.skywalking.oap.server.core.alarm.AlarmStatusWatcherService;
import org.apache.skywalking.oap.server.core.alarm.provider.AlarmRulesWatcher;
import org.apache.skywalking.oap.server.core.alarm.provider.status.AlarmRuleDetail;
import org.apache.skywalking.oap.server.core.alarm.provider.status.AlarmRuleList;
import org.apache.skywalking.oap.server.core.alarm.provider.status.AlarmRunningContext;
import org.apache.skywalking.oap.server.core.alarm.provider.status.ClusterAlarmStatus;
import org.apache.skywalking.oap.server.core.alarm.provider.status.InstanceAlarmStatus;
import org.apache.skywalking.oap.server.core.remote.client.RemoteClient;
import org.apache.skywalking.oap.server.core.remote.client.RemoteClientManager;
import org.apache.skywalking.oap.server.core.remote.client.SelfRemoteClient;
import org.apache.skywalking.oap.server.core.remote.grpc.proto.AlarmRequest;
import org.apache.skywalking.oap.server.core.remote.grpc.proto.RemoteServiceGrpc;
import org.apache.skywalking.oap.server.core.remote.grpc.proto.StatusRequest;
import org.apache.skywalking.oap.server.core.remote.grpc.proto.StatusResponse;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.Service;

@Slf4j
public class AlarmStatusQueryService implements Service {
    /**
     * The deadline of each gRPC call to another OAP node, counted from when the call is sent. The calls are fanned
     * out in parallel and collected within one shared budget of the same length, so a stuck node cannot use up the
     * time of the healthy nodes.
     */
    private static final long SYNC_STATUS_DEADLINE_MS = 3_000L;
    private final ModuleManager moduleManager;
    private final static Gson GSON = new Gson();
    private AlarmRulesWatcher alarmRulesWatcher;
    private AlarmStatusWatcherService alarmStatusWatcher;
    private RemoteClientManager remoteClientManager;

    public AlarmStatusQueryService(final ModuleManager manager) {
        this.moduleManager = manager;
    }

    private AlarmRulesWatcher getAlarmRulesWatcher() {
        if (alarmRulesWatcher == null) {
            alarmRulesWatcher = (AlarmRulesWatcher) moduleManager.find(AlarmModule.NAME)
                                                                 .provider().getService(AlarmRulesWatcherService.class);
        }
        return alarmRulesWatcher;
    }

    private AlarmStatusWatcherService getAlarmStatusWatcher() {
        if (alarmStatusWatcher == null) {
            alarmStatusWatcher = moduleManager.find(AlarmModule.NAME)
                                              .provider().getService(AlarmStatusWatcherService.class);
        }
        return alarmStatusWatcher;
    }

    private RemoteClientManager getRemoteClientManager() {
        if (remoteClientManager == null) {
            remoteClientManager = moduleManager.find(CoreModule.NAME)
                                               .provider()
                                               .getService(RemoteClientManager.class);
        }
        return remoteClientManager;
    }

    public ClusterAlarmStatus<InstanceAlarmStatus<AlarmRuleList>> getAlarmRules() {
        return queryCluster(
            AlarmRequest.newBuilder()
                        .setRequestType(AlarmRequest.RequestType.GET_ALARM_RULES)
                        .build(),
            AlarmRuleList.class,
            () -> getAlarmStatusWatcher().getAlarmRules(),
            "alarm rule list"
        );
    }

    public ClusterAlarmStatus<InstanceAlarmStatus<AlarmRuleDetail>> getAlarmRuleById(final String ruleId) {
        return queryCluster(
            AlarmRequest.newBuilder()
                        .setRequestType(AlarmRequest.RequestType.GET_ALARM_RULE_BY_ID)
                        .setRuleId(ruleId)
                        .build(),
            AlarmRuleDetail.class,
            () -> getAlarmStatusWatcher().getAlarmRuleById(ruleId),
            "alarm rule detail by ID: " + ruleId
        );
    }

    public ClusterAlarmStatus<InstanceAlarmStatus<AlarmRunningContext>> getAlarmRuleContext(
        final String ruleId, final String entityName) {
        return queryCluster(
            AlarmRequest.newBuilder()
                        .setRequestType(AlarmRequest.RequestType.GET_ALARM_RULE_CONTEXT)
                        .setRuleId(ruleId)
                        .setEntityName(entityName)
                        .build(),
            AlarmRunningContext.class,
            () -> getAlarmStatusWatcher().getAlarmRuleContext(ruleId, entityName),
            "alarm running context by ruleId: " + ruleId + " and entityName: " + entityName
        );
    }

    private <T> ClusterAlarmStatus<InstanceAlarmStatus<T>> queryCluster(
        final AlarmRequest alarmRequest,
        final Class<T> resultType,
        final Supplier<String> selfQuery,
        final String what) {
        final List<RemoteClient> remoteClients = getRemoteClientManager().getRemoteClient();
        final List<InstanceAlarmStatus<T>> instances = new ArrayList<>(remoteClients.size());
        for (int i = 0; i < remoteClients.size(); i++) {
            instances.add(null);
        }
        final List<PendingQuery> pendingQueries = new ArrayList<>();
        final long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SYNC_STATUS_DEADLINE_MS);
        final StatusRequest statusRequest = StatusRequest.newBuilder().setAlarmRequest(alarmRequest).build();

        for (int i = 0; i < remoteClients.size(); i++) {
            final RemoteClient remoteClient = remoteClients.get(i);
            if (remoteClient instanceof SelfRemoteClient) {
                continue;
            }
            final ManagedChannel channel = remoteClient.getChannel();
            if (channel == null) {
                instances.set(i, toInstance(remoteClient, resultType, null, "channel not ready"));
                continue;
            }
            try {
                final RemoteServiceGrpc.RemoteServiceFutureStub stub =
                    RemoteServiceGrpc.newFutureStub(channel)
                                     .withDeadlineAfter(SYNC_STATUS_DEADLINE_MS, TimeUnit.MILLISECONDS);
                pendingQueries.add(new PendingQuery(i, remoteClient, stub.syncStatus(statusRequest)));
            } catch (RuntimeException e) {
                log.warn("Failed to get {} from node {}.", what, remoteClient.getAddress(), e);
                instances.set(i, toInstance(remoteClient, resultType, null, errorMessage(e)));
            }
        }

        // Query this node only after the remote calls are sent, so local work does not delay them.
        for (int i = 0; i < remoteClients.size(); i++) {
            final RemoteClient remoteClient = remoteClients.get(i);
            if (!(remoteClient instanceof SelfRemoteClient)) {
                continue;
            }
            String payload = null;
            String errorMsg = null;
            try {
                payload = selfQuery.get();
            } catch (RuntimeException e) {
                log.warn("Failed to get {} from node {}.", what, remoteClient.getAddress(), e);
                errorMsg = errorMessage(e);
            }
            instances.set(i, toInstance(remoteClient, resultType, payload, errorMsg));
        }

        for (final PendingQuery pending : pendingQueries) {
            String payload = null;
            String errorMsg = null;
            try {
                payload = pending.future.get(
                    Math.max(0L, deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS).getAlarmStatus();
            } catch (TimeoutException e) {
                pending.future.cancel(true);
                errorMsg = "timeout";
                log.warn("Timed out getting {} from node {}.", what, pending.remoteClient.getAddress());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                pending.future.cancel(true);
                errorMsg = "interrupted";
            } catch (ExecutionException e) {
                final Throwable cause = e.getCause() == null ? e : e.getCause();
                errorMsg = errorMessage(cause);
                log.warn("Failed to get {} from node {}.", what, pending.remoteClient.getAddress(), cause);
            }
            instances.set(pending.index, toInstance(pending.remoteClient, resultType, payload, errorMsg));
        }

        final ClusterAlarmStatus<InstanceAlarmStatus<T>> result = new ClusterAlarmStatus<>();
        result.setOapInstances(instances);
        return result;
    }

    private static <T> InstanceAlarmStatus<T> toInstance(final RemoteClient remoteClient,
                                                         final Class<T> resultType,
                                                         final String payload,
                                                         final String errorMsg) {
        final InstanceAlarmStatus<T> instance = new InstanceAlarmStatus<>();
        instance.setStatus(GSON.fromJson(payload, resultType));
        instance.setAddress(remoteClient.getAddress().toString());
        instance.setErrorMsg(errorMsg);
        return instance;
    }

    private static String errorMessage(final Throwable throwable) {
        return throwable.getMessage() == null ? throwable.getClass().getSimpleName() : throwable.getMessage();
    }

    private static final class PendingQuery {
        private final int index;
        private final RemoteClient remoteClient;
        private final ListenableFuture<StatusResponse> future;

        private PendingQuery(final int index,
                             final RemoteClient remoteClient,
                             final ListenableFuture<StatusResponse> future) {
            this.index = index;
            this.remoteClient = remoteClient;
            this.future = future;
        }
    }
}
