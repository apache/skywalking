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

import io.opentelemetry.proto.trace.v1.Status;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.skywalking.oap.query.traceql.handler.TraceQLApiHandler;
import org.apache.skywalking.oap.query.traceql.rt.TraceQLQueryParams;
import org.apache.skywalking.oap.server.core.analysis.manual.searchtag.Tag;
import org.apache.skywalking.oap.server.core.otlp.OTLPSpanRecord;
import org.apache.skywalking.oap.server.core.query.input.OTLPTraceQueryCondition;
import org.apache.skywalking.oap.server.library.util.StringUtil;

/**
 * TraceQL as a condition on natively stored OTLP spans, the same for the Tempo search and for the stream of traces.
 */
public final class OTLPTraceQLCondition {
    /**
     * TraceQL spellings of the OTLP span kinds, in enum-number order.
     */
    public static final List<String> KINDS = List.of(
        "unspecified", "internal", "server", "client", "producer", "consumer");
    private static final String UNSET = "unset";
    /**
     * TraceQL spellings of the OTLP span status codes.
     */
    public static final List<String> STATUSES = List.of(TraceQLApiHandler.ERROR, TraceQLApiHandler.OK, UNSET);

    private OTLPTraceQLCondition() {
    }

    /**
     * TraceQL onto the index columns, with no attribute renaming: the named fields go to their columns, every
     * other {@code span.x}, {@code resource.x} or unscoped {@code x} becomes an equality condition on the
     * {@code key=value} index, as on the Zipkin datasource.
     *
     * @param params    what the TraceQL parser extracted
     * @param condition the condition to add them to
     * @throws IllegalArgumentException if the status or the kind is not one of OTLP
     */
    public static void apply(final TraceQLQueryParams params, final OTLPTraceQueryCondition condition) {
        if (isValue(params.getServiceName())) {
            condition.setServiceName(params.getServiceName());
        }
        if (isValue(params.getRemoteServiceName())) {
            condition.setPeerService(params.getRemoteServiceName());
        }
        if (isValue(params.getServiceInstance())) {
            condition.setServiceInstance(params.getServiceInstance());
        }
        if (isValue(params.getSpanName())) {
            condition.setSpanName(params.getSpanName());
        }
        if (params.getMinDuration() != null) {
            condition.setMinDurationNanos(params.getMinDuration() * 1000L);
        }
        if (params.getMaxDuration() != null) {
            condition.setMaxDurationNanos(params.getMaxDuration() * 1000L);
        }
        if (StringUtil.isNotBlank(params.getStatus())) {
            condition.setStatusCode(statusCode(params.getStatus()));
        }
        if (StringUtil.isNotBlank(params.getKind())) {
            condition.setKind(kind(params.getKind()));
        }
        if (StringUtil.isNotBlank(params.getHttpStatusCode())) {
            condition.getTags().add(new Tag(TraceQLApiHandler.HTTP_STATUS_CODE, params.getHttpStatusCode()));
        }
        for (final Map.Entry<String, String> tag : params.getTags().entrySet()) {
            // the column-backed keys are matched without their scope, every other key keeps it for the tag index
            switch (unscoped(tag.getKey())) {
                case OTLPTraceAssembler.OTEL_SCOPE_NAME:
                    condition.setScopeName(tag.getValue());
                    break;
                case TraceQLApiHandler.SERVICE_INSTANCE_ID:
                    condition.setServiceInstance(tag.getValue());
                    break;
                case OTLPSpanRecord.PEER_SERVICE_ATTRIBUTE:
                    condition.setPeerService(tag.getValue());
                    break;
                default:
                    condition.getTags().add(new Tag(tag.getKey(), tag.getValue()));
            }
        }
    }

    private static boolean isValue(final String value) {
        return StringUtil.isNotBlank(value) && !TraceQLApiHandler.ALL.equals(value);
    }

    private static String unscoped(final String key) {
        if (key.startsWith(OTLPSpanRecord.SPAN_TAG_PREFIX)) {
            return key.substring(OTLPSpanRecord.SPAN_TAG_PREFIX.length());
        }
        if (key.startsWith(OTLPSpanRecord.RESOURCE_TAG_PREFIX)) {
            return key.substring(OTLPSpanRecord.RESOURCE_TAG_PREFIX.length());
        }
        return key;
    }

    private static int statusCode(final String status) {
        switch (status.toLowerCase(Locale.ROOT)) {
            case TraceQLApiHandler.ERROR:
                return Status.StatusCode.STATUS_CODE_ERROR.getNumber();
            case TraceQLApiHandler.OK:
                return Status.StatusCode.STATUS_CODE_OK.getNumber();
            case UNSET:
                return Status.StatusCode.STATUS_CODE_UNSET.getNumber();
            default:
                throw new IllegalArgumentException("Unsupported status: " + status + ", expected error, ok or unset.");
        }
    }

    private static int kind(final String kind) {
        final int number = KINDS.indexOf(kind.toLowerCase(Locale.ROOT));
        if (number < 0) {
            throw new IllegalArgumentException("Unsupported kind: " + kind + ", expected one of " + KINDS + ".");
        }
        return number;
    }
}
