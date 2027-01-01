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

package org.apache.skywalking.oap.server.receiver.otel.otlp;

import com.google.common.base.Strings;
import io.grpc.stub.StreamObserver;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceRequest;
import io.opentelemetry.proto.collector.logs.v1.ExportLogsServiceResponse;
import io.opentelemetry.proto.collector.logs.v1.LogsServiceGrpc;
import io.opentelemetry.proto.common.v1.KeyValue;
import com.google.protobuf.ByteString;
import io.opentelemetry.proto.logs.v1.LogRecord;
import io.opentelemetry.proto.logs.v1.SeverityNumber;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import lombok.Getter;
import org.apache.skywalking.apm.network.common.v3.KeyStringValuePair;
import org.apache.skywalking.apm.network.logging.v3.LogData;
import org.apache.skywalking.apm.network.logging.v3.LogDataBody;
import org.apache.skywalking.apm.network.logging.v3.LogTags;
import org.apache.skywalking.apm.network.logging.v3.TextLog;
import org.apache.skywalking.apm.network.logging.v3.TraceContext;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.TagType;
import org.apache.skywalking.oap.server.core.source.LogMetadata;
import org.apache.skywalking.oap.server.core.source.LogMetadataUtils;
import org.apache.skywalking.oap.log.analyzer.v2.module.LogAnalyzerModule;
import org.apache.skywalking.oap.log.analyzer.v2.provider.log.ILogAnalyzerService;
import com.linecorp.armeria.common.HttpMethod;
import java.util.Collections;
import org.apache.skywalking.oap.server.core.server.GRPCHandlerRegister;
import org.apache.skywalking.oap.server.core.server.HTTPHandlerRegister;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleStartException;
import org.apache.skywalking.oap.server.receiver.otel.Handler;
import org.apache.skywalking.oap.server.receiver.otel.OtelMetricReceiverConfig;
import org.apache.skywalking.oap.server.receiver.sharing.server.SharingServerModule;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.HistogramMetrics;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.api.MetricsTag;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static java.util.stream.Collectors.toMap;

@Slf4j
@RequiredArgsConstructor
public class OpenTelemetryLogHandler
    extends LogsServiceGrpc.LogsServiceImplBase
    implements Handler {
    public static final String TYPE = "otlp-logs";

    /**
     * The tags a record's severity number is written under: {@code severity} as its enum name, {@code level} as the
     * name of its range. A record attribute of either name is kept instead.
     */
    private static final String SEVERITY_TAG = "severity";
    private static final String LEVEL_TAG = "level";

    private ModuleManager manager;

    private ILogAnalyzerService logAnalyzerService;

    /**
     * {@code receiver-otel.otlpServiceGroupKeys}, split once; empty groups nothing.
     */
    private List<String> serviceGroupKeys = Collections.emptyList();

    /**
     * Whether this OAP stores OTLP spans as Zipkin spans ({@code otlpTraceStorage: zipkin}), which shortens a
     * trace ID whose upper 64 bits are zero; a log's trace ID has to be written the way its trace is.
     */
    private boolean zipkinTraceIds;

    /**
     * {@code receiver-otel.otlpLogSearchableTags}: the tag keys indexed as searchable on these logs; null when the
     * list is empty, so the logs keep core's {@code searchableLogsTags}.
     */
    private Set<String> searchableTagKeys;

    @Getter(lazy = true)
    private final MetricsCreator metricsCreator = manager.find(TelemetryModule.NAME).provider().getService(MetricsCreator.class);

    @Getter(lazy = true)
    private final HistogramMetrics processHistogram = getMetricsCreator().createHistogramMetric(
        "otel_logs_latency",
        "The latency to process the logs request",
        MetricsTag.EMPTY_KEY,
        MetricsTag.EMPTY_VALUE
    );

    @Override
    public void init(ModuleManager manager, OtelMetricReceiverConfig config) {
        this.manager = manager;
        this.serviceGroupKeys = config.getOtlpServiceGroupKeys();
        this.zipkinTraceIds = !config.isOtlpTraceStorageNative();
        final List<String> keys = config.getOtlpLogSearchableTags();
        this.searchableTagKeys = keys.isEmpty() ? null : Set.copyOf(keys);
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void active() throws ModuleStartException {
        GRPCHandlerRegister grpcHandlerRegister = manager.find(SharingServerModule.NAME)
                                                         .provider()
                                                         .getService(GRPCHandlerRegister.class);
        grpcHandlerRegister.addHandler(this);

        HTTPHandlerRegister httpHandlerRegister = manager.find(SharingServerModule.NAME)
                                                         .provider()
                                                         .getService(HTTPHandlerRegister.class);
        httpHandlerRegister.addHandler(
            new OpenTelemetryLogHTTPHandler(this),
            Collections.singletonList(HttpMethod.POST));
    }

    @Override
    public void export(ExportLogsServiceRequest request, StreamObserver<ExportLogsServiceResponse> responseObserver) {
        processExport(request);
        responseObserver.onNext(ExportLogsServiceResponse.getDefaultInstance());
        responseObserver.onCompleted();
    }

    /**
     * Process an OTLP log export request. Shared by both gRPC and HTTP handlers.
     */
    void processExport(ExportLogsServiceRequest request) {
        request.getResourceLogsList().forEach(resourceLogs -> {
            final var resource = resourceLogs.getResource();
            final var attributes = resource
                .getAttributesList().stream()
                .map(it -> Map.entry(it.getKey(), buildTagValue(it)))
                // A repeated key keeps its last value, as a record's attributes do; toMap would throw and lose every
                // log of the request.
                .collect(toMap(Map.Entry::getKey, Map.Entry::getValue, (first, last) -> last));
            // Filed under the grouped name, so the logs belong to the service the trace analysis names.
            final var service = OTLPServiceGroup.apply(attributes.get("service.name"), attributes, serviceGroupKeys);
            if (Strings.isNullOrEmpty(service)) {
                log.warn("No service name found in resource attributes, discarding the log");
                return;
            }
            final var layer = attributes.getOrDefault("service.layer", "");
            // service.instance.id is the OTel standard resource attribute for instance identity
            // https://opentelemetry.io/docs/specs/semconv/resource/#service
            // Fall back to service.instance for backward compatibility
            final var instanceId = attributes.getOrDefault("service.instance.id", "");
            final var serviceInstance = instanceId.isEmpty()
                ? attributes.getOrDefault("service.instance", "")
                : instanceId;

            resourceLogs
                .getScopeLogsList()
                .stream()
                .flatMap(it -> it.getLogRecordsList().stream())
                .forEach(logRecord -> {
                    try (final var timer = getProcessHistogram().createTimer()) {
                        doAnalysisQuietly(service, layer, serviceInstance, attributes, logRecord);
                    }
                });
        });
    }

    private void doAnalysisQuietly(String service, String layer, String serviceInstance,
                                   Map<String, String> resourceAttributes, LogRecord logRecord) {
        try {
            final LogData.Builder builder = LogData
                .newBuilder()
                .setService(service)
                .setServiceInstance(serviceInstance)
                .setTimestamp(logRecord.getTimeUnixNano() / 1_000_000)
                .setTags(buildTags(logRecord))
                .setBody(buildBody(logRecord))
                .setLayer(layer);
            final String traceId = traceIdOf(logRecord.getTraceId());
            if (!traceId.isEmpty()) {
                builder.setTraceContext(TraceContext.newBuilder().setTraceId(traceId));
            }
            final LogMetadata metadata = LogMetadataUtils.fromLogData(builder, resourceAttributes);
            metadata.setSearchableTagKeys(searchableTagKeys);
            metadata.setTagType(TagType.OTLP_LOG);
            final String spanId = idOf(logRecord.getSpanId());
            if (!spanId.isEmpty()) {
                // A new context: the one a log without a trace id gets is a shared constant.
                metadata.setTraceContext(LogMetadata.TraceContext.builder()
                                                                 .traceId(traceId)
                                                                 .otlpSpanId(spanId)
                                                                 .build());
            }
            logAnalyzerService().doAnalysis(metadata, builder);
        } catch (Exception e) {
            log.error("Failed to analyze logs", e);
        }
    }

    /**
     * The hex form of an OTLP trace or span id, or empty when the record carries none — the
     * protocol marks an absent id as empty or all-zero bytes.
     */
    static String idOf(final ByteString id) {
        for (int i = 0; i < id.size(); i++) {
            if (id.byteAt(i) != 0) {
                return OTLPValues.hexId(id);
            }
        }
        return "";
    }

    /**
     * The trace ID as the store of this OAP's OTLP traces writes it: Zipkin keeps only the lower 64 bits of an ID
     * whose upper 64 are zero.
     */
    private String traceIdOf(final ByteString id) {
        final String hex = idOf(id);
        return zipkinTraceIds && hex.length() == 32 && hex.startsWith("0000000000000000") ? hex.substring(16) : hex;
    }

    private static LogDataBody buildBody(LogRecord logRecord) {
        return LogDataBody.newBuilder().setText(
            TextLog.newBuilder().setText(
                OTLPValues.renderBody(logRecord.getBody())
            ).build()
        ).build();
    }

    private LogTags buildTags(LogRecord logRecord) {
        // OTLP requires attribute keys to be unique, but a sender may repeat one; the last value is kept instead of
        // the record being lost to toMap's duplicate-key exception.
        final Map<String, String> tags = logRecord.getAttributesList()
                                                  .stream()
                                                  .collect(toMap(KeyValue::getKey, this::buildTagValue,
                                                                 (first, last) -> last));
        final SeverityNumber severity = logRecord.getSeverityNumber();
        if (severity != SeverityNumber.SEVERITY_NUMBER_UNSPECIFIED && severity != SeverityNumber.UNRECOGNIZED) {
            tags.putIfAbsent(SEVERITY_TAG, severity.name());
            final String level = levelOf(severity);
            if (level != null) {
                tags.putIfAbsent(LEVEL_TAG, level);
            }
        }
        return LogTags.newBuilder().addAllData(
            tags.entrySet()
                .stream()
                .map(it -> KeyStringValuePair
                    .newBuilder()
                    .setKey(it.getKey())
                    .setValue(it.getValue())
                    .build())
                .collect(Collectors.toList())
        ).build();
    }

    /**
     * The name of the range a severity number falls in, or null for one outside the six ranges: unset, unrecognized,
     * or a number a later protocol version adds, which keeps its {@code severity} tag but gets no level.
     */
    static String levelOf(final SeverityNumber severity) {
        switch (severity) {
            case SEVERITY_NUMBER_TRACE:
            case SEVERITY_NUMBER_TRACE2:
            case SEVERITY_NUMBER_TRACE3:
            case SEVERITY_NUMBER_TRACE4:
                return "TRACE";
            case SEVERITY_NUMBER_DEBUG:
            case SEVERITY_NUMBER_DEBUG2:
            case SEVERITY_NUMBER_DEBUG3:
            case SEVERITY_NUMBER_DEBUG4:
                return "DEBUG";
            case SEVERITY_NUMBER_INFO:
            case SEVERITY_NUMBER_INFO2:
            case SEVERITY_NUMBER_INFO3:
            case SEVERITY_NUMBER_INFO4:
                return "INFO";
            case SEVERITY_NUMBER_WARN:
            case SEVERITY_NUMBER_WARN2:
            case SEVERITY_NUMBER_WARN3:
            case SEVERITY_NUMBER_WARN4:
                return "WARN";
            case SEVERITY_NUMBER_ERROR:
            case SEVERITY_NUMBER_ERROR2:
            case SEVERITY_NUMBER_ERROR3:
            case SEVERITY_NUMBER_ERROR4:
                return "ERROR";
            case SEVERITY_NUMBER_FATAL:
            case SEVERITY_NUMBER_FATAL2:
            case SEVERITY_NUMBER_FATAL3:
            case SEVERITY_NUMBER_FATAL4:
                return "FATAL";
            default:
                return null;
        }
    }

    private String buildTagValue(KeyValue it) {
        final var value = it.getValue();
        return value.hasStringValue() ? value.getStringValue() :
            value.hasIntValue() ? String.valueOf(value.getIntValue()) :
                value.hasDoubleValue() ? String.valueOf(value.getDoubleValue()) :
                    value.hasBoolValue() ? String.valueOf(value.getBoolValue()) :
                        value.hasArrayValue() ? value.getArrayValue().toString() :
                            "";
    }

    private ILogAnalyzerService logAnalyzerService() {
        if (logAnalyzerService == null) {
            logAnalyzerService =
                manager.find(LogAnalyzerModule.NAME)
                       .provider()
                       .getService(ILogAnalyzerService.class);
        }
        return logAnalyzerService;
    }
}
