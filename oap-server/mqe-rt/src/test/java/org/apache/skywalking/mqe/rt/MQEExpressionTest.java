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
import java.util.stream.Collectors;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.apache.skywalking.mqe.rt.exception.ParseErrorListener;
import org.apache.skywalking.mqe.rt.grammar.MQELexer;
import org.apache.skywalking.mqe.rt.grammar.MQEParser;
import org.apache.skywalking.oap.server.core.query.enumeration.Step;
import org.apache.skywalking.oap.server.core.query.mqe.ExpressionResult;
import org.apache.skywalking.oap.server.core.query.mqe.ExpressionResultType;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValue;
import org.apache.skywalking.oap.server.core.query.mqe.MQEValues;
import org.apache.skywalking.oap.server.core.query.type.KeyValue;
import org.apache.skywalking.oap.server.core.query.type.debugging.DebuggingTraceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Evaluate whole expressions on mock metrics, see {@link MockMetricVisitor}.
 */
public class MQEExpressionTest {
    @AfterEach
    public void clean() {
        DebuggingTraceContext.TRACE_CONTEXT.remove();
    }

    @Test
    public void labeledSingleValueIsJoinedByLabel() {
        assertResult("{p=50}[-5, 5] {p=99}[-50, 50]", "percentile - avg(percentile)");
        assertResult("{p=50}[5, -5] {p=99}[50, -50]", "avg(percentile) - percentile");
        assertResult("{p=50}[0, 1] {p=99}[0, 1]", "percentile > avg(percentile)");
        // a series or list without labels is joined with each label
        assertResult("{p=50}[15, 25] {p=99}[150, 160]", "avg(percentile) + cpm - 10");
        assertResult("{p=50}[25, 35] {p=99}[160, 170]", "cpm + avg(percentile)");
        assertResult("{p=99}[1, 1]", "avg(percentile{p='99'}) > cpm");
        for (String expression : new String[] {
            "top_n(cpm, 2, des) + avg(percentile{p='99'})", "avg(percentile{p='99'}) + top_n(cpm, 2, des)"}) {
            ExpressionResult list = evaluate(expression);
            assertEquals(ExpressionResultType.SORTED_LIST, list.getType());
            assertEquals("{p=99}[160, 170]", describe(list));
            assertEquals("service_1", list.getResults().get(0).getValues().get(1).getId());
            assertTrue(list.isLabeledResult());
        }

        // two series of the same label
        String sameLabel = "relabels(percentile, p='50,99', p='50,50')";
        assertResult("{p=50}[25, 35] {p=50}[115, 215]", sameLabel + " + avg(percentile{p='50'})");
        assertResult("{p=50}[25, 35] {p=50}[115, 215]", "avg(percentile{p='50'}) + " + sameLabel);
        assertResult("{p=50}[1.5, 0.75] {p=50}[0.15, 0.075]", "avg(percentile{p='50'}) / " + sameLabel);

        // the label s=b has no single value to join
        assertResult("{s=a}[-4, 4] {s=b}[null, null]", "requests - avg(requests{s='a'})");
        assertResult("{s=a}[0, 1] {s=b}[1, 1]", "requests > 5 || avg(requests{s='b'}) > 5");
        assertResult("{s=a}[1, 1] {s=b}[1, 1]", "requests{s='a'} > 0 || avg(requests{s='b'}) > 5");
        assertResult("{s=a}[1, 1] {s=b}[null, null]", "requests > 0 && avg(requests{s='a'}) > 0");
        assertResult("{p=50}[0, 0] {p=99}[1, 1]", "avg(percentile) > 100 && cpm > 1");
        // the selected label does not exist
        assertResult("{s=a}[null, null] {s=b}[null, null]", "requests - avg(requests{s='c'})");
        assertResult("", "cpm - avg(requests{s='c'})");
        assertResult("{}[1, 1]", "cpm > 1 || avg(requests{s='c'}) > 1");
        assertResult("{s=a}[1, 9] {s=b}[6, null]", "(cpm > 1 || avg(requests{s='c'}) > 1) * requests");
        for (String noMatch : new String[] {
            "(cpm > 1 && avg(requests{s='c'}) > 1)", "(avg(requests{s='c'}) > 1 && cpm > 1)"}) {
            assertResult("", noMatch);
            assertResult("{}[1, 1]", noMatch + " || cpm > 1");
            assertResult("{s=a}[null, null] {s=b}[null, null]", "requests * " + noMatch);
            assertResult("", noMatch + " * requests");
        }
        assertResult("", "requests{s='c'} > 1 || avg(requests) > 1");
        assertResult("", "requests{s='c'} > 1 || avg(cpm) > 1");
        assertResult("", "avg(cpm) > 1 || requests{s='c'} > 1");
    }

    @Test
    public void listHasOneEntry() {
        String error = "List with Single Labeled, the result must have one label, but has ";
        assertEquals(
            "Unsupported binary operation: " + error + "2.", evaluate("top_n(cpm, 2, des) + avg(percentile)").getError());
        assertEquals(
            "Unsupported binary operation: " + error + "0.",
            evaluate("avg(percentile{p='42'}) - top_n(cpm, 2, des)").getError());
        String p50 = "top_n(cpm, 2, des) > avg(percentile{p='50'})";
        assertEquals(
            "Unsupported bool operation: " + error + "2.",
            evaluate(p50 + " || avg(percentile{p='99'}) > 80").getError());
        assertResult("{p=50}[null, null]", p50 + " && avg(percentile{p='99'}) > 80");
        assertResult("{p=50}[1, 1]", p50 + " || avg(percentile{p='50'}) > 1");
        for (String aggregation : new String[] {"avg", "latest"}) {
            ExpressionResult result = evaluate(
                "sort_values(top_n(cpm, 2, des) + avg(percentile{p='99'}), 1, des, " + aggregation + ")");
            assertEquals(ExpressionResultType.SORTED_LIST, result.getType());
            assertEquals("{p=99}[160, 170]", describe(result));
        }
    }

    @Test
    public void sortValuesUsesTheAggregation() {
        // a=[1, 9], b=[6, null]
        assertResult("{s=b}[6, null]", "sort_values(requests, 1, des, avg)");
        assertResult("{s=a}[1, 9]", "sort_values(requests, 1, des, sum)");
        assertResult("{s=a}[1, 9]", "sort_values(requests, 1, des, max)");
        assertResult("{s=b}[6, null]", "sort_values(requests, 1, des, min)");
        assertResult("{s=b}[6, null]", "sort_values(requests, 1, asc, max)");
        assertResult("{s=a}[1, 9] {s=b}[6, null]", "sort_values(requests, 5, des, latest)");
        assertResult("{s=a}[1, 9]", "sort_values(requests, 1, des, count)");
    }

    @Test
    public void sortValuesPutsLabelsWithoutDataLast() {
        // no=[null, null], n5=[-5, -5], n9=[-9, -9]
        for (String aggregation : new String[] {"avg", "sum", "max"}) {
            assertResult("{s=n5}[-5, -5] {s=n9}[-9, -9]", "sort_values(negative, 2, des, " + aggregation + ")");
            assertResult(
                "{s=n9}[-9, -9] {s=n5}[-5, -5] {s=no}[null, null]", "sort_values(negative, 3, asc, " + aggregation + ")");
        }
    }

    @Test
    public void sortValuesKeepsTheInput() {
        ExpressionResult result = evaluate("sort_values(avg(percentile), 1, des, latest)");
        assertEquals(ExpressionResultType.SINGLE_VALUE, result.getType());
        assertEquals("{p=99}[150]", describe(result));
        assertResult(
            "{p=x}[100, 200] {p=x}[10, 20]", "sort_values(relabels(percentile, p='50,99', p='x,x'), 2, des, avg)");
    }

    @Test
    public void aggregateLabelsByALabelOfSomeSeries() {
        // {s=a}, {s=b,z=1} and {s=c,z=1}
        assertResult("{z=}[1, 1] {z=1}[6, 6]", "aggregate_labels(partial, sum(z))");
        assertResult("{}[7, 7]", "aggregate_labels(partial, sum(not_exist))");
    }

    @Test
    public void divisionByZeroHasNoValue() {
        // errors=[0, 9], all=[0, 10]
        assertResult("{}[null, 0.9]", "errors / all");
        assertResult("{}[null, 0.1]", "1 / all");
        assertResult("{}[null, 9]", "errors % all");
        assertResult("{}[null, null]", "errors / 0");
        assertResult("{}[null]", "avg(errors) / 0");
        assertResult("{}[1]", "avg(errors / all) > 0.5");
        assertResult("{}[0]", "avg(1 / all) > 0.5");
        assertResult("{}[0, 0.5]", "errors / 18");
    }

    @Test
    public void andBindsTighterThanOr() {
        // true || true && false
        assertResult("{}[1]", "avg(cpm) > 1 || avg(cpm) > 1 && avg(cpm) > 1000");
        assertResult("{}[0]", "(avg(cpm) > 1 || avg(cpm) > 1) && avg(cpm) > 1000");
        assertResult("{}[1]", "avg(cpm) > 1000 && avg(cpm) > 1 || avg(cpm) > 1");
        assertResult("{}[0]", "avg(cpm) > 1000 && (avg(cpm) > 1 || avg(cpm) > 1)");
    }

    @Test
    public void boolResultEndsWhereAnotherOperationTakesIt() {
        for (String bool : new String[] {
            "cpm > 1", "(cpm > 1)", "((cpm > 1))", "cpm > 1 && cpm > 2", "(cpm > 1 && cpm > 2)", "(cpm > 1) || (cpm > 2)",
            "sum(cpm > 1 && cpm > 2) >= 1", "is_present(cpm) == 1"}) {
            assertTrue(evaluate(bool).isBoolResult(), bool);
        }
        for (String noBool : new String[] {
            "cpm", "(cpm)", "sum(cpm > 1)", "sum(cpm > 1 && cpm > 2)", "sum((cpm > 1) && (cpm > 2))", "abs(cpm > 1 || cpm > 2)",
            "(cpm > 1 && cpm > 2) + 1"}) {
            assertFalse(evaluate(noBool).isBoolResult(), noBool);
        }
        assertEquals(
            "Bool Operation: The result of the left expression is not a compare result.",
            evaluate("sum(cpm > 1 && cpm > 2) && cpm > 1").getError());
    }

    @Test
    public void textAfterTheExpressionIsAnError() {
        for (String expression : new String[] {
            "cpm 5", "cpm)", "avg(cpm) > 1 and avg(cpm) > 1000", "avg(cpm) > 1 AND avg(cpm) > 1000", "avg(cpm) > 1 cpm > 1"}) {
            assertThrows(ParseCancellationException.class, () -> evaluate(expression), expression);
        }
    }

    @Test
    public void relabelsKeepsTheErrorOfItsExpression() {
        assertEquals("Metric: [unknown] does not exist.", evaluate("relabels(unknown, p='50', p='P50')").getError());
        assertEquals(
            "The result of expression [cpm] is not a labeled result.",
            evaluate("relabels(cpm, p='50', p='P50')").getError());
    }

    private void assertResult(String expected, String expression) {
        ExpressionResult result = evaluate(expression);
        assertEquals(null, result.getError(), expression);
        assertEquals(expected, describe(result), expression);
    }

    private ExpressionResult evaluate(String expression) {
        MQELexer lexer = new MQELexer(CharStreams.fromString(expression));
        lexer.addErrorListener(new ParseErrorListener());
        MQEParser parser = new MQEParser(new CommonTokenStream(lexer));
        parser.addErrorListener(new ParseErrorListener());
        DebuggingTraceContext.TRACE_CONTEXT.set(new DebuggingTraceContext(expression, false, false));
        return new MockMetricVisitor().visit(parser.root().expression());
    }

    private String describe(ExpressionResult result) {
        return result.getResults().stream().map(
            mqeValues -> mqeValues.getMetric().getLabels().stream()
                                  .map(label -> label.getKey() + "=" + label.getValue())
                                  .collect(Collectors.joining(",", "{", "}"))
                + mqeValues.getValues().stream().map(
                    value -> value.isEmptyValue() ? "null" : String.valueOf(value.getDoubleValue()).replaceAll("\\.0$", "")
                ).collect(Collectors.toList())
        ).collect(Collectors.joining(" "));
    }

    /**
     * Every metric has 2 values, a null is no data. Labels can be selected by one value.
     */
    private static class MockMetricVisitor extends MQEVisitorBase {
        MockMetricVisitor() {
            super(null, Step.MINUTE);
        }

        @Override
        public ExpressionResult visitMetric(MQEParser.MetricContext ctx) {
            ExpressionResult result = new ExpressionResult();
            result.setType(ctx.parent instanceof MQEParser.TopNContext ?
                               ExpressionResultType.SORTED_LIST : ExpressionResultType.TIME_SERIES_VALUES);
            String metricName = ctx.metricName().getText();
            switch (metricName) {
                case "cpm":
                    addValues(result, "", 10.0, 20.0);
                    break;
                case "errors":
                    addValues(result, "", 0.0, 9.0);
                    break;
                case "all":
                    addValues(result, "", 0.0, 10.0);
                    break;
                case "percentile":
                    addValues(result, "p=50", 10.0, 20.0);
                    addValues(result, "p=99", 100.0, 200.0);
                    break;
                case "requests":
                    addValues(result, "s=a", 1.0, 9.0);
                    addValues(result, "s=b", 6.0, null);
                    break;
                case "negative":
                    addValues(result, "s=no", null, null);
                    addValues(result, "s=n5", -5.0, -5.0);
                    addValues(result, "s=n9", -9.0, -9.0);
                    break;
                case "partial":
                    addValues(result, "s=a", 1.0, 1.0);
                    addValues(result, "s=b,z=1", 2.0, 2.0);
                    addValues(result, "s=c,z=1", 4.0, 4.0);
                    break;
                default:
                    return getErrorResult("Metric: [" + metricName + "] does not exist.");
            }
            for (KeyValue label : buildLabels(ctx.labelList())) {
                result.getResults().removeIf(mqeValues -> !mqeValues.getMetric().getLabels().contains(label));
            }
            return result;
        }

        private void addValues(ExpressionResult result, String labels, Double... values) {
            MQEValues mqeValues = new MQEValues();
            if (!labels.isEmpty()) {
                result.setLabeledResult(true);
                Arrays.stream(labels.split(",")).map(label -> label.split("=")).forEach(
                    label -> mqeValues.getMetric().getLabels().add(new KeyValue(label[0], label[1])));
            }
            for (int i = 0; i < values.length; i++) {
                MQEValue mqeValue = new MQEValue();
                mqeValue.setId("service_" + i);
                mqeValue.setEmptyValue(values[i] == null);
                mqeValue.setDoubleValue(values[i] == null ? 0 : values[i]);
                mqeValues.getValues().add(mqeValue);
            }
            result.getResults().add(mqeValues);
        }
    }
}
