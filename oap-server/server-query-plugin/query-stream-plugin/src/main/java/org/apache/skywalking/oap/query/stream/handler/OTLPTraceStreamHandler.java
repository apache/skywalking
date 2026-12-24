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

package org.apache.skywalking.oap.query.stream.handler;

import com.linecorp.armeria.common.AggregatedHttpRequest;
import com.linecorp.armeria.common.HttpResponse;
import com.linecorp.armeria.common.HttpStatus;
import com.linecorp.armeria.server.ServiceRequestContext;
import com.linecorp.armeria.server.annotation.Blocking;
import com.linecorp.armeria.server.annotation.Post;
import lombok.RequiredArgsConstructor;
import org.apache.skywalking.oap.query.traceql.converter.OTLPSpanMatcher;
import org.apache.skywalking.oap.query.traceql.converter.OTLPTraceAssembler;
import org.apache.skywalking.oap.query.traceql.converter.OTLPTraceQLCondition;
import org.apache.skywalking.oap.query.traceql.rt.TraceQLParseResult;
import org.apache.skywalking.oap.query.traceql.rt.TraceQLQueryParser;
import org.apache.skywalking.oap.server.core.config.ConfigService;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.query.OTLPTraceQueryService;
import org.apache.skywalking.oap.server.core.query.input.OTLPTraceQueryCondition;
import org.apache.skywalking.oap.server.library.util.StringUtil;

/**
 * {@code POST /query/stream/otlp-traces}: the traces the TraceQL search {@code GET /otlp/api/search} returns for the same
 * condition, on the storages that can stream them.
 */
@RequiredArgsConstructor
public class OTLPTraceStreamHandler {
    private final StreamResponder responder;
    private final OTLPTraceQueryService traceQueryService;
    private final NamingControl namingControl;
    private final ConfigService configService;

    /**
     * Blocking, because parsing a long TraceQL expression would hold up the other requests of the event loop.
     */
    @Blocking
    @Post("/query/stream/otlp-traces")
    public HttpResponse traces(final ServiceRequestContext ctx, final AggregatedHttpRequest request) {
        final int spansPerSpanSet;
        final OTLPTraceQueryCondition condition;
        try {
            final StreamRequest<OTLPTraceStreamCondition> body =
                StreamJson.readRequest(request.content().array(), OTLPTraceStreamCondition.class);
            if (body.isFollow()) {
                throw new BadStreamRequestException("traces cannot be followed");
            }
            validate(body.getCondition());
            spansPerSpanSet = body.getCondition().getSpansPerSpanSet();
            condition = toQueryCondition(body.getCondition());
        } catch (BadStreamRequestException e) {
            return StreamResponse.problem(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        final OTLPSpanMatcher matcher =
            new OTLPSpanMatcher(condition, namingControl, configService.getOtlpSpanCompactTagKeys());
        return responder.respond(
            ctx, "otlp-traces", "otlpTrace", false,
            options -> traceQueryService
                .streamTraces(condition, options)
                .map(trace -> OTLPTraceAssembler.toStreamedTrace(trace.getSpans(), matcher, spansPerSpanSet)));
    }

    private static void validate(final OTLPTraceStreamCondition condition) throws BadStreamRequestException {
        if (condition.getQueryDuration() == null) {
            throw new BadStreamRequestException("condition.queryDuration is required");
        }
        DurationValidator.validate("queryDuration", condition.getQueryDuration());
        // The storage takes a range without a positive start as no range at all.
        if (condition.getQueryDuration().getStartTimestamp() <= 0) {
            throw new BadStreamRequestException("condition.queryDuration has to start after 1970-01-01");
        }
        if (condition.getQueryOrder() == null) {
            throw new BadStreamRequestException("condition.queryOrder is either BY_START_TIME or BY_DURATION");
        }
        if (condition.getLimit() <= 0) {
            throw new BadStreamRequestException("condition.limit is required, and is greater than 0");
        }
        if (condition.getSpansPerSpanSet() <= 0) {
            throw new BadStreamRequestException("condition.spansPerSpanSet has to be greater than 0");
        }
    }

    private static OTLPTraceQueryCondition toQueryCondition(
        final OTLPTraceStreamCondition requested) throws BadStreamRequestException {
        final OTLPTraceQueryCondition condition = new OTLPTraceQueryCondition();
        condition.setQueryDuration(requested.getQueryDuration());
        condition.setQueryOrder(requested.getQueryOrder());
        condition.setLimit(requested.getLimit());
        if (StringUtil.isEmpty(requested.getQuery())) {
            return condition;
        }
        final TraceQLParseResult parsed = TraceQLQueryParser.extractParams(requested.getQuery());
        if (parsed.hasError()) {
            throw new BadStreamRequestException("condition.query is not supported: " + parsed.getErrorInfo());
        }
        try {
            OTLPTraceQLCondition.apply(parsed.getParams(), condition);
        } catch (IllegalArgumentException e) {
            throw new BadStreamRequestException("condition.query is not supported: " + e.getMessage());
        }
        return condition;
    }
}
