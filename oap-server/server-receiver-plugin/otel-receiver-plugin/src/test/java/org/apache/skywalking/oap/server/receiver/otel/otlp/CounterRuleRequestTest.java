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

package org.apache.skywalking.oap.server.receiver.otel.otlp;

import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.metrics.v1.AggregationTemporality;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import io.opentelemetry.proto.metrics.v1.ResourceMetrics;
import io.opentelemetry.proto.metrics.v1.ScopeMetrics;
import io.opentelemetry.proto.metrics.v1.Sum;
import io.opentelemetry.proto.resource.v1.Resource;
import java.util.ArrayList;
import java.util.List;
import org.apache.skywalking.oap.meter.analyzer.v2.MetricConvert;
import org.apache.skywalking.oap.meter.analyzer.v2.prometheus.rule.MetricsRule;
import org.apache.skywalking.oap.meter.analyzer.v2.prometheus.rule.Rule;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterEntity;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterSystem;
import org.apache.skywalking.oap.server.core.analysis.meter.function.AcceptableValue;
import org.apache.skywalking.oap.server.core.analysis.worker.MetricsStreamProcessor;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.receiver.otel.OtelMetricReceiverConfig;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.none.MetricsCreatorNoop;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * From an OTLP request to the stored value, for a rule that sums the pods of a service away before the counter
 * function.
 */
public class CounterRuleRequestTest {
    private static final long START = 1_767_225_600_000L;

    private final List<Object> stored = new ArrayList<>();
    private MockedStatic<MetricsStreamProcessor> processors;
    private OpenTelemetryMetricRequestProcessor receiver;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void setUp() {
        MeterEntity.setNamingControl(new NamingControl(512, 512, 512, new EndpointNameGrouping()));
        final MetricsStreamProcessor processor = mock(MetricsStreamProcessor.class);
        processors = mockStatic(MetricsStreamProcessor.class);
        processors.when(MetricsStreamProcessor::getInstance).thenReturn(processor);

        final ModuleManager manager = mock(ModuleManager.class);
        final ModuleProviderHolder holder = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder provider = mock(ModuleServiceHolder.class);
        when(manager.find(TelemetryModule.NAME)).thenReturn(holder);
        when(holder.provider()).thenReturn(provider);
        when(provider.getService(MetricsCreator.class)).thenReturn(new MetricsCreatorNoop());
        receiver = new OpenTelemetryMetricRequestProcessor(manager, new OtelMetricReceiverConfig());

        final MeterSystem meterSystem = mock(MeterSystem.class);
        when(meterSystem.buildMetrics(anyString(), any())).thenAnswer(ignored -> {
            final AcceptableValue sink = mock(AcceptableValue.class);
            doAnswer(call -> stored.add(call.getArgument(1))).when(sink).accept(any(), any());
            return sink;
        });
        final Rule rule = new Rule();
        rule.setName("requests");
        rule.setMetricPrefix("meter");
        rule.setExpSuffix("service(['service_name'], Layer.GENERAL)");
        final MetricsRule requests = new MetricsRule();
        requests.setName("requests");
        requests.setExp("requests_total.sum(['service_name']).increase('PT1M')");
        rule.setMetricsRules(List.of(requests));
        receiver.addOrReplaceConverter("otel-rules:requests", new MetricConvert(rule, meterSystem));
    }

    @AfterEach
    public void tearDown() {
        processors.close();
        MeterEntity.setNamingControl(null);
    }

    @Test
    public void podsInRequestsOfTheirOwnDoNotMix() {
        assertEquals(List.of(), send(request("a", 0, 1000)));
        assertEquals(List.of(), send(request("b", 5, 50_000)));
        assertEquals(List.of(60L), send(request("a", 60, 1060)));
        assertEquals(List.of(6L), send(request("b", 65, 50_006)));
        // A repeated request, then a restart of pod b.
        assertEquals(List.of(60L), send(request("a", 60, 1060)));
        assertEquals(List.of(), send(request("b", 125, 4)));
        assertEquals(List.of(60L), send(request("a", 120, 1120)));
        assertEquals(List.of(6L), send(request("b", 185, 10)));
    }

    @Test
    public void minutesOfOneRequestAreComparedInTheirOrder() {
        send(request("a", 0, 1000));
        // The collector sends what it has buffered, the newest minute first.
        assertEquals(List.of(60L, 120L), send(request("a", 120, 1180, 60, 1060)));
    }

    private List<Object> send(final ExportMetricsServiceRequest request) {
        stored.clear();
        receiver.processMetricsRequest(request);
        return List.copyOf(stored);
    }

    private static ExportMetricsServiceRequest request(final String pod, final int... secondsAndValues) {
        final Sum.Builder sum = Sum.newBuilder()
                                   .setAggregationTemporality(
                                       AggregationTemporality.AGGREGATION_TEMPORALITY_CUMULATIVE)
                                   .setIsMonotonic(true);
        for (int i = 0; i < secondsAndValues.length; i += 2) {
            sum.addDataPoints(NumberDataPoint.newBuilder()
                                             .setTimeUnixNano((START + secondsAndValues[i] * 1000L) * 1_000_000L)
                                             .setAsInt(secondsAndValues[i + 1]));
        }
        return ExportMetricsServiceRequest.newBuilder().addResourceMetrics(
            ResourceMetrics.newBuilder()
                           .setResource(Resource.newBuilder()
                                                .addAttributes(attribute("service.name", "shop"))
                                                .addAttributes(attribute("pod", pod)))
                           .addScopeMetrics(ScopeMetrics.newBuilder().addMetrics(
                               Metric.newBuilder().setName("requests_total").setSum(sum)))).build();
    }

    private static KeyValue attribute(final String key, final String value) {
        return KeyValue.newBuilder().setKey(key).setValue(AnyValue.newBuilder().setStringValue(value)).build();
    }
}
