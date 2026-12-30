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
 */

package org.apache.skywalking.oap.meter.analyzer.v2.compiler;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.apache.skywalking.oap.meter.analyzer.v2.compiler.rt.MalExtensionRegistry;
import org.apache.skywalking.oap.server.core.dsl.DslJavaSourceText;

/**
 * Generates Java source for method chain calls on a named variable.
 *
 * <p>Handles two kinds of method calls in the chain:
 * <ul>
 *   <li><b>Built-in methods</b>: {@code .sum(['tag'])}, {@code .rate("PT1M")}
 *       — generates: {@code _metric = _metric.sum(...);}
 *   </li>
 *   <li><b>Extension methods</b>: {@code .test::scale(2.0)}
 *       — generates: {@code _metric = TestMalExtension.scale(_metric, 2.0);}
 *   </li>
 * </ul>
 *
 * <p>Each method call reassigns to the same variable. Complex expression arguments
 * are pre-computed to temp variables before the method call statement.
 */
final class MALMethodChainCodegen {

    private final MALExprCodegen exprCodegen;
    private final MALCounterCodegen counterCodegen;

    /**
     * Pre-computed temp variable names of complex expression arguments.
     * Filled before each method call, read by {@link #generateArgument}.
     */
    private Map<MALExpressionModel.Argument, String> preComputedArgs = Collections.emptyMap();

    MALMethodChainCodegen(final MALExprCodegen exprCodegen, final MALCounterCodegen counterCodegen) {
        this.exprCodegen = exprCodegen;
        this.counterCodegen = counterCodegen;
    }

    // ==================== Chain codegen ====================

    /**
     * Emits each method chain call as a reassignment of the given variable.
     *
     * <p>For {@code _metric} with chain {@code .sum(['svc']).rate("PT1M")}, generates:
     * <pre>
     *   _metric = _metric.readWindows(this.windows1);
     *   _metric = _metric.sum(java.util.Arrays.asList(new String[]{"svc"}));
     *   _metric = _metric.applyCounterFunction();
     * </pre>
     * {@link MALCounterCodegen} tells where the metric is read into its windows.
     *
     * <p>For extension calls like {@code .test::scale(2.0)}, generates:
     * <pre>
     *   _metric = TestMalExtension.scale(_metric, 2.0);
     * </pre>
     *
     * @param sb   the output buffer
     * @param var  the variable name to chain on (e.g. {@code "_metric"})
     * @param chain the method calls to emit
     * @param functionsAfter the counter functions still ahead before the first call and after each one, see
     *                       {@link MALCounterCodegen#functionsAfter}
     */
    void emitChainStatements(final StringBuilder sb,
                              final String var,
                              final List<MALExpressionModel.MethodCall> chain,
                              final List<List<String>> functionsAfter) {
        final String rule = exprCodegen.getRuleName();
        for (int i = 0; i < chain.size(); i++) {
            final MALExpressionModel.MethodCall mc = chain.get(i);
            final List<String> functions = functionsAfter.get(i + 1);
            // Verbatim ANTLR slice of this chain segment, e.g.
            // "sum(['service_name', 'step'])" or "tagEqual('region', 'us-east-1')".
            // Captured directly from the input stream at parse time so the UI
            // can match it byte-for-byte against the original .yaml's exp:
            // body. Empty for synthesised calls (unit-test helpers).
            final String stageText = mc.getSourceText();

            if (mc.isExtension()) {
                emitExtensionCall(sb, var, mc);
                if (!functions.isEmpty()) {
                    sb.append("  ").append(var).append(" = ").append(var).append(".asReceived();\n");
                    counterCodegen.addUnread(var, functions);
                }
                MALCodegenHelper.emitCaptureStage(sb, rule, stageText, var);
                continue;
            }
            if (MALCounterCodegen.isCounterFunction(mc)) {
                counterCodegen.emitRead(sb, var);
                // The windows have applied an inner function of a chain already.
                if (functions.isEmpty()) {
                    sb.append("  ").append(var).append(" = ").append(var).append(".applyCounterFunction();\n");
                }
                MALCodegenHelper.emitCaptureStage(sb, rule, stageText, var);
                continue;
            }
            MALCounterCodegen.checkChained(mc, functions);
            counterCodegen.emitReadBefore(sb, var, mc);
            // Pre-compute complex expression arguments to temp variables
            final Map<MALExpressionModel.Argument, String> temps = preComputeComplexArgs(
                sb, mc, MALCounterCodegen.makesNewSeries(mc) ? Collections.emptyList() : functions);
            preComputedArgs = temps;

            sb.append("  ").append(var).append(" = ")
              .append(var).append('.').append(mc.getName()).append('(');
            emitBuiltinArgs(sb, var, mc);
            sb.append(");\n");
            preComputedArgs = Collections.emptyMap();
            if (MALCounterCodegen.makesNewSeries(mc)) {
                counterCodegen.addUnread(var, functions);
            }
            // Capture the SampleFamily after this chain stage runs.
            MALCodegenHelper.emitCaptureStage(sb, rule, stageText, var);
        }
    }

    /**
     * Emits arguments for a built-in SampleFamily method call.
     */
    private void emitBuiltinArgs(final StringBuilder sb,
                                  final String var,
                                  final MALExpressionModel.MethodCall mc) {
        final List<MALExpressionModel.Argument> args = mc.getArguments();
        if (MALCodegenHelper.VARARGS_STRING_METHODS.contains(mc.getName())
                && !args.isEmpty() && allStringArgs(args)) {
            sb.append("new String[]{");
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                generateArgument(sb, var, args.get(i), false);
            }
            sb.append('}');
        } else {
            final boolean primitiveDouble =
                MALCodegenHelper.PRIMITIVE_DOUBLE_METHODS.contains(mc.getName());
            // Only downsampling(...) takes a DownsamplingType: MAX anywhere else names a metric.
            final boolean downsampling = "downsampling".equals(mc.getName());
            for (int i = 0; i < args.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                generateMethodCallArg(sb, var, args.get(i), primitiveDouble, downsampling);
            }
        }
    }

    // ==================== Extension function codegen ====================

    /**
     * Emits a direct static method call for an extension function.
     *
     * <p>For {@code .test::scale(3.0)} on variable {@code _metric}, generates:
     * {@code _metric = TestMalExtension.scale(_metric, 3.0);}
     */
    private void emitExtensionCall(final StringBuilder sb,
                                    final String var,
                                    final MALExpressionModel.MethodCall mc) {
        final String ns = mc.getNamespace();
        final String method = mc.getName();
        final MalExtensionRegistry.ExtensionMethod em =
            MalExtensionRegistry.lookup(ns, method);
        if (em == null) {
            throw new IllegalArgumentException(
                "Unknown MAL extension function: " + ns + "::" + method);
        }
        final List<MALExpressionModel.Argument> args = mc.getArguments();
        final int expectedArgs = em.getExtraParamTypes().length;
        if (args.size() != expectedArgs) {
            throw new IllegalArgumentException(
                "MAL extension " + ns + "::" + method + " expects "
                    + expectedArgs + " argument(s), got " + args.size());
        }
        sb.append("  ").append(var).append(" = ")
          .append(em.getDeclaringClass()).append('.')
          .append(em.getMethodName()).append('(')
          .append(var);
        for (int i = 0; i < args.size(); i++) {
            sb.append(", ");
            generateExtensionArg(sb, args.get(i), em.getExtraParamTypes()[i]);
        }
        sb.append(");\n");
    }

    /**
     * Generates a typed argument for an extension function call.
     * Emits raw literals: {@code 3.0}, {@code 10L}, {@code 3.0F}, {@code 10}.
     */
    private void generateExtensionArg(final StringBuilder sb,
                                       final MALExpressionModel.Argument arg,
                                       final Class<?> expectedType) {
        if (expectedType == String.class) {
            if (arg instanceof MALExpressionModel.StringArgument) {
                sb.append('"')
                  .append(DslJavaSourceText.toLiteral(
                      ((MALExpressionModel.StringArgument) arg).getValue()))
                  .append('"');
            } else {
                throw new IllegalArgumentException(
                    "Expected String argument for extension function, got "
                        + arg.getClass().getSimpleName());
            }
        } else if (expectedType == double.class || expectedType == Double.class
                || expectedType == float.class || expectedType == Float.class
                || expectedType == long.class || expectedType == Long.class
                || expectedType == int.class || expectedType == Integer.class) {
            if (!(arg instanceof MALExpressionModel.ExprArgument)) {
                throw new IllegalArgumentException(
                    "Expected number argument for extension function, got "
                        + arg.getClass().getSimpleName());
            }
            final MALExpressionModel.Expr expr =
                ((MALExpressionModel.ExprArgument) arg).getExpr();
            final MALExprCodegen.Constant constant = MALExprCodegen.exactConstant(expr);
            if (constant == null) {
                throw new IllegalArgumentException(
                    "Expected number argument for extension function");
            }
            final boolean isInt = expectedType == int.class || expectedType == Integer.class;
            final boolean isLong = expectedType == long.class || expectedType == Long.class;
            // Groovy passes an Integer or Long to it, never a decimal (2.0) or a quotient.
            if ((isInt || isLong) && !constant.integral) {
                throw new IllegalArgumentException(
                    "Extension function argument " + constant.value + " is not a whole number, which "
                        + expectedType + " takes");
            }
            final String literal;
            try {
                if (isInt) {
                    literal = String.valueOf(constant.value.intValueExact());
                } else if (isLong) {
                    literal = constant.value.longValueExact() + "L";
                } else if (expectedType == float.class || expectedType == Float.class) {
                    literal = constant.value.floatValue() + "F";
                } else {
                    literal = String.valueOf(constant.value.doubleValue());
                }
            } catch (final ArithmeticException e) {
                throw new IllegalArgumentException("Extension function argument " + constant.value
                    + " is out of the range " + expectedType + " takes", e);
            }
            // A wrapper parameter takes the boxed value: Javassist does not box an argument.
            if (expectedType.isPrimitive()) {
                sb.append(literal);
            } else {
                sb.append(expectedType.getSimpleName()).append(".valueOf(").append(literal).append(')');
            }
        } else if (List.class.isAssignableFrom(expectedType)) {
            if (arg instanceof MALExpressionModel.StringListArgument) {
                final List<String> values =
                    ((MALExpressionModel.StringListArgument) arg).getValues();
                sb.append("java.util.Arrays.asList(new String[]{");
                for (int i = 0; i < values.size(); i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }
                    sb.append('"')
                      .append(DslJavaSourceText.toLiteral(values.get(i)))
                      .append('"');
                }
                sb.append("})");
            } else {
                throw new IllegalArgumentException(
                    "Expected list argument for extension function, got "
                        + arg.getClass().getSimpleName());
            }
        } else {
            throw new IllegalArgumentException(
                "Unsupported extension parameter type: "
                    + expectedType.getName());
        }
    }

    // ==================== Argument codegen ====================

    /**
     * Generates a method call argument with special handling for primitive double methods.
     * For {@code .valueEqual(33)}: emits raw {@code 33.0}.
     * For {@code .multiply(100)}: emits boxed {@code Long.valueOf(100L)}.
     */
    private void generateMethodCallArg(final StringBuilder sb,
                                        final String var,
                                        final MALExpressionModel.Argument arg,
                                        final boolean primitiveDouble,
                                        final boolean downsampling) {
        if (primitiveDouble
                && arg instanceof MALExpressionModel.ExprArgument) {
            final MALExpressionModel.Expr scalar = ((MALExpressionModel.ExprArgument) arg).getExpr();
            if (MALExprCodegen.isScalar(scalar)) {
                MALExprCodegen.emitScalarRaw(sb, scalar);
                return;
            }
        }
        generateArgument(sb, var, arg, downsampling);
    }

    /**
     * Generates a general argument (string, string list, number list, bool, null, enum,
     * expression, or closure reference).
     *
     * <p>Complex expression arguments are pre-computed to temp variables by
     * {@link #preComputeComplexArgs} before the method call statement starts.
     *
     * @param sb           the output buffer (inside a method call's argument list)
     * @param var          the current chain variable name
     * @param arg          the argument to emit
     * @param downsampling the argument is downsampling(...)'s, where a bare MAX names the DownsamplingType
     */
    void generateArgument(final StringBuilder sb,
                           final String var,
                           final MALExpressionModel.Argument arg,
                           final boolean downsampling) {
        if (arg instanceof MALExpressionModel.StringArgument) {
            sb.append('"')
              .append(DslJavaSourceText.toLiteral(
                  ((MALExpressionModel.StringArgument) arg).getValue()))
              .append('"');
        } else if (arg instanceof MALExpressionModel.StringListArgument) {
            final List<String> vals =
                ((MALExpressionModel.StringListArgument) arg).getValues();
            sb.append("java.util.Arrays.asList(new String[]{");
            for (int i = 0; i < vals.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append('"')
                  .append(DslJavaSourceText.toLiteral(vals.get(i)))
                  .append('"');
            }
            sb.append("})");
        } else if (arg instanceof MALExpressionModel.NumberListArgument) {
            final List<Double> vals =
                ((MALExpressionModel.NumberListArgument) arg).getValues();
            sb.append("java.util.Arrays.asList(new Number[]{");
            for (int i = 0; i < vals.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                final double v = vals.get(i);
                if (v == Math.floor(v) && !Double.isInfinite(v)) {
                    if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
                        throw new IllegalArgumentException("List number " + v + " is beyond the int range");
                    }
                    sb.append("Integer.valueOf(").append((int) v).append(')');
                } else {
                    sb.append("Double.valueOf(").append(v).append(')');
                }
            }
            sb.append("})");
        } else if (arg instanceof MALExpressionModel.BoolArgument) {
            sb.append(((MALExpressionModel.BoolArgument) arg).isValue());
        } else if (arg instanceof MALExpressionModel.NullArgument) {
            sb.append("null");
        } else if (arg instanceof MALExpressionModel.EnumRefArgument) {
            final MALExpressionModel.EnumRefArgument enumRef =
                (MALExpressionModel.EnumRefArgument) arg;
            final String fqcn =
                MALCodegenHelper.ENUM_FQCN.get(enumRef.getEnumType());
            final String typeRef = fqcn != null ? fqcn : enumRef.getEnumType();
            if (MALCodegenHelper.LAYER_ENUM_TYPE.equals(enumRef.getEnumType())) {
                // Layer is a registry-backed type, not a Java enum. A custom layer
                // (layerDefinitions: / layer-extensions.yml / SPI / runtime hot-update) has
                // no Layer.* static field, so every Layer.NAME reference is lowered to a
                // runtime Layer.nameOf("NAME") lookup. For a built-in layer this is
                // equivalent — Layer.nameOf("GENERAL") returns the same instance as the
                // Layer.GENERAL field. Other ENUM_FQCN types are real enums with no
                // nameOf(String), so they keep the direct static-field reference below.
                sb.append(typeRef).append(".nameOf(\"")
                  .append(enumRef.getEnumValue()).append("\")");
            } else {
                sb.append(typeRef).append('.').append(enumRef.getEnumValue());
            }
        } else if (arg instanceof MALExpressionModel.ExprArgument) {
            final MALExpressionModel.Expr innerExpr =
                ((MALExpressionModel.ExprArgument) arg).getExpr();
            final Double constant = MALExprCodegen.constantValue(innerExpr);
            if (constant != null) {
                // -1 or (1 + 1) is a number, as a literal is; as a sample family it would be EMPTY
                MALCodegenHelper.emitNumberValueOf(sb, constant);
            } else if (MALExprCodegen.isScalar(innerExpr)) {
                // m.minus(time()): a number computed when the expression runs
                sb.append("Double.valueOf(");
                MALExprCodegen.emitScalarRaw(sb, innerExpr);
                sb.append(')');
            } else if (preComputedArgs.containsKey(arg)) {
                sb.append(preComputedArgs.get(arg));
            } else if (innerExpr instanceof MALExpressionModel.MetricExpr
                    && ((MALExpressionModel.MetricExpr) innerExpr)
                        .getMethodChain().isEmpty()) {
                final String name =
                    ((MALExpressionModel.MetricExpr) innerExpr)
                        .getMetricName();
                if (downsampling && MALCodegenHelper.isDownsamplingType(name)) {
                    sb.append(
                        MALCodegenHelper.ENUM_FQCN.get("DownsamplingType"))
                      .append('.').append(name);
                } else {
                    // Bare metric reference — emit inline lookup
                    sb.append("((").append(MALCodegenHelper.SF)
                      .append(") samples.getOrDefault(\"")
                      .append(DslJavaSourceText.toLiteral(name))
                      .append("\", ").append(MALCodegenHelper.SF)
                      .append(".EMPTY))");
                }
            } else {
                throw new IllegalStateException(
                    "Complex expression argument not pre-computed");
            }
        } else if (arg instanceof MALExpressionModel.ClosureArgument) {
            sb.append(exprCodegen.nextClosureFieldName());
        } else {
            throw new IllegalArgumentException("Unsupported argument: " + arg.getClass().getSimpleName());
        }
    }

    // ==================== Pre-computation ====================

    /**
     * Scans arguments for complex expressions and pre-computes them to temp variables.
     * Returns the temp names read by {@link #generateArgument}. A bare metric is one of them when it goes through
     * a counter function, because it has to be read into its windows.
     */
    private Map<MALExpressionModel.Argument, String> preComputeComplexArgs(
            final StringBuilder sb,
            final MALExpressionModel.MethodCall mc,
            final List<String> functions) {
        final Map<MALExpressionModel.Argument, String> temps = new IdentityHashMap<>();
        // The argument of downsampling(MAX) looks like a metric.
        final boolean counters = !functions.isEmpty() && !"downsampling".equals(mc.getName());
        for (final MALExpressionModel.Argument arg : mc.getArguments()) {
            if (!(arg instanceof MALExpressionModel.ExprArgument)) {
                continue;
            }
            final MALExpressionModel.Expr expr =
                ((MALExpressionModel.ExprArgument) arg).getExpr();
            if (isSimpleExprArg(expr) && (!counters || MALExprCodegen.isScalar(expr))) {
                continue;
            }
            final String temp = exprCodegen.emitExpr(sb, expr, functions);
            counterCodegen.emitRead(sb, temp);
            temps.put(arg, temp);
        }
        return temps;
    }

    private static boolean isSimpleExprArg(
            final MALExpressionModel.Expr expr) {
        if (MALExprCodegen.isScalar(expr)) {
            return true;
        }
        if (expr instanceof MALExpressionModel.MetricExpr) {
            return ((MALExpressionModel.MetricExpr) expr)
                .getMethodChain().isEmpty();
        }
        return false;
    }

    static boolean allStringArgs(
            final List<MALExpressionModel.Argument> args) {
        for (final MALExpressionModel.Argument arg : args) {
            if (!(arg instanceof MALExpressionModel.StringArgument)
                    && !(arg instanceof MALExpressionModel.NullArgument)) {
                return false;
            }
        }
        return true;
    }
}
