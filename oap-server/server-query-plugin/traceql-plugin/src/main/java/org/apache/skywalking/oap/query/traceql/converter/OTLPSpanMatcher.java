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

import io.opentelemetry.proto.common.v1.InstrumentationScope;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.resource.v1.Resource;
import io.opentelemetry.proto.trace.v1.Span;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.Tag;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.otlp.OTLPSpanRecord;
import org.apache.skywalking.oap.server.core.query.input.OTLPTraceQueryCondition;
import org.apache.skywalking.oap.server.receiver.otel.otlp.OTLPValues;
import org.apache.skywalking.oap.server.library.util.StringUtil;

/**
 * Re-evaluates an {@link OTLPTraceQueryCondition} against one stored span, so a search result lists the spans that
 * matched instead of every span of the matched trace, as Tempo does. The storage applied the same conditions per
 * span already; this mirrors them over the decoded {@code ResourceSpans}, resolving service and instance from the
 * resource the way the receiver did, formatting the service, span and peer names with the same {@link NamingControl}
 * the receiver indexed them with, and rendering attributes the way the {@code key=value} index did.
 */
public final class OTLPSpanMatcher {
    private final OTLPTraceQueryCondition condition;
    private final NamingControl namingControl;
    /**
     * One entry per tag condition.
     */
    private final List<TagCondition> tags = new ArrayList<>();
    /**
     * The scoped keys the {@code span_compact} copies keep, or null when the spans are whole.
     */
    private final Set<String> compactTagKeys;

    /**
     * Compares the raw names; for tests. Production code passes the {@link NamingControl}.
     */
    public OTLPSpanMatcher(final OTLPTraceQueryCondition condition) {
        this(condition, null);
    }

    /**
     * @param namingControl the rules {@code OTLPSpanForward} applied to the indexed service, span and peer names, so
     *                      the comparison sees the names the storage matched; null compares the raw names
     */
    public OTLPSpanMatcher(final OTLPTraceQueryCondition condition, final NamingControl namingControl) {
        this(condition, namingControl, null);
    }

    /**
     * @param compactTagKeys the spans are {@code span_compact} copies, which keep only these scoped keys:
     *                       {@code receiver-otel}'s {@code otlpTracesListResultTags} and
     *                       {@code otlpTraceSearchableTags}, see {@code ConfigService#getOtlpSpanCompactTagKeys}.
     *                       A tag condition then fails a span only when no form matches and the copy tells every
     *                       scope the condition may match: it carries the key, or the key is one it keeps, so the
     *                       whole span lacks it too. A key the copy may have dropped is left to the storage, which
     *                       matched it on the whole span. Null when the spans are whole. A span read in full,
     *                       stored without a copy, is matched strictly, see
     *                       {@link #matches(Resource, InstrumentationScope, Span, String, String, String, boolean)}
     */
    public OTLPSpanMatcher(final OTLPTraceQueryCondition condition, final NamingControl namingControl,
                           final Set<String> compactTagKeys) {
        this.condition = condition;
        this.namingControl = namingControl;
        this.compactTagKeys = compactTagKeys;
        if (condition.getTags() != null) {
            for (final Tag tag : condition.getTags()) {
                tags.add(new TagCondition(tag.getKey(), tag.getValue()));
            }
        }
    }

    public boolean matches(final Resource resource, final InstrumentationScope scope, final Span span) {
        return matches(resource, scope, span, "");
    }

    public boolean matches(final Resource resource, final InstrumentationScope scope, final Span span,
                           final String storedService) {
        return matches(resource, scope, span, storedService, "", "");
    }

    /**
     * @param storedService the service the span was stored under, which the search matched and the receiver may
     *                      have grouped, see {@code receiver-otel.otlpServiceGroupKeys}; empty for a span stored
     *                      without it, whose service is resolved from the resource as the receiver did
     * @param storedInstance the stored {@code service_instance} column, resolved by the receiver as this does from
     *                       the resource; empty for a span stored without it
     * @param storedPeer     the stored {@code peer_service} column, formatted by the receiver as this does; empty for
     *                       a span stored without it
     */
    public boolean matches(final Resource resource, final InstrumentationScope scope, final Span span,
                           final String storedService, final String storedInstance, final String storedPeer) {
        return matches(resource, scope, span, storedService, storedInstance, storedPeer, true);
    }

    /**
     * @param compact the span is a {@code span_compact} copy, {@code SpanWrapper.compact}; false for a span read in
     *                full, whose missing attribute proves the span lacks it, so it gets no leniency for the keys the
     *                copy drops
     */
    public boolean matches(final Resource resource, final InstrumentationScope scope, final Span span,
                           final String storedService, final String storedInstance, final String storedPeer,
                           final boolean compact) {
        final String serviceName = StringUtil.isNotEmpty(storedService) ? storedService : formatServiceName(
            attribute(resource.getAttributesList(), OTLPSpanRecord.SERVICE_NAME_RESOURCE_KEYS));
        final String instance = StringUtil.isNotEmpty(storedInstance) ? storedInstance
            : attribute(resource.getAttributesList(), OTLPSpanRecord.SERVICE_INSTANCE_RESOURCE_KEYS);
        final String peer = StringUtil.isNotEmpty(storedPeer) ? storedPeer : formatServiceName(
            attribute(span.getAttributesList(), List.of(OTLPSpanRecord.PEER_SERVICE_ATTRIBUTE)));
        if (differs(condition.getServiceName(), serviceName)
            || differs(condition.getServiceInstance(), instance)
            || differs(condition.getScopeName(), scope.getName())
            || differs(condition.getSpanName(), formatSpanName(serviceName, span.getName()))
            || differs(condition.getPeerService(), peer)) {
            return false;
        }
        if (condition.getKind() != null && condition.getKind() != span.getKindValue()) {
            return false;
        }
        if (condition.getStatusCode() != null && condition.getStatusCode() != span.getStatus().getCodeValue()) {
            return false;
        }
        final long duration = span.getEndTimeUnixNano() - span.getStartTimeUnixNano();
        if (condition.getMinDurationNanos() != null && duration < condition.getMinDurationNanos()) {
            return false;
        }
        if (condition.getMaxDurationNanos() != null && duration > condition.getMaxDurationNanos()) {
            return false;
        }
        if (tags.isEmpty()) {
            return true;
        }
        final Set<String> rendered = new HashSet<>();
        final Set<String> carried = new HashSet<>();
        for (final KeyValue attribute : resource.getAttributesList()) {
            carried.add(OTLPSpanRecord.RESOURCE_TAG_PREFIX + attribute.getKey());
            rendered.add(OTLPSpanRecord.RESOURCE_TAG_PREFIX + attribute.getKey() + "=" + OTLPValues.render(attribute.getValue()));
        }
        for (final KeyValue attribute : span.getAttributesList()) {
            carried.add(OTLPSpanRecord.SPAN_TAG_PREFIX + attribute.getKey());
            rendered.add(OTLPSpanRecord.SPAN_TAG_PREFIX + attribute.getKey() + "=" + OTLPValues.render(attribute.getValue()));
        }
        for (final TagCondition tag : tags) {
            if (tag.forms.stream().noneMatch(rendered::contains)
                && (compactTagKeys == null || !compact
                || tag.scopedKeys.stream().allMatch(key -> carried.contains(key) || compactTagKeys.contains(key)))) {
                return false;
            }
        }
        return true;
    }

    private static boolean differs(final String expected, final String actual) {
        return StringUtil.isNotEmpty(expected) && !expected.equals(actual);
    }

    private String formatServiceName(final String name) {
        return namingControl == null || StringUtil.isEmpty(name) ? name : namingControl.formatServiceName(name);
    }

    private String formatSpanName(final String serviceName, final String name) {
        return namingControl == null ? name : namingControl.formatEndpointName(serviceName, name);
    }

    /**
     * The rendered value of the first key present with a non-empty value, or an empty string.
     */
    static String attribute(final List<KeyValue> attributes, final List<String> keys) {
        for (final String key : keys) {
            for (final KeyValue attribute : attributes) {
                if (key.equals(attribute.getKey())) {
                    final String value = OTLPValues.render(attribute.getValue());
                    if (StringUtil.isNotEmpty(value)) {
                        return value;
                    }
                }
            }
        }
        return "";
    }

    private static final class TagCondition {
        /**
         * The index forms the condition matches, see {@link OTLPSpanRecord#indexedTags}: the one scoped form, or the
         * two an unscoped key accepts.
         */
        private final List<String> forms;
        /**
         * The scoped attribute keys of {@link #forms}.
         */
        private final List<String> scopedKeys;

        TagCondition(final String key, final String value) {
            this.forms = OTLPSpanRecord.indexedTags(key, value);
            this.scopedKeys = key.startsWith(OTLPSpanRecord.RESOURCE_TAG_PREFIX)
                || key.startsWith(OTLPSpanRecord.SPAN_TAG_PREFIX)
                ? List.of(key)
                : List.of(OTLPSpanRecord.RESOURCE_TAG_PREFIX + key, OTLPSpanRecord.SPAN_TAG_PREFIX + key);
        }
    }
}
