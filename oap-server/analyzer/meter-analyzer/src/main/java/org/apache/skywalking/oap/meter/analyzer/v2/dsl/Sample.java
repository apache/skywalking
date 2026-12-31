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

import com.google.common.collect.ImmutableMap;
import io.vavr.Function2;
import io.vavr.Tuple2;
import java.time.Duration;
import java.util.function.Function;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.Arithmetic;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.CounterValue;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.CounterWindow;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.SeriesKey;

/**
 * Sample represents the metric data point in a range of time.
 */
@Builder(toBuilder = true)
@EqualsAndHashCode
@ToString
@Getter
public class Sample {
    final String name;
    final ImmutableMap<String, String> labels;
    final double value;
    final long timestamp;

    /** The received series, kept when a step changes the labels. Null as long as the labels are the received ones. */
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    @Getter(AccessLevel.NONE)
    private SeriesKey receivedSeries;
    /** Set between the window and the counter function, see {@link CounterValue}. */
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    final CounterValue counterValue;
    /** A counter function had no older value to compare with. The value is 0, and no step changes it. */
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    final boolean missing;
    /** A series was left out of the value, because it restarted. */
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    final boolean seriesLeftOut;

    /**
     * Rules share the received samples, so the key is created once per push. Two threads may create equal ones.
     */
    SeriesKey receivedSeries() {
        SeriesKey key = receivedSeries;
        if (key == null) {
            key = new SeriesKey(name, labels);
            receivedSeries = key;
        }
        return key;
    }

    /**
     * @param newLabels the labels after a step
     * @return the sample with other labels, still of the same received series
     */
    public Sample withLabels(final ImmutableMap<String, String> newLabels) {
        return toBuilder().receivedSeries(receivedSeries()).labels(newLabels).build();
    }

    /**
     * @param transform a step that changes the value
     * @return the sample with the result of the step
     */
    public Sample newValue(Function<Double, Double> transform) {
        if (missing) {
            return this;
        }
        if (counterValue == null) {
            return toBuilder().value(transform.apply(value)).build();
        }
        return withCounterValue(counterValue.map(transform::apply));
    }

    Sample withCounterValue(final CounterValue newCounterValue) {
        return toBuilder().value(newCounterValue.getNow()).counterValue(newCounterValue).build();
    }

    Sample combine(final Arithmetic arithmetic, final Sample right) {
        if (counterValue != null && right.counterValue != null) {
            return withCounterValue(counterValue.combine(arithmetic, right.counterValue));
        }
        final boolean missingResult = arithmetic.isMissing(
            missing, seriesLeftOut, value == 0, right.missing, right.seriesLeftOut);
        // 0 / 0 would be no number, but 0 divided by a side that has no result because of a restart is 0.
        final boolean isZero = missingResult || value == 0 && right.missing;
        return toBuilder()
            .value(isZero ? 0 : arithmetic.of(value, right.value))
            .counterValue(null)
            .missing(missingResult)
            .seriesLeftOut(seriesLeftOut || right.seriesLeftOut)
            .build();
    }

    Sample applyCounterFunction() {
        return toBuilder()
            .value(counterValue.applyFunction())
            .receivedSeries(null)
            .counterValue(null)
            .missing(!counterValue.hasResult())
            .seriesLeftOut(counterValue.isSeriesLeftOut())
            .build();
    }

    Sample increase(String range, String owner, String metricName, Function2<Double, Long, Double> transform) {
        Tuple2<Long, Double> i = CounterWindow.INSTANCE.increase(
            owner, metricName, labels, value, Duration.parse(range).toMillis(), timestamp);
        double nv = transform.apply(i._2, i._1);
        return newValue(ignored -> nv);
    }

    Sample increase(String owner, String metricName, Function2<Double, Long, Double> transform) {
        Tuple2<Long, Double> i = CounterWindow.INSTANCE.pop(owner, metricName, labels, value, timestamp);
        double nv = transform.apply(i._2, i._1);
        return newValue(ignored -> nv);
    }
}
