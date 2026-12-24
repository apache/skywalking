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

package org.apache.skywalking.oap.query.traceql.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.Optional;
import org.apache.skywalking.oap.query.traceql.TraceQLConfig;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.config.ConfigService;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.query.TagAutoCompleteQueryService;
import org.apache.skywalking.oap.server.core.query.input.OTLPTraceQueryCondition;
import org.apache.skywalking.oap.server.core.storage.StorageModule;
import org.apache.skywalking.oap.server.core.storage.query.IOTLPTraceQueryDAO;
import org.apache.skywalking.oap.server.core.storage.query.proto.Source;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The trace list and the filtered tag lookups both read the compact copies {@code queryTraces} returns: the lookups
 * list the stored service and instance and the attributes the copy kept, never one it dropped.
 */
class OTLPTraceQLSpanCompactTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long END_SECONDS = 1_800_000_000L;
    private static final String CHECKOUT = "{ resource.service.name = \"checkout\" }";

    private IOTLPTraceQueryDAO dao;
    private OTLPTraceQLApiHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        dao = mock(IOTLPTraceQueryDAO.class);
        when(dao.queryTracesDebuggable(any())).thenReturn(List.of(List.of(
            SpanWrapper.newBuilder().setSource(Source.OTLP).setService("frontend").build(),
            SpanWrapper.newBuilder()
                       .setSpan(compactSpan())
                       .setSource(Source.OTLP)
                       .setService("checkout")
                       .setServiceInstance("checkout-1")
                       .setPeerService("inventory")
                       .setCompact(true)
                       .build())));
        final ModuleManager moduleManager = mock(ModuleManager.class);
        final ModuleProviderHolder coreHolder = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder coreServices = mock(ModuleServiceHolder.class);
        final NamingControl namingControl = mock(NamingControl.class);
        when(namingControl.formatServiceName(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        when(namingControl.formatEndpointName(anyString(), anyString())).thenAnswer(invocation -> invocation.getArgument(1));
        when(moduleManager.find(CoreModule.NAME)).thenReturn(coreHolder);
        when(coreHolder.provider()).thenReturn(coreServices);
        when(coreServices.getService(NamingControl.class)).thenReturn(namingControl);
        when(coreServices.getService(TagAutoCompleteQueryService.class)).thenReturn(mock(TagAutoCompleteQueryService.class));
        final ConfigService configService = mock(ConfigService.class);
        when(configService.getOtlpSpanCompactTagKeys()).thenReturn(Set.of("span.http.request.method"));
        when(coreServices.getService(ConfigService.class)).thenReturn(configService);
        final ModuleProviderHolder storageHolder = mock(ModuleProviderHolder.class);
        final ModuleServiceHolder storageServices = mock(ModuleServiceHolder.class);
        when(moduleManager.find(StorageModule.NAME)).thenReturn(storageHolder);
        when(storageHolder.provider()).thenReturn(storageServices);
        when(storageServices.getService(IOTLPTraceQueryDAO.class)).thenReturn(dao);
        handler = new OTLPTraceQLApiHandler(moduleManager, new TraceQLConfig());
    }

    @Test
    void shouldListTheCompactSpansThatMatch() throws Exception {
        final JsonNode body = MAPPER.readTree(handler.search(
            Optional.of("{ resource.service.instance.id = \"checkout-1\" && span.user.id = \"u-42\" }"),
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
            Optional.of(END_SECONDS - 3600), Optional.of(END_SECONDS), Optional.empty(), Optional.empty()
        ).aggregate().join().contentUtf8());

        final JsonNode trace = body.get("traces").get(0);
        assertEquals(1, body.get("traces").size());
        assertEquals(1, trace.get("spanSets").get(0).get("spans").size());
        assertFalse(trace.get("serviceStats").has("frontend"));
    }

    @Test
    void shouldListTheTagNamesOfTheMatchingCompactSpans() throws Exception {
        assertEquals("[\"service.name\",\"service.instance.id\"]", tagNames("resource").toString());
        assertEquals("[\"http.request.method\"]", tagNames("span").toString());
        assertEquals("checkout", condition().getServiceName());
    }

    @Test
    void shouldListTheTagValuesOfTheMatchingCompactSpans() throws Exception {
        assertEquals("[\"POST\"]", tagValues("span.http.request.method").toString());
        // the stored instance, which the copy's resource does not carry
        assertEquals("[\"checkout-1\"]", tagValues("resource.service.instance.id").toString());
        // an attribute the copy dropped has no values
        assertEquals("[]", tagValues("span.user.id").toString());
    }

    @Test
    void shouldAcceptTrueAndRefuseFalseInSearch() throws Exception {
        final AggregatedHttpResponse allSpans = handler.search(
            Optional.of("{true}"),
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
            Optional.of(END_SECONDS - 3600), Optional.of(END_SECONDS), Optional.empty(), Optional.empty()
        ).aggregate().join();
        assertEquals(HttpStatus.OK, allSpans.status());
        assertEquals(1, MAPPER.readTree(allSpans.contentUtf8()).get("traces").size());
        assertNull(condition().getServiceName());

        final AggregatedHttpResponse filtered = handler.search(
            Optional.of("{true && resource.service.name = \"checkout\"}"),
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
            Optional.of(END_SECONDS - 3600), Optional.of(END_SECONDS), Optional.empty(), Optional.empty()
        ).aggregate().join();
        assertEquals(HttpStatus.OK, filtered.status());
        assertEquals(1, MAPPER.readTree(filtered.contentUtf8()).get("traces").size());

        final AggregatedHttpResponse refused = handler.search(
            Optional.of("{false}"),
            Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
            Optional.of(END_SECONDS - 3600), Optional.of(END_SECONDS), Optional.empty(), Optional.empty()
        ).aggregate().join();
        assertEquals(HttpStatus.BAD_REQUEST, refused.status());
        assertTrue(refused.contentUtf8().contains("false matches no span"), refused.contentUtf8());
    }

    private JsonNode tagNames(final String scope) throws Exception {
        final JsonNode body = MAPPER.readTree(handler.searchTagsV2(
            Optional.of(CHECKOUT), Optional.of(scope), Optional.empty(),
            Optional.of(END_SECONDS - 3600), Optional.of(END_SECONDS)
        ).aggregate().join().contentUtf8());
        return body.get("scopes").get(0).get("tags");
    }

    private JsonNode tagValues(final String tag) throws Exception {
        final JsonNode body = MAPPER.readTree(handler.searchTagValues(
            tag, Optional.of(CHECKOUT), Optional.empty(),
            Optional.of(END_SECONDS - 3600), Optional.of(END_SECONDS), Optional.empty()
        ).aggregate().join().contentUtf8());
        final List<String> values = new ArrayList<>();
        body.get("tagValues").forEach(value -> values.add(value.get("value").asText()));
        return MAPPER.valueToTree(values);
    }

    private OTLPTraceQueryCondition condition() throws Exception {
        final ArgumentCaptor<OTLPTraceQueryCondition> captor = ArgumentCaptor.forClass(OTLPTraceQueryCondition.class);
        verify(dao, atLeastOnce()).queryTracesDebuggable(captor.capture());
        return captor.getValue();
    }

    /**
     * What the receiver stores for a span with the default list: the method, without the user id or the resource.
     */
    private static ByteString compactSpan() {
        return ResourceSpans.newBuilder()
                            .setResource(Resource.getDefaultInstance())
                            .addScopeSpans(ScopeSpans.newBuilder().addSpans(
                                Span.newBuilder()
                                    .setTraceId(ByteString.copyFrom(new byte[16]))
                                    .setSpanId(ByteString.copyFrom(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}))
                                    .setName("POST /stock")
                                    .setKind(Span.SpanKind.SPAN_KIND_CLIENT)
                                    .setStartTimeUnixNano(END_SECONDS * 1_000_000_000L - 60_000_000_000L)
                                    .setEndTimeUnixNano(END_SECONDS * 1_000_000_000L - 59_000_000_000L)
                                    .addAttributes(KeyValue.newBuilder()
                                                           .setKey("http.request.method")
                                                           .setValue(AnyValue.newBuilder().setStringValue("POST")))))
                            .build()
                            .toByteString();
    }
}
