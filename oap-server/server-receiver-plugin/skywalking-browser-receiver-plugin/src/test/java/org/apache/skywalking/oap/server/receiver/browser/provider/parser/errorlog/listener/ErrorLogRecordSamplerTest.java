/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.skywalking.oap.server.receiver.browser.provider.parser.errorlog.listener;

import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

public class ErrorLogRecordSamplerTest {
    /**
     * These hash codes have every remainder of 10000 twice, once from the negative and once from the other ones.
     */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 1000, 5000, 9999, 10000})
    public void samplesTheConfiguredShareOfAllHashCodes(final int sampleRate) {
        final ErrorLogRecordSampler sampler = new ErrorLogRecordSampler(sampleRate);

        assertEquals(sampleRate, IntStream.range(-10000, 0).filter(sampler::shouldSample).count());
        assertEquals(sampleRate, IntStream.range(0, 10000).filter(sampler::shouldSample).count());
    }

    /**
     * {@link Math#abs(int)} returns this one unchanged, so it stays negative.
     */
    @Test
    public void samplesNothingAtTheLowestHashCodeWithRateZero() {
        assertFalse(new ErrorLogRecordSampler(0).shouldSample(Integer.MIN_VALUE));
    }
}
