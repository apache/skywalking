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

package org.apache.skywalking.oal.v2.generator;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.UnaryOperator;
import org.apache.skywalking.oap.server.core.analysis.Layer;
import org.apache.skywalking.oap.server.core.analysis.metrics.DataTable;
import org.apache.skywalking.oap.server.core.analysis.metrics.LabelAvgMetrics;
import org.apache.skywalking.oap.server.core.analysis.metrics.LabelCountMetrics;
import org.apache.skywalking.oap.server.core.analysis.metrics.Metrics;
import org.apache.skywalking.oap.server.core.oal.rt.OALCompileException;
import org.apache.skywalking.oap.server.core.source.Service;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The maximum label count of a metric holds on the whole way of its rows: the minute, hour and day merges of one OAP,
 * the rows of other OAP nodes, and the rows read back from the storage.
 */
public class OALLabelLimitTest {
    private static final int SOURCES = 120;

    @Test
    public void defaultLimitOfLabelCount() throws Exception {
        final List<Metrics> metrics = dispatch("label_limit_count_default = from(Service.*).labelCount(name);");
        assertLabelsOnTheWholeWay(100, metrics);
    }

    @Test
    public void limitOfTheScript() throws Exception {
        final List<Metrics> metrics = dispatch("label_limit_count_script = from(Service.*).labelCount(name, 70);");
        assertLabelsOnTheWholeWay(70, metrics);
    }

    @Test
    public void zeroKeepsEveryLabel() throws Exception {
        final List<Metrics> metrics = dispatch("label_limit_count_none = from(Service.*).labelCount(name, 0);");
        assertLabelsOnTheWholeWay(SOURCES, metrics);
    }

    @Test
    public void limitOfLabelAvg() throws Exception {
        final List<Metrics> metrics = dispatch("label_limit_avg = from(Service.*).labelAvg(name, latency);");
        assertLabelsOnTheWholeWay(100, metrics);

        final LabelAvgMetrics hour = (LabelAvgMetrics) merge(metrics, Metrics::toHour);
        assertEquals(hour.getCount().keys(), hour.getSummation().keys());
    }

    @Test
    public void aFullMetricStillCountsTheLabelsItHas() throws Exception {
        final List<Metrics> metrics = dispatch("label_limit_full = from(Service.*).labelCount(name, 2);");
        final LabelCountMetrics hour = (LabelCountMetrics) merge(metrics, Metrics::toHour);
        for (final Metrics again : metrics) {
            hour.combine(again.toHour());
        }
        hour.calculate();
        assertEquals("{n=service-000},2|{n=service-001},2", hour.getValue().toStorageData());
    }

    @Test
    public void aLimitOfTheWrongTypeNamesTheRule() {
        final OALCompileException e = assertThrows(
            OALCompileException.class,
            () -> OALScriptRunner.compile("label_limit_long = from(Service.*).labelCount(name, 50L);"));
        assertTrue(e.getMessage().startsWith("checks.oal:1:"), "message was: " + e.getMessage());
        assertTrue(e.getMessage().contains("label_limit_long"), "message was: " + e.getMessage());
    }

    private static void assertLabelsOnTheWholeWay(int expected, List<Metrics> metrics) throws Exception {
        assertEquals(expected, labels(merge(metrics, m -> m)), "minute");
        assertEquals(expected, labels(merge(metrics, Metrics::toHour)), "hour");
        assertEquals(expected, labels(merge(metrics, Metrics::toDay)), "day");
        assertEquals(expected, labels(merge(metrics, OALLabelLimitTest::throughAnotherNode)), "minute of two nodes");

        final Metrics readFromStorage = metrics.get(0).getClass().getDeclaredConstructor().newInstance();
        for (final Metrics m : metrics) {
            readFromStorage.combine(m.toDay());
        }
        assertEquals(expected, labels(readFromStorage), "day read from the storage");
    }

    /**
     * Merges as the persistence worker does: the first row is kept, and the later ones are combined into it.
     */
    private static Metrics merge(List<Metrics> metrics, UnaryOperator<Metrics> row) throws Exception {
        final Metrics merged = throughAnotherNode(row.apply(metrics.get(0)));
        for (final Metrics m : metrics.subList(1, metrics.size())) {
            merged.combine(row.apply(m));
        }
        return merged;
    }

    private static Metrics throughAnotherNode(Metrics metrics) {
        try {
            final Metrics received = metrics.getClass().getDeclaredConstructor().newInstance();
            received.deserialize(metrics.serialize().build());
            return received;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static int labels(Metrics metrics) {
        metrics.calculate();
        final DataTable value = metrics instanceof LabelAvgMetrics
            ? ((LabelAvgMetrics) metrics).getValue() : ((LabelCountMetrics) metrics).getValue();
        return value.size();
    }

    /**
     * @return one minute row per source, each with a label of its own.
     */
    private static List<Metrics> dispatch(String script) throws Exception {
        final OALScriptRunner runner = OALScriptRunner.compile(script);
        final List<Metrics> metrics = new ArrayList<>();
        for (int i = 0; i < SOURCES; i++) {
            final Service service = new Service();
            service.setName(String.format("service-%03d", i));
            service.setLayer(Layer.GENERAL);
            service.setLatency(100);
            service.setTimeBucket(202611201200L);
            service.setOriginalTags(new HashMap<>());
            service.setTags(new ArrayList<>());
            metrics.addAll(runner.dispatch(service));
        }
        return metrics;
    }
}
