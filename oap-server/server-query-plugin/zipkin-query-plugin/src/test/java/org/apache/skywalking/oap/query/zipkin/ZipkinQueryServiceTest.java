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

package org.apache.skywalking.oap.query.zipkin;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.skywalking.apm.network.common.v3.KeyStringValuePair;
import org.apache.skywalking.apm.network.language.agent.v3.SpanAttachedEvent;
import org.apache.skywalking.oap.server.core.analysis.manual.spanattach.SpanAttachedEventRecord;
import org.apache.skywalking.oap.server.core.storage.StorageModule;
import org.apache.skywalking.oap.server.core.storage.query.ISpanAttachedEventQueryDAO;
import org.apache.skywalking.oap.server.core.storage.query.IZipkinQueryDAO;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import zipkin2.Endpoint;
import zipkin2.Span;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class ZipkinQueryServiceTest {
    private static final String TRACE_ID = "08603e4bc22d2e11";
    private static final String CLIENT_SPAN_ID = "000000000000000a";

    private final IZipkinQueryDAO zipkinQueryDAO = mock(IZipkinQueryDAO.class);
    private final ISpanAttachedEventQueryDAO eventQueryDAO = mock(ISpanAttachedEventQueryDAO.class);
    private ZipkinQueryService service;

    @BeforeEach
    public void setUp() throws Exception {
        final ModuleServiceHolder storage = mock(ModuleServiceHolder.class);
        when(storage.getService(IZipkinQueryDAO.class)).thenReturn(zipkinQueryDAO);
        when(storage.getService(ISpanAttachedEventQueryDAO.class)).thenReturn(eventQueryDAO);
        final ModuleProviderHolder storageModule = mock(ModuleProviderHolder.class);
        when(storageModule.provider()).thenReturn(storage);
        final ModuleManager moduleManager = mock(ModuleManager.class);
        when(moduleManager.find(StorageModule.NAME)).thenReturn(storageModule);
        when(eventQueryDAO.queryZKSpanAttachedEventsDebuggable(any(), any(), any()))
            .thenReturn(Arrays.asList(event("client write", "outbound"), event("server read", "inbound")));
        service = new ZipkinQueryService(moduleManager);
    }

    /** The storages differ in the order they return the spans in. */
    @ParameterizedTest(name = "server span first: {0}")
    @ValueSource(booleans = {true, false})
    public void anEventGoesToItsSideOfACallThatSharesASpanId(final boolean serverFirst) throws Exception {
        final Span client = span(CLIENT_SPAN_ID, null, Span.Kind.CLIENT, "frontend");
        final Span server = span(CLIENT_SPAN_ID, null, Span.Kind.SERVER, "backend");
        // The next call, whose server shares the span ID of the backend's client span.
        final Span nextServer = span("000000000000000b", CLIENT_SPAN_ID, Span.Kind.SERVER, "database");
        when(zipkinQueryDAO.getTraceDebuggable(TRACE_ID, null)).thenReturn(new ArrayList<>(
            serverFirst ? Arrays.asList(nextServer, server, client) : Arrays.asList(client, server, nextServer)));

        final List<Span> trace = service.getTraceById(TRACE_ID, null);

        assertEquals(List.of("Start client write", "Finished client write"), annotationsOf(trace, "frontend"));
        assertEquals(List.of("Start server read", "Finished server read"), annotationsOf(trace, "backend"));
        assertEquals(List.of(), annotationsOf(trace, "database"));
    }

    @ParameterizedTest(name = "server span first: {0}")
    @ValueSource(booleans = {true, false})
    public void aSharedSpanWithoutKindIsTheServer(final boolean serverFirst) throws Exception {
        final Span client = span(CLIENT_SPAN_ID, null, Span.Kind.CLIENT, "frontend");
        final Span server = span(CLIENT_SPAN_ID, null, null, "backend").toBuilder().shared(true).build();
        when(zipkinQueryDAO.getTraceDebuggable(TRACE_ID, null)).thenReturn(new ArrayList<>(
            serverFirst ? Arrays.asList(server, client) : Arrays.asList(client, server)));

        final List<Span> trace = service.getTraceById(TRACE_ID, null);

        assertEquals(List.of("Start client write", "Finished client write"), annotationsOf(trace, "frontend"));
        assertEquals(List.of("Start server read", "Finished server read"), annotationsOf(trace, "backend"));
    }

    @Test
    public void aServerEventGoesToTheChildServerSpan() throws Exception {
        when(zipkinQueryDAO.getTraceDebuggable(TRACE_ID, null)).thenReturn(new ArrayList<>(Arrays.asList(
            span(CLIENT_SPAN_ID, null, Span.Kind.CLIENT, "frontend"),
            span("000000000000000b", CLIENT_SPAN_ID, Span.Kind.SERVER, "backend"))));

        final List<Span> trace = service.getTraceById(TRACE_ID, null);

        assertEquals(List.of("Start client write", "Finished client write"), annotationsOf(trace, "frontend"));
        assertEquals(List.of("Start server read", "Finished server read"), annotationsOf(trace, "backend"));
    }

    /** A service traced on its server side only passes on its own span ID, so the event names a server span. */
    @Test
    public void aServerEventThatNamesAServerSpanGoesToTheChildServerSpan() throws Exception {
        when(zipkinQueryDAO.getTraceDebuggable(TRACE_ID, null)).thenReturn(new ArrayList<>(Arrays.asList(
            span(CLIENT_SPAN_ID, null, Span.Kind.SERVER, "frontend"),
            span("000000000000000b", CLIENT_SPAN_ID, Span.Kind.SERVER, "backend"))));

        final List<Span> trace = service.getTraceById(TRACE_ID, null);

        assertEquals(List.of("Start client write", "Finished client write"), annotationsOf(trace, "frontend"));
        assertEquals(List.of("Start server read", "Finished server read"), annotationsOf(trace, "backend"));
    }

    private static List<String> annotationsOf(final List<Span> trace, final String serviceName) {
        return trace.stream()
                    .filter(span -> serviceName.equals(span.localServiceName()))
                    .flatMap(span -> span.annotations().stream())
                    .map(annotation -> annotation.value())
                    .collect(Collectors.toList());
    }

    private static Span span(final String id, final String parentId, final Span.Kind kind, final String serviceName) {
        return Span.newBuilder()
                   .traceId(TRACE_ID)
                   .id(id)
                   .parentId(parentId)
                   .kind(kind)
                   .localEndpoint(Endpoint.newBuilder().serviceName(serviceName).build())
                   .timestamp(1_000_000L)
                   .build();
    }

    private static SpanAttachedEventRecord event(final String name, final String direction) {
        final SpanAttachedEvent.Builder event = SpanAttachedEvent.newBuilder().setEvent(name);
        event.getStartTimeBuilder().setSeconds(1);
        event.getEndTimeBuilder().setSeconds(2);
        event.getTraceContextBuilder().setTraceId(TRACE_ID).setSpanId(CLIENT_SPAN_ID);
        event.addTags(KeyStringValuePair.newBuilder().setKey("data_direction").setValue(direction));
        event.addTags(KeyStringValuePair.newBuilder().setKey("data_type").setValue("request"));
        final SpanAttachedEventRecord record = new SpanAttachedEventRecord();
        record.setDataBinary(event.build().toByteArray());
        return record;
    }
}
