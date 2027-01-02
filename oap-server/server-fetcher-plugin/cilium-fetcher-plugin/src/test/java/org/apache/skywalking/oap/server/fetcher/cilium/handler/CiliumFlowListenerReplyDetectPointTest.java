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

package org.apache.skywalking.oap.server.fetcher.cilium.handler;

import com.google.protobuf.BoolValue;
import com.google.protobuf.Timestamp;
import io.cilium.api.flow.Endpoint;
import io.cilium.api.flow.Flow;
import io.cilium.api.flow.FlowType;
import io.cilium.api.flow.HTTP;
import io.cilium.api.flow.L7FlowType;
import io.cilium.api.flow.Layer7;
import io.cilium.api.flow.TrafficDirection;
import io.cilium.api.flow.Verdict;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.source.CiliumEndpoint;
import org.apache.skywalking.oap.server.core.source.CiliumService;
import org.apache.skywalking.oap.server.core.source.DetectPoint;
import org.apache.skywalking.oap.server.core.source.ISource;
import org.apache.skywalking.oap.server.core.source.SourceReceiver;
import org.apache.skywalking.oap.server.fetcher.cilium.CiliumFetcherConfig;
import org.apache.skywalking.oap.server.fetcher.cilium.ExcludeRules;
import org.apache.skywalking.oap.server.fetcher.cilium.nodes.CiliumNode;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.library.util.FieldsHelper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CiliumFlowListenerReplyDetectPointTest {

    @BeforeAll
    static void initFieldMapping() {
        final String yaml = String.join(
            "\n",
            "serviceName: ${LABELS.app}",
            "serviceInstanceName: ${NAME}",
            ""
        );
        FieldsHelper.forClass(ServiceMetadata.class)
            .init(new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void preservesServerDetectPointAndEndpointForServerObservedReplyFlow() {
        final List<ISource> received = new ArrayList<>();
        final CiliumFlowListener listener = newListener(received);

        final Endpoint localServer = Endpoint.newBuilder()
            .setID(101)
            .setNamespace("default")
            .setPodName("orders-pod-1")
            .addLabels("k8s:app=orders")
            .build();
        final Endpoint remoteClient = Endpoint.newBuilder()
            .setID(0)
            .setNamespace("default")
            .setPodName("gateway-pod-1")
            .addLabels("k8s:app=gateway")
            .build();

        final Flow serverObservedReply = Flow.newBuilder()
            .setIsReply(BoolValue.of(true))
            .setTrafficDirection(TrafficDirection.EGRESS)
            .setVerdict(Verdict.FORWARDED)
            .setType(FlowType.L7)
            .setSource(localServer)
            .setDestination(remoteClient)
            .setTime(Timestamp.newBuilder().setSeconds(1_700_000_000L).build())
            .setL7(
                Layer7.newBuilder()
                    .setType(L7FlowType.RESPONSE)
                    .setLatencyNs(5_000_000L)
                    .setHttp(
                        HTTP.newBuilder()
                            .setCode(200)
                            .setMethod("GET")
                            .setProtocol("HTTP/1.1")
                            .setUrl("http://orders/checkout")
                            .build()
                    )
                    .build()
            )
            .build();

        listener.handleFlow(mock(CiliumNode.class), serverObservedReply);

        final List<CiliumService> services = received.stream()
            .filter(CiliumService.class::isInstance)
            .map(CiliumService.class::cast)
            .collect(Collectors.toList());
        assertEquals(1, services.size());
        assertEquals(DetectPoint.SERVER, services.get(0).getDetectPoint());
        assertEquals("orders", services.get(0).getServiceName());

        final List<CiliumEndpoint> endpoints = received.stream()
            .filter(CiliumEndpoint.class::isInstance)
            .map(CiliumEndpoint.class::cast)
            .collect(Collectors.toList());
        assertEquals(1, endpoints.size());
        assertEquals("orders", endpoints.get(0).getServiceName());
        assertEquals("GET:/checkout", endpoints.get(0).getEndpointName());
    }

    @Test
    void preservesClientDetectPointForClientObservedReplyFlow() {
        final List<ISource> received = new ArrayList<>();
        final CiliumFlowListener listener = newListener(received);

        final Endpoint remoteServer = Endpoint.newBuilder()
            .setID(0)
            .setNamespace("default")
            .setPodName("orders-pod-1")
            .addLabels("k8s:app=orders")
            .build();
        final Endpoint localClient = Endpoint.newBuilder()
            .setID(202)
            .setNamespace("default")
            .setPodName("gateway-pod-1")
            .addLabels("k8s:app=gateway")
            .build();

        final Flow clientObservedReply = Flow.newBuilder()
            .setIsReply(BoolValue.of(true))
            .setTrafficDirection(TrafficDirection.INGRESS)
            .setVerdict(Verdict.FORWARDED)
            .setType(FlowType.L7)
            .setSource(remoteServer)
            .setDestination(localClient)
            .setTime(Timestamp.newBuilder().setSeconds(1_700_000_000L).build())
            .setL7(
                Layer7.newBuilder()
                    .setType(L7FlowType.RESPONSE)
                    .setLatencyNs(5_000_000L)
                    .setHttp(
                        HTTP.newBuilder()
                            .setCode(200)
                            .setMethod("GET")
                            .setProtocol("HTTP/1.1")
                            .setUrl("http://orders/checkout")
                            .build()
                    )
                    .build()
            )
            .build();

        listener.handleFlow(mock(CiliumNode.class), clientObservedReply);

        final List<CiliumService> services = received.stream()
            .filter(CiliumService.class::isInstance)
            .map(CiliumService.class::cast)
            .collect(Collectors.toList());
        assertEquals(1, services.size());
        assertEquals(DetectPoint.CLIENT, services.get(0).getDetectPoint());
        assertEquals("gateway", services.get(0).getServiceName());

        final List<CiliumEndpoint> endpoints = received.stream()
            .filter(CiliumEndpoint.class::isInstance)
            .map(CiliumEndpoint.class::cast)
            .collect(Collectors.toList());
        assertEquals(0, endpoints.size());
    }

    private static CiliumFlowListener newListener(final List<ISource> received) {
        final ModuleManager moduleManager = mock(ModuleManager.class);
        final ModuleProviderHolder coreHolder = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder coreServices = mock(ModuleServiceHolder.class);
        final SourceReceiver receiver = mock(SourceReceiver.class);
        doAnswer(invocation -> {
            received.add(invocation.getArgument(0));
            return null;
        }).when(receiver).receive(any(ISource.class));

        when(moduleManager.find(CoreModule.NAME)).thenReturn(coreHolder);
        when(coreHolder.provider()).thenReturn(coreServices);
        when(coreServices.getService(SourceReceiver.class)).thenReturn(receiver);

        final CiliumFetcherConfig config = new CiliumFetcherConfig();
        final ExcludeRules excludeRules = mock(ExcludeRules.class);
        when(excludeRules.shouldExclude(any(Endpoint.class))).thenReturn(false);
        return new CiliumFlowListener(moduleManager, config, excludeRules);
    }
}
