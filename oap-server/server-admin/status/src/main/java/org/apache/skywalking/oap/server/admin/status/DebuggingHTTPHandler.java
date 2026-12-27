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

package org.apache.skywalking.oap.server.admin.status;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.google.common.reflect.TypeToken;
import com.google.gson.Gson;
import com.linecorp.armeria.common.AggregatedHttpResponse;
import com.linecorp.armeria.common.HttpRequest;
import com.linecorp.armeria.common.MediaType;
import com.linecorp.armeria.server.annotation.Blocking;
import com.linecorp.armeria.server.annotation.Default;
import com.linecorp.armeria.server.annotation.ExceptionHandler;
import com.linecorp.armeria.server.annotation.Get;
import com.linecorp.armeria.server.annotation.Param;
import com.linecorp.armeria.server.annotation.ProducesJson;
import com.linecorp.armeria.server.annotation.ProducesText;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.admin.status.log.DebuggingQueryLogsRsp;
import org.apache.skywalking.oap.server.admin.status.mqe.DebuggingMQERsp;
import org.apache.skywalking.oap.server.admin.status.topology.DebuggingQueryEndpointTopologyRsp;
import org.apache.skywalking.oap.server.admin.status.topology.DebuggingQueryInstanceTopologyRsp;
import org.apache.skywalking.oap.server.admin.status.topology.DebuggingQueryProcessTopologyRsp;
import org.apache.skywalking.oap.server.admin.status.topology.DebuggingQueryServiceTopologyRsp;
import org.apache.skywalking.oap.server.admin.status.trace.DebuggingQueryTraceBriefRsp;
import org.apache.skywalking.oap.server.admin.status.trace.DebuggingQueryTraceRsp;
import org.apache.skywalking.oap.server.admin.status.trace.otlp.DebuggingOTLPQueryTraceRsp;
import org.apache.skywalking.oap.server.admin.status.trace.otlp.DebuggingOTLPQueryTracesRsp;
import org.apache.skywalking.oap.server.admin.status.trace.zipkin.DebuggingZipkinQueryTraceRsp;
import org.apache.skywalking.oap.server.admin.status.trace.zipkin.DebuggingZipkinQueryTracesRsp;
import org.apache.skywalking.oap.query.graphql.resolver.LogQuery;
import org.apache.skywalking.oap.query.graphql.resolver.MetricsExpressionQuery;
import org.apache.skywalking.oap.query.graphql.resolver.TopologyQuery;
import org.apache.skywalking.oap.query.graphql.resolver.TraceQuery;
import org.apache.skywalking.oap.query.traceql.TraceQLConfig;
import org.apache.skywalking.oap.query.traceql.handler.OTLPTraceQLApiHandler;
import org.apache.skywalking.oap.query.zipkin.ZipkinQueryConfig;
import org.apache.skywalking.oap.query.zipkin.handler.ZipkinQueryHandler;
import org.apache.skywalking.oap.server.core.Const;
import org.apache.skywalking.oap.server.core.CoreModule;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.analysis.Layer;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.Tag;
import org.apache.skywalking.oap.server.core.query.enumeration.Order;
import org.apache.skywalking.oap.server.core.query.enumeration.Step;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.input.Entity;
import org.apache.skywalking.oap.server.core.query.input.LogQueryCondition;
import org.apache.skywalking.oap.server.core.query.input.TraceQueryCondition;
import org.apache.skywalking.oap.server.core.query.input.TraceScopeCondition;
import org.apache.skywalking.oap.server.core.query.mqe.ExpressionResult;
import org.apache.skywalking.oap.server.core.query.type.EndpointTopology;
import org.apache.skywalking.oap.server.core.query.type.Logs;
import org.apache.skywalking.oap.server.core.query.type.Pagination;
import org.apache.skywalking.oap.server.core.query.type.ProcessTopology;
import org.apache.skywalking.oap.server.core.query.type.QueryOrder;
import org.apache.skywalking.oap.server.core.query.type.ServiceInstanceTopology;
import org.apache.skywalking.oap.server.core.query.type.Topology;
import org.apache.skywalking.oap.server.core.query.type.Trace;
import org.apache.skywalking.oap.server.core.query.type.TraceBrief;
import org.apache.skywalking.oap.server.core.query.type.TraceState;
import org.apache.skywalking.oap.server.core.query.type.debugging.DebuggingSpan;
import org.apache.skywalking.oap.server.core.query.type.debugging.DebuggingTrace;
import org.apache.skywalking.oap.server.core.query.type.debugging.DebuggingTraceContext;
import org.apache.skywalking.oap.server.core.status.ServerStatusService;
import org.apache.skywalking.oap.server.core.status.ServerStatusService.ConfigList;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import zipkin2.Span;

@Slf4j
@Blocking
@ExceptionHandler(StatusQueryExceptionHandler.class)
public class DebuggingHTTPHandler {
    private final ServerStatusService serverStatusService;
    private final MetricsExpressionQuery mqeQuery;
    private final TraceQuery traceQuery;
    private final ZipkinQueryHandler zipkinQueryHandler;
    private final OTLPTraceQLApiHandler otlpTraceQLApiHandler;
    private final TopologyQuery topologyQuery;
    private final LogQuery logQuery;
    final StatusModuleConfig config;

    public DebuggingHTTPHandler(final ModuleManager manager, final StatusModuleConfig config) {
        serverStatusService = manager.find(CoreModule.NAME)
                                     .provider()
                                     .getService(ServerStatusService.class);
        this.config = config;
        this.mqeQuery = new MetricsExpressionQuery(manager);
        this.traceQuery = new TraceQuery(manager);
        //use zipkin default config for debugging
        this.zipkinQueryHandler = new ZipkinQueryHandler(new ZipkinQueryConfig(), manager);
        //use TraceQL default config for debugging
        this.otlpTraceQLApiHandler = new OTLPTraceQLApiHandler(manager, new TraceQLConfig());
        this.topologyQuery = new TopologyQuery(manager);
        this.logQuery = new LogQuery(manager);
    }

    @ProducesText
    @ProducesJson
    @Get("/debugging/config/dump")
    public ConfigList dumpConfigurations(HttpRequest request) {
        return serverStatusService.dumpBootingConfigurations(config.getKeywords4MaskingSecretsOfConfig());
    }

    @SneakyThrows
    @Get("/debugging/query/mqe")
    public String execExpression(@Param("dumpDBRsp") boolean dumpStorageRsp,
                                 @Param("expression") String expression,
                                 @Param("startTime") String startTime,
                                 @Param("endTime") String endTime,
                                 @Param("step") String step,
                                 @Param("coldStage") Optional<Boolean> coldStage,
                                 @Param("service") String service,
                                 @Param("serviceLayer") Optional<String> serviceLayer,
                                 @Param("serviceInstance") Optional<String> serviceInstance,
                                 @Param("endpoint") Optional<String> endpoint,
                                 @Param("process") Optional<String> process,
                                 @Param("destService") Optional<String> destService,
                                 @Param("destServiceLayer") Optional<String> destServiceLayer,
                                 @Param("destServiceInstance") Optional<String> destServiceInstance,
                                 @Param("destEndpoint") Optional<String> destEndpoint,
                                 @Param("destProcess") Optional<String> destProcess
    ) {
        Entity entity = new Entity();
        entity.setServiceName(service);
        entity.setServiceInstanceName(serviceInstance.orElse(null));
        entity.setEndpointName(endpoint.orElse(null));
        entity.setProcessName(process.orElse(null));
        entity.setDestServiceName(destService.orElse(null));
        entity.setDestServiceInstanceName(destServiceInstance.orElse(null));
        entity.setDestEndpointName(destEndpoint.orElse(null));
        entity.setDestProcessName(destProcess.orElse(null));

        serviceLayer.ifPresentOrElse(
            s -> entity.setNormal(Layer.nameOf(s).isNormal()),
            () -> entity.setNormal(true)
        );
        destServiceLayer.ifPresentOrElse(
            s -> entity.setDestNormal(Layer.nameOf(s).isNormal()),
            () -> entity.setDestNormal(true)
        );
        Duration duration = new Duration();
        duration.setStart(startTime);
        duration.setEnd(endTime);
        duration.setStep(Step.valueOf(step));
        coldStage.ifPresent(duration::setColdStage);
        ExpressionResult expressionResult = mqeQuery.execExpression(expression, entity, duration, true, dumpStorageRsp)
                                                    .join();
        DebuggingTrace execTrace = expressionResult.getDebuggingTrace();
        DebuggingMQERsp result = new DebuggingMQERsp(
            expressionResult.getType(), expressionResult.getResults(), expressionResult.getError(),
            transformTrace(execTrace)
        );

        return transToYAMLString(result);
    }

    @SneakyThrows
    @Get("/debugging/query/trace/queryBasicTraces")
    public String queryBasicTraces(@Param("service") Optional<String> service,
                                   @Param("serviceLayer") Optional<String> serviceLayer,
                                   @Param("serviceInstance") Optional<String> serviceInstance,
                                   @Param("endpoint") Optional<String> endpoint,
                                   @Param("traceId") Optional<String> traceId,
                                   @Param("startTime") String startTime,
                                   @Param("endTime") String endTime,
                                   @Param("step") String step,
                                   @Param("minTraceDuration") Optional<Integer> minDuration,
                                   @Param("maxTraceDuration") Optional<Integer> maxDuration,
                                   @Param("traceState") String traceState,
                                   @Param("queryOrder") String queryOrder,
                                   @Param("tags") Optional<String> tags,
                                   @Param("pageNum") int pageNum,
                                   @Param("pageSize") int pageSize
    ) {
        // default to true if serviceLayer is not provided
        final boolean isNormal = serviceLayer.map(s -> Layer.nameOf(s).isNormal()).orElse(true);
        requireServiceForInstanceAndEndpoint(service, serviceInstance, endpoint);
        Optional<String> serviceId = service.map(
            name -> IDManager.ServiceID.buildId(name, isNormal));
        Optional<String> serviceInstanceId = serviceInstance.map(
            name -> IDManager.ServiceInstanceID.buildId(serviceId.get(), name));
        Optional<String> endpointId = endpoint.map(name -> IDManager.EndpointID.buildId(serviceId.get(), name));
        Duration duration = new Duration();
        duration.setStart(startTime);
        duration.setEnd(endTime);
        duration.setStep(Step.valueOf(step));
        Pagination pagination = new Pagination();
        pagination.setPageNum(pageNum);
        pagination.setPageSize(pageSize);
        TraceQueryCondition condition = new TraceQueryCondition();
        condition.setServiceId(serviceId.orElse(null));
        condition.setServiceInstanceId(serviceInstanceId.orElse(null));
        condition.setEndpointId(endpointId.orElse(null));
        condition.setTraceId(traceId.orElse(null));
        condition.setQueryDuration(duration);
        condition.setMinTraceDuration(minDuration.orElse(0));
        condition.setMaxTraceDuration(maxDuration.orElse(0));
        condition.setTraceState(TraceState.valueOf(traceState));
        condition.setQueryOrder(QueryOrder.valueOf(queryOrder));
        condition.setPaging(pagination);
        tags.ifPresent(ts -> condition.setTags(parseTags(ts)));

        TraceBrief traceBrief = traceQuery.queryBasicTraces(condition, true).join();
        DebuggingQueryTraceBriefRsp result = new DebuggingQueryTraceBriefRsp(
            traceBrief.getTraces(), transformTrace(traceBrief.getDebuggingTrace()));
        return transToYAMLString(result);
    }

    /**
     * Only BanyanDB can query the trace in the cold stage.
     */
    @SneakyThrows
    @Get("/debugging/query/trace/queryTrace")
    public String queryTrace(@Param("traceId") String traceId,
                             @Param("startTime") String startTime,
                             @Param("endTime") String endTime,
                             @Param("step") String step,
                             @Param("coldStage") Optional<Boolean> coldStage) {
        Duration duration = new Duration();
        duration.setStart(startTime);
        duration.setEnd(endTime);
        duration.setStep(Step.valueOf(step));
        coldStage.ifPresent(duration::setColdStage);
        Trace trace = traceQuery.queryTrace(traceId, duration, true).join();
        DebuggingQueryTraceRsp result = new DebuggingQueryTraceRsp(
            trace.getSpans(), transformTrace(trace.getDebuggingTrace()));
        return transToYAMLString(result);
    }

    @SneakyThrows
    @Get("/debugging/query/zipkin/api/v2/traces")
    public String queryZipkinTraces(@Param("serviceName") Optional<String> serviceName,
                                    @Param("remoteServiceName") Optional<String> remoteServiceName,
                                    @Param("spanName") Optional<String> spanName,
                                    @Param("annotationQuery") Optional<String> annotationQuery,
                                    @Param("minDuration") Optional<Long> minDuration,
                                    @Param("maxDuration") Optional<Long> maxDuration,
                                    @Param("endTs") Optional<Long> endTs,
                                    @Param("lookback") Optional<Long> lookback,
                                    @Default("10") @Param("limit") int limit,
                                    @Param("coldStage") Optional<Boolean> coldStage) {
        final String condition = "serviceName: " + serviceName.orElse(null) +
            ", remoteServiceName: " + remoteServiceName.orElse(null) +
            ", spanName: " + spanName.orElse(null) +
            ", annotationQuery: " + annotationQuery.orElse(null) +
            ", minDuration: " + minDuration.orElse(null) +
            ", maxDuration: " + maxDuration.orElse(null) +
            ", endTs: " + endTs.orElse(null) +
            ", lookback: " + lookback.orElse(null) +
            ", limit: " + limit +
            ", coldStage: " + coldStage.orElse(null);
        DebuggingTraceContext traceContext = new DebuggingTraceContext(condition, true, false);
        DebuggingTraceContext.TRACE_CONTEXT.set(traceContext);
        try {
            AggregatedHttpResponse response = zipkinQueryHandler.getTraces(
                serviceName, remoteServiceName, spanName, annotationQuery, minDuration, maxDuration, endTs, lookback,
                limit, coldStage
            );
            List<List<Span>> traces = new ArrayList<>();
            if (response.status().code() == 200) {
                traces = new Gson().fromJson(
                    response.contentUtf8(), new TypeToken<ArrayList<ArrayList<Span>>>() {
                    }.getType()
                );
            }
            DebuggingZipkinQueryTracesRsp result = new DebuggingZipkinQueryTracesRsp(
                traces, transformTrace(traceContext.getExecTrace()));
            return transToYAMLStringZipkin(result);
        } finally {
            traceContext.stopTrace();
            DebuggingTraceContext.TRACE_CONTEXT.remove();
        }
    }

    /**
     * Only BanyanDB can query the trace in the cold stage.
     */
    @SneakyThrows
    @Get("/debugging/query/zipkin/api/v2/trace")
    public String getZipkinTraceById(@Param("traceId") String traceId,
                                     @Param("coldStage") Optional<Boolean> coldStage,
                                     @Param("endTs") Optional<Long> endTs,
                                     @Param("lookback") Optional<Long> lookback) {
        final String condition = "traceId: " + traceId +
            ", coldStage: " + coldStage.orElse(null) +
            ", endTs: " + endTs.orElse(null) +
            ", lookback: " + lookback.orElse(null);
        DebuggingTraceContext traceContext = new DebuggingTraceContext(condition, true, false);
        DebuggingTraceContext.TRACE_CONTEXT.set(traceContext);
        try {
            AggregatedHttpResponse response = zipkinQueryHandler.getTraceById(traceId, coldStage, endTs, lookback);
            List<Span> trace = new ArrayList<>();
            if (response.status().code() == 200) {
                trace = new Gson().fromJson(
                    response.contentUtf8(), new TypeToken<ArrayList<Span>>() {
                    }.getType()
                );
            }
            DebuggingZipkinQueryTraceRsp result = new DebuggingZipkinQueryTraceRsp(
                trace, transformTrace(
                traceContext.getExecTrace())
            );
            return transToYAMLStringZipkin(result);
        } finally {
            traceContext.stopTrace();
            DebuggingTraceContext.TRACE_CONTEXT.remove();
        }
    }

    /**
     * The TraceQL {@code /otlp/api/search} query with its execution trace. {@code q} is a TraceQL expression,
     * {@code start} and {@code end} are epoch seconds, {@code minDuration} and {@code maxDuration} TraceQL durations.
     */
    @SneakyThrows
    @Get("/debugging/query/otlp/api/search")
    public String queryOTLPTraces(@Param("q") Optional<String> q,
                                  @Param("tags") Optional<String> tags,
                                  @Param("minDuration") Optional<String> minDuration,
                                  @Param("maxDuration") Optional<String> maxDuration,
                                  @Param("limit") Optional<Integer> limit,
                                  @Param("start") Optional<Long> start,
                                  @Param("end") Optional<Long> end,
                                  @Param("coldStage") Optional<Boolean> coldStage) {
        final String condition = "q: " + q.orElse(null) +
            ", tags: " + tags.orElse(null) +
            ", minDuration: " + minDuration.orElse(null) +
            ", maxDuration: " + maxDuration.orElse(null) +
            ", limit: " + limit.orElse(null) +
            ", start: " + start.orElse(null) +
            ", end: " + end.orElse(null) +
            ", coldStage: " + coldStage.orElse(null);
        DebuggingTraceContext traceContext = new DebuggingTraceContext(condition, true, false);
        DebuggingTraceContext.TRACE_CONTEXT.set(traceContext);
        try {
            AggregatedHttpResponse response = otlpTraceQLApiHandler.search(
                q, tags, minDuration, maxDuration, limit, start, end, Optional.empty(), coldStage
            ).aggregate().join();
            DebuggingOTLPQueryTracesRsp result = new DebuggingOTLPQueryTracesRsp(
                jsonField(response, "traces"), transformTrace(traceContext.getExecTrace()));
            return transToYAMLString(result);
        } finally {
            traceContext.stopTrace();
            DebuggingTraceContext.TRACE_CONTEXT.remove();
        }
    }

    /**
     * The TraceQL {@code /otlp/api/v2/traces/{traceId}} query with its execution trace. Only BanyanDB can query
     * the trace in the cold stage, which needs {@code start} and {@code end} in epoch seconds.
     */
    @SneakyThrows
    @Get("/debugging/query/otlp/api/v2/trace")
    public String getOTLPTraceById(@Param("traceId") String traceId,
                                   @Param("start") Optional<Long> start,
                                   @Param("end") Optional<Long> end,
                                   @Param("coldStage") Optional<Boolean> coldStage) {
        final String condition = "traceId: " + traceId +
            ", start: " + start.orElse(null) +
            ", end: " + end.orElse(null) +
            ", coldStage: " + coldStage.orElse(null);
        DebuggingTraceContext traceContext = new DebuggingTraceContext(condition, true, false);
        DebuggingTraceContext.TRACE_CONTEXT.set(traceContext);
        try {
            AggregatedHttpResponse response = otlpTraceQLApiHandler.queryTrace(
                traceId, start, end, coldStage, Optional.of(MediaType.JSON.toString())
            ).aggregate().join();
            DebuggingOTLPQueryTraceRsp result = new DebuggingOTLPQueryTraceRsp(
                jsonField(response, "trace"), transformTrace(traceContext.getExecTrace()));
            return transToYAMLString(result);
        } finally {
            traceContext.stopTrace();
            DebuggingTraceContext.TRACE_CONTEXT.remove();
        }
    }

    /**
     * The named field of a 200 JSON response; the whole body otherwise, so an error message stays visible.
     */
    private static JsonNode jsonField(final AggregatedHttpResponse response, final String field) throws IOException {
        final JsonNode body = new ObjectMapper().readTree(response.contentUtf8());
        if (response.status().code() == 200 && body != null && body.has(field)) {
            return body.get(field);
        }
        return body;
    }

    @SneakyThrows
    @Get("/debugging/query/topology/getGlobalTopology")
    public String getGlobalTopology(@Param("startTime") String startTime,
                                    @Param("endTime") String endTime,
                                    @Param("step") String step,
                                    @Param("coldStage") Optional<Boolean> coldStage,
                                    @Param("serviceLayer") Optional<String> serviceLayer) {
        Duration duration = new Duration();
        duration.setStart(startTime);
        duration.setEnd(endTime);
        duration.setStep(Step.valueOf(step));
        coldStage.ifPresent(duration::setColdStage);
        Topology topology = topologyQuery.getGlobalTopology(duration, serviceLayer.orElse(null), true).join();
        DebuggingQueryServiceTopologyRsp result = new DebuggingQueryServiceTopologyRsp(
            topology.getNodes(), topology.getCalls(), transformTrace(topology.getDebuggingTrace()));
        return transToYAMLString(result);
    }

    @SneakyThrows
    @Get("/debugging/query/topology/getServicesTopology")
    public String getServicesTopology(@Param("startTime") String startTime,
                                      @Param("endTime") String endTime,
                                      @Param("step") String step,
                                      @Param("coldStage") Optional<Boolean> coldStage,
                                      @Param("serviceLayer") Optional<String> serviceLayer,
                                      @Param("services") String services) {
        Duration duration = new Duration();
        duration.setStart(startTime);
        duration.setEnd(endTime);
        duration.setStep(Step.valueOf(step));
        coldStage.ifPresent(duration::setColdStage);
        // default to true if serviceLayer is not provided
        final boolean isNormal = serviceLayer.map(s -> Layer.nameOf(s).isNormal()).orElse(true);
        List<String> ids = Arrays.stream(services.split(Const.COMMA))
                                 .map(name -> IDManager.ServiceID.buildId(name, isNormal))
                                 .collect(Collectors.toList());
        Topology topology = topologyQuery.getServicesTopology(ids, duration, true).join();
        DebuggingQueryServiceTopologyRsp result = new DebuggingQueryServiceTopologyRsp(
            topology.getNodes(), topology.getCalls(), transformTrace(topology.getDebuggingTrace()));
        return transToYAMLString(result);
    }

    @SneakyThrows
    @Get("/debugging/query/topology/getServiceInstanceTopology")
    public String getServiceInstanceTopology(@Param("startTime") String startTime,
                                             @Param("endTime") String endTime,
                                             @Param("step") String step,
                                             @Param("coldStage") Optional<Boolean> coldStage,
                                             @Param("clientService") String clientService,
                                             @Param("serverService") String serverService,
                                             @Param("clientServiceLayer") Optional<String> clientServiceLayer,
                                             @Param("serverServiceLayer") Optional<String> serverServiceLayer) {
        Duration duration = new Duration();
        duration.setStart(startTime);
        duration.setEnd(endTime);
        duration.setStep(Step.valueOf(step));
        coldStage.ifPresent(duration::setColdStage);
        String clientServiceId = IDManager.ServiceID.buildId(
            clientService, clientServiceLayer.map(s -> Layer.nameOf(s).isNormal()).orElse(true));
        String serverServiceId = IDManager.ServiceID.buildId(
            serverService, serverServiceLayer.map(s -> Layer.nameOf(s).isNormal()).orElse(true));
        ServiceInstanceTopology topology = topologyQuery.getServiceInstanceTopology(
            clientServiceId, serverServiceId, duration, true).join();
        DebuggingQueryInstanceTopologyRsp result = new DebuggingQueryInstanceTopologyRsp(
            topology.getNodes(), topology.getCalls(), transformTrace(topology.getDebuggingTrace()));
        return transToYAMLString(result);
    }

    @SneakyThrows
    @Get("/debugging/query/topology/getEndpointDependencies")
    public String getEndpointDependencies(@Param("startTime") String startTime,
                                          @Param("endTime") String endTime,
                                          @Param("step") String step,
                                          @Param("coldStage") Optional<Boolean> coldStage,
                                          @Param("service") String service,
                                          @Param("serviceLayer") Optional<String> serviceLayer,
                                          @Param("endpoint") String endpoint) {
        Duration duration = new Duration();
        duration.setStart(startTime);
        duration.setEnd(endTime);
        duration.setStep(Step.valueOf(step));
        coldStage.ifPresent(duration::setColdStage);
        String endpointId = IDManager.EndpointID.buildId(
            IDManager.ServiceID.buildId(service, serviceLayer.map(s -> Layer.nameOf(s).isNormal()).orElse(true)),
            endpoint
        );
        EndpointTopology topology = topologyQuery.getEndpointDependencies(endpointId, duration, true).join();
        DebuggingQueryEndpointTopologyRsp result = new DebuggingQueryEndpointTopologyRsp(
            topology.getNodes(), topology.getCalls(), transformTrace(topology.getDebuggingTrace()));
        return transToYAMLString(result);
    }

    @SneakyThrows
    @Get("/debugging/query/topology/getProcessTopology")
    public String getProcessTopology(@Param("startTime") String startTime,
                                     @Param("endTime") String endTime,
                                     @Param("step") String step,
                                     @Param("coldStage") Optional<Boolean> coldStage,
                                     @Param("service") String service,
                                     @Param("serviceLayer") Optional<String> serviceLayer,
                                     @Param("instance") String process) {
        Duration duration = new Duration();
        duration.setStart(startTime);
        duration.setEnd(endTime);
        duration.setStep(Step.valueOf(step));
        coldStage.ifPresent(duration::setColdStage);
        String instanceId = IDManager.ServiceInstanceID.buildId(
            IDManager.ServiceID.buildId(service, serviceLayer.map(s -> Layer.nameOf(s).isNormal()).orElse(true)),
            process
        );
        ProcessTopology topology = topologyQuery.getProcessTopology(instanceId, duration, true).join();
        DebuggingQueryProcessTopologyRsp result = new DebuggingQueryProcessTopologyRsp(
            topology.getNodes(), topology.getCalls(), transformTrace(topology.getDebuggingTrace()));
        return transToYAMLString(result);
    }

    @SneakyThrows
    @Get("/debugging/query/log/queryLogs")
    public String queryLogs(@Param("service") Optional<String> service,
                            @Param("serviceLayer") Optional<String> serviceLayer,
                            @Param("serviceInstance") Optional<String> serviceInstance,
                            @Param("endpoint") Optional<String> endpoint,
                            @Param("startTime") Optional<String> startTime,
                            @Param("endTime") Optional<String> endTime,
                            @Param("step") Optional<String> step,
                            @Param("coldStage") Optional<Boolean> coldStage,
                            @Param("traceId") Optional<String> traceId,
                            @Param("segmentId") Optional<String> segmentId,
                            @Param("spanId") Optional<Integer> spanId,
                            @Param("otlpSpanId") Optional<String> otlpSpanId,
                            @Param("tags") Optional<String> tags,
                            @Param("pageNum") int pageNum,
                            @Param("pageSize") int pageSize,
                            @Param("keywordsOfContent") Optional<String> keywordsOfContent,
                            @Param("excludingKeywordsOfContent") Optional<String> excludingKeywordsOfContent,
                            @Param("queryOrder") Optional<String> queryOrder) {
        LogQueryCondition condition = new LogQueryCondition();
        condition.setPaging(new Pagination(pageNum, pageSize));
        if (traceId.isEmpty() && (segmentId.isPresent() || spanId.isPresent() || otlpSpanId.isPresent())) {
            return "traceId is required with segmentId, spanId or otlpSpanId";
        }
        if (traceId.isPresent()) {
            TraceScopeCondition traceScopeCondition = new TraceScopeCondition();
            traceScopeCondition.setTraceId(traceId.get());
            segmentId.ifPresent(traceScopeCondition::setSegmentId);
            spanId.ifPresent(traceScopeCondition::setSpanId);
            otlpSpanId.ifPresent(traceScopeCondition::setOtlpSpanId);
            condition.setRelatedTrace(traceScopeCondition);
        } else {
            if (startTime.isEmpty() || endTime.isEmpty() || step.isEmpty()) {
                return "startTime, endTime and step are required";
            }
            Duration duration = new Duration();
            duration.setStart(startTime.get());
            duration.setEnd(endTime.get());
            duration.setStep(Step.valueOf(step.get()));
            coldStage.ifPresent(duration::setColdStage);
            condition.setQueryDuration(duration);
        }
        final boolean isNormal = serviceLayer.map(s -> Layer.nameOf(s).isNormal()).orElse(true);
        requireServiceForInstanceAndEndpoint(service, serviceInstance, endpoint);
        Optional<String> serviceId = service.map(
            name -> IDManager.ServiceID.buildId(name, isNormal));
        Optional<String> serviceInstanceId = serviceInstance.map(
            name -> IDManager.ServiceInstanceID.buildId(serviceId.get(), name));
        Optional<String> endpointId = endpoint.map(name -> IDManager.EndpointID.buildId(serviceId.get(), name));
        serviceId.ifPresent(condition::setServiceId);
        serviceInstanceId.ifPresent(condition::setServiceInstanceId);
        endpointId.ifPresent(condition::setEndpointId);
        tags.ifPresent(ts -> condition.setTags(parseTags(ts)));
        queryOrder.ifPresent(s -> condition.setQueryOrder(Order.valueOf(s)));
        keywordsOfContent.ifPresent(
            k -> condition.setKeywordsOfContent(Arrays.stream(k.split(Const.COMMA)).collect(Collectors.toList())));
        excludingKeywordsOfContent.ifPresent(e -> condition.setExcludingKeywordsOfContent(
            Arrays.stream(e.split(Const.COMMA)).collect(Collectors.toList())));

        Logs logs = logQuery.queryLogs(condition, true).join();
        DebuggingQueryLogsRsp result = new DebuggingQueryLogsRsp(
            logs.getLogs(), logs.getErrorReason(), transformTrace(logs.getDebuggingTrace()));
        return transToYAMLString(result);
    }

    private static void requireServiceForInstanceAndEndpoint(final Optional<String> service,
                                                             final Optional<String> serviceInstance,
                                                             final Optional<String> endpoint) {
        if (!service.isPresent() && (serviceInstance.isPresent() || endpoint.isPresent())) {
            throw new IllegalArgumentException(
                "service is required when serviceInstance or endpoint is specified");
        }
    }

    private static List<Tag> parseTags(final String tags) {
        final List<Tag> tagList = new ArrayList<>();
        if (tags.trim().isEmpty()) {
            return tagList;
        }
        for (final String t : tags.split(Const.COMMA)) {
            final String[] tagArr = t.split(Const.EQUAL, 2);
            if (tagArr.length != 2 || tagArr[0].trim().isEmpty() || tagArr[1].trim().isEmpty()) {
                throw new IllegalArgumentException("Invalid tag format: " + t + ", expected key=value");
            }
            final Tag tag = new Tag();
            tag.setKey(tagArr[0].trim());
            tag.setValue(tagArr[1].trim());
            tagList.add(tag);
        }
        return tagList;
    }

    private DebuggingTraceRsp transformTrace(DebuggingTrace trace) {
        Map<Integer, DebuggingSpanRsp> spanMap = trace.getSpans().stream()
                                                      .collect(Collectors.toMap(
                                                          DebuggingSpan::getSpanId,
                                                          this::transformSpan
                                                      ));
        trace.getSpans().forEach(span -> {
            if (span.getParentSpanId() != -1) {
                DebuggingSpanRsp parentSpan = spanMap.get(span.getParentSpanId());
                parentSpan.getChildSpans().add(spanMap.get(span.getSpanId()));
            }
        });

        return new DebuggingTraceRsp(
            trace.getTraceId(), trace.getCondition(), trace.getStartTime(), trace.getEndTime(), trace.getDuration(),
            spanMap.get(0)
        );
    }

    private DebuggingSpanRsp transformSpan(DebuggingSpan span) {
        return new DebuggingSpanRsp(
            span.getSpanId(), span.getParentSpanId(), span.getOperation(), span.getStartTime(), span.getEndTime(),
            span.getDuration(), span.getMsg(), span.getError()
        );
    }

    private String transToYAMLString(Object obj) {
        YAMLFactory yamlFactory = new YAMLFactory();
        ObjectMapper mapper = new ObjectMapper(yamlFactory);
        try {
            return mapper.writeValueAsString(obj);
        } catch (Exception e) {
            log.error("Failed to convert object to YAML String", e);
            return "Failed to convert object to YAML String";
        }
    }

    private String transToYAMLStringZipkin(Object obj) {
        YAMLFactory yamlFactory = new YAMLFactory();
        ObjectMapper mapper = new ObjectMapper(yamlFactory).configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false)
                                                           .setVisibility(
                                                               PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY);
        try {
            return mapper.writeValueAsString(obj);
        } catch (Exception e) {
            log.error("Failed to convert object to YAML String", e);
            return "Failed to convert object to YAML String";
        }
    }
}
