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
import java.util.Map;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter.CounterWindow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * One rule that reads one family twice, the third way counters can meet in a {@link CounterWindow}, next to
 * {@link BanyanDBErrorRateReproTest} (several families in one rule) and {@link CrossRuleCounterWindowTest}
 * (one family in several rules).
 *
 * <p>An error rate is the usual case: the errors are picked with {@code tagEqual('status', '500')}, and
 * {@code .sum(['service'])} then drops {@code status}, so the errors and the total have the same rule, family
 * and labels. Each call must still compare its counter with that counter's own earlier value.
 *
 * <p>The service gets 10 requests a second and exactly one of them fails, scraped every 30 seconds in order.
 */
class SameFamilyCounterWindowTest {

    private static final String TOTAL = "requests_total.sum(['service'])";
    private static final String ERRORS = "requests_total.tagEqual('status','500').sum(['service'])";
    private static final int SCRAPE_SECONDS = 30;

    @BeforeEach
    void resetWindow() {
        CounterWindow.INSTANCE.reset();
    }

    @ParameterizedTest
    @ValueSource(strings = {".increase('PT1M')", ".rate('PT1M')", ".irate()"})
    void errorRateIsSteady(final String function) {
        final Expression rule = DSL.parse(
            "meter_error_rate", ERRORS + function + " * 100 / " + TOTAL + function);
        rule.run(scrape(0));
        for (int second = SCRAPE_SECONDS; second <= 600; second += SCRAPE_SECONDS) {
            assertEquals(10.0, run(rule, second), 1e-9, function + " at " + second + "s");
        }
    }

    @Test
    void callInsideAnArgumentHasItsOwnHistory() {
        final Expression rule = DSL.parse(
            "meter_error_ratio", ERRORS + ".rate('PT1M').safeDiv(" + TOTAL + ".rate('PT1M'))");
        rule.run(scrape(0));
        for (int second = SCRAPE_SECONDS; second <= 600; second += SCRAPE_SECONDS) {
            assertEquals(0.1, run(rule, second), 1e-9, "at " + second + "s");
        }
    }

    /**
     * The shorter window drops the samples it no longer needs, which the longer one still does.
     */
    @Test
    void windowsOfDifferentLengthsDoNotShareSamples() {
        final Expression rule = DSL.parse(
            "meter_two_windows", TOTAL + ".increase('PT1M') + " + TOTAL + ".increase('PT5M')");
        for (int second = 0; second <= 600; second += SCRAPE_SECONDS) {
            final double expected = 10.0 * Math.min(second, 60) + 10.0 * Math.min(second, 300);
            assertEquals(expected, run(rule, second), 1e-9, "at " + second + "s");
        }
    }

    /**
     * The same text twice is still two calls: irate() replaces the value it compares with, so the second call
     * would compare the counter with itself.
     */
    @Test
    void identicalCallsReturnTheSameRate() {
        final Expression rule = DSL.parse("meter_twice", TOTAL + ".irate() + " + TOTAL + ".irate()");
        rule.run(scrape(0));
        for (int second = SCRAPE_SECONDS; second <= 300; second += SCRAPE_SECONDS) {
            assertEquals(20.0, run(rule, second), 1e-9, "at " + second + "s");
        }
    }

    @Test
    void ruleCannotPassTheCallNumber() {
        for (final String call : new String[] {".increase('PT1M', 1)", ".rate('PT1M', 1)", ".irate(1)"}) {
            assertThrows(Exception.class, () -> DSL.parse("meter_numbered", TOTAL + call), call);
        }
    }

    private static double run(final Expression rule, final int second) {
        final Result result = rule.run(scrape(second));
        assertTrue(result.isSuccess(), () -> "at " + second + "s: " + result.getError());
        assertEquals(1, result.getData().samples.length);
        return result.getData().samples[0].getValue();
    }

    private static Map<String, SampleFamily> scrape(final int second) {
        return Map.of(
            "requests_total",
            SampleFamilyBuilder.newBuilder(
                sample("200", second, 900 + 9 * second),
                sample("500", second, 100 + second)
            ).build()
        );
    }

    private static Sample sample(final String status, final int second, final double value) {
        return Sample.builder()
                     .name("requests_total")
                     .labels(ImmutableMap.of("service", "checkout", "status", status))
                     .timestamp(1_700_000_000_000L + second * 1000L)
                     .value(value)
                     .build();
    }
}
