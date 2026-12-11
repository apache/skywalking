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

package org.apache.skywalking.oap.server.receiver.otel;

import java.util.List;
import java.util.Set;
import org.apache.skywalking.oap.server.library.module.ModuleStartException;
import org.apache.skywalking.oap.server.receiver.otel.otlp.OpenTelemetryTraceHandler;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code otlpTracesListResultTags} entries name their scope, as {@code otlpTraceSearchableTags} entries do.
 */
class OtelMetricReceiverListResultTagsTest {
    @Test
    void shouldRefuseListResultTagsWithoutAScope() {
        final OtelMetricReceiverConfig config = new OtelMetricReceiverConfig();
        config.setEnabledHandlers(OpenTelemetryTraceHandler.TYPE);
        config.setOtlpTracesListResultTags("span.http.request.method,http.response.status_code,resource.");
        final OtelMetricReceiverProvider provider = new OtelMetricReceiverProvider();
        provider.newConfigCreator().onInitialized(config);

        final ModuleStartException e = assertThrows(ModuleStartException.class, provider::prepare);
        assertTrue(e.getMessage().contains("otlpTracesListResultTags"), e.getMessage());
        assertTrue(e.getMessage().contains("[http.response.status_code, resource.]"), e.getMessage());
    }

    @Test
    void shouldAcceptScopedListResultTags() {
        final OtelMetricReceiverConfig config = new OtelMetricReceiverConfig();
        config.setOtlpTracesListResultTags("span.http.request.method, resource.deployment.environment");

        assertEquals(List.of(), config.getUnscopedOtlpTracesListResultTags());
    }

    /**
     * Only the otlp-traces handler reads the list, so a metrics-only deployment keeping an old unscoped value boots.
     */
    @Test
    void shouldNotCheckListResultTagsWithoutTheTraceHandler() {
        final OtelMetricReceiverConfig config = new OtelMetricReceiverConfig();
        config.setEnabledHandlers("otlp-metrics");
        config.setOtlpTracesListResultTags("http.request.method");
        final OtelMetricReceiverProvider provider = new OtelMetricReceiverProvider();
        provider.newConfigCreator().onInitialized(config);

        assertDoesNotThrow(provider::prepare);
    }

    @Test
    void shouldNotCheckListResultTagsInZipkinMode() {
        final OtelMetricReceiverConfig config = new OtelMetricReceiverConfig();
        config.setEnabledHandlers(OpenTelemetryTraceHandler.TYPE);
        config.setOtlpTraceStorage(OtelMetricReceiverConfig.OTLP_TRACE_STORAGE_ZIPKIN);
        config.setOtlpTracesListResultTags("http.request.method");
        final OtelMetricReceiverProvider provider = new OtelMetricReceiverProvider();
        provider.newConfigCreator().onInitialized(config);

        assertDoesNotThrow(provider::prepare);
    }

    /**
     * The receiver writes service.layer into every stored resource, so the copy keeps it whatever the lists name.
     */
    @Test
    void shouldKeepTheListedTheSearchableAndTheLayerKeysInTheCopy() {
        final OtelMetricReceiverConfig config = new OtelMetricReceiverConfig();
        config.setOtlpTracesListResultTags("span.http.response.status_code");
        config.setOtlpTraceSearchableTags("span.http.request.method");

        assertEquals(
            Set.of("span.http.response.status_code", "span.http.request.method", "resource.service.layer"),
            config.getOtlpSpanCompactTagKeys());
    }
}
