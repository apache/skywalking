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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;
import org.apache.skywalking.oap.server.library.pprof.type.FrameTree;
import org.apache.skywalking.oap.server.library.pprof.type.FrameTreeBuilder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class PprofParserTest {

    @Test
    public void parseValidPlainAndGzipProfile() throws IOException {
        ProfileProto.Profile profile = ProfileProto.Profile.newBuilder()
                                                           .addStringTable("")
                                                           .build();
        byte[] plain = profile.toByteArray();
        byte[] gzipped = gzip(plain);

        assertEquals(profile, PprofParser.parseProfile(plain));
        assertEquals(profile, PprofParser.parseProfile(gzipped));
        assertEquals(profile, PprofParser.parseProfile(new ByteArrayInputStream(plain), 1024));
        assertEquals(profile, PprofParser.parseProfile(new ByteArrayInputStream(plain), plain.length));
        assertEquals(profile, PprofParser.parseProfile(new ByteArrayInputStream(gzipped), 1024));
    }

    @Test
    public void rejectPayloadLargerThanLimit() {
        IOException exception = assertThrows(
            IOException.class, () -> PprofParser.parseProfile(new ByteArrayInputStream(new byte[16]), 10));
        assertTrue(exception.getMessage().contains("exceeds"));
    }

    @Test
    public void rejectGzipExpansionLargerThanLimit() throws IOException {
        byte[] gzipped = gzip(new byte[4096]);
        assertTrue(gzipped.length < 128);

        IOException exception = assertThrows(
            IOException.class, () -> PprofParser.parseProfile(new ByteArrayInputStream(gzipped), 128));
        assertTrue(exception.getMessage().contains("exceeds"));
    }

    @Test
    public void limitTheDecompressedSizeOfAGzipProfile() throws IOException {
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < 1000; i++) {
            name.append('a');
        }
        ProfileProto.Profile profile = ProfileProto.Profile.newBuilder().addStringTable(name.toString()).build();
        byte[] plain = profile.toByteArray();
        byte[] gzipped = gzip(plain);
        assertTrue(gzipped.length < plain.length);

        assertEquals(profile, PprofParser.parseProfile(new ByteArrayInputStream(gzipped), plain.length));
        assertThrows(IOException.class, () -> PprofParser.parseProfile(new ByteArrayInputStream(gzipped), plain.length - 1));
    }

    @Test
    public void rejectRawBytesPastTheLimitAfterAGzipMember() throws IOException {
        byte[] member = gzip(ProfileProto.Profile.newBuilder().addStringTable("").build().toByteArray());
        byte[] twoMembers = new byte[member.length * 2];
        System.arraycopy(member, 0, twoMembers, 0, member.length);
        System.arraycopy(member, 0, twoMembers, member.length, member.length);
        // Hands out the first member alone and reports more bytes available, so GZIPInputStream reads on into the
        // second member's header, where the limit fails and GZIPInputStream takes the failure for the end.
        InputStream source = new ByteArrayInputStream(twoMembers) {
            @Override
            public synchronized int read(byte[] buffer, int offset, int length) {
                return super.read(buffer, offset, pos < member.length ? Math.min(length, member.length - pos) : length);
            }
        };

        assertThrows(IOException.class, () -> PprofParser.parseProfile(source, member.length));
    }

    @Test
    public void rejectBytesPastTheLimitAfterTheGzipStream() throws IOException {
        byte[] member = gzip(ProfileProto.Profile.newBuilder().addStringTable("").build().toByteArray());
        byte[] padded = new byte[member.length + 2048];
        System.arraycopy(member, 0, padded, 0, member.length);

        assertThrows(IOException.class, () -> PprofParser.parseProfile(new ByteArrayInputStream(padded), 1024));
    }

    @Test
    public void skipNoFurtherThanOneBytePastTheLimit() {
        AtomicLong requested = new AtomicLong();
        InputStream source = new InputStream() {
            @Override
            public int read() {
                return 0;
            }

            @Override
            public long skip(long n) {
                requested.set(n);
                return n;
            }
        };
        InputStream limited = new PprofParser.SizeLimitedInputStream(source, 10);

        assertThrows(IOException.class, () -> limited.skip(1_000_000));
        assertEquals(11, requested.get());
    }

    @Test
    public void resolveSignatureUsesStandardOrderFastPath() {
        ProfileProto.Profile profile = ProfileProto.Profile.newBuilder()
            .addStringTable("")
            .addStringTable("main")
            .addFunction(ProfileProto.Function.newBuilder().setId(1).setName(1))
            .addLocation(ProfileProto.Location.newBuilder()
                                              .setId(1)
                                              .addLine(ProfileProto.Line.newBuilder()
                                                                       .setFunctionId(1)
                                                                       .setLine(7)))
            .build();

        assertEquals("main:7", PprofParser.resolveSignature(1, profile));
        assertEquals("root", PprofParser.resolveSignature(0, profile));
    }

    @Test
    public void resolveSignatureUsesNonContiguousLocationAndFunctionIds() {
        ProfileProto.Profile profile = ProfileProto.Profile.newBuilder()
            .addStringTable("")
            .addStringTable("main")
            .addFunction(ProfileProto.Function.newBuilder().setId(10).setName(1))
            .addLocation(ProfileProto.Location.newBuilder()
                                              .setId(5)
                                              .addLine(ProfileProto.Line.newBuilder()
                                                                       .setFunctionId(10)
                                                                       .setLine(7)))
            .build();

        assertEquals("main:7", PprofParser.resolveSignature(5, profile));
        assertEquals(PprofParser.UNKNOWN_SIGNATURE, PprofParser.resolveSignature(6, profile));
    }

    @Test
    public void resolveSignatureHandlesInvalidFunctionAndStringIndexes() {
        ProfileProto.Profile profile = ProfileProto.Profile.newBuilder()
            .addStringTable("")
            .addFunction(ProfileProto.Function.newBuilder().setId(10).setName(99))
            .addFunction(ProfileProto.Function.newBuilder().setId(12).setName(Long.MAX_VALUE))
            .addLocation(ProfileProto.Location.newBuilder()
                                              .setId(5)
                                              .addLine(ProfileProto.Line.newBuilder().setFunctionId(10).setLine(3))
                                              .addLine(ProfileProto.Line.newBuilder().setFunctionId(11).setLine(4))
                                              .addLine(ProfileProto.Line.newBuilder().setFunctionId(-1).setLine(5))
                                              .addLine(ProfileProto.Line.newBuilder()
                                                                       .setFunctionId(Long.MAX_VALUE)
                                                                       .setLine(6))
                                              .addLine(ProfileProto.Line.newBuilder().setFunctionId(12).setLine(8)))
            .build();

        assertEquals(
            "unknown:3;unknown:4;unknown:5;unknown:6;unknown:8",
            PprofParser.resolveSignature(5, profile)
        );
    }

    @Test
    public void resolveSignatureHandlesInvalidLocationIds() {
        ProfileProto.Profile profile = ProfileProto.Profile.newBuilder()
            .addStringTable("")
            .addStringTable("main")
            .addFunction(ProfileProto.Function.newBuilder().setId(10).setName(1))
            .addLocation(ProfileProto.Location.newBuilder()
                                              .setId(5)
                                              .addLine(ProfileProto.Line.newBuilder()
                                                                       .setFunctionId(10)
                                                                       .setLine(7)))
            .build();

        assertEquals(PprofParser.UNKNOWN_SIGNATURE, PprofParser.resolveSignature(-1, profile));
        assertEquals(
            PprofParser.UNKNOWN_SIGNATURE,
            PprofParser.resolveSignature(Long.MAX_VALUE, profile)
        );
    }

    @Test
    public void buildConvertsDeepTreeIteratively() {
        int depth = 20_000;
        ProfileProto.Profile.Builder profile = ProfileProto.Profile.newBuilder()
            .addStringTable("")
            .addStringTable("leaf")
            .addFunction(ProfileProto.Function.newBuilder().setId(1).setName(1))
            .addLocation(ProfileProto.Location.newBuilder()
                                              .setId(1)
                                              .addLine(ProfileProto.Line.newBuilder().setFunctionId(1).setLine(1)));
        ProfileProto.Sample.Builder sample = ProfileProto.Sample.newBuilder();
        for (int i = 0; i < depth; i++) {
            sample.addLocationId(1);
        }
        profile.addSample(sample);

        FrameTree tree = new FrameTreeBuilder(profile.build()).build();
        FrameTree current = tree;
        int actualDepth = 0;
        while (!current.getChildren().isEmpty()) {
            current = current.getChildren().get(0);
            actualDepth++;
        }
        assertEquals(depth, actualDepth);
        assertEquals(1, tree.getTotal());
    }

    @Test
    public void parseSegmentsHandlesNonContiguousAndOutOfRangeIds() {
        ProfileProto.Profile profile = ProfileProto.Profile.newBuilder()
            .addStringTable("")
            .addStringTable("main")
            .addStringTable("worker")
            .addStringTable("segment_id")
            .addStringTable("seg-1")
            .addFunction(ProfileProto.Function.newBuilder().setId(100).setName(1))
            .addFunction(ProfileProto.Function.newBuilder().setId(200).setName(2))
            .addLocation(ProfileProto.Location.newBuilder()
                                              .setId(100)
                                              .addLine(ProfileProto.Line.newBuilder()
                                                                       .setFunctionId(100)
                                                                       .setLine(10)))
            .addLocation(ProfileProto.Location.newBuilder()
                                              .setId(200)
                                              .addLine(ProfileProto.Line.newBuilder()
                                                                       .setFunctionId(200)
                                                                       .setLine(20)))
            .addSample(ProfileProto.Sample.newBuilder()
                                          .addLocationId(999)
                                          .addLocationId(200)
                                          .addLocationId(100)
                                          .addLabel(ProfileProto.Label.newBuilder().setKey(3).setStr(4)))
            .build();

        List<PprofSegmentParser.SegmentInfo> segments = PprofSegmentParser.parseSegments(profile);
        assertEquals(1, segments.size());
        assertEquals("seg-1", segments.get(0).getSegmentId());
        assertEquals(
            Arrays.asList("main:10", "worker:20", PprofParser.UNKNOWN_SIGNATURE),
            segments.get(0).getStack()
        );
        assertEquals(
            Arrays.asList("main:10", "worker:20", PprofParser.UNKNOWN_SIGNATURE),
            PprofSegmentParser.extractStackFromSample(profile.getSample(0), profile)
        );
        assertEquals(
            Arrays.asList("main:10", "worker:20", PprofParser.UNKNOWN_SIGNATURE),
            PprofSegmentParser.extractStackFromSample(
                profile.getSample(0),
                profile,
                PprofParser.buildLocationMap(profile),
                PprofParser.buildFunctionMap(profile)
            )
        );
    }

    private static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
            gzip.write(data);
        }
        return output.toByteArray();
    }
}
