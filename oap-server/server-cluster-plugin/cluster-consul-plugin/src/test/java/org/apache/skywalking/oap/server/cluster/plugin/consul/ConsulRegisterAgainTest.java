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

package org.apache.skywalking.oap.server.cluster.plugin.consul;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.server.core.cluster.RemoteInstance;
import org.apache.skywalking.oap.server.core.remote.client.Address;
import org.apache.skywalking.oap.server.library.module.ModuleDefineHolder;
import org.apache.skywalking.oap.server.telemetry.api.HealthCheckMetrics;
import org.apache.skywalking.oap.server.testing.util.ReflectUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.kiwiproject.consul.AgentClient;
import org.kiwiproject.consul.Consul;
import org.kiwiproject.consul.ConsulException;
import org.kiwiproject.consul.HealthClient;
import org.kiwiproject.consul.model.ConsulResponse;
import org.kiwiproject.consul.model.agent.Registration;
import org.kiwiproject.consul.model.health.Service;
import org.kiwiproject.consul.model.health.ServiceHealth;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A node that Consul doesn't know anymore has to register itself again.
 */
public class ConsulRegisterAgainTest {
    private static final Address SELF = new Address("10.0.0.2", 1001, true);
    private static final Address OTHER = new Address("10.0.0.1", 1000, false);
    private static final String SELF_ID = "10.0.0.2_1001";

    private final AgentClient agentClient = mock(AgentClient.class);
    private final HealthCheckMetrics healthChecker = mock(HealthCheckMetrics.class);
    @SuppressWarnings("unchecked")
    private final ConsulResponse<List<ServiceHealth>> passingNodes = mock(ConsulResponse.class);
    private ConsulCoordinator coordinator;

    @BeforeEach
    public void setUp() {
        final HealthClient healthClient = mock(HealthClient.class);
        when(healthClient.getHealthyServiceInstances(anyString())).thenReturn(passingNodes);
        final Consul consul = mock(Consul.class);
        when(consul.healthClient()).thenReturn(healthClient);
        when(consul.agentClient()).thenReturn(agentClient);

        final ClusterModuleConsulConfig config = new ClusterModuleConsulConfig();
        config.setServiceName("my-service");
        coordinator = new ConsulCoordinator(mock(ModuleDefineHolder.class), config, consul);
        ReflectUtil.setInternalState(coordinator, "healthChecker", healthChecker);
    }

    @Test
    public void registersAgainWhenConsulLostTheRegistration() {
        coordinator.registerRemote(new RemoteInstance(SELF));
        listNodes(OTHER);
        when(agentClient.isRegistered(SELF_ID)).thenReturn(false);

        assertEquals(List.of(OTHER), queryAddresses());

        final ArgumentCaptor<Registration> registrations = ArgumentCaptor.forClass(Registration.class);
        verify(agentClient, times(2)).register(registrations.capture());
        assertEquals(registrations.getAllValues().get(0), registrations.getAllValues().get(1));
    }

    @Test
    public void registersAgainWhenConsulLostAllRegistrations() {
        coordinator.registerRemote(new RemoteInstance(SELF));
        listNodes();
        when(agentClient.isRegistered(SELF_ID)).thenReturn(false);

        assertEquals(List.of(), queryAddresses());

        verify(agentClient, times(2)).register(any(Registration.class));
    }

    @Test
    public void keepsTheRegistrationOfANodeThatIsListed() {
        coordinator.registerRemote(new RemoteInstance(SELF));
        listNodes(OTHER, SELF);

        assertEquals(List.of(OTHER, SELF), queryAddresses());

        verify(agentClient, never()).isRegistered(anyString());
        verify(agentClient, times(1)).register(any(Registration.class));
    }

    @Test
    public void keepsTheRegistrationOfANodeThatFailsItsHealthCheck() {
        coordinator.registerRemote(new RemoteInstance(SELF));
        listNodes(OTHER);
        when(agentClient.isRegistered(SELF_ID)).thenReturn(true);

        assertEquals(List.of(OTHER), queryAddresses());

        verify(agentClient, times(1)).register(any(Registration.class));
    }

    @Test
    public void doesNotRegisterANodeThatOnlyReceivesData() {
        listNodes(OTHER);

        assertEquals(List.of(OTHER), queryAddresses());

        verify(agentClient, never()).register(any(Registration.class));
    }

    @Test
    public void triesAgainAtTheNextQueryWhenTheRegistrationFails() {
        coordinator.registerRemote(new RemoteInstance(SELF));
        listNodes(OTHER);
        when(agentClient.isRegistered(SELF_ID)).thenReturn(false);
        final ConsulException failure = new ConsulException("connection refused");
        doThrow(failure).doNothing().when(agentClient).register(any(Registration.class));

        assertEquals(List.of(OTHER), queryAddresses());
        // The last state of the first query has to be the failure.
        final InOrder order = inOrder(healthChecker);
        order.verify(healthChecker).unHealth(failure);
        order.verifyNoMoreInteractions();

        assertEquals(List.of(OTHER), queryAddresses());
        verify(agentClient, times(3)).register(any(Registration.class));
        verify(healthChecker, times(1)).unHealth(any(Throwable.class));
    }

    @Test
    public void listsANodeOnceThatIsRegisteredAtTwoAgents() {
        coordinator.registerRemote(new RemoteInstance(SELF));
        listNodes(SELF, OTHER, SELF, OTHER);

        assertEquals(List.of(SELF, OTHER), queryAddresses());
    }

    private List<Address> queryAddresses() {
        return coordinator.queryRemoteNodes().stream().map(RemoteInstance::getAddress).collect(Collectors.toList());
    }

    private void listNodes(final Address... addresses) {
        final List<ServiceHealth> nodes = Arrays.stream(addresses).map(address -> {
            final Service service = mock(Service.class);
            when(service.getAddress()).thenReturn(address.getHost());
            when(service.getPort()).thenReturn(address.getPort());
            final ServiceHealth node = mock(ServiceHealth.class);
            when(node.getService()).thenReturn(service);
            return node;
        }).collect(Collectors.toList());
        when(passingNodes.getResponse()).thenReturn(nodes);
    }
}
