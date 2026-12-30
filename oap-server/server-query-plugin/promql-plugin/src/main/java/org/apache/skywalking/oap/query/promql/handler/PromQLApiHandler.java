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

package org.apache.skywalking.oap.query.promql.handler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.linecorp.armeria.common.HttpData;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.common.ResponseHeaders;
import com.linecorp.armeria.server.annotation.Blocking;
import com.linecorp.armeria.server.annotation.Get;
import com.linecorp.armeria.server.annotation.Param;
import com.linecorp.armeria.server.annotation.Path;
import com.linecorp.armeria.server.annotation.Post;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoField;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.tree.ParseTree;
import org.apache.skywalking.oap.query.graphql.resolver.MetadataQueryV2;
import org.apache.skywalking.oap.query.promql.PromQLConfig;
import org.apache.skywalking.oap.query.promql.entity.ErrorType;
import org.apache.skywalking.oap.query.promql.entity.LabelName;
import org.apache.skywalking.oap.query.promql.entity.LabelValuePair;
import org.apache.skywalking.oap.query.promql.entity.MetricInstantData;
import org.apache.skywalking.oap.query.promql.entity.MetricMetadata;
import org.apache.skywalking.oap.query.promql.entity.MetricRangeData;
import org.apache.skywalking.oap.query.promql.entity.TimeValuePair;
import org.apache.skywalking.oap.query.promql.entity.response.BuildInfoRsp;
import org.apache.skywalking.oap.query.promql.entity.response.ExprQueryRsp;
import org.apache.skywalking.oap.query.promql.entity.MetricInfo;
import org.apache.skywalking.oap.query.promql.entity.response.LabelValuesQueryRsp;
import org.apache.skywalking.oap.query.promql.entity.response.LabelsQueryRsp;
import org.apache.skywalking.oap.query.promql.entity.ResultStatus;
import org.apache.skywalking.oap.query.promql.entity.response.MetricRspData;
import org.apache.skywalking.oap.query.promql.entity.response.MetadataQueryRsp;
import org.apache.skywalking.oap.query.promql.entity.response.MetricType;
import org.apache.skywalking.oap.query.promql.entity.response.QueryFormatRsp;
import org.apache.skywalking.oap.query.promql.entity.response.QueryResponse;
import org.apache.skywalking.oap.query.promql.entity.response.ResultType;
import org.apache.skywalking.oap.query.promql.entity.response.ScalarRspData;
import org.apache.skywalking.oap.query.promql.entity.response.SeriesQueryRsp;
import org.apache.skywalking.oap.query.promql.rt.PromOpUtils;
import org.apache.skywalking.oap.query.promql.rt.PromQLMatchVisitor;
import org.apache.skywalking.oap.query.promql.rt.exception.IllegalExpressionException;
import org.apache.skywalking.oap.query.promql.rt.exception.ParseErrorListener;
import org.apache.skywalking.oap.query.promql.rt.result.MatcherSetResult;
import org.apache.skywalking.oap.query.promql.rt.result.MetricsRangeResult;
import org.apache.skywalking.oap.query.promql.rt.PromQLExprQueryVisitor;
import org.apache.skywalking.oap.query.promql.rt.result.ParseResult;
import org.apache.skywalking.oap.query.promql.rt.result.ScalarResult;
import org.apache.skywalking.oap.query.zipkin.ZipkinQueryService;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.analysis.Layer;
import org.apache.skywalking.oap.server.core.analysis.manual.endpoint.EndpointTraffic;
import org.apache.skywalking.oap.server.core.analysis.manual.instance.InstanceTraffic;
import org.apache.skywalking.oap.server.core.analysis.manual.service.ServiceTraffic;
import org.apache.skywalking.oap.server.core.analysis.metrics.DataLabel;
import org.apache.skywalking.oap.server.core.query.AggregationQueryService;
import org.apache.skywalking.oap.server.core.query.DurationUtils;
import org.apache.skywalking.oap.server.core.query.MetricDefinition;
import org.apache.skywalking.oap.server.core.query.MetricsMetadataQueryService;
import org.apache.skywalking.oap.server.core.query.MetricsQueryService;
import org.apache.skywalking.oap.server.core.query.RecordQueryService;
import org.apache.skywalking.oap.server.core.query.RegexUtils;
import org.apache.skywalking.oap.server.core.query.enumeration.Scope;
import org.apache.skywalking.oap.server.core.query.enumeration.Step;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.type.Endpoint;
import org.apache.skywalking.oap.server.core.query.type.KeyValue;
import org.apache.skywalking.oap.server.core.query.type.MetricsValues;
import org.apache.skywalking.oap.server.core.query.type.Service;
import org.apache.skywalking.oap.server.core.query.type.ServiceInstance;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.ValueColumnMetadata;
import org.apache.skywalking.oap.server.core.zipkin.ZipkinServiceRelationTraffic;
import org.apache.skywalking.oap.server.core.zipkin.ZipkinServiceSpanTraffic;
import org.apache.skywalking.oap.server.core.zipkin.ZipkinServiceTraffic;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.util.StringUtil;
import org.apache.skywalking.promql.rt.grammar.PromQLLexer;
import org.apache.skywalking.promql.rt.grammar.PromQLParser;
import org.joda.time.DateTime;

import static org.apache.skywalking.oap.query.promql.rt.PromOpUtils.formatDoubleValue;

@Blocking
public class PromQLApiHandler {
    private static final int DEFAULT_LIMIT = 100;

    private final MetadataQueryV2 metadataQuery;
    private final ModuleManager moduleManager;
    private final PromQLConfig config;
    private final ZipkinQueryService zipkinQueryService;
    private MetricsMetadataQueryService metricsMetadataQueryService;
    private MetricsQueryService metricsQueryService;
    private AggregationQueryService aggregationQueryService;
    private RecordQueryService recordQueryService;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    public static final DateTimeFormatter RFC3339_FORMATTER = new DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .append(DateTimeFormatter.ISO_LOCAL_DATE)
        .appendLiteral('T')
        .append(DateTimeFormatter.ISO_LOCAL_TIME)
        .optionalStart()
        .appendOffset("+HH:MM", "Z")  // Time zone offset, support Z
        .optionalEnd()
        .optionalStart()
        .appendOffset("+HHMM", "Z")   // support +0800 format
        .optionalEnd()
        .parseDefaulting(ChronoField.OFFSET_SECONDS, 0)  // default UTC
        .toFormatter();

    public PromQLApiHandler(ModuleManager moduleManager, PromQLConfig config) {
        this.metadataQuery = new MetadataQueryV2(moduleManager);
        this.moduleManager = moduleManager;
        this.zipkinQueryService = new ZipkinQueryService(moduleManager);
        this.config = config;
    }

    private MetricsMetadataQueryService getMetricsMetadataQueryService() {
        if (metricsMetadataQueryService == null) {
            this.metricsMetadataQueryService = moduleManager.find(CoreModule.NAME)
                                                           .provider()
                                                           .getService(MetricsMetadataQueryService.class);
        }
        return metricsMetadataQueryService;
    }

    private MetricsQueryService getMetricsQueryService() {
        if (metricsQueryService == null) {
            this.metricsQueryService = moduleManager.find(CoreModule.NAME)
                                                    .provider()
                                                    .getService(MetricsQueryService.class);
        }
        return metricsQueryService;
    }

    private AggregationQueryService getAggregationQueryService() {
        if (aggregationQueryService == null) {
            this.aggregationQueryService = moduleManager.find(CoreModule.NAME)
                                                        .provider()
                                                        .getService(AggregationQueryService.class);
        }
        return aggregationQueryService;
    }

    private RecordQueryService getRecordQueryService() {
        if (recordQueryService == null) {
            this.recordQueryService = moduleManager.find(CoreModule.NAME)
                                                   .provider()
                                                   .getService(RecordQueryService.class);
        }
        return recordQueryService;
    }

    @Get
    @Path("/api/v1/metadata")
    public HttpResponse metadata(
        @Param("limit") Optional<String> limit,
        @Param("metric") Optional<String> metric) throws JsonProcessingException {
        MetadataQueryRsp response = new MetadataQueryRsp();
        try {
            int inputLimit = parseLimit(limit, Integer.MAX_VALUE);
            String regex = metric.orElse("");
            List<MetricDefinition> definitionList = getMetricsMetadataQueryService().listMetrics(regex);
            int maxNum = Math.min(inputLimit, definitionList.size());
            for (int i = 0; i < maxNum; i++) {
                List<MetricMetadata> metadataList = new ArrayList<>();
                MetricMetadata metadata = new MetricMetadata(MetricType.GAUGE, "", "");
                metadataList.add(metadata);
                response.getData().put(definitionList.get(i).getName(), metadataList);
            }
            response.setStatus(ResultStatus.SUCCESS);
        } catch (IllegalArgumentException e) {
            setBadDataError(response, e);
        }
        return jsonResponse(response);
    }

    /**
     * If match[] is not present, return general labels.
     * If end time is not present, use current time as default end time.
     * The start param will be ignored, reserve this param to keep consistent with API protocol.
     * Always query with day step.
     */
    @Get
    @Post
    @Path("/api/v1/labels")
    public HttpResponse labels(
        @Param("match[]") Optional<String> match,
        @Param("start") Optional<String> start,
        @Param("end") Optional<String> end,
        @Param("limit") Optional<String> limit) throws IOException {
        LabelsQueryRsp response = new LabelsQueryRsp();
        try {
            long endTS = System.currentTimeMillis();
            if (end.isPresent()) {
                endTS = formatTimestamp2Millis(end.get());
            }
            int limitNum = parseLimit(limit, DEFAULT_LIMIT);
            Duration duration = getDayDurationFromTimestamp(endTS);
            if (match.isPresent()) {
                MatcherSetResult parseResult;
                try {
                    parseResult = getMatcherSetResult(match.get());
                } catch (ParseCancellationException e) {
                    response.setStatus(ResultStatus.ERROR);
                    response.setErrorType(ErrorType.BAD_DATA);
                    response.setError(e.getMessage());
                    return jsonResponse(response);
                }
                String metricName = parseResult.getMetricName();
                Optional<ValueColumnMetadata.ValueColumn> valueColumn = ValueColumnMetadata.INSTANCE.readValueColumnDefinition(
                    metricName);
                if (valueColumn.isPresent()) {
                    ValueColumnMetadata.ValueColumn metaData = valueColumn.get();
                    Scope scope = Scope.Finder.valueOf(metaData.getScopeId());
                    response.getData().addAll(buildLabelNames(scope, metaData));
                    if (Column.ValueDataType.LABELED_VALUE == valueColumn.get().getDataType()) {
                        List<MetricsValues> matchedMetrics = getMatcherMetricsValues(parseResult, duration);
                        response.getData().addAll(buildLabelNamesFromQuery(matchedMetrics));
                    }
                    if (metaData.isMultiIntValues()) {
                        response.getData().remove(DataLabel.GENERAL_LABEL_NAME);
                    }
                } else if (ServiceTraffic.INDEX_NAME.equals(metricName) || InstanceTraffic.INDEX_NAME.equals(metricName)
                    || EndpointTraffic.INDEX_NAME.equals(metricName)) {
                    response.getData().addAll(buildLabelNamesForTraffic(metricName));
                }
            } else {
                Arrays.stream(LabelName.values()).forEach(label -> {
                    response.getData().add(label.getLabel());
                });
            }
            List<String> result = response.getData().stream()
                                          .limit(toStreamLimit(limitNum))
                                          .collect(Collectors.toList());
            response.setData(result);
            response.setStatus(ResultStatus.SUCCESS);
        } catch (IllegalArgumentException e) {
            setBadDataError(response, e);
        }
        return jsonResponse(response);
    }

    /**
     * If match[] is not present, return general labels values.
     * If end time is not present, use current time as default end time.
     * The start param will be ignored, reserve this param to keep consistent with API protocol.
     * Always query with day step.
     */
    @Get
    @Path("/api/v1/label/{label_name}/values")
    public HttpResponse labelValues(
        @Param("label_name") String labelName,
        @Param("match[]") Optional<String> match,
        @Param("start") Optional<String> start,
        @Param("end") Optional<String> end,
        @Param("limit") Optional<String> limit) throws IOException {
        LabelValuesQueryRsp response = new LabelValuesQueryRsp();
        try {
            response.setStatus(ResultStatus.SUCCESS);
            long endTS = System.currentTimeMillis();
            if (end.isPresent()) {
                endTS = formatTimestamp2Millis(end.get());
            }
            Duration duration = getDayDurationFromTimestamp(endTS);
            int limitNum = parseLimit(limit, DEFAULT_LIMIT);

            //general labels
            if (LabelName.NAME.getLabel().equals(labelName)) {
                getMetricsMetadataQueryService().listMetrics("").stream()
                    .limit(toStreamLimit(limitNum)).forEach(definition -> {
                        response.getData().add(definition.getName());
                    });
                return jsonResponse(response);
            } else if (LabelName.LAYER.getLabel().equals(labelName)) {
                for (Layer layer : Arrays.stream(Layer.values())
                                         .limit(toStreamLimit(limitNum))
                                         .collect(Collectors.toList())) {
                    response.getData().add(layer.name());
                }
                return jsonResponse(response);
            } else if (LabelName.SCOPE.getLabel().equals(labelName)) {
                for (Scope scope : Arrays.stream(Scope.values())
                                         .limit(toStreamLimit(limitNum))
                                         .collect(Collectors.toList())) {
                    response.getData().add(scope.name());
                }
                return jsonResponse(response);
            }

            if (match.isPresent()) {
                MatcherSetResult parseResult;
                try {
                    parseResult = getMatcherSetResult(match.get());
                } catch (ParseCancellationException e) {
                    response.setStatus(ResultStatus.ERROR);
                    response.setErrorType(ErrorType.BAD_DATA);
                    response.setError(e.getMessage());
                    return jsonResponse(response);
                }
                String metricName = parseResult.getMetricName();
                Optional<ValueColumnMetadata.ValueColumn> valueColumn = ValueColumnMetadata.INSTANCE.readValueColumnDefinition(
                    metricName);
                if (valueColumn.isPresent() && Column.ValueDataType.LABELED_VALUE == valueColumn.get().getDataType()) {
                    List<MetricsValues> matchedMetrics = getMatcherMetricsValues(parseResult, duration);
                    List<String> labelValues = buildLabelValuesFromQuery(matchedMetrics, labelName);
                    response.getData().addAll(labelValues.stream()
                                                         .limit(toStreamLimit(limitNum))
                                                         .collect(Collectors.toList()));
                } else {
                    try {
                        // Make compatible with Grafana 11 when use old config variables
                        // e.g. query service list config: `label_values(service_traffic{layer='$layer'}, service)`
                        // Grafana 11 will query this API by default rather than `/api/v1/series`(< 11)
                        limitNum = getLimitNum(limit, parseResult);
                        String layer = parseResult.getLabelMap().get(LabelName.LAYER.getLabel());
                        if (Objects.equals(metricName, ServiceTraffic.INDEX_NAME)) {
                            queryServiceTraffic(parseResult, layer, limitNum).forEach(service -> {
                                response.getData().add(service.getName());
                            });
                        } else if (Objects.equals(metricName, InstanceTraffic.INDEX_NAME)) {
                            String serviceName = parseResult.getLabelMap().get(LabelName.SERVICE.getLabel());
                            queryInstanceTraffic(parseResult, duration, layer, serviceName, limitNum).forEach(instance -> {
                                response.getData().add(instance.getName());
                            });
                        } else if (Objects.equals(metricName, EndpointTraffic.INDEX_NAME)) {
                            String serviceName = parseResult.getLabelMap().get(LabelName.SERVICE.getLabel());
                            String keyword = parseResult.getLabelMap().getOrDefault(LabelName.KEYWORD.getLabel(), "");
                            queryEndpointTraffic(parseResult, duration, layer, serviceName, keyword, limitNum).forEach(
                                endpoint -> {
                                    response.getData().add(endpoint.getName());
                                });
                        } else if (Objects.equals(metricName, ZipkinServiceTraffic.INDEX_NAME)) {
                            queryZipkinServiceTraffic(parseResult, limitNum).forEach(service -> {
                                response.getData().add(service);
                            });
                        } else if (Objects.equals(metricName, ZipkinServiceRelationTraffic.INDEX_NAME)) {
                            // When the service name contains special characters, such as dot,
                            // Grafana variables query will escape it when pass to API, we need to remove the escapes before query.
                            // For example, service name "order.service" will be escaped to "order\\.service", we need to remove the escape character "\" before query.
                            String serviceName = removeEscapes(parseResult.getLabelMap().get(LabelName.SERVICE.getLabel()));
                            queryZipkinServiceRelationTraffic(parseResult, serviceName, limitNum).forEach(relation -> {
                                response.getData().add(relation);
                            });
                        } else if (Objects.equals(metricName, ZipkinServiceSpanTraffic.INDEX_NAME)) {
                            String serviceName = removeEscapes(parseResult.getLabelMap().get(LabelName.SERVICE.getLabel()));
                            queryZipkinServiceSpanTraffic(parseResult, serviceName, limitNum).forEach(span -> {
                                response.getData().add(span);
                            });
                        }
                    } catch (IllegalExpressionException e) {
                        response.setStatus(ResultStatus.ERROR);
                        response.setErrorType(ErrorType.BAD_DATA);
                        response.setError(e.getMessage());
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            setBadDataError(response, e);
        }

        return jsonResponse(response);
    }

    @Get
    @Post
    @Path("/api/v1/series")
    public HttpResponse series(
        @Param("match[]") String match,
        @Param("start") String start,
        @Param("end") String end,
        @Param("limit") Optional<String> limit) throws IOException {
        SeriesQueryRsp response = new SeriesQueryRsp();
        try {
            long startTS = formatTimestamp2Millis(start);
            long endTS = formatTimestamp2Millis(end);
            Duration duration = DurationUtils.timestamp2Duration(startTS, endTS);
            MatcherSetResult parseResult;
            try {
                parseResult = getMatcherSetResult(match);
            } catch (ParseCancellationException e) {
                response.setStatus(ResultStatus.ERROR);
                response.setErrorType(ErrorType.BAD_DATA);
                response.setError(e.getMessage());
                return jsonResponse(response);
            }
            String metricName = parseResult.getMetricName();
            Optional<ValueColumnMetadata.ValueColumn> valueColumn = ValueColumnMetadata.INSTANCE.readValueColumnDefinition(
                metricName);
            int limitNum = getLimitNum(limit, parseResult);
            response.setStatus(ResultStatus.SUCCESS);
            if (valueColumn.isPresent()) {
                ValueColumnMetadata.ValueColumn metaData = valueColumn.get();
                Scope scope = Scope.Finder.valueOf(metaData.getScopeId());
                Column.ValueDataType dataType = metaData.getDataType();
                response.getData().add(buildMetaMetricInfo(metricName, scope, dataType));
            } else {
                try {
                    String layer = parseResult.getLabelMap().get(LabelName.LAYER.getLabel());
                    if (Objects.equals(metricName, ServiceTraffic.INDEX_NAME)) {
                        queryServiceTraffic(parseResult, layer, limitNum).forEach(service -> {
                            response.getData().add(buildMetricInfoFromTraffic(metricName, service, layer));
                        });
                    } else if (Objects.equals(metricName, InstanceTraffic.INDEX_NAME)) {
                        String serviceName = parseResult.getLabelMap().get(LabelName.SERVICE.getLabel());
                        queryInstanceTraffic(parseResult, duration, layer, serviceName, limitNum).forEach(instance -> {
                            response.getData().add(buildMetricInfoFromTraffic(metricName, instance));
                        });
                    } else if (Objects.equals(metricName, EndpointTraffic.INDEX_NAME)) {
                        String serviceName = parseResult.getLabelMap().get(LabelName.SERVICE.getLabel());
                        String keyword = parseResult.getLabelMap().getOrDefault(LabelName.KEYWORD.getLabel(), "");
                        queryEndpointTraffic(parseResult, duration, layer, serviceName, keyword, limitNum).forEach(
                            endpoint -> {
                                response.getData().add(buildMetricInfoFromTraffic(metricName, endpoint));
                            });
                    } else if (Objects.equals(metricName, ZipkinServiceTraffic.INDEX_NAME)) {
                        queryZipkinServiceTraffic(parseResult, limitNum).forEach(name -> {
                            MetricInfo metricInfo = new MetricInfo(metricName);
                            metricInfo.getLabels().add(new LabelValuePair(LabelName.SERVICE.getLabel(), name));
                            response.getData().add(metricInfo);
                        });
                    } else if (Objects.equals(metricName, ZipkinServiceRelationTraffic.INDEX_NAME)) {
                        String serviceName = removeEscapes(parseResult.getLabelMap().get(LabelName.SERVICE.getLabel()));
                        queryZipkinServiceRelationTraffic(parseResult, serviceName, limitNum).forEach(name -> {
                            MetricInfo metricInfo = new MetricInfo(metricName);
                            metricInfo.getLabels().add(new LabelValuePair(LabelName.SERVICE.getLabel(), serviceName));
                            metricInfo.getLabels().add(new LabelValuePair(LabelName.REMOTE_SERVICE.getLabel(), name));
                            response.getData().add(metricInfo);
                        });
                    } else if (Objects.equals(metricName, ZipkinServiceSpanTraffic.INDEX_NAME)) {
                        String serviceName = removeEscapes(parseResult.getLabelMap().get(LabelName.SERVICE.getLabel()));
                        queryZipkinServiceSpanTraffic(parseResult, serviceName, limitNum).forEach(name -> {
                            MetricInfo metricInfo = new MetricInfo(metricName);
                            metricInfo.getLabels().add(new LabelValuePair(LabelName.SERVICE.getLabel(), serviceName));
                            metricInfo.getLabels().add(new LabelValuePair(LabelName.SPAN_NAME.getLabel(), name));
                            response.getData().add(metricInfo);
                        });
                    }
                } catch (IllegalExpressionException e) {
                    response.setStatus(ResultStatus.ERROR);
                    response.setErrorType(ErrorType.BAD_DATA);
                    response.setError(e.getMessage());
                }
            }
        } catch (IllegalArgumentException e) {
            setBadDataError(response, e);
        }
        return jsonResponse(response);
    }

    @Get
    @Post
    @Path("/api/v1/query")
    public HttpResponse query(
        @Param("query") String query,
        @Param("time") Optional<String> time,
        @Param("timeout") Optional<String> timeout) throws IOException {
        ExprQueryRsp response = new ExprQueryRsp();
        long endTS = System.currentTimeMillis();
        try {
            if (time.isPresent()) {
                endTS = formatTimestamp2Millis(time.get());
            }
        } catch (IllegalArgumentException e) {
            setBadDataError(response, e);
            return jsonResponse(response);
        }
        long startTS = endTS - 120000; //look back 2m by default
        Duration duration = DurationUtils.timestamp2Duration(startTS, endTS);

        PromQLLexer lexer = new PromQLLexer(
            CharStreams.fromString(query));
        lexer.addErrorListener(new ParseErrorListener());
        PromQLParser parser = new PromQLParser(new CommonTokenStream(lexer));
        parser.addErrorListener(new ParseErrorListener());
        ParseTree tree;
        try {
            tree = parser.expression();
        } catch (ParseCancellationException e) {
            response.setStatus(ResultStatus.ERROR);
            response.setErrorType(ErrorType.BAD_DATA);
            response.setError(e.getMessage());
            return jsonResponse(response);
        }
        PromQLExprQueryVisitor visitor = new PromQLExprQueryVisitor(
            getMetricsQueryService(), getRecordQueryService(), getAggregationQueryService(), duration, QueryType.INSTANT);
        ParseResult parseResult = visitor.visit(tree);

        if (parseResult == null) {
            response.setStatus(ResultStatus.ERROR);
            response.setErrorType(ErrorType.BAD_DATA);
            response.setError("Bad expression, can not parse it.");
        } else if (StringUtil.isBlank(parseResult.getErrorInfo())) {
            //The expression include range, such as: metric_name[1m]
            if (parseResult.isRangeExpression()) {
                buildMatrixRsp(parseResult, response);
            } else {
                switch (parseResult.getResultType()) {
                    case METRICS_RANGE:
                        buildVectorRsp(parseResult, response);
                        break;
                    case SCALAR:
                        buildScalarRsp(parseResult, response);
                        break;
                }
            }
        } else {
            response.setStatus(ResultStatus.ERROR);
            response.setErrorType(parseResult.getErrorType());
            response.setError(parseResult.getErrorInfo());
        }
        return jsonResponse(response);
    }

    /**
     * OAP adopt time step by start/end,
     * reserve step/timeout param to keep consistent with API protocol.
     */
    @Get
    @Post
    @Path("/api/v1/query_range")
    public HttpResponse query_range(
        @Param("query") String query,
        @Param("start") String start,
        @Param("end") String end,
        @Param("step") Optional<String> step,
        @Param("timeout") Optional<String> timeout) throws IOException {
        ExprQueryRsp response = new ExprQueryRsp();
        long startTS;
        long endTS;
        try {
            startTS = formatTimestamp2Millis(start);
            endTS = formatTimestamp2Millis(end);
        } catch (IllegalArgumentException e) {
            setBadDataError(response, e);
            return jsonResponse(response);
        }
        //OAP downsample data by min/hour/day step, and generate step query condition automatically by the time range.
        Duration duration = DurationUtils.timestamp2Duration(startTS, endTS);
        PromQLLexer lexer = new PromQLLexer(
            CharStreams.fromString(query));
        lexer.addErrorListener(new ParseErrorListener());
        PromQLParser parser = new PromQLParser(new CommonTokenStream(lexer));
        parser.addErrorListener(new ParseErrorListener());
        ParseTree tree;
        try {
            tree = parser.expression();
        } catch (ParseCancellationException e) {
            response.setStatus(ResultStatus.ERROR);
            response.setErrorType(ErrorType.BAD_DATA);
            response.setError(e.getMessage());
            return jsonResponse(response);
        }

        PromQLExprQueryVisitor visitor = new PromQLExprQueryVisitor(
            getMetricsQueryService(), getRecordQueryService(), getAggregationQueryService(), duration, QueryType.RANGE);
        ParseResult parseResult = visitor.visit(tree);

        if (parseResult == null) {
            response.setStatus(ResultStatus.ERROR);
            response.setErrorType(ErrorType.BAD_DATA);
            response.setError("Bad expression, can not parse it.");
        } else if (StringUtil.isBlank(parseResult.getErrorInfo())) {
            switch (parseResult.getResultType()) {
                case METRICS_RANGE:
                    buildMatrixRsp(parseResult, response);
                    break;
                case SCALAR:
                    buildScalarMatrixRsp(duration, parseResult, response);
                    break;
            }
        } else {
            response.setStatus(ResultStatus.ERROR);
            response.setErrorType(parseResult.getErrorType());
            response.setError(parseResult.getErrorInfo());
        }
        return jsonResponse(response);
    }

    @Get
    @Post
    @Path("/api/v1/format_query")
    public HttpResponse format_query(@Param("query") String query) throws IOException {
        QueryFormatRsp rsp = new QueryFormatRsp();
        rsp.setData(removeQueryWhitespace(query));
        return jsonResponse(rsp);
    }

    private String removeQueryWhitespace(String query) {
        StringBuilder formattedQuery = new StringBuilder(query.length());
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < query.length(); i++) {
            char current = query.charAt(i);
            if (quote != 0) {
                formattedQuery.append(current);
                if (quote == '`' && current == '`') {
                    quote = 0;
                } else if (quote != '`' && escaped) {
                    escaped = false;
                } else if (quote != '`' && current == '\\') {
                    escaped = true;
                } else if (current == quote) {
                    quote = 0;
                }
            } else if (current == '\'' || current == '"' || current == '`') {
                quote = current;
                formattedQuery.append(current);
            } else if (Character.isWhitespace(current)) {
                int nextIndex = i + 1;
                while (nextIndex < query.length() && Character.isWhitespace(query.charAt(nextIndex))) {
                    nextIndex++;
                }
                if (i > 0 && nextIndex < query.length()
                    && isQueryWordCharacter(query.charAt(i - 1))
                    && isQueryWordCharacter(query.charAt(nextIndex))) {
                    formattedQuery.append(' ');
                }
                i = nextIndex - 1;
            } else {
                formattedQuery.append(current);
            }
        }
        return formattedQuery.toString();
    }

    private boolean isQueryWordCharacter(char character) {
        return Character.isLetterOrDigit(character) || character == '_' || character == ':';
    }

    @Get
    @Post
    @Path("/api/v1/status/buildinfo")
    public HttpResponse buildInfo() throws IOException {
        BuildInfoRsp buildInfoRsp = new BuildInfoRsp();
        buildInfoRsp.setStatus(ResultStatus.SUCCESS);
        buildInfoRsp.getData().setVersion(config.getBuildInfoVersion());
        buildInfoRsp.getData().setRevision(config.getBuildInfoRevision());
        buildInfoRsp.getData().setBranch(config.getBuildInfoBranch());
        buildInfoRsp.getData().setBuildUser(config.getBuildInfoBuildUser());
        buildInfoRsp.getData().setBuildDate(config.getBuildInfoBuildDate());
        buildInfoRsp.getData().setGoVersion(config.getBuildInfoGoVersion());
        return jsonResponse(buildInfoRsp);
    }

    private HttpResponse jsonResponse(QueryResponse response) throws JsonProcessingException {
        return HttpResponse.of(ResponseHeaders.builder(HttpStatus.OK)
                                              .contentType(MediaType.JSON)
                                              .build(), HttpData.ofUtf8(MAPPER.writeValueAsString(response)));
    }

    private void buildVectorRsp(ParseResult parseResult, ExprQueryRsp response) {
        MetricRspData exprRspData = new MetricRspData();
        response.setData(exprRspData);
        exprRspData.setResultType(ResultType.VECTOR);
        MetricsRangeResult matrixResult = (MetricsRangeResult) parseResult;
        response.setStatus(ResultStatus.SUCCESS);
        matrixResult.getMetricDataList().forEach(rangData -> {
            List<TimeValuePair> values = rangData.getValues();
            if (values.size() > 0) {
                MetricInstantData instantData = new MetricInstantData();
                TimeValuePair value = values.get(values.size() - 1);
                if (matrixResult.isCalculated()) {
                    value = new TimeValuePair(value.getTime(),
                                              formatDoubleValue(Double.parseDouble(value.getValue())));
                }
                instantData.setValue(value);
                instantData.setMetric(rangData.getMetric());
                exprRspData.getResult().add(instantData);
            }
        });
    }

    private void buildScalarRsp(ParseResult parseResult, ExprQueryRsp response) {
        ScalarRspData scalarRspData = new ScalarRspData();
        response.setData(scalarRspData);
        scalarRspData.setResultType(ResultType.SCALAR);
        ScalarResult scalarResult = (ScalarResult) parseResult;
        response.setStatus(ResultStatus.SUCCESS);
        //need return int type
        scalarRspData.setResult(
            new TimeValuePair(
                System.currentTimeMillis() / 1000,
                formatDoubleValue(scalarResult.getValue())
            ));
    }

    private void buildMatrixRsp(ParseResult parseResult, ExprQueryRsp response) {
        MetricRspData responseData = new MetricRspData();
        responseData.setResultType(ResultType.MATRIX);
        response.setData(responseData);
        MetricsRangeResult matrixResult = (MetricsRangeResult) parseResult;
        response.setStatus(ResultStatus.SUCCESS);
        if (matrixResult.isCalculated()) {
            matrixResult.getMetricDataList().forEach(metricData -> {
                MetricRangeData responseMetricData = new MetricRangeData();
                responseMetricData.setMetric(metricData.getMetric());
                responseMetricData.setValues(metricData.getValues().stream().map(value -> new TimeValuePair(
                    value.getTime(), formatDoubleValue(Double.parseDouble(value.getValue()))
                )).collect(Collectors.toList()));
                responseData.getResult().add(responseMetricData);
            });
        } else {
            responseData.getResult().addAll(matrixResult.getMetricDataList());
        }
    }

    private void buildScalarMatrixRsp(Duration duration, ParseResult parseResult, ExprQueryRsp response) {
        MetricRspData responseData = new MetricRspData();
        responseData.setResultType(ResultType.MATRIX);
        response.setData(responseData);
        ScalarResult scalarResult = (ScalarResult) parseResult;
        response.setStatus(ResultStatus.SUCCESS);
        MetricRangeData metricData = new MetricRangeData();
        metricData.setValues(
            PromOpUtils.buildMatrixValues(duration, formatDoubleValue(scalarResult.getValue())));
        responseData.getResult().add(metricData);
    }

    private static long formatTimestamp2Millis(String timestamp) {
        if (StringUtil.isBlank(timestamp)) {
            throw new IllegalArgumentException("Timestamp must not be empty");
        }
        try {
            // if Unix timestamp in seconds, such as 1627756800
            double seconds = Double.parseDouble(timestamp);
            if (!Double.isFinite(seconds)) {
                throw new IllegalArgumentException("Invalid timestamp: " + timestamp);
            }
            return Math.multiplyExact((long) seconds, 1000L);
        } catch (NumberFormatException e) {
            try {
                // if RFC3339 format, such as 2024-09-19T20:11:00.781Z
                OffsetDateTime odt = OffsetDateTime.parse(timestamp, RFC3339_FORMATTER);
                return Math.multiplyExact(odt.toEpochSecond(), 1000L);
            } catch (DateTimeParseException | ArithmeticException ex) {
                throw new IllegalArgumentException("Invalid timestamp: " + timestamp, ex);
            }
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("Timestamp out of range: " + timestamp, e);
        }
    }

    private static int validateLimit(int limit) {
        if (limit < 0) {
            throw new IllegalArgumentException("limit must not be negative");
        }
        return limit;
    }

    private static int parseLimit(Optional<String> limitParam, int defaultLimit) {
        if (!limitParam.isPresent()) {
            return defaultLimit;
        }
        final int parsed;
        try {
            parsed = Integer.parseInt(limitParam.get().trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("limit must be an integer: " + limitParam.get(), e);
        }
        return validateLimit(parsed);
    }

    private static long toStreamLimit(int limitNum) {
        return limitNum == 0 ? Long.MAX_VALUE : limitNum;
    }

    private static void setBadDataError(QueryResponse response, IllegalArgumentException e) {
        response.setStatus(ResultStatus.ERROR);
        response.setErrorType(ErrorType.BAD_DATA);
        response.setError(e.getMessage());
    }

    private List<String> buildLabelNames(Scope scope, ValueColumnMetadata.ValueColumn metaData) {
        List<String> labelNames = new ArrayList<>();
        labelNames.add(LabelName.LAYER.getLabel());
        labelNames.add(LabelName.SERVICE.getLabel());
        labelNames.add(LabelName.TOP_N.getLabel());
        labelNames.add(LabelName.ORDER.getLabel());
        if (metaData.isMultiIntValues()) {
            labelNames.add(LabelName.LABELS.getLabel());
            labelNames.add(LabelName.RELABELS.getLabel());
        }
        switch (scope) {
            case ServiceInstance:
                labelNames.add(LabelName.SERVICE_INSTANCE.getLabel());
                labelNames.add(LabelName.PARENT_SERVICE.getLabel());
                break;
            case Endpoint:
                labelNames.add(LabelName.ENDPOINT.getLabel());
                labelNames.add(LabelName.PARENT_SERVICE.getLabel());
                break;
        }
        return labelNames;
    }

    private List<String> buildLabelNamesForTraffic(String metricName) {
        List<String> labelNames = new ArrayList<>();
        labelNames.add(LabelName.LAYER.getLabel());
        labelNames.add(LabelName.LIMIT.getLabel());
        labelNames.add(LabelName.SERVICE.getLabel());
        if (Objects.equals(metricName, EndpointTraffic.INDEX_NAME)) {
            labelNames.add(LabelName.KEYWORD.getLabel());
        }
        return labelNames;
    }

    private List<String> buildLabelNamesFromQuery(List<MetricsValues> metricsValues) {
        Set<String> labelNames = new LinkedHashSet<>();
        metricsValues.forEach(metricsValue -> {
            DataLabel dataLabel = new DataLabel();
            dataLabel.put(metricsValue.getLabel());
            labelNames.addAll(dataLabel.keySet());
        });
        return Arrays.asList(labelNames.toArray(new String[0]));
    }

    private List<String> buildLabelValuesFromQuery(List<MetricsValues> metricsValues, String labelName) {
        Set<String> labelValues = new LinkedHashSet<>();
        metricsValues.forEach(metricsValue -> {
            DataLabel dataLabel = new DataLabel();
            dataLabel.put(metricsValue.getLabel());
            String labelValue = dataLabel.get(labelName);
            if (labelValue != null) {
                labelValues.add(labelValue);
            }
        });
        return Arrays.asList(labelValues.toArray(new String[0]));
    }


    //Only return label names, don't support list the product of all the labels and label values.
    private MetricInfo buildMetaMetricInfo(String metricName,
                                           Scope scope,
                                           Column.ValueDataType dataType) {
        MetricInfo metricInfo = new MetricInfo(metricName);
        metricInfo.getLabels().add(new LabelValuePair(LabelName.LAYER.getLabel(), ""));
        metricInfo.getLabels().add(new LabelValuePair(LabelName.TOP_N.getLabel(), ""));
        metricInfo.getLabels().add(new LabelValuePair(LabelName.ORDER.getLabel(), ""));

        if (Column.ValueDataType.LABELED_VALUE == dataType) {
            metricInfo.getLabels().add(new LabelValuePair(LabelName.LABELS.getLabel(), ""));
            metricInfo.getLabels().add(new LabelValuePair(LabelName.RELABELS.getLabel(), ""));
        }
        switch (scope) {
            case Service:
                metricInfo.getLabels().add(new LabelValuePair(LabelName.SCOPE.getLabel(), Scope.Service.name()));
                metricInfo.getLabels().add(new LabelValuePair(LabelName.SERVICE.getLabel(), ""));
                break;
            case ServiceInstance:
                metricInfo.getLabels().add(new LabelValuePair(LabelName.SCOPE.getLabel(), Scope.ServiceInstance.name()));
                metricInfo.getLabels().add(new LabelValuePair(LabelName.SERVICE.getLabel(), ""));
                metricInfo.getLabels().add(new LabelValuePair(LabelName.SERVICE_INSTANCE.getLabel(), ""));
                metricInfo.getLabels().add(new LabelValuePair(LabelName.PARENT_SERVICE.getLabel(), ""));
                break;
            case Endpoint:
                metricInfo.getLabels().add(new LabelValuePair(LabelName.SCOPE.getLabel(), Scope.Endpoint.name()));
                metricInfo.getLabels().add(new LabelValuePair(LabelName.SERVICE.getLabel(), ""));
                metricInfo.getLabels().add(new LabelValuePair(LabelName.ENDPOINT.getLabel(), ""));
                metricInfo.getLabels().add(new LabelValuePair(LabelName.PARENT_SERVICE.getLabel(), ""));
                break;
        }
        return metricInfo;
    }

    private MetricInfo buildMetricInfoFromTraffic(String metricName, Service service, String layer) {
        MetricInfo metricInfo = new MetricInfo(metricName);
        metricInfo.getLabels().add(new LabelValuePair(LabelName.SERVICE.getLabel(), service.getName()));
        metricInfo.getLabels().add(new LabelValuePair(LabelName.SCOPE.getLabel(), Scope.Service.name()));
        metricInfo.getLabels().add(new LabelValuePair(LabelName.LAYER.getLabel(), layerLabel(service, layer)));
        return metricInfo;
    }

    /**
     * A service can be stored in several layers. Label it with the layer the query asked for when it has that layer,
     * otherwise with any one of its layers.
     */
    static String layerLabel(Service service, String requestedLayer) {
        if (requestedLayer != null && service.getLayers().contains(requestedLayer)) {
            return requestedLayer;
        }
        return service.getLayers().iterator().next();
    }

    private MetricInfo buildMetricInfoFromTraffic(String metricName, ServiceInstance instance) {
        MetricInfo metricInfo = new MetricInfo(metricName);
        metricInfo.getLabels()
                  .add(new LabelValuePair(LabelName.SERVICE_INSTANCE.getLabel(), instance.getName()));
        metricInfo.getLabels().add(new LabelValuePair(LabelName.SCOPE.getLabel(), Scope.ServiceInstance.name()));
        return metricInfo;
    }

    private MetricInfo buildMetricInfoFromTraffic(String metricName, Endpoint endpoint) {
        MetricInfo metricInfo = new MetricInfo(metricName);
        metricInfo.getLabels().add(new LabelValuePair(LabelName.ENDPOINT.getLabel(), endpoint.getName()));
        metricInfo.getLabels().add(new LabelValuePair(LabelName.SCOPE.getLabel(), Scope.Endpoint.name()));
        return metricInfo;
    }

    private Duration getDayDurationFromTimestamp(long timeTS) {
        Duration duration = new Duration();
        DateTime dt = new DateTime(timeTS);
        duration.setStep(Step.DAY);
        duration.setStart(dt.toString(DurationUtils.YYYY_MM_DD));
        duration.setEnd(dt.toString(DurationUtils.YYYY_MM_DD));
        return duration;
    }

    private MatcherSetResult getMatcherSetResult(String matchString) {
        PromQLLexer lexer = new PromQLLexer(
            CharStreams.fromString(matchString));
        lexer.addErrorListener(new ParseErrorListener());
        PromQLParser parser = new PromQLParser(new CommonTokenStream(lexer));
        parser.addErrorListener(new ParseErrorListener());
        final PromQLParser.RootContext root = parser.root();
        if (!(root.expression() instanceof PromQLParser.ExprNodeContext)) {
            throw invalidMatchExpression(matchString);
        }
        final PromQLParser.ExpressionNodeContext expressionNode =
            ((PromQLParser.ExprNodeContext) root.expression()).expressionNode();
        if (expressionNode.getChildCount() != 1 || expressionNode.metricInstant() == null) {
            throw invalidMatchExpression(matchString);
        }
        return new PromQLMatchVisitor().visitMetricInstant(expressionNode.metricInstant());
    }

    private static IllegalArgumentException invalidMatchExpression(final String matchString) {
        return new IllegalArgumentException(
            "Invalid match[] expression: expected a metric selector, got " + matchString);
    }

    private List<MetricsValues> getMatcherMetricsValues(MatcherSetResult parseResult,  Duration duration) throws IOException {
        String metricName = parseResult.getMetricName();
        List<KeyValue> matchLabels = parseResult.getLabelMap().entrySet().stream().map(entry -> {
            KeyValue keyValue = new KeyValue();
            keyValue.setKey(entry.getKey());
            keyValue.setValue(entry.getValue());
            return keyValue;
        }).collect(Collectors.toList());

        return getMetricsQueryService().readLabeledMetricsValuesWithoutEntity(metricName, matchLabels, duration);
    }

    private int getLimitNum(Optional<String> limitParam, MatcherSetResult parseResult) {
        String limitLabel = parseResult.getLabelMap().getOrDefault(LabelName.LIMIT.getLabel(), "100");
        int labelLimit;
        try {
            labelLimit = validateLimit(Integer.parseInt(limitLabel));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid limit label: " + limitLabel, e);
        }
        // 0 disables the limit of the parameter only, the label always bounds a traffic query
        int paramLimit = parseLimit(limitParam, 0);
        return paramLimit == 0 ? labelLimit : Math.min(paramLimit, labelLimit);
    }

    private static Pattern compilePattern(String regex) throws IllegalExpressionException {
        try {
            return RegexUtils.compile(regex);
        } catch (IllegalArgumentException e) {
            throw new IllegalExpressionException(e.getMessage());
        }
    }

    private List<Service> queryServiceTraffic(MatcherSetResult parseResult, String layer, int limitNum) throws IllegalExpressionException {
        if (StringUtil.isBlank(layer)) {
            throw new IllegalExpressionException("label {layer} should not be empty.");
        }
        List<Service> result = new ArrayList<>();
        MatcherSetResult.NameMatcher matcher = parseResult.getNameMatcher();
        if (matcher != null) {
            String serviceName = matcher.getMatchString();
            if (matcher.getMatchOp() == PromQLParser.EQ) {
                Service service = metadataQuery.findService(serviceName).join();
                if (service != null) {
                    result.add(service);
                }
            } else if (matcher.getMatchOp() == PromQLParser.NEQ) {
                List<Service> services = metadataQuery.listServices(layer).join();
                services.stream().filter(s -> !s.getName().equals(serviceName)).limit(limitNum).forEach(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.RM) {
                Pattern pattern = compilePattern(serviceName);
                List<Service> services = metadataQuery.listServices(layer).join();
                services.stream().filter(s -> pattern.matcher(s.getName()).matches()).limit(limitNum).forEach(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.NRM) {
                Pattern pattern = compilePattern(serviceName);
                List<Service> services = metadataQuery.listServices(layer).join();
                services.stream().filter(s -> !pattern.matcher(s.getName()).matches()).limit(limitNum).forEach(result::add);
            }
        } else {
            List<Service> services = metadataQuery.listServices(
                parseResult.getLabelMap().get(LabelName.LAYER.getLabel())).join();
            services.stream().limit(limitNum).forEach(result::add);
        }
        return result;
    }

    private List<ServiceInstance> queryInstanceTraffic(MatcherSetResult parseResult,
                                                       Duration duration,
                                                       String layer,
                                                       String serviceName,
                                                       int limitNum) throws IllegalExpressionException {
        if (StringUtil.isBlank(layer)) {
            throw new IllegalExpressionException("label {layer} should not be empty.");
        }
        if (StringUtil.isBlank(serviceName)) {
            throw new IllegalExpressionException("label {service} should not be empty.");
        }
        List<ServiceInstance> result = new ArrayList<>();
        MatcherSetResult.NameMatcher matcher = parseResult.getNameMatcher();
        List<ServiceInstance> instances = metadataQuery.listInstances(
            duration, IDManager.ServiceID.buildId(serviceName, Layer.valueOf(layer).isNormal())).join();
        if (matcher != null) {
            String instanceName = matcher.getMatchString();
            if (matcher.getMatchOp() == PromQLParser.EQ) {
                instances.stream().filter(n -> n.getName().equals(instanceName)).findFirst().ifPresent(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.NEQ) {
                instances.stream().filter(n -> !n.getName().equals(instanceName)).limit(limitNum).forEach(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.RM) {
                Pattern pattern = compilePattern(instanceName);
                instances.stream().filter(n -> pattern.matcher(n.getName()).matches()).limit(limitNum).forEach(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.NRM) {
                Pattern pattern = compilePattern(instanceName);
                instances.stream().filter(n -> !pattern.matcher(n.getName()).matches()).limit(limitNum).forEach(result::add);
            }
        } else {
            instances.stream().limit(limitNum).forEach(result::add);
        }
        return result;
    }

    private List<Endpoint> queryEndpointTraffic(MatcherSetResult parseResult,
                                                Duration duration,
                                                String layer,
                                                String serviceName,
                                                String keyword,
                                                int limitNum) throws IllegalExpressionException {
        if (StringUtil.isBlank(layer)) {
            throw new IllegalExpressionException("label {layer} should not be empty.");
        }
        if (StringUtil.isBlank(serviceName)) {
            throw new IllegalExpressionException("label {service} should not be empty.");
        }
        List<Endpoint> result = new ArrayList<>();
        List<Endpoint> endpoints = metadataQuery.findEndpoint(
            keyword, IDManager.ServiceID.buildId(serviceName, Layer.valueOf(layer).isNormal()), limitNum, duration
        ).join();
        MatcherSetResult.NameMatcher matcher = parseResult.getNameMatcher();
        if (matcher != null) {
            String endpointName = matcher.getMatchString();
            if (matcher.getMatchOp() == PromQLParser.EQ) {
                endpoints.stream().filter(e -> e.getName().equals(endpointName)).findFirst().ifPresent(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.NEQ) {
                endpoints.stream().filter(e -> !e.getName().equals(endpointName)).limit(limitNum).forEach(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.RM) {
                Pattern pattern = compilePattern(endpointName);
                endpoints.stream().filter(e -> pattern.matcher(e.getName()).matches()).limit(limitNum).forEach(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.NRM) {
                Pattern pattern = compilePattern(endpointName);
                endpoints.stream().filter(e -> !pattern.matcher(e.getName()).matches()).limit(limitNum).forEach(result::add);
            }
        } else {
            endpoints.stream().limit(limitNum).forEach(result::add);
        }
        return result;
    }

    private List<String> queryZipkinServiceTraffic(MatcherSetResult parseResult, int limitNum) throws IOException, IllegalExpressionException {
        List<String> result = new ArrayList<>();
        final List<String> serviceNames = zipkinQueryService.getServiceNames();
        MatcherSetResult.NameMatcher matcher = parseResult.getNameMatcher();
        if (matcher != null) {
            String serviceName = matcher.getMatchString();
            if (matcher.getMatchOp() == PromQLParser.EQ) {
                serviceNames.stream()
                    .filter(s -> s.equals(serviceName)).findFirst().ifPresent(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.NEQ) {
                serviceNames.stream()
                    .filter(s -> !s.equals(serviceName)).limit(limitNum).forEach(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.RM) {
                Pattern pattern = compilePattern(serviceName);
                serviceNames.stream()
                    .filter(s -> pattern.matcher(s).matches()).limit(limitNum).forEach(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.NRM) {
                Pattern pattern = compilePattern(serviceName);
                serviceNames.stream()
                    .filter(s -> !pattern.matcher(s).matches()).limit(limitNum).forEach(result::add);
            }
        } else {
            serviceNames.stream().limit(limitNum).forEach(result::add);
        }
        return result;
    }

    private List<String> queryZipkinServiceRelationTraffic(MatcherSetResult parseResult, String serviceName, int limitNum) throws IOException, IllegalExpressionException {
        List<String> result = new ArrayList<>();
        if (StringUtil.isBlank(serviceName)) {
            throw new IllegalExpressionException("label {service} should not be empty.");
        }
        final List<String> remoteServices = zipkinQueryService.getRemoteServiceNames(serviceName);
        MatcherSetResult.NameMatcher matcher = parseResult.getNameMatcher();
        if (matcher != null) {
            String remoteServiceName = matcher.getMatchString();
            if (matcher.getMatchOp() == PromQLParser.EQ) {
                remoteServices.stream().filter(s -> s.equals(remoteServiceName)).findFirst().ifPresent(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.NEQ) {
                remoteServices.stream().filter(s -> !s.equals(remoteServiceName)).limit(limitNum).forEach(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.RM) {
                Pattern pattern = compilePattern(remoteServiceName);
                remoteServices.stream().filter(s -> pattern.matcher(s).matches()).limit(limitNum).forEach(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.NRM) {
                Pattern pattern = compilePattern(remoteServiceName);
                remoteServices.stream().filter(s -> !pattern.matcher(s).matches()).limit(limitNum).forEach(result::add);
            }
        } else {
            remoteServices.stream().limit(limitNum).forEach(result::add);
        }
        return result;
    }

    private List<String> queryZipkinServiceSpanTraffic(MatcherSetResult parseResult, String serviceName, int limitNum) throws IOException, IllegalExpressionException {
        List<String> result = new ArrayList<>();
        if (StringUtil.isBlank(serviceName)) {
            throw new IllegalExpressionException("label {service} should not be empty.");
        }
        final List<String> spanNames = zipkinQueryService.getSpanNames(serviceName);
        MatcherSetResult.NameMatcher matcher = parseResult.getNameMatcher();
        if (matcher != null) {
            String spanName = matcher.getMatchString();
            if (matcher.getMatchOp() == PromQLParser.EQ) {
                spanNames.stream().filter(s -> s.equals(spanName)).findFirst().ifPresent(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.NEQ) {
                spanNames.stream().filter(s -> !s.equals(spanName)).limit(limitNum).forEach(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.RM) {
                Pattern pattern = compilePattern(spanName);
                spanNames.stream().filter(s -> pattern.matcher(s).matches()).limit(limitNum).forEach(result::add);
            } else if (matcher.getMatchOp() == PromQLParser.NRM) {
                Pattern pattern = compilePattern(spanName);
                spanNames.stream().filter(s -> !pattern.matcher(s).matches()).limit(limitNum).forEach(result::add);
            }
        } else {
            spanNames.stream().limit(limitNum).forEach(result::add);
        }
        return result;
    }

    public static String removeEscapes(String input) {
        return input == null ? null : input.replace("\\", "");
    }

    public enum QueryType {
        INSTANT,
        RANGE,
    }
}
