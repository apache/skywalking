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
 */

package org.apache.skywalking.oap.server.library.util;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class ResourceUtilsTest {

    @Test
    public void shouldResolveEncodedResourcePaths() throws FileNotFoundException {
        String directory = "rules + example";
        File file = ResourceUtils.getPath(directory + "/sample.txt").toFile();
        assertEquals(directory, file.getParentFile().getName());
        assertArrayEquals(new File[] {file}, ResourceUtils.getPathFiles(directory));
        assertEquals(List.of(file), ResourceUtils.getDirectoryFilesRecursive(directory, 0));
    }

    @Test
    public void shouldThrowWhenResourceNotFound() {
        assertThrows(FileNotFoundException.class, () -> ResourceUtils.read("/not-existed"));
    }

    @Test
    public void testGetPathFilesSuccess() throws FileNotFoundException {
        final File[] files = ResourceUtils.getPathFiles("testdata");
        assertNotNull(files);
        assertEquals(1, files.length);
    }

    @Test
    public void testGetPathFilesNotFound() {
        assertThrows(FileNotFoundException.class, () -> ResourceUtils.getPathFiles("doesn't exist"));
    }
}
