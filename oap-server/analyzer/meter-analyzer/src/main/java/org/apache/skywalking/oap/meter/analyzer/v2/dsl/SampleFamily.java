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

package org.apache.skywalking.oap.meter.analyzer.v2.dsl;

import static java.util.function.UnaryOperator.identity;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.mapping;
import static java.util.stream.Collectors.toList;
import static com.google.common.collect.ImmutableMap.toImmutableMap;

import org.apache.commons.lang3.StringUtils;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.Aggregation;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.Arithmetic;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.CounterValue;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.SeriesKey;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.SeriesWindows;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.entity.EndpointEntityDescription;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.entity.EntityDescription;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.entity.InstanceEntityDescription;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.entity.ProcessEntityDescription;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.entity.ProcessRelationEntityDescription;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.entity.ServiceEntityDescription;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.entity.ServiceInstanceRelationEntityDescription;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.entity.ServiceRelationEntityDescription;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.tagOpt.K8sRetagType;
import org.apache.skywalking.oap.server.core.Const;
import org.apache.skywalking.oap.server.core.UnexpectedException;
import org.apache.skywalking.oap.server.core.analysis.Layer;
import org.apache.skywalking.oap.server.core.analysis.meter.MeterEntity;
import org.apache.skywalking.oap.server.core.analysis.meter.ScopeType;
import org.apache.skywalking.oap.server.core.source.DetectPoint;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import com.google.common.base.Preconditions;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import io.vavr.Function2;
import io.vavr.Function3;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyFunctions.DecorateFunction;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyFunctions.ForEachFunction;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyFunctions.PropertiesExtractor;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyFunctions.SampleFilter;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyFunctions.TagFunction;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.library.util.StringUtil;

/**
 * SampleFamily represents a collection of {@link Sample}.
 */
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
@EqualsAndHashCode
@ToString
@Slf4j
public class SampleFamily {
    public static final SampleFamily EMPTY = new SampleFamily(new Sample[0], RunningContext.EMPTY);
    /** The label every receiver gives the buckets of a histogram. */
    private static final String BUCKET_LABEL = "le";

    static SampleFamily build(RunningContext ctx, Sample... samples) {
        Preconditions.checkNotNull(samples);
        Preconditions.checkArgument(samples.length > 0);
        samples = Arrays.stream(samples).filter(sample -> !Double.isNaN(sample.getValue())).toArray(Sample[]::new);
        if (samples.length == 0) {
            return EMPTY;
        }
        return new SampleFamily(samples, Optional.ofNullable(ctx).orElseGet(RunningContext::instance));
    }

    public final Sample[] samples;

    public final RunningContext context;

    @Override
    public String toString() {
        if (samples.length == 0) {
            return "SampleFamily{EMPTY}";
        }
        final StringBuilder sb = new StringBuilder("SampleFamily{samples=[\n");
        for (final Sample s : samples) {
            sb.append("  ").append(s.getName()).append(s.getLabels()).append(" ").append(s.getValue()).append('\n');
        }
        sb.append("]}");
        return sb.toString();
    }

    /**
     * Dump this SampleFamily for debugging.
     */
    public SampleFamily debugDump() {
        log.info("{}", this);
        return this;
    }

    /**
     * Field-by-field JSON payload for the dsl-debugging capture. Emits
     * the complete sample list — name, labels, value, timestamp for
     * every sample in this family. With kept-only capture (rejected
     * executions are discarded before they reach the recorder), the
     * family that lands here is by definition relevant to the operator,
     * so the full payload is appropriate for a debug API.
     *
     * <p>Built via Gson's {@link JsonObject} —
     * library-handled escaping, explicit field selection (no Gson
     * reflection-based serialization).
     */
    public String toJson() {
        final JsonObject obj = new JsonObject();
        if (this == EMPTY || samples == null || samples.length == 0) {
            obj.addProperty("empty", true);
            obj.addProperty("samples", 0);
            obj.add("items", new JsonArray());
            return obj.toString();
        }
        obj.addProperty("samples", samples.length);
        final JsonArray items = new JsonArray();
        for (final Sample s : samples) {
            items.add(sampleToJson(s));
        }
        obj.add("items", items);
        return obj.toString();
    }

    private static JsonElement sampleToJson(final Sample s) {
        if (s == null) {
            return JsonNull.INSTANCE;
        }
        final JsonObject item = new JsonObject();
        item.addProperty("name", s.getName());
        final JsonObject labels = new JsonObject();
        if (s.getLabels() != null) {
            for (final Map.Entry<String, String> e : s.getLabels().entrySet()) {
                labels.addProperty(e.getKey(), e.getValue());
            }
        }
        item.add("labels", labels);
        item.addProperty("value", s.getValue());
        item.addProperty("timestamp", s.getTimestamp());
        return item;
    }

    /**
     * Following operations are used in DSL
     */

    /* tag filter operations*/
    public SampleFamily tagEqual(String... labels) {
        return match(labels, InternalOps::stringComp);
    }

    public SampleFamily tagNotEqual(String[] labels) {
        return match(labels, (sv, lv) -> !InternalOps.stringComp(sv, lv));
    }

    public SampleFamily tagMatch(String[] labels) {
        return match(labels, String::matches);
    }

    public SampleFamily tagNotMatch(String[] labels) {
        return match(labels, (sv, lv) -> !sv.matches(lv));
    }

    /* value filter operations*/
    public SampleFamily valueEqual(double compValue) {
        return valueMatch(CompType.EQUAL, compValue, InternalOps::doubleComp);
    }

    public SampleFamily valueNotEqual(double compValue) {
        return valueMatch(CompType.NOT_EQUAL, compValue, InternalOps::doubleComp);
    }

    public SampleFamily valueGreater(double compValue) {
        return valueMatch(CompType.GREATER, compValue, InternalOps::doubleComp);
    }

    public SampleFamily valueGreaterEqual(double compValue) {
        return valueMatch(CompType.GREATER_EQUAL, compValue, InternalOps::doubleComp);
    }

    public SampleFamily valueLess(double compValue) {
        return valueMatch(CompType.LESS, compValue, InternalOps::doubleComp);
    }

    public SampleFamily valueLessEqual(double compValue) {
        return valueMatch(CompType.LESS_EQUAL, compValue, InternalOps::doubleComp);
    }

    /* Binary operator overloading*/
    public SampleFamily plus(Number number) {
        return newValue(v -> v + number.doubleValue());
    }

    public SampleFamily minus(Number number) {
        return newValue(v -> v - number.doubleValue());
    }

    public SampleFamily multiply(Number number) {
        return newValue(v -> v * number.doubleValue());
    }

    public SampleFamily div(Number number) {
        return newValue(v -> v / number.doubleValue());
    }

    public SampleFamily negative() {
        return newValue(v -> -v);
    }

    public SampleFamily plus(SampleFamily another) {
        if (this == EMPTY && another == EMPTY) {
            return SampleFamily.EMPTY;
        }
        if (this == EMPTY) {
            return another;
        }
        if (another == EMPTY) {
            return this;
        }
        return combine(another, Arithmetic.PLUS);
    }

    public SampleFamily minus(SampleFamily another) {
        if (this == EMPTY && another == EMPTY) {
            return SampleFamily.EMPTY;
        }
        if (this == EMPTY) {
            return another.negative();
        }
        if (another == EMPTY) {
            return this;
        }
        return combine(another, Arithmetic.MINUS);
    }

    public SampleFamily multiply(SampleFamily another) {
        if (this == EMPTY || another == EMPTY) {
            return SampleFamily.EMPTY;
        }
        return combine(another, Arithmetic.MULTIPLY);
    }

    public SampleFamily div(SampleFamily another) {
        if (this == EMPTY) {
            return SampleFamily.EMPTY;
        }
        if (another == EMPTY) {
            return div(0.0);
        }
        return combine(another, Arithmetic.DIVIDE);
    }

    /**
     * Safe variant of {@link #div(Number)}: when the divisor is zero, the
     * resulting samples are valued {@code 0.0} instead of {@code NaN}/{@code Infinity}.
     */
    public SampleFamily safeDiv(Number number) {
        final double divisor = number.doubleValue();
        if (divisor == 0.0) {
            return newValue(v -> 0.0);
        }
        return newValue(v -> v / divisor);
    }

    /**
     * Safe variant of {@link #div(SampleFamily)}: for each label-matched pair,
     * yields {@code 0.0} when the right-hand value is zero. When the divisor
     * family is {@link #EMPTY}, the result is also {@link #EMPTY} (no samples
     * to evaluate against), instead of producing {@code NaN}/{@code Infinity}.
     */
    public SampleFamily safeDiv(SampleFamily another) {
        if (this == EMPTY || another == EMPTY) {
            return SampleFamily.EMPTY;
        }
        return combine(another, Arithmetic.SAFE_DIVIDE);
    }

    /* Aggregation operators */
    public SampleFamily sum(List<String> by) {
        return aggregate(by, Aggregation.SUM);
    }

    public SampleFamily max(List<String> by) {
        return aggregate(by, Aggregation.MAX);
    }

    public SampleFamily min(List<String> by) {
        return aggregate(by, Aggregation.MIN);
    }

    public SampleFamily avg(List<String> by) {
        return aggregate(by, Aggregation.AVG);
    }

    public SampleFamily count(List<String> by) {
        if (this == EMPTY) {
            return EMPTY;
        }
        if (by == null) {
            long result = Arrays.stream(samples).count();
            return SampleFamily.build(
                    this.context, InternalOps.newSample(samples[0].name, ImmutableMap.of(), samples[0].timestamp, result));
        }

        if (by.size() == 1) {
            Set<String> set = Arrays
                    .stream(samples)
                    .map(sample -> sample.labels.get(by.get(0)))
                    .filter(StringUtils::isNotBlank)
                    .collect(Collectors.toSet());

            return SampleFamily.build(
                    this.context, InternalOps.newSample(samples[0].name, ImmutableMap.of(), samples[0].timestamp, set.size()));
        }

        Stream<Map.Entry<ImmutableMap<String, String>, List<Sample>>> stream = Arrays
                .stream(samples)
                .filter(sample -> sample.labels.keySet().containsAll(by))
                .collect(groupingBy(it -> InternalOps.getLabels(by, it)))
                .entrySet()
                .stream()
                .map(entry -> InternalOps.newSample(
                        entry.getValue().get(0).getName(),
                        entry.getKey(),
                        entry.getValue().get(0).getTimestamp(),
                        entry.getValue().size()))
                .collect(groupingBy(it -> InternalOps.groupByExcludedLabel(by.get(by.size() - 1), it), mapping(identity(), toList())))
                .entrySet()
                .stream();

        Sample[] array = stream
                .map(entry -> InternalOps.newSample(
                        entry.getValue().get(0).getName(),
                        entry.getKey(),
                        entry.getValue().get(0).getTimestamp(),
                        entry.getValue().size()
                ))
                .toArray(Sample[]::new);

        SampleFamily sampleFamily = SampleFamily.build(
                this.context,
                array
        );
        return sampleFamily;
    }

    private SampleFamily aggregate(List<String> by, Aggregation aggregation) {
        if (this == EMPTY) {
            return EMPTY;
        }
        if (by == null) {
            return SampleFamily.build(
                this.context, InternalOps.aggregate(Arrays.asList(samples), ImmutableMap.of(), aggregation));
        }
        return SampleFamily.build(
            this.context,
            Arrays.stream(samples)
                  .collect(groupingBy(it -> InternalOps.getLabels(by, it), mapping(identity(), toList())))
                  .entrySet().stream()
                  .map(entry -> InternalOps.aggregate(entry.getValue(), entry.getKey(), aggregation))
                  .toArray(Sample[]::new)
        );
    }

    /**
     * Stores the samples of a counter in the windows of the call they go into, and gives each the value at the start of
     * the range. The compiled rule calls this before the first step that needs values, so the steps up to
     * {@link #applyCounterFunction()} run on both values.
     *
     * @param windows the windows of this metric in this call
     * @return the samples with both values, one for each received series
     */
    public SampleFamily readWindows(SeriesWindows windows) {
        if (this == EMPTY) {
            return EMPTY;
        }
        final Sample[] read = Arrays.stream(newestOfEachSeries(windows))
                                    .map(sample -> sample.withCounterValue(
                                        windows.read(sample.receivedSeries(), sample.timestamp, sample.value)))
                                    .toArray(Sample[]::new);
        leaveOutRestartedHistograms(read);
        return SampleFamily.build(this.context, read);
    }

    /**
     * The buckets of a received histogram restart together. A small bucket can have passed its older value again when
     * the large ones have not, and would be the only one of its sender in the sums of the buckets.
     */
    private static void leaveOutRestartedHistograms(final Sample[] samples) {
        final Set<SeriesKey> restarted = new HashSet<>();
        for (final Sample sample : samples) {
            if (sample.counterValue.isSeriesLeftOut()) {
                restarted.add(sample.receivedSeries().without(BUCKET_LABEL));
            }
        }
        restarted.remove(null);
        if (restarted.isEmpty()) {
            return;
        }
        for (int i = 0; i < samples.length; i++) {
            if (restarted.contains(samples[i].receivedSeries().without(BUCKET_LABEL))) {
                samples[i] = samples[i].withCounterValue(samples[i].counterValue.asRestarted());
            }
        }
    }

    /**
     * One push can have several points of a series. Those with the same time, such as two OTLP scopes with equal labels,
     * are added up. Of different times the newest one gets the result, the others only go into the window.
     */
    private Sample[] newestOfEachSeries(final SeriesWindows windows) {
        if (samples.length == 1) {
            return samples;
        }
        final Set<SeriesKey> seen = Sets.newHashSetWithExpectedSize(samples.length);
        for (final Sample sample : samples) {
            seen.add(sample.receivedSeries());
        }
        if (seen.size() == samples.length) {
            return samples;
        }
        final Map<SeriesKey, TreeMap<Long, Sample>> points = new LinkedHashMap<>();
        for (final Sample sample : samples) {
            points.computeIfAbsent(sample.receivedSeries(), unused -> new TreeMap<>())
                  .merge(sample.timestamp, sample, (a, b) -> a.newValue(value -> value + b.value));
        }
        return points.entrySet().stream().map(entry -> {
            final Sample newest = entry.getValue().pollLastEntry().getValue();
            entry.getValue().values().forEach(
                older -> windows.store(entry.getKey(), older.timestamp, older.value));
            return newest;
        }).toArray(Sample[]::new);
    }

    /**
     * Applies the counter function to the values {@link #readWindows} has read.
     *
     * @return the results. A sample without a usable older value is 0 and marked as {@link Sample#isMissing()}.
     */
    public SampleFamily applyCounterFunction() {
        if (this == EMPTY) {
            return EMPTY;
        }
        return SampleFamily.build(
            this.context, Arrays.stream(samples).map(Sample::applyCounterFunction).toArray(Sample[]::new));
    }

    /**
     * After an extension function a sample is a series of its own, whatever it was made of.
     *
     * @return the samples, with their current labels as the received ones
     */
    public SampleFamily asReceived() {
        if (this == EMPTY) {
            return EMPTY;
        }
        return SampleFamily.build(
            this.context,
            Arrays.stream(samples)
                  .map(sample -> sample.toBuilder().receivedSeries(null).counterValue(null).build())
                  .toArray(Sample[]::new)
        );
    }

    /* Function */
    public SampleFamily increase(String range) {
        Preconditions.checkArgument(!Strings.isNullOrEmpty(range));
        if (this == EMPTY) {
            return EMPTY;
        }
        return SampleFamily.build(
            this.context,
            Arrays.stream(samples)
                  .map(sample -> sample.increase(
                      range,
                      this.context.getMetricName(),
                      sample.getName(),
                      (lowerBoundValue, unused) -> sample.value - lowerBoundValue
                  ))
                  .toArray(Sample[]::new)
        );
    }

    public SampleFamily rate(String range) {
        Preconditions.checkArgument(!Strings.isNullOrEmpty(range));
        if (this == EMPTY) {
            return EMPTY;
        }
        return SampleFamily.build(
            this.context,
            Arrays.stream(samples)
                  .map(sample -> sample.increase(
                      range,
                      this.context.getMetricName(),
                      sample.getName(),
                      (lowerBoundValue, lowerBoundTime) -> {
                          final double timeDiff = (sample.timestamp - lowerBoundTime) / 1000.0;
                          return timeDiff < 1.0 ? 0.0 : (sample.value - lowerBoundValue) / timeDiff;
                      }
                  ))
                  .toArray(Sample[]::new)
        );
    }

    public SampleFamily irate() {
        if (this == EMPTY) {
            return EMPTY;
        }
        return SampleFamily.build(
            this.context,
            Arrays.stream(samples)
                  .map(sample -> sample.increase(
                      this.context.getMetricName(),
                      sample.getName(),
                      (lowerBoundValue, lowerBoundTime) -> {
                          final double timeDiff = (sample.timestamp - lowerBoundTime) / 1000.0;
                          return timeDiff < 1.0 ? 0.0 : (sample.value - lowerBoundValue) / timeDiff;
                      }
                  ))
                  .toArray(Sample[]::new)
        );
    }

    @SuppressWarnings(value = "unchecked")
    public SampleFamily tag(TagFunction fn) {
        if (this == EMPTY) {
            return EMPTY;
        }
        return SampleFamily.build(
            this.context,
            Arrays.stream(samples)
                  .map(sample -> {
                      Map<String, String> arg = Maps.newHashMap(sample.labels);
                      Map<String, String> r = fn.apply(arg);
                      return sample.withLabels(ImmutableMap.copyOf(Optional.ofNullable(r).orElse(arg)));
                  }).toArray(Sample[]::new)
        );
    }

    public SampleFamily filter(SampleFilter filter) {
        if (this == EMPTY) {
            return EMPTY;
        }
        final Sample[] filtered = Arrays.stream(samples)
                                        .filter(it -> filter.test(it.labels))
                                        .toArray(Sample[]::new);
        if (filtered.length == 0) {
            return EMPTY;
        }
        return SampleFamily.build(context, filtered);
    }

    /* k8s retags*/
    public SampleFamily retagByK8sMeta(String newLabelName,
                                       K8sRetagType type,
                                       String existingLabelName,
                                       String namespaceLabelName) {
        Preconditions.checkArgument(!Strings.isNullOrEmpty(newLabelName));
        Preconditions.checkArgument(!Strings.isNullOrEmpty(existingLabelName));
        Preconditions.checkArgument(!Strings.isNullOrEmpty(namespaceLabelName));
        if (this == EMPTY) {
            return EMPTY;
        }

        return SampleFamily.build(
            this.context, type.execute(samples, newLabelName, existingLabelName, namespaceLabelName));
    }

    public SampleFamily histogram() {
        return histogram("le", this.context.defaultHistogramBucketUnit);
    }

    public SampleFamily histogram(String le) {
        return histogram(le, this.context.defaultHistogramBucketUnit);
    }

    public SampleFamily histogram(String le, TimeUnit unit) {
        long scale = unit.toMillis(1);
        Preconditions.checkArgument(scale > 0);
        if (this == EMPTY) {
            return EMPTY;
        }
        return SampleFamily.build(
            this.context,
            Stream.concat(
                Arrays.stream(samples).filter(s -> !s.labels.containsKey(le)),
                Arrays.stream(samples)
                      .filter(s -> s.labels.containsKey(le))
                      .sorted(Comparator.comparingDouble(s -> parseBucketBound(s.labels.get(le))))
                      .map(s -> {
                          final double bound = parseBucketBound(s.labels.get(le));
                          // OTel/Prometheus +Inf becomes Long.MAX_VALUE after unit scale (HeatMap / Analyzer).
                          final long scaled = Double.isInfinite(bound)
                              ? (bound > 0 ? Long.MAX_VALUE : Long.MIN_VALUE)
                              : (long) (bound * scale);
                          ImmutableMap<String, String> ll = ImmutableMap.<String, String>builder()
                                                                        .putAll(Maps.filterKeys(s.labels,
                                                                                                key -> !Objects.equals(
                                                                                                    key, le)
                                                                        ))
                                                                        .put("le", String.valueOf(scaled))
                                                                        .build();
                          return s.withLabels(ll);
                      })
            ).toArray(Sample[]::new)
        );
    }

    public SampleFamily histogram_percentile(List<Integer> percentiles) {
        Preconditions.checkArgument(percentiles.size() > 0);
        return this;
    }

    public SampleFamily service(List<String> labelKeys, Layer layer) {
        Preconditions.checkArgument(labelKeys.size() > 0);
        if (this == EMPTY) {
            return EMPTY;
        }
        return createMeterSamples(new ServiceEntityDescription(labelKeys, layer, Const.POINT));
    }

    public SampleFamily service(List<String> labelKeys, String delimiter, Layer layer) {
        Preconditions.checkArgument(labelKeys.size() > 0);
        if (this == EMPTY) {
            return EMPTY;
        }
        return createMeterSamples(new ServiceEntityDescription(labelKeys, layer, delimiter));
    }

    public SampleFamily instance(List<String> serviceKeys, String serviceDelimiter,
                                 List<String> instanceKeys, String instanceDelimiter,
                                 Layer layer, PropertiesExtractor propertiesExtractor) {
        Preconditions.checkArgument(serviceKeys.size() > 0);
        Preconditions.checkArgument(instanceKeys.size() > 0);
        if (this == EMPTY) {
            return EMPTY;
        }
        return createMeterSamples(new InstanceEntityDescription(
            serviceKeys, instanceKeys, layer, serviceDelimiter, instanceDelimiter, propertiesExtractor));
    }

    public SampleFamily instance(List<String> serviceKeys, List<String> instanceKeys, Layer layer) {
        return instance(serviceKeys, Const.POINT, instanceKeys, Const.POINT, layer, (PropertiesExtractor) null);
    }

    public SampleFamily endpoint(List<String> serviceKeys, List<String> endpointKeys, String delimiter, Layer layer) {
        Preconditions.checkArgument(serviceKeys.size() > 0);
        Preconditions.checkArgument(endpointKeys.size() > 0);
        if (this == EMPTY) {
            return EMPTY;
        }
        return createMeterSamples(new EndpointEntityDescription(serviceKeys, endpointKeys, layer, delimiter));
    }

    public SampleFamily endpoint(List<String> serviceKeys, List<String> endpointKeys, Layer layer) {
        return endpoint(serviceKeys, endpointKeys, Const.POINT, layer);
    }

    public SampleFamily process(List<String> serviceKeys, List<String> serviceInstanceKeys, List<String> processKeys, String layerKey) {
        Preconditions.checkArgument(serviceKeys.size() > 0);
        Preconditions.checkArgument(serviceInstanceKeys.size() > 0);
        Preconditions.checkArgument(processKeys.size() > 0);
        if (this == EMPTY) {
            return EMPTY;
        }
        return createMeterSamples(new ProcessEntityDescription(serviceKeys, serviceInstanceKeys, processKeys, layerKey, Const.POINT));
    }

    public SampleFamily serviceRelation(DetectPoint detectPoint, List<String> sourceServiceKeys, List<String> destServiceKeys, Layer layer) {
        Preconditions.checkArgument(sourceServiceKeys.size() > 0);
        Preconditions.checkArgument(destServiceKeys.size() > 0);
        if (this == EMPTY) {
            return EMPTY;
        }
        return createMeterSamples(new ServiceRelationEntityDescription(sourceServiceKeys, destServiceKeys, detectPoint, layer, Const.POINT, null));
    }

    public SampleFamily serviceRelation(DetectPoint detectPoint, List<String> sourceServiceKeys, List<String> destServiceKeys, String delimiter, Layer layer, String componentIdKey) {
        Preconditions.checkArgument(sourceServiceKeys.size() > 0);
        Preconditions.checkArgument(destServiceKeys.size() > 0);
        if (this == EMPTY) {
            return EMPTY;
        }
        return createMeterSamples(new ServiceRelationEntityDescription(sourceServiceKeys, destServiceKeys, detectPoint, layer, delimiter, componentIdKey));
    }

    public SampleFamily serviceInstanceRelation(DetectPoint detectPoint, List<String> sourceServiceKeys, List<String> sourceInstanceKeys, List<String> destServiceKeys, List<String> destInstanceKeys, Layer layer) {
        Preconditions.checkArgument(sourceServiceKeys.size() > 0);
        Preconditions.checkArgument(sourceInstanceKeys.size() > 0);
        Preconditions.checkArgument(destServiceKeys.size() > 0);
        Preconditions.checkArgument(destInstanceKeys.size() > 0);
        if (this == EMPTY) {
            return EMPTY;
        }
        return createMeterSamples(new ServiceInstanceRelationEntityDescription(sourceServiceKeys, sourceInstanceKeys, destServiceKeys, destInstanceKeys, detectPoint, layer, Const.POINT, null));
    }

    public SampleFamily serviceInstanceRelation(DetectPoint detectPoint, List<String> sourceServiceKeys, List<String> sourceInstanceKeys, List<String> destServiceKeys, List<String> destInstanceKeys, String delimiter, Layer layer, String componentIdKey) {
        Preconditions.checkArgument(sourceServiceKeys.size() > 0);
        Preconditions.checkArgument(sourceInstanceKeys.size() > 0);
        Preconditions.checkArgument(destServiceKeys.size() > 0);
        Preconditions.checkArgument(destInstanceKeys.size() > 0);
        if (this == EMPTY) {
            return EMPTY;
        }
        return createMeterSamples(new ServiceInstanceRelationEntityDescription(sourceServiceKeys, sourceInstanceKeys, destServiceKeys, destInstanceKeys, detectPoint, layer, delimiter, componentIdKey));
    }

    public SampleFamily forEach(List<String> array, ForEachFunction each) {
        if (this == EMPTY) {
            return EMPTY;
        }
        return SampleFamily.build(this.context, Arrays.stream(this.samples).map(sample -> {
            Map<String, String> labels = Maps.newHashMap(sample.getLabels());
            for (String element : array) {
                each.accept(element, labels);
            }
            return sample.withLabels(ImmutableMap.copyOf(labels));
        }).toArray(Sample[]::new));
    }

    public SampleFamily processRelation(String detectPointKey, List<String> serviceKeys, List<String> instanceKeys, String sourceProcessIdKey, String destProcessIdKey, String componentKey) {
        Preconditions.checkArgument(serviceKeys.size() > 0);
        Preconditions.checkArgument(instanceKeys.size() > 0);
        Preconditions.checkArgument(StringUtil.isNotEmpty(sourceProcessIdKey));
        Preconditions.checkArgument(StringUtil.isNotEmpty(destProcessIdKey));
        if (this == EMPTY) {
            return EMPTY;
        }
        return createMeterSamples(new ProcessRelationEntityDescription(serviceKeys, instanceKeys, sourceProcessIdKey, destProcessIdKey, detectPointKey, componentKey, Const.POINT));
    }

    private SampleFamily createMeterSamples(EntityDescription entityDescription) {
        Map<MeterEntity, Sample[]> meterSamples = new HashMap<>();
        Arrays.stream(samples)
              .collect(groupingBy(it -> InternalOps.getLabels(entityDescription.getLabelKeys(), it),
                                  mapping(identity(), toList())
              ))
              .forEach((labels, samples) -> {
                  MeterEntity meterEntity = InternalOps.buildMeterEntity(samples, entityDescription);
                  meterSamples.put(
                      meterEntity, InternalOps.left(samples, entityDescription.getLabelKeys()));
              });

        this.context.setMeterSamples(meterSamples);
        //This samples is original, The grouped samples is in context which mapping with MeterEntity
        return SampleFamily.build(this.context, samples);
    }

    private SampleFamily match(String[] labels, Function2<String, String, Boolean> op) {
        Preconditions.checkArgument(labels.length % 2 == 0);
        Map<String, String> ll = new HashMap<>(labels.length / 2);
        for (int i = 0; i < labels.length; i += 2) {
            ll.put(labels[i], labels[i + 1]);
        }
        Sample[] ss = Arrays.stream(samples)
                            .filter(sample -> ll.entrySet()
                                                .stream()
                                                .allMatch(
                                                    entry -> op.apply(sample.labels.getOrDefault(entry.getKey(), ""),
                                                                      entry.getValue()
                                                    )))
                            .toArray(Sample[]::new);
        return ss.length > 0 ? SampleFamily.build(this.context, ss) : EMPTY;
    }

    private SampleFamily valueMatch(CompType compType,
                                    double compValue,
                                    Function3<CompType, Double, Double, Boolean> op) {
        Sample[] ss = Arrays.stream(samples)
                            .filter(sample -> op.apply(compType, sample.value, compValue)).toArray(Sample[]::new);
        return ss.length > 0 ? SampleFamily.build(this.context, ss) : EMPTY;
    }

    SampleFamily newValue(Function<Double, Double> transform) {
        if (this == EMPTY) {
            return EMPTY;
        }
        Sample[] ss = new Sample[samples.length];
        for (int i = 0; i < ss.length; i++) {
            ss[i] = samples[i].newValue(transform);
        }
        return SampleFamily.build(this.context, ss);
    }

    private static final int COMBINE_INDEX_THRESHOLD = 8;

    private SampleFamily combine(SampleFamily another, Arithmetic arithmetic) {
        if (samples.length == 0 || another.samples.length == 0) {
            return EMPTY;
        }
        final Sample[] combined = new Sample[samples.length];
        int count = 0;
        if (another.samples.length <= COMBINE_INDEX_THRESHOLD) {
            for (final Sample cs : samples) {
                for (final Sample as : another.samples) {
                    if (cs.labels.equals(as.labels)) {
                        combined[count++] = cs.combine(arithmetic, as);
                        break;
                    }
                }
            }
        } else {
            final Map<ImmutableMap<String, String>, Sample> anotherByLabels =
                new HashMap<>(Math.max(16, (int) (another.samples.length / 0.75f) + 1));
            for (final Sample as : another.samples) {
                anotherByLabels.putIfAbsent(as.labels, as);
            }
            for (final Sample cs : samples) {
                final Sample match = anotherByLabels.get(cs.labels);
                if (match != null) {
                    combined[count++] = cs.combine(arithmetic, match);
                }
            }
        }
        if (count == 0) {
            return EMPTY;
        }
        return SampleFamily.build(
            this.context,
            count == combined.length ? combined : Arrays.copyOf(combined, count)
        );
    }

    public SampleFamily downsampling(final DownsamplingType type) {
        return this;
    }

    public SampleFamily decorate(DecorateFunction c) {
        if (this == EMPTY) {
            return EMPTY;
        }
        this.context.getMeterSamples().keySet().forEach(meterEntity -> {
            if (meterEntity.getScopeType().equals(ScopeType.SERVICE)) {
                c.accept(meterEntity);
            }
        });
        return this;
    }

    /**
     * The parsing context holds key results more than sample collection.
     */
    @ToString
    @EqualsAndHashCode(exclude = "metricName")
    @Getter
    @Setter
    @Builder
    public static class RunningContext {

        static RunningContext EMPTY = instance();

        static RunningContext instance() {
            return RunningContext.builder()
                                 .defaultHistogramBucketUnit(TimeUnit.SECONDS)
                                 .build();
        }

        private String metricName;

        @Builder.Default
        private Map<MeterEntity, Sample[]> meterSamples = new HashMap<>();

        private TimeUnit defaultHistogramBucketUnit;
    }

    /**
     * Parse a histogram bucket upper bound. Accepts Prometheus text ({@code +Inf}/{@code -Inf})
     * and Java {@link Double#toString()} forms ({@code Infinity}/{@code -Infinity}).
     * Rejects {@code NaN}: OpenMetrics forbids it as a bucket bound, and casting NaN to {@code long}
     * would silently become {@code 0}.
     */
    public static double parseBucketBound(final String raw) {
        if (raw == null) {
            throw new NumberFormatException("null histogram bucket bound");
        }
        if ("+Inf".equalsIgnoreCase(raw) || "Inf".equalsIgnoreCase(raw) || "Infinity".equalsIgnoreCase(raw)) {
            return Double.POSITIVE_INFINITY;
        }
        if ("-Inf".equalsIgnoreCase(raw) || "-Infinity".equalsIgnoreCase(raw)) {
            return Double.NEGATIVE_INFINITY;
        }
        if ("NaN".equalsIgnoreCase(raw)) {
            throw new NumberFormatException("NaN histogram bucket bound");
        }
        final double value = Double.parseDouble(raw);
        if (Double.isNaN(value)) {
            throw new NumberFormatException("NaN histogram bucket bound");
        }
        return value;
    }

    private static class InternalOps {

        private static Sample aggregate(final List<Sample> group,
                                        final ImmutableMap<String, String> labels,
                                        final Aggregation aggregation) {
            final Sample first = group.get(0);
            final Sample.SampleBuilder result = Sample.builder()
                                                      .name(first.name)
                                                      .labels(labels)
                                                      .timestamp(first.timestamp);
            if (first.counterValue != null) {
                final CounterValue value = CounterValue.aggregate(
                    aggregation, group.stream().map(Sample::getCounterValue).collect(toList()));
                return result.value(value.getNow()).counterValue(value).build();
            }
            // A sample without a result is left out, unless there is no other.
            final boolean missing = group.stream().allMatch(Sample::isMissing);
            return result
                .value(aggregation.of(
                    group.stream().filter(sample -> missing || !sample.missing).mapToDouble(Sample::getValue)))
                .missing(missing)
                .seriesLeftOut(group.stream().anyMatch(Sample::isSeriesLeftOut))
                .build();
        }

        private static Sample[] left(List<Sample> samples, List<String> labelKeys) {
            return samples.stream().map(s -> {
                ImmutableMap<String, String> ll = ImmutableMap.<String, String>builder()
                                                              .putAll(Maps.filterKeys(s.labels,
                                                                                      key -> !labelKeys.contains(key)
                                                              ))
                                                              .build();
                return s.toBuilder().labels(ll).build();
            }).toArray(Sample[]::new);
        }

        private static String dim(List<Sample> samples, List<String> labelKeys, String delimiter) {
            String name = labelKeys.stream()
                                   .map(k -> samples.get(0).labels.getOrDefault(k, ""))
                                   .filter(v -> !StringUtil.isEmpty(v))
                                   .collect(Collectors.joining(StringUtil.isEmpty(delimiter) ? Const.POINT : delimiter));
            return name;
        }

        private static MeterEntity buildMeterEntity(List<Sample> samples,
                                                    EntityDescription entityDescription) {
            switch (entityDescription.getScopeType()) {
                case SERVICE:
                    ServiceEntityDescription serviceEntityDescription = (ServiceEntityDescription) entityDescription;
                    return MeterEntity.newService(
                        InternalOps.dim(samples, serviceEntityDescription.getServiceKeys(), serviceEntityDescription.getDelimiter()),
                        serviceEntityDescription.getLayer()
                    );
                case SERVICE_INSTANCE:
                    InstanceEntityDescription instanceEntityDescription = (InstanceEntityDescription) entityDescription;
                    Map<String, String> properties = null;
                    if (instanceEntityDescription.getPropertiesExtractor() != null) {
                        properties = instanceEntityDescription.getPropertiesExtractor().apply(samples.get(0).labels);
                    }
                    return MeterEntity.newServiceInstance(
                        InternalOps.dim(samples, instanceEntityDescription.getServiceKeys(), instanceEntityDescription.getServiceDelimiter()),
                        InternalOps.dim(samples, instanceEntityDescription.getInstanceKeys(), instanceEntityDescription.getInstanceDelimiter()),
                        instanceEntityDescription.getLayer(),
                        properties
                    );
                case ENDPOINT:
                    EndpointEntityDescription endpointEntityDescription = (EndpointEntityDescription) entityDescription;
                    return MeterEntity.newEndpoint(
                        InternalOps.dim(samples, endpointEntityDescription.getServiceKeys(), endpointEntityDescription.getDelimiter()),
                        InternalOps.dim(samples, endpointEntityDescription.getEndpointKeys(), endpointEntityDescription.getDelimiter()),
                        endpointEntityDescription.getLayer()
                    );
                case PROCESS:
                    final ProcessEntityDescription processEntityDescription = (ProcessEntityDescription) entityDescription;
                    return MeterEntity.newProcess(
                        InternalOps.dim(samples, processEntityDescription.getServiceKeys(), processEntityDescription.getDelimiter()),
                        InternalOps.dim(samples, processEntityDescription.getServiceInstanceKeys(), processEntityDescription.getDelimiter()),
                        InternalOps.dim(samples, processEntityDescription.getProcessKeys(), processEntityDescription.getDelimiter()),
                        InternalOps.dim(samples, List.of(processEntityDescription.getLayerKey()), processEntityDescription.getDelimiter())
                    );
                case SERVICE_RELATION:
                    ServiceRelationEntityDescription serviceRelationEntityDescription = (ServiceRelationEntityDescription) entityDescription;
                    final String serviceRelationComponentValue = InternalOps.dim(samples,
                        Collections.singletonList(serviceRelationEntityDescription.getComponentIdKey()), serviceRelationEntityDescription.getDelimiter());
                    int serviceRelationComponentId = StringUtil.isNotEmpty(serviceRelationComponentValue) ? Integer.parseInt(serviceRelationComponentValue) : 0;
                    return MeterEntity.newServiceRelation(
                        InternalOps.dim(samples, serviceRelationEntityDescription.getSourceServiceKeys(), serviceRelationEntityDescription.getDelimiter()),
                        InternalOps.dim(samples, serviceRelationEntityDescription.getDestServiceKeys(), serviceRelationEntityDescription.getDelimiter()),
                        serviceRelationEntityDescription.getDetectPoint(), serviceRelationEntityDescription.getLayer(), serviceRelationComponentId
                    );
                case SERVICE_INSTANCE_RELATION:
                    ServiceInstanceRelationEntityDescription serviceInstanceRelationEntityDescription = (ServiceInstanceRelationEntityDescription) entityDescription;
                    final String serviceInstanceRelationComponentValue = InternalOps.dim(samples,
                        Collections.singletonList(serviceInstanceRelationEntityDescription.getComponentIdKey()), serviceInstanceRelationEntityDescription.getDelimiter());
                    int serviceInstanceRelationComponentId = StringUtil.isNotEmpty(serviceInstanceRelationComponentValue) ? Integer.parseInt(serviceInstanceRelationComponentValue) : 0;
                    return MeterEntity.newServiceInstanceRelation(
                        InternalOps.dim(samples, serviceInstanceRelationEntityDescription.getSourceServiceKeys(), serviceInstanceRelationEntityDescription.getDelimiter()),
                        InternalOps.dim(samples, serviceInstanceRelationEntityDescription.getSourceInstanceKeys(), serviceInstanceRelationEntityDescription.getDelimiter()),
                        InternalOps.dim(samples, serviceInstanceRelationEntityDescription.getDestServiceKeys(), serviceInstanceRelationEntityDescription.getDelimiter()),
                        InternalOps.dim(samples, serviceInstanceRelationEntityDescription.getDestInstanceKeys(), serviceInstanceRelationEntityDescription.getDelimiter()),
                        serviceInstanceRelationEntityDescription.getDetectPoint(), serviceInstanceRelationEntityDescription.getLayer(), serviceInstanceRelationComponentId
                    );
                case PROCESS_RELATION:
                    final ProcessRelationEntityDescription processRelationEntityDescription = (ProcessRelationEntityDescription) entityDescription;
                    final String detectPointValue = InternalOps.dim(samples, Collections.singletonList(processRelationEntityDescription.getDetectPointKey()), processRelationEntityDescription.getDelimiter());
                    DetectPoint point = StringUtils.equalsAnyIgnoreCase(detectPointValue, "server") ? DetectPoint.SERVER : DetectPoint.CLIENT;
                    final String componentValue = InternalOps.dim(samples, Collections.singletonList(processRelationEntityDescription.getComponentKey()), processRelationEntityDescription.getDelimiter());
                    final int componentId = StringUtil.isNotEmpty(componentValue) ? Integer.parseInt(componentValue) : 0;
                    return MeterEntity.newProcessRelation(
                        InternalOps.dim(samples, processRelationEntityDescription.getServiceKeys(), processRelationEntityDescription.getDelimiter()),
                        InternalOps.dim(samples, processRelationEntityDescription.getInstanceKeys(), processRelationEntityDescription.getDelimiter()),
                        InternalOps.dim(samples, Collections.singletonList(processRelationEntityDescription.getSourceProcessIdKey()), processRelationEntityDescription.getDelimiter()),
                        InternalOps.dim(samples, Collections.singletonList(processRelationEntityDescription.getDestProcessIdKey()), processRelationEntityDescription.getDelimiter()),
                        componentId,
                        point
                    );
                default:
                    throw new UnexpectedException(
                        "Unexpected scope type of entityDescription " + entityDescription);
            }
        }

        private static Sample newSample(String name,
                                        ImmutableMap<String, String> labels,
                                        long timestamp,
                                        double newValue) {
            return Sample.builder()
                         .value(newValue)
                         .labels(labels)
                         .timestamp(timestamp)
                         .name(name)
                         .build();
        }

        private static boolean stringComp(String a, String b) {
            if (Strings.isNullOrEmpty(a) && Strings.isNullOrEmpty(b)) {
                return true;
            }
            if (Strings.isNullOrEmpty(a)) {
                return false;
            }
            return a.equals(b);
        }

        private static boolean doubleComp(CompType compType, double a, double b) {
            int result = Double.compare(a, b);
            switch (compType) {
                case EQUAL:
                    return result == 0;
                case NOT_EQUAL:
                    return result != 0;
                case GREATER:
                    return result == 1;
                case GREATER_EQUAL:
                    return result == 0 || result == 1;
                case LESS:
                    return result == -1;
                case LESS_EQUAL:
                    return result == 0 || result == -1;
            }

            return false;
        }

        private static ImmutableMap<String, String> getLabels(final List<String> labelKeys, final Sample sample) {
            return labelKeys.stream()
                            .collect(toImmutableMap(
                                Function.identity(),
                                labelKey -> sample.labels.getOrDefault(labelKey, "")
                            ));
        }

        private static ImmutableMap<String, String> groupByExcludedLabel(final String excludedLabelKey, final Sample sample) {
            return sample
                    .labels
                    .entrySet()
                    .stream()
                    .filter(v -> !v.getKey().equals(excludedLabelKey))
                    .collect(toImmutableMap(Map.Entry::getKey, Map.Entry::getValue));
        }
    }

    private enum CompType {
        EQUAL, NOT_EQUAL, LESS, LESS_EQUAL, GREATER, GREATER_EQUAL
    }
}
