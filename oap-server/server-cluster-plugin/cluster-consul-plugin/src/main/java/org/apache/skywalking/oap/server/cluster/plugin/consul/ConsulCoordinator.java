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

import com.google.common.base.Strings;
import org.kiwiproject.consul.AgentClient;
import org.kiwiproject.consul.Consul;
import org.kiwiproject.consul.HealthClient;
import org.kiwiproject.consul.cache.ConsulCache;
import org.kiwiproject.consul.cache.ServiceHealthCache;
import org.kiwiproject.consul.cache.ServiceHealthKey;
import org.kiwiproject.consul.model.agent.ImmutableRegistration;
import org.kiwiproject.consul.model.agent.Registration;
import org.kiwiproject.consul.model.health.ServiceHealth;
import org.kiwiproject.consul.option.QueryOptions;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.cluster.ClusterCoordinator;
import org.apache.skywalking.oap.server.core.cluster.ClusterHealthStatus;
import org.apache.skywalking.oap.server.core.cluster.OAPNodeChecker;
import org.apache.skywalking.oap.server.core.cluster.RemoteInstance;
import org.apache.skywalking.oap.server.core.cluster.ServiceQueryException;
import org.apache.skywalking.oap.server.core.cluster.ServiceRegisterException;
import org.apache.skywalking.oap.server.core.remote.client.Address;
import org.apache.skywalking.oap.server.library.module.ModuleDefineHolder;
import org.apache.skywalking.oap.server.library.util.CollectionUtils;
import org.apache.skywalking.oap.server.library.util.StringUtil;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.HealthCheckMetrics;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.api.MetricsTag;

@Slf4j
public class ConsulCoordinator extends ClusterCoordinator {

    private final ModuleDefineHolder manager;
    private final Consul client;
    private final String serviceName;
    private final ClusterModuleConsulConfig config;
    private volatile Address selfAddress;
    /**
     * Null until this node is registered, and always in a node that only receives data, as it is never registered.
     */
    private volatile Registration selfRegistration;
    private HealthCheckMetrics healthChecker;

    public ConsulCoordinator(final ModuleDefineHolder manager,
                             final ClusterModuleConsulConfig config,
                             final Consul client) {
        this.manager = manager;
        this.config = config;
        this.client = client;
        this.serviceName = config.getServiceName();
    }

    @Override
    public List<RemoteInstance> queryRemoteNodes() {
        final List<RemoteInstance> remoteInstances;
        try {
            HealthClient healthClient = client.healthClient();
            // Discover only "passing" nodes
            List<ServiceHealth> nodes = healthClient.getHealthyServiceInstances(serviceName).getResponse();
            remoteInstances = CollectionUtils.isEmpty(nodes) ? new ArrayList<>() : buildRemoteInstances(nodes);
            ClusterHealthStatus healthStatus = OAPNodeChecker.isHealth(remoteInstances);
            if (healthStatus.isHealth()) {
                this.healthChecker.health();
            } else {
                this.healthChecker.unHealth(healthStatus.getReason());
            }
        } catch (Throwable e) {
            healthChecker.unHealth(e);
            throw new ServiceQueryException(e.getMessage());
        }
        if (log.isDebugEnabled()) {
            remoteInstances.forEach(instance -> log.debug("Cosule cluster instance: {}", instance));
        }
        if (selfRegistration != null && remoteInstances.stream().noneMatch(it -> it.getAddress().isSelf())) {
            registerAgainIfLost(selfRegistration);
        }
        return remoteInstances;
    }

    /**
     * A registration belongs to the Consul agent that received it. It is lost when that agent restarts without its data
     * or goes down, and the client talks to the next address of the configuration then, whose agent doesn't know this
     * node. A node that is registered but doesn't pass its health check isn't in the list of nodes either, and must
     * stay as it is. There is no retry here, because the nodes are queried periodically.
     */
    private void registerAgainIfLost(final Registration registration) {
        try {
            final AgentClient agentClient = client.agentClient();
            if (agentClient.isRegistered(registration.getId())) {
                return;
            }
            agentClient.register(registration);
            log.warn("Registered {} again in Consul coordinator, the Consul agent didn't know it", selfAddress);
        } catch (Throwable e) {
            healthChecker.unHealth(e);
            log.error("Failed to register {} again in Consul coordinator", selfAddress, e);
        }
    }

    @Override
    public void registerRemote(RemoteInstance remoteInstance) throws ServiceRegisterException {
        if (needUsingInternalAddr()) {
            remoteInstance = new RemoteInstance(
                new Address(config.getInternalComHost(), config.getInternalComPort(), true));
        }
        this.selfAddress = remoteInstance.getAddress();
        try {
            AgentClient agentClient = client.agentClient();
            Registration registration = ImmutableRegistration.builder()
                                                             .id(remoteInstance.getAddress().toString())
                                                             .name(serviceName)
                                                             .address(remoteInstance.getAddress().getHost())
                                                             .port(remoteInstance.getAddress().getPort())
                                                             .check(Registration.RegCheck.grpc(
                                                                 remoteInstance.getAddress()
                                                                               .getHost() + ":" + remoteInstance
                                                                     .getAddress()
                                                                     .getPort(),
                                                                 5
                                                             )) // registers with a TTL of 5 seconds
                                                             .build();

            agentClient.register(registration);
            selfRegistration = registration;
            healthChecker.health();

        } catch (Throwable e) {
            healthChecker.unHealth(e);
            throw new ServiceRegisterException(e.getMessage());
        }
    }

    private void initHealthChecker() {
        if (healthChecker == null) {
            MetricsCreator metricCreator = manager.find(TelemetryModule.NAME)
                                                  .provider()
                                                  .getService(MetricsCreator.class);
            healthChecker = metricCreator.createHealthCheckerGauge(
                "cluster_consul", MetricsTag.EMPTY_KEY, MetricsTag.EMPTY_VALUE);
        }
    }

    private boolean needUsingInternalAddr() {
        return !Strings.isNullOrEmpty(config.getInternalComHost()) && config.getInternalComPort() > 0;
    }

    /**
     * Consul lists a node once per agent that has its registration. After this node was registered again at another
     * agent, the first agent can come back with the old registration.
     */
    private List<RemoteInstance> buildRemoteInstances(final Collection<ServiceHealth> nodes) {
        return nodes.stream()
                    .map(ServiceHealth::getService)
                    .filter(service -> StringUtil.isNotBlank(service.getAddress()))
                    .map(service -> new Address(service.getAddress(), service.getPort(), false))
                    .distinct()
                    .map(address -> {
                        address.setSelf(address.equals(selfAddress));
                        return new RemoteInstance(address);
                    })
                    .collect(Collectors.toList());
    }

    private void checkHealth(List<RemoteInstance> remoteInstances) {
        ClusterHealthStatus healthStatus = OAPNodeChecker.isHealth(remoteInstances);
        if (healthStatus.isHealth()) {
            this.healthChecker.health();
        } else {
            this.healthChecker.unHealth(healthStatus.getReason());
        }
    }

    @Override
    public void start() {
        initHealthChecker();
        ServiceHealthCache svHealth = ServiceHealthCache.newCache(client.healthClient(), serviceName, true,
                                                                  QueryOptions.BLANK, 5);
        svHealth.addListener(new ConsulEventListener());
        svHealth.start();
    }

    /**
     * Notice: If the consul version > v1.10.0, the `consul-client ConsulCache` will throw error response:
     * "org.kiwiproject.consul.ConsulException: Consul cluster has no elected leader" and fails to retrieve data.
     * This is a known issue but doesn't release yet, can refer to: https://github.com/rickfast/consul-client/pull/456
     */
    class ConsulEventListener implements ConsulCache.Listener<ServiceHealthKey, ServiceHealth> {
        @Override
        public void notify(final Map<ServiceHealthKey, ServiceHealth> newValues) {
            try {
                if (newValues.size() > 0) {
                    List<RemoteInstance> remoteInstances = buildRemoteInstances(newValues.values());
                    checkHealth(remoteInstances);
                    notifyWatchers(remoteInstances);
                }
            } catch (Throwable e) {
                healthChecker.unHealth(e);
                log.error("Failed to notify and update remote instances.", e);
            }
        }
    }
}
