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
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.apache.skywalking.oap.server.core.trace.TraceSpansDropped;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.receiver.zipkin.SpanForwardService;
import org.apache.skywalking.oap.server.receiver.zipkin.ZipkinReceiverModule;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OTLPZipkinTraceStorageInvalidPortTest {
    private static final byte[] TRACE_ID = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};

    @Test
    void nonNumericPortAttributeDoesNotDropTheSpan() {
        final List<zipkin2.Span> forwarded = new ArrayList<>();
        final SpanForwardService forwardService = mock(SpanForwardService.class);
        doAnswer(inv -> forwarded.addAll(inv.getArgument(0))).when(forwardService).send(any(), any(), any());
        final ModuleServiceHolder services = mock(ModuleServiceHolder.class);
        when(services.getService(SpanForwardService.class)).thenReturn(forwardService);
        final ModuleProviderHolder provider = mock(ModuleProviderHolder.class);
        when(provider.provider()).thenReturn(services);
        final ModuleManager manager = mock(ModuleManager.class);
        when(manager.find(ZipkinReceiverModule.NAME)).thenReturn(provider);

        final OTLPZipkinTraceStorage storage = new OTLPZipkinTraceStorage(manager);
        final OTLPTraceStorage.Export export = storage.newExport(mock(TraceSpansDropped.class));
        final Map<String, String> stored = export.openResource(
            ResourceSpans.newBuilder().setResource(Resource.getDefaultInstance()).build(),
            Map.of("service.name", "cart"));
        export.openScope(ScopeSpans.newBuilder().setScope(InstrumentationScope.getDefaultInstance()).build(), stored);
        export.store(
            Span.newBuilder()
                .setTraceId(ByteString.copyFrom(TRACE_ID))
                .setSpanId(ByteString.copyFrom(new byte[] {0, 0, 0, 0, 0, 0, 0, 1}))
                .setName("GET /cart")
                .setStartTimeUnixNano(1_700_000_000_000_000_000L)
                .setEndTimeUnixNano(1_700_000_000_100_000_000L)
                .addAttributes(string("net.peer.name", "peer.example"))
                .addAttributes(string("net.peer.port", "not-a-port"))
                .build(),
            "cart", stored, Collections.emptyMap(), false);
        export.finish();

        assertEquals(1, forwarded.size());
        assertEquals("peer.example", forwarded.get(0).remoteServiceName());
    }

    private static KeyValue string(final String key, final String value) {
        return KeyValue.newBuilder().setKey(key).setValue(AnyValue.newBuilder().setStringValue(value)).build();
    }
}
