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

package org.apache.skywalking.oap.server.library.pprof.parser;

import com.google.perftools.profiles.ProfileProto;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.nio.ByteBuffer;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import org.apache.skywalking.oap.server.library.pprof.type.FrameTree;
import org.apache.skywalking.oap.server.library.pprof.type.FrameTreeBuilder;

/**
 * Parses pprof protobuf format files and converts them to frame trees.
 */
public class PprofParser {

    public static final int DEFAULT_MAX_PROFILE_SIZE = 30 * 1024 * 1024;

    public static FrameTree dumpTree(ByteBuffer buf) throws IOException {
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        InputStream stream = new ByteArrayInputStream(bytes);
        InputStream inputStream = new GZIPInputStream(stream);
        ProfileProto.Profile profile = ProfileProto.Profile.parseFrom(inputStream);
        FrameTree tree = new FrameTreeBuilder(profile).build();
        return tree;
    }

    public static FrameTree dumpTree(String filePath) throws IOException {
        File file = new File(filePath);
        if (!file.exists()) {
            throw new IOException("Pprof file not found: " + filePath);
        }
        InputStream fileStream = new FileInputStream(file);
        InputStream stream = new GZIPInputStream(fileStream);
        ProfileProto.Profile profile = ProfileProto.Profile.parseFrom(stream);
        FrameTree tree = new FrameTreeBuilder(profile).build();
        return tree;
    }

    /**
     * Resolve function signature for a given location id. The signature format matches FrameTreeBuilder
     * (functionName:line;... when inlined, joined by ';').
     */
    public static String resolveSignature(long locationId, ProfileProto.Profile profile) {
        if (locationId == 0) {
            return "root";
        }
        ProfileProto.Location location = profile.getLocation((int) locationId - 1);
        return location.getLineList().stream().map(line -> {
            ProfileProto.Function function = profile.getFunction((int) line.getFunctionId() - 1);
            String functionName = profile.getStringTable((int) function.getName());
            return functionName + ":" + line.getLine();
        }).collect(Collectors.joining(";"));
    }

    public static ProfileProto.Profile parseProfile(byte[] payload) throws IOException {
        return parseProfile(payload, DEFAULT_MAX_PROFILE_SIZE);
    }

    public static ProfileProto.Profile parseProfile(byte[] payload, int maxSize) throws IOException {
        if (payload == null) {
            throw new IOException("pprof payload is null");
        }
        if (maxSize <= 0) {
            throw new IOException("Invalid pprof size limit: " + maxSize);
        }
        if (payload.length > maxSize) {
            throw new IOException("Pprof payload exceeds the maximum allowed size of " + maxSize + " bytes");
        }
        return parseProfile(new ByteArrayInputStream(payload), maxSize);
    }

    public static ProfileProto.Profile parseProfile(InputStream payload, int maxSize) throws IOException {
        if (payload == null) {
            throw new IOException("pprof payload is null");
        }
        if (maxSize <= 0) {
            throw new IOException("Invalid pprof size limit: " + maxSize);
        }
        InputStream boundedPayload = new BoundedInputStream(payload, maxSize);
        PushbackInputStream pushback = new PushbackInputStream(boundedPayload, 2);
        byte[] header = new byte[2];
        int headerLength = 0;
        while (headerLength < header.length) {
            int read = pushback.read(header, headerLength, header.length - headerLength);
            if (read < 0) {
                break;
            }
            headerLength += read;
        }
        if (headerLength > 0) {
            pushback.unread(header, 0, headerLength);
        }
        if (headerLength == 2 && header[0] == (byte) 0x1F && header[1] == (byte) 0x8B) {
            try (InputStream gzip = new GZIPInputStream(pushback);
                 InputStream boundedDecompressed = new BoundedInputStream(gzip, maxSize)) {
                return ProfileProto.Profile.parseFrom(boundedDecompressed);
            }
        }
        return ProfileProto.Profile.parseFrom(pushback);
    }

    private static final class BoundedInputStream extends FilterInputStream {
        private final long maxBytes;
        private long readBytes;

        private BoundedInputStream(InputStream in, long maxBytes) {
            super(in);
            this.maxBytes = maxBytes;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value != -1) {
                increment(1);
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            int read = super.read(buffer, offset, length);
            if (read > 0) {
                increment(read);
            }
            return read;
        }

        private void increment(int count) throws IOException {
            readBytes += count;
            if (readBytes > maxBytes) {
                throw new IOException("Pprof data exceeds the maximum allowed size of " + maxBytes + " bytes");
            }
        }
    }
}
