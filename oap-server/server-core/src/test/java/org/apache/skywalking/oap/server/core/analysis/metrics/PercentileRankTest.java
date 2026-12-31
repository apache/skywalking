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

package org.apache.skywalking.oap.server.core.analysis.metrics;

import java.math.BigInteger;
import java.util.Random;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class PercentileRankTest {
    private static final BigInteger HUNDRED = BigInteger.valueOf(100);

    @Test
    public void testRoundsHalfUp() {
        assertEquals(0, PercentileRank.of(0, 99));
        assertEquals(1, PercentileRank.of(1, 50));
        assertEquals(49, PercentileRank.of(49, 99));
        assertEquals(50, PercentileRank.of(50, 99));
        assertEquals(50, PercentileRank.of(51, 99));
        assertEquals(100, PercentileRank.of(100, 100));
    }

    @Test
    public void testRanksAroundIntegerMaxValue() {
        assertEquals(Integer.MAX_VALUE - 1L, PercentileRank.of(2_169_175_400L, 99));
        assertEquals(Integer.MAX_VALUE, PercentileRank.of(2_169_175_401L, 99));
        assertEquals(Integer.MAX_VALUE + 1L, PercentileRank.of(2_169_175_402L, 99));
        assertEquals(2_280_960_000L, PercentileRank.of(2_304_000_000L, 99));
    }

    @Test
    public void testMatchesExactArithmetic() {
        final Random random = new Random(14572);
        for (int percentile = 0; percentile <= 100; percentile++) {
            for (long i = 0; i < 200; i++) {
                assertExact(i, percentile);
                assertExact(Long.MAX_VALUE - i, percentile);
                // Around the total from which total * percentile exceeds Long.MAX_VALUE.
                assertExact(Long.MAX_VALUE / Math.max(percentile, 2) - 100 + i, percentile);
                assertExact(random.nextLong() >>> (1 + random.nextInt(63)), percentile);
            }
        }
    }

    private static void assertExact(final long total, final int percentile) {
        final BigInteger[] quotientAndRemainder =
            BigInteger.valueOf(total).multiply(BigInteger.valueOf(percentile)).divideAndRemainder(HUNDRED);
        final long roundUp = quotientAndRemainder[1].intValue() >= 50 ? 1 : 0;
        assertEquals(
            quotientAndRemainder[0].longValueExact() + roundUp, PercentileRank.of(total, percentile),
            () -> percentile + "% of " + total
        );
    }
}
