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
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.skywalking.mqe.rt.exception.IllegalExpressionException;
import org.apache.skywalking.mqe.rt.grammar.MQEParser;
import org.apache.skywalking.oap.server.core.query.mqe.ExpressionResult;
import org.apache.skywalking.oap.server.core.query.mqe.ExpressionResultType;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValue;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValues;

/**
 * When a result has multiple label value groups, it is often required to sort the values of these groups.
 * SortValuesOp is used to sort and pick the top N label value groups, which according to
 * the values of a given ExpressionResult and based on the specified order, limit and aggregation type.
 *
 * It first performs aggregation on the results, then sorts them according to the specified order (ascending or descending),
 * and finally limits the number of results if a limit is provided.
 *
 * for example, the following metrics in time series T1 and T2:
 * T1:
 * http_requests_total{service="api"}   160
 * http_requests_total{service="web"}   120
 * http_requests_total{service="auth"}  80
 *
 * T2:
 * http_requests_total{service="api"}   100
 * http_requests_total{service="web"}   180
 * http_requests_total{service="auth"}  10
 *
 * We can use SortValuesOp to pick the top 2 services with the most avg requests in descending order:
 * `sort_values(http_requests_total, 2, desc, avg)`
 * The result will be:
 * T1:
 * http_requests_total{service="web"}   120
 * http_requests_total{service="api"}   160
 *
 * T2:
 * http_requests_total{service="web"}   180
 * http_requests_total{service="api"}   100
 */
public class SortValuesOp {
    public static ExpressionResult doSortValuesOp(ExpressionResult expResult,
                                                  int limit,
                                                  int order,
                                                  int aggregationType) throws IllegalExpressionException {
        // no label result, no need to sort
        // a list only has one entry, there are no labels to sort
        if (!expResult.isLabeledResult()
            || expResult.getType() == ExpressionResultType.SORTED_LIST
            || expResult.getType() == ExpressionResultType.RECORD_LIST) {
            return expResult;
        }
        List<MQEValues> results = expResult.getResults();
        // the aggregation replaces the values and the type, keep the original ones
        List<List<MQEValue>> originalValues = results.stream().map(MQEValues::getValues).collect(Collectors.toList());
        ExpressionResultType originalType = expResult.getType();
        // a single value is sorted by itself
        if (originalType != ExpressionResultType.SINGLE_VALUE) {
            AggregationOp.doAggregationOp(expResult, aggregationType);
        }

        List<Integer> withData = new ArrayList<>();
        List<Integer> withoutData = new ArrayList<>();
        double[] sortValues = new double[results.size()];
        for (int i = 0; i < results.size(); i++) {
            if (originalValues.get(i).stream().allMatch(MQEValue::isEmptyValue)) {
                withoutData.add(i);
            } else {
                withData.add(i);
                sortValues[i] = results.get(i).getValues().get(0).getDoubleValue();
            }
        }
        Comparator<Integer> comparator = Comparator.comparingDouble(i -> sortValues[i]);
        withData.sort(order == MQEParser.ASC ? comparator : comparator.reversed());
        // a label without data has no value to sort by, so it is the last one in both orders
        withData.addAll(withoutData);

        expResult.setResults(withData.stream().limit(limit).map(i -> {
            MQEValues mqeValues = results.get(i);
            mqeValues.setValues(originalValues.get(i));
            return mqeValues;
        }).collect(Collectors.toList()));
        expResult.setType(originalType);
        return expResult;
    }
}
