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

package org.apache.skywalking.oap.server.receiver.zipkin.trace;

import com.google.common.util.concurrent.RateLimiter;
import com.google.gson.JsonObject;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.Const;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.Tag;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.TagType;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.trace.SpanListenerManager;
import org.apache.skywalking.oap.server.core.trace.SpanListenerResult;
import org.apache.skywalking.oap.server.core.trace.TraceInLatency;
import org.apache.skywalking.oap.server.core.trace.TraceSpansDropped;
import org.apache.skywalking.oap.server.core.source.SourceReceiver;
import org.apache.skywalking.oap.server.core.source.TagAutocomplete;
import org.apache.skywalking.oap.server.core.zipkin.ZipkinSpanRecord;
import org.apache.skywalking.oap.server.core.zipkin.source.ZipkinService;
import org.apache.skywalking.oap.server.core.zipkin.source.ZipkinServiceRelation;
import org.apache.skywalking.oap.server.core.zipkin.source.ZipkinServiceSpan;
import org.apache.skywalking.oap.server.core.zipkin.source.ZipkinSpan;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.util.CollectionUtils;
import org.apache.skywalking.oap.server.library.util.StringUtil;
import org.apache.skywalking.oap.server.receiver.zipkin.SpanForwardService;
import org.apache.skywalking.oap.server.receiver.zipkin.ZipkinReceiverConfig;
import org.apache.skywalking.oap.server.telemetry.api.HistogramMetrics;
import zipkin2.Annotation;
import zipkin2.Span;
import zipkin2.internal.HexCodec;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

@Slf4j
public class SpanForward implements SpanForwardService {

    private final ZipkinReceiverConfig config;
    private final ModuleManager moduleManager;
    private final List<String> searchTagKeys;
    private final long samplerBoundary;
    private NamingControl namingControl;
    private SourceReceiver receiver;
    private RateLimiter rateLimiter;
    private SpanListenerManager spanListenerManager;

    public SpanForward(final ZipkinReceiverConfig config, final ModuleManager manager) {
        this.config = config;
        this.moduleManager = manager;
        this.searchTagKeys = Arrays.asList(config.getSearchableTracesTags().split(Const.COMMA));
        float sampleRate = (float) config.getSampleRate() / 10000;
        samplerBoundary = (long) (Long.MAX_VALUE * sampleRate);
        if (config.getMaxSpansPerSecond() > 0) {
            this.rateLimiter = RateLimiter.create(config.getMaxSpansPerSecond());
        }
    }

    @Override
    public void send(final List<Span> spanList, final HistogramMetrics spanLatency,
                     final TraceSpansDropped droppedSpans) {
        if (CollectionUtils.isEmpty(spanList)) {
            return;
        }
        final var sampledTraces = getSampledTraces(spanList, droppedSpans);
        for (final Span span : sampledTraces) {
            final long startNanos = System.nanoTime();
            // One span's failure costs that span only, and is counted.
            try {
                ZipkinSpan zipkinSpan = new ZipkinSpan();
                String serviceName = span.localServiceName();
                if (StringUtil.isEmpty(serviceName)) {
                    serviceName = "Unknown";
                }
                zipkinSpan.setSpanId(span.id());
                zipkinSpan.setTraceId(span.traceId());
                zipkinSpan.setSpanId(span.id());
                zipkinSpan.setParentId(span.parentId());
                zipkinSpan.setName(getNamingControl().formatEndpointName(serviceName, span.name()));
                zipkinSpan.setDuration(span.duration() == null ? 0 : span.duration());
                if (span.kind() != null) {
                    zipkinSpan.setKind(span.kind().name());
                }
                zipkinSpan.setLocalEndpointServiceName(getNamingControl().formatServiceName(serviceName));
                if (span.localEndpoint() != null) {
                    zipkinSpan.setLocalEndpointIPV4(span.localEndpoint().ipv4());
                    zipkinSpan.setLocalEndpointIPV6(span.localEndpoint().ipv6());
                    Integer localPort = span.localEndpoint().port();
                    if (localPort != null) {
                        zipkinSpan.setLocalEndpointPort(localPort);
                    }
                }
                if (span.remoteEndpoint() != null) {
                    zipkinSpan.setRemoteEndpointServiceName(getNamingControl().formatServiceName(span.remoteServiceName()));
                    zipkinSpan.setRemoteEndpointIPV4(span.remoteEndpoint().ipv4());
                    zipkinSpan.setRemoteEndpointIPV6(span.remoteEndpoint().ipv6());
                    Integer remotePort = span.remoteEndpoint().port();
                    if (remotePort != null) {
                        zipkinSpan.setRemoteEndpointPort(remotePort);
                    }
                }
                zipkinSpan.setTimestamp(span.timestampAsLong());
                zipkinSpan.setDebug(span.debug());
                zipkinSpan.setShared(span.shared());

                long timestampMillis = span.timestampAsLong() / 1000;
                zipkinSpan.setTimestampMillis(timestampMillis);
                long timeBucket = TimeBucket.getRecordTimeBucket(timestampMillis);
                zipkinSpan.setTimeBucket(timeBucket);

                long minuteTimeBucket = TimeBucket.getMinuteTimeBucket(timestampMillis);

                if (!span.tags().isEmpty() || !span.annotations().isEmpty()) {
                    List<String> query = zipkinSpan.getQuery();
                    JsonObject annotationsJson = new JsonObject();
                    JsonObject tagsJson = new JsonObject();
                    for (Annotation annotation : span.annotations()) {
                        annotationsJson.addProperty(Long.toString(annotation.timestamp()), annotation.value());
                        if (annotation.value().length() > ZipkinSpanRecord.QUERY_LENGTH) {
                            if (log.isDebugEnabled()) {
                                log.debug("Span annotation : {}  length > : {}, dropped", annotation.value(), ZipkinSpanRecord.QUERY_LENGTH);
                            }
                            continue;
                        }
                        query.add(annotation.value());
                    }
                    zipkinSpan.setAnnotations(annotationsJson);
                    for (Map.Entry<String, String> tag : span.tags().entrySet()) {
                        String tagString = tag.getKey() + "=" + tag.getValue();
                        tagsJson.addProperty(tag.getKey(), tag.getValue());
                        // The key alone answers a search for the tag, such as Zipkin's `error`, so a long value must not
                        // drop it.
                        if (tag.getKey().length() <= Tag.TAG_LENGTH) {
                            query.add(tag.getKey());
                        }
                        if (tag.getValue().length() > Tag.TAG_LENGTH || tagString.length() > Tag.TAG_LENGTH) {
                            if (log.isDebugEnabled()) {
                                log.debug("Span tag : {} length > : {}, dropped", tagString, Tag.TAG_LENGTH);
                            }
                            continue;
                        }
                        query.add(tagString);

                        if (searchTagKeys.contains(tag.getKey())) {
                            addAutocompleteTags(minuteTimeBucket, tag.getKey(), tag.getValue());
                        }
                    }
                    zipkinSpan.setTags(tagsJson);
                }

                // Phase 2: notify span listeners with the Zipkin span
                final SpanListenerResult listenerResult = getSpanListenerManager()
                    .notifyZipkinPhase(zipkinSpan);

                // Merge additional tags from listeners into span tags
                if (!listenerResult.getAdditionalTags().isEmpty()) {
                    JsonObject tags = zipkinSpan.getTags();
                    if (tags == null) {
                        tags = new JsonObject();
                    }
                    for (final Map.Entry<String, String> entry : listenerResult.getAdditionalTags().entrySet()) {
                        tags.addProperty(entry.getKey(), entry.getValue());
                    }
                    zipkinSpan.setTags(tags);
                }

                getReceiver().receive(zipkinSpan);

                toService(zipkinSpan, minuteTimeBucket);
                toServiceSpan(zipkinSpan, minuteTimeBucket);
                if (!StringUtil.isEmpty(zipkinSpan.getRemoteEndpointServiceName())) {
                    toServiceRelation(zipkinSpan, minuteTimeBucket);
                }
            } catch (Exception e) {
                log.warn("Processing Zipkin span {} failed, dropping it: {}", span.id(), e.getMessage());
                droppedSpans.count(TraceSpansDropped.Reason.PROCESS_FAILED, 1);
            } finally {
                TraceInLatency.observeSpans(spanLatency, startNanos, 1);
            }
        }
    }

    private void addAutocompleteTags(final long minuteTimeBucket, final String key, final String value) {
        TagAutocomplete tagAutocomplete = new TagAutocomplete();
        tagAutocomplete.setTagKey(key);
        tagAutocomplete.setTagValue(value);
        tagAutocomplete.setTagType(TagType.ZIPKIN);
        tagAutocomplete.setTimeBucket(minuteTimeBucket);
        getReceiver().receive(tagAutocomplete);
    }

    private void toService(ZipkinSpan zipkinSpan, final long minuteTimeBucket) {
        ZipkinService service = new ZipkinService();
        service.setServiceName(zipkinSpan.getLocalEndpointServiceName());
        service.setTimeBucket(minuteTimeBucket);
        getReceiver().receive(service);
    }

    private void toServiceSpan(ZipkinSpan zipkinSpan, final long minuteTimeBucket) {
        ZipkinServiceSpan serviceSpan = new ZipkinServiceSpan();
        serviceSpan.setServiceName(zipkinSpan.getLocalEndpointServiceName());
        serviceSpan.setSpanName(zipkinSpan.getName());
        serviceSpan.setTimeBucket(minuteTimeBucket);
        getReceiver().receive(serviceSpan);
    }

    private void toServiceRelation(ZipkinSpan zipkinSpan, final long minuteTimeBucket) {
        ZipkinServiceRelation relation = new ZipkinServiceRelation();
        relation.setServiceName(zipkinSpan.getLocalEndpointServiceName());
        relation.setRemoteServiceName(zipkinSpan.getRemoteEndpointServiceName());
        relation.setTimeBucket(minuteTimeBucket);
        getReceiver().receive(relation);
    }

    private List<Span> getSampledTraces(final List<Span> input, final TraceSpansDropped droppedSpans) {
        // 100% sampleRate and no rateLimiter, return all spans
        if (config.getSampleRate() == 10000 && rateLimiter == null) {
            return input;
        }
        List<Span> sampledTraces = new ArrayList<>(input.size());
        for (Span span : input) {
            if (Boolean.TRUE.equals(span.debug())) {
                sampledTraces.add(span);
                continue;
            }

            // Apply maximum spans per minute sampling first
            if (rateLimiter != null && !rateLimiter.tryAcquire()) {
                log.debug("Span dropped due to maximum spans per minute limit: {}", span.id());
                droppedSpans.count(TraceSpansDropped.Reason.RATE_LIMITED, 1);
                continue;
            }

            // Apply percentage-based sampling
            if (config.getSampleRate() == 10000) {
                // 100% sample rate - include all spans that passed the maximum spans check
                sampledTraces.add(span);
            } else {
                long traceId = HexCodec.lowerHexToUnsignedLong(span.traceId());
                traceId = traceId == Long.MIN_VALUE ? Long.MAX_VALUE : Math.abs(traceId);
                if (traceId <= samplerBoundary) {
                    sampledTraces.add(span);
                } else {
                    droppedSpans.count(TraceSpansDropped.Reason.SAMPLED, 1);
                }
            }
        }
        return sampledTraces;
    }

    private NamingControl getNamingControl() {
        if (namingControl == null) {
            namingControl = moduleManager.find(CoreModule.NAME).provider().getService(NamingControl.class);
        }
        return namingControl;
    }

    private SourceReceiver getReceiver() {
        if (receiver == null) {
            receiver = moduleManager.find(CoreModule.NAME).provider().getService(SourceReceiver.class);
        }
        return receiver;
    }

    private SpanListenerManager getSpanListenerManager() {
        if (spanListenerManager == null) {
            spanListenerManager = moduleManager.find(CoreModule.NAME).provider().getService(SpanListenerManager.class);
        }
        return spanListenerManager;
    }
}
