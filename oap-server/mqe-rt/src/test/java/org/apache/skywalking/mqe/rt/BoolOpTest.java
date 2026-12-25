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

package org.apache.skywalking.mqe.rt;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.apache.skywalking.mqe.rt.exception.IllegalExpressionException;
import org.apache.skywalking.mqe.rt.grammar.MQEParser;
import org.apache.skywalking.mqe.rt.operation.BoolOp;
import org.apache.skywalking.oap.server.core.query.mqe.ExpressionResult;
import org.apache.skywalking.oap.server.core.query.mqe.ExpressionResultType;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValue;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValues;
import org.apache.skywalking.oap.server.core.query.type.KeyValue;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class BoolOpTest {
    private final MockData mockData = new MockData();

    @Test
    public void boolOpNoLabeledTest() throws IllegalExpressionException {
        ExpressionResult left = mockData.newSingleResult(1);
        left.setBoolResult(true);
        ExpressionResult right = mockData.newSingleResult(0);
        right.getResults().get(0).getValues().get(0).setEmptyValue(false);
        right.setBoolResult(true);
        ExpressionResult andResult = BoolOp.doBoolOp(left, right, MQEParser.AND);
        Assertions.assertEquals(ExpressionResultType.SINGLE_VALUE, andResult.getType());

        Assertions.assertEquals(0, andResult.getResults().get(0).getValues().get(0).getDoubleValue());
        left = mockData.newSingleResult(1);
        left.setBoolResult(true);
        right = mockData.newSingleResult(0);
        right.getResults().get(0).getValues().get(0).setEmptyValue(false);
        right.setBoolResult(true);
        ExpressionResult orResult = BoolOp.doBoolOp(left, right, MQEParser.OR);
        Assertions.assertEquals(1, orResult.getResults().get(0).getValues().get(0).getDoubleValue());
        Assertions.assertEquals(ExpressionResultType.SINGLE_VALUE, orResult.getType());
    }

    @Test
    public void boolOpLabeledTest() throws IllegalExpressionException {
        ExpressionResult left = mockData.newSingleLabeledResult(1, 0);
        left.setBoolResult(true);
        left.getResults().get(1).getValues().get(0).setEmptyValue(false);

        ExpressionResult right = mockData.newSingleLabeledResult(0, 1);
        right.getResults().get(0).getValues().get(0).setEmptyValue(false);
        right.setBoolResult(true);

        ExpressionResult andResult = BoolOp.doBoolOp(left, right, MQEParser.AND);

        Assertions.assertEquals(0, andResult.getResults().get(0).getValues().get(0).getDoubleValue());
        Assertions.assertEquals(0, andResult.getResults().get(1).getValues().get(0).getDoubleValue());
        Assertions.assertEquals(ExpressionResultType.SINGLE_VALUE, andResult.getType());

        left = mockData.newSingleLabeledResult(1, 0);
        left.setBoolResult(true);
        left.getResults().get(1).getValues().get(0).setEmptyValue(false);

        right = mockData.newSingleLabeledResult(0, 1);
        right.getResults().get(0).getValues().get(0).setEmptyValue(false);
        right.setBoolResult(true);
        ExpressionResult orResult = BoolOp.doBoolOp(left, right, MQEParser.OR);
        Assertions.assertEquals(1, orResult.getResults().get(0).getValues().get(0).getDoubleValue());
        Assertions.assertEquals(1, orResult.getResults().get(1).getValues().get(0).getDoubleValue());
        Assertions.assertEquals(ExpressionResultType.SINGLE_VALUE, orResult.getType());
    }

    @Test
    public void andNeedsBothSides() throws IllegalExpressionException {
        // the label 1 is only on the left, the label 3 is only on the right
        ExpressionResult result = BoolOp.doBoolOp(
            labeled(value("1", 1.0), value("2", 1.0)), labeled(value("2", 1.0), value("3", 1.0)), MQEParser.AND);
        Assertions.assertEquals("1=[null] 2=[1]", describe(result));

        // a series without labels applies to every label, and the gap of one label is not a gap of the others
        result = BoolOp.doBoolOp(
            noLabeled(1.0, null, 1.0), labeled(value("1", 1.0, 1.0, null), value("2", 1.0, 1.0, 1.0)), MQEParser.AND);
        Assertions.assertEquals("1=[1, null, null] 2=[1, null, 1]", describe(result));

        Assertions.assertEquals("=[1, 0, null, null, null]", describe(BoolOp.doBoolOp(
            noLabeled(1.0, 0.0, 1.0, null, null), noLabeled(1.0, 1.0, null, 1.0, null), MQEParser.AND)));
        Assertions.assertEquals("=[null]", describe(BoolOp.doBoolOp(
            noLabeled(1.0), noLabeled((Double) null), MQEParser.AND)));
        Assertions.assertEquals("1=[null]", describe(BoolOp.doBoolOp(
            labeled(value("1", 1.0)), noLabeled((Double) null), MQEParser.AND)));
        Assertions.assertEquals("1=[null]", describe(BoolOp.doBoolOp(
            noLabeled((Double) null), labeled(value("1", 1.0)), MQEParser.AND)));
        Assertions.assertEquals("1=[1, null, null]", describe(BoolOp.doBoolOp(
            labeled(value("1", 1.0, 1.0, null)), noLabeled(1.0, null, 1.0), MQEParser.AND)));
    }

    @Test
    public void orIsDecidedByTheSideWithData() throws IllegalExpressionException {
        ExpressionResult result = BoolOp.doBoolOp(
            labeled(value("1", 1.0), value("2", 0.0)), labeled(value("2", 0.0), value("3", 1.0), value("4", 0.0)),
            MQEParser.OR);
        Assertions.assertEquals("1=[1] 2=[0] 3=[1] 4=[0]", describe(result));

        // relabels can give several entries the same labels
        result = BoolOp.doBoolOp(
            labeled(value("1", 1.0, 0.0)), labeled(value("3", 1.0, null), value("3", null, 1.0)), MQEParser.OR);
        Assertions.assertEquals("1=[1, 0] 3=[1, 1]", describe(result));
        Assertions.assertThrows(IllegalExpressionException.class, () -> BoolOp.doBoolOp(
            labeled(value("1", 1.0, 0.0)), labeledSeries(value("3", 1.0)), MQEParser.OR));

        result = BoolOp.doBoolOp(
            labeled(value("1", 1.0, null)), labeled(value("1", null, 0.0), value("2", null, 1.0)), MQEParser.OR);
        Assertions.assertEquals("1=[1, 0] 2=[null, 1]", describe(result));

        result = BoolOp.doBoolOp(
            noLabeled(1.0, null, 0.0), labeled(value("1", null, 1.0, null), value("2", 0.0, null, 1.0)), MQEParser.OR);
        Assertions.assertEquals("1=[1, 1, 0] 2=[1, null, 1]", describe(result));

        Assertions.assertEquals("=[1, 0, 1, 1, null]", describe(BoolOp.doBoolOp(
            noLabeled(1.0, 0.0, 1.0, null, null), noLabeled(0.0, 0.0, null, 1.0, null), MQEParser.OR)));
        Assertions.assertEquals("=[1]", describe(BoolOp.doBoolOp(
            noLabeled((Double) null), noLabeled(1.0), MQEParser.OR)));
        Assertions.assertEquals("1=[0] 2=[1]", describe(BoolOp.doBoolOp(
            labeled(value("1", 0.0), value("2", 1.0)), noLabeled((Double) null), MQEParser.OR)));
        Assertions.assertEquals("1=[0] 2=[1]", describe(BoolOp.doBoolOp(
            noLabeled((Double) null), labeled(value("1", 0.0), value("2", 1.0)), MQEParser.OR)));
        // a series with a single value
        Assertions.assertEquals("=[0, 1, null]", describe(BoolOp.doBoolOp(
            noLabeled(0.0, 1.0, null), noLabeled((Double) null), MQEParser.OR)));
        Assertions.assertEquals("=[1, 1, 1]", describe(BoolOp.doBoolOp(
            noLabeled(1.0), noLabeled(0.0, 1.0, null), MQEParser.OR)));
    }

    @Test
    public void orWithALabeledMetricWithoutData() throws IllegalExpressionException {
        // a labeled metric without data has one entry without labels
        for (ExpressionResult result : List.of(
            BoolOp.doBoolOp(labeled(value("1", 1.0)), labeled(value(null, (Double) null)), MQEParser.OR),
            BoolOp.doBoolOp(labeled(value(null, (Double) null)), labeled(value("1", 1.0)), MQEParser.OR))) {
            Assertions.assertEquals("1=[1]", describe(result));
        }
        for (ExpressionResult result : List.of(
            BoolOp.doBoolOp(noLabeled(1.0), labeled(value(null, (Double) null)), MQEParser.OR),
            BoolOp.doBoolOp(labeled(value(null, (Double) null)), noLabeled(1.0), MQEParser.OR))) {
            Assertions.assertEquals("=[1]", describe(result));
            Assertions.assertTrue(result.isLabeledResult());
            // it applies to every label
            result.setBoolResult(true);
            Assertions.assertEquals("1=[1] 2=[0]", describe(
                BoolOp.doBoolOp(result, labeled(value("1", 1.0), value("2", 0.0)), MQEParser.AND)));
        }

        // the selected label does not exist
        for (ExpressionResult result : List.of(
            BoolOp.doBoolOp(noLabeled(1.0), labeled(), MQEParser.OR),
            BoolOp.doBoolOp(labeled(), noLabeled(1.0), MQEParser.OR))) {
            Assertions.assertEquals("=[1]", describe(result));
            Assertions.assertTrue(result.isLabeledResult());
        }
        for (ExpressionResult result : List.of(
            BoolOp.doBoolOp(noLabeled(1.0, null), labeledSeries(), MQEParser.OR),
            BoolOp.doBoolOp(labeledSeries(), noLabeled(1.0, null), MQEParser.OR))) {
            Assertions.assertEquals("=[1, null]", describe(result));
        }
        Assertions.assertEquals("", describe(BoolOp.doBoolOp(noLabeled(1.0), labeled(), MQEParser.AND)));
    }

    @Test
    public void singleValueDoesNotGiveItsLabelsToASeries() throws IllegalExpressionException {
        for (ExpressionResult result : List.of(
            BoolOp.doBoolOp(labeled(value("1", 1.0)), noLabeled(1.0, 0.0), MQEParser.AND),
            BoolOp.doBoolOp(noLabeled(1.0, 0.0), labeled(value("1", 1.0)), MQEParser.AND))) {
            Assertions.assertEquals("=[1, 0]", describe(result));
            Assertions.assertFalse(result.isLabeledResult());
        }
        Assertions.assertTrue(BoolOp.doBoolOp(
            noLabeled(1.0), labeled(value("1", 1.0, 0.0)), MQEParser.AND).isLabeledResult());
    }

    private ExpressionResult noLabeled(Double... values) {
        ExpressionResult result = labeled(value(null, values));
        result.setLabeledResult(false);
        return result;
    }

    private ExpressionResult labeledSeries(MQEValues... labels) {
        ExpressionResult result = labeled(labels);
        result.setType(ExpressionResultType.TIME_SERIES_VALUES);
        return result;
    }

    private ExpressionResult labeled(MQEValues... labels) {
        boolean single = Arrays.stream(labels).allMatch(values -> values.getValues().size() == 1);
        ExpressionResult result = mockData.newEmptyResult(
            single ? ExpressionResultType.SINGLE_VALUE : ExpressionResultType.TIME_SERIES_VALUES, true);
        result.getResults().addAll(Arrays.asList(labels));
        result.setBoolResult(true);
        return result;
    }

    /**
     * @param values 1 is true, 0 is false, null is no data
     */
    private MQEValues value(String label, Double... values) {
        MQEValues mqeValues = new MQEValues();
        if (label != null) {
            mqeValues.setMetric(mockData.newMetadata("label", label));
        }
        for (Double value : values) {
            MQEValue mqeValue = new MQEValue();
            mqeValue.setEmptyValue(value == null);
            mqeValue.setDoubleValue(value == null ? 0 : value);
            mqeValues.getValues().add(mqeValue);
        }
        return mqeValues;
    }

    private String describe(ExpressionResult result) {
        return result.getResults().stream().map(
            mqeValues -> mqeValues.getMetric().getLabels().stream().map(KeyValue::getValue).collect(Collectors.joining())
                + "=" + mqeValues.getValues().stream().map(
                    value -> value.isEmptyValue() ? "null" : String.valueOf((int) value.getDoubleValue())
                ).collect(Collectors.toList())
        ).collect(Collectors.joining(" "));
    }
}
