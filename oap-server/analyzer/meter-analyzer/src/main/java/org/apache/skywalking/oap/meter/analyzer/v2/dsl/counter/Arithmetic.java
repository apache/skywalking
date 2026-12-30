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

package org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter;

/**
 * The operations between two samples with equal labels.
 */
public enum Arithmetic {
    PLUS, MINUS, MULTIPLY, DIVIDE, SAFE_DIVIDE;

    public double of(final double left, final double right) {
        switch (this) {
            case PLUS:
                return left + right;
            case MINUS:
                return left - right;
            case MULTIPLY:
                return left * right;
            case DIVIDE:
                return left / right;
            case SAFE_DIVIDE:
                return right == 0.0 ? 0.0 : left / right;
            default:
                throw new IllegalStateException("Unknown operation " + this);
        }
    }

    /**
     * Whether the result of two counter results is a result too. A sum is one as long as one side is. Every other
     * operation needs both, and neither may have left out a series: otherwise the growth of a sender can be in one side
     * only. A product or a quotient whose left side is 0 is 0 whatever the right side has left out, also if that is all
     * of it.
     *
     * @param leftMissing     the left side has no result
     * @param leftIncomplete  a series was left out of the left side
     * @param leftIsZero      the left side is 0
     * @param rightMissing    the right side has no result
     * @param rightIncomplete a series was left out of the right side
     * @return true if there is no result
     */
    public boolean isMissing(final boolean leftMissing, final boolean leftIncomplete, final boolean leftIsZero,
                             final boolean rightMissing, final boolean rightIncomplete) {
        if (this == PLUS) {
            return leftMissing && rightMissing;
        }
        if (leftMissing || leftIncomplete) {
            return true;
        }
        return rightIncomplete ? this == MINUS || !leftIsZero : rightMissing;
    }
}
