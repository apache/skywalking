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

package org.apache.skywalking.oap.meter.analyzer.v2.dsl;

import java.util.Map;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.SeriesWindows;
import org.apache.skywalking.oap.server.core.dsl.debug.GateHolder;

/**
 * Wraps a compiled {@link MalExpression} with runtime state management.
 *
 * <p>Two-phase usage:
 * <ul>
 *   <li>{@link #parse()} — returns compile-time {@link ExpressionMetadata} extracted from the AST.
 *       Called once at startup by {@link org.apache.skywalking.oap.meter.analyzer.v2.Analyzer#build}
 *       to discover sample names, scope type, aggregation labels, and metric type.</li>
 *   <li>{@link #run(Map)} — executes the compiled expression on actual sample data.
 *       Called at every ingestion cycle. Pure computation, no side effects.</li>
 * </ul>
 */
@Slf4j
@ToString(of = {"literal"})
public class Expression {

    private final String metricName;
    private final String literal;
    private final MalExpression expression;
    private final SeriesWindows[] windows;

    public Expression(final String metricName, final String literal, final MalExpression expression) {
        this.metricName = metricName;
        this.literal = literal;
        this.expression = expression;
        this.windows = expression.windows();
    }

    public String generatedClassName() {
        return expression.getClass().getName();
    }

    /**
     * Returns the per-rule capture binding the compiled rule carries. The
     * {@code Analyzer.doAnalysis} hand-written probes read it once per ingest
     * pass and then gate-guard {@code MALDebug.captureXxx(...)} calls on
     * the holder's volatile {@code gate} field.
     */
    public GateHolder debugHolder() {
        return expression.debugHolder();
    }

    /**
     * Forgets the counter series nobody sent for a long time. To be called for every push, also for one without the
     * metrics of this rule: a metric that disappears must not stay in memory.
     */
    public void removeIdleSeries() {
        for (final SeriesWindows each : windows) {
            each.removeIdleSeries();
        }
    }

    /**
     * Returns compile-time metadata extracted from the expression AST.
     */
    public ExpressionMetadata parse() {
        final ExpressionMetadata metadata = expression.metadata();
        if (metadata.getScopeType() == null) {
            throw new ExpressionParsingException(
                literal + ": one of service(), instance() or endpoint() should be invoked");
        }
        if (log.isDebugEnabled()) {
            log.debug("\"{}\" is parsed", literal);
        }
        return metadata;
    }

    /**
     * Run the expression with a data map.
     *
     * @param sampleFamilies a data map includes all of candidates to be analysis.
     * @return The result of execution.
     */
    public Result run(final Map<String, SampleFamily> sampleFamilies) {
        try {
            for (final SampleFamily s : sampleFamilies.values()) {
                if (s != SampleFamily.EMPTY) {
                    s.context.setMetricName(metricName);
                }
            }
            final SampleFamily sf = expression.run(sampleFamilies);
            if (sf == SampleFamily.EMPTY) {
                if (log.isDebugEnabled()) {
                    log.debug("result of {} is empty by \"{}\"", sampleFamilies, literal);
                }
                return Result.fail("Parsed result is an EMPTY sample family");
            }
            return Result.success(sf);
        } catch (Throwable t) {
            log.error("failed to run \"{}\"", literal, t);
            return Result.fail(t);
        }
    }
}
