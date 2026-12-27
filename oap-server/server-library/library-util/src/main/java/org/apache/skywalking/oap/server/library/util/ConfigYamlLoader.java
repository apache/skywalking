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

import java.io.Reader;
import java.util.Set;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.Mark;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.reader.ReaderException;

/**
 * Loads a YAML configuration that can hold secrets, such as passwords, tokens and webhook URLs, without quoting it in
 * the error.
 */
public class ConfigYamlLoader {
    /**
     * The problems SnakeYAML reports with a fixed text. Its other ones quote the configuration, some of them a whole
     * value.
     */
    private static final Set<String> FIXED_PROBLEMS = Set.of(
        "mapping values are not allowed here",
        "mapping keys are not allowed here",
        "sequence entries are not allowed here",
        "could not find expected ':'",
        "found unexpected end of stream",
        "found unexpected document separator"
    );

    /**
     * @param yaml   the parser to use
     * @param reader the configuration
     * @param type   the type of the root
     * @param source the name of the configuration, for the error
     * @param <T>    the type to return
     * @return the parsed configuration, or null if it is empty
     * @throws YAMLException if the configuration is not valid YAML. It has the line and the column, if known, but,
     *                       unlike the exception of SnakeYAML, not the text there, because the callers log it.
     */
    public static <T> T load(final Yaml yaml,
                             final Reader reader,
                             final Class<? super T> type,
                             final String source) {
        try {
            return yaml.loadAs(reader, type);
        } catch (ReaderException e) {
            // Has only the position and the one character that is not allowed.
            throw e;
        } catch (RuntimeException e) {
            // Without the cause, which would be logged with it. A value that doesn't fit its tag, such as !!int, fails
            // with an exception that is not from SnakeYAML and quotes the value.
            throw new YAMLException(describe(e, source));
        }
    }

    private static String describe(final RuntimeException e, final String source) {
        final StringBuilder message = new StringBuilder(source).append(" is not valid YAML");
        if (e instanceof MarkedYAMLException) {
            final MarkedYAMLException marked = (MarkedYAMLException) e;
            final Mark mark = marked.getProblemMark();
            if (mark != null) {
                message.append(" at line ").append(mark.getLine() + 1)
                       .append(", column ").append(mark.getColumn() + 1);
            }
            if (FIXED_PROBLEMS.contains(marked.getProblem())) {
                message.append(": ").append(marked.getProblem());
            }
        } else {
            message.append(" (").append(e.getClass().getSimpleName()).append(")");
        }
        return message.append(". The text there is not shown, as it can hold a secret.").toString();
    }
}
