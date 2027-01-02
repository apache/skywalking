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

package org.apache.skywalking.oap.query.promql.rt;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.apache.skywalking.oap.query.promql.entity.ErrorType;
import org.apache.skywalking.oap.query.promql.handler.PromQLApiHandler;
import org.apache.skywalking.oap.query.promql.rt.result.ParseResult;
import org.apache.skywalking.oap.server.core.query.AggregationQueryService;
import org.apache.skywalking.oap.server.core.query.MetricsQueryService;
import org.apache.skywalking.oap.server.core.query.PointOfTime;
import org.apache.skywalking.oap.server.core.query.RecordQueryService;
import org.apache.skywalking.oap.server.core.query.enumeration.Step;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.input.MetricsCondition;
import org.apache.skywalking.oap.server.core.query.type.KVInt;
import org.apache.skywalking.oap.server.core.query.type.MetricsValues;
import org.apache.skywalking.oap.server.core.source.DefaultScopeDefine;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.ValueColumnMetadata;
import org.apache.skywalking.promql.rt.grammar.PromQLLexer;
import org.apache.skywalking.promql.rt.grammar.PromQLParser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class PromQLMetricRangeDurationTest {

    private MetricsQueryService metricsQueryService;
    private RecordQueryService recordQueryService;
    private AggregationQueryService aggregationQueryService;
    private Duration originalDuration;

    @BeforeEach
    public void setup() throws Exception {
        ValueColumnMetadata.INSTANCE.putIfAbsent(
            "service_cpm", "value", Column.ValueDataType.COMMON_VALUE, 0, DefaultScopeDefine.SERVICE);
        metricsQueryService = mock(MetricsQueryService.class);
        recordQueryService = mock(RecordQueryService.class);
        aggregationQueryService = mock(AggregationQueryService.class);

        when(metricsQueryService.readMetricsValues(any(MetricsCondition.class), any(Duration.class)))
            .thenAnswer(invocation -> buildValues(invocation.getArgument(1)));

        originalDuration = new Duration();
        originalDuration.setStep(Step.HOUR);
        originalDuration.setStart("2023-02-20 10");
        originalDuration.setEnd("2023-02-20 12");
    }

    @Test
    public void rangeOnLeftDoesNotLeakDurationToRightSelector() throws Exception {
        final PromQLExprQueryVisitor visitor = newVisitor();
        final ParseResult result = evaluate(
            visitor,
            "service_cpm{service='serviceA', layer='GENERAL'}[5m] + service_cpm{service='serviceA', layer='GENERAL'}"
        );

        assertEquals(ErrorType.BAD_DATA, result.getErrorType());
        final List<Duration> captured = captureDurations(2);
        assertEquals(Step.MINUTE, captured.get(0).getStep());
        assertOriginalDuration(captured.get(1));
    }

    @Test
    public void rangeOnRightUsesSamePerOperandDurationSemantics() throws Exception {
        final PromQLExprQueryVisitor visitor = newVisitor();
        final ParseResult result = evaluate(
            visitor,
            "service_cpm{service='serviceA', layer='GENERAL'} + service_cpm{service='serviceA', layer='GENERAL'}[5m]"
        );

        assertEquals(ErrorType.BAD_DATA, result.getErrorType());
        final List<Duration> captured = captureDurations(2);
        assertOriginalDuration(captured.get(0));
        assertEquals(Step.MINUTE, captured.get(1).getStep());
    }

    @Test
    public void originalDurationIsRestoredWhenRangeEvaluationThrows() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        when(metricsQueryService.readMetricsValues(any(MetricsCondition.class), any(Duration.class)))
            .thenAnswer(invocation -> {
                if (calls.getAndIncrement() == 0) {
                    throw new RuntimeException("query failed");
                }
                return buildValues(invocation.getArgument(1));
            });

        final PromQLExprQueryVisitor visitor = newVisitor();
        assertThrows(
            RuntimeException.class,
            () -> evaluate(visitor, "service_cpm{service='serviceA', layer='GENERAL'}[5m]")
        );

        evaluate(visitor, "service_cpm{service='serviceA', layer='GENERAL'}");

        final List<Duration> captured = captureDurations(2);
        assertEquals(Step.MINUTE, captured.get(0).getStep());
        assertOriginalDuration(captured.get(1));
    }

    private PromQLExprQueryVisitor newVisitor() {
        return new PromQLExprQueryVisitor(
            metricsQueryService,
            recordQueryService,
            aggregationQueryService,
            originalDuration,
            PromQLApiHandler.QueryType.INSTANT
        );
    }

    private ParseResult evaluate(final PromQLExprQueryVisitor visitor, final String expression) {
        final PromQLLexer lexer = new PromQLLexer(CharStreams.fromString(expression));
        final PromQLParser parser = new PromQLParser(new CommonTokenStream(lexer));
        return visitor.visit(parser.expression());
    }

    private List<Duration> captureDurations(final int expectedCalls) throws Exception {
        final ArgumentCaptor<Duration> durationCaptor = ArgumentCaptor.forClass(Duration.class);
        verify(metricsQueryService, times(expectedCalls))
            .readMetricsValues(any(MetricsCondition.class), durationCaptor.capture());
        return durationCaptor.getAllValues();
    }

    private void assertOriginalDuration(final Duration actual) {
        assertEquals(Step.HOUR, actual.getStep());
        assertEquals("2023-02-20 10", actual.getStart());
        assertEquals("2023-02-20 12", actual.getEnd());
    }

    private MetricsValues buildValues(final Duration reqDuration) {
        final List<PointOfTime> points = reqDuration.assembleDurationPoints();
        final MetricsValues values = new MetricsValues();
        for (int i = 0; i < points.size(); i++) {
            final KVInt kvInt = new KVInt();
            kvInt.setId(String.valueOf(points.get(i).getPoint()));
            kvInt.setValue(i);
            values.getValues().addKVInt(kvInt);
        }
        return values;
    }
}
