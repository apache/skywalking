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
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;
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

    private static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
            gzip.write(data);
        }
        return output.toByteArray();
    }
}
