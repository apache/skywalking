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

import com.google.common.base.Splitter;
import com.google.common.base.Strings;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.core.config.ConfigService;
import org.apache.skywalking.oap.server.core.otlp.OTLPSpanRecord;
import org.apache.skywalking.oap.server.library.module.ModuleConfig;
import org.apache.skywalking.oap.server.receiver.otel.otlp.OpenTelemetryTraceHandler;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The configuration of every OTLP handler. The name is historical; the trace and log handlers read it too.
 */
@Slf4j
public class OtelMetricReceiverConfig extends ModuleConfig {
    /**
     * The value of {@link #otlpTraceStorage} that stores OTLP spans natively in {@code otlp_span}.
     */
    public static final String OTLP_TRACE_STORAGE_OTLP = "otlp";
    /**
     * The value of {@link #otlpTraceStorage} that converts OTLP spans to Zipkin spans and hands them to the Zipkin
     * receiver, the behavior before native storage existed.
     */
    public static final String OTLP_TRACE_STORAGE_ZIPKIN = "zipkin";

    @Setter
    private String enabledHandlers;

    @Getter
    private String enabledOtelMetricsRules;

    /**
     * Where the {@code otlp-traces} handler stores spans, {@link #OTLP_TRACE_STORAGE_OTLP} (the default) or
     * {@link #OTLP_TRACE_STORAGE_ZIPKIN}.
     */
    @Getter
    @Setter
    private String otlpTraceStorage = OTLP_TRACE_STORAGE_OTLP;

    /**
     * Native mode only. Attribute keys offered by tag autocomplete, each with its TraceQL scope:
     * {@code resource.<key>} or {@code span.<key>}. Every attribute is indexed for equality search regardless of
     * this list.
     */
    @Setter
    private String otlpTraceSearchableTags;

    /**
     * Native mode only. Attribute keys, comma separated, each with its scope, {@code resource.<key>} or
     * {@code span.<key>}, that a stored span's compact copy keeps besides the {@link #otlpTraceSearchableTags} ones.
     * The TraceQL OTLP datasource's trace list shows every attribute the copy keeps, so the union of the two lists,
     * and its filtered tag lookups read the copy too.
     */
    @Setter
    private String otlpTracesListResultTags;

    /**
     * Native mode only. Head sampling by trace id, precision 1/10000.
     */
    @Getter
    @Setter
    private int otlpTraceSampleRate = 10000;

    /**
     * Native mode only. Spans per second accepted before dropping; 0 means no limit.
     */
    @Getter
    @Setter
    private int otlpTraceMaxSpansPerSecond = 0;

    /**
     * Resource attribute keys, comma separated, in order of preference: the first one a resource carries groups its
     * service, so {@code cart} with {@code service.namespace=shop} is the service {@code shop::cart} of the group
     * {@code shop} in the trace analysis, the stored spans and the logs, while the resource attributes stay as sent.
     * Empty, the default, groups nothing.
     */
    @Setter
    private String otlpServiceGroupKeys;

    public List<String> getOtlpServiceGroupKeys() {
        return Splitter.on(",").trimResults().omitEmptyStrings().splitToList(Strings.nullToEmpty(otlpServiceGroupKeys));
    }

    public List<String> getEnabledHandlers() {
        return Splitter.on(",").trimResults().omitEmptyStrings().splitToList(Strings.nullToEmpty(enabledHandlers));
    }

    /**
     * The tag keys indexed as searchable on OTLP logs, in place of core's {@code searchableLogsTags}, which the logs of
     * the SkyWalking native protocols keep. A key is a record attribute, a tag the receiver adds ({@code severity},
     * {@code level}) or a tag a LAL rule adds.
     */
    @Setter
    private String otlpLogSearchableTags;

    /**
     * Split as core's {@code searchableLogsTags} is, so a key both lists name is the same key in each.
     */
    public List<String> getOtlpLogSearchableTags() {
        return ConfigService.splitTagKeys(otlpLogSearchableTags);
    }

    public List<String> getOtlpTracesListResultTags() {
        return Splitter.on(",").trimResults().omitEmptyStrings().splitToList(Strings.nullToEmpty(otlpTracesListResultTags));
    }

    public List<String> getOtlpTraceSearchableTags() {
        return Splitter.on(",").trimResults().omitEmptyStrings().splitToList(Strings.nullToEmpty(otlpTraceSearchableTags));
    }

    /**
     * The scoped keys the {@code span_compact} copy keeps: {@link #otlpTracesListResultTags} for the trace list, plus
     * {@link #otlpTraceSearchableTags}, so a filtered tag lookup, which reads the copy, offers every key the
     * unfiltered one offers from autocomplete. The trace list therefore shows the searchable keys too. Always
     * {@code resource.service.layer} as well, which the receiver writes into every stored resource, so a filtered
     * lookup of the layer finds it.
     */
    public Set<String> getOtlpSpanCompactTagKeys() {
        final Set<String> keys = new HashSet<>(getOtlpTracesListResultTags());
        keys.addAll(getOtlpTraceSearchableTags());
        keys.add(OTLPSpanRecord.RESOURCE_TAG_PREFIX + OpenTelemetryTraceHandler.SERVICE_LAYER_KEY);
        return keys;
    }

    /**
     * The {@link #otlpTracesListResultTags} entries that name no scope; they would keep no attribute in the compact
     * copy, so the boot refuses them.
     */
    public List<String> getUnscopedOtlpTracesListResultTags() {
        return unscoped(getOtlpTracesListResultTags());
    }

    /**
     * The {@link #otlpTraceSearchableTags} entries that name no scope; they would match no attribute, so the boot
     * refuses them instead of silently leaving their dropdown empty.
     */
    public List<String> getUnscopedOtlpTraceSearchableTags() {
        return unscoped(getOtlpTraceSearchableTags());
    }

    private static List<String> unscoped(final List<String> keys) {
        return keys.stream()
                   .filter(key -> !isScoped(key, OTLPSpanRecord.RESOURCE_TAG_PREFIX)
                       && !isScoped(key, OTLPSpanRecord.SPAN_TAG_PREFIX))
                   .collect(Collectors.toList());
    }

    private static boolean isScoped(final String key, final String scopePrefix) {
        return key.startsWith(scopePrefix) && key.length() > scopePrefix.length();
    }

    public boolean isOtlpTraceStorageNative() {
        return OTLP_TRACE_STORAGE_OTLP.equalsIgnoreCase(Strings.nullToEmpty(otlpTraceStorage).trim());
    }

    /**
     * Whether {@link #otlpTraceStorage} names one of the two modes; anything else is a typo that must fail the boot
     * rather than silently select the Zipkin path.
     */
    public boolean isOtlpTraceStorageValid() {
        final String storage = Strings.nullToEmpty(otlpTraceStorage).trim();
        return OTLP_TRACE_STORAGE_OTLP.equalsIgnoreCase(storage) || OTLP_TRACE_STORAGE_ZIPKIN.equalsIgnoreCase(storage);
    }
}
