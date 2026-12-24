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
import com.linecorp.armeria.server.annotation.Post;
import javax.annotation.Nullable;
import lombok.RequiredArgsConstructor;
import org.apache.skywalking.oap.server.core.UnexpectedException;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.Tag;
import org.apache.skywalking.oap.server.core.query.TraceQueryService;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.input.TraceQueryCondition;
import org.apache.skywalking.oap.server.library.util.StringUtil;

/**
 * {@code POST /query/stream/traces}: the traces the GraphQL {@code queryTraces} returns for the same condition, on the
 * storages that have it.
 */
@RequiredArgsConstructor
public class TraceStreamHandler {
    private final StreamResponder responder;
    private final TraceQueryService traceQueryService;

    @Post("/query/stream/traces")
    public HttpResponse traces(final ServiceRequestContext ctx, final AggregatedHttpRequest request) {
        final TraceQueryCondition condition;
        try {
            final StreamRequest<TraceQueryCondition> body =
                StreamJson.readRequest(request.content().array(), TraceQueryCondition.class);
            if (body.isFollow()) {
                throw new BadStreamRequestException("traces cannot be followed");
            }
            condition = body.getCondition();
            validate(condition);
        } catch (BadStreamRequestException e) {
            return StreamResponse.problem(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        return responder.respond(
            ctx, "traces", "trace", options -> traceQueryService.streamTraces(condition, options));
    }

    /**
     * Require what the GraphQL input requires. Its schema enforces that there, and {@code TraceQueryV2} the time range.
     */
    private static void validate(final TraceQueryCondition condition) throws BadStreamRequestException {
        if (condition.getTraceState() == null) {
            throw new BadStreamRequestException("condition.traceState is required");
        }
        if (condition.getQueryOrder() == null) {
            throw new BadStreamRequestException("condition.queryOrder is required");
        }
        if (condition.getPaging() == null || condition.getPaging().getPageSize() <= 0) {
            throw new BadStreamRequestException("condition.paging is required, with a pageSize greater than 0");
        }
        if (condition.getPaging().getPageNum() < 0) {
            throw new BadStreamRequestException("condition.paging.pageNum starts at 1");
        }
        // PaginationUtils multiplies as int, so a page beyond it would silently be another one.
        if ((long) condition.getPaging().getPageNum() * condition.getPaging().getPageSize() > Integer.MAX_VALUE) {
            throw new BadStreamRequestException("condition.paging is past the last row a query can reach");
        }
        validateIds(condition.getServiceInstanceId(), condition.getEndpointId());
        if (condition.getTags() != null) {
            for (final Tag tag : condition.getTags()) {
                if (tag == null || tag.getKey() == null) {
                    throw new BadStreamRequestException("condition.tags needs a key in each tag");
                }
            }
        }
        final Duration duration = condition.getQueryDuration();
        if (duration == null) {
            if (StringUtil.isBlank(condition.getTraceId())) {
                throw new BadStreamRequestException("condition needs either queryDuration or traceId");
            }
            return;
        }
        if (duration.getStart() == null || duration.getEnd() == null || duration.getStep() == null) {
            throw new BadStreamRequestException("condition.queryDuration needs start, end and step");
        }
        try {
            // The storage takes a range without a positive start as no range at all.
            if (duration.getStartTimestamp() <= 0) {
                throw new BadStreamRequestException("condition.queryDuration has to start after 1970-01-01");
            }
            // The end timestamp is that of the step after the end.
            if (duration.getStartTimestamp() >= duration.getEndTimestamp()) {
                throw new BadStreamRequestException("condition.queryDuration ends before it starts");
            }
        } catch (IllegalArgumentException | UnexpectedException e) {
            throw new BadStreamRequestException("condition.queryDuration is not valid: " + e.getMessage());
        }
    }

    /**
     * The storage takes the service out of these IDs, which fails the query when they are not valid.
     */
    private static void validateIds(@Nullable final String serviceInstanceId,
                                    @Nullable final String endpointId) throws BadStreamRequestException {
        if (StringUtil.isNotEmpty(serviceInstanceId)) {
            try {
                IDManager.ServiceInstanceID.analysisId(serviceInstanceId);
            } catch (IllegalArgumentException | UnexpectedException e) {
                throw new BadStreamRequestException("condition.serviceInstanceId is not the ID of a service instance");
            }
        }
        if (StringUtil.isNotEmpty(endpointId)) {
            try {
                IDManager.EndpointID.analysisId(endpointId);
            } catch (IllegalArgumentException | UnexpectedException e) {
                throw new BadStreamRequestException("condition.endpointId is not the ID of an endpoint");
            }
        }
    }
}
