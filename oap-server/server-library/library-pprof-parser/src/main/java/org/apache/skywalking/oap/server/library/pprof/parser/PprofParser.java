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
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import org.apache.skywalking.oap.server.library.pprof.type.FrameTree;
import org.apache.skywalking.oap.server.library.pprof.type.FrameTreeBuilder;

/**
 * Parses pprof protobuf format files and converts them to frame trees.
 */
public class PprofParser {

    public static final String UNKNOWN_SIGNATURE = "unknown";

    public static FrameTree dumpTree(ByteBuffer buf) throws IOException {
        byte[] bytes = new byte[buf.remaining()];
        buf.get(bytes);
        try (InputStream stream = new ByteArrayInputStream(bytes);
             InputStream inputStream = new GZIPInputStream(stream)) {
            ProfileProto.Profile profile = ProfileProto.Profile.parseFrom(inputStream);
            FrameTree tree = new FrameTreeBuilder(profile).build();
            return tree;
        }
    }

    public static FrameTree dumpTree(String filePath) throws IOException {
        File file = new File(filePath);
        if (!file.exists()) {
            throw new IOException("Pprof file not found: " + filePath);
        }
        try (InputStream fileStream = new FileInputStream(file);
             InputStream stream = new GZIPInputStream(fileStream)) {
            ProfileProto.Profile profile = ProfileProto.Profile.parseFrom(stream);
            return new FrameTreeBuilder(profile).build();
        }
    }

    /**
     * Resolve function signature for a given location id. The signature format matches FrameTreeBuilder
     * (functionName:line;... when inlined, joined by ';').
     */
    public static String resolveSignature(long locationId, ProfileProto.Profile profile) {
        return resolveSignature(locationId, profile, null, null);
    }

    public static String resolveSignature(long locationId,
                                          ProfileProto.Profile profile,
                                          Map<Long, ProfileProto.Location> locations,
                                          Map<Long, ProfileProto.Function> functions) {
        if (locationId == 0) {
            return "root";
        }
        if (locationId < 0) {
            return UNKNOWN_SIGNATURE;
        }
        ProfileProto.Location location = locations == null
            ? findLocation(locationId, profile)
            : locations.get(locationId);
        if (location == null) {
            return UNKNOWN_SIGNATURE;
        }
        List<String> stringTable = profile.getStringTableList();
        String signature = location.getLineList().stream().map(line -> {
            ProfileProto.Function function = functions == null
                ? findFunction(line.getFunctionId(), profile)
                : functions.get(line.getFunctionId());
            long functionNameIndex = function == null ? -1 : function.getName();
            String functionName = functionNameIndex >= 0 && functionNameIndex < stringTable.size()
                ? stringTable.get((int) functionNameIndex) : null;
            if (function == null || functionName == null) {
                return UNKNOWN_SIGNATURE + ":" + line.getLine();
            }
            return functionName + ":" + line.getLine();
        }).collect(Collectors.joining(";"));
        return signature.isEmpty() ? UNKNOWN_SIGNATURE : signature;
    }

    public static Map<Long, ProfileProto.Location> buildLocationMap(ProfileProto.Profile profile) {
        Map<Long, ProfileProto.Location> locations = new HashMap<>(profile.getLocationCount());
        for (ProfileProto.Location location : profile.getLocationList()) {
            locations.put(location.getId(), location);
        }
        return locations;
    }

    public static Map<Long, ProfileProto.Function> buildFunctionMap(ProfileProto.Profile profile) {
        Map<Long, ProfileProto.Function> functions = new HashMap<>(profile.getFunctionCount());
        for (ProfileProto.Function function : profile.getFunctionList()) {
            functions.put(function.getId(), function);
        }
        return functions;
    }

    private static ProfileProto.Location findLocation(long locationId, ProfileProto.Profile profile) {
        if (locationId <= 0) {
            return null;
        }
        int count = profile.getLocationCount();
        if (locationId <= count) {
            ProfileProto.Location candidate = profile.getLocation((int) locationId - 1);
            if (candidate.getId() == locationId) {
                return candidate;
            }
        }
        for (int i = 0; i < count; i++) {
            ProfileProto.Location candidate = profile.getLocation(i);
            if (candidate.getId() == locationId) {
                return candidate;
            }
        }
        return null;
    }

    private static ProfileProto.Function findFunction(long functionId, ProfileProto.Profile profile) {
        if (functionId <= 0) {
            return null;
        }
        int count = profile.getFunctionCount();
        if (functionId <= count) {
            ProfileProto.Function candidate = profile.getFunction((int) functionId - 1);
            if (candidate.getId() == functionId) {
                return candidate;
            }
        }
        for (int i = 0; i < count; i++) {
            ProfileProto.Function candidate = profile.getFunction(i);
            if (candidate.getId() == functionId) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * Parses a profile, gzip-compressed or not, without a size limit: for a profile whose size was checked when OAP
     * received it, such as a stored one.
     */
    public static ProfileProto.Profile parseProfile(byte[] payload) throws IOException {
        if (payload == null) {
            throw new IOException("pprof payload is null");
        }
        return parseProfile(new ByteArrayInputStream(payload), Integer.MAX_VALUE);
    }

    /**
     * Parses a profile, gzip-compressed or not.
     *
     * @param maxSize the most bytes the profile may have, both as read and after gzip decompression
     * @throws IOException when the profile is larger than {@code maxSize}, or is not a valid profile
     */
    public static ProfileProto.Profile parseProfile(InputStream payload, int maxSize) throws IOException {
        SizeLimitedInputStream raw = new SizeLimitedInputStream(payload, maxSize);
        PushbackInputStream input = new PushbackInputStream(raw, 2);
        byte[] magic = input.readNBytes(2);
        input.unread(magic);
        if (magic.length == 2 && magic[0] == (byte) 0x1F && magic[1] == (byte) 0x8B) {
            try (InputStream gzip = new GZIPInputStream(input)) {
                ProfileProto.Profile profile = ProfileProto.Profile.parseFrom(new SizeLimitedInputStream(gzip, maxSize));
                // GZIPInputStream ends at bytes that are not a next member, and at a failed read of one, so the rest
                // of the payload still has to pass the limit.
                input.transferTo(OutputStream.nullOutputStream());
                raw.checkLimit();
                return profile;
            }
        }
        return ProfileProto.Profile.parseFrom(input);
    }

    /**
     * Fails a read once more than its limit of bytes has been read or skipped.
     */
    static final class SizeLimitedInputStream extends FilterInputStream {
        private final long maxSize;
        private long consumed;

        SizeLimitedInputStream(InputStream in, long maxSize) {
            super(in);
            this.maxSize = maxSize;
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value != -1) {
                count(1);
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            if (read > 0) {
                count(read);
            }
            return read;
        }

        @Override
        public long skip(long n) throws IOException {
            // InflaterInputStream inflates the bytes it skips, so skip no further than one byte past the limit.
            long skipped = super.skip(Math.min(n, maxSize - consumed + 1));
            count(skipped);
            return skipped;
        }

        /**
         * Fails when more than the limit has been consumed, also after a reader caught the failed read.
         */
        void checkLimit() throws IOException {
            if (consumed > maxSize) {
                throw new IOException("Pprof data exceeds the maximum allowed size of " + maxSize + " bytes");
            }
        }

        private void count(long bytes) throws IOException {
            consumed += bytes;
            checkLimit();
        }
    }
}
