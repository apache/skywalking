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

import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ConfigYamlLoaderTest {
    @Test
    public void shouldLoadValidYaml() {
        final Map<String, String> config = load("user: a\npassword: b\n");
        assertEquals(Map.of("user", "a", "password", "b"), config);
        assertNull(load(""));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "a: s3cret", "@s3cret", "*s3cret", "!s3cret", "!s3cret!x y", "'s3cret", "\"s3cret\\q\"", "[s3cret", "{s3cret", "s3cret\n  b: c"
    })
    public void shouldNotQuoteTheConfiguration(final String password) {
        final YAMLException e = assertThrows(YAMLException.class, () -> load("user: a\npassword: " + password + "\n"));

        final StringWriter logged = new StringWriter();
        e.printStackTrace(new PrintWriter(logged, true));
        assertFalse(logged.toString().contains("s3cret"), logged.toString());
        assertTrue(e.getMessage().startsWith("test.yml is not valid YAML at line "), e.getMessage());
    }

    /**
     * SnakeYAML reports these without a position, and some of them not with an exception of its own.
     */
    @ParameterizedTest
    @ValueSource(strings = {"!!timestamp s3cret", "!!int s3cret", "!!float s3cret"})
    public void shouldNotQuoteAValueThatDoesNotFitItsTag(final String password) {
        final Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        final YAMLException e = assertThrows(YAMLException.class, () -> ConfigYamlLoader.load(
            yaml, new StringReader("user: a\npassword: " + password + "\n"), Object.class, "test.yml"));

        final StringWriter logged = new StringWriter();
        e.printStackTrace(new PrintWriter(logged, true));
        assertFalse(logged.toString().contains("s3cret"), logged.toString());
        assertTrue(e.getMessage().startsWith("test.yml is not valid YAML ("), e.getMessage());
    }

    @Test
    public void shouldNameACharacterThatIsNotAllowed() {
        final YAMLException e = assertThrows(YAMLException.class, () -> load("user: \u0007\npassword: s3cret\n"));
        assertTrue(e.toString().contains("(0x7)") && e.toString().contains("position 6"), e.toString());
        assertFalse(e.toString().contains("s3cret"), e.toString());
    }

    @Test
    public void shouldNameThePlaceAndTheProblem() {
        assertEquals(
            "test.yml is not valid YAML at line 2, column 12: mapping values are not allowed here. "
                + "The text there is not shown, as it can hold a secret.",
            assertThrows(YAMLException.class, () -> load("user: a\npassword: a: b\n")).getMessage()
        );
    }

    private static Map<String, String> load(final String content) {
        return ConfigYamlLoader.load(new Yaml(), new StringReader(content), Map.class, "test.yml");
    }
}
