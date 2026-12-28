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

import com.google.gson.JsonObject;
import java.util.List;
import org.apache.skywalking.oap.server.ai.evaluation.AIEvaluationModule;
import org.apache.skywalking.oap.server.ai.evaluation.context.AIEvaluationContext;
import org.apache.skywalking.oap.server.ai.evaluation.judge.JudgeModelProvider;
import org.apache.skywalking.oap.server.ai.evaluation.judge.JudgeModelResponse;
import org.apache.skywalking.oap.server.ai.evaluation.level.EvaluationLevelResolver;
import org.apache.skywalking.oap.server.ai.evaluation.plan.EvaluationInputExtractor;
import org.apache.skywalking.oap.server.ai.evaluation.plan.EvaluationPlanner;
import org.apache.skywalking.oap.server.ai.evaluation.plan.EvaluationPromptBuilder;
import org.apache.skywalking.oap.server.ai.evaluation.plan.EvaluationResultParser;
import org.apache.skywalking.oap.server.ai.evaluation.service.AIEvaluationMetricReporter;
import org.apache.skywalking.oap.server.ai.evaluation.service.IAIEvaluationService;
import org.apache.skywalking.oap.server.ai.evaluation.service.strategy.span.SpanAIEvaluationStrategy;
import org.apache.skywalking.oap.server.ai.evaluation.task.EvaluationTask;
import org.apache.skywalking.oap.server.ai.evaluation.task.EvaluationTaskRegistry;
import org.apache.skywalking.oap.server.core.analysis.manual.genai.GenAIEvaluationRecord;
import org.apache.skywalking.oap.server.core.analysis.worker.RecordStreamProcessor;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.query.enumeration.GenAITraceRefType;
import org.apache.skywalking.oap.server.core.zipkin.source.ZipkinSpan;
import org.apache.skywalking.oap.server.library.module.ModuleManager;
import org.apache.skywalking.oap.server.library.module.ModuleProviderHolder;
import org.apache.skywalking.oap.server.library.module.ModuleServiceHolder;
import org.apache.skywalking.oap.server.library.util.genai.GenAISemanticAttributes;
import org.apache.skywalking.oap.server.telemetry.api.CounterMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AIEvaluationSpanListenerTest {
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String SPAN_ID = "00f067aa0ba902b7";
    private static final String MODEL = "gpt-4.1-mini";

    private IAIEvaluationService evaluationService;
    private AIEvaluationSpanListener listener;

    @BeforeEach
    void setUp() {
        evaluationService = mock(IAIEvaluationService.class);
        when(evaluationService.shouldSample(anyString())).thenReturn(true);
        final ModuleServiceHolder provider = mock(ModuleServiceHolder.class);
        when(provider.getService(IAIEvaluationService.class)).thenReturn(evaluationService);
        final ModuleProviderHolder module = mock(ModuleProviderHolder.class);
        when(module.provider()).thenReturn(provider);
        final ModuleManager moduleManager = mock(ModuleManager.class);
        when(moduleManager.find(AIEvaluationModule.NAME)).thenReturn(module);
        listener = new AIEvaluationSpanListener();
        listener.init(moduleManager);
    }

    @Test
    void recordsAZipkinSpanAsStoredInZipkin() {
        final JsonObject tags = new JsonObject();
        tags.addProperty(GenAISemanticAttributes.RESPONSE_MODEL, MODEL);
        final ZipkinSpan span = new ZipkinSpan();
        span.setTraceId(TRACE_ID);
        span.setSpanId(SPAN_ID);
        span.setTags(tags);

        listener.onZipkinSpan(span);

        final AIEvaluationContext context = sampledContext();
        assertEquals(GenAITraceRefType.ZIPKIN, context.getTraceRefType());
        assertEquals(SPAN_ID, context.getSpanId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"invoke_agent", "invoke_workflow", "fetch_response", "execute_tool"})
    void skipsNonModelOperationsBeforeSampling(final String operation) {
        listener.onZipkinSpan(genAISpan(operation));
        verifyNoInteractions(evaluationService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"chat", "custom_operation"})
    void samplesModelCallsAndUnrecognizedOperations(final String operation) {
        listener.onZipkinSpan(genAISpan(operation));
        assertEquals(operation, sampledContext().getTags().get(GenAISemanticAttributes.OPERATION_NAME));
    }

    @ParameterizedTest
    @CsvSource({
        "CLIENT,   SERVER,   planner, planner, 192.0.2.1, 192.0.2.1, ,",
        "CONSUMER, CONSUMER, planner, worker,  192.0.2.1, 192.0.2.1, ,",
        "CONSUMER, CONSUMER, worker,  worker,  192.0.2.1, 192.0.2.2, ,",
        "CONSUMER, CONSUMER, worker,  worker,  ,          ,          2001:db8::1, 2001:db8::2"
    })
    void separatesTasksAndRecordsByReportingSide(final String kind, final String otherKind,
                                                 final String service, final String otherService,
                                                 final String ipv4, final String otherIpv4,
                                                 final String ipv6, final String otherIpv6) throws Exception {
        final ZipkinSpan first = reportingSpan(kind, service, ipv4, ipv6);
        listener.onZipkinSpan(first);
        listener.onZipkinSpan(reportingSpan(otherKind, otherService, otherIpv4, otherIpv6));
        listener.onZipkinSpan(first);
        final ArgumentCaptor<AIEvaluationContext> samples = ArgumentCaptor.forClass(AIEvaluationContext.class);
        verify(evaluationService, times(3)).sample(samples.capture());
        final List<AIEvaluationContext> calls = samples.getAllValues();

        final EvaluationTask task = new EvaluationTask();
        task.setName("quality");
        final SpanAIEvaluationStrategy strategy = new SpanAIEvaluationStrategy(
            new EvaluationTaskRegistry(List.of(task)), new EvaluationPlanner(new EvaluationInputExtractor()),
            new EvaluationPromptBuilder("judge", 100), new EvaluationResultParser(),
            mock(AIEvaluationMetricReporter.class), new NamingControl(100, 100, 100, null),
            new EvaluationLevelResolver(null), mock(CounterMetrics.class));
        assertNotEquals(strategy.taskId(calls.get(0)), strategy.taskId(calls.get(1)));
        assertEquals(strategy.taskId(calls.get(0)), strategy.taskId(calls.get(2)));

        final JudgeModelProvider judge = mock(JudgeModelProvider.class);
        when(judge.judge(any())).thenReturn(JudgeModelResponse.builder()
            .content("{\"quality\":{\"value\":0.9,\"reason\":\"ok\"}}").build());
        final RecordStreamProcessor sink = mock(RecordStreamProcessor.class);
        try (MockedStatic<RecordStreamProcessor> stream = mockStatic(RecordStreamProcessor.class)) {
            stream.when(RecordStreamProcessor::getInstance).thenReturn(sink);
            for (final AIEvaluationContext call : calls) {
                assertTrue(strategy.support(call));
                strategy.evaluate(call, judge);
            }
        }
        final ArgumentCaptor<GenAIEvaluationRecord> records = ArgumentCaptor.forClass(GenAIEvaluationRecord.class);
        verify(sink, times(3)).in(records.capture());
        final List<GenAIEvaluationRecord> results = records.getAllValues();
        assertNotEquals(results.get(0).getUniqueId(), results.get(1).getUniqueId());
        assertEquals(results.get(0).getUniqueId(), results.get(2).getUniqueId());
        for (final GenAIEvaluationRecord result : results) {
            assertEquals(TRACE_ID, result.getTraceId());
            assertEquals(SPAN_ID, result.getSpanId());
        }
    }

    private static ZipkinSpan reportingSpan(final String kind, final String service,
                                            final String ipv4, final String ipv6) {
        final ZipkinSpan span = genAISpan("chat");
        span.setKind(kind);
        span.setLocalEndpointServiceName(service);
        span.setLocalEndpointIPV4(ipv4);
        span.setLocalEndpointIPV6(ipv6);
        span.setTimestampMillis(1700000000000L);
        span.setDuration(1000L);
        span.getTags().addProperty(GenAISemanticAttributes.PROVIDER_NAME, "demo");
        return span;
    }

    private static ZipkinSpan genAISpan(final String operation) {
        final JsonObject tags = new JsonObject();
        tags.addProperty(GenAISemanticAttributes.RESPONSE_MODEL, MODEL);
        tags.addProperty(GenAISemanticAttributes.OPERATION_NAME, operation);
        tags.addProperty(GenAISemanticAttributes.INPUT_MESSAGES, "question");
        tags.addProperty(GenAISemanticAttributes.OUTPUT_MESSAGES, "answer");
        final ZipkinSpan span = new ZipkinSpan();
        span.setTraceId(TRACE_ID);
        span.setSpanId(SPAN_ID);
        span.setTags(tags);
        return span;
    }

    private AIEvaluationContext sampledContext() {
        final ArgumentCaptor<AIEvaluationContext> captor = ArgumentCaptor.forClass(AIEvaluationContext.class);
        verify(evaluationService).sample(captor.capture());
        return captor.getValue();
    }
}
