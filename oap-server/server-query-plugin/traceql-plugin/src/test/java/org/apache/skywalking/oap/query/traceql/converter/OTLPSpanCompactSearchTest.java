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

import com.google.protobuf.ByteString;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.ResourceSpans;
import io.opentelemetry.proto.trace.v1.ScopeSpans;
import io.opentelemetry.proto.trace.v1.Span;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.query.traceql.entity.OTLPStreamedTrace;
import org.apache.skywalking.oap.query.traceql.entity.SearchResponse;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.Tag;
import org.apache.skywalking.oap.server.core.query.input.OTLPTraceQueryCondition;
import org.apache.skywalking.oap.server.core.storage.query.proto.Source;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The search over compact spans: a span keeps only the listed attributes, so the matcher takes the instance and the
 * peer service from the stored columns and leaves a condition on an unlisted attribute to the storage.
 */
class OTLPSpanCompactSearchTest {
    /**
     * The keys the copies keep with receiver-otel's defaults: otlpTracesListResultTags, here also standing in for
     * otlpTraceSearchableTags.
     */
    private static final Set<String> KEPT = Set.of("span.http.request.method", "span.http.response.status_code");
    private static final Resource COMPACT_RESOURCE = Resource.getDefaultInstance();
    private static final InstrumentationScope SCOPE = InstrumentationScope.newBuilder().setName("io.opentelemetry.okhttp").build();
    private static final Span COMPACT_SPAN = Span.newBuilder()
                                                 .setTraceId(ByteString.copyFrom(new byte[16]))
                                                 .setSpanId(ByteString.copyFrom(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}))
                                                 .setName("POST /stock")
                                                 .setKind(Span.SpanKind.SPAN_KIND_CLIENT)
                                                 .setStartTimeUnixNano(1_000_000_000L)
                                                 .setEndTimeUnixNano(1_002_000_000L)
                                                 .addAttributes(string("http.request.method", "POST"))
                                                 .build();

    @Test
    void shouldMatchTheInstanceAndPeerFromTheStoredColumns() {
        final OTLPTraceQueryCondition condition = new OTLPTraceQueryCondition();
        condition.setServiceInstance("checkout-1");
        condition.setPeerService("inventory");
        final OTLPSpanMatcher matcher = new OTLPSpanMatcher(condition, null, KEPT);

        assertTrue(matcher.matches(COMPACT_RESOURCE, SCOPE, COMPACT_SPAN, "checkout", "checkout-1", "inventory"));
        assertFalse(matcher.matches(COMPACT_RESOURCE, SCOPE, COMPACT_SPAN, "checkout", "checkout-2", "inventory"));
        assertFalse(matcher.matches(COMPACT_RESOURCE, SCOPE, COMPACT_SPAN, "checkout", "checkout-1", "payments"));
    }

    @Test
    void shouldLeaveAConditionOnAnAttributeTheCopyLacksToTheStorage() {
        final OTLPTraceQueryCondition condition = new OTLPTraceQueryCondition();
        condition.getTags().add(new Tag("span.user.id", "u-42"));
        condition.getTags().add(new Tag("deployment.environment", "prod"));

        assertTrue(new OTLPSpanMatcher(condition, null, KEPT).matches(COMPACT_RESOURCE, SCOPE, COMPACT_SPAN));
        // A whole span is checked on every condition, and the span carries neither attribute.
        assertFalse(new OTLPSpanMatcher(condition, null).matches(COMPACT_RESOURCE, SCOPE, COMPACT_SPAN));
    }

    /**
     * A span stored without a copy is read in full, so a missing attribute proves the span lacks it, even with the
     * kept keys given.
     */
    @Test
    void shouldCheckEveryConditionOnASpanReadInFull() {
        final OTLPTraceQueryCondition condition = new OTLPTraceQueryCondition();
        condition.getTags().add(new Tag("span.user.id", "u-42"));
        final OTLPSpanMatcher matcher = new OTLPSpanMatcher(condition, null, KEPT);

        assertTrue(matcher.matches(COMPACT_RESOURCE, SCOPE, COMPACT_SPAN, "checkout", "", "", true));
        assertFalse(matcher.matches(COMPACT_RESOURCE, SCOPE, COMPACT_SPAN, "checkout", "", "", false));
        assertTrue(matcher.matches(COMPACT_RESOURCE, SCOPE, COMPACT_SPAN.toBuilder()
            .addAttributes(string("user.id", "u-42")).build(), "checkout", "", "", false));
    }

    @Test
    void shouldStillCheckAConditionOnAListedAttribute() {
        final OTLPTraceQueryCondition get = new OTLPTraceQueryCondition();
        get.getTags().add(new Tag("span.http.request.method", "GET"));
        final OTLPTraceQueryCondition post = new OTLPTraceQueryCondition();
        post.getTags().add(new Tag("span.http.request.method", "POST"));

        assertFalse(new OTLPSpanMatcher(get, null, KEPT).matches(COMPACT_RESOURCE, SCOPE, COMPACT_SPAN));
        assertTrue(new OTLPSpanMatcher(post, null, KEPT).matches(COMPACT_RESOURCE, SCOPE, COMPACT_SPAN));
    }

    /**
     * The copy keeps every span's method, so a copy without one is a span without one, which the condition fails.
     */
    @Test
    void shouldFailASpanLackingAKeyTheCopyKeeps() {
        final OTLPTraceQueryCondition get = new OTLPTraceQueryCondition();
        get.getTags().add(new Tag("span.http.request.method", "GET"));
        final Span dbSpan = COMPACT_SPAN.toBuilder().clearAttributes().setName("SELECT orders").build();

        assertFalse(new OTLPSpanMatcher(get, null, KEPT).matches(COMPACT_RESOURCE, SCOPE, dbSpan));
    }

    @Test
    void shouldFailAnUnscopedConditionWhenTheCopyKeepsBothScopes() {
        final OTLPTraceQueryCondition get = new OTLPTraceQueryCondition();
        get.getTags().add(new Tag("http.request.method", "GET"));
        final Set<String> bothScopes = Set.of("resource.http.request.method", "span.http.request.method");

        assertFalse(new OTLPSpanMatcher(get, null, bothScopes).matches(COMPACT_RESOURCE, SCOPE, COMPACT_SPAN));
        assertTrue(new OTLPSpanMatcher(get, null, bothScopes).matches(
            COMPACT_RESOURCE, SCOPE, COMPACT_SPAN.toBuilder().clearAttributes()
                                                 .addAttributes(string("http.request.method", "GET")).build()));
    }

    @Test
    void shouldFailAnUnscopedConditionOnlyWhenTheCopyCarriesBothScopes() {
        final OTLPTraceQueryCondition get = new OTLPTraceQueryCondition();
        get.getTags().add(new Tag("http.request.method", "GET"));
        final OTLPSpanMatcher matcher = new OTLPSpanMatcher(get, null, KEPT);

        // The copy carries only the span's method, so the resource may carry the GET the storage matched.
        assertTrue(matcher.matches(COMPACT_RESOURCE, SCOPE, COMPACT_SPAN));
        final Resource withMethod = Resource.newBuilder().addAttributes(string("http.request.method", "PUT")).build();
        assertFalse(matcher.matches(withMethod, SCOPE, COMPACT_SPAN));
    }

    @Test
    void shouldListEveryAttributeTheCopyKept() throws Exception {
        final Resource resource = Resource.newBuilder()
                                          .addAttributes(string("http.request.method", "FROM-RESOURCE"))
                                          .addAttributes(string("deployment.environment", "prod"))
                                          .build();
        final SpanWrapper wrapper = SpanWrapper.newBuilder()
                                               .setSpan(ResourceSpans.newBuilder()
                                                                     .setResource(resource)
                                                                     .addScopeSpans(ScopeSpans.newBuilder()
                                                                                              .setScope(SCOPE)
                                                                                              .addSpans(COMPACT_SPAN))
                                                                     .build()
                                                                     .toByteString())
                                               .setSource(Source.OTLP)
                                               .setService("checkout")
                                               .setCompact(true)
                                               .build();

        final SearchResponse response = OTLPTraceAssembler.toSearchResponseFromCompactSpans(
            List.of(List.of(wrapper)), new OTLPSpanMatcher(new OTLPTraceQueryCondition(), null, KEPT), 0);

        final Map<String, String> attributes = response.getTraces().get(0).getSpanSets().get(0).getSpans().get(0)
            .getAttributes().stream()
            .collect(Collectors.toMap(SearchResponse.Attribute::getKey, a -> a.getValue().getStringValue()));
        // Listed without their scope, the span's method winning over the resource's.
        assertEquals("prod", attributes.get("deployment.environment"));
        assertEquals("POST", attributes.get("http.request.method"));
        assertEquals("checkout", attributes.get("service.name"));
        assertEquals("SPAN_KIND_CLIENT", attributes.get("span.kind"));
    }

    @Test
    void shouldListTheCompactSpansAndLeaveOutAnEmptyOne() throws Exception {
        final OTLPTraceQueryCondition condition = new OTLPTraceQueryCondition();
        condition.setServiceInstance("checkout-1");
        final SpanWrapper compact = SpanWrapper.newBuilder()
                                               .setSpan(ResourceSpans.newBuilder()
                                                                     .setResource(COMPACT_RESOURCE)
                                                                     .addScopeSpans(ScopeSpans.newBuilder()
                                                                                              .setScope(SCOPE)
                                                                                              .addSpans(COMPACT_SPAN))
                                                                     .build()
                                                                     .toByteString())
                                               .setSource(Source.OTLP)
                                               .setService("checkout")
                                               .setServiceInstance("checkout-1")
                                               .setPeerService("inventory")
                                               .setCompact(true)
                                               .build();
        // a span stored before span_compact existed
        final SpanWrapper empty = SpanWrapper.newBuilder().setSource(Source.OTLP).setService("frontend").build();

        final SearchResponse response = OTLPTraceAssembler.toSearchResponseFromCompactSpans(
            List.of(List.of(empty, compact)), new OTLPSpanMatcher(condition, null, KEPT), 0);

        assertEquals(1, response.getTraces().size());
        final SearchResponse.Trace trace = response.getTraces().get(0);
        assertEquals(Set.of("checkout"), trace.getServiceStats().keySet());
        assertEquals(1, trace.getSpanSets().get(0).getSpans().size());
        final Map<String, String> attributes = trace.getSpanSets().get(0).getSpans().get(0).getAttributes().stream()
            .collect(Collectors.toMap(SearchResponse.Attribute::getKey, a -> a.getValue().getStringValue()));
        assertEquals("POST", attributes.get("http.request.method"));
        assertEquals("checkout", attributes.get("service.name"));
    }

    @Test
    void shouldListACopyLackingADroppedKeyButNotASpanReadInFull() throws Exception {
        final OTLPTraceQueryCondition condition = new OTLPTraceQueryCondition();
        condition.getTags().add(new Tag("span.user.id", "u-42"));
        final ByteString span = ResourceSpans.newBuilder()
                                             .setResource(COMPACT_RESOURCE)
                                             .addScopeSpans(ScopeSpans.newBuilder().setScope(SCOPE).addSpans(COMPACT_SPAN))
                                             .build()
                                             .toByteString();
        final SpanWrapper copy = SpanWrapper.newBuilder()
                                            .setSpan(span)
                                            .setSource(Source.OTLP)
                                            .setService("checkout")
                                            .setCompact(true)
                                            .build();
        // a span stored before span_compact existed, read in full from data_binary
        final SpanWrapper whole = SpanWrapper.newBuilder().setSpan(span).setSource(Source.OTLP).setService("frontend").build();

        final SearchResponse response = OTLPTraceAssembler.toSearchResponseFromCompactSpans(
            List.of(List.of(copy, whole)), new OTLPSpanMatcher(condition, null, KEPT), 0);

        assertEquals(1, response.getTraces().size());
        final List<SearchResponse.Span> spans = response.getTraces().get(0).getSpanSets().get(0).getSpans();
        assertEquals(1, spans.size());
        assertTrue(spans.get(0).getAttributes().stream().anyMatch(
            a -> "service.name".equals(a.getKey()) && "checkout".equals(a.getValue().getStringValue())));
    }

    @Test
    void shouldLeaveOutATraceOfOnlyEmptySpans() throws Exception {
        final SpanWrapper empty = SpanWrapper.newBuilder().setSource(Source.OTLP).setService("frontend").build();

        assertTrue(OTLPTraceAssembler.toSearchResponseFromCompactSpans(
            List.of(List.of(empty)), new OTLPSpanMatcher(new OTLPTraceQueryCondition(), null, KEPT), 0)
                                     .getTraces().isEmpty());
    }

    private static KeyValue string(final String key, final String value) {
        return KeyValue.newBuilder().setKey(key).setValue(AnyValue.newBuilder().setStringValue(value)).build();
    }

    @Test
    void shouldKeepTheOwnAttributesOfEachSpanInAStream() throws Exception {
        final SpanWrapper numeric = copy("checkout", COMPACT_SPAN.toBuilder().addAttributes(
            KeyValue.newBuilder().setKey("http.response.status_code").setValue(AnyValue.newBuilder().setIntValue(200)))
                                                                .build());
        final SpanWrapper text = copy("frontend", COMPACT_SPAN.toBuilder().clearAttributes().addAttributes(
            string("http.response.status_code", "200")).build());
        final List<SpanWrapper> trace = List.of(numeric, text);
        final OTLPSpanMatcher matcher = new OTLPSpanMatcher(new OTLPTraceQueryCondition(), null, KEPT);

        final OTLPStreamedTrace streamed = OTLPTraceAssembler.toStreamedTrace(trace, matcher, 3);

        final List<SearchResponse.Span> spans = streamed.getSpanSets().get(0).getSpans();
        assertEquals(List.of("http.request.method", "http.response.status_code", "service.name", "span.kind", "status"),
                     keys(spans.get(0)));
        assertEquals("200", value(spans.get(0), "http.response.status_code").getIntValue());
        assertEquals(List.of("http.response.status_code", "service.name", "span.kind", "status"), keys(spans.get(1)));
        assertEquals("200", value(spans.get(1), "http.response.status_code").getStringValue());

        // Apart from the attributes, it is what the search returns.
        final SearchResponse.Trace searched =
            OTLPTraceAssembler.toSearchResponseFromCompactSpans(List.of(trace), matcher, 3).getTraces().get(0);
        assertEquals(searched.getTraceID(), streamed.getTraceID());
        assertEquals(searched.getRootServiceName(), streamed.getRootServiceName());
        assertEquals(searched.getRootTraceName(), streamed.getRootTraceName());
        assertEquals(searched.getStartTimeUnixNano(), streamed.getStartTimeUnixNano());
        assertEquals(searched.getDurationMs(), streamed.getDurationMs());
        assertEquals(searched.getServiceStats(), streamed.getServiceStats());
        assertEquals(searched.getSpanSets().get(0).getMatched(), streamed.getSpanSets().get(0).getMatched());
    }

    @Test
    void shouldListTheNameOfEachSpanInTheSearchAndInAStream() throws Exception {
        final Span child = COMPACT_SPAN.toBuilder().setParentSpanId(COMPACT_SPAN.getSpanId()).setName("SELECT orders").build();
        final List<SpanWrapper> trace = List.of(copy("inventory", child), copy("checkout", COMPACT_SPAN));
        final OTLPSpanMatcher matcher = new OTLPSpanMatcher(new OTLPTraceQueryCondition(), null, KEPT);

        final SearchResponse.Trace searched =
            OTLPTraceAssembler.toSearchResponseFromCompactSpans(List.of(trace), matcher, 3).getTraces().get(0);
        final OTLPStreamedTrace streamed = OTLPTraceAssembler.toStreamedTrace(trace, matcher, 3);

        // The trace carries the name of its root only.
        assertEquals("POST /stock", searched.getRootTraceName());
        assertEquals(List.of("SELECT orders", "POST /stock"), names(searched));
        assertEquals(List.of("SELECT orders", "POST /stock"), names(streamed));
    }

    private static List<String> names(final SearchResponse.Trace trace) {
        return trace.getSpanSets().get(0).getSpans().stream().map(SearchResponse.Span::getName).collect(Collectors.toList());
    }

    @Test
    void shouldTellAStreamedTraceWithoutItsRoot() throws Exception {
        final OTLPSpanMatcher matcher = new OTLPSpanMatcher(new OTLPTraceQueryCondition(), null, KEPT);
        final Span child = COMPACT_SPAN.toBuilder().setParentSpanId(COMPACT_SPAN.getSpanId()).setName("child").build();

        final OTLPStreamedTrace whole = OTLPTraceAssembler.toStreamedTrace(
            List.of(copy("inventory", child), copy("checkout", COMPACT_SPAN)), matcher, 3);
        final OTLPStreamedTrace part = OTLPTraceAssembler.toStreamedTrace(List.of(copy("inventory", child)), matcher, 3);

        assertTrue(whole.isRootFound());
        assertEquals("checkout", whole.getRootServiceName());
        assertEquals("POST /stock", whole.getRootTraceName());
        assertFalse(part.isRootFound());
        assertEquals("inventory", part.getRootServiceName());
        assertEquals("child", part.getRootTraceName());
    }

    @Test
    void shouldListTheFirstMatchingSpansOfAStreamedTraceAndCountTheOthers() throws Exception {
        final OTLPTraceQueryCondition condition = new OTLPTraceQueryCondition();
        condition.setServiceName("checkout");

        final OTLPStreamedTrace trace = OTLPTraceAssembler.toStreamedTrace(
            List.of(copy("frontend", COMPACT_SPAN), copy("checkout", COMPACT_SPAN), copy("checkout", COMPACT_SPAN)),
            new OTLPSpanMatcher(condition, null, KEPT), 1);

        final SearchResponse.SpanSet spanSet = trace.getSpanSets().get(0);
        assertEquals(1, spanSet.getSpans().size());
        assertEquals("checkout", value(spanSet.getSpans().get(0), "service.name").getStringValue());
        assertEquals(2, spanSet.getMatched());
        assertEquals(Set.of("frontend", "checkout"), trace.getServiceStats().keySet());
    }

    @Test
    void shouldLeaveOutAStreamedTraceThatTheSearchLeavesOut() throws Exception {
        final SpanWrapper empty = SpanWrapper.newBuilder().setSource(Source.OTLP).setService("frontend").build();
        final OTLPTraceQueryCondition other = new OTLPTraceQueryCondition();
        other.setServiceName("payment");

        assertNull(OTLPTraceAssembler.toStreamedTrace(
            List.of(empty), new OTLPSpanMatcher(new OTLPTraceQueryCondition(), null, KEPT), 3));
        assertNull(OTLPTraceAssembler.toStreamedTrace(
            List.of(copy("checkout", COMPACT_SPAN)), new OTLPSpanMatcher(other, null, KEPT), 3));
    }

    private static SpanWrapper copy(final String service, final Span span) {
        return SpanWrapper.newBuilder()
                          .setSpan(ResourceSpans.newBuilder()
                                                .setResource(COMPACT_RESOURCE)
                                                .addScopeSpans(ScopeSpans.newBuilder().setScope(SCOPE).addSpans(span))
                                                .build()
                                                .toByteString())
                          .setSource(Source.OTLP)
                          .setService(service)
                          .setCompact(true)
                          .build();
    }

    private static List<String> keys(final SearchResponse.Span span) {
        return span.getAttributes().stream().map(SearchResponse.Attribute::getKey).collect(Collectors.toList());
    }

    private static SearchResponse.Value value(final SearchResponse.Span span, final String key) {
        return span.getAttributes().stream().filter(a -> key.equals(a.getKey())).findFirst().orElseThrow().getValue();
    }
}
