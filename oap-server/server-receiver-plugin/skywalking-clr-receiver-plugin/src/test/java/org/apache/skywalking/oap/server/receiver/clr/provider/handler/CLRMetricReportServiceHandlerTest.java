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

package org.apache.skywalking.oap.server.receiver.clr.provider.handler;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.grpc.stub.StreamObserver;
import java.util.List;
import org.apache.skywalking.apm.network.common.v3.Commands;
import org.apache.skywalking.apm.network.language.agent.v3.CLRMetric;
import org.apache.skywalking.apm.network.language.agent.v3.CLRMetricCollection;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.core.source.ISource;
import org.apache.skywalking.oap.server.core.source.SourceReceiver;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class CLRMetricReportServiceHandlerTest {
    private static final int MAX_LENGTH = 10;

    private SourceReceiver sourceReceiver;
    private CLRMetricReportServiceHandler handler;

    @BeforeEach
    public void setUp() {
        sourceReceiver = mock(SourceReceiver.class);
        final ModuleManager moduleManager = mock(ModuleManager.class);
        final ModuleProviderHolder core = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder coreServices = mock(ModuleServiceHolder.class);
        when(moduleManager.find(CoreModule.NAME)).thenReturn(core);
        when(core.provider()).thenReturn(coreServices);
        when(coreServices.getService(SourceReceiver.class)).thenReturn(sourceReceiver);
        when(coreServices.getService(NamingControl.class)).thenReturn(
            new NamingControl(MAX_LENGTH, MAX_LENGTH, MAX_LENGTH, new EndpointNameGrouping()));
        handler = new CLRMetricReportServiceHandler(moduleManager);
    }

    @Test
    public void namesTheServiceAndTheInstanceOfEverySource() {
        assertSourcesOf("checkout", "pod-1", collect("checkout", "pod-1"));
    }

    /**
     * The service and the instance are registered under the names cut to the length limit.
     */
    @Test
    public void cutsLongNamesLikeTheRegistration() {
        assertSourcesOf("checkout-s", "pod-123456", collect("checkout-service", "pod-1234567890"));
    }

    private List<ISource> collect(final String service, final String instance) {
        handler.collect(
            CLRMetricCollection.newBuilder()
                               .setService(service)
                               .setServiceInstance(instance)
                               .addMetrics(CLRMetric.newBuilder().setTime(System.currentTimeMillis()))
                               .build(),
            mockResponseObserver());
        final ArgumentCaptor<ISource> sources = ArgumentCaptor.forClass(ISource.class);
        verify(sourceReceiver, times(3)).receive(sources.capture());
        return sources.getAllValues();
    }

    @SuppressWarnings("unchecked")
    private static StreamObserver<Commands> mockResponseObserver() {
        return mock(StreamObserver.class);
    }

    private static void assertSourcesOf(final String service, final String instance, final List<ISource> sources) {
        final String serviceId = IDManager.ServiceID.buildId(service, true);
        final String instanceId = IDManager.ServiceInstanceID.buildId(serviceId, instance);
        for (final ISource source : sources) {
            final String type = source.getClass().getSimpleName();
            final JsonObject fields = JsonParser.parseString(source.toJson()).getAsJsonObject();
            assertEquals(instanceId, fields.get("entityId").getAsString(), type);
            assertEquals(instance, fields.get("name").getAsString(), type);
            assertEquals(serviceId, fields.get("serviceId").getAsString(), type);
            assertEquals(service, fields.get("serviceName").getAsString(), type);
        }
    }
}
