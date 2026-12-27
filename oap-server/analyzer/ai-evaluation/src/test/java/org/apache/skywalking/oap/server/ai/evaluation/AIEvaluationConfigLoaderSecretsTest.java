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

package org.apache.skywalking.oap.server.ai.evaluation;

import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import org.apache.skywalking.oap.server.library.util.ResourceUtils;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.yaml.snakeyaml.error.YAMLException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockStatic;

class AIEvaluationConfigLoaderSecretsTest {
    @Test
    void shouldNotQuoteTheConfigurationInTheError() {
        try (MockedStatic<ResourceUtils> resources = mockStatic(ResourceUtils.class)) {
            resources.when(() -> ResourceUtils.read("ai-evaluation.yml"))
                     .thenReturn(new StringReader("judge:\n  api-key: a: s3cret\n"));

            final YAMLException e = assertThrows(
                YAMLException.class, () -> new AIEvaluationConfigLoader().load(new AIEvaluationConfig()));

            final StringWriter logged = new StringWriter();
            e.printStackTrace(new PrintWriter(logged, true));
            assertFalse(logged.toString().contains("s3cret"), logged.toString());
            assertTrue(
                e.getMessage().startsWith("ai-evaluation.yml is not valid YAML at line 2, column 13"), e.getMessage());
        }
    }
}
