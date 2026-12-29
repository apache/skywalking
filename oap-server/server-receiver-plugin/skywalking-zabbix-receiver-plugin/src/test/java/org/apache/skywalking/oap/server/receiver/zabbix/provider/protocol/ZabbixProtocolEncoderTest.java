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

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.apache.skywalking.oap.server.receiver.zabbix.provider.protocol.bean.ZabbixProtocolType;
import org.apache.skywalking.oap.server.receiver.zabbix.provider.protocol.bean.ZabbixResponse;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZabbixProtocolEncoderTest {
    @Test
    void declaresUtf8ByteLengthAndTransfersBufferOwnership() {
        final ZabbixResponse response = new ZabbixResponse();
        response.setType(ZabbixProtocolType.AGENT_DATA);
        response.setAgentData(ZabbixResponse.AgentData.builder().info("\u5904\u7406-ok").build());
        final EmbeddedChannel channel = new EmbeddedChannel(new ZabbixProtocolEncoder());
        try {
            channel.writeOutbound(response);
            final ByteBuf out = channel.readOutbound();
            assertNotNull(out);
            final byte[] bytes = new byte[out.readableBytes()];
            out.getBytes(out.readerIndex(), bytes);
            final int declaredLength = (bytes[5] & 0xFF) | ((bytes[6] & 0xFF) << 8)
                | ((bytes[7] & 0xFF) << 16) | ((bytes[8] & 0xFF) << 24);
            final byte[] payload = Arrays.copyOfRange(bytes, 13, bytes.length);
            final String payloadText = new String(payload, StandardCharsets.UTF_8);
            assertEquals(payload.length, declaredLength);
            assertTrue(payloadText.contains("\u5904\u7406-ok"), payloadText);
            assertEquals(1, out.refCnt());
            out.release();
            assertEquals(0, out.refCnt());
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
