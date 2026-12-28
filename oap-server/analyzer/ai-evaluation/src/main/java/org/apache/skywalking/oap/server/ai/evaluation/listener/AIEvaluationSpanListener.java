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

package org.apache.skywalking.oap.server.ai.evaluation.listener;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.apache.skywalking.oap.server.ai.evaluation.AIEvaluationModule;
import org.apache.skywalking.oap.server.ai.evaluation.context.AIEvaluationContext;
import org.apache.skywalking.oap.server.ai.evaluation.service.IAIEvaluationService;
import org.apache.skywalking.oap.server.core.trace.SpanListener;
import org.apache.skywalking.oap.server.core.trace.SpanListenerResult;
import org.apache.skywalking.oap.server.core.query.enumeration.GenAITraceRefType;
import org.apache.skywalking.oap.server.core.zipkin.source.ZipkinSpan;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.util.StringUtil;
import org.apache.skywalking.oap.server.library.util.genai.GenAIContextResolver;
import org.apache.skywalking.oap.server.library.util.genai.GenAISemanticAttributes;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Samples the GenAI spans of Zipkin traces for evaluation, OTLP spans the receiver stores as Zipkin spans included.
 * The TAL rules sample the others: {@code otlp-ai-evaluation} the natively stored OTLP spans, and
 * {@code native-ai-evaluation} the segments SkyWalking agents send.
 */
public class AIEvaluationSpanListener implements SpanListener {
    private static final String ERROR_TAG = "error";
    private static final long MILLIS_PER_MICRO = 1_000L;
    private static final String[] REQUIRED_TAG_KEYS = new String[]{
            GenAISemanticAttributes.RESPONSE_MODEL,
            GenAISemanticAttributes.PROVIDER_NAME,
            GenAISemanticAttributes.SYSTEM_NAME,
            GenAISemanticAttributes.OPERATION_NAME,
            GenAISemanticAttributes.INPUT_MESSAGES,
            GenAISemanticAttributes.OUTPUT_MESSAGES,
            ERROR_TAG
    };

    private IAIEvaluationService evaluationService;

    @Override
    public String[] requiredModules() {
        return new String[]{
                AIEvaluationModule.NAME
        };
    }

    @Override
    public void init(final ModuleManager moduleManager) {
        evaluationService = moduleManager.find(AIEvaluationModule.NAME)
                .provider()
                .getService(IAIEvaluationService.class);
    }

    @Override
    public SpanListenerResult onZipkinSpan(final ZipkinSpan span) {
        final Map<String, String> tags = toRequiredTagMap(span.getTags());
        if (!isGenAISpan(tags)) {
            return SpanListenerResult.CONTINUE;
        }
        if (!shouldSample(span.getTraceId())) {
            return SpanListenerResult.CONTINUE;
        }
        final GenAIContextResolver.Result genAIContext = GenAIContextResolver.resolve(tags);
        evaluationService.sample(AIEvaluationContext.builder()
                .traceId(span.getTraceId())
                .traceRefType(GenAITraceRefType.ZIPKIN)
                .spanId(span.getSpanId())
                .zipkinReportingSide(reportingSide(span))
                .serviceName(span.getLocalEndpointServiceName())
                .operationName(span.getName())
                .providerName(genAIContext.getProviderName())
                .modelName(genAIContext.getModelName())
                .startTimeMillis(span.getTimestampMillis())
                .endTimeMillis(span.getTimestampMillis() + span.getDuration() / MILLIS_PER_MICRO)
                .error("true".equalsIgnoreCase(tags.get(ERROR_TAG)))
                .tags(tags)
                .build());
        return SpanListenerResult.CONTINUE;
    }

    private static String reportingSide(final ZipkinSpan span) {
        // Match ZipkinSpanRecord.id() without putting the local endpoint in task IDs logged on judge failures.
        final String ip = StringUtil.isEmpty(span.getLocalEndpointIPV4())
            ? span.getLocalEndpointIPV6() : span.getLocalEndpointIPV4();
        final String side = String.join("\u0000", Objects.toString(span.getKind(), ""),
                                        Objects.toString(span.getLocalEndpointServiceName(), ""),
                                        Objects.toString(ip, ""));
        return UUID.nameUUIDFromBytes(side.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private boolean shouldSample(final String traceId) {
        return evaluationService.shouldSample(traceId);
    }

    private static boolean isGenAISpan(final Map<String, String> tags) {
        return StringUtil.isNotBlank(tags.get(GenAISemanticAttributes.RESPONSE_MODEL))
                && GenAIContextResolver.isModelCall(tags.get(GenAISemanticAttributes.OPERATION_NAME));
    }

    private static Map<String, String> toRequiredTagMap(final JsonObject tags) {
        final Map<String, String> result = new HashMap<>();
        if (tags == null) {
            return result;
        }
        for (String requiredKey : REQUIRED_TAG_KEYS) {
            final JsonElement value = tags.get(requiredKey);
            if (value != null && !value.isJsonNull()) {
                final String tagValue = value.getAsString();
                if (!tagValue.isEmpty()) {
                    result.put(requiredKey, tagValue);
                }
            }
        }
        return result;
    }
}
