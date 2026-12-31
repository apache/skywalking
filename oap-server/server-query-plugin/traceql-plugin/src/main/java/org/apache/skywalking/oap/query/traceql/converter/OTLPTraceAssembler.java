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

package org.apache.skywalking.oap.query.traceql.converter;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.util.JsonFormat;
import io.grafana.tempo.tempopb.Trace;
import io.grafana.tempo.tempopb.TraceByIDResponse;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.proto.trace.v1.Status;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import javax.annotation.Nullable;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import org.apache.commons.codec.binary.Hex;
import org.apache.skywalking.oap.query.traceql.entity.OTLPStreamedTrace;
import org.apache.skywalking.oap.query.traceql.entity.SearchResponse;
import org.apache.skywalking.oap.query.traceql.handler.TraceQLApiHandler;
import org.apache.skywalking.oap.server.core.otlp.OTLPSpanRecord;
import org.apache.skywalking.oap.server.receiver.otel.otlp.OTLPValues;
import org.apache.skywalking.oap.server.core.storage.query.proto.Source;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;
import org.apache.skywalking.oap.server.library.util.StringUtil;

import static org.apache.skywalking.oap.query.traceql.handler.TraceQLApiHandler.SCOPE_RESOURCE;
import static org.apache.skywalking.oap.query.traceql.handler.TraceQLApiHandler.SERVICE_NAME;
import static org.apache.skywalking.oap.query.traceql.handler.TraceQLApiHandler.SPAN_KIND;
import static org.apache.skywalking.oap.query.traceql.handler.TraceQLApiHandler.STATUS;

/**
 * Turns the single-span {@code ResourceSpans} messages the native OTLP store keeps back into the wire shape an
 * exporter would have produced for a whole trace, and renders them as Tempo responses. Nothing is converted
 * between formats here: the stored bytes are the OTLP the SDK sent, this class only regroups them.
 */
public final class OTLPTraceAssembler {
    private static final JsonFormat.Printer PRINTER = JsonFormat.printer().omittingInsignificantWhitespace();
    private static final String TRACE_ID = "traceId";
    private static final String SPAN_ID = "spanId";
    private static final String PARENT_SPAN_ID = "parentSpanId";

    /**
     * The tag autocomplete key and TraceQL attribute the instrumentation scope name is published under.
     */
    public static final String OTEL_SCOPE_NAME = "otel.scope.name";

    /**
     * The status a span gets when it was stored without one. Grafana reads a span's status without checking that it
     * is there ({@code int64(span.Status.Code)} in the Tempo datasource's {@code trace_transform.go}), so a span
     * without one crashes its trace view with a nil dereference. The field is optional in OTLP and senders do leave
     * it out, for instance APISIX's opentelemetry plugin, which sets a status only on an upstream 5xx. An absent
     * status and an empty one both mean {@code STATUS_CODE_UNSET}, so filling it in changes nothing a client reads.
     */
    private static final Status UNSET_STATUS = Status.getDefaultInstance();

    private OTLPTraceAssembler() {
    }

    /**
     * The attribute keys of one scope on the spans of the sampled traces that the matcher accepts, for Tempo's
     * filtered {@code /api/v2/search/tags}. Every attribute is indexed, so every key listed is filterable.
     */
    public static List<String> tagNames(final List<List<ResourceSpans>> traces,
                                        final OTLPSpanMatcher matcher,
                                        final String scope) {
        return tagNames(matched(traces, matcher), scope);
    }

    /**
     * {@link #tagNames} over the {@code span_compact} copies the search reads. A copy keeps only the keys
     * {@code receiver-otel} names in {@code otlpTracesListResultTags} or {@code otlpTraceSearchableTags}, so the
     * names are the ones the unfiltered lookup offers from autocomplete, narrowed to the matching spans; the stored
     * service and instance, whose resource attributes the copy may have dropped, are listed when known.
     */
    public static List<String> tagNamesOfCompactSpans(final List<List<SpanWrapper>> traces,
                                                      final OTLPSpanMatcher matcher,
                                                      final String scope) throws InvalidProtocolBufferException {
        return tagNames(matchedCompact(traces, matcher), scope);
    }

    private static List<String> tagNames(final List<StoredSpan> matched, final String scope) {
        final Set<String> keys = new LinkedHashSet<>();
        for (final StoredSpan stored : matched) {
            if (SCOPE_RESOURCE.equals(scope)) {
                if (StringUtil.isNotEmpty(stored.serviceName())) {
                    keys.add(SERVICE_NAME);
                }
                if (StringUtil.isNotEmpty(stored.storedInstance)) {
                    keys.add(TraceQLApiHandler.SERVICE_INSTANCE_ID);
                }
                for (final KeyValue attribute : stored.resource.getAttributesList()) {
                    keys.add(attribute.getKey());
                }
            } else {
                if (!stored.scope.getName().isEmpty()) {
                    keys.add(OTEL_SCOPE_NAME);
                }
                for (final KeyValue attribute : stored.span.getAttributesList()) {
                    keys.add(attribute.getKey());
                }
            }
        }
        return new ArrayList<>(keys);
    }

    /**
     * The distinct values of one tag on the spans of the sampled traces that the matcher accepts, for Tempo's
     * filtered {@code /api/v2/search/tag/{tag}/values}. {@code tag} is the normalized name the handler switches on.
     */
    public static List<String> tagValues(final List<List<ResourceSpans>> traces,
                                         final OTLPSpanMatcher matcher,
                                         final String tag) {
        return tagValues(matched(traces, matcher), tag);
    }

    /**
     * {@link #tagValues} over the {@code span_compact} copies the search reads: a key the copies do not keep has no
     * values, see {@link #tagNamesOfCompactSpans}.
     */
    public static List<String> tagValuesOfCompactSpans(final List<List<SpanWrapper>> traces,
                                                       final OTLPSpanMatcher matcher,
                                                       final String tag) throws InvalidProtocolBufferException {
        return tagValues(matchedCompact(traces, matcher), tag);
    }

    private static List<String> tagValues(final List<StoredSpan> matched, final String tag) {
        final Set<String> values = new LinkedHashSet<>();
        for (final StoredSpan stored : matched) {
            final String value = tagValue(stored, tag);
            if (value != null && !value.isEmpty()) {
                values.add(value);
            }
        }
        return new ArrayList<>(values);
    }

    /**
     * TraceQL's spelling of the span status: {@code error}, {@code ok} or {@code unset}.
     */
    static String statusSpelling(final Span span) {
        return span.getStatus().getCode().name().substring("STATUS_CODE_".length()).toLowerCase(Locale.ROOT);
    }

    private static String tagValue(final StoredSpan stored, final String tag) {
        switch (tag) {
            case TraceQLApiHandler.RESOURCE_SERVICE_NAME:
            case TraceQLApiHandler.RESOURCE_SERVICE:
            case SERVICE_NAME:
                return stored.serviceName();
            case TraceQLApiHandler.RESOURCE_INSTANCE:
            case SCOPE_RESOURCE + "." + TraceQLApiHandler.SERVICE_INSTANCE_ID:
                return stored.instance();
            case TraceQLApiHandler.RESOURCE_REMOTE_SERVICE:
                return stored.peer();
            case TraceQLApiHandler.NAME:
                return stored.span.getName();
            case TraceQLApiHandler.STATUS:
                return statusSpelling(stored.span);
            case TraceQLApiHandler.KIND:
                return stored.span.getKind().name().substring("SPAN_KIND_".length()).toLowerCase(Locale.ROOT);
            case TraceQLApiHandler.DURATION:
                return null;
            case OTEL_SCOPE_NAME:
            case TraceQLApiHandler.SPAN_PREFIX + OTEL_SCOPE_NAME:
                return stored.scope.getName();
            default:
                if (tag.startsWith(TraceQLApiHandler.SPAN_PREFIX)) {
                    return OTLPSpanMatcher.attribute(stored.span.getAttributesList(), List.of(tag.substring(TraceQLApiHandler.SPAN_PREFIX.length())));
                }
                if (tag.startsWith(SCOPE_RESOURCE + ".")) {
                    return OTLPSpanMatcher.attribute(stored.resource.getAttributesList(), List.of(tag.substring(SCOPE_RESOURCE.length() + 1)));
                }
                return null;
        }
    }

    private static List<StoredSpan> matched(final List<List<ResourceSpans>> traces, final OTLPSpanMatcher matcher) {
        final List<StoredSpan> spans = new ArrayList<>();
        for (final List<ResourceSpans> trace : traces) {
            spans.addAll(flatten(trace, null));
        }
        return accepted(spans, matcher);
    }

    private static List<StoredSpan> matchedCompact(final List<List<SpanWrapper>> traces,
                                                   final OTLPSpanMatcher matcher) throws InvalidProtocolBufferException {
        final List<StoredSpan> spans = new ArrayList<>();
        for (final List<SpanWrapper> trace : traces) {
            spans.addAll(flattenCompact(trace));
        }
        return accepted(spans, matcher);
    }

    private static List<StoredSpan> accepted(final List<StoredSpan> spans, final OTLPSpanMatcher matcher) {
        if (matcher == null) {
            return spans;
        }
        return spans.stream().filter(stored -> stored.matches(matcher)).collect(Collectors.toList());
    }

    /**
     * The service each OTLP wrapper was stored under, in the order {@link #decode} returns the spans; empty for a
     * wrapper stored before it carried one.
     */
    public static List<String> storedServices(final List<SpanWrapper> wrappers) {
        final List<String> services = new ArrayList<>(wrappers.size());
        for (final SpanWrapper wrapper : wrappers) {
            if (wrapper.getSource() == Source.OTLP) {
                services.add(wrapper.getService());
            }
        }
        return services;
    }

    /**
     * Decode stored wrappers, each resource's {@code service.name} set, in its place, to the service the span was
     * stored under: grouped, and through the core's naming rules, the service the search and the topology name. The
     * other resource attributes stay as sent. A wrapper stored without a service keeps its resource as it is.
     */
    public static List<ResourceSpans> decodeAsStored(final List<SpanWrapper> wrappers)
        throws InvalidProtocolBufferException {
        final List<ResourceSpans> spans = decode(wrappers);
        final List<String> services = storedServices(wrappers);
        for (int i = 0; i < spans.size(); i++) {
            final String service = services.get(i);
            final ResourceSpans message = spans.get(i);
            if (service.isEmpty()
                || service.equals(OTLPSpanMatcher.attribute(message.getResource().getAttributesList(), List.of(SERVICE_NAME)))) {
                continue;
            }
            final KeyValue named = KeyValue.newBuilder()
                                           .setKey(SERVICE_NAME)
                                           .setValue(AnyValue.newBuilder().setStringValue(service))
                                           .build();
            final Resource.Builder resource = message.getResource().toBuilder();
            boolean replaced = false;
            for (int a = 0; a < resource.getAttributesCount(); a++) {
                if (SERVICE_NAME.equals(resource.getAttributes(a).getKey())) {
                    resource.setAttributes(a, named);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                resource.addAttributes(named);
            }
            spans.set(i, message.toBuilder().setResource(resource).build());
        }
        return spans;
    }

    /**
     * Decode stored wrappers. A wrapper of another {@link Source} is skipped: the store holds OTLP only, so one
     * would be a bug elsewhere, not a reason to fail a read.
     */
    public static List<ResourceSpans> decode(final List<SpanWrapper> wrappers) throws InvalidProtocolBufferException {
        final List<ResourceSpans> spans = new ArrayList<>(wrappers.size());
        for (final SpanWrapper wrapper : wrappers) {
            if (wrapper.getSource() != Source.OTLP) {
                continue;
            }
            spans.add(ResourceSpans.parseFrom(wrapper.getSpan()));
        }
        return spans;
    }

    /**
     * Group single-span messages by resource identity, byte-equal {@code Resource} plus schema URL, then by scope
     * identity, and order the spans of each scope by start time. That is the wire shape of one export of the
     * whole trace and the only regrouping this datasource performs. Spans are returned as they were stored, except
     * that one stored without a status gets an empty one, see {@link #UNSET_STATUS}.
     */
    public static TraceByIDResponse assemble(final List<ResourceSpans> singleSpanMessages) {
        final Map<ResourceKey, Map<ScopeKey, List<Span>>> grouped = new LinkedHashMap<>();
        for (final ResourceSpans message : singleSpanMessages) {
            final ResourceKey resourceKey = new ResourceKey(message.getResource(), message.getSchemaUrl());
            final Map<ScopeKey, List<Span>> scopes = grouped.computeIfAbsent(resourceKey, k -> new LinkedHashMap<>());
            for (final ScopeSpans scopeSpans : message.getScopeSpansList()) {
                final ScopeKey scopeKey = new ScopeKey(scopeSpans.getScope(), scopeSpans.getSchemaUrl());
                scopes.computeIfAbsent(scopeKey, k -> new ArrayList<>()).addAll(scopeSpans.getSpansList());
            }
        }
        final Trace.Builder trace = Trace.newBuilder();
        grouped.forEach((resourceKey, scopes) -> {
            final ResourceSpans.Builder resourceSpans = ResourceSpans.newBuilder()
                                                                     .setResource(resourceKey.resource)
                                                                     .setSchemaUrl(resourceKey.schemaUrl);
            scopes.forEach((scopeKey, spans) -> {
                spans.sort(Comparator.comparingLong(Span::getStartTimeUnixNano));
                final ScopeSpans.Builder scopeSpans = ScopeSpans.newBuilder()
                                                                .setScope(scopeKey.scope)
                                                                .setSchemaUrl(scopeKey.schemaUrl);
                for (final Span span : spans) {
                    scopeSpans.addSpans(
                        span.hasStatus() ? span : span.toBuilder().setStatus(UNSET_STATUS).build());
                }
                resourceSpans.addScopeSpans(scopeSpans);
            });
            trace.addResourceSpans(resourceSpans);
        });
        return TraceByIDResponse.newBuilder().setTrace(trace).build();
    }

    /**
     * The OTLP/JSON encoding of the response: typed {@code AnyValue}s, enums by name, 64-bit integers as strings,
     * as protobuf's JSON mapping defines them, with one override: ids are printed as lowercase hex, not base64,
     * because that is what Tempo's API and Grafana expect.
     */
    public static String toJson(final TraceByIDResponse response) throws IOException {
        final JsonObject root = JsonParser.parseString(PRINTER.print(response)).getAsJsonObject();
        final JsonObject trace = root.getAsJsonObject("trace");
        if (trace == null) {
            return root.toString();
        }
        for (final JsonElement resourceSpans : arrayOf(trace, "resourceSpans")) {
            for (final JsonElement scopeSpans : arrayOf(resourceSpans.getAsJsonObject(), "scopeSpans")) {
                for (final JsonElement span : arrayOf(scopeSpans.getAsJsonObject(), "spans")) {
                    final JsonObject spanObject = span.getAsJsonObject();
                    base64ToHex(spanObject, TRACE_ID);
                    base64ToHex(spanObject, SPAN_ID);
                    base64ToHex(spanObject, PARENT_SPAN_ID);
                    for (final JsonElement link : arrayOf(spanObject, "links")) {
                        base64ToHex(link.getAsJsonObject(), TRACE_ID);
                        base64ToHex(link.getAsJsonObject(), SPAN_ID);
                    }
                }
            }
        }
        return root.toString();
    }

    /**
     * The Tempo search result for traces, each given as the single-span messages the store returned for it.
     *
     * @param allowedTags     the attribute keys listed per span, besides the fixed {@code service.name} and
     *                        {@code span.kind}
     * @param matcher         selects the spans the span set lists, null lists every span of the trace
     * @param spansPerSpanSet Tempo's {@code spss}, the most spans a span set lists; zero or less lists all matches
     */
    public static SearchResponse toSearchResponse(final List<List<ResourceSpans>> traces,
                                                  final Set<String> allowedTags,
                                                  final OTLPSpanMatcher matcher,
                                                  final int spansPerSpanSet) {
        return toSearchResponse(traces, null, allowedTags, matcher, spansPerSpanSet);
    }

    /**
     * @param services per trace, the services its spans were stored under, see {@link #storedServices}; null
     *                 resolves every service from the resource
     */
    public static SearchResponse toSearchResponse(final List<List<ResourceSpans>> traces,
                                                  final List<List<String>> services,
                                                  final Set<String> allowedTags,
                                                  final OTLPSpanMatcher matcher,
                                                  final int spansPerSpanSet) {
        final List<List<StoredSpan>> flattened = new ArrayList<>(traces.size());
        for (int i = 0; i < traces.size(); i++) {
            flattened.add(flatten(traces.get(i), services == null ? null : services.get(i)));
        }
        return searchResponse(flattened, allowedTags, matcher, spansPerSpanSet);
    }

    /**
     * The Tempo search result for traces of {@code span_compact} copies as the storage returned them. Each span
     * lists every attribute its copy kept: the keys {@code receiver-otel} names in {@code otlpTracesListResultTags}
     * and, because the filtered tag lookups read the same copy, in {@code otlpTraceSearchableTags}. It is matched
     * with the service, instance and peer service it was stored under, see {@link #flattenCompact}. A wrapper with
     * an empty span, a span stored before {@code span_compact} existed, is left out.
     */
    public static SearchResponse toSearchResponseFromCompactSpans(final List<List<SpanWrapper>> traces,
                                                                  final OTLPSpanMatcher matcher,
                                                                  final int spansPerSpanSet)
        throws InvalidProtocolBufferException {
        final List<List<StoredSpan>> flattened = new ArrayList<>(traces.size());
        for (final List<SpanWrapper> trace : traces) {
            flattened.add(flattenCompact(trace));
        }
        return searchResponse(flattened, null, matcher, spansPerSpanSet);
    }

    /**
     * @param allowedTags the attribute keys listed per span; null lists every attribute a span carries
     */
    private static SearchResponse searchResponse(final List<List<StoredSpan>> traces,
                                                 final Set<String> allowedTags,
                                                 final OTLPSpanMatcher matcher,
                                                 final int spansPerSpanSet) {
        final SearchResponse response = new SearchResponse();
        final List<List<StoredSpan>> all = new ArrayList<>();
        final List<List<StoredSpan>> matched = new ArrayList<>();
        for (final List<StoredSpan> spans : traces) {
            final List<StoredSpan> matching = accepted(spans, matcher);
            // The storage matched this trace on the same conditions, so an empty result means the two evaluations
            // disagree; the trace is left out rather than listed with spans the query excluded (#14093).
            if (matching.isEmpty()) {
                continue;
            }
            all.add(spans);
            matched.add(matching);
        }
        final List<List<StoredSpan>> listed = new ArrayList<>(matched.size());
        for (final List<StoredSpan> matching : matched) {
            listed.add(first(matching, spansPerSpanSet));
        }
        final Set<String> asText = keysToRenderAsText(listed, allowedTags);
        for (int i = 0; i < all.size(); i++) {
            response.getTraces().add(toSearchTrace(all.get(i), matched.get(i).size(), listed.get(i), allowedTags, asText));
        }
        return response;
    }

    /**
     * One trace of {@link #toSearchResponseFromCompactSpans} for a stream, where the traces that follow are not known
     * yet. Each span has its own attributes only, in their own type: the search pads and renders them as text for
     * Grafana, by all the traces of its response, see {@link #keysToRenderAsText}.
     *
     * @param trace           the {@code span_compact} copies of the trace as the storage returned them
     * @param matcher         selects the spans the span set lists
     * @param spansPerSpanSet the most spans the span set lists; zero or less lists all matches
     * @return the trace, or null for one the search leaves out too: no span has a copy, or the matcher accepts none
     */
    @Nullable
    public static OTLPStreamedTrace toStreamedTrace(final List<SpanWrapper> trace,
                                                    final OTLPSpanMatcher matcher,
                                                    final int spansPerSpanSet) throws InvalidProtocolBufferException {
        final List<StoredSpan> spans = flattenCompact(trace);
        final List<StoredSpan> matching = accepted(spans, matcher);
        if (matching.isEmpty()) {
            return null;
        }
        final OTLPStreamedTrace streamed = new OTLPStreamedTrace();
        describe(streamed, spans);
        streamed.setRootFound(spans.stream().anyMatch(StoredSpan::isRoot));
        final SearchResponse.SpanSet spanSet = new SearchResponse.SpanSet();
        for (final StoredSpan stored : first(matching, spansPerSpanSet)) {
            final Map<String, AnyValue> attributes = stored.listedAttributes(null);
            spanSet.getSpans().add(toSearchSpan(stored, listedKeys(attributes.keySet()), attributes, Set.of()));
        }
        spanSet.setMatched(matching.size());
        streamed.getSpanSets().add(spanSet);
        return streamed;
    }

    private static List<StoredSpan> first(final List<StoredSpan> matching, final int spansPerSpanSet) {
        return spansPerSpanSet > 0 && matching.size() > spansPerSpanSet
            ? matching.subList(0, spansPerSpanSet) : matching;
    }

    /**
     * Grafana types a key's column from the first span carrying it, and fails on the next span whose value is of
     * another type ("interface {} is *string, not *int64"); its spans table is one column set over every trace of
     * the response. So a key keeps its OTLP type only when every listed span of the response carries it with the
     * same one; otherwise every span renders it as text, which the "" padding of a span without the key fits.
     */
    private static Set<String> keysToRenderAsText(final List<List<StoredSpan>> listed, final Set<String> allowedTags) {
        final Set<String> asText = new HashSet<>();
        final Set<String> listedKeys = new HashSet<>();
        for (final List<StoredSpan> spans : listed) {
            for (final StoredSpan stored : spans) {
                listedKeys.addAll(stored.listedAttributes(allowedTags).keySet());
            }
        }
        for (final String key : listedKeys) {
            AnyValue.ValueCase seen = null;
            outer:
            for (final List<StoredSpan> spans : listed) {
                for (final StoredSpan stored : spans) {
                    final AnyValue value = stored.listedAttributes(allowedTags).get(key);
                    if (value == null || (seen != null && seen != value.getValueCase())) {
                        asText.add(key);
                        break outer;
                    }
                    seen = value.getValueCase();
                }
            }
        }
        return asText;
    }

    /**
     * @param spans   every span of the trace, for the root, the bounds and {@code serviceStats}
     * @param matched how many spans the query matched, Tempo's {@code matched}
     * @param listed  the matched spans the span set lists, capped by {@code spss}
     * @param asText  the keys rendered as text on every span, see {@link #keysToRenderAsText}
     */
    private static SearchResponse.Trace toSearchTrace(final List<StoredSpan> spans,
                                                      final int matched,
                                                      final List<StoredSpan> listed,
                                                      final Set<String> allowedTags,
                                                      final Set<String> asText) {
        final SearchResponse.Trace trace = new SearchResponse.Trace();
        describe(trace, spans);

        // Every span lists the same keys, missing ones padded with an empty string: Grafana's search.go:369
        // appends "" to a []*string field when a key is absent and panics on nil.
        final Set<String> attributeKeys = new LinkedHashSet<>();
        for (final StoredSpan stored : listed) {
            attributeKeys.addAll(stored.listedAttributes(allowedTags).keySet());
        }
        final Set<String> keys = listedKeys(attributeKeys);

        final SearchResponse.SpanSet spanSet = new SearchResponse.SpanSet();
        for (final StoredSpan stored : listed) {
            spanSet.getSpans().add(toSearchSpan(stored, keys, stored.listedAttributes(allowedTags), asText));
        }
        spanSet.setMatched(matched);
        trace.getSpanSets().add(spanSet);
        return trace;
    }

    /**
     * Fill in what the search tells about a trace as a whole.
     *
     * @param trace the trace to fill in
     * @param spans every span of the trace
     */
    private static void describe(final SearchResponse.Trace trace, final List<StoredSpan> spans) {
        final StoredSpan first = spans.get(0);
        trace.setTraceID(hex(first.span.getTraceId().toByteArray()));
        final StoredSpan root = spans.stream()
                                     .filter(StoredSpan::isRoot)
                                     .findFirst()
                                     .orElse(first);
        trace.setRootServiceName(root.serviceName());
        trace.setRootTraceName(root.span.getName());

        final long minStart = spans.stream().mapToLong(s -> s.span.getStartTimeUnixNano()).min().orElse(0L);
        final long maxEnd = spans.stream().mapToLong(s -> s.span.getEndTimeUnixNano()).max().orElse(minStart);
        trace.setStartTimeUnixNano(String.valueOf(minStart));
        trace.setDurationMs((int) ((maxEnd - minStart) / 1_000_000L));

        for (final StoredSpan stored : spans) {
            final SearchResponse.ServiceStat stat = trace.getServiceStats()
                                                         .computeIfAbsent(stored.serviceName(), k -> new SearchResponse.ServiceStat(0, 0));
            stat.setSpanCount(stat.getSpanCount() + 1);
            if (stored.span.getStatus().getCode() == Status.StatusCode.STATUS_CODE_ERROR) {
                stat.setErrorCount(stat.getErrorCount() + 1);
            }
        }
    }

    /**
     * @param attributeKeys the keys of span attributes
     * @return these keys and the fixed ones, which every span lists
     */
    private static Set<String> listedKeys(final Set<String> attributeKeys) {
        final Set<String> keys = new LinkedHashSet<>(attributeKeys);
        keys.add(SERVICE_NAME);
        keys.add(SPAN_KIND);
        keys.add(STATUS);
        return keys;
    }

    /**
     * @param keys       the attributes the span lists, empty ones for those it does not have
     * @param attributes the attributes the span has
     * @param asText     the keys rendered as text
     */
    private static SearchResponse.Span toSearchSpan(final StoredSpan stored,
                                                    final Set<String> keys,
                                                    final Map<String, AnyValue> attributes,
                                                    final Set<String> asText) {
        final SearchResponse.Span span = new SearchResponse.Span();
        span.setSpanID(hex(stored.span.getSpanId().toByteArray()));
        span.setName(stored.span.getName());
        span.setStartTimeUnixNano(String.valueOf(stored.span.getStartTimeUnixNano()));
        span.setDurationNanos(String.valueOf(stored.span.getEndTimeUnixNano() - stored.span.getStartTimeUnixNano()));
        for (final String key : keys) {
            final SearchResponse.Attribute attribute = new SearchResponse.Attribute();
            attribute.setKey(key);
            final SearchResponse.Value value = new SearchResponse.Value();
            if (SPAN_KIND.equals(key)) {
                value.setStringValue(stored.span.getKind().name());
            } else if (STATUS.equals(key)) {
                // The span status as a fixed attribute, so a trace list can show failures without opening each
                // trace: Tempo's search span has no status field of its own (#14093).
                value.setStringValue(statusSpelling(stored.span));
            } else if (SERVICE_NAME.equals(key)) {
                // The stored service, not the resource's: a service group changes it, and a client compares it
                // with the service it searched for.
                value.setStringValue(stored.serviceName());
            } else if (!attributes.containsKey(key)) {
                value.setStringValue("");
            } else if (asText.contains(key)) {
                value.setStringValue(OTLPValues.render(attributes.get(key)));
            } else {
                fill(value, attributes.get(key));
            }
            attribute.setValue(value);
            span.getAttributes().add(attribute);
        }
        return span;
    }

    private static void fill(final SearchResponse.Value value, final AnyValue anyValue) {
        if (anyValue.hasIntValue()) {
            value.setIntValue(String.valueOf(anyValue.getIntValue()));
        } else if (anyValue.hasBoolValue()) {
            value.setBoolValue(anyValue.getBoolValue());
        } else if (anyValue.hasDoubleValue()) {
            value.setDoubleValue(anyValue.getDoubleValue());
        } else {
            value.setStringValue(OTLPValues.render(anyValue));
        }
    }

    /**
     * @param services the services the trace's single-span messages were stored under, aligned with them; null
     *                 when unknown
     */
    private static List<StoredSpan> flatten(final List<ResourceSpans> trace, final List<String> services) {
        final List<StoredSpan> spans = new ArrayList<>();
        for (int i = 0; i < trace.size(); i++) {
            final ResourceSpans resourceSpans = trace.get(i);
            final String service = services == null || i >= services.size() ? "" : services.get(i);
            for (final ScopeSpans scopeSpans : resourceSpans.getScopeSpansList()) {
                for (final Span span : scopeSpans.getSpansList()) {
                    spans.add(new StoredSpan(resourceSpans.getResource(), scopeSpans.getScope(), span, service, "", "", false));
                }
            }
        }
        return spans;
    }

    /**
     * The spans of one trace of {@code span_compact} wrappers, each with the service, instance and peer service it
     * was stored under, so a copy, which may keep none of the attributes they were resolved from, matches and
     * answers as its whole span would. A wrapper with an empty span, stored before {@code span_compact} existed,
     * parses to no span and is left out.
     */
    private static List<StoredSpan> flattenCompact(final List<SpanWrapper> trace) throws InvalidProtocolBufferException {
        final List<StoredSpan> spans = new ArrayList<>();
        for (final SpanWrapper wrapper : trace) {
            if (wrapper.getSource() != Source.OTLP) {
                continue;
            }
            final ResourceSpans resourceSpans = ResourceSpans.parseFrom(wrapper.getSpan());
            for (final ScopeSpans scopeSpans : resourceSpans.getScopeSpansList()) {
                for (final Span span : scopeSpans.getSpansList()) {
                    spans.add(new StoredSpan(resourceSpans.getResource(), scopeSpans.getScope(), span,
                                             wrapper.getService(), wrapper.getServiceInstance(),
                                             wrapper.getPeerService(), wrapper.getCompact()));
                }
            }
        }
        return spans;
    }

    private static JsonArray arrayOf(final JsonObject object, final String member) {
        final JsonElement element = object.get(member);
        return element != null && element.isJsonArray() ? element.getAsJsonArray() : new JsonArray();
    }

    private static void base64ToHex(final JsonObject object, final String member) {
        final JsonElement element = object.get(member);
        if (element == null || !element.isJsonPrimitive()) {
            return;
        }
        object.addProperty(member, hex(Base64.getDecoder().decode(element.getAsString())));
    }

    private static String hex(final byte[] bytes) {
        return Hex.encodeHexString(bytes);
    }

    @AllArgsConstructor
    @EqualsAndHashCode
    private static final class ResourceKey {
        private final Resource resource;
        private final String schemaUrl;
    }

    @AllArgsConstructor
    @EqualsAndHashCode
    private static final class ScopeKey {
        private final InstrumentationScope scope;
        private final String schemaUrl;
    }

    /**
     * A span with the resource and instrumentation scope it was stored under.
     */
    @AllArgsConstructor
    private static final class StoredSpan {
        private final Resource resource;
        private final InstrumentationScope scope;
        private final Span span;
        /**
         * The service the span was stored under; empty when the wrapper carried none.
         */
        private final String storedService;
        /**
         * The stored {@code service_instance} and {@code peer_service}; empty when the wrapper carried none.
         */
        private final String storedInstance;
        private final String storedPeer;
        /**
         * The span is a {@code span_compact} copy; false when it was read in full.
         */
        private final boolean compact;

        /**
         * The service name the receiver stored: the one the wrapper carries, which a service group may have
         * changed, else resolved from the same resource keys in the same order.
         */
        String serviceName() {
            return storedService.isEmpty()
                ? OTLPSpanMatcher.attribute(resource.getAttributesList(), OTLPSpanRecord.SERVICE_NAME_RESOURCE_KEYS)
                : storedService;
        }

        String instance() {
            return storedInstance.isEmpty()
                ? OTLPSpanMatcher.attribute(resource.getAttributesList(), OTLPSpanRecord.SERVICE_INSTANCE_RESOURCE_KEYS)
                : storedInstance;
        }

        String peer() {
            return storedPeer.isEmpty()
                ? OTLPSpanMatcher.attribute(span.getAttributesList(), List.of(OTLPSpanRecord.PEER_SERVICE_ATTRIBUTE))
                : storedPeer;
        }

        boolean isRoot() {
            return span.getParentSpanId().isEmpty();
        }

        boolean matches(final OTLPSpanMatcher matcher) {
            return matcher.matches(resource, scope, span, storedService, storedInstance, storedPeer, compact);
        }

        /**
         * The resource and span attributes the search list shows, as one map, the span winning a duplicated key.
         *
         * @param allowedTags the keys shown; null shows every attribute
         */
        Map<String, AnyValue> listedAttributes(final Set<String> allowedTags) {
            final Map<String, AnyValue> attributes = new LinkedHashMap<>();
            for (final KeyValue attribute : resource.getAttributesList()) {
                attributes.put(attribute.getKey(), attribute.getValue());
            }
            for (final KeyValue attribute : span.getAttributesList()) {
                attributes.put(attribute.getKey(), attribute.getValue());
            }
            if (allowedTags != null) {
                attributes.keySet().retainAll(allowedTags);
            }
            return attributes;
        }
    }
}
