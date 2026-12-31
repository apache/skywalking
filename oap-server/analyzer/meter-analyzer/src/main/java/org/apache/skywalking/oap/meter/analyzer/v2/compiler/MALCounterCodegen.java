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

package org.apache.skywalking.oap.meter.analyzer.v2.compiler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.CounterFunction;
import org.apache.skywalking.oap.server.core.dsl.DslJavaSourceText;

/**
 * Where the generated code reads a metric into the windows of the counter call it goes into.
 *
 * <p>In {@code r.tagEqual('status', '500').sum(['svc']).rate('PT1M')} the sum is no counter, only the received series
 * are. So each metric is stored in its {@code SeriesWindows}, and read from there with its older value, before the first
 * step that needs values, and {@code rate} is applied to the result of the steps:
 * <pre>
 *   _r = _r.tagEqual(...);
 *   _r = _r.readWindows(this.windows1);
 *   _r = _r.sum(...);
 *   _r = _r.applyCounterFunction();
 * </pre>
 *
 * <p>Steps that only select or rename series come first, so the windows hold no series the rule drops.
 */
final class MALCounterCodegen {
    static final String WINDOWS_TYPE = "org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.SeriesWindows";
    private static final String FUNCTION_TYPE =
        "org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.CounterFunction";

    private static final Set<String> LABEL_STEPS = Set.of(
        "tagEqual", "tagNotEqual", "tagMatch", "tagNotMatch", "tag", "filter", "forEach", "retagByK8sMeta");
    private static final Set<String> VALUE_FILTERS = Set.of(
        "valueEqual", "valueNotEqual", "valueGreater", "valueGreaterEqual", "valueLess", "valueLessEqual");
    private static final Set<String> PRODUCTS = Set.of("multiply", "div", "safeDiv");

    /** The initializer of each windows field: windows1 is the first. */
    private final List<String> windowInitializers = new ArrayList<>();
    /** The variables whose values have to go through functions, and are not read yet. */
    private final Map<String, List<String>> unread = new HashMap<>();

    static String windowsField(final int index) {
        return "windows" + (index + 1);
    }

    List<String> getWindowInitializers() {
        return windowInitializers;
    }

    /**
     * The counter functions each step's result still goes through, the inner one first.
     *
     * @param chain     the steps of a chain
     * @param enclosing the functions the result of the chain goes through
     * @return a list for the value before the first step, then one for the result of each step
     */
    static List<List<String>> functionsAfter(final List<MALExpressionModel.MethodCall> chain,
                                             final List<String> enclosing) {
        final List<List<String>> functions = new ArrayList<>(Collections.nCopies(chain.size() + 1, enclosing));
        for (int i = chain.size() - 1; i >= 0; i--) {
            final MALExpressionModel.MethodCall step = chain.get(i);
            final List<String> after = functions.get(i + 1);
            if (makesNewSeries(step)) {
                functions.set(i, Collections.emptyList());
            } else if (isCounterFunction(step)) {
                final List<String> before = new ArrayList<>();
                before.add(functionOf(step));
                before.addAll(after);
                functions.set(i, before);
            } else {
                functions.set(i, after);
            }
        }
        return functions;
    }

    /** What count() and an extension function return is no received series any more. It gets a window of its own. */
    static boolean makesNewSeries(final MALExpressionModel.MethodCall step) {
        return step.isExtension() || "count".equals(step.getName());
    }

    static boolean isCounterFunction(final MALExpressionModel.MethodCall step) {
        return !step.isExtension()
            && ("increase".equals(step.getName()) || "rate".equals(step.getName()) || "irate".equals(step.getName()));
    }

    private static String functionOf(final MALExpressionModel.MethodCall step) {
        final List<MALExpressionModel.Argument> arguments = step.getArguments();
        if ("irate".equals(step.getName())) {
            if (!arguments.isEmpty()) {
                throw new IllegalArgumentException("irate() takes no arguments");
            }
            return FUNCTION_TYPE + ".irate()";
        }
        if (arguments.size() != 1 || !(arguments.get(0) instanceof MALExpressionModel.StringArgument)) {
            throw new IllegalArgumentException(step.getName() + "() takes one range, such as 'PT1M'");
        }
        final String range = ((MALExpressionModel.StringArgument) arguments.get(0)).getValue();
        // Checked here, so a wrong range fails the rule and not every push.
        if ("rate".equals(step.getName())) {
            CounterFunction.rate(range);
        } else {
            CounterFunction.increase(range);
        }
        return FUNCTION_TYPE + "." + step.getName() + "(\"" + DslJavaSourceText.toLiteral(range) + "\")";
    }

    /** The variable holds series that go through the functions, and has to be read before a step needs its values. */
    void addUnread(final String var, final List<String> functions) {
        if (!functions.isEmpty()) {
            unread.put(var, functions);
        }
    }

    void emitRead(final StringBuilder sb, final String var) {
        final List<String> functions = unread.remove(var);
        if (functions == null) {
            return;
        }
        final String field = windowsField(windowInitializers.size());
        windowInitializers.add("new " + WINDOWS_TYPE + "(new " + FUNCTION_TYPE + "[]{"
            + String.join(", ", functions) + "})");
        sb.append("  ").append(var).append(" = ").append(var)
          .append(".readWindows(this.").append(field).append(");\n");
    }

    void emitReadBefore(final StringBuilder sb, final String var, final MALExpressionModel.MethodCall step) {
        if (!LABEL_STEPS.contains(step.getName()) && !isScaling(step)) {
            emitRead(sb, var);
        }
    }

    /** A counter times a positive constant is a counter: it falls only when the counter restarts. */
    private static boolean isScaling(final MALExpressionModel.MethodCall step) {
        return ("multiply".equals(step.getName()) || "div".equals(step.getName()))
            && step.getArguments().size() == 1
            && step.getArguments().get(0) instanceof MALExpressionModel.ExprArgument
            && isPositive(((MALExpressionModel.ExprArgument) step.getArguments().get(0)).getExpr());
    }

    static boolean isPositive(final MALExpressionModel.Expr expr) {
        final Double constant = MALExprCodegen.constantValue(expr);
        return constant != null && constant > 0;
    }

    /**
     * Chained functions are applied one after the other to each received series, and the steps run on the results. A
     * product, a quotient or a value filter before the inner function would get those results instead of the values.
     */
    static void checkChained(final MALExpressionModel.MethodCall step, final List<String> functions) {
        if (functions.size() < 2 || step.isExtension()) {
            return;
        }
        final boolean product = PRODUCTS.contains(step.getName())
            && step.getArguments().stream().anyMatch(
                argument -> argument instanceof MALExpressionModel.ExprArgument
                    && !MALExprCodegen.isScalar(((MALExpressionModel.ExprArgument) argument).getExpr()));
        if (product || VALUE_FILTERS.contains(step.getName())) {
            throw new IllegalArgumentException(step.getName() + "() before two chained counter functions has no"
                + " defined result: apply the inner function first");
        }
    }

    static void checkChainedProduct(final MALExpressionModel.ArithmeticOp op, final List<String> functions) {
        if (functions.size() > 1
            && (op == MALExpressionModel.ArithmeticOp.MUL || op == MALExpressionModel.ArithmeticOp.DIV)) {
            throw new IllegalArgumentException("A product or quotient of metrics before two chained counter functions"
                + " has no defined result: apply the inner function first");
        }
    }
}
