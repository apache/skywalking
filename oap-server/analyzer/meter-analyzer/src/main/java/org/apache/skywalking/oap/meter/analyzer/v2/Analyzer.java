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

package org.apache.skywalking.oap.meter.analyzer.v2;

import org.apache.skywalking.oap.server.core.dsl.DslSourceRef;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import io.vavr.Tuple;
import io.vavr.Tuple2;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.stream.Stream;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.text.CaseUtils;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.DSL;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.DownsamplingType;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Expression;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.ExpressionMetadata;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.FilterExpression;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Result;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Sample;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.debug.MALDebug;
import org.apache.skywalking.oap.server.core.analysis.TimeBucket;
import org.apache.skywalking.oap.server.core.dsl.debug.GateHolder;
import org.apache.skywalking.oap.server.core.analysis.meter.EntityTrafficGenerator;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterEntity;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterSystem;
import org.apache.skywalking.oap.server.core.storage.model.StorageManipulationOpt;
import org.apache.skywalking.oap.server.core.analysis.meter.ScopeType;
import org.apache.skywalking.oap.server.core.analysis.meter.function.AcceptableValue;
import org.apache.skywalking.oap.server.core.analysis.meter.function.BucketedValues;
import org.apache.skywalking.oap.server.core.analysis.meter.function.PercentileArgument;
import org.apache.skywalking.oap.server.core.analysis.metrics.DataLabel;
import org.apache.skywalking.oap.server.core.analysis.metrics.DataTable;

import static com.google.common.collect.ImmutableMap.toImmutableMap;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.mapping;
import static java.util.stream.Collectors.toList;
import javassist.ClassPool;

/**
 * Analyzer analyses DSL expression with input samples, then to generate meter-system metrics.
 *
 * <p>One Analyzer is created per {@code metricsRules} entry in a MAL config YAML file.
 *
 * <p>Initialization ({@link #build}):
 * <ol>
 *   <li>Compiles the MAL expression string into a
 *       {@link org.apache.skywalking.oap.meter.analyzer.v2.dsl.MalExpression MalExpression}
 *       via ANTLR4 + Javassist.</li>
 *   <li>Extracts compile-time {@link ExpressionMetadata} from the AST (sample names, scope type,
 *       aggregation labels, downsampling, histogram/percentile info).</li>
 *   <li>Registers the metric in {@link MeterSystem} (generates storage class via Javassist).</li>
 * </ol>
 *
 * <p>Runtime ({@link #analyse}):
 * <ol>
 *   <li>Receives the full {@code sampleFamilies} map (all metrics from one scrape).</li>
 *   <li>Selects only the entries matching {@code this.samples} (e.g., ["node_cpu_seconds_total"]).
 *       This is an O(n) lookup where n is the number of input metric names in the expression
 *       (typically 1-2), not the size of the full map.</li>
 *   <li>Applies the optional tag filter (e.g., {@code job_name == 'vm-monitoring'}).</li>
 *   <li>Executes the compiled MAL expression on the filtered input.</li>
 *   <li>Sends computed metric values to MeterSystem for storage.</li>
 * </ol>
 */
@Slf4j
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
@ToString(of = {
    "metricName",
    "expression"
})
public class Analyzer {

    public static final Tuple2<String, SampleFamily> NIL = Tuple.of("", null);

    public static Analyzer build(final String metricName,
                                 final String filterExpression,
                                 final String expression,
                                 final MeterSystem meterSystem) {
        return build(metricName, filterExpression, expression, meterSystem, null);
    }

    public static Analyzer build(final String metricName,
                                 final String filterExpression,
                                 final String expression,
                                 final MeterSystem meterSystem,
                                 final DslSourceRef sourceRef) {
        FilterExpression filter = null;
        if (!Strings.isNullOrEmpty(filterExpression)) {
            filter = new FilterExpression(filterExpression);
        }
        return build(metricName, filter, expression, meterSystem, sourceRef);
    }

    public static Analyzer build(final String metricName,
                                 final FilterExpression filter,
                                 final String expression,
                                 final MeterSystem meterSystem,
                                 final DslSourceRef sourceRef) {
        return build(metricName, filter, expression, meterSystem, sourceRef, null, null);
    }

    /**
     * Overload used by the runtime-rule hot-update path. When {@code pool} and
     * {@code targetClassLoader} are non-null, every class compiled for this rule — the
     * generated {@code MalExpression} subclass, its closure companion classes, and the
     * storage-side {@code Metrics} subclass emitted by {@code MeterSystem.create} — is
     * built in the caller-supplied Javassist pool and loaded through the caller-supplied
     * per-file {@code RuleClassLoader}. The whole class family for one YAML file then
     * drops together when the reconciler retires the loader on unregister.
     *
     * <p>With null args this delegates to the legacy startup path that goes through the
     * shared {@code DSL.GENERATOR} singleton and the default-pool {@code MeterSystem.create}
     * overload — unchanged.
     */
    public static Analyzer build(final String metricName,
                                 final FilterExpression filter,
                                 final String expression,
                                 final MeterSystem meterSystem,
                                 final DslSourceRef sourceRef,
                                 final ClassPool pool,
                                 final ClassLoader targetClassLoader) {
        final Analyzer analyzer = prepare(
            metricName, filter, expression, meterSystem, sourceRef, pool, targetClassLoader);
        analyzer.register();
        return analyzer;
    }

    /**
     * Compile-only factory: parses the MAL expression into a {@code MalExpression} class
     * under the per-file loader and populates runtime state ({@code samples}, {@code metricType},
     * {@code percentiles}) from the extracted metadata, but does NOT call
     * {@link MeterSystem#create} yet. Used by {@code MetricConvert} to split the apply of a
     * rule file into two phases — compile everything first, register everything only if all
     * compiles succeed. That way a compile error on a later rule doesn't leave earlier
     * rules with measures already provisioned on the storage backend.
     *
     * <p>{@link #register()} completes the second phase per analyzer.
     */
    public static Analyzer prepare(final String metricName,
                                    final FilterExpression filter,
                                    final String expression,
                                    final MeterSystem meterSystem,
                                    final DslSourceRef sourceRef,
                                    final ClassPool pool,
                                    final ClassLoader targetClassLoader) {
        // Static boot / default path: boot install (additive changes only). Runtime-rule on-demand apply passes
        // runtimeApply() via the explicit-opt overload.
        return prepare(metricName, filter, expression, meterSystem, sourceRef, pool, targetClassLoader,
            StorageManipulationOpt.bootInstall());
    }

    /**
     * Prepare overload that carries a {@link StorageManipulationOpt}. Runtime-rule peer-side
     * apply passes {@link StorageManipulationOpt#runtimeLocalOnly()} so subsequent
     * {@link #register()} call skips server-side DDL.
     */
    public static Analyzer prepare(final String metricName,
                                    final FilterExpression filter,
                                    final String expression,
                                    final MeterSystem meterSystem,
                                    final DslSourceRef sourceRef,
                                    final ClassPool pool,
                                    final ClassLoader targetClassLoader,
                                    final StorageManipulationOpt storageOpt) {
        Expression e = DSL.parse(metricName, expression, sourceRef, pool, targetClassLoader);
        ExpressionMetadata ctx = e.parse();
        Analyzer analyzer = new Analyzer(metricName, filter, e, meterSystem, ctx);
        analyzer.pool = pool;
        analyzer.targetClassLoader = targetClassLoader;
        analyzer.storageOpt = storageOpt == null ? StorageManipulationOpt.bootInstall() : storageOpt;
        analyzer.resolveTypeFromMetadata();
        return analyzer;
    }

    /**
     * Register the prepared analyzer with the {@link MeterSystem}. Separate from
     * {@link #prepare} so {@code MetricConvert} can batch all prepare calls for a rule file
     * before any DDL fires. Idempotent at the {@code MeterSystem} level — the receiver
     * short-circuits on identical-shape re-registration.
     */
    public void register() {
        createMetric(ctx.getScopeType(), metricType.literal, ctx.getDownsampling());
    }

    private List<String> samples;

    @Getter
    private final String metricName;

    private final FilterExpression filterExpression;

    @Getter
    private final Expression expression;

    private final MeterSystem meterSystem;

    private final ExpressionMetadata ctx;

    private MetricType metricType;

    private int[] percentiles;

    /** Per-file Javassist pool for runtime-rule hot-update, null on startup path. */
    private ClassPool pool;
    /** Per-file target classloader for runtime-rule hot-update, null on startup path. */
    private ClassLoader targetClassLoader;
    /**
     * Storage-install policy threaded through to {@link MeterSystem#create}. Startup uses
     * {@link StorageManipulationOpt#bootInstall()} (the default when callers don't set
     * it — boot applies additive changes only). Main-node on-demand apply sets
     * {@link StorageManipulationOpt#runtimeApply()}. Peer-node apply sets
     * {@link StorageManipulationOpt#runtimeLocalOnly()} so local Metrics classes + BanyanDB
     * MetadataRegistry populate without server-side DDL.
     */
    private StorageManipulationOpt storageOpt = StorageManipulationOpt.bootInstall();

    /**
     * Analyse the full sample family map and produce meter-system metrics.
     *
     * <p>The {@code sampleFamilies} map contains ALL metrics from one scrape batch.
     * This method first selects only the entries matching {@code this.samples}
     * (the input metric names extracted from the MAL expression AST at compile time),
     * then applies the optional filter and runs the expression on the selected subset.
     *
     * @param sampleFamilies all sample families from one scrape, keyed by metric name.
     */
    public void analyse(final ImmutableMap<String, SampleFamily> sampleFamilies) {
        expression.removeIdleSeries();
        // Select only the metric families this expression references (typically 1-2 keys).
        Map<String, SampleFamily> input = samples.stream()
                                                 .map(s -> Tuple.of(s, sampleFamilies.get(s)))
                                                 .filter(t -> t._2 != null)
                                                 .collect(toImmutableMap(t -> t._1, t -> t._2));
        if (input.size() < 1) {
            if (log.isDebugEnabled()) {
                log.debug("{} is ignored due to the lack of {}", expression, samples);
            }
            return;
        }
        // Resolve the rule's capture binding once per ingest pass. When dsl-debugging
        // codegen injection is off the expression returns null (no probe field on the
        // generated class); the hand-written probe sites in this method must therefore
        // null-check before consulting the gate, otherwise an injection-off cluster
        // NPEs on the very first MAL pass and silently drops every metric.
        final GateHolder debugHolder = expression.debugHolder();
        final boolean debugOn = debugHolder != null && debugHolder.isGateOn();
        // Per-execution boundary: one analysis pass = one captured record.
        // begin marks the start (flushing any prior orphan); end fires in
        // finally so a thrown exception still publishes the partial record.
        if (debugOn) {
            MALDebug.captureBeginAnalysis(debugHolder, metricName);
        }
        try {
        if (filterExpression != null) {
            // File-level filter probe: capture the FULL post-filter map keyed
            // by metric name. A rule that combines `metric_a + metric_b + ...`
            // shows up to N entries here — every metric whose samples
            // survived the filter, plus none of the ones that filtered to
            // EMPTY. Pre-filter view is passed as the captured map only when
            // the filter short-circuits the rule (kept=false), so the
            // operator can see which families went in but didn't make it out.
            final Map<String, SampleFamily> preFilter = input;
            input = filterExpression.filter(input);
            if (debugOn) {
                final boolean kept = !input.isEmpty();
                MALDebug.captureFilter(debugHolder, metricName,
                                       filterExpression.getLiteral(),
                                       kept ? input : preFilter,
                                       kept);
            }
            if (input.isEmpty()) {
                if (log.isDebugEnabled()) {
                    log.debug("{} is ignored due to mismatch of filter {}", expression, filterExpression);
                }
                return;
            }
        }
        if (log.isDebugEnabled()) {
            final StringBuilder sb = new StringBuilder();
            input.forEach((k, v) -> {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(k).append('(').append(v.samples.length).append(" samples)");
            });
            log.debug("[MAL] metric={}, class={}, input=[{}]",
                metricName, expression.generatedClassName(), sb);
        }
        Result r = expression.run(input);
        if (!r.isSuccess()) {
            return;
        }
        SampleFamily.RunningContext ctx = r.getData().context;
        Map<MeterEntity, Sample[]> meterSamples = ctx.getMeterSamples();
        // No `scope` probe here — the verbatim scope-binding DSL is already captured by the
        // preceding chain `stage` record (e.g. "service(['service_name'], Layer.GENERAL)"),
        // and the per-entity grouping is observable from the meterBuild records' payloads.
        // A separate scope record would carry only the metric type ("single"/"labeled"/…),
        // which is internal classification, not anything the operator authored.
        meterSamples.forEach((meterEntity, all) -> {
            EntityTrafficGenerator.generate(meterEntity);
            final Sample[] ss = isHistogram() ? all : withResult(all);
            if (ss.length == 0) {
                return;
            }
            switch (metricType) {
                case single:
                    AcceptableValue<Long> sv = meterSystem.buildMetrics(metricName, Long.class);
                    sv.accept(meterEntity, getValue(ss[0]));
                    captureMeterEmit(debugHolder, meterEntity, sv, ss[0].getTimestamp());
                    send(sv, ss[0].getTimestamp());
                    break;
                case labeled:
                    AcceptableValue<DataTable> lv = meterSystem.buildMetrics(metricName, DataTable.class);
                    // put all labels into the data table, sorted once: a labeled metric can carry thousands.
                    final String[] labelKeys = new String[ss.length];
                    final long[] labelValues = new long[ss.length];
                    for (int i = 0; i < ss.length; i++) {
                        DataLabel dataLabel = new DataLabel();
                        dataLabel.putAll(ss[i].getLabels());
                        labelKeys[i] = dataLabel.toString();
                        labelValues[i] = getValue(ss[i]);
                    }
                    DataTable dt = new DataTable();
                    dt.putAll(labelKeys, labelValues);
                    lv.accept(meterEntity, dt);
                    captureMeterEmit(debugHolder, meterEntity, lv, ss[0].getTimestamp());
                    send(lv, ss[0].getTimestamp());
                    break;
                case histogram:
                case histogramPercentile:
                    Stream.of(ss).map(s -> Tuple.of(getDataLabels(s.getLabels(), k -> !Objects.equals("le", k)), s))
                          .collect(groupingBy(Tuple2::_1, mapping(Tuple2::_2, toList())))
                          .forEach((dataLabel, subSs) -> {
                              if (!isCompleteHistogram(subSs)) {
                                  return;
                              }
                              long[] bb = new long[subSs.size()];
                              long[] vv = new long[bb.length];
                              for (int i = 0; i < subSs.size(); i++) {
                                  Sample s = subSs.get(i);
                                  final double leVal = SampleFamily.parseBucketBound(s.getLabels().get("le"));
                                  if (leVal == Double.NEGATIVE_INFINITY) {
                                      bb[i] = Long.MIN_VALUE;
                                  } else if (leVal == Double.POSITIVE_INFINITY) {
                                      bb[i] = Long.MAX_VALUE;
                                  } else {
                                      bb[i] = (long) leVal;
                                  }
                                  vv[i] = getValue(s);
                              }
                              BucketedValues bv = new BucketedValues(bb, vv);
                              bv.setLabels(dataLabel);
                              long time = subSs.get(0).getTimestamp();
                              if (metricType == MetricType.histogram) {
                                  AcceptableValue<BucketedValues> v = meterSystem.buildMetrics(
                                      metricName, BucketedValues.class);
                                  v.accept(meterEntity, bv);
                                  captureMeterEmit(debugHolder, meterEntity, v, time);
                                  send(v, time);
                                  return;
                              }
                              AcceptableValue<PercentileArgument> v = meterSystem.buildMetrics(
                                  metricName, PercentileArgument.class);
                              v.accept(meterEntity, new PercentileArgument(bv, percentiles));
                              captureMeterEmit(debugHolder, meterEntity, v, time);
                              send(v, time);
                          });
                    break;
            }
        });
        } finally {
            if (debugOn) {
                MALDebug.captureEndAnalysis(debugHolder, metricName);
            }
        }
    }

    /**
     * Fires the {@code captureMeterBuild} + {@code captureMeterEmit} probe pair right
     * before {@code send(...)} hands the value to {@code MeterSystem.doStreamingCalculation}
     * — i.e., the L1-bound boundary that ends MAL's debugger scope. Pulled into one helper
     * so the four metric-type branches above share one capture shape (no copy-pasted
     * gate check, no drift between branches).
     */
    /**
     * Terminal capture for a meter: by the time we reach this site, the typed
     * {@code AcceptableValue} has been constructed and {@code accept()}-populated
     * in one step, so a separate "build" probe would duplicate the same value
     * state. OAL splits build vs aggregation because its entry function mutates
     * the {@code Metrics} between them; MAL has nothing equivalent.
     */
    private void captureMeterEmit(final GateHolder debugHolder,
                                  final MeterEntity entity,
                                  final AcceptableValue<?> value,
                                  final long sourceTimestamp) {
        if (debugHolder == null || !debugHolder.isGateOn()) {
            return;
        }
        MALDebug.captureMeterEmit(debugHolder, metricName, entity, metricName,
                                  value, TimeBucket.getMinuteTimeBucket(sourceTimestamp));
    }

    /**
     * A counter function gives no result without an older value to compare with, and a division by 0 gives none either.
     * Nothing is stored then, because a 0 would count in the average of the minute.
     */
    private static Sample[] withResult(final Sample[] samples) {
        return Stream.of(samples)
                     .filter(sample -> !sample.isMissing() && !Double.isInfinite(sample.getValue()))
                     .toArray(Sample[]::new);
    }

    private boolean isHistogram() {
        return metricType == MetricType.histogram || metricType == MetricType.histogramPercentile;
    }

    /**
     * The buckets of a histogram are stored together, as a histogram with other buckets can't be merged. A bucket that
     * is new counts 0. Without the buckets of a restarted series the percentiles would be wrong, so nothing is stored.
     */
    private static boolean isCompleteHistogram(final List<Sample> buckets) {
        return buckets.stream().anyMatch(bucket -> !bucket.isMissing())
            && buckets.stream().noneMatch(bucket -> bucket.isMissing() && bucket.isSeriesLeftOut()
                || Double.isInfinite(bucket.getValue()));
    }

    private long getValue(Sample sample) {
        if (sample.getValue() <= 0.0) {
            return 0L;
        }
        if (sample.getValue() < 1.0) {
            return 1L;
        }
        return Math.round(sample.getValue());
    }

    private DataLabel getDataLabels(ImmutableMap<String, String> labels, Predicate<String> filter) {
        DataLabel dataLabel = new DataLabel();
        labels.keySet().stream().filter(filter).forEach(k -> dataLabel.put(k, labels.get(k)));
        return dataLabel;
    }

    @RequiredArgsConstructor
    private enum MetricType {
        // metrics is aggregated by histogram function.
        histogram("histogram"),
        // metrics is aggregated by histogram based percentile function.
        histogramPercentile("histogramPercentile"),
        // metrics is aggregated by labeled function.
        labeled("labeled"),
        // metrics is aggregated by single value function.
        single("");

        private final String literal;
    }

    /**
     * Resolves {@link #samples}, {@link #metricType}, {@link #percentiles} from the
     * compile-time metadata. Side-effect free — no {@link MeterSystem} interaction.
     *
     * <p>{@code ctx.getSamples()} provides the Prometheus metric names this expression
     * references (e.g. {@code ["node_cpu_seconds_total"]}). These are used at runtime to
     * select relevant entries from the full sample family map, avoiding unnecessary
     * expression evaluation.
     */
    private void resolveTypeFromMetadata() {
        this.samples = ctx.getSamples();
        if (ctx.isHistogram()) {
            if (ctx.getPercentiles() != null && ctx.getPercentiles().length > 0) {
                metricType = MetricType.histogramPercentile;
                this.percentiles = ctx.getPercentiles();
            } else {
                metricType = MetricType.histogram;
            }
        } else {
            if (ctx.getLabels().isEmpty()) {
                metricType = MetricType.single;
            } else {
                metricType = MetricType.labeled;
            }
        }
    }

    private void createMetric(final ScopeType scopeType,
                              final String dataType,
                              final DownsamplingType downsamplingType) {
        String downSamplingStr = CaseUtils.toCamelCase(downsamplingType.toString().toLowerCase(), false, '_');
        String functionName = String.format("%s%s", downSamplingStr, StringUtils.capitalize(dataType));
        // Default path (startup): pool + neighbor null → MeterSystem uses its own default pool
        // + MeterClassPackageHolder as loader neighbor. Runtime-rule path: caller provided a
        // per-file RuleClassLoader + ClassPool, and MeterSystem.create's pool/neighbor
        // overload puts the generated Metrics subclass in the per-file loader so the whole
        // bundle drops together on hot-remove.
        if (pool != null && targetClassLoader != null) {
            // Per-file: generated Metrics class goes directly into the supplied RuleClassLoader.
            // storageOpt controls server-side DDL: runtimeApply() on main, runtimeLocalOnly()
            // on peer — see the Analyzer class-level Javadoc for the main/peer contract.
            meterSystem.create(metricName, functionName, scopeType, pool, targetClassLoader, storageOpt);
        } else {
            meterSystem.create(metricName, functionName, scopeType);
        }
    }

    private void send(final AcceptableValue<?> v, final long time) {
        v.setTimeBucket(TimeBucket.getMinuteTimeBucket(time));
        meterSystem.doStreamingCalculation(v);
    }
}
