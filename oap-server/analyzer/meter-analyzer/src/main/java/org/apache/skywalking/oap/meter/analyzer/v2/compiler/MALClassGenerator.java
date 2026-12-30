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

import org.apache.skywalking.oap.server.core.dsl.DslGeneratedFileWriter;
import org.apache.skywalking.oap.server.core.dsl.DslSourceRef;
import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import javassist.CannotCompileException;
import javassist.ClassPool;
import javassist.CtClass;
import javassist.CtNewConstructor;
import javassist.CtNewMethod;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.meter.analyzer.v2.compiler.rt.MalExpressionPackageHolder;
import org.apache.skywalking.oap.server.core.dsl.classloader.BytecodeClassDefiner;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.ExpressionMetadata;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.MalExpression;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.MalFilter;
import org.apache.skywalking.oap.server.core.dsl.DslJavaSourceText;
import javassist.CtField;
import javassist.CtMethod;
import javassist.LoaderClassPath;

/**
 * Public API for compiling MAL expressions into {@link MalExpression} implementation classes.
 *
 * <p>Orchestrates the compilation pipeline:
 * <ol>
 *   <li>Parse expression string → AST ({@link MALScriptParser})</li>
 *   <li>Collect closures → companion classes ({@link MALClosureCodegen})</li>
 *   <li>Generate {@code run()} method body ({@link MALExprCodegen})</li>
 *   <li>Extract metadata ({@link MALMetadataExtractor})</li>
 *   <li>Create Javassist class, add methods, load ({@link MALBytecodeHelper})</li>
 * </ol>
 *
 * <p>Usage:
 * <pre>
 *   MALClassGenerator gen = new MALClassGenerator();
 *   MalExpression expr = gen.compile("my_metric", "metric.sum(['svc']).rate('PT1M')");
 *   SampleFamily result = expr.run(samples);
 * </pre>
 */
@Slf4j
public final class MALClassGenerator {

    private final ClassPool classPool;
    private final MALBytecodeHelper bytecodeHelper;

    /**
     * When non-null, generated MAL classes (MalExpression, MalFilter, closure companions)
     * are defined in this ClassLoader via {@code ctClass.toClass(loader, null)} — used by
     * the runtime-rule hot-update path so the whole MAL class family for one YAML file
     * lives in a single per-file {@code RuleClassLoader} and drops together on unregister.
     * Null = legacy startup path: uses neighbor-class form with
     * {@link MalExpressionPackageHolder} so classes land in the OAP app loader.
     */
    private final ClassLoader targetClassLoader;

    public MALClassGenerator() {
        this(createClassPool(), null);
        bytecodeHelper.setClassOutputDir(DslGeneratedFileWriter.resolveClassDumpDir("mal"));
    }

    private static ClassPool createClassPool() {
        final ClassPool pool = new ClassPool(true);
        pool.appendClassPath(
            new LoaderClassPath(
                Thread.currentThread().getContextClassLoader()));
        return pool;
    }

    public MALClassGenerator(final ClassPool classPool) {
        this(classPool, null);
    }

    /**
     * Runtime-rule constructor: caller supplies the per-file {@link ClassPool} (already
     * scoped to a per-file {@code RuleClassLoader} via {@code LoaderClassPath}) and the
     * target {@link ClassLoader}. Every class this generator emits will be loaded into
     * {@code targetClassLoader} rather than the OAP app loader.
     */
    public MALClassGenerator(final ClassPool classPool, final ClassLoader targetClassLoader) {
        this.classPool = classPool;
        this.bytecodeHelper = new MALBytecodeHelper();
        this.targetClassLoader = targetClassLoader;
        // Per-file loader mode: generated class names are scoped to this loader's namespace so
        // the helper can skip its process-wide dedup set (the leak finding).
        this.bytecodeHelper.setPerFileClassLoader(targetClassLoader != null);
    }

    /**
     * Optional content hash threaded into every generated rule's {@code GateHolder}
     * constructor argument. Stamped onto every captured debug record so a
     * UI / CLI session can detect mid-session hot-update boundaries. Defaults
     * to the empty string when callers don't supply one (boot-time loaders that
     * don't track per-rule hashes).
     */
    private String content = "";

    public void setClassOutputDir(final File dir) {
        bytecodeHelper.setClassOutputDir(dir);
    }

    public void setClassNameHint(final String hint) {
        bytecodeHelper.setClassNameHint(hint);
    }

    /**
     * @param ref the rule's coordinate
     */
    public void setSourceRef(final DslSourceRef ref) {
        bytecodeHelper.setSourceRef(ref);
    }

    /**
     * @param yamlSource the rule coordinate as {@code file:line}
     * @deprecated pass a typed {@link DslSourceRef} to {@link #setSourceRef} instead; this parses
     *     a string the caller already had structured. Kept for callers outside this repo.
     */
    @Deprecated
    @SuppressWarnings("deprecation")
    public void setYamlSource(final String yamlSource) {
        bytecodeHelper.setYamlSource(yamlSource);
    }

    /**
     * Sets the content hash baked into the next compiled rule's
     * {@code GateHolder} constructor argument. Caller-supplied so the
     * runtime-rule hot-update path can pass its already-computed
     * {@code ContentHash} value through unchanged. Pass {@code null} or
     * the empty string to skip the stamp — the generated holder still works,
     * but captured records carry an empty hash.
     */
    public void setContent(final String content) {
        this.content = content == null ? "" : content;
    }

    // Package-private accessors for MALClosureCodegen back-reference
    MALBytecodeHelper getBytecodeHelper() {
        return bytecodeHelper;
    }

    // ==================== Public compilation API ====================

    /**
     * Compiles a MAL expression string into a {@link MalExpression}.
     *
     * @param metricName the metric name (used in the generated class name)
     * @param expression the MAL expression string, e.g.
     *                   {@code "metric.sum(['svc']).service(['svc'], Layer.GENERAL)"}
     * @return a compiled MalExpression instance
     */
    public MalExpression compile(final String metricName,
                                 final String expression) throws Exception {
        final MALExpressionModel.Expr ast = MALScriptParser.parse(expression);
        final String saved = bytecodeHelper.getClassNameHint();
        if (bytecodeHelper.getClassNameHint() == null) {
            bytecodeHelper.setClassNameHint(metricName);
        }
        try {
            return compileFromModel(metricName, ast);
        } finally {
            bytecodeHelper.setClassNameHint(saved);
        }
    }

    /**
     * Compiles a MAL filter closure into a {@link MalFilter}.
     *
     * @param filterExpression e.g. {@code "{ tags -> tags.job_name == 'mysql-monitoring' }"}
     * @return a compiled MalFilter instance
     */
    @SuppressWarnings("unchecked")
    public MalFilter compileFilter(final String filterExpression) throws Exception {
        final MALExpressionModel.ClosureArgument closure =
            MALScriptParser.parseFilter(filterExpression);

        final String className = bytecodeHelper.makeClassName("MalFilter_");

        final CtClass ctClass = classPool.makeClass(className);
        ctClass.addInterface(classPool.get(ClosureKind.RULE_FILTER.interfaceType));
        ctClass.addConstructor(CtNewConstructor.defaultConstructor(ctClass));

        final String filterBody =
            new MALClosureCodegen(classPool, this).generateBody(ClosureKind.RULE_FILTER, closure);
        if (log.isDebugEnabled()) {
            log.debug("MAL compileFilter AST: {}", closure);
            log.debug("MAL compileFilter test():\n{}", filterBody);
        }

        final CtMethod testMethod =
            CtNewMethod.make(filterBody, ctClass);
        ctClass.addMethod(testMethod);
        DslGeneratedFileWriter.addLocalVariableTable(testMethod, className,
            ClosureKind.RULE_FILTER.localVariables(closure.getParams()));
        // Searched, not counted: the envelope wrapMalFilterSource emits is free to change.
        final String filterSource = wrapMalFilterSource(ctClass, filterBody);
        bytecodeHelper.addLineNumberTable(testMethod, 2 + MalGeneratedSourceLines.tempSlots(filterBody),
            MalGeneratedSourceLines.statementLinesOf(filterBody),
            DslGeneratedFileWriter.lineOfMethod(filterSource, "test"));
        DslGeneratedFileWriter.setSourceFile(ctClass,
            bytecodeHelper.sourceFileNameOf(ctClass));

        bytecodeHelper.writeClassFile(ctClass);
        bytecodeHelper.writeSourceFile(ctClass, filterSource);

        final MalFilter filter = (MalFilter) defineAndInstantiate(ctClass, filterExpression);
        ctClass.detach();
        return filter;
    }

    /** Wraps the filter test() method body as a compilable class envelope. */
    private static String wrapMalFilterSource(final CtClass ctClass, final String filterBody) {
        final StringBuilder sb = new StringBuilder();
        sb.append("package ").append(ctClass.getPackageName()).append(";\n\n");
        sb.append("public class ").append(ctClass.getSimpleName())
          .append(" implements ").append(ClosureKind.RULE_FILTER.interfaceType).append(" {\n\n");
        sb.append("    ").append(filterBody.replace("\n", "\n    ")).append("\n");
        sb.append("}\n");
        return sb.toString();
    }

    /**
     * Loads a generated class through the configured {@link #targetClassLoader} when set
     * (runtime-rule hot-update path: class lands in the per-file {@code RuleClassLoader}),
     * or via the neighbor-class form when {@code targetClassLoader} is {@code null}
     * (startup path: class lands in the OAP app loader alongside
     * {@link MalExpressionPackageHolder}).
     *
     * <p>Which of the two definition paths applies, and why the
     * {@link BytecodeClassDefiner} one exists at all, is documented on
     * {@link BytecodeClassDefiner#define}.
     */
    private Class<?> defineClass(final CtClass ctClass) throws CannotCompileException {
        return BytecodeClassDefiner.define(ctClass, targetClassLoader, MalExpressionPackageHolder.class);
    }

    /**
     * Compiles from a pre-parsed AST model.
     */
    public MalExpression compileFromModel(final String metricName,
                                          final MALExpressionModel.Expr ast) throws Exception {
        final String className = bytecodeHelper.makeClassName("MalExpr_");

        // 1. Collect closures → companion classes
        final MALClosureCodegen cc = new MALClosureCodegen(classPool, this);
        final List<MALClosureCodegen.ClosureInfo> closures = new ArrayList<>();
        cc.collectClosures(ast, closures);

        final List<String> closureFieldNames = new ArrayList<>();
        final List<String> closureInterfaceTypes = new ArrayList<>();
        final Map<String, Integer> closureNameCounts =
            new HashMap<>();
        for (int i = 0; i < closures.size(); i++) {
            final String purpose = closures.get(i).methodName;
            final int count = closureNameCounts.getOrDefault(purpose, 0);
            closureNameCounts.put(purpose, count + 1);
            final String suffix = count == 0 ? purpose : purpose + "_" + (count + 1);
            closureFieldNames.add("_" + suffix);
            closureInterfaceTypes.add(closures.get(i).kind.interfaceType);
        }

        final CtClass ctClass = classPool.makeClass(className);
        ctClass.addInterface(classPool.get(
            "org.apache.skywalking.oap.meter.analyzer.v2.dsl.MalExpression"));

        // 2. Generate companion classes
        final List<CtClass> companionClasses = new ArrayList<>();
        for (int i = 0; i < closures.size(); i++) {
            final CtClass companion = cc.makeCompanionClass(
                ctClass, closureFieldNames.get(i), closures.get(i));
            companionClasses.add(companion);
        }

        for (int i = 0; i < closures.size(); i++) {
            ctClass.addField(CtField.make(
                "public static final " + closureInterfaceTypes.get(i) + " "
                    + closureFieldNames.get(i) + ";", ctClass));
        }

        if (!closures.isEmpty()) {
            final StringBuilder staticInit = new StringBuilder();
            for (int i = 0; i < closures.size(); i++) {
                staticInit.append(closureFieldNames.get(i))
                          .append(" = new ")
                          .append(companionClasses.get(i).getName())
                          .append("();\n");
            }
            ctClass.makeClassInitializer()
                   .setBody("{ " + staticInit + "}");
        }

        ctClass.addConstructor(CtNewConstructor.defaultConstructor(ctClass));

        // 2.5. Emit the per-rule GateHolder instance field + accessor so the
        // run() body's gate-checks have a target to read. Field is final +
        // initialized inline so the value is stamped at construction; the
        // accessor returns the same instance every call (no per-call alloc).
        emitDebugHolderMembers(ctClass);

        // 3. Generate run() method — pass metricName as ruleName so probe call sites
        // emitted by MALExprCodegen and MALMethodChainCodegen carry it as their first arg.
        final MALExprCodegen exprCodegen = new MALExprCodegen(closureFieldNames, metricName);
        final String runBody = exprCodegen.generateRunMethod(ast);
        emitWindowsMembers(ctClass, exprCodegen.getWindowInitializers());

        // 4. Extract metadata
        final ExpressionMetadata metadata =
            MALMetadataExtractor.extractMetadata(ast);
        final String metadataBody =
            MALMetadataExtractor.generateMetadataMethod(metadata);

        if (log.isDebugEnabled()) {
            log.debug("MAL compile [{}] AST: {}", metricName, ast);
            log.debug("MAL compile [{}] run():\n{}", metricName, runBody);
            log.debug("MAL compile [{}] metadata():\n{}",
                      metricName, metadataBody);
        }

        // 5. Add methods and bytecode attributes
        final CtMethod runMethod =
            CtNewMethod.make(runBody, ctClass);
        ctClass.addMethod(runMethod);
        bytecodeHelper.addRunLocalVariableTable(
            runMethod, className, exprCodegen.getDeclaredVars());
        // Searched, not counted. The old arithmetic tracked the envelope's shape -- a line per
        // closure field, two more under debug injection -- so every codegen change had to be
        // mirrored in a constant, and the injection branch that varied it never runs in CI.
        final String expressionSource = wrapMalExpressionSource(
            ctClass, closureFieldNames, closureInterfaceTypes, exprCodegen.getWindowInitializers(), runBody,
            metadataBody);
        bytecodeHelper.addLineNumberTable(runMethod, 1,
            MalGeneratedSourceLines.statementLinesOf(runBody),
            DslGeneratedFileWriter.lineOfMethod(expressionSource, "run"));

        final CtMethod metaMethod =
            CtNewMethod.make(metadataBody, ctClass);
        ctClass.addMethod(metaMethod);
        DslGeneratedFileWriter.addLocalVariableTable(metaMethod, className,
            new String[][]{
                {"_samples", "Ljava/util/List;"},
                {"_scopeLabels", "Ljava/util/Set;"},
                {"_aggLabels", "Ljava/util/Set;"},
                {"_pct", "[I"}
            });
        DslGeneratedFileWriter.setSourceFile(ctClass,
            bytecodeHelper.sourceFileNameOf(ctClass));

        // 6. Load companions, then main class
        for (final CtClass companion : companionClasses) {
            bytecodeHelper.writeClassFile(companion);
            try {
                defineClass(companion);
            } catch (final LinkageError e) {
                throw new IllegalArgumentException("The closure code compiled for " + metricName + " does not verify ("
                    + e + "); the rule uses a form this compiler cannot type: declare the types of its locals", e);
            }
            companion.detach();
        }

        bytecodeHelper.writeClassFile(ctClass);
        bytecodeHelper.writeSourceFile(ctClass, expressionSource);

        final MalExpression compiled = (MalExpression) defineAndInstantiate(ctClass, metricName);
        ctClass.detach();
        return compiled;
    }

    /**
     * Wraps the run() / metadata() method bodies plus closure field stubs
     * + GateHolder field as a compilable class envelope.
     */
    private static String wrapMalExpressionSource(
            final CtClass ctClass,
            final List<String> closureFieldNames,
            final List<String> closureInterfaceTypes,
            final List<String> windowInitializers,
            final String runBody,
            final String metadataBody) {
        final StringBuilder sb = new StringBuilder();
        sb.append("package ").append(ctClass.getPackageName()).append(";\n\n");
        sb.append("public class ").append(ctClass.getSimpleName())
          .append(" implements org.apache.skywalking.oap.meter.analyzer.v2.dsl.MalExpression {\n\n");
        for (int i = 0; i < closureFieldNames.size(); i++) {
            sb.append("    public static final ").append(closureInterfaceTypes.get(i))
              .append(' ').append(closureFieldNames.get(i)).append(";\n");
        }
        for (int i = 0; i < windowInitializers.size(); i++) {
            sb.append("    ").append(windowsFieldSource(i, windowInitializers.get(i))).append('\n');
        }
        if (!windowInitializers.isEmpty()) {
            sb.append("    ").append(windowsMethodSource(windowInitializers.size())).append('\n');
        }
        if (org.apache.skywalking.oap.server.core.dsl.debug.DSLDebugCodegenSwitch.isInjectionEnabled()) {
            sb.append("    public final org.apache.skywalking.oap.server.core.dsl.debug.GateHolder debug;\n");
            sb.append("    public org.apache.skywalking.oap.server.core.dsl.debug.GateHolder debugHolder() { return this.debug; }\n");
        }
        sb.append("\n    ").append(runBody.replace("\n", "\n    ")).append("\n\n");
        sb.append("    ").append(metadataBody.replace("\n", "\n    ")).append("\n");
        sb.append("}\n");
        return sb.toString();
    }

    /**
     * Adds the {@code public final GateHolder debug} instance field and
     * the {@code debugHolder()} accessor on the generated rule class.
     * Both are mandatory for every compiled rule because the {@code run()}
     * codegen embeds {@code if (this.debug.isGateOn()) MALDebug.captureXxx(this.debug, ...)}
     * call sites that read the field directly. The constructor arg is the
     * configured {@link #content}, escaped as a Java string literal.
     */
    private void emitDebugHolderMembers(final CtClass ctClass) throws CannotCompileException {
        if (!org.apache.skywalking.oap.server.core.dsl.debug.DSLDebugCodegenSwitch.isInjectionEnabled()) {
            // Injection off — generated class inherits MalExpression.debugHolder()'s
            // default null return, no GateHolder field is emitted, and the captureXxx
            // call sites the helpers below would emit are also skipped. The compiled
            // bytecode is byte-identical to a build without SWIP-13.
            return;
        }
        final String holderFqcn = MALCodegenHelper.GATE_HOLDER_FQCN;
        final String escapedContent = DslJavaSourceText.toLiteral(content);
        // Per-rule capture binding — instance field, lowercase per Java
        // convention (it's a final but not a static-final constant).
        ctClass.addField(CtField.make(
            "public final " + holderFqcn + " debug = new " + holderFqcn
                + "(\"" + escapedContent + "\");",
            ctClass));
        ctClass.addMethod(CtNewMethod.make(
            "public " + holderFqcn + " debugHolder() { return this.debug; }",
            ctClass));
    }

    /**
     * Adds a field for each metric that goes into a counter function, with its windows, and the {@code windows()}
     * accessor. They are instance fields: a rule that is compiled again starts with empty windows.
     */
    private static void emitWindowsMembers(final CtClass ctClass,
                                           final List<String> initializers) throws CannotCompileException {
        if (initializers.isEmpty()) {
            return;
        }
        for (int i = 0; i < initializers.size(); i++) {
            ctClass.addField(CtField.make(windowsFieldSource(i, initializers.get(i)), ctClass));
        }
        ctClass.addMethod(CtNewMethod.make(windowsMethodSource(initializers.size()), ctClass));
    }

    private static String windowsFieldSource(final int index, final String initializer) {
        return "public final " + MALCounterCodegen.WINDOWS_TYPE + " " + MALCounterCodegen.windowsField(index)
            + " = " + initializer + ";";
    }

    private static String windowsMethodSource(final int count) {
        final StringJoiner fields = new StringJoiner(", ");
        for (int i = 0; i < count; i++) {
            fields.add("this." + MALCounterCodegen.windowsField(i));
        }
        return "public " + MALCounterCodegen.WINDOWS_TYPE + "[] windows() { return new "
            + MALCounterCodegen.WINDOWS_TYPE + "[]{" + fields + "}; }";
    }

    // ==================== Debug/source generation ====================

    /**
     *
     * Generates the Java source of the {@code run()} method for debugging.
     */
    public String generateSource(final String expression) {
        final MALExpressionModel.Expr ast = MALScriptParser.parse(expression);
        final MALClosureCodegen cc = new MALClosureCodegen(classPool, this);
        final List<MALClosureCodegen.ClosureInfo> closures = new ArrayList<>();
        cc.collectClosures(ast, closures);

        final List<String> fieldNames = new ArrayList<>();
        final Map<String, Integer> nameCounts =
            new HashMap<>();
        for (final MALClosureCodegen.ClosureInfo ci : closures) {
            final String purpose = ci.methodName;
            final int count = nameCounts.getOrDefault(purpose, 0);
            nameCounts.put(purpose, count + 1);
            final String suffix = count == 0 ? purpose : purpose + "_" + (count + 1);
            fieldNames.add("_" + suffix);
        }

        // Source view (debug helper) — no compiled class, so ruleName is empty and the
        // emitted source still includes probe lines with an empty rule string.
        final MALExprCodegen exprCodegen = new MALExprCodegen(fieldNames);
        return exprCodegen.generateRunMethod(ast);
    }

    /**
     * Generates the Java source of the filter {@code test()} method for debugging. For
     * {@code { tags -> tags.job_name == 'mysql-monitoring' }}:
     * <pre>
     * public boolean test(java.util.Map tags) {
     *   return DslValues.equal(($w) ((String) tags.get("job_name")), ($w) ("mysql-monitoring"));
     * }
     * </pre>
     */
    public String generateFilterSource(final String filterExpression) {
        return new MALClosureCodegen(classPool, this).generateBody(ClosureKind.RULE_FILTER,
            MALScriptParser.parseFilter(filterExpression));
    }

    /**
     * Loads and verifies the generated class here, so code the generator got wrong fails this rule's compile with a
     * message instead of a VerifyError (an Error, not an Exception) wherever the class is first used.
     */
    private Object defineAndInstantiate(final CtClass ctClass, final String rule) throws Exception {
        try {
            return defineClass(ctClass).getDeclaredConstructor().newInstance();
        } catch (final LinkageError e) {
            throw new IllegalArgumentException("The code compiled for " + rule + " does not verify (" + e
                + "); the rule uses a form this compiler cannot type: simplify it or declare the types of its locals", e);
        }
    }
}
