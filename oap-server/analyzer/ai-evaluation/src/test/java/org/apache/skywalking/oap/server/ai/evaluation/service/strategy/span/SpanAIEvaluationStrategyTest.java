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

package org.apache.skywalking.oap.server.ai.evaluation.service.strategy.span;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.skywalking.oap.server.ai.evaluation.context.AIEvaluationContext;
import org.apache.skywalking.oap.server.ai.evaluation.judge.JudgeModelResponse;
import org.apache.skywalking.oap.server.ai.evaluation.level.EvaluationLevelResolver;
import org.apache.skywalking.oap.server.ai.evaluation.plan.EvaluationInputExtractor;
import org.apache.skywalking.oap.server.ai.evaluation.plan.EvaluationPlanner;
import org.apache.skywalking.oap.server.ai.evaluation.plan.EvaluationPromptBuilder;
import org.apache.skywalking.oap.server.ai.evaluation.plan.EvaluationResultParser;
import org.apache.skywalking.oap.server.ai.evaluation.service.AIEvaluationMetricReporter;
import org.apache.skywalking.oap.server.ai.evaluation.task.EvaluationTask;
import org.apache.skywalking.oap.server.ai.evaluation.task.EvaluationTaskRegistry;
import org.apache.skywalking.oap.server.core.analysis.manual.genai.GenAIEvaluationRecord;
import org.apache.skywalking.oap.server.core.analysis.worker.RecordStreamProcessor;
import org.apache.skywalking.oap.server.core.config.NamingControl;
import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.apache.skywalking.oap.server.core.query.enumeration.GenAITraceRefType;
import org.apache.skywalking.oap.server.library.util.genai.GenAISemanticAttributes;
import org.apache.skywalking.oap.server.telemetry.api.CounterMetrics;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class SpanAIEvaluationStrategyTest {
    @ParameterizedTest
    @CsvSource({
        "OTLP, invoke_agent, 0",
        "OTLP, invoke_workflow, 0",
        "OTLP, fetch_response, 0",
        "ZIPKIN, execute_tool, 0",
        "OTLP, chat, 1",
        "ZIPKIN, chat, 1",
        "OTLP, custom_operation, 1",
        "OTLP, , 1",
        "SKYWALKING_NATIVE, invoke_agent, 1"
    })
    void keepsTheEvaluationRecordAndReportsScoresForModelCalls(final GenAITraceRefType type,
                                                              final String operation,
                                                              final int expectedScores) throws Exception {
        final EvaluationTask task = new EvaluationTask();
        task.setName("Relevance");
        final AIEvaluationMetricReporter reporter = mock(AIEvaluationMetricReporter.class);
        final SpanAIEvaluationStrategy strategy = new SpanAIEvaluationStrategy(
            new EvaluationTaskRegistry(List.of(task)), new EvaluationPlanner(new EvaluationInputExtractor()),
            new EvaluationPromptBuilder("Judge", 4096), new EvaluationResultParser(), reporter,
            new NamingControl(70, 70, 150, new EndpointNameGrouping()), new EvaluationLevelResolver(null),
            mock(CounterMetrics.class));
        final Map<String, String> tags = new HashMap<>();
        tags.put(GenAISemanticAttributes.INPUT_MESSAGES, "question");
        tags.put(GenAISemanticAttributes.OUTPUT_MESSAGES, "answer");
        if (operation != null) {
            tags.put(GenAISemanticAttributes.OPERATION_NAME, operation);
        }
        final AIEvaluationContext.AIEvaluationContextBuilder builder = AIEvaluationContext.builder()
            .traceRefType(type).traceId("trace")
            .serviceName("chatbot").providerName("openai").modelName("gpt-4o").operationName("span name")
            .tags(tags).endTimeMillis(1_700_000_000_000L);
        if (type == GenAITraceRefType.SKYWALKING_NATIVE) {
            builder.segmentId("segment").spanIndex(1);
        } else {
            builder.spanId("span");
        }
        final AIEvaluationContext context = builder.build();
        final RecordStreamProcessor records = mock(RecordStreamProcessor.class);
        try (MockedStatic<RecordStreamProcessor> processor = mockStatic(RecordStreamProcessor.class)) {
            processor.when(RecordStreamProcessor::getInstance).thenReturn(records);
            assertTrue(strategy.support(context));
            strategy.evaluate(context, request -> JudgeModelResponse.builder()
                .content("{\"Relevance\":{\"value\":0.8,\"reason\":\"Relevant\"}}").build());
        }

        final ArgumentCaptor<GenAIEvaluationRecord> record = ArgumentCaptor.forClass(GenAIEvaluationRecord.class);
        verify(records).in(record.capture());
        assertEquals(operation, record.getValue().getOperationName());
        assertEquals(800_000L, record.getValue().getScoreValue());
        verify(reporter, times(expectedScores)).reportScore(eq(context), any(), eq(context.getEndTimeMillis()));
    }
}
