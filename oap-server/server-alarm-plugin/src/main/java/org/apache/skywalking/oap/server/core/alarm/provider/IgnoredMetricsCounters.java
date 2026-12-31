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

package org.apache.skywalking.oap.server.core.alarm.provider;

import lombok.Getter;
import org.apache.skywalking.oap.server.telemetry.api.CounterMetrics;
import org.apache.skywalking.oap.server.telemetry.api.MetricsCreator;
import org.apache.skywalking.oap.server.telemetry.api.MetricsTag;

/**
 * Counters of the metrics the alarm rules use, but ignore because of their time.
 */
@Getter
class IgnoredMetricsCounters {
    private final CounterMetrics tooNew;
    private final CounterMetrics tooOld;

    IgnoredMetricsCounters(final MetricsCreator metricsCreator) {
        tooNew = metricsCreator.createCounter(
            "alarm_metrics_too_new_total",
            "Metrics ignored by all alarm rules, because their time is too far ahead of the OAP clock",
            MetricsTag.EMPTY_KEY, MetricsTag.EMPTY_VALUE
        );
        tooOld = metricsCreator.createCounter(
            "alarm_metrics_too_old_total",
            "Metrics ignored by an alarm rule, because their time is before its window. Counted once per rule",
            MetricsTag.EMPTY_KEY, MetricsTag.EMPTY_VALUE
        );
        // Export the series from the start, or increase() misses the first count.
        tooNew.inc(0);
        tooOld.inc(0);
    }
}
