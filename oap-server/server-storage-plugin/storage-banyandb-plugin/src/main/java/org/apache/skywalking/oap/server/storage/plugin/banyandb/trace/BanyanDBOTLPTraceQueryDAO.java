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

package org.apache.skywalking.oap.server.storage.plugin.banyandb.trace;

import com.google.common.collect.ImmutableSet;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import javax.annotation.Nullable;
import org.apache.skywalking.banyandb.model.v1.BanyandbModel;
import org.apache.skywalking.banyandb.trace.v1.BanyandbTrace;
import org.apache.skywalking.library.banyandb.v1.client.BanyanDBAPIVersion;
import org.apache.skywalking.library.banyandb.v1.client.DataPoint;
import org.apache.skywalking.library.banyandb.v1.client.MeasureQueryResponse;
import org.apache.skywalking.library.banyandb.v1.client.TimestampRange;
import org.apache.skywalking.library.banyandb.v1.client.TraceQueryResponse;
import org.apache.skywalking.oap.server.core.analysis.DownSampling;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.Tag;
import org.apache.skywalking.oap.server.core.otlp.OTLPServiceRelationTraffic;
import org.apache.skywalking.oap.server.core.otlp.OTLPServiceSpanTraffic;
import org.apache.skywalking.oap.server.core.otlp.OTLPServiceTraffic;
import org.apache.skywalking.oap.server.core.otlp.OTLPSpanRecord;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.input.OTLPTraceQueryCondition;
import org.apache.skywalking.oap.server.core.query.stream.LimitedQueryStream;
import org.apache.skywalking.oap.server.core.query.stream.QueryStream;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamOptions;
import org.apache.skywalking.oap.server.core.query.stream.QueryStreamUnsupportedException;
import org.apache.skywalking.oap.server.core.query.type.QueryOrder;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.RetrievedTimeRange;
import org.apache.skywalking.oap.server.core.query.type.trace.v2.StoredTrace;
import org.apache.skywalking.oap.server.core.storage.query.IOTLPTraceQueryDAO;
import org.apache.skywalking.oap.server.core.storage.query.proto.Source;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;
import org.apache.skywalking.oap.server.library.util.CollectionUtils;
import org.apache.skywalking.oap.server.library.util.StringUtil;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.BanyanDBConverter;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.BanyanDBStorageClient;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.MetadataRegistry;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.stream.AbstractBanyanDBDAO;
import org.apache.skywalking.oap.server.storage.plugin.banyandb.stream.Conditions;

/**
 * Reads {@code otlp_span} through the BanyanDB trace model, which returns the spans of each matched trace already
 * grouped, and the three name catalogs through their index-mode measures.
 */
public class BanyanDBOTLPTraceQueryDAO extends AbstractBanyanDBDAO implements IOTLPTraceQueryDAO {
    /**
     * Every field of a compact span's {@link SpanWrapper}, so the search builds it from tags alone and never needs
     * the payload, the whole span.
     */
    private static final List<String> COMPACT_TAGS = List.of(
        OTLPSpanRecord.SPAN_COMPACT, OTLPSpanRecord.SERVICE_NAME, OTLPSpanRecord.SERVICE_INSTANCE,
        OTLPSpanRecord.PEER_SERVICE);

    private static final int QUERY_MAX_SIZE = Integer.MAX_VALUE;
    private static final Set<String> SERVICE_TRAFFIC_TAGS = ImmutableSet.of(
        OTLPServiceTraffic.SERVICE_NAME, OTLPServiceTraffic.LAYER);
    private static final OTLPServiceTraffic.Builder SERVICE_TRAFFIC_BUILDER = new OTLPServiceTraffic.Builder();
    private static final Set<String> SPAN_TRAFFIC_TAGS = ImmutableSet.of(OTLPServiceSpanTraffic.SPAN_NAME);
    private static final Set<String> RELATION_TRAFFIC_TAGS = ImmutableSet.of(OTLPServiceRelationTraffic.PEER_SERVICE);

    public BanyanDBOTLPTraceQueryDAO(final BanyanDBStorageClient client) {
        super(client);
    }

    @Override
    public List<OTLPServiceTraffic> getServices(@Nullable final String layer) throws IOException {
        final MetadataRegistry.Schema schema = MetadataRegistry.INSTANCE.findMetricMetadata(
            OTLPServiceTraffic.INDEX_NAME, DownSampling.Minute);
        // No time range on the catalogs, see IOTLPTraceQueryDAO#getServices.
        final Conditions where = Conditions.create();
        if (layer != null) {
            where.eq(OTLPServiceTraffic.LAYER, layer);
        }
        // After every condition: Conditions appends each one at the end of the query text, past a LIMIT already set.
        where.limit(QUERY_MAX_SIZE);
        final MeasureQueryResponse resp = queryDebuggable(
            false, schema, SERVICE_TRAFFIC_TAGS, Collections.emptySet(), null, where);
        final List<OTLPServiceTraffic> services = new ArrayList<>();
        for (final DataPoint dataPoint : resp.getDataPoints()) {
            services.add(SERVICE_TRAFFIC_BUILDER.storage2Entity(new BanyanDBConverter.StorageToMeasure(schema, dataPoint)));
        }
        return services;
    }

    @Override
    public List<String> getSpanNames(final String serviceName) throws IOException {
        final MetadataRegistry.Schema schema = MetadataRegistry.INSTANCE.findMetricMetadata(
            OTLPServiceSpanTraffic.INDEX_NAME, DownSampling.Minute);
        final Conditions where = Conditions.create();
        if (StringUtil.isNotEmpty(serviceName)) {
            where.eq(OTLPServiceSpanTraffic.SERVICE_NAME, serviceName);
        }
        where.limit(QUERY_MAX_SIZE);
        final MeasureQueryResponse resp = queryDebuggable(
            false, schema, SPAN_TRAFFIC_TAGS, Collections.emptySet(), null, where);
        final List<String> spanNames = new ArrayList<>();
        for (final DataPoint dataPoint : resp.getDataPoints()) {
            spanNames.add(dataPoint.getTagValue(OTLPServiceSpanTraffic.SPAN_NAME));
        }
        return spanNames;
    }

    @Override
    public List<String> getPeerServiceNames(final String serviceName) throws IOException {
        final MetadataRegistry.Schema schema = MetadataRegistry.INSTANCE.findMetricMetadata(
            OTLPServiceRelationTraffic.INDEX_NAME, DownSampling.Minute);
        final Conditions where = Conditions.create();
        if (StringUtil.isNotEmpty(serviceName)) {
            where.eq(OTLPServiceRelationTraffic.SERVICE_NAME, serviceName);
        }
        where.limit(QUERY_MAX_SIZE);
        final MeasureQueryResponse resp = queryDebuggable(
            false, schema, RELATION_TRAFFIC_TAGS, Collections.emptySet(), null, where);
        final List<String> peerServices = new ArrayList<>();
        for (final DataPoint dataPoint : resp.getDataPoints()) {
            peerServices.add(dataPoint.getTagValue(OTLPServiceRelationTraffic.PEER_SERVICE));
        }
        return peerServices;
    }

    @Override
    public List<SpanWrapper> queryTraceById(final String traceId, @Nullable final Duration duration) throws IOException {
        final boolean isColdStage = duration != null && duration.isColdStage();
        final Conditions where = Conditions.create()
                                           .eq(OTLPSpanRecord.TRACE_ID, traceId)
                                           .limit(QUERY_MAX_SIZE);
        final TraceQueryResponse resp = queryTraceDebuggable(
            isColdStage, OTLPSpanRecord.INDEX_NAME, getTimestampRange(duration), where);
        if (resp.getTraces().isEmpty()) {
            return new ArrayList<>();
        }
        if (resp.getTraces().size() > 1) {
            throw new IOException("More than one trace returned for traceId: " + traceId);
        }
        return unwrap(resp.getTraces().get(0).getSpansList());
    }

    @Override
    public List<List<SpanWrapper>> queryTraces(final OTLPTraceQueryCondition condition) throws IOException {
        final Duration duration = condition.getQueryDuration();
        // The search reads only the projected tags, so it asks for no span payload, data_binary. A server older
        // than API version 0.12 still returns it with every span; the compact read then saves only its decoding.
        final TraceQueryResponse resp = queryTraceDebuggable(
            duration != null && duration.isColdStage(), OTLPSpanRecord.INDEX_NAME, getTimestampRange(duration),
            buildConditions(condition, condition.getLimit()), COMPACT_TAGS, true);
        final List<List<SpanWrapper>> traces = new ArrayList<>(resp.getTraces().size());
        for (final var trace : resp.getTraces()) {
            traces.add(unwrapCompact(trace.getSpansList()));
        }
        return traces;
    }

    @Override
    public QueryStream<StoredTrace> streamTraces(final OTLPTraceQueryCondition condition,
                                                 final QueryStreamOptions options) throws IOException {
        if (!getClient().isServerCompatibleWith(BanyanDBAPIVersion.V0_12)) {
            throw new QueryStreamUnsupportedException(
                "a stream of OTLP traces needs BanyanDB API version 0.12 or later, use the TraceQL search");
        }
        final Duration duration = condition.getQueryDuration();
        final TimestampRange timestampRange = getTimestampRange(duration);
        if (timestampRange == null) {
            throw new IllegalArgumentException("a stream of OTLP traces needs a time range that starts after 1970-01-01");
        }
        final long limit = condition.getLimit();
        return new LimitedQueryStream<>(
            new BanyanDBTraceStream(
                getClient(),
                streamTrace(duration.isColdStage(), OTLPSpanRecord.INDEX_NAME, timestampRange,
                            buildConditions(condition, limit + 1), COMPACT_TAGS, true, options),
                new RetrievedTimeRange(timestampRange.getBegin(), timestampRange.getEnd())) {
                @Override
                List<SpanWrapper> parseSpans(final BanyandbTrace.Trace trace) throws IOException {
                    return unwrapCompact(trace.getSpansList());
                }
            },
            limit);
    }

    private static Conditions buildConditions(final OTLPTraceQueryCondition condition, final long limit) {
        final Conditions where = Conditions.create();
        if (StringUtil.isNotEmpty(condition.getTraceId())) {
            where.eq(OTLPSpanRecord.TRACE_ID, condition.getTraceId());
        }
        if (StringUtil.isNotEmpty(condition.getServiceName())) {
            where.eq(OTLPSpanRecord.SERVICE_NAME, condition.getServiceName());
        }
        if (StringUtil.isNotEmpty(condition.getServiceInstance())) {
            where.eq(OTLPSpanRecord.SERVICE_INSTANCE, condition.getServiceInstance());
        }
        if (StringUtil.isNotEmpty(condition.getScopeName())) {
            where.eq(OTLPSpanRecord.SCOPE_NAME, condition.getScopeName());
        }
        if (StringUtil.isNotEmpty(condition.getSpanName())) {
            where.eq(OTLPSpanRecord.NAME, condition.getSpanName());
        }
        if (StringUtil.isNotEmpty(condition.getPeerService())) {
            where.eq(OTLPSpanRecord.PEER_SERVICE, condition.getPeerService());
        }
        if (condition.getKind() != null) {
            where.eq(OTLPSpanRecord.KIND, condition.getKind().longValue());
        }
        if (condition.getStatusCode() != null) {
            where.eq(OTLPSpanRecord.STATUS_CODE, condition.getStatusCode().longValue());
        }
        if (condition.getMinDurationNanos() != null) {
            where.gte(OTLPSpanRecord.DURATION, condition.getMinDurationNanos());
        }
        if (condition.getMaxDurationNanos() != null) {
            where.lte(OTLPSpanRecord.DURATION, condition.getMaxDurationNanos());
        }
        if (CollectionUtils.isNotEmpty(condition.getTags())) {
            // Scoped keys must all be present (HAVING); an unscoped key is either of its two forms, an OR of two
            // HAVING groups, since the one-form-of-each semantics is exactly what TraceQL defines for `.key`.
            final List<String> scoped = new ArrayList<>(condition.getTags().size());
            for (final Tag tag : condition.getTags()) {
                final List<String> forms = OTLPSpanRecord.indexedTags(tag.getKey(), tag.getValue());
                if (forms.size() == 1) {
                    scoped.add(forms.get(0));
                } else {
                    final List<Conditions> either = new ArrayList<>(forms.size());
                    for (final String form : forms) {
                        either.add(Conditions.group().having(OTLPSpanRecord.TAGS, List.of(form)));
                    }
                    where.or(either);
                }
            }
            if (!scoped.isEmpty()) {
                where.having(OTLPSpanRecord.TAGS, scoped);
            }
        }
        if (condition.getQueryOrder() == QueryOrder.BY_DURATION) {
            where.orderByDesc(OTLPSpanRecord.DURATION);
        } else {
            where.orderByDesc(OTLPSpanRecord.START_TIME);
        }
        return where.limit(limit);
    }

    /**
     * Each span's {@link SpanWrapper} built from its {@link #COMPACT_TAGS}, as {@link OTLPSpanRecord#getSpanWrapper}
     * builds the payload, with the {@code span_compact} copy as the span. A span stored before the tag existed has
     * none: a server older than API version 0.12 returned its payload anyway, as {@code EXCLUDE_SPAN} is not sent to
     * it, so the whole span stands in, see {@link OTLPSpanRecord#getCompactSpanWrapper}; a newer server returned no
     * payload, and the span is empty.
     */
    private static List<SpanWrapper> unwrapCompact(final List<BanyandbTrace.Span> spans) throws IOException {
        final List<SpanWrapper> trace = new ArrayList<>(spans.size());
        for (final var span : spans) {
            final SpanWrapper.Builder wrapper = SpanWrapper.newBuilder().setSource(Source.OTLP);
            for (final BanyandbModel.Tag tag : span.getTagsList()) {
                switch (tag.getKey()) {
                    case OTLPSpanRecord.SPAN_COMPACT:
                        wrapper.setSpan(tag.getValue().getBinaryData())
                               .setCompact(!tag.getValue().getBinaryData().isEmpty());
                        break;
                    case OTLPSpanRecord.SERVICE_NAME:
                        wrapper.setService(tag.getValue().getStr().getValue());
                        break;
                    case OTLPSpanRecord.SERVICE_INSTANCE:
                        wrapper.setServiceInstance(tag.getValue().getStr().getValue());
                        break;
                    case OTLPSpanRecord.PEER_SERVICE:
                        wrapper.setPeerService(tag.getValue().getStr().getValue());
                        break;
                    default:
                        break;
                }
            }
            if (wrapper.getSpan().isEmpty() && !span.getSpan().isEmpty()) {
                wrapper.setSpan(SpanWrapper.parseFrom(span.getSpan()).getSpan());
            }
            trace.add(wrapper.build());
        }
        return trace;
    }

    private static List<SpanWrapper> unwrap(final List<BanyandbTrace.Span> spans) throws IOException {
        final List<SpanWrapper> trace = new ArrayList<>(spans.size());
        for (final var span : spans) {
            trace.add(SpanWrapper.parseFrom(span.getSpan()));
        }
        return trace;
    }
}
