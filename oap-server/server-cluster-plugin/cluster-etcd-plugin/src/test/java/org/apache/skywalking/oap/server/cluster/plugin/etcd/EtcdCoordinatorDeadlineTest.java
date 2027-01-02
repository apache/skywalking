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

import io.etcd.jetcd.Client;
import io.etcd.jetcd.api.AuthGrpc;
import io.etcd.jetcd.api.AuthenticateRequest;
import io.etcd.jetcd.api.AuthenticateResponse;
import io.etcd.jetcd.api.Event;
import io.etcd.jetcd.api.KVGrpc;
import io.etcd.jetcd.api.KeyValue;
import io.etcd.jetcd.api.LeaseGrantRequest;
import io.etcd.jetcd.api.LeaseGrantResponse;
import io.etcd.jetcd.api.LeaseGrpc;
import io.etcd.jetcd.api.LeaseKeepAliveRequest;
import io.etcd.jetcd.api.LeaseKeepAliveResponse;
import io.etcd.jetcd.api.PutRequest;
import io.etcd.jetcd.api.PutResponse;
import io.etcd.jetcd.api.RangeRequest;
import io.etcd.jetcd.api.RangeResponse;
import io.etcd.jetcd.api.WatchGrpc;
import io.etcd.jetcd.api.WatchRequest;
import io.etcd.jetcd.api.WatchResponse;
import io.etcd.jetcd.support.CloseableClient;
import io.grpc.Context;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.apache.skywalking.oap.server.core.cluster.RemoteInstance;
import org.apache.skywalking.oap.server.core.remote.client.Address;
import org.apache.skywalking.oap.server.library.module.ModuleDefineHolder;
import org.apache.skywalking.oap.server.telemetry.api.HealthCheckMetrics;
import org.apache.skywalking.oap.server.testing.util.ReflectUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * Uses the real etcd client and a server that notes which calls have a time limit.
 */
@Timeout(60)
public class EtcdCoordinatorDeadlineTest {
    private static final long TTL_SECONDS = 30;

    private final Map<String, Boolean> limited = new ConcurrentHashMap<>();
    /**
     * The etcd client opens its two streams in the background.
     */
    private final CountDownLatch streams = new CountDownLatch(2);
    private final HealthCheckMetrics healthChecker = mock(HealthCheckMetrics.class);
    private volatile boolean readsFail;
    private volatile StreamObserver<WatchResponse> watch;
    private Server etcd;
    private EtcdCoordinator coordinator;

    @BeforeEach
    public void startEtcd() throws Exception {
        etcd = NettyServerBuilder.forPort(0)
                                 .intercept(new DeadlineNote())
                                 .addService(new Auth())
                                 .addService(new Kv())
                                 .addService(new Leases())
                                 .addService(new Watches())
                                 .build()
                                 .start();
        final ClusterModuleEtcdConfig config = new ClusterModuleEtcdConfig();
        config.setServiceName("oap");
        config.setEndpoints("http://127.0.0.1:" + etcd.getPort());
        config.setAuthentication(true);
        config.setUser("user");
        config.setPassword("password");
        coordinator = new EtcdCoordinator(mock(ModuleDefineHolder.class), config);
        ReflectUtil.setInternalState(coordinator, "healthChecker", healthChecker);
    }

    @AfterEach
    public void stopEtcd() {
        etcd.shutdownNow();
        final CloseableClient leaseRenewal = ReflectUtil.getInternalState(coordinator, "leaseRenewal");
        if (leaseRenewal != null) {
            leaseRenewal.close();
        }
        final ScheduledExecutorService registerExecutor = ReflectUtil.getInternalState(coordinator, "registerExecutor");
        registerExecutor.shutdownNow();
        final Client client = ReflectUtil.getInternalState(coordinator, "client");
        client.close();
    }

    @Test
    public void shouldLimitEveryCallButTheStreams() throws Exception {
        coordinator.start();
        coordinator.registerRemote(new RemoteInstance(new Address("10.0.0.1", 11800, true)));
        coordinator.queryRemoteNodes();
        assertTrue(streams.await(20, TimeUnit.SECONDS));

        assertEquals(Map.of(
            "etcdserverpb.Auth/Authenticate", true,
            "etcdserverpb.KV/Range", true,
            "etcdserverpb.KV/Put", true,
            "etcdserverpb.Lease/LeaseGrant", true,
            "etcdserverpb.Lease/LeaseKeepAlive", false,
            "etcdserverpb.Watch/Watch", false
        ), limited);
    }

    @Test
    public void shouldKeepWatchingWhenTheNodesCannotBeRead() throws Exception {
        final BlockingQueue<List<RemoteInstance>> updates = new LinkedBlockingQueue<>();
        coordinator.registerWatcher(updates::add);
        coordinator.start();
        coordinator.registerRemote(new RemoteInstance(new Address("10.0.0.1", 11800, true)));
        assertTrue(streams.await(20, TimeUnit.SECONDS));
        clearInvocations(healthChecker);

        readsFail = true;
        sendNodeChange(1);
        // Once by the read, and once by the watch.
        verify(healthChecker, timeout(20_000).times(2)).unHealth(any(Throwable.class));
        assertTrue(updates.isEmpty());

        readsFail = false;
        sendNodeChange(2);
        final List<RemoteInstance> nodes = updates.poll(20, TimeUnit.SECONDS);
        assertNotNull(nodes);
        assertEquals(1, nodes.size());
    }

    private void sendNodeChange(final long revision) {
        watch.onNext(WatchResponse.newBuilder()
                                  .setWatchId(1)
                                  .addEvents(Event.newBuilder()
                                                  .setType(Event.EventType.PUT)
                                                  .setKv(KeyValue.newBuilder().setModRevision(revision)))
                                  .build());
    }

    private class DeadlineNote implements ServerInterceptor {
        @Override
        public <REQ, RESP> ServerCall.Listener<REQ> interceptCall(final ServerCall<REQ, RESP> call,
                                                                  final Metadata headers,
                                                                  final ServerCallHandler<REQ, RESP> next) {
            limited.merge(
                call.getMethodDescriptor().getFullMethodName(), Context.current().getDeadline() != null,
                Boolean::logicalAnd
            );
            return next.startCall(call, headers);
        }
    }

    private static class Auth extends AuthGrpc.AuthImplBase {
        @Override
        public void authenticate(final AuthenticateRequest request,
                                 final StreamObserver<AuthenticateResponse> observer) {
            answer(observer, AuthenticateResponse.newBuilder().setToken("token").build());
        }
    }

    private class Kv extends KVGrpc.KVImplBase {
        private volatile KeyValue node;

        @Override
        public void range(final RangeRequest request, final StreamObserver<RangeResponse> observer) {
            if (readsFail) {
                observer.onError(Status.DEADLINE_EXCEEDED.asRuntimeException());
            } else {
                answer(observer, node == null ? RangeResponse.getDefaultInstance()
                    : RangeResponse.newBuilder().addKvs(node).build());
            }
        }

        @Override
        public void put(final PutRequest request, final StreamObserver<PutResponse> observer) {
            node = KeyValue.newBuilder().setKey(request.getKey()).setValue(request.getValue()).build();
            answer(observer, PutResponse.getDefaultInstance());
        }
    }

    private class Leases extends LeaseGrpc.LeaseImplBase {
        @Override
        public void leaseGrant(final LeaseGrantRequest request, final StreamObserver<LeaseGrantResponse> observer) {
            answer(observer, LeaseGrantResponse.newBuilder().setID(1).setTTL(TTL_SECONDS).build());
        }

        @Override
        public StreamObserver<LeaseKeepAliveRequest> leaseKeepAlive(
            final StreamObserver<LeaseKeepAliveResponse> observer) {
            streams.countDown();
            return new Requests<>(
                () -> observer.onNext(LeaseKeepAliveResponse.newBuilder().setID(1).setTTL(TTL_SECONDS).build()));
        }
    }

    private class Watches extends WatchGrpc.WatchImplBase {
        @Override
        public StreamObserver<WatchRequest> watch(final StreamObserver<WatchResponse> observer) {
            return new Requests<>(() -> {
                observer.onNext(WatchResponse.newBuilder().setCreated(true).setWatchId(1).build());
                watch = observer;
                streams.countDown();
            });
        }
    }

    private static class Requests<T> implements StreamObserver<T> {
        private final Runnable answer;

        private Requests(final Runnable answer) {
            this.answer = answer;
        }

        @Override
        public void onNext(final T request) {
            answer.run();
        }

        @Override
        public void onError(final Throwable t) {
        }

        @Override
        public void onCompleted() {
        }
    }

    private static <T> void answer(final StreamObserver<T> observer, final T response) {
        observer.onNext(response);
        observer.onCompleted();
    }
}
