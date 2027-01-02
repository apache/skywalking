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

package org.apache.skywalking.oap.server.library.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MultipleFilesChangeMonitorRotationDeleteTest {
    @Test
    void simultaneousUpdatesToTwoFilesAreBothDeliveredInOneNotification(@TempDir Path dir) throws IOException {
        final Path certFile = dir.resolve("tls.crt");
        final Path keyFile = dir.resolve("tls.key");
        final byte[] certV1 = "cert-v1".getBytes(StandardCharsets.UTF_8);
        final byte[] keyV1 = "key-v1".getBytes(StandardCharsets.UTF_8);
        Files.write(certFile, certV1);
        Files.write(keyFile, keyV1);
        Files.setLastModifiedTime(certFile, FileTime.fromMillis(1_700_000_000_000L));
        Files.setLastModifiedTime(keyFile, FileTime.fromMillis(1_700_000_000_000L));

        final List<List<byte[]>> notifications = new ArrayList<>();
        final MultipleFilesChangeMonitor monitor = new MultipleFilesChangeMonitor(
            0, contents -> notifications.add(new ArrayList<>(contents)),
            certFile.toString(), keyFile.toString());

        monitor.checkAndNotify();
        assertEquals(1, notifications.size());
        assertArrayEquals(certV1, notifications.get(0).get(0));
        assertArrayEquals(keyV1, notifications.get(0).get(1));

        final byte[] certV2 = "cert-v2".getBytes(StandardCharsets.UTF_8);
        final byte[] keyV2 = "key-v2".getBytes(StandardCharsets.UTF_8);
        Files.write(certFile, certV2);
        Files.write(keyFile, keyV2);
        Files.setLastModifiedTime(certFile, FileTime.fromMillis(1_700_000_010_000L));
        Files.setLastModifiedTime(keyFile, FileTime.fromMillis(1_700_000_010_000L));

        monitor.checkAndNotify();
        assertEquals(2, notifications.size());
        assertArrayEquals(certV2, notifications.get(1).get(0));
        assertArrayEquals(keyV2, notifications.get(1).get(1));

        // No redundant second notification when nothing else changed.
        monitor.checkAndNotify();
        assertEquals(2, notifications.size());
    }

    @Test
    void deletedFileNotifiesNullAndIdenticalRecreationNotifiesAgain(@TempDir Path dir) throws IOException {
        final Path watched = dir.resolve("ca.crt");
        final byte[] content = "ca-v1".getBytes(StandardCharsets.UTF_8);
        Files.write(watched, content);
        Files.setLastModifiedTime(watched, FileTime.fromMillis(1_700_000_000_000L));

        final List<byte[]> received = new ArrayList<>();
        final MultipleFilesChangeMonitor monitor = new MultipleFilesChangeMonitor(
            0, contents -> received.add(contents.get(0)), watched.toString());

        monitor.checkAndNotify();
        assertEquals(1, received.size());
        assertArrayEquals(content, received.get(0));

        Files.delete(watched);
        monitor.checkAndNotify();
        assertEquals(2, received.size());
        assertNull(received.get(1));

        Files.write(watched, content);
        Files.setLastModifiedTime(watched, FileTime.fromMillis(1_700_000_020_000L));
        monitor.checkAndNotify();
        assertEquals(3, received.size());
        assertArrayEquals(content, received.get(2));
    }
}
