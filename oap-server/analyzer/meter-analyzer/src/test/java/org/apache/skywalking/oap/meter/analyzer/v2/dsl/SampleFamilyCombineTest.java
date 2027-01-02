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
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class SampleFamilyCombineTest {

    @Test
    void combinesMatchingLabelsAndDropsUnmatched() {
        final SampleFamily left = SampleFamilyBuilder.newBuilder(
            Sample.builder().name("lhs").labels(ImmutableMap.of("service", "a", "code", "200")).value(10.0).build(),
            Sample.builder().name("lhs").labels(ImmutableMap.of("service", "b", "code", "200")).value(20.0).build(),
            Sample.builder().name("lhs").labels(ImmutableMap.of("service", "only-left")).value(30.0).build()
        ).build();
        final SampleFamily right = SampleFamilyBuilder.newBuilder(
            Sample.builder().name("rhs").labels(ImmutableMap.of("service", "b", "code", "200")).value(4.0).build(),
            Sample.builder().name("rhs").labels(ImmutableMap.of("service", "only-right")).value(5.0).build(),
            Sample.builder().name("rhs").labels(ImmutableMap.of("service", "a", "code", "200")).value(2.0).build()
        ).build();

        final SampleFamily sum = left.plus(right);
        assertEquals(2, sum.samples.length);
        assertEquals("a", sum.samples[0].getLabels().get("service"));
        assertEquals(12.0, sum.samples[0].getValue());
        assertEquals("b", sum.samples[1].getLabels().get("service"));
        assertEquals(24.0, sum.samples[1].getValue());

        final SampleFamily quotient = left.div(right);
        assertEquals(2, quotient.samples.length);
        assertEquals(5.0, quotient.samples[0].getValue());
        assertEquals(5.0, quotient.samples[1].getValue());
    }

    @Test
    void keepsFirstMatchingSampleWhenRightHasDuplicateLabels() {
        final ImmutableMap<String, String> labels = ImmutableMap.of("service", "dup");
        final SampleFamily left = SampleFamilyBuilder.newBuilder(
            Sample.builder().name("lhs").labels(labels).value(10.0).build()
        ).build();
        final SampleFamily right = SampleFamilyBuilder.newBuilder(
            Sample.builder().name("rhs").labels(labels).value(3.0).build(),
            Sample.builder().name("rhs").labels(labels).value(99.0).build()
        ).build();

        final SampleFamily sum = left.plus(right);
        assertEquals(1, sum.samples.length);
        assertEquals(13.0, sum.samples[0].getValue());
    }

    @Test
    void returnsEmptyWhenNoLabelsMatch() {
        final SampleFamily left = SampleFamilyBuilder.newBuilder(
            Sample.builder().name("lhs").labels(ImmutableMap.of("service", "a")).value(1.0).build()
        ).build();
        final SampleFamily right = SampleFamilyBuilder.newBuilder(
            Sample.builder().name("rhs").labels(ImmutableMap.of("service", "b")).value(2.0).build()
        ).build();

        assertSame(SampleFamily.EMPTY, left.plus(right));
        assertSame(SampleFamily.EMPTY, left.multiply(right));
        assertSame(SampleFamily.EMPTY, SampleFamily.EMPTY.multiply(right));
        assertSame(right, SampleFamily.EMPTY.plus(right));
    }

    @Test
    void combinesIndexedPathAboveThresholdPreservingOrderAndFirstMatch() {
        final int count = 16;
        final Sample[] leftSamples = new Sample[count + 1];
        final Sample[] rightSamples = new Sample[count + 2];
        for (int i = 0; i < count; i++) {
            final ImmutableMap<String, String> labels = ImmutableMap.of("service", "svc-" + i);
            leftSamples[i] = Sample.builder().name("lhs").labels(labels).value(i * 10.0).build();
            rightSamples[count - 1 - i] = Sample.builder().name("rhs").labels(labels).value(i + 1.0).build();
        }
        leftSamples[count] = Sample.builder()
            .name("lhs").labels(ImmutableMap.of("service", "unmatched-left")).value(5.0).build();
        // Duplicate of svc-0 appended later on right-hand side must be ignored (first match wins)
        rightSamples[count] = Sample.builder()
            .name("rhs").labels(ImmutableMap.of("service", "svc-0")).value(999.0).build();
        rightSamples[count + 1] = Sample.builder()
            .name("rhs").labels(ImmutableMap.of("service", "unmatched-right")).value(7.0).build();

        final SampleFamily sum = SampleFamilyBuilder.newBuilder(leftSamples).build()
            .plus(SampleFamilyBuilder.newBuilder(rightSamples).build());

        assertEquals(count, sum.samples.length);
        for (int i = 0; i < count; i++) {
            assertEquals("svc-" + i, sum.samples[i].getLabels().get("service"));
            assertEquals(i * 10.0 + (i + 1.0), sum.samples[i].getValue());
        }
    }
}
