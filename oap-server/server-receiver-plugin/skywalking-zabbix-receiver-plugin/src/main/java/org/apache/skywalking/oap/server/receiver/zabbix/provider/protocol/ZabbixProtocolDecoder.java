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
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;
import lombok.extern.slf4j.Slf4j;
import org.apache.skywalking.oap.server.receiver.zabbix.provider.protocol.bean.ZabbixRequest;
import org.apache.skywalking.oap.server.receiver.zabbix.provider.protocol.bean.ZabbixRequestJsonDeserializer;

import java.util.List;

@Slf4j
public class ZabbixProtocolDecoder extends ByteToMessageDecoder {
    private static final int HEADER_LEN = 9;
    private static final byte[] PROTOCOL = new byte[] {'Z', 'B', 'X', 'D'};
    public static final int DEFAULT_MAX_FRAME_LENGTH = 4 * 1024 * 1024;

    private final int maxFrameLength;
    private final Gson requestParser = new GsonBuilder()
        .registerTypeAdapter(ZabbixRequest.class, new ZabbixRequestJsonDeserializer()).create();

    public ZabbixProtocolDecoder() {
        this(DEFAULT_MAX_FRAME_LENGTH);
    }

    public ZabbixProtocolDecoder(int maxFrameLength) {
        if (maxFrameLength <= 0) {
            throw new IllegalArgumentException("maxFrameLength must be greater than 0");
        }
        this.maxFrameLength = maxFrameLength;
    }

    @Override
    protected void decode(ChannelHandlerContext channelHandlerContext, ByteBuf byteBuf, List<Object> list) throws Exception {
        try {
            // Decode header and get payload
            String payload = decodeToPayload(channelHandlerContext, byteBuf);
            if (payload == null) {
                return;
            }

            // Parse content and add to list
            ZabbixRequest request = requestParser.fromJson(payload, ZabbixRequest.class);
            list.add(request);
        } catch (Exception e) {
            errorProtocol(channelHandlerContext, byteBuf, "Parsing zabbix request data error", e);
        }
    }

    /**
     * Decode protocol to payload string
     */
    public String decodeToPayload(ChannelHandlerContext channelHandlerContext, ByteBuf byteBuf) throws InterruptedException, ZabbixErrorProtocolException {
        int readable = byteBuf.readableBytes();
        int baseIndex = byteBuf.readerIndex();
        if (readable < HEADER_LEN) {
            byteBuf.readerIndex(baseIndex);
            return null;
        }

        // Read header
        ByteBuf headerBuf = byteBuf.readSlice(HEADER_LEN);
        if (headerBuf.getByte(0) != PROTOCOL[0] || headerBuf.getByte(1) != PROTOCOL[1]
            || headerBuf.getByte(2) != PROTOCOL[2] || headerBuf.getByte(3) != PROTOCOL[3]) {
            throw new ZabbixErrorProtocolException("header is not right");
        }

        // Only support communications protocol
        if (headerBuf.getByte(4) != 1) {
            throw new ZabbixErrorProtocolException("header flags only support communications protocol");
        }

        // Check payload
        long dataLength = (headerBuf.getByte(5) & 0xFFL)
            | ((headerBuf.getByte(6) & 0xFFL) << 8)
            | ((headerBuf.getByte(7) & 0xFFL) << 16)
            | ((headerBuf.getByte(8) & 0xFFL) << 24);
        if (dataLength > maxFrameLength) {
            throw new ZabbixErrorProtocolException(
                "content length " + dataLength + " exceeds max frame length " + maxFrameLength);
        }
        if (dataLength <= 0) {
            throw new ZabbixErrorProtocolException("content could not be empty");
        }
        long totalLength = HEADER_LEN + dataLength + 4L;
        // If not receive all data, reset buffer and re-decode after content receive finish
        if (readable < totalLength) {
            byteBuf.readerIndex(baseIndex);
            return null;
        }

        // Skip protocol extensions
        byteBuf.skipBytes(4);

        // Reading content
        ByteBuf payload = byteBuf.readSlice((int) dataLength);

        return payload.toString(Charsets.UTF_8);
    }

    /**
     * Close connection if protocol error
     */
    protected void errorProtocol(ChannelHandlerContext context, ByteBuf byteBuf, String reason, Throwable ex) throws InterruptedException {
        log.warn("Receive message is not Zabbix protocol, reason: {}", reason, ex);
        // Skip all content
        byteBuf.skipBytes(byteBuf.readableBytes());
        // Close connection
        context.close();
    }

}
