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

import com.google.common.base.Strings;
import com.google.common.base.Throwables;
import com.google.common.util.concurrent.Uninterruptibles;
import com.google.gson.Gson;
import io.etcd.jetcd.ByteSequence;
import io.etcd.jetcd.Client;
import io.etcd.jetcd.ClientBuilder;
import io.etcd.jetcd.Lease;
import io.etcd.jetcd.Watch;
import io.etcd.jetcd.common.exception.ErrorCode;
import io.etcd.jetcd.common.exception.EtcdExceptionFactory;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.lease.LeaseKeepAliveResponse;
import io.etcd.jetcd.options.GetOption;
import io.etcd.jetcd.options.PutOption;
import io.etcd.jetcd.options.WatchOption;
import io.etcd.jetcd.support.CloseableClient;
import io.etcd.jetcd.watch.WatchResponse;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.MethodDescriptor;
import io.grpc.stub.StreamObserver;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.cluster.ClusterCoordinator;
import org.apache.skywalking.oap.server.library.util.StringUtil;
import org.apache.skywalking.oap.server.core.cluster.ClusterHealthStatus;
import org.apache.skywalking.oap.server.core.cluster.OAPNodeChecker;
import org.apache.skywalking.oap.server.core.cluster.RemoteInstance;
import org.apache.skywalking.oap.server.core.cluster.ServiceRegisterException;
import org.apache.skywalking.oap.server.core.remote.client.Address;
import org.apache.skywalking.oap.server.library.module.ModuleDefineHolder;
import org.apache.skywalking.oap.server.library.module.ModuleStartException;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.HealthCheckMetrics;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.api.MetricsTag;

@Slf4j
public class EtcdCoordinator extends ClusterCoordinator {
    private static final Gson GSON = new Gson().newBuilder().create();
    private static final long LEASE_TTL_SECONDS = 30;
    private static final long RETRY_SECONDS = 5;
    /**
     * Without a limit, the etcd client waits until etcd answers, so a registration during an outage or the startup would
     * not fail and nothing would be retried or logged.
     */
    private static final long REQUEST_TIMEOUT_SECONDS = 10;
    private static final long NOT_REGISTERED = 0;
    private final ModuleDefineHolder manager;
    private final ClusterModuleEtcdConfig config;
    private volatile Address selfAddress;
    private HealthCheckMetrics healthChecker;
    private ByteSequence registrationKey;
    private ByteSequence registrationValue;
    /**
     * The lease of the current registration, or {@link #NOT_REGISTERED} before the first one and while the node is
     * being registered again.
     */
    private final AtomicLong registeredLease = new AtomicLong(NOT_REGISTERED);
    private CloseableClient leaseRenewal;

    private final Client client;
    private final String serviceName;
    private final ByteSequence serviceNameBS;
    private final ScheduledExecutorService registerExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        final Thread thread = new Thread(r, "EtcdRegister");
        thread.setDaemon(true);
        return thread;
    });

    public EtcdCoordinator(final ModuleDefineHolder manager,
                           final ClusterModuleEtcdConfig config) throws ModuleStartException {
        if (Strings.isNullOrEmpty(config.getServiceName())) {
            throw new ModuleStartException("ServiceName cannot be empty.");
        }
        this.manager = manager;
        this.config = config;
        if (!config.getServiceName().endsWith("/")) {
            serviceName = config.getServiceName() + "/";
        } else {
            serviceName = config.getServiceName();
        }
        this.serviceNameBS = ByteSequence.from(serviceName, Charset.defaultCharset());
        ClientBuilder builder = Client.builder()
                                      .target(config.getEndpoints())
                                      .authority(config.getAuthority())
                                      .interceptor(new CallDeadline())
                                      .authInterceptors(new CallDeadline());
        if (StringUtil.isNotEmpty(config.getNamespace())) {
            builder.namespace(ByteSequence.from(config.getNamespace(), Charset.defaultCharset()));
        }
        if (config.isAuthentication()) {
            builder.user(ByteSequence.from(config.getUser(), Charset.defaultCharset()))
                   .password(ByteSequence.from(config.getPassword(), Charset.defaultCharset()));
        }
        this.client = builder.build();
    }

    @Override
    public List<RemoteInstance> queryRemoteNodes() {
        List<RemoteInstance> remoteInstances = new ArrayList<>();
        final long lease = registeredLease.get();
        try {
            final GetResponse response = readNodes().get();

            response.getKvs().forEach(kv -> {
                EtcdEndpoint endpoint = GSON.fromJson(
                    kv.getValue().toString(Charset.defaultCharset()),
                    EtcdEndpoint.class
                );
                Address address = new Address(endpoint.getHost(), endpoint.getPort(), false);
                if (address.equals(selfAddress)) {
                    address.setSelf(true);
                }
                remoteInstances.add(new RemoteInstance(address));
            });

            ClusterHealthStatus healthStatus = OAPNodeChecker.isHealth(remoteInstances);
            if (healthStatus.isHealth()) {
                this.healthChecker.health();
            } else {
                this.healthChecker.unHealth(healthStatus.getReason());
            }
        } catch (Throwable e) {
            healthChecker.unHealth(e);
            throw new RuntimeException(e);
        }
        if (log.isDebugEnabled()) {
            remoteInstances.forEach(instance -> log.debug("Etcd cluster instance: {}", instance));
        }
        // The entry can be gone although the current lease is renewed: the etcd client may repeat a write that ran into
        // the timeout later, and then the entry belongs to the lease of that attempt, which nobody renews.
        if (lease != NOT_REGISTERED && remoteInstances.stream().noneMatch(it -> it.getAddress().isSelf())) {
            registerAgain(lease, "it is not in the list of nodes");
        }
        return remoteInstances;
    }

    private CompletableFuture<GetResponse> readNodes() {
        return client.getKVClient().get(serviceNameBS, GetOption.newBuilder().withPrefix(serviceNameBS).build());
    }

    @Override
    public void registerRemote(RemoteInstance remoteInstance) throws ServiceRegisterException {
        if (needUsingInternalAddr()) {
            remoteInstance = new RemoteInstance(
                new Address(config.getInternalComHost(), config.getInternalComPort(), true));
        }

        this.selfAddress = remoteInstance.getAddress();
        final EtcdEndpoint endpoint = new EtcdEndpoint.Builder().serviceName(serviceName)
                                                                .host(selfAddress.getHost())
                                                                .port(selfAddress.getPort())
                                                                .build();
        // Every registration of this node uses this key, so it replaces the previous one.
        registrationKey = buildKey(serviceName, selfAddress, remoteInstance);
        registrationValue = ByteSequence.from(GSON.toJson(endpoint), Charset.defaultCharset());
        try {
            repeatUntilEtcdAnswers("register " + selfAddress, () -> {
                register();
                return null;
            });
        } catch (Throwable e) {
            throw new ServiceRegisterException(e);
        }
    }

    /**
     * Lets the startup wait for etcd, so OAP can be started before it. What etcd refuses, such as a wrong password,
     * still ends the startup.
     */
    private void repeatUntilEtcdAnswers(final String action, final Callable<?> callable) throws Exception {
        while (true) {
            try {
                callable.call();
                return;
            } catch (Throwable e) {
                healthChecker.unHealth(e);
                if (!isWithoutAnswer(e)) {
                    throw e;
                }
                log.error("Failed to {} in Etcd coordinator, as etcd does not answer, retry in {} seconds. {}",
                          action, RETRY_SECONDS, e.toString());
            }
            Uninterruptibles.sleepUninterruptibly(RETRY_SECONDS, TimeUnit.SECONDS);
        }
    }

    /**
     * The etcd client reports it in several ways: a TimeoutException, a gRPC status, or an EtcdException that has only
     * the code of the status.
     */
    private static boolean isWithoutAnswer(final Throwable e) {
        return Throwables.getCausalChain(e).stream().anyMatch(cause -> {
            final ErrorCode code = EtcdExceptionFactory.toEtcdException(cause).getErrorCode();
            return cause instanceof TimeoutException
                || code == ErrorCode.UNAVAILABLE
                || code == ErrorCode.DEADLINE_EXCEEDED;
        });
    }

    private void register() throws ExecutionException, InterruptedException, TimeoutException {
        final Lease leaseClient = client.getLeaseClient();
        final long leaseID = leaseClient.grant(LEASE_TTL_SECONDS, REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                        .get()
                                        .getID();
        client.getKVClient()
              .put(registrationKey, registrationValue, PutOption.newBuilder().withLeaseId(leaseID).build())
              .get(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        healthChecker.health();

        // The etcd client renews the lease until it calls onError or onCompleted, and etcd deletes the registration
        // when the lease runs out.
        final CloseableClient previousRenewal = leaseRenewal;
        leaseRenewal = leaseClient.keepAlive(leaseID, new StreamObserver<LeaseKeepAliveResponse>() {
            @Override
            public void onNext(final LeaseKeepAliveResponse response) {
                if (log.isDebugEnabled()) {
                    log.debug("Refresh lease id = {}, ttl = {}", response.getID(), response.getTTL());
                }
            }

            @Override
            public void onError(final Throwable throwable) {
                registerAgain(leaseID, "its lease can't be renewed: " + throwable.getMessage());
            }

            @Override
            public void onCompleted() {
                registerAgain(leaseID, "its lease was not renewed in time");
            }
        });
        // Comes last: from here on, a loss of this lease starts the next registration.
        registeredLease.set(leaseID);
        if (previousRenewal != null) {
            previousRenewal.close();
        }
    }

    /**
     * Registers this node in another thread, as the etcd client calls the observer of a lease in the thread that renews
     * the leases. The same loss can be noticed more than once, and only the first notice counts.
     */
    private void registerAgain(final long lostLease, final String reason) {
        if (registeredLease.compareAndSet(lostLease, NOT_REGISTERED)) {
            log.error("Register {} again in Etcd coordinator, {}", selfAddress, reason);
            healthChecker.unHealth(reason);
            scheduleRegistration(0);
        }
    }

    private void scheduleRegistration(final long delaySeconds) {
        registerExecutor.schedule(() -> {
            try {
                register();
                log.info("Registered {} again in Etcd coordinator", selfAddress);
            } catch (Throwable e) {
                log.error("Failed to register {} again in Etcd coordinator, retry in {} seconds",
                          selfAddress, RETRY_SECONDS, e);
                healthChecker.unHealth(e);
                scheduleRegistration(RETRY_SECONDS);
            }
        }, delaySeconds, TimeUnit.SECONDS);
    }

    private static ByteSequence buildKey(String serviceName, Address address, RemoteInstance instance) {
        String key = new StringBuilder(serviceName).append(address.getHost())
                                                   .append("_")
                                                   .append(instance.hashCode())
                                                   .toString();
        return ByteSequence.from(key, Charset.defaultCharset());
    }

    private boolean needUsingInternalAddr() {
        return !Strings.isNullOrEmpty(config.getInternalComHost()) && config.getInternalComPort() > 0;
    }

    private void initHealthChecker() {
        if (healthChecker == null) {
            MetricsCreator metricCreator = manager.find(TelemetryModule.NAME)
                                                  .provider()
                                                  .getService(MetricsCreator.class);
            healthChecker = metricCreator.createHealthCheckerGauge(
                "cluster_etcd", MetricsTag.EMPTY_KEY, MetricsTag.EMPTY_VALUE);
        }
    }

    @Override
    public void start() throws ModuleStartException {
        initHealthChecker();
        try {
            // With a user and a password, the etcd client gets a token from etcd here, and fails when it can't connect.
            repeatUntilEtcdAnswers("watch the nodes", () -> client.getWatchClient().watch(
                serviceNameBS, WatchOption.newBuilder().withPrefix(serviceNameBS).build(), new EtcdEventListener()));
            // The watch begins in the background. This is the only step that waits for etcd in a node that only receives
            // data, because it is never registered.
            repeatUntilEtcdAnswers("read the nodes", () -> readNodes().get(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS));
        } catch (Throwable e) {
            throw new ModuleStartException("Failed to start Etcd coordinator.", e);
        }
    }

    class EtcdEventListener implements Watch.Listener {
        @Override
        public void onNext(final WatchResponse response) {
            response.getEvents().forEach(event -> {
                switch (event.getEventType()) {
                    case DELETE:
                    case PUT:
                        if (log.isDebugEnabled()) {
                            String key = event.getKeyValue().getKey().toString(Charset.defaultCharset());
                            log.debug("{}: key = {}}", event.getEventType().name(), key);
                        }
                        updateWatchers();
                        break;
                    default:
                        break;
                }
            });
        }

        /**
         * The etcd client ends the watch for good when {@link #onNext} throws an exception.
         */
        private void updateWatchers() {
            try {
                notifyWatchers(queryRemoteNodes());
            } catch (Throwable e) {
                healthChecker.unHealth(e);
                log.error("Failed to notify and update remote instances.", e);
            }
        }

        @Override
        public void onError(final Throwable throwable) {
            log.error("Failed to notify RemoteInstances update.", throwable);
            healthChecker.unHealth(throwable);
        }

        @Override
        public void onCompleted() {
        }
    }

    /**
     * Ends each call that etcd doesn't answer, except for the streams that watch the nodes and renew the lease. The
     * etcd client holds a lock until its login is answered, so without this, one unanswered login blocks all later
     * calls.
     */
    private static class CallDeadline implements ClientInterceptor {
        @Override
        public <REQ, RESP> ClientCall<REQ, RESP> interceptCall(final MethodDescriptor<REQ, RESP> method,
                                                               final CallOptions options,
                                                               final Channel next) {
            return next.newCall(
                method,
                method.getType() == MethodDescriptor.MethodType.UNARY
                    ? options.withDeadlineAfter(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS) : options
            );
        }
    }
}
