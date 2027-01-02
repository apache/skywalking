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

import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.skywalking.mqe.rt.operation.aggregatelabels.AggregateLabelsFunc;
import org.apache.skywalking.mqe.rt.operation.aggregatelabels.AggregateLabelsFuncFactory;
import org.apache.skywalking.mqe.rt.operation.aggregatelabels.AvgAggregateLabelsFunc;
import org.apache.skywalking.mqe.rt.operation.aggregatelabels.MaxAggregateLabelsFunc;
import org.apache.skywalking.mqe.rt.operation.aggregatelabels.MinAggregateLabelsFunc;
import org.apache.skywalking.mqe.rt.operation.aggregatelabels.SumAggregateLabelsFunc;
import org.apache.skywalking.oap.query.promql.entity.LabelValuePair;
import org.apache.skywalking.oap.query.promql.entity.MetricInfo;
import org.apache.skywalking.oap.query.promql.entity.MetricRangeData;
import org.apache.skywalking.oap.query.promql.entity.TimeValuePair;
import org.apache.skywalking.oap.query.promql.rt.exception.IllegalExpressionException;
import org.apache.skywalking.oap.query.promql.rt.result.MetricsRangeResult;
import org.apache.skywalking.oap.query.promql.rt.result.ParseResultType;
import org.apache.skywalking.oap.query.promql.rt.result.ScalarResult;
import org.apache.skywalking.oap.server.core.query.DurationUtils;
import org.apache.skywalking.oap.server.core.query.PointOfTime;
import org.apache.skywalking.oap.server.core.query.input.Duration;
import org.apache.skywalking.oap.server.core.query.type.KVInt;
import org.apache.skywalking.oap.server.core.query.type.MetricsValues;
import org.apache.skywalking.oap.server.library.util.StringUtil;
import org.apache.skywalking.promql.rt.grammar.PromQLParser;
import org.joda.time.format.PeriodFormatter;
import org.joda.time.format.PeriodFormatterBuilder;

import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toList;

public class PromOpUtils {

    static MetricsRangeResult matrixScalarBinaryOp(MetricsRangeResult matrix, Function<Double, Double> rangeValueOp) {
        MetricsRangeResult result = new MetricsRangeResult();
        result.setResultType(ParseResultType.METRICS_RANGE);
        result.setRangeExpression(matrix.isRangeExpression());
        result.setCalculated(true);
        matrix.getMetricDataList().forEach(metricData -> {
            MetricRangeData newData = new MetricRangeData();
            result.getMetricDataList().add(newData);
            newData.setMetric(metricData.getMetric());
            List<TimeValuePair> newValues = metricData.getValues().stream().map(value -> {
                double v = Double.parseDouble(value.getValue());
                return new TimeValuePair(
                    value.getTime(), formatIntermediateValue(rangeValueOp.apply(v))
                );

            }).collect(Collectors.toList());
            newData.setValues(newValues);
        });
        return result;
    }

    /**
     * A labeled metric without data has no series, any other metric has one series without values. An operation with
     * such a side has an empty result, as in Prometheus.
     */
    private static boolean hasNoData(final MetricsRangeResult matrix) {
        return matrix.getMetricDataList().stream().allMatch(data -> data.getValues().isEmpty());
    }

    static MetricsRangeResult matrixBinaryOp(MetricsRangeResult matrixLeft,
                                             MetricsRangeResult matrixRight,
                                             int opType) throws IllegalExpressionException {
        MetricsRangeResult result = new MetricsRangeResult();
        result.setResultType(ParseResultType.METRICS_RANGE);
        result.setRangeExpression(matrixLeft.isRangeExpression());
        result.setCalculated(true);
        if (hasNoData(matrixLeft) || hasNoData(matrixRight)) {
            return result;
        }
        if (matrixLeft.getMetricDataList().size() != matrixRight.getMetricDataList().size()) {
            throw new IllegalExpressionException(
                "The metric series count left does not match right.");
        }
        for (int i = 0; i < matrixLeft.getMetricDataList().size(); i++) {
            MetricRangeData dataLeft = matrixLeft.getMetricDataList().get(i);
            MetricRangeData dataRight = matrixRight.getMetricDataList().get(i);
            if (!dataLeft.getMetric().getLabels().equals(dataRight.getMetric().getLabels())) {
                throw new IllegalExpressionException(
                    "The metric info result left in conformity with right.");
            }
            if (dataLeft.getValues().size() != dataRight.getValues().size()) {
                throw new IllegalExpressionException(
                    "The metric value range left in conformity with right.");
            }
            MetricRangeData newData = new MetricRangeData();
            result.getMetricDataList().add(newData);
            newData.setMetric(dataLeft.getMetric());
            List<TimeValuePair> newValues = new ArrayList<>();
            newData.setValues(newValues);
            for (int j = 0; j < dataLeft.getValues().size(); j++) {
                double lv = Double.parseDouble(dataLeft.getValues().get(j).getValue());
                double rv = Double.parseDouble(dataRight.getValues().get(j).getValue());
                newValues.add(new TimeValuePair(
                    dataLeft.getValues().get(j).getTime(),
                    formatIntermediateValue(scalarBinaryOp(lv, rv, opType))
                ));
            }
        }
        return result;
    }

    static MetricsRangeResult matrixAggregateOp(MetricsRangeResult result, int funcType, List<String> groupingBy) {
        List<MetricRangeData> metricDataList = result.getMetricDataList();
        Map<List<LabelValuePair>, List<MetricRangeData>> groupedResult = metricDataList
            .stream().collect(groupingBy(rangeData -> getLabels(groupingBy, rangeData), LinkedHashMap::new, toList()));

        MetricsRangeResult rangeResult = new MetricsRangeResult();
        rangeResult.setResultType(ParseResultType.METRICS_RANGE);
        rangeResult.setRangeExpression(result.isRangeExpression());
        rangeResult.setCalculated(result.isCalculated());
        AggregateLabelsFuncFactory factory = getAggregateFuncFactory(funcType);
        groupedResult.forEach((labels, dataList) -> {
            // Filtering can leave each series with a different set of timestamps.
            Map<Long, AggregateLabelsFunc> byTime = new TreeMap<>();
            for (MetricRangeData data : dataList) {
                for (TimeValuePair point : data.getValues()) {
                    if (StringUtil.isNotBlank(point.getValue())) {
                        byTime.computeIfAbsent(point.getTime(), time -> factory.getAggregateLabelsFunc())
                              .combine(Double.parseDouble(point.getValue()));
                    }
                }
            }
            List<TimeValuePair> values = new ArrayList<>(byTime.size());
            byTime.forEach((time, aggregate) -> values.add(new TimeValuePair(time, aggregate.getResult().toString())));
            MetricRangeData rangeData = new MetricRangeData();
            rangeData.setMetric(new MetricInfo(null));
            rangeData.getMetric().setLabels(labels);
            rangeData.setValues(values);
            rangeResult.getMetricDataList().add(rangeData);
        });

        return rangeResult;
    }

    private static AggregateLabelsFuncFactory getAggregateFuncFactory(int funcType) {
        switch (funcType) {
            case PromQLParser.AVG:
                return AvgAggregateLabelsFunc::new;
            case PromQLParser.SUM:
                return SumAggregateLabelsFunc::new;
            case PromQLParser.MAX:
                return MaxAggregateLabelsFunc::new;
            case PromQLParser.MIN:
                return MinAggregateLabelsFunc::new;
            default:
                throw new IllegalArgumentException("Unsupported aggregate function type: " + funcType);
        }
    }

    private static List<LabelValuePair> getLabels(List<String> groupingBy, MetricRangeData data) {
        return groupingBy.stream()
                         .map(
                             labelName ->
                                 data.getMetric().getLabels()
                                           .stream().filter(label -> labelName.equals(label.getLabelName()))
                                           .findAny().orElseGet(() -> new LabelValuePair(labelName, ""))
                         )
                         .collect(toList());
    }

    static double scalarBinaryOp(double leftValue, double rightValue, int opType) {
        double calculatedResult = 0;
        switch (opType) {
            case PromQLParser.ADD:
                calculatedResult = leftValue + rightValue;
                break;
            case PromQLParser.SUB:
                calculatedResult = leftValue - rightValue;
                break;
            case PromQLParser.MUL:
                calculatedResult = leftValue * rightValue;
                break;
            case PromQLParser.DIV:
                calculatedResult = leftValue / rightValue;
                break;
            case PromQLParser.MOD:
                calculatedResult = leftValue % rightValue;
                break;
        }
        return calculatedResult;
    }

    static int scalarCompareOp(double leftValue, double rightValue, int opType) {
        int comparedResult = 0;
        switch (opType) {
            case PromQLParser.DEQ:
                comparedResult = boolToInt(leftValue == rightValue);
                break;
            case PromQLParser.NEQ:
                comparedResult = boolToInt(leftValue != rightValue);
                break;
            case PromQLParser.GT:
                comparedResult = boolToInt(leftValue > rightValue);
                break;
            case PromQLParser.LT:
                comparedResult = boolToInt(leftValue < rightValue);
                break;
            case PromQLParser.GTE:
                comparedResult = boolToInt(leftValue >= rightValue);
                break;
            case PromQLParser.LTE:
                comparedResult = boolToInt(leftValue <= rightValue);
                break;
        }
        return comparedResult;
    }

    /**
     * The operator that gives the same result when the two sides change places: {@code 1 < x} is {@code x > 1}.
     */
    static int swapOperands(int compareOpType) {
        switch (compareOpType) {
            case PromQLParser.GT:
                return PromQLParser.LT;
            case PromQLParser.LT:
                return PromQLParser.GT;
            case PromQLParser.GTE:
                return PromQLParser.LTE;
            case PromQLParser.LTE:
                return PromQLParser.GTE;
            default:
                return compareOpType;
        }
    }

    private static int boolToInt(boolean v) {
        return v ? 1 : 0;
    }

    static MetricsRangeResult matrixScalarCompareOp(MetricsRangeResult matrix, ScalarResult scalar,
                                                    int opType, boolean boolModifier) {
        MetricsRangeResult result = new MetricsRangeResult();
        result.setResultType(ParseResultType.METRICS_RANGE);
        result.setRangeExpression(matrix.isRangeExpression());
        if (!boolModifier) {
            result.setCalculated(matrix.isCalculated());
        }
        matrix.getMetricDataList().forEach(metricData -> {
            MetricRangeData newData = new MetricRangeData();
            result.getMetricDataList().add(newData);
            newData.setMetric(metricData.getMetric());

            List<TimeValuePair> newValues;
            if (boolModifier) {
                newValues = metricData.getValues()
                                      .stream()
                                      .map(timeValuePair -> {
                                          return new TimeValuePair(
                                              timeValuePair.getTime(),
                                              Integer.toString(scalarCompareOp(
                                                  Double.parseDouble(timeValuePair.getValue()),
                                                  scalar.getValue(), opType
                                              ))
                                          );
                                      })
                                      .collect(Collectors.toList());
            } else {
                newValues = metricData.getValues()
                                      .stream()
                                      .filter(timeValuePair ->
                                                  scalarCompareOp(
                                                      Double.parseDouble(timeValuePair.getValue()),
                                                      scalar.getValue(), opType
                                                  ) == 1
                                      )
                                      .collect(Collectors.toList());
            }
            newData.setValues(newValues);
        });
        return result;
    }

    static MetricsRangeResult matrixCompareOp(MetricsRangeResult matrixLeft,
                                              MetricsRangeResult matrixRight,
                                              int opType, boolean boolModifier) throws IllegalExpressionException {
        MetricsRangeResult result = new MetricsRangeResult();
        result.setResultType(ParseResultType.METRICS_RANGE);
        result.setRangeExpression(matrixLeft.isRangeExpression());
        if (!boolModifier) {
            result.setCalculated(matrixLeft.isCalculated());
        }
        if (hasNoData(matrixLeft) || hasNoData(matrixRight)) {
            return result;
        }
        if (matrixLeft.getMetricDataList().size() != matrixRight.getMetricDataList().size()) {
            throw new IllegalExpressionException(
                "The metric series count left does not match right.");
        }
        for (int i = 0; i < matrixLeft.getMetricDataList().size(); i++) {
            MetricRangeData dataLeft = matrixLeft.getMetricDataList().get(i);
            MetricRangeData dataRight = matrixRight.getMetricDataList().get(i);
            if (!dataLeft.getMetric().getLabels().equals(dataRight.getMetric().getLabels())) {
                throw new IllegalExpressionException(
                    "The metric info result left in conformity with right.");
            }
            if (dataLeft.getValues().size() != dataRight.getValues().size()) {
                throw new IllegalExpressionException(
                    "The metric value range left in conformity with right.");
            }
            MetricRangeData newData = new MetricRangeData();
            result.getMetricDataList().add(newData);
            if (boolModifier) {
                // metric name should be removed between two matrix bool compare
                MetricInfo metricInfo = new MetricInfo(null);
                metricInfo.setLabels(dataLeft.getMetric().getLabels());
                newData.setMetric(metricInfo);
            } else {
                newData.setMetric(dataLeft.getMetric());
            }
            List<TimeValuePair> newValues = new ArrayList<>();
            newData.setValues(newValues);
            for (int j = 0; j < dataLeft.getValues().size(); j++) {
                double lv = Double.parseDouble(dataLeft.getValues().get(j).getValue());
                double rv = Double.parseDouble(dataRight.getValues().get(j).getValue());
                if (boolModifier) {
                    long time = dataLeft.getValues().get(j).getTime();
                    newValues.add(new TimeValuePair(time, Integer.toString(scalarCompareOp(lv, rv, opType))));
                } else {
                    if (scalarCompareOp(lv, rv, opType) == 1) {
                        newValues.add(dataLeft.getValues().get(j));
                    }
                }
            }
        }
        return result;
    }

    public static List<TimeValuePair> buildMatrixValues(Duration duration, String singleValue) {
        List<PointOfTime> times = duration.assembleDurationPoints();
        List<TimeValuePair> values = new ArrayList<>(times.size());
        for (PointOfTime time : times) {
            long retTimestampSec = DurationUtils.INSTANCE.parseToDateTime(
                                                    duration.getStep(), time.getPoint())
                                                         .getMillis() / 1000;
            TimeValuePair value = new TimeValuePair(
                retTimestampSec, singleValue);
            values.add(value);
        }
        return values;
    }

    static List<TimeValuePair> buildMatrixValues(Duration duration, MetricsValues metricsValues) {
        List<PointOfTime> times = duration.assembleDurationPoints();
        List<TimeValuePair> values = new ArrayList<>(times.size());
        for (int i = 0; i < times.size(); i++) {
            long retTimestampSec = DurationUtils.INSTANCE.parseToDateTime(
                                                    duration.getStep(), times.get(i).getPoint())
                                                         .getMillis() / 1000;
            KVInt kvInt = metricsValues.getValues().getValues().get(i);
            if (!kvInt.isEmptyValue()) {
                TimeValuePair value = new TimeValuePair(
                    retTimestampSec, Long.toString(kvInt.getValue()));
                values.add(value);
            }
        }
        return values;
    }

    /**
     * The value in a response, with two decimals. Prometheus writes an infinite value as {@code +Inf} or {@code -Inf}.
     */
    public static String formatDoubleValue(double v) {
        if (Double.isInfinite(v)) {
            return v > 0 ? "+Inf" : "-Inf";
        }
        DecimalFormat format = new DecimalFormat("#.##");
        return format.format(v);
    }

    /**
     * Keeps the full precision for the next operation. Only the final response is rounded, by {@link #formatDoubleValue}.
     */
    private static String formatIntermediateValue(double v) {
        String value = Double.toString(v);
        return value.endsWith(".0") ? value.substring(0, value.length() - 2) : value;
    }

    /**
     * Format duration string to org.joda.time.Duration.
     * Don't support year and month because the days vary in length.
     * @param duration such as "5d", "30m", "5d30m, "1w, "1w5d"
     * @return org.joda.time.Duration
     */
    public static org.joda.time.Duration formatDuration(String duration) {
        PeriodFormatter f = new PeriodFormatterBuilder()
            .appendWeeks().appendSuffix("w")
            .appendDays().appendSuffix("d")
            .appendHours().appendSuffix("h")
            .appendMinutes().appendSuffix("m")
            .appendSeconds().appendSuffix("s")
            .appendMillis().appendSuffix("ms")
            .toFormatter();
        return f.parsePeriod(duration).toStandardDuration();
    }
}
