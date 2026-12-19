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

package org.apache.skywalking.oap.server.receiver.zabbix.provider.protocol;

import com.google.common.base.Charsets;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ZabbixProtocolDecoderTest {

    @Test
    void decodesValidFrame() throws Exception {
        ZabbixProtocolDecoder decoder = new ZabbixProtocolDecoder();
        String payload = "{\"request\":\"active checks\"}";
        ByteBuf buffer = frame(payload.getBytes(Charsets.UTF_8).length, payload);
        assertEquals(payload, decoder.decodeToPayload(null, buffer));
    }

    @Test
    void waitsForFragmentedFrameWithinLimit() throws Exception {
        ZabbixProtocolDecoder decoder = new ZabbixProtocolDecoder(1024);
        ByteBuf buffer = frame(200, "x").slice(0, 50);
        assertNull(decoder.decodeToPayload(null, buffer));
        assertEquals(0, buffer.readerIndex());
    }

    @Test
    void rejectsOverflowingDeclaredLength() {
        ZabbixProtocolDecoder decoder = new ZabbixProtocolDecoder();
        assertThrows(ZabbixErrorProtocolException.class,
                     () -> decoder.decodeToPayload(null, frameHeader(0x7FFFFFFF)));
        assertThrows(ZabbixErrorProtocolException.class,
                     () -> decoder.decodeToPayload(null, frameHeader(Integer.MIN_VALUE)));
    }

    @Test
    void rejectsFrameOversizedForCustomLimitBeforeWaiting() {
        ZabbixProtocolDecoder decoder = new ZabbixProtocolDecoder(1024);
        assertThrows(ZabbixErrorProtocolException.class,
                     () -> decoder.decodeToPayload(null, frameHeader(1025)));
        assertThrows(IllegalArgumentException.class, () -> new ZabbixProtocolDecoder(0));
    }

    private static ByteBuf frame(int declaredLength, String payload) {
        ByteBuf buffer = frameHeader(declaredLength);
        buffer.writeBytes(payload.getBytes(Charsets.UTF_8));
        return buffer;
    }

    private static ByteBuf frameHeader(int declaredLength) {
        ByteBuf buffer = Unpooled.buffer();
        buffer.writeBytes(new byte[] {'Z', 'B', 'X', 'D'});
        buffer.writeByte(1);
        buffer.writeIntLE(declaredLength);
        buffer.writeInt(0);
        return buffer;
    }
}
