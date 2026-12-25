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

import org.apache.skywalking.mqe.rt.exception.IllegalExpressionException;
import org.apache.skywalking.mqe.rt.grammar.MQEParser;
import org.apache.skywalking.oap.server.core.query.mqe.ExpressionResult;
import org.apache.skywalking.oap.server.core.query.mqe.ExpressionResultType;

public class BoolOp {
    private static final LROp BOOL_OP = new LROp() {
        @Override
        public double apply(final double left, final double right, final int opType) throws IllegalExpressionException {
            return boolOp(left, right, opType);
        }

        //No data is not a match: `&&` needs both sides, `||` is decided by the side which has data.
        @Override
        public boolean acceptsOneSide(final int opType) {
            return opType == MQEParser.OR;
        }
    };

    public static ExpressionResult doBoolOp(ExpressionResult left,
                                            ExpressionResult right,
                                            int opType) throws IllegalExpressionException {
        if (!checkExpression(left)) {
            throw new IllegalExpressionException(
                "Bool Operation: The result of the left expression is not a compare result.");
        }

        if (!checkExpression(right)) {
            throw new IllegalExpressionException(
                "Bool Operation: The result of the right expression is not a compare result.");
        }

        //The following operations need to know whether it is a labeled result, whatever data it has.
        //A labeled single value makes a series without labels a labeled one only if it has labels to join by.
        boolean isLabeledResult = left.isLabeledResult() && !isSingleWithSeries(left, right)
            || right.isLabeledResult() && !isSingleWithSeries(right, left);
        //A labeled metric without data has no label to match, so it is a condition for all labels of the other side.
        left.setLabeledResult(LROp.hasLabels(left));
        right.setLabeledResult(LROp.hasLabels(right));
        try {
            ExpressionResult result = LROp.doLROp(left, right, opType, BOOL_OP);
            result.setLabeledResult(isLabeledResult || result.isLabeledResult());
            return result;
        } catch (IllegalExpressionException e) {
            throw new IllegalExpressionException("Unsupported bool operation: " + e.getMessage());
        }
    }

    //bool with bool
    private static double boolOp(double leftValue, double rightValue, int opType) throws IllegalExpressionException {
        // this should not happen, but just in case
        if (!checkBool(leftValue)) {
            throw new IllegalExpressionException("Bool Operation: The result of the left expression is not 1 or 0.");
        }
        if (!checkBool(rightValue)) {
            throw new IllegalExpressionException("Bool Operation: The result of the right expression is not 1 or 0.");
        }
        switch (opType) {
            case MQEParser.AND:
                if (leftValue == 1 && rightValue == 1) {
                    return 1;
                } else {
                    return 0;
                }
            case MQEParser.OR:
                if (leftValue == 1 || rightValue == 1) {
                    return 1;
                } else {
                    return 0;
                }
            default:
                throw new IllegalExpressionException("Unsupported bool operation.");
        }
    }

    private static boolean isSingleWithSeries(ExpressionResult single, ExpressionResult series) {
        return single.getType() == ExpressionResultType.SINGLE_VALUE && series.getType() != ExpressionResultType.SINGLE_VALUE;
    }

    private static boolean checkExpression(ExpressionResult result) {
        return result.isBoolResult();
    }

    private static boolean checkBool(double v) {
        int i = (int) v;
        return i == 0 || i == 1;
    }
}
