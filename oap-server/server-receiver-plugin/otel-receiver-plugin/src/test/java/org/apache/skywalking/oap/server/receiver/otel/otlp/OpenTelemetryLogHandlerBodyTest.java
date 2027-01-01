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
 */

package org.apache.skywalking.oap.server.receiver.otel.otlp;

import com.google.protobuf.ByteString;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.ArrayValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.common.v1.KeyValueList;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.ResourceLogs;
import io.opentelemetry.proto.logs.v1.ScopeLogs;
import io.opentelemetry.proto.resource.v1.Resource;
import java.util.ArrayList;
import java.util.List;
import org.apache.skywalking.apm.network.logging.v3.LogData;
import org.apache.skywalking.oap.log.analyzer.v2.module.LogAnalyzerModule;
import org.apache.skywalking.oap.log.analyzer.v2.provider.log.ILogAnalyzerService;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.library.module.Service;
import org.apache.skywalking.oap.server.receiver.otel.OtelMetricReceiverConfig;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.HistogramMetrics;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OpenTelemetryLogHandlerBodyTest {
    private final List<LogData.Builder> inputs = new ArrayList<>();

    @Test
    void nonStringBodiesAreRenderedAsText() {
        export(AnyValue.newBuilder().setIntValue(42).build());
        export(AnyValue.newBuilder().setBoolValue(true).build());
        export(AnyValue.newBuilder().setArrayValue(
            ArrayValue.newBuilder().addValues(string("a")).addValues(string("b"))).build());
        export(AnyValue.newBuilder().setKvlistValue(
            KeyValueList.newBuilder().addValues(
                KeyValue.newBuilder().setKey("level").setValue(string("error")))).build());
        export(AnyValue.newBuilder().setDoubleValue(1.5).build());
        export(AnyValue.newBuilder().setBytesValue(ByteString.copyFrom(new byte[] {1, 2, 3})).build());
        export(string("plain text"));
        export(AnyValue.getDefaultInstance());

        assertEquals("42", bodyText(0));
        assertEquals("true", bodyText(1));
        assertEquals("[\"a\",\"b\"]", bodyText(2));
        assertEquals("{\"level\":\"error\"}", bodyText(3));
        assertEquals("1.5", bodyText(4));
        assertEquals("AQID", bodyText(5));
        assertEquals("plain text", bodyText(6));
        assertEquals("", bodyText(7));
    }

    @Test
    void aStructuredBodyKeepsItsNestingAndTypes() {
        // The shape the Collector's k8sobjects receiver sends a watched Kubernetes event in.
        export(map(
            entry("type", string("ADDED")),
            entry("object", map(
                entry("message", string("Back-off \"restarting\"")),
                entry("metadata", map(entry("name", string("cart.17")))),
                entry("count", AnyValue.newBuilder().setIntValue(3).build()),
                entry("ratio", AnyValue.newBuilder().setDoubleValue(0.5).build()),
                entry("limit", AnyValue.newBuilder().setDoubleValue(Double.NaN).build()),
                entry("ready", AnyValue.newBuilder().setBoolValue(false).build()),
                entry("finalizers", AnyValue.newBuilder().setArrayValue(
                    ArrayValue.newBuilder().addValues(map(entry("id", string("a"))))).build()),
                entry("raw", AnyValue.newBuilder().setBytesValue(ByteString.copyFrom(new byte[] {1, 2, 3})).build()),
                entry("eventTime", AnyValue.getDefaultInstance())
            ))
        ));

        assertEquals(
            "{\"type\":\"ADDED\",\"object\":{\"message\":\"Back-off \\\"restarting\\\"\",\"metadata\":{\"name\":\"cart.17\"},"
                + "\"count\":3,\"ratio\":0.5,\"limit\":\"NaN\",\"ready\":false,\"finalizers\":[{\"id\":\"a\"}],"
                + "\"raw\":\"AQID\",\"eventTime\":null}}",
            bodyText(0));
    }

    private String bodyText(final int index) {
        return inputs.get(index).getBody().getText().getText();
    }

    private void export(final AnyValue body) {
        final OpenTelemetryLogHandler handler = new OpenTelemetryLogHandler();
        handler.init(manager(), new OtelMetricReceiverConfig());
        handler.processExport(ExportLogsServiceRequest.newBuilder().addResourceLogs(
            ResourceLogs.newBuilder()
                        .setResource(Resource.newBuilder().addAttributes(
                            KeyValue.newBuilder().setKey("service.name")
                                    .setValue(AnyValue.newBuilder().setStringValue("checkout"))))
                        .addScopeLogs(ScopeLogs.newBuilder().addLogRecords(
                            LogRecord.newBuilder()
                                     .setTimeUnixNano(1_700_000_000_000_000_000L)
                                     .setBody(body)))).build());
    }

    private static AnyValue map(final KeyValue... entries) {
        return AnyValue.newBuilder().setKvlistValue(
            KeyValueList.newBuilder().addAllValues(List.of(entries))).build();
    }

    private static KeyValue entry(final String key, final AnyValue value) {
        return KeyValue.newBuilder().setKey(key).setValue(value).build();
    }

    private static AnyValue string(final String value) {
        return AnyValue.newBuilder().setStringValue(value).build();
    }

    private ModuleManager manager() {
        final ILogAnalyzerService analyzer = mock(ILogAnalyzerService.class);
        doAnswer(inv -> {
            inputs.add(inv.getArgument(1));
            return null;
        }).when(analyzer).doAnalysis(any(), any());
        final MetricsCreator metricsCreator = mock(MetricsCreator.class);
        when(metricsCreator.createHistogramMetric(anyString(), anyString(), any(), any()))
            .thenReturn(new HistogramMetrics() {
                @Override
                public void observe(final double value) {
                }
            });
        final ModuleManager manager = mock(ModuleManager.class);
        provide(manager, LogAnalyzerModule.NAME, ILogAnalyzerService.class, analyzer);
        provide(manager, TelemetryModule.NAME, MetricsCreator.class, metricsCreator);
        return manager;
    }

    private static <T extends Service> void provide(
        final ModuleManager manager, final String module, final Class<T> type, final T service) {
        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        when(services.getService(type)).thenReturn(service);
        final ModuleProviderHolder provider = mock(ModuleProviderHolder.class);
        when(provider.provider()).thenReturn(services);
        when(manager.find(module)).thenReturn(provider);
    }
}
