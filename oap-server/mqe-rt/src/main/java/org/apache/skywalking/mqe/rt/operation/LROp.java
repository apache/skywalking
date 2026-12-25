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

package org.apache.skywalking.mqe.rt.operation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.skywalking.mqe.rt.exception.IllegalExpressionException;
import org.apache.skywalking.oap.server.core.query.mqe.ExpressionResult;
import org.apache.skywalking.oap.server.core.query.mqe.ExpressionResultType;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValue;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValues;
import org.apache.skywalking.oap.server.core.query.type.KeyValue;

@FunctionalInterface
public interface LROp {

    double apply(double left, double right, int opType) throws IllegalExpressionException;

    /**
     * Whether the value of one side is the result when the other side has no value. If not, the result has no value.
     */
    default boolean acceptsOneSide(int opType) {
        return false;
    }

    static ExpressionResult doLROp(ExpressionResult left,
                                          ExpressionResult right,
                                          int opType, LROp calculate) throws IllegalExpressionException {
        if (left.getType() == ExpressionResultType.SINGLE_VALUE && right.getType() == ExpressionResultType.SINGLE_VALUE) {
            return single2SingleBinaryOp(left, right, opType, calculate);
        } else if (isSeriesOrList(left) && right.getType() == ExpressionResultType.SINGLE_VALUE) {
            if (hasLabels(right)) {
                return many2LabeledSingleBinaryOp(left, right, opType, calculate);
            }
            return many2OneBinaryOp(left, right, opType, calculate);
        } else if (left.getType() == ExpressionResultType.SINGLE_VALUE && isSeriesOrList(right)) {
            if (hasLabels(left)) {
                return many2LabeledSingleBinaryOp(right, left, opType, swapSides(calculate));
            }
            return one2ManyBinaryOp(left, right, opType, calculate);
        } else if (left.getType() == ExpressionResultType.TIME_SERIES_VALUES && right.getType() == ExpressionResultType.TIME_SERIES_VALUES) {
            return seriesBinaryOp(left, right, opType, calculate);
        }

        throw new IllegalExpressionException("Unsupported operation.");
    }

    private static boolean isSeriesOrList(ExpressionResult result) {
        return result.getType() == ExpressionResultType.TIME_SERIES_VALUES
            || result.getType() == ExpressionResultType.SORTED_LIST
            || result.getType() == ExpressionResultType.RECORD_LIST;
    }

    /**
     * A labeled metric without data is a labeled result which only has one entry without labels.
     * There is no label to join by.
     */
    static boolean hasLabels(ExpressionResult result) {
        return result.isLabeledResult()
            && !(result.getResults().size() == 1 && result.getResults().get(0).getMetric().getLabels().isEmpty());
    }

    private static LROp swapSides(LROp calculate) {
        return new LROp() {
            @Override
            public double apply(final double left, final double right, final int opType) throws IllegalExpressionException {
                return calculate.apply(right, left, opType);
            }

            @Override
            public boolean acceptsOneSide(final int opType) {
                return calculate.acceptsOneSide(opType);
            }
        };
    }

    //series or list with labeled single value, the entries of the series or list are kept, also those of the same labels
    private static ExpressionResult many2LabeledSingleBinaryOp(ExpressionResult manyResult,
                                                               ExpressionResult singleResult,
                                                               int opType, LROp calculate) throws IllegalExpressionException {
        if (manyResult.isLabeledResult() && manyResult.getResults().isEmpty()) {
            return manyResult;
        }
        manyResult.setLabeledResult(hasLabels(manyResult));
        ExpressionResult result = seriesBinaryOp(
            manyResult, repeatSingleValues(singleResult, manyResult), opType, calculate);
        //The query protocol requires one entry in a list result
        if (result.getType() != ExpressionResultType.TIME_SERIES_VALUES && result.getResults().size() != 1) {
            throw new IllegalExpressionException(
                "List with Single Labeled, the result must have one label, but has " + result.getResults().size() + ".");
        }
        return result;
    }

    /**
     * Repeat the single value of each label for every value of the series or list, to join them label by label.
     */
    private static ExpressionResult repeatSingleValues(ExpressionResult single,
                                                       ExpressionResult seriesOrList) throws IllegalExpressionException {
        if (seriesOrList.getResults().isEmpty()) {
            throw new IllegalExpressionException("Single Labeled with Series or List, the series or list is empty.");
        }
        ExpressionResult repeated = new ExpressionResult();
        repeated.setType(seriesOrList.getType());
        repeated.setLabeledResult(true);
        for (MQEValues singleValues : single.getResults()) {
            if (singleValues.getValues().size() != 1) {
                throw new IllegalExpressionException("Single Labeled with Series or List, single result is empty or has more than one value.");
            }
            MQEValue singleValue = singleValues.getValues().get(0);
            MQEValues mqeValues = new MQEValues();
            mqeValues.setMetric(singleValues.getMetric());
            for (MQEValue value : seriesOrList.getResults().get(0).getValues()) {
                MQEValue mqeValue = new MQEValue();
                mqeValue.setId(value.getId());
                mqeValue.setOwner(value.getOwner());
                mqeValue.setTraceID(value.getTraceID());
                mqeValue.setDoubleValue(singleValue.getDoubleValue());
                mqeValue.setEmptyValue(singleValue.isEmptyValue());
                mqeValues.getValues().add(mqeValue);
            }
            repeated.getResults().add(mqeValues);
        }
        return repeated;
    }

    //series with series
    private static ExpressionResult seriesBinaryOp(ExpressionResult seriesLeft,
                                                   ExpressionResult seriesRight,
                                                   int opType, LROp calculate) throws IllegalExpressionException {
        ExpressionResult result = new ExpressionResult();
        if (!seriesLeft.isLabeledResult() && !seriesRight.isLabeledResult()) { // no labeled with no labeled
            result = seriesNoLabeled(seriesLeft, seriesRight, opType, calculate);
        } else if (seriesLeft.isLabeledResult() && !seriesRight.isLabeledResult()) { // labeled with no labeled
            result = seriesLabeledWithNoLabeled(seriesLeft, seriesRight, opType, calculate);
        } else if (!seriesLeft.isLabeledResult() && seriesRight.isLabeledResult()) { // no labeled with labeled
            result = seriesNoLabeledWithLabeled(seriesLeft, seriesRight, opType, calculate);
        } else { // labeled with labeled
            result = seriesLabeledWithLabeled(seriesLeft, seriesRight, opType, calculate);
        }

        return result;
    }

    private static ExpressionResult single2SingleBinaryOp(ExpressionResult singleLeft,
                                                          ExpressionResult singleRight,
                                                          int opType, LROp calculate) throws IllegalExpressionException {
        if (!singleLeft.isLabeledResult() && !singleRight.isLabeledResult()) { // no labeled with no labeled
            return single2SingleNoLabeled(singleLeft, singleRight, opType, calculate);
        } else if (singleLeft.isLabeledResult() && !singleRight.isLabeledResult()) { // labeled with no labeled
            return many2OneBinaryOp(singleLeft, singleRight, opType, calculate);
        } else if (!singleLeft.isLabeledResult() && singleRight.isLabeledResult()) { // no labeled with labeled
            return one2ManyBinaryOp(singleLeft, singleRight, opType, calculate);
        } else { // labeled with labeled
            return single2SingleLabeled(singleLeft, singleRight, opType, calculate);
        }
    }

    private static ExpressionResult single2SingleNoLabeled(ExpressionResult singleLeft,
                                                          ExpressionResult singleRight,
                                                          int opType, LROp calculate) throws IllegalExpressionException {
        if (singleLeft.getResults().isEmpty() ||
            singleLeft.getResults().get(0).getValues().size() != 1) {
            throw new IllegalExpressionException("Single to Single, left result is empty or has more than one value.");
        }

        if (singleRight.getResults().isEmpty() ||
            singleRight.getResults().get(0).getValues().size() != 1) {
            throw new IllegalExpressionException("Single to Single, right result is empty or has more than one value.");
        }

        ExpressionResult result = new ExpressionResult();
        MQEValue mqeValue = new MQEValue();
        MQEValues mqeValues = new MQEValues();
        mqeValues.getValues().add(mqeValue);
        result.getResults().add(mqeValues);
        result.setType(ExpressionResultType.SINGLE_VALUE);

        MQEValue left = singleLeft.getResults().get(0).getValues().get(0);
        MQEValue right = singleRight.getResults().get(0).getValues().get(0);
        calculateValue(mqeValue, left, right, opType, calculate);
        return result;
    }

    /**
     * Set the result of two values to the target, which can be one of them.
     */
    private static void calculateValue(MQEValue target, MQEValue left, MQEValue right,
                                       int opType, LROp calculate) throws IllegalExpressionException {
        if (!left.isEmptyValue() && !right.isEmptyValue()) {
            double value = calculate.apply(left.getDoubleValue(), right.getDoubleValue(), opType);
            //The result of a division by zero is not a number to compare or aggregate with
            if (Double.isFinite(value)) {
                target.setDoubleValue(value);
            } else {
                target.setEmptyValue(true);
            }
        } else if (calculate.acceptsOneSide(opType) && left.isEmptyValue() != right.isEmptyValue()) {
            target.setDoubleValue(left.isEmptyValue() ? right.getDoubleValue() : left.getDoubleValue());
            target.setEmptyValue(false);
        } else {
            target.setEmptyValue(true);
        }
    }

    /**
     * Set the result of a value whose labels the other side doesn't have.
     */
    private static void calculateUnmatchedValue(MQEValue value, int opType, LROp calculate) {
        if (!calculate.acceptsOneSide(opType)) {
            value.setEmptyValue(true);
        }
    }

    /**
     * Add the labels that only the right side has, if one side is enough. Entries of the same labels are combined.
     */
    private static void addRightOnlyLabels(ExpressionResult left, ExpressionResult right,
                                           int opType, LROp calculate) throws IllegalExpressionException {
        if (!calculate.acceptsOneSide(opType)) {
            return;
        }
        Set<Set<KeyValue>> labelsL = new HashSet<>();
        left.getResults().forEach(mqeValuesL -> labelsL.add(new HashSet<>(mqeValuesL.getMetric().getLabels())));
        Map<Set<KeyValue>, MQEValues> rightOnly = new HashMap<>();
        List<MQEValues> results = new ArrayList<>(left.getResults());
        for (MQEValues mqeValuesR : right.getResults()) {
            Set<KeyValue> labels = new HashSet<>(mqeValuesR.getMetric().getLabels());
            if (labelsL.contains(labels)) {
                continue;
            }
            if (!results.isEmpty() && results.get(0).getValues().size() != mqeValuesR.getValues().size()) {
                throw new IllegalExpressionException("Labeled with Labeled, left and right value size not equal.");
            }
            MQEValues added = rightOnly.putIfAbsent(labels, mqeValuesR);
            if (added == null) {
                results.add(mqeValuesR);
                continue;
            }
            for (int i = 0; i < added.getValues().size(); i++) {
                MQEValue value = added.getValues().get(i);
                calculateValue(value, value, mqeValuesR.getValues().get(i), opType, calculate);
            }
        }
        left.setResults(results);
    }

    private static ExpressionResult single2SingleLabeled(ExpressionResult singleLeft,
                                                           ExpressionResult singleRight,
                                                           int opType, LROp calculate) throws IllegalExpressionException {
        Map<Set<KeyValue>, List<MQEValue>> labelMapR = new HashMap<>();
        singleRight.getResults().forEach(mqeValuesR -> {
            labelMapR.put(new HashSet<>(mqeValuesR.getMetric().getLabels()), mqeValuesR.getValues());
        });
        for (MQEValues mqeValuesL : singleLeft.getResults()) {
            if (mqeValuesL.getValues().size() != 1) {
                throw new IllegalExpressionException("Single Labeled to Single Labeled, left labeled result is empty or has more than one value.");
            }
            //reserve left metric info
            MQEValue valueL = mqeValuesL.getValues().get(0);
            List<MQEValue> mqeValuesR = labelMapR.get(new HashSet<>(mqeValuesL.getMetric().getLabels()));
            if (mqeValuesR == null) {
                calculateUnmatchedValue(valueL, opType, calculate);
            } else {
                if (mqeValuesR.size() != 1) {
                    throw new IllegalExpressionException("Single Labeled to Single Labeled, right labeled result has more than one value.");
                }
                calculateValue(valueL, valueL, mqeValuesR.get(0), opType, calculate);
            }
        }
        addRightOnlyLabels(singleLeft, singleRight, opType, calculate);

        return singleLeft;
    }

    //series or list or labeled single value with no labeled single value
    private static ExpressionResult many2OneBinaryOp(ExpressionResult manyResult,
                                                     ExpressionResult singleResult,
                                                     int opType, LROp calculate) throws IllegalExpressionException {
        if (singleResult.getResults().isEmpty() ||
            singleResult.getResults().get(0).getValues().size() != 1) {
            throw new IllegalExpressionException("Many to One, single result is empty or has more than one value.");
        }
        if (isOnlySide(singleResult, manyResult, opType, calculate)) {
            return singleResult;
        }
        MQEValue singleValue = singleResult.getResults().get(0).getValues().get(0);
        for (MQEValues mqeValues : manyResult.getResults()) {
            for (MQEValue mqeValue : mqeValues.getValues()) {
                calculateValue(mqeValue, mqeValue, singleValue, opType, calculate);
            }
        }
        return manyResult;
    }

    //no labeled single value with series or list or labeled single value
    private static ExpressionResult one2ManyBinaryOp(ExpressionResult singleResult,
                                                     ExpressionResult manyResult,
                                                     int opType, LROp calculate) throws IllegalExpressionException {
        if (singleResult.getResults().isEmpty() ||
            singleResult.getResults().get(0).getValues().size() != 1) {
            throw new IllegalExpressionException("One to Many, single result is empty or has more than one value.");
        }
        if (isOnlySide(singleResult, manyResult, opType, calculate)) {
            return singleResult;
        }
        MQEValue singleValue = singleResult.getResults().get(0).getValues().get(0);
        for (MQEValues mqeValues : manyResult.getResults()) {
            for (MQEValue mqeValue : mqeValues.getValues()) {
                calculateValue(mqeValue, singleValue, mqeValue, opType, calculate);
            }
        }
        return manyResult;
    }

    /**
     * Whether the no labeled side is the whole result, as the labeled side has no entry.
     */
    private static boolean isOnlySide(ExpressionResult noLabeled, ExpressionResult labeled,
                                      int opType, LROp calculate) {
        return calculate.acceptsOneSide(opType)
            && labeled.getResults().isEmpty()
            && labeled.getType() == noLabeled.getType();
    }

    private static ExpressionResult seriesNoLabeled(ExpressionResult seriesLeft,
                                                    ExpressionResult seriesRight,
                                                    int opType, LROp calculate) throws IllegalExpressionException {
        if (seriesLeft.getResults().isEmpty() || seriesRight.getResults().isEmpty()) {
            throw new IllegalExpressionException("Series No Labeled, left or right result is empty.");
        }
        MQEValues mqeValuesL = seriesLeft.getResults().get(0);
        MQEValues mqeValuesR = seriesRight.getResults().get(0);
        if (mqeValuesL.getValues().size() != mqeValuesR.getValues().size()) {
            throw new IllegalExpressionException("Series No Labeled, left and right series value size not equal.");
        }
        for (int i = 0; i < mqeValuesL.getValues().size(); i++) {
            //clean metric info
            MQEValue valueL = mqeValuesL.getValues().get(i);
            //time should be mapped
            calculateValue(valueL, valueL, mqeValuesR.getValues().get(i), opType, calculate);
        }

        return seriesLeft;
    }

    private static ExpressionResult seriesLabeledWithNoLabeled(ExpressionResult seriesLeft,
                                                               ExpressionResult seriesRight,
                                                               int opType, LROp calculate) throws IllegalExpressionException {
        if (seriesRight.getResults().isEmpty()) {
            throw new IllegalExpressionException("Series Labeled with No Labeled, no labeled result is empty.");
        }
        if (isOnlySide(seriesRight, seriesLeft, opType, calculate)) {
            return seriesRight;
        }
        MQEValues mqeValuesR = seriesRight.getResults().get(0);
        for (MQEValues mqeValuesL : seriesLeft.getResults()) {
            if (mqeValuesL.getValues().size() != mqeValuesR.getValues().size()) {
                throw new IllegalExpressionException("Series Labeled with No Labeled, left and right series value size not equal.");
            }
            for (int i = 0; i < mqeValuesL.getValues().size(); i++) {
                //reserve left metric info
                MQEValue valueL = mqeValuesL.getValues().get(i);
                calculateValue(valueL, valueL, mqeValuesR.getValues().get(i), opType, calculate);
            }
        }

        return seriesLeft;
    }

    private static ExpressionResult seriesNoLabeledWithLabeled(ExpressionResult seriesLeft,
                                                               ExpressionResult seriesRight,
                                                               int opType, LROp calculate) throws IllegalExpressionException {
        if (seriesLeft.getResults().isEmpty()) {
            throw new IllegalExpressionException("Series No Labeled with Labeled, no labeled result is empty.");
        }
        if (isOnlySide(seriesLeft, seriesRight, opType, calculate)) {
            return seriesLeft;
        }
        MQEValues mqeValuesL = seriesLeft.getResults().get(0);
        for (MQEValues mqeValuesR : seriesRight.getResults()) {
            if (mqeValuesL.getValues().size() != mqeValuesR.getValues().size()) {
                throw new IllegalExpressionException("Series No Labeled with Labeled, left and right series value size not equal.");
            }
            for (int i = 0; i < mqeValuesL.getValues().size(); i++) {
                //reserve right metric info, the left values are used by all labels of the right
                MQEValue valueR = mqeValuesR.getValues().get(i);
                calculateValue(valueR, mqeValuesL.getValues().get(i), valueR, opType, calculate);
            }
        }

        return seriesRight;
    }

    private static ExpressionResult seriesLabeledWithLabeled(ExpressionResult seriesLeft,
                                                             ExpressionResult seriesRight,
                                                             int opType, LROp calculate) throws IllegalExpressionException {
        Map<Set<KeyValue>, List<MQEValue>> labelMapR = new HashMap<>();
        seriesRight.getResults().forEach(mqeValuesR -> {
            labelMapR.put(new HashSet<>(mqeValuesR.getMetric().getLabels()), mqeValuesR.getValues());
        });
        for (MQEValues mqeValuesL : seriesLeft.getResults()) {
            for (int i = 0; i < mqeValuesL.getValues().size(); i++) {
                //reserve left metric info
                MQEValue valueL = mqeValuesL.getValues().get(i);
                List<MQEValue> mqeValuesR = labelMapR.get(new HashSet<>(mqeValuesL.getMetric().getLabels()));
                if (mqeValuesR == null) {
                    calculateUnmatchedValue(valueL, opType, calculate);
                } else {
                    if (mqeValuesR.size() != mqeValuesL.getValues().size()) {
                        throw new IllegalExpressionException("Series Labeled with Labeled, left and right series value size not equal.");
                    }
                    calculateValue(valueL, valueL, mqeValuesR.get(i), opType, calculate);
                }
            }
        }
        addRightOnlyLabels(seriesLeft, seriesRight, opType, calculate);

        return seriesLeft;
    }
}
