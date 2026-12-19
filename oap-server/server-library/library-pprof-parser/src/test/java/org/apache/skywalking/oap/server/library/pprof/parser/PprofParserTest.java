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
        assertEquals(profile, PprofParser.parseProfile(gzipped, 1024));
        assertEquals(profile, PprofParser.parseProfile(new ByteArrayInputStream(gzipped), 1024));
    }

    @Test
    public void rejectPayloadLargerThanLimit() {
        IOException exception = assertThrows(
            IOException.class, () -> PprofParser.parseProfile(new byte[16], 10));
        assertTrue(exception.getMessage().contains("exceeds"));
    }

    @Test
    public void rejectGzipExpansionLargerThanLimit() throws IOException {
        byte[] gzipped = gzip(new byte[4096]);
        assertTrue(gzipped.length < 128);

        IOException exception = assertThrows(
            IOException.class, () -> PprofParser.parseProfile(gzipped, 128));
        assertTrue(exception.getMessage().contains("exceeds"));
    }

    @Test
    public void rejectInvalidLimit() {
        assertThrows(IOException.class, () -> PprofParser.parseProfile(new byte[1], 0));
    }

    private static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
            gzip.write(data);
        }
        return output.toByteArray();
    }
}
