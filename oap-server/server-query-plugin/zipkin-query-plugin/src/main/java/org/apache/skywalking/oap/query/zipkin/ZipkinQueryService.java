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

import com.google.protobuf.InvalidProtocolBufferException;
import io.vavr.Tuple;
import io.vavr.Tuple2;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.annotation.Nullable;
import lombok.Getter;
import org.apache.skywalking.apm.network.common.v3.KeyIntValuePair;
import org.apache.skywalking.apm.network.common.v3.KeyStringValuePair;
import org.apache.skywalking.apm.network.language.agent.v3.SpanAttachedEvent;
import org.apache.skywalking.oap.server.core.analysis.manual.spanattach.SpanAttachedEventRecord;
import org.apache.skywalking.oap.server.core.analysis.manual.spanattach.SpanAttachedEventTraceType;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.type.debugging.DebuggingSpan;
import org.apache.skywalking.oap.server.core.query.type.debugging.DebuggingTraceContext;
import org.apache.skywalking.oap.server.core.storage.StorageModule;
import org.apache.skywalking.oap.server.core.storage.query.ISpanAttachedEventQueryDAO;
import org.apache.skywalking.oap.server.core.storage.query.IZipkinQueryDAO;
import org.apache.skywalking.oap.server.core.storage.query.IZipkinQueryV2DAO;
import org.apache.skywalking.oap.server.core.storage.query.proto.Source;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.util.CollectionUtils;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.Tag;
import zipkin2.Span;
import zipkin2.codec.SpanBytesDecoder;
import zipkin2.storage.QueryRequest;

public class ZipkinQueryService {
    private final ModuleManager moduleManager;
    private IZipkinQueryDAO zipkinQueryDAO;
    private ISpanAttachedEventQueryDAO spanAttachedEventQueryDAO;
    private boolean supportTraceV2 = false;

    public ZipkinQueryService(ModuleManager moduleManager) {
        this.moduleManager = moduleManager;
    }

    private IZipkinQueryDAO getZipkinQueryDAO() {
        if (zipkinQueryDAO == null) {
            zipkinQueryDAO = moduleManager.find(StorageModule.NAME).provider().getService(IZipkinQueryDAO.class);
            if (IZipkinQueryV2DAO.class.isAssignableFrom(zipkinQueryDAO.getClass())) {
                this.supportTraceV2 = true;
            }
        }
        return zipkinQueryDAO;
    }

    private ISpanAttachedEventQueryDAO getSpanAttachedEventQueryDAO() {
        if (spanAttachedEventQueryDAO == null) {
            this.spanAttachedEventQueryDAO = moduleManager.find(StorageModule.NAME).provider().getService(ISpanAttachedEventQueryDAO.class);
        }
        return spanAttachedEventQueryDAO;
    }

    public List<String> getServiceNames() throws IOException {
        return getZipkinQueryDAO().getServiceNames();
    }

    public List<String> getRemoteServiceNames(String serviceName) throws IOException {
        return getZipkinQueryDAO().getRemoteServiceNames(serviceName);
    }

    public List<String> getSpanNames(String serviceName) throws IOException {
        return getZipkinQueryDAO().getSpanNames(serviceName);
    }

    /**
     * @param duration optional time range of the lookup. Null keeps the storage default, which for BanyanDB is
     *                 everything the hot/warm stages retain; a non-null one bounds the lookup, and its
     *                 {@code coldStage} flag targets the BanyanDB cold stage instead.
     */
    public List<Span> getTraceById(String traceId, @Nullable Duration duration) throws IOException {
        IZipkinQueryDAO zipkinQueryDAO = getZipkinQueryDAO();
        List<Span> trace;
        if (supportTraceV2) {
            List<SpanWrapper> wrappedTrace = ((IZipkinQueryV2DAO) zipkinQueryDAO).getTraceV2(
                Span.normalizeTraceId(traceId.trim()), duration);
            TraceV2 traceV2 = buildTraceV2(wrappedTrace);
            trace = traceV2.getSpans();
            appendEventsDebuggable(trace, traceV2.getEvents());
        } else {
            trace = getZipkinQueryDAO().getTraceDebuggable(Span.normalizeTraceId(traceId.trim()), duration);
            if (CollectionUtils.isEmpty(trace)) {
                return trace;
            }
            List<SpanAttachedEventRecord> eventRecords = getSpanAttachedEventQueryDAO().queryZKSpanAttachedEventsDebuggable(
                SpanAttachedEventTraceType.ZIPKIN, Arrays.asList(Span.normalizeTraceId(traceId.trim())), duration);
            List<SpanAttachedEvent> events = new ArrayList<>(eventRecords.size());
            for (SpanAttachedEventRecord eventRecord : eventRecords) {
                events.add(SpanAttachedEvent.parseFrom(eventRecord.getDataBinary()));
            }
            appendEventsDebuggable(trace, events);
        }
        return trace;
    }

    public List<List<Span>> getTraces(QueryRequest queryRequest, Duration duration) throws IOException {
        IZipkinQueryDAO zipkinQueryDAO = getZipkinQueryDAO();
        List<List<Span>> traces;
        if (supportTraceV2) {
            traces = new ArrayList<>();
            List<List<SpanWrapper>> wrappedTraces = ((IZipkinQueryV2DAO) zipkinQueryDAO).getTracesV2(queryRequest, duration);
            for (List<SpanWrapper> wrappedTrace : wrappedTraces) {
                TraceV2 traceV2 =  buildTraceV2(wrappedTrace);
                traces.add(traceV2.getSpans());
                appendEventsDebuggable(traceV2.getSpans(), traceV2.events);
            }
        } else {
            traces = zipkinQueryDAO.getTracesDebuggable(queryRequest, duration);
            appendEventsToTracesDebuggable(traces, duration);
        }
        return traces;
    }

    /**
     * @param duration optional time range of the lookup. Null keeps the storage default, which for BanyanDB is
     *                 everything the hot/warm stages retain; a non-null one bounds the lookup, and its
     *                 {@code coldStage} flag targets the BanyanDB cold stage instead.
     */
    public List<List<Span>> getTracesByIds(Set<String> normalizeTraceIds, @Nullable Duration duration) throws IOException {
        IZipkinQueryDAO zipkinQueryDAO = getZipkinQueryDAO();
        List<List<Span>> traces;
        if (supportTraceV2) {
            traces = new ArrayList<>();
            List<List<SpanWrapper>> wrappedTraces = ((IZipkinQueryV2DAO) zipkinQueryDAO).getTracesV2(normalizeTraceIds, duration);
            for (List<SpanWrapper> wrappedTrace : wrappedTraces) {
                TraceV2 traceV2 =  buildTraceV2(wrappedTrace);
                traces.add(traceV2.getSpans());
                appendEventsDebuggable(traceV2.getSpans(), traceV2.events);
            }
        } else {
            traces = getZipkinQueryDAO().getTraces(normalizeTraceIds, duration);
            appendEventsToTraces(traces, duration);
        }
        return traces;
    }

    private void appendEventsToTracesDebuggable(List<List<Span>> traces, @Nullable Duration duration) throws IOException {
        DebuggingTraceContext traceContext = DebuggingTraceContext.TRACE_CONTEXT.get();
        DebuggingSpan debuggingSpan = null;
        try {
            if (traceContext != null) {
                debuggingSpan = traceContext.createSpan("Query: appendEventsToTraces");
            }
            appendEventsToTraces(traces, duration);
        } finally {
            if (traceContext != null && debuggingSpan != null) {
                traceContext.stopSpan(debuggingSpan);

            }
        }
    }

    private void appendEventsToTraces(List<List<Span>> traces, @Nullable Duration duration) throws IOException {
        final Map<String, List<Span>> traceIdWithSpans = traces.stream().filter(CollectionUtils::isNotEmpty)
                                                               .collect(Collectors.toMap(s -> s.get(0).traceId(), Function.identity(), (s1, s2) -> s1));
        if (CollectionUtils.isEmpty(traceIdWithSpans)) {
            return;
        }

        final List<SpanAttachedEventRecord> records = getSpanAttachedEventQueryDAO().queryZKSpanAttachedEventsDebuggable(SpanAttachedEventTraceType.ZIPKIN,
                                                                                                                         new ArrayList<>(traceIdWithSpans.keySet()), duration);
        List<SpanAttachedEvent> events = new ArrayList<>(records.size());
        for (SpanAttachedEventRecord record : records) {
            events.add(SpanAttachedEvent.parseFrom(record.getDataBinary()));
        }
        final Map<String, List<SpanAttachedEvent>> traceEvents = events.stream().collect(Collectors.groupingBy(e -> e.getTraceContext().getTraceId()));
        for (Map.Entry<String, List<SpanAttachedEvent>> entry : traceEvents.entrySet()) {
            appendEventsDebuggable(traceIdWithSpans.get(entry.getKey()), entry.getValue());
        }
    }

    private void appendEventsDebuggable(List<Span> spans, List<SpanAttachedEvent> events) throws InvalidProtocolBufferException {
        DebuggingTraceContext traceContext = DebuggingTraceContext.TRACE_CONTEXT.get();
        DebuggingSpan debuggingSpan = null;
        try {
            if (traceContext != null) {
                debuggingSpan = traceContext.createSpan("Query: appendEvents");
            }
            appendEvents(spans, events);
        } finally {
            if (traceContext != null && debuggingSpan != null) {
                traceContext.stopSpan(debuggingSpan);
            }
        }
    }

    private void appendEvents(List<Span> spans, List<SpanAttachedEvent> events) throws InvalidProtocolBufferException {
        if (CollectionUtils.isEmpty(spans) || CollectionUtils.isEmpty(events)) {
            return;
        }

        final List<Tuple2<Integer, Span>> spanWithIndex = IntStream.range(0, spans.size()).mapToObj(i -> Tuple.of(i, spans.get(i))).collect(
            Collectors.toList());
        final List<Tuple2<Integer, Span>> serverSpans = spanWithIndex.stream()
            .filter(s -> isServer(s._2)).collect(Collectors.toList());

        // sort by start time
        events.sort((e1, e2) -> {
            final int second = Long.compare(e1.getStartTime().getSeconds(), e2.getStartTime().getSeconds());
            if (second == 0) {
                return Long.compare(e1.getStartTime().getNanos(), e2.getStartTime().getNanos());
            }
            return second;
        });

        final Map<String, List<SpanAttachedEvent>> namedEvents = events.stream()
                                                                       .collect(Collectors.groupingBy(SpanAttachedEvent::getEvent, Collectors.toList()));

        // The span index each event goes to, by its span id and side, and one builder per span: a span takes its own
        // events and the server-side events of its client span, and one span's events can be on both sides.
        final Map<String, Integer> targets = new HashMap<>();
        final Map<Integer, Span.Builder> builders = new HashMap<>();
        for (Map.Entry<String, List<SpanAttachedEvent>> namedEntry : namedEvents.entrySet()) {
            for (int i = 1; i <= namedEntry.getValue().size(); i++) {
                final SpanAttachedEvent event = namedEntry.getValue().get(i - 1);
                String spanId = event.getTraceContext().getSpanId();
                String eventName = event.getEvent() + (namedEntry.getValue().size() == 1 ? "" : "-" + i);
                // final SpanAttachedEvent event = SpanAttachedEvent.parseFrom(record.getDataBinary());

                // if the event is server side, then needs to change to the upstream span
                final String direction = getSpanAttachedEventTagValue(event.getTagsList(), "data_direction");
                final String type = getSpanAttachedEventTagValue(event.getTagsList(), "data_type");
                final boolean serverSide = ("request".equals(type) && "inbound".equals(direction))
                    || ("response".equals(type) && "outbound".equals(direction));
                final String targetKey = spanId + (serverSide ? "_server" : "");

                // find matched span
                Integer target = targets.get(targetKey);
                if (target == null) {
                    // A client and its server can share the span ID, and the event names the client's span.
                    Tuple2<Integer, Span> matchesSpan = spanWithIndex.stream()
                        .filter(s -> Objects.equals(s._2.id(), spanId))
                        .min(Comparator.comparing(s -> isServer(s._2)))
                        .orElse(null);
                    if (matchesSpan == null) {
                        continue;
                    }

                    if (serverSide) {
                        // The server's span shares the ID of the client's span, or is a child of the span named.
                        final boolean namesClient = !isServer(matchesSpan._2);
                        matchesSpan = serverSpans.stream()
                            .filter(s -> namesClient && Objects.equals(s._2.id(), spanId)).findFirst()
                            .or(() -> serverSpans.stream()
                                .filter(s -> Objects.equals(s._2.parentId(), spanId)).findFirst())
                            .orElse(matchesSpan);
                    }

                    target = matchesSpan._1;
                    targets.put(targetKey, target);
                }

                appendEventDebuggable(builders.computeIfAbsent(target, index -> spans.get(index).toBuilder()), eventName, event);
            }
        }

        // re-build modified spans
        builders.forEach((index, builder) -> spans.set(index, builder.build()));
    }

    /** The kind is optional, but only a server marks its span as shared. */
    private static boolean isServer(final Span span) {
        return span.kind() == Span.Kind.SERVER || Boolean.TRUE.equals(span.shared());
    }

    private void appendEventDebuggable(Span.Builder span, String eventName, SpanAttachedEvent event) {
        DebuggingTraceContext traceContext = DebuggingTraceContext.TRACE_CONTEXT.get();
        DebuggingSpan debuggingSpan = null;
        try {
            if (traceContext != null) {
                debuggingSpan = traceContext.createSpan("Query : appendEvent");
            }
            appendEvent(span, eventName, event);
        } finally {
            if (traceContext != null && debuggingSpan != null) {
                traceContext.stopSpan(debuggingSpan);
            }
        }
    }

    private void appendEvent(Span.Builder span, String eventName, SpanAttachedEvent event) {
        span.addAnnotation(
            TimeUnit.SECONDS.toMicros(event.getStartTime().getSeconds()) + TimeUnit.NANOSECONDS.toMicros(event.getStartTime().getNanos()),
            "Start " + eventName);
        span.addAnnotation(
            TimeUnit.SECONDS.toMicros(event.getEndTime().getSeconds()) + TimeUnit.NANOSECONDS.toMicros(event.getEndTime().getNanos()),
            "Finished " + eventName);

        final Yaml yaml = new Yaml();
        if (event.getSummaryList().size() > 0) {
            final Map<String, Long> summaries = event.getSummaryList().stream().collect(Collectors.toMap(
                KeyIntValuePair::getKey, KeyIntValuePair::getValue, (s1, s2) -> s1));
            String summary = yaml.dumpAs(summaries, Tag.MAP, DumperOptions.FlowStyle.AUTO);
            span.putTag(formatEventTagKey(eventName + ".summary"), summary);
        }
        if (event.getTagsList().size() > 0) {
            final Map<String, String> tags = event.getTagsList().stream().collect(Collectors.toMap(
                KeyStringValuePair::getKey, KeyStringValuePair::getValue, (s1, s2) -> s1));
            String summary = yaml.dumpAs(tags, Tag.MAP, DumperOptions.FlowStyle.AUTO);
            span.putTag(formatEventTagKey(eventName + ".tags"), summary);
        }
    }

    private String formatEventTagKey(String name) {
        return name.replaceAll(" ", ".").toLowerCase(Locale.ROOT);
    }

    private String getSpanAttachedEventTagValue(List<KeyStringValuePair> values, String tagKey) {
        for (KeyStringValuePair pair : values) {
            if (Objects.equals(pair.getKey(), tagKey)) {
                return pair.getValue();
            }
        }
        return null;
    }

    private TraceV2 buildTraceV2(List<SpanWrapper> wrappedTrace) {
        TraceV2 traceV2 = new TraceV2();
        if (CollectionUtils.isEmpty(wrappedTrace)) {
            return traceV2;
        }
        List<SpanAttachedEvent> events = new ArrayList<>();
        for (SpanWrapper wrappedSpan : wrappedTrace) {
            if (wrappedSpan.getSource().equals(Source.ZIPKIN)) {
                traceV2.getSpans().add(SpanBytesDecoder.PROTO3.decodeOne(wrappedSpan.getSpan().toByteArray()));
            } else if (wrappedSpan.getSource().equals(Source.ZIPKIN_EVENT)) {
                try {
                    traceV2.getEvents().add(SpanAttachedEvent.parseFrom(wrappedSpan.getSpan()));
                } catch (InvalidProtocolBufferException e) {
                    // ignore
                }
            }
        }
        return traceV2;
    }

    @Getter
    static class TraceV2 {
        private List<Span> spans = new ArrayList<>();
        private List<SpanAttachedEvent> events = new ArrayList<>();
    }
}
