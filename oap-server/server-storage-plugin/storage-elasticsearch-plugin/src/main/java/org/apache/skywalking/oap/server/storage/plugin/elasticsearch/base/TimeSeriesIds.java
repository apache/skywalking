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

package org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base;

import com.google.common.hash.Hashing;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Computes the {@code _id} Elasticsearch generates for a document of a time series index whose dimensions are
 * single-valued keyword fields, all of them in {@code index.routing_path}. Elasticsearch documents neither the format
 * nor its stability.
 */
public final class TimeSeriesIds {
    /**
     * How the {@code _id} bytes are laid out, which depends on the Elasticsearch release the index comes from.
     */
    public enum Layout {
        /**
         * LE32(routing hash) + LE64(murmur3_128(_tsid).h1) + BE64(@timestamp): 8.13 to 9.3, and later versions with
         * index.mapping.synthetic_id set to false.
         */
        TSID_HASH,
        /**
         * _tsid + BE64(Long.MAX_VALUE - @timestamp) + BE32(routing hash): synthetic IDs, the default of time series
         * indices created by 9.4 and later.
         */
        SYNTHETIC,
        /**
         * The bytes of TSID_HASH, hashing a {@code _tsid} of the dimension names and values themselves: 8.5 to 8.12.
         */
        PLAIN_TSID_HASH
    }

    /**
     * The {@code _id}s of one series in one layout. The bytes that don't depend on the {@code @timestamp} come from
     * one {@code _id} {@link TimeSeriesIds} computes; a point only writes its timestamp over them.
     */
    static final class SeriesIds {
        /**
         * Where layouts TSID_HASH and PLAIN_TSID_HASH have the {@code @timestamp}, after the routing hash and the
         * {@code _tsid} hash.
         */
        private static final int TSID_HASH_TIMESTAMP_OFFSET = 12;
        /**
         * How far from the end layout SYNTHETIC has the reversed {@code @timestamp}, followed by the routing hash.
         */
        private static final int SYNTHETIC_TIMESTAMP_FROM_END = 12;

        private final Layout layout;
        private final byte[] template;

        /**
         * @param id an {@code _id} of the series in the layout, of any {@code @timestamp}
         */
        SeriesIds(final Layout layout, final String id) {
            this.layout = layout;
            this.template = Base64.getUrlDecoder().decode(id);
        }

        static SeriesIds of(final Layout layout, final Map<String, String> dimensions) {
            return new SeriesIds(layout, TimeSeriesIds.id(layout, dimensions, 0L));
        }

        /**
         * @return the same {@code _id} as {@link TimeSeriesIds#id} of the series and the timestamp
         */
        String id(final long timestamp) {
            final byte[] raw = template.clone();
            if (layout != Layout.SYNTHETIC) {
                ByteBuffer.wrap(raw).putLong(TSID_HASH_TIMESTAMP_OFFSET, timestamp);
            } else {
                ByteBuffer.wrap(raw).putLong(raw.length - SYNTHETIC_TIMESTAMP_FROM_END, Long.MAX_VALUE - timestamp);
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        }
    }

    private TimeSeriesIds() {
    }

    /**
     * @param dimensions the dimension values of the document, all of them in the routing path
     * @param timestamp  the {@code @timestamp} of the document in milliseconds
     * @return the {@code _id} of the document
     */
    public static String id(final Layout layout, final Map<String, String> dimensions, final long timestamp) {
        int routingHash = 0;
        for (final byte[][] field : sortedFields(dimensions)) {
            routingHash = 31 * routingHash + (murmur32(field[0]) ^ murmur32(field[1]));
        }
        return id(layout, dimensions, timestamp, routingHash);
    }

    static String id(final Layout layout, final Map<String, String> dimensions, final long timestamp,
                     final int routingHash) {
        final byte[] tsid = layout == Layout.PLAIN_TSID_HASH ? plainTsid(dimensions) : tsid(dimensions);
        final byte[] raw;
        if (layout != Layout.SYNTHETIC) {
            raw = ByteBuffer.allocate(20)
                            .order(ByteOrder.LITTLE_ENDIAN).putInt(routingHash)
                            .put(murmur128(tsid), 0, 8)
                            .order(ByteOrder.BIG_ENDIAN).putLong(timestamp)
                            .array();
        } else {
            raw = ByteBuffer.allocate(tsid.length + 12)
                            .put(tsid)
                            .putLong(Long.MAX_VALUE - timestamp)
                            .putInt(routingHash)
                            .array();
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    /**
     * VInt(count) + VInt(length) + UTF-8 name + encoded value of each dimension, as {@code TimeSeriesIdBuilder#build}
     * of Elasticsearch 8.12 serializes them.
     */
    private static byte[] plainTsid(final Map<String, String> dimensions) {
        final ByteArrayOutputStream tsid = new ByteArrayOutputStream();
        writeVInt(tsid, dimensions.size());
        for (final byte[][] field : sortedFields(dimensions)) {
            writeVInt(tsid, field[0].length);
            tsid.writeBytes(field[0]);
            tsid.writeBytes(encodeValue(field[1]));
        }
        return tsid.toByteArray();
    }

    static byte[] tsid(final Map<String, String> dimensions) {
        final List<byte[][]> fields = sortedFields(dimensions);
        final int hashedFields = Math.min(512, fields.size());
        final ByteArrayOutputStream tsid = new ByteArrayOutputStream();
        writeVInt(tsid, 32 + 4 * hashedFields);
        final ByteArrayOutputStream names = new ByteArrayOutputStream();
        fields.forEach(field -> names.writeBytes(field[2]));
        tsid.writeBytes(murmur128(names.toByteArray()));
        final ByteArrayOutputStream values = new ByteArrayOutputStream();
        for (int i = 0; i < fields.size(); i++) {
            final byte[] encoded = encodeValue(fields.get(i)[1]);
            if (i < hashedFields) {
                tsid.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(murmur32(encoded)).array());
            }
            values.writeBytes(Arrays.copyOf(encoded, valueArrayLength(encoded.length)));
        }
        tsid.writeBytes(murmur128(values.toByteArray()));
        return tsid.toByteArray();
    }

    /**
     * @return UTF-8 name, UTF-8 value and name array of each dimension, sorted by the unsigned bytes of the name
     */
    private static List<byte[][]> sortedFields(final Map<String, String> dimensions) {
        final List<byte[][]> fields = new ArrayList<>(dimensions.size());
        dimensions.forEach((name, value) -> fields.add(new byte[][] {
            name.getBytes(StandardCharsets.UTF_8), value.getBytes(StandardCharsets.UTF_8), nameArray(name)
        }));
        fields.sort((f1, f2) -> Arrays.compareUnsigned(f1[0], f2[0]));
        return fields;
    }

    private static int murmur32(final byte[] bytes) {
        return Hashing.murmur3_32_fixed().hashBytes(bytes).asInt();
    }

    /**
     * @return h1 and h2 of MurmurHash3 x64_128, each little endian
     */
    private static byte[] murmur128(final byte[] bytes) {
        return Hashing.murmur3_128().hashBytes(bytes).asBytes();
    }

    /**
     * Elasticsearch hashes the whole array of {@code new BytesRef(name)}: 3 bytes per UTF-16 char, zero padded.
     */
    private static byte[] nameArray(final String name) {
        return Arrays.copyOf(name.getBytes(StandardCharsets.UTF_8), 3 * name.length());
    }

    /**
     * 's' + VInt(length) + UTF-8, as {@code RoutingPathFields#addString} encodes a keyword value.
     */
    private static byte[] encodeValue(final byte[] utf8) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream(utf8.length + 6);
        out.write('s');
        writeVInt(out, utf8.length);
        out.writeBytes(utf8);
        return out.toByteArray();
    }

    /**
     * Elasticsearch hashes the whole backing array of the {@code BytesStreamOutput} holding the encoded value:
     * 8 bytes after its first write, grown to {@code ArrayUtil.oversize(length, 1)} when the value doesn't fit. That
     * holds for a value far shorter than the 16 KiB page of the stream, as {@link IndexController#limitDocIdLength}
     * keeps a series ID within 512 bytes.
     */
    private static int valueArrayLength(final int length) {
        if (length <= 8) {
            return 8;
        }
        return (length + Math.max(length >> 3, 3) + 7) & 0x7ffffff8;
    }

    private static void writeVInt(final ByteArrayOutputStream out, final int value) {
        int remaining = value;
        while ((remaining & ~0x7F) != 0) {
            out.write((remaining & 0x7F) | 0x80);
            remaining >>>= 7;
        }
        out.write(remaining);
    }
}
