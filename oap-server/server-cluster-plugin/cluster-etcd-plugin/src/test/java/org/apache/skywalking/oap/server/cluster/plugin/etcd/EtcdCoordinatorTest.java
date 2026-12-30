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

package org.apache.skywalking.oap.server.cluster.plugin.etcd;

import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.KV;
import io.etcd.jetcd.Lease;
import io.etcd.jetcd.kv.PutResponse;
import io.etcd.jetcd.lease.LeaseGrantResponse;
import io.etcd.jetcd.lease.LeaseKeepAliveResponse;
import io.etcd.jetcd.options.PutOption;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.skywalking.oap.server.core.cluster.RemoteInstance;
import org.apache.skywalking.oap.server.core.cluster.ServiceRegisterException;
import org.apache.skywalking.oap.server.core.remote.client.Address;
import org.apache.skywalking.oap.server.library.module.ModuleDefineHolder;
import org.apache.skywalking.oap.server.telemetry.api.HealthCheckMetrics;
import org.apache.skywalking.oap.server.testing.util.ReflectUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EtcdCoordinatorTest {
    private final Lease leases = mock(Lease.class);
    private final KV kv = mock(KV.class);
    private final HealthCheckMetrics healthChecker = mock(HealthCheckMetrics.class);
    /**
     * The registrations written to etcd, as "lease id -> value".
     */
    private final List<String> registrations = new ArrayList<>();
    private final List<ByteSequence> keys = new ArrayList<>();
    /**
     * What the etcd client calls when it stops renewing a lease, one per registration.
     */
    private final List<StreamObserver<LeaseKeepAliveResponse>> renewals = new ArrayList<>();
    private final List<Long> delays = new ArrayList<>();
    private EtcdCoordinator coordinator;

    @BeforeEach
    void setUp() throws Exception {
        final ClusterModuleEtcdConfig config = new ClusterModuleEtcdConfig();
        config.setServiceName("oap");
        config.setEndpoints("127.0.0.1:2379");
        coordinator = new EtcdCoordinator(mock(ModuleDefineHolder.class), config);

        final Client client = mock(Client.class);
        when(client.getLeaseClient()).thenReturn(leases);
        when(client.getKVClient()).thenReturn(kv);
        when(kv.put(any(), any(), any())).thenAnswer(invocation -> {
            keys.add(invocation.getArgument(0));
            registrations.add(invocation.<PutOption>getArgument(2).getLeaseId()
                                  + " -> " + invocation.<ByteSequence>getArgument(1).toString(StandardCharsets.UTF_8));
            return CompletableFuture.completedFuture(null);
        });
        when(leases.keepAlive(anyLong(), any())).thenAnswer(invocation -> {
            renewals.add(invocation.getArgument(1));
            return null;
        });
        final ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
        when(executor.schedule(any(Runnable.class), anyLong(), any(TimeUnit.class))).thenAnswer(invocation -> {
            delays.add(invocation.<TimeUnit>getArgument(2).toSeconds(invocation.getArgument(1)));
            invocation.<Runnable>getArgument(0).run();
            return null;
        });
        ReflectUtil.setInternalState(coordinator, "client", client);
        ReflectUtil.setInternalState(coordinator, "healthChecker", healthChecker);
        ReflectUtil.setInternalState(coordinator, "registerExecutor", executor);
    }

    /**
     * The etcd client completes the renewal of a lease it could not renew in time, such as after an outage of etcd.
     */
    @Test
    void registersAgainWhenTheLeaseRunsOut() throws Exception {
        when(leases.grant(anyLong(), eq(10L), eq(TimeUnit.SECONDS))).thenReturn(granted(1), granted(2), granted(3));
        coordinator.registerRemote(new RemoteInstance(new Address("10.0.0.1", 11800, true)));

        renewals.get(0).onCompleted();
        // The new lease can be lost too.
        renewals.get(1).onCompleted();

        assertRegisteredWithLeases(1, 2, 3);
        assertEquals(3, renewals.size());
        assertEquals(List.of(0L, 0L), delays);
    }

    /**
     * The renewal ends with an error when etcd doesn't know the lease, such as after a restart without its data.
     */
    @Test
    void registersAgainWhenEtcdDoesNotKnowTheLease() throws Exception {
        when(leases.grant(anyLong(), eq(10L), eq(TimeUnit.SECONDS))).thenReturn(granted(1), granted(2));
        coordinator.registerRemote(new RemoteInstance(new Address("10.0.0.1", 11800, true)));
        final RuntimeException notFound = new RuntimeException("etcdserver: requested lease not found");

        renewals.get(0).onError(notFound);

        assertRegisteredWithLeases(1, 2);
        final InOrder health = inOrder(healthChecker);
        health.verify(healthChecker).health();
        health.verify(healthChecker).unHealth(notFound);
        health.verify(healthChecker).health();
    }

    @Test
    void keepsTryingUntilItIsRegisteredAgain() throws Exception {
        when(leases.grant(anyLong(), eq(10L), eq(TimeUnit.SECONDS)))
            .thenReturn(granted(1), failed(), failed(), granted(2));
        coordinator.registerRemote(new RemoteInstance(new Address("10.0.0.1", 11800, true)));

        renewals.get(0).onCompleted();

        assertRegisteredWithLeases(1, 2);
        assertEquals(List.of(0L, 5L, 5L), delays);
    }

    /**
     * etcd can grant the lease and then not answer the write, which has no time limit in the etcd client.
     */
    @Test
    @SuppressWarnings("unchecked")
    void registersAgainWhenEtcdDoesNotAnswerTheWrite() throws Exception {
        when(leases.grant(anyLong(), eq(10L), eq(TimeUnit.SECONDS))).thenReturn(granted(1), granted(2), granted(3));
        final CompletableFuture<PutResponse> written = CompletableFuture.completedFuture(null);
        final CompletableFuture<PutResponse> unanswered = mock(CompletableFuture.class);
        when(unanswered.get(10L, TimeUnit.SECONDS)).thenThrow(new TimeoutException());
        doReturn(written, unanswered, written).when(kv).put(any(), any(), any());
        coordinator.registerRemote(new RemoteInstance(new Address("10.0.0.1", 11800, true)));

        renewals.get(0).onCompleted();

        assertEquals(List.of(0L, 5L), delays);
        verify(leases, never()).keepAlive(eq(2L), any());
        verify(leases).keepAlive(eq(3L), any());
    }

    /**
     * OAP can be started before etcd. Neither grant nor put is answered in time at first.
     */
    @Test
    @SuppressWarnings("unchecked")
    void waitsForEtcdAtTheFirstRegistration() throws Exception {
        final CompletableFuture<LeaseGrantResponse> notGranted = new CompletableFuture<>();
        notGranted.completeExceptionally(new ExecutionException(Status.DEADLINE_EXCEEDED.asRuntimeException()));
        when(leases.grant(anyLong(), eq(10L), eq(TimeUnit.SECONDS))).thenReturn(notGranted, granted(1), granted(2));
        final CompletableFuture<PutResponse> unanswered = mock(CompletableFuture.class);
        when(unanswered.get(10L, TimeUnit.SECONDS)).thenThrow(new TimeoutException());
        doReturn(unanswered, CompletableFuture.completedFuture(null)).when(kv).put(any(), any(), any());

        coordinator.registerRemote(new RemoteInstance(new Address("10.0.0.1", 11800, true)));

        verify(leases, times(1)).keepAlive(anyLong(), any());
        verify(leases).keepAlive(eq(2L), any());
        final InOrder health = inOrder(healthChecker);
        health.verify(healthChecker, times(2)).unHealth(any(Throwable.class));
        health.verify(healthChecker).health();
    }

    /**
     * OAP must not start with a cluster it can't join, so a first registration that etcd refuses is not repeated.
     */
    @Test
    void reportsAFailedFirstRegistration() {
        when(leases.grant(anyLong(), eq(10L), eq(TimeUnit.SECONDS))).thenReturn(failed());

        assertThrows(
            ServiceRegisterException.class,
            () -> coordinator.registerRemote(new RemoteInstance(new Address("10.0.0.1", 11800, true)))
        );
        assertEquals(List.of(), delays);
    }

    private void assertRegisteredWithLeases(final long... leaseIds) {
        final List<String> expected = new ArrayList<>();
        for (final long leaseId : leaseIds) {
            expected.add(leaseId + " -> {\"serviceName\":\"oap/\",\"host\":\"10.0.0.1\",\"port\":11800}");
        }
        assertEquals(expected, registrations);
        // Under another key the node would be in the list twice until the old lease runs out.
        assertEquals(1, new HashSet<>(keys).size());
    }

    private static CompletableFuture<LeaseGrantResponse> granted(final long leaseId) {
        return CompletableFuture.completedFuture(new LeaseGrantResponse(
            io.etcd.jetcd.api.LeaseGrantResponse.newBuilder().setID(leaseId).build()));
    }

    private static CompletableFuture<LeaseGrantResponse> failed() {
        final CompletableFuture<LeaseGrantResponse> response = new CompletableFuture<>();
        response.completeExceptionally(new RuntimeException("etcdserver: no leader"));
        return response;
    }
}
