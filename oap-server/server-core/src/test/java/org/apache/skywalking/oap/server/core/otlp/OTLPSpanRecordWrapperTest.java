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
 */

package org.apache.skywalking.oap.server.core.otlp;

import org.apache.skywalking.oap.server.core.storage.query.proto.Source;
import org.apache.skywalking.oap.server.core.storage.query.proto.SpanWrapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OTLPSpanRecordWrapperTest {

    @Test
    void theWrapperCarriesTheServiceTheSpanIsStoredUnder() {
        final OTLPSpanRecord record = new OTLPSpanRecord();
        record.setDataBinary(new byte[] {1, 2, 3});
        record.setServiceName("shop::cart");

        final SpanWrapper wrapper = record.getSpanWrapper();

        assertEquals(Source.OTLP, wrapper.getSource());
        assertEquals("shop::cart", wrapper.getService());
        assertArrayEquals(new byte[] {1, 2, 3}, wrapper.getSpan().toByteArray());
    }

    @Test
    void aRecordWithoutAServiceLeavesItEmpty() {
        final OTLPSpanRecord record = new OTLPSpanRecord();
        record.setDataBinary(new byte[0]);

        assertEquals("", record.getSpanWrapper().getService());
    }

    @Test
    void theCompactWrapperCarriesTheCopy() {
        final OTLPSpanRecord record = new OTLPSpanRecord();
        record.setSpanCompact(new byte[] {4, 5});
        record.setDataBinary(new byte[] {1, 2, 3});

        assertArrayEquals(new byte[] {4, 5}, record.getCompactSpanWrapper().getSpan().toByteArray());
        assertTrue(record.getCompactSpanWrapper().getCompact());
    }

    /**
     * A span stored before span_compact existed: the whole span the DAO read stands in for the copy.
     */
    @Test
    void theCompactWrapperFallsBackToTheWholeSpan() {
        final OTLPSpanRecord record = new OTLPSpanRecord();
        record.setSpanCompact(new byte[0]);
        record.setDataBinary(new byte[] {1, 2, 3});

        assertArrayEquals(new byte[] {1, 2, 3}, record.getCompactSpanWrapper().getSpan().toByteArray());
        assertFalse(record.getCompactSpanWrapper().getCompact());
    }

    @Test
    void theCompactWrapperIsEmptyWithNeitherSpan() {
        assertEquals(0, new OTLPSpanRecord().getCompactSpanWrapper().getSpan().size());
    }
}
