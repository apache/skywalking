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
import io.etcd.jetcd.KeyValue;
import io.etcd.jetcd.kv.GetResponse;
import io.etcd.jetcd.options.GetOption;
import io.etcd.jetcd.options.PutOption;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.cluster.RemoteInstance;
import org.apache.skywalking.oap.server.core.remote.client.Address;
import org.apache.skywalking.oap.server.library.module.ModuleDefineHolder;
import org.apache.skywalking.oap.server.telemetry.api.HealthCheckMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.apache.skywalking.oap.server.testing.util.ReflectUtil;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.Charset;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;

@Slf4j
@Testcontainers
public class ClusterEtcdPluginIT {
    private ClusterModuleEtcdConfig etcdConfig;

    private Client client;

    private final HealthCheckMetrics healthChecker = mock(HealthCheckMetrics.class);

    private EtcdCoordinator coordinator;

    private final Address remoteAddress = new Address("10.0.0.1", 1000, false);
    private final Address selfRemoteAddress = new Address("10.0.0.2", 1001, true);
    private final Address internalAddress = new Address("10.0.0.3", 1002, false);

    private static final String SERVICE_NAME = "my-service";

    @Container
    public final GenericContainer<?> container =
        new GenericContainer<>(DockerImageName.parse("quay.io/coreos/etcd:v3.5.17"))
            .waitingFor(Wait.forLogMessage(".*ready to serve client requests.*", 1))
            .withEnv(Collections.singletonMap("ALLOW_NONE_AUTHENTICATION", "yes"))
            .withCommand(
                "etcd",
                "--advertise-client-urls", "http://0.0.0.0:2379",
                "--listen-client-urls", "http://0.0.0.0:2379"
            )
            .withExposedPorts(2379);

    @BeforeEach
    public void before() throws Exception {
        String baseUrl = container.getHost() + ":" + container.getMappedPort(2379);
        System.setProperty("etcd.endpoint", baseUrl);

        etcdConfig = new ClusterModuleEtcdConfig();
        etcdConfig.setEndpoints(baseUrl);
        etcdConfig.setNamespace("skywalking/");

        etcdConfig.setServiceName(SERVICE_NAME);
        doNothing().when(healthChecker).health();

        ModuleDefineHolder manager = mock(ModuleDefineHolder.class);
        coordinator = new EtcdCoordinator(manager, etcdConfig);

        client = ReflectUtil.getInternalState(coordinator, "client");
        ReflectUtil.setInternalState(coordinator, "healthChecker", healthChecker);
    }

    @Test
    public void registerRemote() throws Throwable {
        registerRemote(remoteAddress);
        clear();
    }

    @Test
    public void registerSelfRemote() throws Throwable {
        registerRemote(selfRemoteAddress);
        clear();
    }

    @Test
    public void registerRemoteUsingInternal() throws Throwable {
        etcdConfig.setInternalComHost(internalAddress.getHost());
        etcdConfig.setInternalComPort(internalAddress.getPort());
        etcdConfig.setServiceName(SERVICE_NAME);
        registerRemote(internalAddress);
        clear();
    }

    @Test
    public void queryRemoteNodes() throws Throwable {
        registerRemote(selfRemoteAddress);
        List<RemoteInstance> remoteInstances = coordinator.queryRemoteNodes();
        assertEquals(1, remoteInstances.size());

        RemoteInstance selfInstance = remoteInstances.get(0);
        velidate(selfRemoteAddress, selfInstance);
        clear();
    }

    /**
     * etcd deletes the registration with its lease, which it also loses when it restarts without its data.
     */
    @Test
    public void registersAgainWhenTheLeaseIsLost() throws Throwable {
        registerRemote(selfRemoteAddress);
        final long lostLease = registration().get(0).getLease();
        client.getLeaseClient().revoke(lostLease).get();

        // The etcd client learns that the lease is lost when it renews it the next time, within 10 seconds.
        List<KeyValue> registration = registration();
        for (int i = 0; i < 30 && registration.isEmpty(); i++) {
            Thread.sleep(1000);
            registration = registration();
        }

        assertEquals(1, registration.size());
        assertNotEquals(lostLease, registration.get(0).getLease());
        verifyRegistration(selfRemoteAddress, afterRegister());
        clear();
    }

    /**
     * The etcd client can repeat a write that ran into the timeout later, and moves the registration to a lease that
     * nobody renews.
     */
    @Test
    public void registersAgainWhenTheRegistrationWasMovedToAnotherLease() throws Throwable {
        registerRemote(selfRemoteAddress);
        final KeyValue registered = registration().get(0);
        final long otherLease = client.getLeaseClient().grant(60).get().getID();
        client.getKVClient().put(
            registered.getKey(), registered.getValue(), PutOption.newBuilder().withLeaseId(otherLease).build()).get();
        client.getLeaseClient().revoke(otherLease).get();

        assertEquals(0, coordinator.queryRemoteNodes().size());

        List<KeyValue> registration = registration();
        for (int i = 0; i < 100 && registration.isEmpty(); i++) {
            Thread.sleep(100);
            registration = registration();
        }
        assertEquals(1, registration.size());
        assertNotEquals(registered.getLease(), registration.get(0).getLease());
        verifyRegistration(selfRemoteAddress, afterRegister());
        clear();
    }

    private List<KeyValue> registration() throws Exception {
        final ByteSequence prefix = ByteSequence.from(SERVICE_NAME + "/", Charset.defaultCharset());
        return client.getKVClient().get(prefix, GetOption.newBuilder().withPrefix(prefix).build()).get().getKvs();
    }

    private void velidate(Address originArress, RemoteInstance instance) {
        Address instanceAddress = instance.getAddress();
        assertEquals(originArress.getHost(), instanceAddress.getHost());
        assertEquals(originArress.getPort(), instanceAddress.getPort());
    }

    private void registerRemote(Address address) throws Throwable {
        coordinator.registerRemote(new RemoteInstance(address));
        EtcdEndpoint endpoint = afterRegister();
        verifyRegistration(address, endpoint);
    }

    private EtcdEndpoint afterRegister() throws Throwable {
        List<RemoteInstance> list = coordinator.queryRemoteNodes();
        assertEquals(list.size(), 1L);
        return buildEndpoint(list.get(0));
    }

    private void clear() throws Throwable {
        ByteSequence prefix = ByteSequence.from(SERVICE_NAME + "/", Charset.defaultCharset());
        GetResponse response = client.getKVClient()
                                     .get(
                                         ByteSequence.EMPTY,
                                         GetOption.newBuilder().withPrefix(prefix).build()
                                     ).get();

        response.getKvs().forEach(e -> {
            try {
                client.getKVClient().delete(e.getKey()).get();
            } catch (Exception exp) {
                log.error("", exp);
            }
        });
    }

    private void verifyRegistration(Address remoteAddress, EtcdEndpoint endpoint) {
        assertNotNull(endpoint);
        assertEquals(SERVICE_NAME, endpoint.getServiceName());
        assertEquals(remoteAddress.getHost(), endpoint.getHost());
        assertEquals(remoteAddress.getPort(), endpoint.getPort());
    }

    private EtcdEndpoint buildEndpoint(RemoteInstance instance) {
        Address address = instance.getAddress();
        EtcdEndpoint endpoint = new EtcdEndpoint.Builder().host(address.getHost())
                                                          .port(address.getPort())
                                                          .serviceName(SERVICE_NAME)
                                                          .build();
        return endpoint;
    }

}
