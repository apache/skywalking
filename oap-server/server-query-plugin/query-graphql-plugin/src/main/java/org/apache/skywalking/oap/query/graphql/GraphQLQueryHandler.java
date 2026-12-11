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

package org.apache.skywalking.oap.query.graphql;

import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.telemetry.TelemetryModule;
import org.apache.skywalking.oap.server.telemetry.api.CounterMetrics;
import org.apache.skywalking.oap.server.telemetry.api.HistogramMetrics;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.api.MetricsTag;

import com.linecorp.armeria.common.AggregatedHttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.logging.RequestLogProperty;
import com.linecorp.armeria.common.util.TimeoutMode;
import com.linecorp.armeria.server.RequestTimeoutException;
import com.linecorp.armeria.server.ServiceRequestContext;
import com.linecorp.armeria.server.annotation.Post;
import com.linecorp.armeria.server.graphql.GraphqlService;

import graphql.ExecutionResult;
import graphql.analysis.MaxQueryComplexityInstrumentation;
import graphql.execution.AbortExecutionException;
import graphql.execution.instrumentation.Instrumentation;
import graphql.execution.instrumentation.InstrumentationContext;
import graphql.execution.instrumentation.InstrumentationState;
import graphql.execution.instrumentation.SimpleInstrumentationContext;
import graphql.execution.instrumentation.parameters.InstrumentationExecutionParameters;
import graphql.schema.GraphQLSchema;
import java.util.concurrent.TimeUnit;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class GraphQLQueryHandler {
    private final ModuleManager moduleManager;
    private final GraphqlService graphqlService;
    private final long queryTimeoutMillis;

    @Getter(lazy = true)
    private final HistogramMetrics queryHistogram =
        moduleManager.find(TelemetryModule.NAME)
                     .provider()
                     .getService(MetricsCreator.class)
                     .createHistogramMetric(
                            "graphql_query_latency", 
                            "The processing latency of graphql query",
                            MetricsTag.EMPTY_KEY,
                            MetricsTag.EMPTY_VALUE);
    @Getter(lazy = true)
    private final CounterMetrics errorCount =
        moduleManager.find(TelemetryModule.NAME)
                     .provider()
                     .getService(MetricsCreator.class)
                     .createCounter(
                             "graphql_query_error_count",
                             "The error count of graphql query",
                             MetricsTag.EMPTY_KEY,
                             MetricsTag.EMPTY_VALUE);

    public GraphQLQueryHandler(
        final ModuleManager moduleManager,
        final GraphQLQueryConfig config,
        final GraphQLSchema schema) {
        final int allowedComplexity = config.getMaxQueryComplexity();

        this.moduleManager = moduleManager;
        this.queryTimeoutMillis = config.getQueryTimeout();

        graphqlService =
            GraphqlService
                .builder()
                .schema(schema)
                // The handler runs on the event loop; without this, GraphqlService runs the query there too.
                .useBlockingTaskExecutor(true)
                .instrumentation(new SkipTimedOutQueries(), new MaxQueryComplexityInstrumentation(allowedComplexity, info -> {
                    log.warn(
                        "Aborting query because it's too complex, maximum allowed is [{}] but was [{}]",
                        allowedComplexity,
                        info.getComplexity());
                    return true;
                }))
                .build();
    }

    @Post("/graphql")
    public HttpResponse graphql(
        final ServiceRequestContext ctx,
        final AggregatedHttpRequest req) throws Exception {
        // The body is received under the server's request timeout. Then a positive queryTimeout replaces it,
        // counted from the start of the request as the server's timeout is; 0 removes it; a negative value keeps it.
        if (queryTimeoutMillis == 0) {
            ctx.clearRequestTimeout();
        } else if (queryTimeoutMillis > 0) {
            ctx.setRequestTimeoutMillis(TimeoutMode.SET_FROM_START, queryTimeoutMillis);
        }
        // GraphqlService hands the query to the blocking executor without checking whether the request has timed
        // out, so a body that finished after the deadline would still run its query.
        if (deadlinePassed(ctx)) {
            ctx.timeoutNow();
            return HttpResponse.ofFailure(RequestTimeoutException.get());
        }
        try (final var ignored = getQueryHistogram().createTimer()) {
            return graphqlService.serve(ctx, req.toHttpRequest());
        } catch (Exception e) {
            getErrorCount().inc();
            throw e;
        }
    }

    /**
     * A query waits for a free blocking thread, and GraphqlService runs it once it gets one whether or not its
     * request has timed out in the meantime; skip it before parsing.
     */
    private static final class SkipTimedOutQueries implements Instrumentation {
        @Override
        public InstrumentationContext<ExecutionResult> beginExecution(
            final InstrumentationExecutionParameters parameters,
            final InstrumentationState state) {
            final ServiceRequestContext ctx = ServiceRequestContext.currentOrNull();
            if (ctx == null) {
                return SimpleInstrumentationContext.noOp();
            }
            // Armeria's timer can fire a little after deadlinePassed turns true; time out now so the client gets
            // the timeout response rather than this abort as a 200 with errors.
            if (deadlinePassed(ctx)) {
                ctx.timeoutNow();
            }
            if (ctx.isCancelled()) {
                throw new AbortExecutionException("The request timed out before its query started");
            }
            return SimpleInstrumentationContext.noOp();
        }
    }

    private static boolean deadlinePassed(final ServiceRequestContext ctx) {
        final long timeoutMillis = ctx.requestTimeoutMillis();
        if (timeoutMillis <= 0) {
            return false;
        }
        final long startNanos = ctx.log().ensureAvailable(RequestLogProperty.REQUEST_START_TIME).requestStartTimeNanos();
        return System.nanoTime() - startNanos >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    }
}
