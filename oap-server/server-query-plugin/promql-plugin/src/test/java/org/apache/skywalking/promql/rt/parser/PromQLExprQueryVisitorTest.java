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

package org.apache.skywalking.promql.rt.parser;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import lombok.SneakyThrows;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.tree.ParseTree;
import org.apache.skywalking.oap.query.promql.entity.ErrorType;
import org.apache.skywalking.oap.query.promql.entity.LabelValuePair;
import org.apache.skywalking.oap.query.promql.entity.TimeValuePair;
import org.apache.skywalking.oap.query.promql.handler.PromQLApiHandler;
import org.apache.skywalking.oap.query.promql.rt.PromOpUtils;
import org.apache.skywalking.oap.query.promql.rt.result.ParseResultType;
import org.apache.skywalking.oap.query.promql.rt.result.MetricsRangeResult;
import org.apache.skywalking.oap.query.promql.rt.result.ParseResult;
import org.apache.skywalking.oap.query.promql.rt.PromQLExprQueryVisitor;
import org.apache.skywalking.oap.query.promql.rt.result.ScalarResult;
import org.apache.skywalking.oap.server.core.query.AggregationQueryService;
import org.apache.skywalking.oap.server.core.query.DurationUtils;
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
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;

public class PromQLExprQueryVisitorTest {
    private MetricsQueryService metricsQueryService;
    private RecordQueryService recordQueryService;
    private AggregationQueryService aggregationQueryService;
    private Duration duration;
    private static final long TIME_2023022010 = DurationUtils.INSTANCE.parseToDateTime(
                                                           Step.HOUR, 2023022010)
                                                                .getMillis() / 1000;
    private static final long TIME_2023022011 = DurationUtils.INSTANCE.parseToDateTime(
                                                           Step.HOUR, 2023022011)
                                                                .getMillis() / 1000;
    private static final long TIME_2023022012 = DurationUtils.INSTANCE.parseToDateTime(
                                                                Step.HOUR, 2023022012)
                                                                     .getMillis() / 1000;

    @Test
    public void testFinalValueFormattingRemainsUnchanged() {
        Assertions.assertEquals("0.33", PromOpUtils.formatDoubleValue(1.0 / 3));
    }

    @Test
    public void testChainedMatrixScalarArithmeticRetainsIntermediatePrecision() {
        String expression = "service_cpm{service='serviceA', layer='GENERAL'} / 3 * 3";
        PromQLLexer lexer = new PromQLLexer(CharStreams.fromString(expression));
        PromQLParser parser = new PromQLParser(new CommonTokenStream(lexer));
        PromQLExprQueryVisitor visitor = new PromQLExprQueryVisitor(
            metricsQueryService, recordQueryService, aggregationQueryService, duration, PromQLApiHandler.QueryType.RANGE);

        MetricsRangeResult result = (MetricsRangeResult) visitor.visit(parser.expression());

        Assertions.assertTrue(result.isCalculated());
        Assertions.assertEquals(1.0,
                                Double.parseDouble(result.getMetricDataList().get(0).getValues().get(1).getValue()),
                                0.0);
    }

    public static Collection<Object[]> data() {
        return Arrays.asList(new Object[][] {
            {
                "ScalarBinaryOp",
                PromQLApiHandler.QueryType.RANGE,
                "200 / 2 - 2 * 6 + 2 * 6",
                ParseResultType.SCALAR,
                "100"
            },
            {
                "ScalarBinaryOpParens",
                PromQLApiHandler.QueryType.RANGE,
                "(200 + 2) / 2 - 2 * (6 + 2) * 6",
                ParseResultType.SCALAR,
                "5"
            },
            {
                "ScalarCompareOp",
                PromQLApiHandler.QueryType.RANGE,
                "2 > bool 1",
                ParseResultType.SCALAR,
                "1"
            },
            {
                "Metrics",
                PromQLApiHandler.QueryType.RANGE,
                "service_cpm{service='serviceA', layer='GENERAL'}",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "0"), new TimeValuePair(TIME_2023022011, "1"),
                        new TimeValuePair(TIME_2023022012, "2"))
            },
            {
                "MetricsScalarBinaryOp",
                PromQLApiHandler.QueryType.RANGE,
                "service_cpm{service='serviceA', layer='GENERAL'} + 100",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "100"), new TimeValuePair(TIME_2023022011, "101"),
                        new TimeValuePair(TIME_2023022012, "102"))
            },
            {
                "MetricsScalarDivisionPreservesIntermediatePrecision",
                PromQLApiHandler.QueryType.RANGE,
                "service_cpm{service='serviceA', layer='GENERAL'} / 3",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "0"),
                        new TimeValuePair(TIME_2023022011, "0.3333333333333333"),
                        new TimeValuePair(TIME_2023022012, "0.6666666666666666"))
            },
            {
                "ChainedMetricsScalarOperationsPreserveIntermediatePrecision",
                PromQLApiHandler.QueryType.RANGE,
                "service_cpm{service='serviceA', layer='GENERAL'} / 3 * 3",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "0"),
                        new TimeValuePair(TIME_2023022011, "1"),
                        new TimeValuePair(TIME_2023022012, "2"))
            },
            {
                "ChainedMatrixMatrixAndScalarOperationsPreserveIntermediatePrecision",
                PromQLApiHandler.QueryType.RANGE,
                "(service_cpm{service='serviceA', layer='GENERAL'} / 3 + "
                    + "service_cpm{service='serviceA', layer='GENERAL'} / 3) * 3",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "0"),
                        new TimeValuePair(TIME_2023022011, "2"),
                        new TimeValuePair(TIME_2023022012, "4"))
            },
            {
                "DivisionByZeroFollowedByAnotherOperation",
                PromQLApiHandler.QueryType.RANGE,
                "service_cpm{service='serviceA', layer='GENERAL'} / 0 * 2",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "NaN"),
                        new TimeValuePair(TIME_2023022011, "Infinity"),
                        new TimeValuePair(TIME_2023022012, "Infinity"))
            },
            {
                "ScalarMetricsBinaryOp",
                PromQLApiHandler.QueryType.RANGE,
                "100 - service_cpm{service='serviceA', layer='GENERAL'}",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "100"), new TimeValuePair(TIME_2023022011, "99"),
                        new TimeValuePair(TIME_2023022012, "98"))
            },
            {
                "MetricsBinaryOp",
                PromQLApiHandler.QueryType.RANGE,
                "service_cpm{service='serviceA', layer='GENERAL'} + service_cpm{service='serviceA', layer='GENERAL'}",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "0"), new TimeValuePair(TIME_2023022011, "2"),
                        new TimeValuePair(TIME_2023022012, "4"))
            },
            {
                "MetricsBinaryOpParens",
                PromQLApiHandler.QueryType.RANGE,
                "2 * (service_cpm{service='serviceA', layer='GENERAL'} + service_cpm{service='serviceA', layer='GENERAL'})",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "0"), new TimeValuePair(TIME_2023022011, "4"),
                        new TimeValuePair(TIME_2023022012, "8"))
            },
            {
                "MetricsScalarCompareOp",
                PromQLApiHandler.QueryType.RANGE,
                "service_cpm{service='serviceA', layer='GENERAL'} > 1",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022012, "2"))
            },
            {
                "MetricsScalarCompareOpWithBoolModifier",
                PromQLApiHandler.QueryType.RANGE,
                "service_cpm{service='serviceA', layer='GENERAL'} > bool 1",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "0"), new TimeValuePair(TIME_2023022011, "0"),
                        new TimeValuePair(TIME_2023022012, "1"))
            },
            {
                "ScalarMetricsCompareOp",
                PromQLApiHandler.QueryType.RANGE,
                "1 < service_cpm{service='serviceA', layer='GENERAL'}",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022012, "2"))
            },
            {
                "ScalarMetricsCompareOpWithBoolModifier_LT",
                PromQLApiHandler.QueryType.RANGE,
                "1 < bool service_cpm{service='serviceA', layer='GENERAL'}",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "0"),
                        new TimeValuePair(TIME_2023022011, "0"),
                        new TimeValuePair(TIME_2023022012, "1"))
            },
            {
                "ScalarMetricsCompareOpWithBoolModifier_LTE",
                PromQLApiHandler.QueryType.RANGE,
                "1 <= bool service_cpm{service='serviceA', layer='GENERAL'}",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "0"),
                        new TimeValuePair(TIME_2023022011, "1"),
                        new TimeValuePair(TIME_2023022012, "1"))
            },
            {
                "ScalarMetricsCompareOpWithBoolModifier_GT",
                PromQLApiHandler.QueryType.RANGE,
                "1 > bool service_cpm{service='serviceA', layer='GENERAL'}",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "1"),
                        new TimeValuePair(TIME_2023022011, "0"),
                        new TimeValuePair(TIME_2023022012, "0"))
            },
            {
                "ScalarMetricsCompareOpWithBoolModifier_GTE",
                PromQLApiHandler.QueryType.RANGE,
                "1 >= bool service_cpm{service='serviceA', layer='GENERAL'}",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "1"),
                        new TimeValuePair(TIME_2023022011, "1"),
                        new TimeValuePair(TIME_2023022012, "0"))
            },
            {
                "ScalarMetricsCompareOpWithBoolModifier_DEQ",
                PromQLApiHandler.QueryType.RANGE,
                "1 == bool service_cpm{service='serviceA', layer='GENERAL'}",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "0"),
                        new TimeValuePair(TIME_2023022011, "1"),
                        new TimeValuePair(TIME_2023022012, "0"))
            },
            {
                "ScalarMetricsCompareOpWithBoolModifier_NEQ",
                PromQLApiHandler.QueryType.RANGE,
                "1 != bool service_cpm{service='serviceA', layer='GENERAL'}",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "1"),
                        new TimeValuePair(TIME_2023022011, "0"),
                        new TimeValuePair(TIME_2023022012, "1"))
            },
            {
                "MetricsMetricsCompareOpWithBoolModifier",
                PromQLApiHandler.QueryType.RANGE,
                "service_cpm{service='serviceA', layer='GENERAL'} > bool service_cpm{service='serviceA', layer='GENERAL'}",
                ParseResultType.METRICS_RANGE,
                List.of(new TimeValuePair(TIME_2023022010, "0"), new TimeValuePair(TIME_2023022011, "0"),
                        new TimeValuePair(TIME_2023022012, "0"))
            }
        });
    }

    public static Collection<Object[]> aggregateData() {
        // {service_instance_id=a,group=g} 0, 1, 2
        // {service_instance_id=b,group=g} 2, 3, 4
        return Arrays.asList(new Object[][] {
            {
                "MetricsAggregationOpSum",
                PromQLApiHandler.QueryType.RANGE,
                "sum by(group) (http_requests_total{service='serviceA', layer='GENERAL'})",
                List.of(
                    List.of(
                        new TimeValuePair(TIME_2023022010, "2.0"),
                        new TimeValuePair(TIME_2023022011, "4.0"),
                        new TimeValuePair(TIME_2023022012, "6.0")
                    )
                ),
                List.of(
                    List.of(
                        new LabelValuePair("group", "g")
                    )
                )
            },
            {
                "MetricsAggregationOpSumWithDifferentGaps",
                PromQLApiHandler.QueryType.RANGE,
                "sum by(group) (http_requests_total{service='serviceA', layer='GENERAL'} != 2)",
                List.of(List.of(
                    new TimeValuePair(TIME_2023022010, "0.0"),
                    new TimeValuePair(TIME_2023022011, "4.0"),
                    new TimeValuePair(TIME_2023022012, "4.0")
                )),
                List.of(List.of(new LabelValuePair("group", "g")))
            },
            {
                "MetricsAggregationOpAvgWithMissingFirstPoint",
                PromQLApiHandler.QueryType.RANGE,
                "avg by(group) (http_requests_total{service='serviceA', layer='GENERAL'} > 0)",
                List.of(List.of(
                    new TimeValuePair(TIME_2023022010, "2.0"),
                    new TimeValuePair(TIME_2023022011, "2.0"),
                    new TimeValuePair(TIME_2023022012, "3.0")
                )),
                List.of(List.of(new LabelValuePair("group", "g")))
            },
            {
                "MetricsAggregationOpSumParens",
                PromQLApiHandler.QueryType.RANGE,
                "(sum by(group) (http_requests_total{service='serviceA', layer='GENERAL'}) + 2) * 2",
                List.of(
                    List.of(
                        new TimeValuePair(TIME_2023022010, "8"),
                        new TimeValuePair(TIME_2023022011, "12"),
                        new TimeValuePair(TIME_2023022012, "16")
                    )
                ),
                List.of(
                    List.of(
                        new LabelValuePair("group", "g")
                    )
                )
            },
            {
                "MetricsAggregationOpAvg",
                PromQLApiHandler.QueryType.RANGE,
                "avg by(group) (http_requests_total{service='serviceA', layer='GENERAL'})",
                List.of(
                    List.of(
                        new TimeValuePair(TIME_2023022010, "1.0"),
                        new TimeValuePair(TIME_2023022011, "2.0"),
                        new TimeValuePair(TIME_2023022012, "3.0")
                    )
                ),
                List.of(
                    List.of(
                        new LabelValuePair("group", "g")
                    )
                )
            },
            {
                "MetricsAggregationOpMax",
                PromQLApiHandler.QueryType.RANGE,
                "max (http_requests_total{service='serviceA', layer='GENERAL'}) by (group)",
                List.of(
                    List.of(
                        new TimeValuePair(TIME_2023022010, "2.0"),
                        new TimeValuePair(TIME_2023022011, "3.0"),
                        new TimeValuePair(TIME_2023022012, "4.0")
                    )
                ),
                List.of(
                    List.of(
                        new LabelValuePair("group", "g")
                    )
                )
            },
            {
                "MetricsAggregationOpMin",
                PromQLApiHandler.QueryType.RANGE,
                "min (http_requests_total{service='serviceA', layer='GENERAL'}) by (group)",
                List.of(
                    List.of(
                        new TimeValuePair(TIME_2023022010, "0.0"),
                        new TimeValuePair(TIME_2023022011, "1.0"),
                        new TimeValuePair(TIME_2023022012, "2.0")
                    )
                ),
                List.of(
                    List.of(
                        new LabelValuePair("group", "g")
                    )
                )
            },
            {
                "MetricsAggregationOpMinWithout",
                PromQLApiHandler.QueryType.RANGE,
                "min (http_requests_total{service='serviceA', layer='GENERAL'}) without (group)",
                List.of(
                    List.of(
                        new TimeValuePair(TIME_2023022010, "0.0"),
                        new TimeValuePair(TIME_2023022011, "1.0"),
                        new TimeValuePair(TIME_2023022012, "2.0")
                    ),
                    List.of(
                        new TimeValuePair(TIME_2023022010, "2.0"),
                        new TimeValuePair(TIME_2023022011, "3.0"),
                        new TimeValuePair(TIME_2023022012, "4.0")
                    )
                ),
                List.of(
                    List.of(
                        new LabelValuePair("service_instance_id", "a"),
                        new LabelValuePair("layer", "GENERAL")
                    ),
                    List.of(
                        new LabelValuePair("service_instance_id", "b"),
                        new LabelValuePair("layer", "GENERAL")
                    )
                )
            }
        });
    }

    @SneakyThrows
    @BeforeEach
    public void setup() {
        ValueColumnMetadata.INSTANCE.putIfAbsent("service_cpm", "value", Column.ValueDataType.COMMON_VALUE,
                                                 0,
                                                 DefaultScopeDefine.SERVICE
        );
        ValueColumnMetadata.INSTANCE.putIfAbsent("http_requests_total", "value", Column.ValueDataType.LABELED_VALUE,
                                                 0,
                                                 DefaultScopeDefine.SERVICE
        );
        metricsQueryService = mock(MetricsQueryService.class);
        recordQueryService = mock(RecordQueryService.class);
        aggregationQueryService = mock(AggregationQueryService.class);
        duration = new Duration();
        duration.setStep(Step.HOUR);
        duration.setStart("2023-02-20 10");
        duration.setEnd("2023-02-20 12");
        Mockito.doReturn(mockMetricsValues())
               .when(metricsQueryService)
               .readMetricsValues(any(MetricsCondition.class), any(Duration.class));

        Mockito.doReturn(mockLabeledMetricsValues())
               .when(metricsQueryService)
               .readLabeledMetricsValues(any(MetricsCondition.class), any(), any(Duration.class));
    }

    private MetricsValues mockMetricsValues() {
        final List<PointOfTime> pointOfTimes = duration.assembleDurationPoints();
        MetricsValues values = new MetricsValues();
        for (int i = 0; i < pointOfTimes.size(); i++) {
            final KVInt kvInt = new KVInt();
            kvInt.setId(String.valueOf(pointOfTimes.get(i).getPoint()));
            kvInt.setValue(i);
            values.getValues().addKVInt(kvInt);
        }
        return values;
    }

    private List<MetricsValues> mockLabeledMetricsValues() {
        final List<PointOfTime> pointOfTimes = duration.assembleDurationPoints();
        // {service_instance_id=a,group=g} 0, 1, 2
        MetricsValues values1 = new MetricsValues();
        values1.setLabel("{service_instance_id=a,group=g}");
        for (int i = 0; i < pointOfTimes.size(); i++) {
            final KVInt kvInt = new KVInt();
            kvInt.setId(String.valueOf(pointOfTimes.get(i).getPoint()));
            kvInt.setValue(i);
            values1.getValues().addKVInt(kvInt);
        }

        // {service_instance_id=b,group=g} 2, 3, 4
        MetricsValues values2 = new MetricsValues();
        values2.setLabel("{service_instance_id=b,group=g}");
        for (int i = 0; i < pointOfTimes.size(); i++) {
            final KVInt kvInt = new KVInt();
            kvInt.setId(String.valueOf(pointOfTimes.get(i).getPoint()));
            kvInt.setValue(i + 2);
            values2.getValues().addKVInt(kvInt);
        }
        return List.of(values1, values2);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("data")
    public void test(String name,
                     PromQLApiHandler.QueryType queryType,
                     String expression,
                     ParseResultType wantType,
                     Object wantResultValues) {
        PromQLLexer lexer = new PromQLLexer(CharStreams.fromString(expression));
        CommonTokenStream tokens = new CommonTokenStream(lexer);
        PromQLParser parser = new PromQLParser(tokens);
        ParseTree tree = parser.expression();
        PromQLExprQueryVisitor visitor = new PromQLExprQueryVisitor(metricsQueryService, recordQueryService, aggregationQueryService, duration, queryType);
        ParseResult parseResult = visitor.visit(tree);
        Assertions.assertEquals(wantType, parseResult.getResultType());
        switch (parseResult.getResultType()) {
            case SCALAR:
                ScalarResult scalarResult = (ScalarResult) parseResult;
                Assertions.assertEquals(
                    Double.parseDouble(String.valueOf(wantResultValues)),
                    scalarResult.getValue()
                );
                break;
            case METRICS_RANGE:
                MetricsRangeResult metricsRangeResult = (MetricsRangeResult) parseResult;
                Assertions.assertEquals(wantResultValues, metricsRangeResult.getMetricDataList().get(0).getValues());
                break;
            default:
                Assertions.fail();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("aggregateData")
    public void testAggregate(String name,
                              PromQLApiHandler.QueryType queryType,
                              String expression,
                              List<Object> wantResultValues,
                              List<Object> wantResultLabels) {
        PromQLLexer lexer = new PromQLLexer(CharStreams.fromString(expression));
        CommonTokenStream tokens = new CommonTokenStream(lexer);
        PromQLParser parser = new PromQLParser(tokens);
        ParseTree tree = parser.expression();
        PromQLExprQueryVisitor visitor = new PromQLExprQueryVisitor(
            metricsQueryService, recordQueryService, aggregationQueryService, duration, queryType);
        ParseResult parseResult = visitor.visit(tree);
        Assertions.assertEquals(ParseResultType.METRICS_RANGE, parseResult.getResultType());

        MetricsRangeResult result = (MetricsRangeResult) parseResult;
        Assertions.assertEquals(wantResultValues.size(), result.getMetricDataList().size());
        for (int i = 0; i < result.getMetricDataList().size(); i++) {
            Assertions.assertEquals(wantResultValues.get(i), result.getMetricDataList().get(i).getValues());
            Assertions.assertEquals(wantResultLabels.get(i), result.getMetricDataList().get(i).getMetric().getLabels());
        }
    }

    @Test
    public void testMatrixBinaryAndCompareOpRejectMismatchedSeriesCount() throws Exception {
        final String singleSeriesMetric = "promql_series_count_single_metric";
        ValueColumnMetadata.INSTANCE.putIfAbsent(singleSeriesMetric, "value", Column.ValueDataType.LABELED_VALUE,
                                                 0, DefaultScopeDefine.SERVICE);
        try {
            List<MetricsValues> twoSeries = mockLabeledMetricsValues();
            List<MetricsValues> oneSeries = List.of(twoSeries.get(0));
            Mockito.doReturn(twoSeries)
                   .when(metricsQueryService)
                   .readLabeledMetricsValues(
                       argThat(cond -> cond != null && "http_requests_total".equals(cond.getName())),
                       any(), any(Duration.class));
            Mockito.doReturn(oneSeries)
                   .when(metricsQueryService)
                   .readLabeledMetricsValues(
                       argThat(cond -> cond != null && singleSeriesMetric.equals(cond.getName())),
                       any(), any(Duration.class));

            for (String expression : matrixExpressions("http_requests_total", singleSeriesMetric)) {
                ParseResult parseResult = visit(expression);
                Assertions.assertEquals(ErrorType.BAD_DATA, parseResult.getErrorType(), expression);
                Assertions.assertEquals(
                    "The metric series count left does not match right.",
                    parseResult.getErrorInfo(),
                    expression);
            }
        } finally {
            ValueColumnMetadata.INSTANCE.remove(singleSeriesMetric);
        }
    }

    @Test
    public void testMatrixBinaryAndCompareOpWithoutSeriesOnOneSide() throws Exception {
        final String noSeriesMetric = "promql_no_series_metric";
        ValueColumnMetadata.INSTANCE.putIfAbsent(noSeriesMetric, "value", Column.ValueDataType.LABELED_VALUE,
                                                 0, DefaultScopeDefine.SERVICE);
        try {
            Mockito.doReturn(Collections.emptyList())
                   .when(metricsQueryService)
                   .readLabeledMetricsValues(
                       argThat(cond -> cond != null && noSeriesMetric.equals(cond.getName())),
                       any(), any(Duration.class));

            assertEmptyResult(matrixExpressions("http_requests_total", noSeriesMetric));
        } finally {
            ValueColumnMetadata.INSTANCE.remove(noSeriesMetric);
        }
    }

    @Test
    public void testMatrixBinaryAndCompareOpWithoutValuesOnOneSide() throws Exception {
        final String noValueMetric = "promql_no_value_metric";
        ValueColumnMetadata.INSTANCE.putIfAbsent(noValueMetric, "value", Column.ValueDataType.COMMON_VALUE,
                                                 0, DefaultScopeDefine.SERVICE);
        try {
            MetricsValues noValues = mockMetricsValues();
            noValues.getValues().getValues().forEach(value -> value.setEmptyValue(true));
            Mockito.doReturn(noValues)
                   .when(metricsQueryService)
                   .readMetricsValues(
                       argThat(cond -> cond != null && noValueMetric.equals(cond.getName())),
                       any(Duration.class));

            assertEmptyResult(matrixExpressions("service_cpm", noValueMetric));
            // two series with values, and one without
            assertEmptyResult(matrixExpressions("http_requests_total", noValueMetric));
        } finally {
            ValueColumnMetadata.INSTANCE.remove(noValueMetric);
        }
    }

    private List<String> matrixExpressions(String leftMetric, String rightMetric) {
        return List.of(
            leftMetric + "{service='serviceA', layer='GENERAL'} + "
                + rightMetric + "{service='serviceA', layer='GENERAL'}",
            rightMetric + "{service='serviceA', layer='GENERAL'} + "
                + leftMetric + "{service='serviceA', layer='GENERAL'}",
            leftMetric + "{service='serviceA', layer='GENERAL'} > "
                + rightMetric + "{service='serviceA', layer='GENERAL'}",
            rightMetric + "{service='serviceA', layer='GENERAL'} > "
                + leftMetric + "{service='serviceA', layer='GENERAL'}",
            leftMetric + "{service='serviceA', layer='GENERAL'} > bool "
                + rightMetric + "{service='serviceA', layer='GENERAL'}",
            rightMetric + "{service='serviceA', layer='GENERAL'} > bool "
                + leftMetric + "{service='serviceA', layer='GENERAL'}"
        );
    }

    @Test
    public void testMatrixBinaryAndCompareOpWithEmptySeries() throws Exception {
        Mockito.doReturn(Collections.emptyList())
               .when(metricsQueryService)
               .readLabeledMetricsValues(any(MetricsCondition.class), any(), any(Duration.class));
        assertEmptyResult(matrixExpressions("http_requests_total", "http_requests_total"));
    }

    private void assertEmptyResult(List<String> expressions) {
        for (String expression : expressions) {
            ParseResult parseResult = visit(expression);
            Assertions.assertEquals(ParseResultType.METRICS_RANGE, parseResult.getResultType(), expression);
            Assertions.assertNull(parseResult.getErrorInfo(), expression);
            Assertions.assertTrue(((MetricsRangeResult) parseResult).getMetricDataList().isEmpty(), expression);
        }
    }

    private ParseResult visit(String expression) {
        PromQLLexer lexer = new PromQLLexer(CharStreams.fromString(expression));
        PromQLParser parser = new PromQLParser(new CommonTokenStream(lexer));
        PromQLExprQueryVisitor visitor = new PromQLExprQueryVisitor(
            metricsQueryService, recordQueryService, aggregationQueryService, duration,
            PromQLApiHandler.QueryType.RANGE);
        return visitor.visit(parser.expression());
    }
}
