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

package org.apache.skywalking.oap.meter.analyzer.v2.dsl.counter;

import com.google.common.collect.ImmutableMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.meter.analyzer.v2.compiler.MALClassGenerator;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.MalExpression;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Sample;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamily;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Counter functions in compiled rules: every result comes from the growth of the received series themselves. The
 * numbers are those of counters that grow by a constant number a second.
 */
class CounterRuleTest {
    private static final long START = 1_700_000_040_000L;

    @Test
    void twoCallsOnOneMetricDoNotShareAWindow() throws Exception {
        final Rule rule = new Rule("r.tagEqual('status', '500').sum(['svc']).rate('PT1M') * 100"
                                       + " / r.sum(['svc']).rate('PT1M')");
        for (int second = 0; second <= 120; second += 15) {
            final List<Double> result = rule.push(
                second, sample("r", 900 + second * 9, "svc", "a", "status", "200"),
                sample("r", 100 + second, "svc", "a", "status", "500"));
            assertEquals(second == 0 ? List.of() : List.of(10D), result);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"r.sum(['svc']).irate()", "r.sum(['svc']).rate('PT1M')"})
    void aRateUsesTheFractionsOfASecond(final String expression) throws Exception {
        final Rule rule = new Rule(expression);
        rule.push(sample("r", 100, "svc", "a", "pod", "1"), sample("r", 200, "svc", "a", "pod", "2"));
        // Both count two a second, but the second pod is 0.4 seconds late.
        assertResult(List.of(4D), rule.push(atMillis("r", 15_500, 131, "svc", "a", "pod", "1"),
                                            atMillis("r", 15_900, 231.8, "svc", "a", "pod", "2")));
    }

    @Test
    void twoRulesWithOneNameDoNotShareAWindow() throws Exception {
        final Rule read = new Rule("r.tagEqual('type', 'read').sum(['svc']).increase('PT1M')");
        final Rule write = new Rule("r.tagEqual('type', 'write').sum(['svc']).increase('PT1M')");
        for (int minute = 0; minute <= 3; minute++) {
            final Sample[] push = {
                sample("r", 1000 + minute * 60, "svc", "a", "type", "read"),
                sample("r", 50 + minute * 6, "svc", "a", "type", "write")
            };
            assertEquals(minute == 0 ? List.of() : List.of(60D), read.push(minute * 60, push));
            assertEquals(minute == 0 ? List.of() : List.of(6D), write.push(minute * 60, push));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "r.sum(['svc']).irate()",
        "r.sum(['svc']).rate('PT1M')",
        "r.sum(['svc']).rate('PT1M').max(['svc'])",
        "r.avg(['svc']).rate('PT1M')",
        "r.max(['svc']).rate('PT1M')",
        "r.min(['svc']).rate('PT1M')",
        "(r * 100).sum(['svc']).rate('PT1M') / 100",
        "r.tag({tags -> tags.remove('pod')}).rate('PT1M')",
        "(r * 100).sum(['svc']).irate() / 100",
        "(r + r.valueGreater(0)).sum(['svc']).rate('PT1M') / 2"
    })
    void twoSendersDoNotMix(final String expression) throws Exception {
        final Rule rule = new Rule(expression);
        for (int second = 0; second <= 180; second += 15) {
            // One a second, and four a second, with 7 seconds between the pushes.
            assertResult(second == 0 ? List.of() : List.of(1D),
                         rule.push(second, sample("r", 1000 + second, "svc", "a", "pod", "1")));
            assertResult(second == 0 ? List.of() : List.of(4D),
                         rule.push(second + 7, sample("r", 900_000 + second * 4, "svc", "a", "pod", "2")));
        }
    }

    @Test
    void aNewVersionOfTheRuleStartsWithoutHistory() throws Exception {
        final Rule before = new Rule("r.tagEqual('id', '/a').sum(['svc']).increase('PT1M')");
        final Rule after = new Rule("r.tagEqual('id', '/b').sum(['svc']).increase('PT1M')");
        before.push(0, sample("r", 100, "svc", "a", "id", "/a"), sample("r", 900_000, "svc", "a", "id", "/b"));
        assertEquals(List.of(), after.push(
            60, sample("r", 160, "svc", "a", "id", "/a"), sample("r", 900_060, "svc", "a", "id", "/b")));
        assertEquals(List.of(60D), after.push(
            120, sample("r", 220, "svc", "a", "id", "/a"), sample("r", 900_120, "svc", "a", "id", "/b")));
    }

    @Test
    void aRestartedSeriesHasNoResultUntilTheRangeHasPassedIt() throws Exception {
        final Rule rule = new Rule("r.sum(['svc']).increase('PT1M')");
        final List<List<Double>> results = new ArrayList<>();
        for (int second = 0; second <= 180; second += 15) {
            final double value = second < 90 ? 100_000 + second : second - 90;
            results.add(rule.push(second, sample("r", value, "svc", "a")));
        }
        // The process restarts at 90 seconds. 150 is the first push that is compared with a value after it.
        assertEquals(List.of(60D), results.get(75 / 15));
        for (int second = 90; second < 150; second += 15) {
            assertEquals(List.of(), results.get(second / 15), "second " + second);
        }
        assertEquals(List.of(60D), results.get(150 / 15));
    }

    @Test
    void aRestartedPodIsLeftOutOfTheSum() throws Exception {
        final Rule rule = new Rule("r.sum(['svc']).increase('PT1M')");
        for (int minute = 0; minute <= 5; minute++) {
            final double restarting = minute < 3 ? 50_000 + minute * 60 : (minute - 3) * 60;
            final List<Double> result = rule.push(
                minute * 60, sample("r", 1000 + minute * 60, "svc", "a", "pod", "1"),
                sample("r", restarting, "svc", "a", "pod", "2"));
            assertEquals(minute == 0 ? List.of() : List.of(minute == 3 ? 60D : 120D), result, "minute " + minute);
        }
    }

    @Test
    void aRatioIsNotStoredWhileASeriesOfItIsLeftOut() throws Exception {
        final String ratio = "t.sum(['svc']).increase('PT1M') / r.sum(['svc']).increase('PT1M') * 100";
        final Rule rule = new Rule(ratio);
        final Rule idle = new Rule(ratio);
        for (int minute = 0; minute <= 3; minute++) {
            // Pod 2 restarts before minute 2: its small counter has passed the old value again, the big one has not.
            final Sample[] requests = {
                sample("r", 1000 + minute * 60, "svc", "a", "pod", "1"),
                sample("r", minute < 2 ? 50_000 + minute * 60 : minute * 60, "svc", "a", "pod", "2")
            };
            final List<Double> result = rule.push(
                minute * 60, requests[0], requests[1],
                sample("t", 100 + minute * 12, "svc", "a", "pod", "1"),
                sample("t", minute * 12, "svc", "a", "pod", "2"));
            assertEquals(minute == 0 || minute == 2 ? List.of() : List.of(20D), result, "minute " + minute);

            // Nothing dropped is nothing dropped, with any number of requests.
            assertEquals(minute == 0 ? List.of() : List.of(0D), idle.push(
                minute * 60, requests[0], requests[1],
                sample("t", 100, "svc", "a", "pod", "1"), sample("t", 7, "svc", "a", "pod", "2")));
        }
    }

    @Test
    void aRatioProductOrDifferenceNeedsAllSeriesOnBothSides() throws Exception {
        final double[][] before = {{100, 400}, {1, 200}, {176, 205}};
        // Pod 1 goes on. Pod 3 restarts. Pod 2 too, but its small counter has passed the old value again.
        final double[][] different = {{125, 500}, {101, 101}, {1, 4}};
        final double[][] same = {{125, 500}, {26, 300}, {1, 4}};
        for (final String operation : List.of("d.sum(['svc']).increase('PT1M').safeDiv(t.sum(['svc']).increase('PT1M'))",
                                              "d.sum(['svc']).increase('PT1M') / t.sum(['svc']).increase('PT1M')",
                                              "d.sum(['svc']).increase('PT1M') * t.sum(['svc']).increase('PT1M')",
                                              "(d.sum(['svc']) * t.sum(['svc'])).increase('PT1M')",
                                              "t.sum(['svc']).increase('PT1M') - d.sum(['svc']).increase('PT1M')",
                                              "(t.sum(['svc']) - d.sum(['svc'])).increase('PT1M')")) {
            assertEquals(List.of(), secondResult(operation, before, different), operation);
            // Which series the two sides have left out can't be told from the labels, so this isn't stored either.
            assertEquals(List.of(), secondResult(operation, before, same), operation);
        }
        // A sum has less in it, but nothing wrong.
        final String sum = "t.sum(['svc']).increase('PT1M') + d.sum(['svc']).increase('PT1M')";
        assertEquals(List.of(225D), secondResult(sum, before, different));
        assertEquals(List.of(250D), secondResult(sum, before, same));
    }

    private static List<Double> secondResult(final String expression, final double[][]... pushes) throws Exception {
        final Rule rule = new Rule(expression);
        List<Double> result = List.of();
        for (int minute = 0; minute < pushes.length; minute++) {
            final List<Sample> samples = new ArrayList<>();
            for (int i = 0; i < pushes[minute].length; i++) {
                final String pod = String.valueOf(i + 1);
                samples.add(sample("d", pushes[minute][i][0], "svc", "a", "pod", pod, "reason", "sampled"));
                samples.add(sample("t", pushes[minute][i][1], "svc", "a", "pod", pod));
            }
            result = rule.push(minute * 60, samples.toArray(new Sample[0]));
        }
        return result;
    }

    @Test
    void whatANewSeriesCountsDoesNotDependOnTheOrderAfterAMissedPush() throws Exception {
        for (final boolean reversed : new boolean[] {false, true}) {
            final Rule rule = new Rule(
                "d.sum(['svc']).increase('PT1M').safeDiv(t.sum(['svc']).increase('PT1M')) * 100");
            final Sample[] first = {
                sample("t", 100, "svc", "a", "pod", "1"), sample("d", 10, "svc", "a", "pod", "1")
            };
            final Sample[] second = {
                sample("t", 0, "svc", "a", "pod", "2"), sample("d", 0, "svc", "a", "pod", "2")
            };
            rule.push(0, first[0], first[1], second[0], second[1]);
            // Pod 2 misses a push. Pod 3 is new at 60 seconds.
            rule.push(15, first);
            for (int at = 60; at <= 90; at += 15) {
                assertResult(List.of(100D), rule.push(
                    at, reversed ? second[0] : first[0], reversed ? first[0] : second[0], first[1], second[1],
                    sample("t", 100, "svc", "a", "pod", "3"), sample("d", 100, "svc", "a", "pod", "3")));
            }
        }
    }

    @Test
    void theFirstValueOfANewSeriesGrewSinceTheLastPush() throws Exception {
        // As with a 0 in every push before. With 40 seconds, the push of 80 seconds before is taken, as for the others.
        final int[][] intervalAndResult = {{15, 100}, {40, 75}, {60, 100}, {120, 50}, {300, 20}};
        for (final int[] each : intervalAndResult) {
            for (final String expression : List.of("r.sum(['svc']).increase('PT1M')", "r.sum(['svc']).rate('PT1M') * 60",
                                                   "(r.sum(['svc']) - t.sum(['svc'])).increase('PT1M')")) {
                final Rule rule = new Rule(expression);
                final Sample known = sample("r", 1000, "svc", "a", "status", "200");
                final Sample other = sample("t", 500, "svc", "a");
                for (int push = 0; push < 8; push++) {
                    rule.push(push * each[0], known, other);
                }
                assertResult(List.of((double) each[1]), rule.push(
                    8 * each[0], known, other, sample("r", 100, "svc", "a", "status", "500")));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {15, 40, 45, 60, 90, 300})
    void aNewSeriesHasTheTimesOfItsGroupOnBothSidesOfARatio(final int interval) throws Exception {
        for (final String function : List.of("increase('PT1M')", "rate('PT1M')", "irate()", "increase('PT5M')")) {
            final Rule rule = new Rule("d.sum(['svc'])." + function + " / t.sum(['svc'])." + function + " * 100");
            for (int push = 0; push < 8; push++) {
                rule.push(push * interval, sample("d", 20, "svc", "a", "rule", "x"), sample("t", 100, "svc", "a"));
            }
            // All 100 that are added to the total belong to a new series of the left side.
            for (int push = 8; push < 10; push++) {
                final List<Double> result = rule.push(
                    push * interval, sample("d", 20, "svc", "a", "rule", "x"),
                    sample("d", 100, "svc", "a", "rule", "y"), sample("t", 200, "svc", "a"));
                if (push == 8 || !function.startsWith("irate") && interval <= 40) {
                    assertResult(List.of(100D), result);
                }
            }
        }
    }

    @Test
    void aNewSeriesWithSeveralPointsInItsFirstPushCountsFromZero() throws Exception {
        for (final boolean together : new boolean[] {true, false}) {
            final Rule rule = new Rule("r.sum(['svc']).increase('PT1M')");
            for (int second = 0; second <= 45; second += 15) {
                rule.push(second, sample("r", 100, "svc", "a"));
            }
            final Sample[] older = {at("r", 60, 110, "svc", "a"), at("r", 60, 8, "svc", "a", "error", "timeout")};
            final Sample[] newest = {at("r", 75, 110, "svc", "a"), at("r", 75, 10, "svc", "a", "error", "timeout")};
            if (together) {
                assertEquals(List.of(20D), rule.push(older[0], older[1], newest[0], newest[1]));
            } else {
                rule.push(older);
                assertEquals(List.of(20D), rule.push(newest));
            }
            assertEquals(List.of(20D), rule.push(90, sample("r", 110, "svc", "a"),
                                                 sample("r", 10, "svc", "a", "error", "timeout")));
        }
        // Without a known group the first push has the growth between its own points.
        final Rule alone = new Rule("r.sum(['svc']).increase('PT1M')");
        assertEquals(List.of(6D), alone.push(at("r", 0, 100, "svc", "a"), at("r", 60, 106, "svc", "a")));
    }

    @Test
    void aSeriesThatJoinsWithinTheFirstPushCountsFromZero() throws Exception {
        final Map<String, Double> expected = new LinkedHashMap<>();
        expected.put("t.sum(['svc']).increase('PT1M')", 20D);
        expected.put("(t.tagEqual('error', 'timeout').sum(['svc']) + t.sum(['svc']) * 0).increase('PT1M')", 10D);
        expected.put("d.sum(['svc']).increase('PT1M') / t.sum(['svc']).increase('PT1M') * 1000", 2000D);
        // The timeouts are a group of their own here, until the last sum.
        expected.put("(t.sum(['svc', 'error']) + d.sum(['svc', 'error'])).sum(['svc']).increase('PT1M')", 60D);
        final Sample[][] observations = {
            {at("t", 15, 100, "svc", "a"), at("d", 15, 100, "svc", "a")},
            {at("t", 30, 110, "svc", "a"), at("d", 30, 110, "svc", "a"),
                at("t", 30, 5, "svc", "a", "error", "timeout", "route", "x"),
                at("t", 30, 3, "svc", "a", "error", "timeout", "route", "y"),
                at("d", 30, 16, "svc", "a", "error", "timeout", "route", "x"),
                at("d", 30, 8, "svc", "a", "error", "timeout", "route", "y")},
            {at("t", 45, 110, "svc", "a"), at("d", 45, 110, "svc", "a"),
                at("t", 45, 6, "svc", "a", "error", "timeout", "route", "x"),
                at("t", 45, 4, "svc", "a", "error", "timeout", "route", "y"),
                at("d", 45, 20, "svc", "a", "error", "timeout", "route", "x"),
                at("d", 45, 10, "svc", "a", "error", "timeout", "route", "y")}
        };
        for (final Map.Entry<String, Double> entry : expected.entrySet()) {
            final Rule together = new Rule(entry.getKey());
            assertEquals(List.of(entry.getValue()), together.push(
                Arrays.stream(observations).flatMap(Arrays::stream).toArray(Sample[]::new)), entry.getKey());
            final Rule oneByOne = new Rule(entry.getKey());
            oneByOne.push(observations[0]);
            oneByOne.push(observations[1]);
            assertEquals(List.of(entry.getValue()), oneByOne.push(observations[2]), entry.getKey());
            for (final Rule rule : List.of(together, oneByOne)) {
                assertEquals(List.of(entry.getValue()), rule.push(60, observations[2]), entry.getKey());
            }
        }
    }

    @Test
    void theSeriesOfTheFirstPushAreNotNewBecauseOfTheirDifferentTimes() throws Exception {
        // Pod 2 is 7 seconds behind pod 1, and both are older than the OAP.
        final Rule sum = new Rule("r.sum(['svc']).increase('PT1M')");
        assertEquals(List.of(30D), sum.push(
            at("r", 0, 1000, "svc", "a", "pod", "1"), at("r", 15, 1015, "svc", "a", "pod", "1"),
            at("r", 7, 50_000, "svc", "a", "pod", "2"), at("r", 22, 50_015, "svc", "a", "pod", "2")));

        // Pod 1 restarts. Its large bucket has passed the old value again and is left out with the small one.
        final Rule histogram = new Rule("r.sum(['svc', 'le']).increase('PT1M')");
        assertEquals(List.of(15D), histogram.push(
            at("r", 0, 10, "svc", "a", "pod", "1", "le", "10"), at("r", 15, 1, "svc", "a", "pod", "1", "le", "10"),
            at("r", 0, 10, "svc", "a", "pod", "1", "le", "20"), at("r", 15, 11, "svc", "a", "pod", "1", "le", "20"),
            at("r", 7, 50_000, "svc", "a", "pod", "2", "le", "20"),
            at("r", 22, 50_015, "svc", "a", "pod", "2", "le", "20")));
    }

    @Test
    void aNewSeriesOfAChainIsTheSameAsOneThatSentZeros() throws Exception {
        final String expression = "r.sum(['svc']).increase('PT1M').increase('PT5M')";
        final Rule joined = new Rule(expression);
        final Rule fromTheStart = new Rule(expression);
        for (int push = 0; push < 30; push++) {
            // Two points in each push. Pod 2 starts to count at push 12.
            final List<Sample> both = new ArrayList<>();
            for (int second = push * 40; second < push * 40 + 40; second += 20) {
                both.add(at("r", second, 1000 + second, "svc", "a", "pod", "1"));
                both.add(at("r", second, push < 12 ? 0 : (second - 460) * (second - 460), "svc", "a", "pod", "2"));
            }
            final List<Double> expected = fromTheStart.push(both.toArray(new Sample[0]));
            final Sample[] received = both.stream()
                                          .filter(it -> it.getValue() > 0)
                                          .toArray(Sample[]::new);
            assertResult(expected, joined.push(received));
        }
    }

    @Test
    void aLateFirstValueEndsTheZerosOfANewSeries() throws Exception {
        final int[][] orders = {{0, 15, 30, 60, 75}, {0, 30, 60, 15, 75}};
        for (final int[] order : orders) {
            final Rule rule = new Rule("d.sum(['svc']).increase('PT1M') / t.sum(['svc']).increase('PT1M') * 100");
            List<Double> last = List.of();
            for (final int second : order) {
                final List<Sample> push = new ArrayList<>();
                push.add(sample("d", second, "svc", "a", "pod", "1"));
                push.add(sample("t", second * 4, "svc", "a", "pod", "1"));
                if (second == 15 || second >= 60) {
                    // Pod 2 was at 4 of 4 at 15 seconds, missed a push, and has 8 of 8 since.
                    push.add(sample("d", second == 15 ? 4 : 8, "svc", "a", "pod", "2"));
                    push.add(sample("t", second == 15 ? 4 : 8, "svc", "a", "pod", "2"));
                }
                last = rule.push(second, push.toArray(new Sample[0]));
            }
            assertResult(List.of(64 / 244D * 100), last);
        }
    }

    @Test
    void aNewSeriesCountsAlsoWhenAllOthersOfItsGroupRestarted() throws Exception {
        final Rule sum = new Rule("r.sum(['svc']).increase('PT1M')");
        final Rule ratio = new Rule("r.tagEqual('error', 'timeout').sum(['svc']).increase('PT1M')"
                                        + " / r.sum(['svc']).increase('PT1M')");
        for (final Rule rule : List.of(sum, ratio)) {
            rule.push(0, sample("r", 100, "svc", "a", "error", "no"));
        }
        for (int repeated = 0; repeated < 2; repeated++) {
            final Sample[] push = {
                sample("r", 1, "svc", "a", "error", "no"), sample("r", 8, "svc", "a", "error", "timeout")
            };
            assertEquals(List.of(8D), sum.push(60, push));
            assertEquals(List.of(), ratio.push(60, push));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "d.sum(['svc']).increase('PT1M') * t.sum(['svc']).increase('PT1M')",
        "d.sum(['svc']).increase('PT1M').safeDiv(t.sum(['svc']).increase('PT1M'))",
        "d.sum(['svc']).increase('PT1M') / (t.sum(['svc']).increase('PT1M') + 1)",
        "(d.sum(['svc']) * t.sum(['svc'])).increase('PT1M')",
        "(d.sum(['svc']) / t.sum(['svc'])).increase('PT1M')"
    })
    void aRatioOrProductIsZeroWhenItsLeftSideIsZeroAndComplete(final String expression) throws Exception {
        final Rule rule = new Rule(expression);
        final Sample dropped = sample("d", 0, "svc", "a", "pod", "1");
        assertEquals(List.of(), rule.push(0, dropped, sample("t", 500, "svc", "a", "pod", "1")));
        // The only pod restarted, or its right side did: nothing was dropped either way.
        assertEquals(List.of(0D), rule.push(60, dropped, sample("t", 10, "svc", "a", "pod", "1")));
    }

    @Test
    void aNewSeriesIsLeftOutWhenTheFunctionComesBeforeTheAggregation() throws Exception {
        final Rule after = new Rule("d.sum(['svc']).increase('PT1M') / t.sum(['svc']).increase('PT1M') * 1000");
        final Rule before = new Rule("d.increase('PT1M').sum(['svc']) / t.increase('PT1M').sum(['svc']) * 1000");
        final Sample[] failed = {
            sample("d", 110, "svc", "a"), sample("t", 110, "svc", "a"),
            sample("d", 20, "svc", "a", "error", "timeout"), sample("t", 5, "svc", "a", "error", "timeout")
        };
        for (final Rule rule : List.of(after, before)) {
            rule.push(0, sample("d", 100, "svc", "a"), sample("t", 100, "svc", "a"));
        }
        assertEquals(List.of(2000D), after.push(60, failed));
        assertEquals(List.of(1000D), before.push(60, failed));
    }

    @Test
    void aNewSeriesCountsFromZeroInAProductOrQuotientBeforeTheFunction() throws Exception {
        final Map<String, Double> expected = new LinkedHashMap<>();
        expected.put("(d.sum(['svc']) / t.sum(['svc']) * 100).increase('PT1M')", 200 / 11D - 10);
        expected.put("(d.sum(['svc']) * t.sum(['svc'])).increase('PT1M')", 200 * 1100D - 100 * 1000);
        expected.put("(d * t).sum(['svc']).increase('PT1M')", 100 * 100D);
        for (final Map.Entry<String, Double> entry : expected.entrySet()) {
            final Rule rule = new Rule(entry.getKey());
            final Sample[] known = {
                sample("d", 100, "svc", "a", "pod", "1"), sample("t", 1000, "svc", "a", "pod", "1")
            };
            final Sample[] joined = {
                known[0], known[1], sample("d", 100, "svc", "a", "pod", "2"), sample("t", 100, "svc", "a", "pod", "2")
            };
            for (int second = 0; second < 60; second += 15) {
                rule.push(second, known);
            }
            for (int second = 60; second < 120; second += 15) {
                assertResult(List.of(entry.getValue()), rule.push(second, joined));
            }
            assertResult(List.of(0D), rule.push(120, joined));
        }
    }

    @Test
    void aRatioIsNotStoredWhenOnlySomeSeriesOfASenderAreLeftOut() throws Exception {
        final String ratio = "d.sum(['svc']).increase('PT1M') / t.sum(['svc']).increase('PT1M') * 1000";
        // Only a timeout has the label: the requests restart in the duration only, the timeouts in the count only.
        final Rule optional = new Rule(ratio);
        optional.push(0, sample("d", 100, "svc", "a"), sample("d", 1, "svc", "a", "error", "timeout"),
                      sample("t", 10, "svc", "a"), sample("t", 20, "svc", "a", "error", "timeout"));
        assertEquals(List.of(), optional.push(
            60, sample("d", 10, "svc", "a"), sample("d", 6, "svc", "a", "error", "timeout"),
            sample("t", 20, "svc", "a"), sample("t", 5, "svc", "a", "error", "timeout")));

        // Pod 2 restarts in the count and in one of its two plugins.
        final Rule partial = new Rule(ratio);
        partial.push(0, sample("d", 0, "svc", "a", "pod", "1", "plugin", "x"),
                     sample("d", 0, "svc", "a", "pod", "1", "plugin", "y"),
                     sample("d", 100, "svc", "a", "pod", "2", "plugin", "x"),
                     sample("d", 1, "svc", "a", "pod", "2", "plugin", "y"),
                     sample("t", 0, "svc", "a", "pod", "1"), sample("t", 1000, "svc", "a", "pod", "2"));
        assertEquals(List.of(), partial.push(
            60, sample("d", 10, "svc", "a", "pod", "1", "plugin", "x"),
            sample("d", 10, "svc", "a", "pod", "1", "plugin", "y"),
            sample("d", 1, "svc", "a", "pod", "2", "plugin", "x"),
            sample("d", 11, "svc", "a", "pod", "2", "plugin", "y"),
            sample("t", 1000, "svc", "a", "pod", "1"), sample("t", 200, "svc", "a", "pod", "2")));
    }

    @Test
    void aRatioIsNotStoredWhenAProductOfItCannotBeTold() throws Exception {
        final Rule rule = new Rule("(a * b).sum(['svc']).increase('PT1M') / t.sum(['svc']).increase('PT1M')");
        final Sample[] first = {
            sample("a", 10, "svc", "a", "pod", "1"), sample("b", 1, "svc", "a", "pod", "1"),
            sample("t", 10, "svc", "a", "pod", "1"), sample("a", 10, "svc", "a", "pod", "2"),
            sample("b", 1, "svc", "a", "pod", "2"), sample("t", 0, "svc", "a", "pod", "2")
        };
        rule.push(0, first);
        // One factor of pod 2 misses a push, so the two are not known at the same time.
        rule.push(30, first[0], first[1], first[2], first[4], first[5]);
        assertEquals(List.of(), rule.push(
            90, sample("a", 20, "svc", "a", "pod", "1"), first[1], sample("t", 20, "svc", "a", "pod", "1"),
            sample("a", 20, "svc", "a", "pod", "2"), first[4], sample("t", 10, "svc", "a", "pod", "2")));
    }

    @Test
    void aSeriesIsNewWhenTheOtherSideOfItsProductIsKnown() throws Exception {
        final Rule rule = new Rule("(a * b).sum(['svc']).increase('PT1M') / t.sum(['svc']).increase('PT1M')");
        final Sample[] known = {
            sample("b", 1, "svc", "a", "pod", "1"), sample("b", 1, "svc", "a", "pod", "2"),
            sample("t", 0, "svc", "a", "pod", "2")
        };
        rule.push(0, known[0], known[1], known[2], sample("a", 10, "svc", "a", "pod", "1"),
                  sample("t", 10, "svc", "a", "pod", "1"));
        assertEquals(List.of(1D), rule.push(
            60, known[0], known[1], sample("a", 20, "svc", "a", "pod", "1"), sample("t", 20, "svc", "a", "pod", "1"),
            sample("a", 10, "svc", "a", "pod", "2"), sample("t", 10, "svc", "a", "pod", "2")));
    }

    @Test
    void aChainDoesNotGetAResultBackThatTheRestartHasTaken() throws Exception {
        final Rule rule = new Rule("r.increase('PT1M').increase('PT5M')");
        final int[][] pushes = {{0, 1000}, {15, 30}, {30, 30}, {45, 35}, {60, 40}, {105, 55}, {120, 60}, {180, 100}};
        List<Double> last = List.of();
        for (final int[] push : pushes) {
            last = rule.push(push[0], sample("r", push[1], "svc", "a"));
        }
        assertEquals(List.of(20D), last);
    }

    @Test
    void aSeriesThatHasNoResultOfAChainYetIsLeftOut() throws Exception {
        final Rule rule = new Rule("r.increase('PT1M').sum(['svc']).rate('PT1M')");
        final Sample first = sample("r", 1000, "svc", "a", "pod", "1");
        rule.push(0, first);
        rule.push(60, first);
        // A push of its own, so there is no group that pod 2 is new in.
        rule.push(120, first);
        rule.push(120, sample("r", 100, "svc", "a", "pod", "2"));
        assertResult(List.of(0D), rule.push(180, first, sample("r", 160, "svc", "a", "pod", "2")));
    }

    @Test
    void aRatioWithoutAResultAddsNothing() throws Exception {
        final String measure = "m.sum(['svc']).rate('PT1M').safeDiv(mc.sum(['svc']).rate('PT1M')) * 1000";
        final String stream = "s.sum(['svc']).rate('PT1M').safeDiv(sc.sum(['svc']).rate('PT1M')) * 1000";
        final Map<String, List<Double>> expected = new LinkedHashMap<>();
        expected.put(measure, List.of());
        expected.put(stream, List.of(400D));
        expected.put("(" + measure + ") + (" + stream + ")", List.of(400D));
        expected.put("(" + stream + ") + (" + measure + ")", List.of(400D));
        expected.put("(100 - (" + measure + ")) + (" + stream + ")", List.of(400D));
        for (final Map.Entry<String, List<Double>> entry : expected.entrySet()) {
            final Rule rule = new Rule(entry.getKey());
            rule.push(0, sample("m", 100, "svc", "a", "pod", "1"), sample("m", 100, "svc", "a", "pod", "2"),
                      sample("mc", 100, "svc", "a", "pod", "1"), sample("mc", 1, "svc", "a", "pod", "2"),
                      sample("s", 100, "svc", "a"), sample("sc", 100, "svc", "a"));
            // Pod 2 restarts, which shows in its latency only.
            assertEquals(entry.getValue(), rule.push(
                60, sample("m", 220, "svc", "a", "pod", "1"), sample("m", 7, "svc", "a", "pod", "2"),
                sample("mc", 700, "svc", "a", "pod", "1"), sample("mc", 1, "svc", "a", "pod", "2"),
                sample("s", 340, "svc", "a"), sample("sc", 700, "svc", "a")), entry.getKey());
        }
    }

    @Test
    void anEndedSeriesIsInNoResult() throws Exception {
        final Rule rule = new Rule("r.sum(['svc']).increase('PT1M')");
        final Sample[] both = {
            sample("r", 1000, "svc", "a", "pod", "1"), sample("r", 500, "svc", "a", "pod", "2")
        };
        assertEquals(List.of(), rule.push(0, both));
        assertEquals(List.of(60D), rule.push(60, sample("r", 1060, "svc", "a", "pod", "1")));
        assertEquals(List.of(60D), rule.push(120, sample("r", 1120, "svc", "a", "pod", "1")));
    }

    @Test
    void aNewSeriesCountsFromZeroInAKnownGroup() throws Exception {
        final Rule rule = new Rule("r.sum(['svc']).increase('PT1M')");
        final double[] errors = {8, 8, 8, 8, 8, 9};
        for (int second = 0; second <= 45; second += 15) {
            rule.push(second, sample("r", 1000, "svc", "a", "status", "200"));
        }
        final List<List<Double>> results = new ArrayList<>();
        for (int i = 0; i < errors.length; i++) {
            results.add(rule.push(60 + i * 15, sample("r", 1000, "svc", "a", "status", "200"),
                                  sample("r", errors[i], "svc", "a", "status", "500")));
        }
        assertEquals(List.of(List.of(8D), List.of(8D), List.of(8D), List.of(8D), List.of(0D), List.of(1D)), results);
    }

    @Test
    void theOrderOfTheSamplesDoesNotChangeWhatANewSeriesCounts() throws Exception {
        for (final String function : List.of("increase('PT1M')", "rate('PT1M') * 60", "irate() * 60")) {
            for (final boolean reversed : new boolean[] {false, true}) {
                final Rule rule = new Rule("r.sum(['svc'])." + function);
                final Sample steady = sample("r", 100, "svc", "a", "pod", "1");
                rule.push(0, steady, sample("r", 500, "svc", "a", "pod", "2"));
                rule.push(60, sample("r", 160, "svc", "a", "pod", "1"));
                // Pod 2 missed a push and comes back without growth, a third series is new.
                final Sample[] push = {
                    sample("r", 500, "svc", "a", "pod", "2"), sample("r", 220, "svc", "a", "pod", "1"),
                    sample("r", 8, "svc", "a", "pod", "3")
                };
                if (reversed) {
                    Collections.reverse(Arrays.asList(push));
                }
                assertResult(List.of(68D), rule.push(120, push));
            }
        }
    }

    @Test
    void aNewSeriesCountsFromZeroInTheMaximumAndMinimumOfAKnownGroup() throws Exception {
        final Rule max = new Rule("r.max(['svc']).increase('PT1M')");
        final Rule min = new Rule("r.min(['svc']).increase('PT1M')");
        final double[] added = {80, 90, 190};
        final List<List<Double>> highest = new ArrayList<>();
        final List<List<Double>> lowest = new ArrayList<>();
        for (int i = -1; i < added.length; i++) {
            final Sample known = sample("r", 1000 + i * 60, "svc", "a", "status", "200");
            final Sample[] push = i < 0
                ? new Sample[] {known} : new Sample[] {known, sample("r", added[i], "svc", "a", "status", "500")};
            highest.add(max.push(60 + i * 60, push));
            lowest.add(min.push(60 + i * 60, push));
        }
        assertEquals(List.of(List.of(), List.of(80D), List.of(60D), List.of(100D)), highest);
        assertEquals(List.of(List.of(), List.of(60D), List.of(10D), List.of(60D)), lowest);
    }

    @Test
    void aSeriesOfAnUnknownGroupHasNoFirstResult() throws Exception {
        final Rule rule = new Rule("r.sum(['svc']).increase('PT1M')");
        assertEquals(List.of(), rule.push(0, sample("r", 1000, "svc", "a")));
        assertEquals(List.of(60D), rule.push(
            60, sample("r", 1060, "svc", "a"), sample("r", 900_000, "svc", "b")));
    }

    @ParameterizedTest
    @ValueSource(ints = {5, 15, 20, 30, 40, 45, 60, 90, 300})
    void thePushIntervalDoesNotChangeTheResult(final int interval) throws Exception {
        final Rule increase = new Rule("r.sum(['svc']).increase('PT1M')");
        final Rule rate = new Rule("r.sum(['svc']).rate('PT1M')");
        for (int i = 0; i <= 20; i++) {
            final Sample received = sample("r", 1000 + i * interval, "svc", "a");
            final List<Double> grown = increase.push(i * interval, received);
            assertResult(i == 0 ? List.of() : List.of(1D), rate.push(i * interval, received));
            if (i * interval >= 60) {
                assertResult(List.of(60D), grown);
            }
        }
    }

    @Test
    void twoRangesOfOneMetricFollowTheirOwnRange() throws Exception {
        final Rule rule = new Rule("r.sum(['svc']).rate('PT1M') / r.sum(['svc']).rate('PT5M')");
        final List<Double> results = new ArrayList<>();
        for (int minute = 0; minute <= 15; minute++) {
            // One a second, then two a second from minute 10 on.
            final double value = minute <= 10 ? minute * 60 : 600 + (minute - 10) * 120;
            results.addAll(rule.push(minute * 60, sample("r", value, "svc", "a")));
        }
        assertResult(List.of(1D, 2 / 1.2, 2 / 1.4, 2 / 1.6, 2 / 1.8, 1D), results.subList(9, 15));
    }

    @Test
    void chainedFunctionsAreAppliedOneAfterTheOtherToTheReceivedSeries() throws Exception {
        final double[] received = {1000, 1060, 1120, 1240, 1360};
        final Rule plain = new Rule("r.increase('PT1M').increase('PT5M')");
        final Rule summed = new Rule("r.increase('PT1M').sum(['svc']).increase('PT5M')");
        final List<List<Double>> expected = List.of(
            List.of(), List.of(), List.of(0D), List.of(60D), List.of(60D));
        final List<List<Double>> plainResults = new ArrayList<>();
        final List<List<Double>> summedResults = new ArrayList<>();
        for (int minute = 0; minute < received.length; minute++) {
            plainResults.add(plain.push(minute * 60, sample("r", received[minute], "svc", "a")));
            summedResults.add(summed.push(minute * 60, sample("r", received[minute], "svc", "a")));
        }
        assertEquals(expected, plainResults);
        assertEquals(expected, summedResults);
    }

    @Test
    void theOuterFunctionOfAChainIsScaledOnceTheInnerOneIsKnownForItsRange() throws Exception {
        final Rule rule = new Rule("r.increase('PT1M').increase('PT5M')");
        final List<List<Double>> results = new ArrayList<>();
        for (int minute = 0; minute <= 12; minute++) {
            // Every minute it grows by 60 more than in the minute before.
            results.add(rule.push(minute * 60, sample("r", 30 * minute * (minute + 1), "svc", "a")));
        }
        assertEquals(List.of(List.of(), List.of(), List.of(60D), List.of(120D), List.of(180D), List.of(240D)),
                     results.subList(0, 6));
        for (int minute = 6; minute <= 12; minute++) {
            assertEquals(List.of(300D), results.get(minute), "minute " + minute);
        }
        // 4 minutes and a half is the time nearest to 5 minutes with a push every 90 seconds.
        final Rule scaled = new Rule("r.increase('PT1M30S').increase('PT5M')");
        for (int push = 0; push <= 10; push++) {
            final List<Double> result = scaled.push(push * 90, sample("r", 45 * push * (push + 1), "svc", "a"));
            if (push >= 2) {
                assertEquals(List.of(push < 5 ? (push - 1) * 90D : 300D), result, "push " + push);
            }
        }
    }

    @Test
    void theResultOfAnExtensionFunctionHasAWindowOfItsOwn() throws Exception {
        final Rule rule = new Rule("r.sum(['svc']).test::scale(2.0).increase('PT1M')");
        assertEquals(List.of(), rule.push(0, sample("r", 1000, "svc", "a", "pod", "1")));
        assertEquals(List.of(120D), rule.push(60, sample("r", 1060, "svc", "a", "pod", "1")));
        assertEquals(List.of(120D), rule.push(120, sample("r", 1120, "svc", "a", "pod", "1")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "(r / t).rate('PT1M').rate('PT1M')",
        "(r * t).sum(['svc']).increase('PT1M').increase('PT5M')",
        "r.safeDiv(t).rate('PT1M').rate('PT1M')",
        "r.valueGreater(1).rate('PT1M').rate('PT1M')",
        "r.rate('1 minute')",
        "r.increase('PT0S')",
        "r.increase('-PT1M')"
    })
    void aRuleWithoutADefinedResultIsRejected(final String expression) {
        assertThrows(Exception.class, () -> new Rule(expression));
    }

    @Test
    void aSeriesOfOnePushTakesPartOnce() throws Exception {
        final Rule rule = new Rule("r.sum(['svc']).increase('PT1M')");
        // Two scopes with equal labels in one push are added up, an older point only fills the window.
        rule.push(at("r", 0, 100, "svc", "a"), at("r", 0, 40, "svc", "a"));
        assertEquals(List.of(66D), rule.push(
            at("r", 60, 160, "svc", "a"), at("r", 60, 46, "svc", "a"), at("r", 30, 173, "svc", "a")));
    }

    @Test
    void aLateOrRepeatedPushDoesNotDisturbTheNextOnes() throws Exception {
        final Rule rule = new Rule("r.sum(['svc']).increase('PT1M')");
        for (final int second : new int[] {0, 15, 30, 45, 60, 60, 90, 75, 75, 105, 120, 165, 150, 135, 180}) {
            final List<Double> result = rule.push(second, sample("r", 1000 + second, "svc", "a"));
            if (second >= 60) {
                assertEquals(List.of(60D), result, "second " + second);
            }
        }
    }

    @Test
    void theHalvesOfASplitPushDoNotMix() throws Exception {
        final Rule rule = new Rule("r.sum(['svc']).increase('PT1M')");
        for (int minute = 0; minute <= 3; minute++) {
            assertEquals(minute == 0 ? List.of() : List.of(60D), rule.push(
                minute * 60, sample("r", 1000 + minute * 60, "svc", "a", "pod", "1")));
            assertEquals(minute == 0 ? List.of() : List.of(6D), rule.push(
                minute * 60, sample("r", minute * 6, "svc", "a", "pod", "2")));
        }
    }

    @Test
    void aMissedPushOfOnePodIsConvertedToTheTimeOfTheOthers() throws Exception {
        final Rule rule = new Rule("r.sum(['svc']).rate('PT1M')");
        for (int second = 0; second <= 240; second += 15) {
            final Sample steady = sample("r", 1000 + second, "svc", "a", "pod", "1");
            final Sample missing = sample("r", second * 3, "svc", "a", "pod", "2");
            final List<Double> result = second == 60 || second == 75
                ? rule.push(second, steady) : rule.push(second, steady, missing);
            assertResult(second == 0 ? List.of() : List.of(second == 60 || second == 75 ? 1D : 4D), result);
        }
    }

    @Test
    void sendersThatPushAtTheSameMomentDoNotMix() throws Exception {
        final Rule rule = new Rule("r.sum(['svc']).rate('PT1M') * 60 / t.sum(['svc']).rate('PT1M')");
        final int senders = 8;
        final ExecutorService pool = Executors.newFixedThreadPool(senders);
        try {
            final List<Future<?>> running = new ArrayList<>();
            for (int i = 1; i <= senders; i++) {
                final int growth = i;
                running.add(pool.submit(() -> {
                    for (int second = 0; second < 30_000; second += 15) {
                        assertResult(second == 0 ? List.of() : List.of(60D * growth), rule.push(
                            second, sample("r", (double) second * growth, "svc", "a", "pod", "pod-" + growth),
                            sample("t", 1_000_000 + second, "svc", "a", "pod", "pod-" + growth)));
                    }
                }));
            }
            for (final Future<?> sender : running) {
                sender.get(1, TimeUnit.MINUTES);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aProductBeforeTheFunctionIsTheGrowthOfTheProduct() throws Exception {
        final Rule before = new Rule("(r * t).increase('PT1M')");
        final Rule after = new Rule("r.increase('PT1M') * t.increase('PT1M')");
        for (final Rule rule : List.of(before, after)) {
            rule.push(0, sample("r", 100, "svc", "a"), sample("t", 10, "svc", "a"));
        }
        assertEquals(List.of(272D), before.push(60, sample("r", 106, "svc", "a"), sample("t", 12, "svc", "a")));
        assertEquals(List.of(12D), after.push(60, sample("r", 106, "svc", "a"), sample("t", 12, "svc", "a")));
    }

    @Test
    void countHasAWindowOfItsOwn() throws Exception {
        final Rule rule = new Rule("r.count(['svc', 'pod']).sum(['svc']).increase('PT1M')");
        assertEquals(List.of(), rule.push(0, sample("r", 1, "svc", "a", "pod", "1")));
        assertEquals(List.of(1D), rule.push(
            60, sample("r", 1, "svc", "a", "pod", "1"), sample("r", 1, "svc", "a", "pod", "2")));
    }

    @Test
    void aGroupWithoutAResultDoesNotHideTheOthers() throws Exception {
        final Rule rule = new Rule("r.sum(['svc', 'pod']).increase('PT1M').avg(['svc'])");
        rule.push(0, sample("r", 0, "svc", "a", "pod", "1"));
        assertEquals(List.of(60D), rule.push(
            60, sample("r", 60, "svc", "a", "pod", "1"), sample("r", 5000, "svc", "a", "pod", "2")));
    }

    private static void assertResult(final List<Double> expected, final List<Double> actual) {
        assertEquals(expected.size(), actual.size(), "" + actual);
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i), actual.get(i), 1e-9);
        }
    }

    private static Sample sample(final String name, final double value, final String... labels) {
        return at(name, 0, value, labels);
    }

    private static Sample at(final String name, final int second, final double value, final String... labels) {
        return atMillis(name, second * 1000L, value, labels);
    }

    private static Sample atMillis(final String name, final long millis, final double value, final String... labels) {
        final Map<String, String> map = new HashMap<>();
        for (int i = 0; i < labels.length; i += 2) {
            map.put(labels[i], labels[i + 1]);
        }
        return Sample.builder().name(name).labels(ImmutableMap.copyOf(map)).timestamp(START + millis)
                     .value(value).build();
    }

    private static final class Rule {
        private final MalExpression expression;

        private Rule(final String expression) throws Exception {
            this.expression = new MALClassGenerator().compile("rule", expression);
        }

        /** Runs the rule on a push whose samples have the time of the push. */
        private List<Double> push(final int second, final Sample... samples) {
            return push(Arrays.stream(samples)
                              .map(it -> it.toBuilder().timestamp(START + second * 1000L).build())
                              .toArray(Sample[]::new));
        }

        /** The values that are stored, in ascending order. */
        private List<Double> push(final Sample... samples) {
            final Map<String, SampleFamily> families = new HashMap<>();
            Arrays.stream(samples).collect(Collectors.groupingBy(Sample::getName)).forEach(
                (name, all) -> families.put(name, SampleFamilyBuilder.newBuilder(all.toArray(new Sample[0])).build()));
            final SampleFamily result = expression.run(families);
            if (result == SampleFamily.EMPTY) {
                return Collections.emptyList();
            }
            return Arrays.stream(result.samples).filter(it -> !it.isMissing()).map(Sample::getValue).sorted()
                         .collect(Collectors.toList());
        }
    }
}
