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

package org.apache.skywalking.oap.server.dsl.tester.mal;

import com.google.common.collect.ImmutableMap;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.Sample;
import org.apache.skywalking.oap.meter.analyzer.v2.dsl.SampleFamilyBuilder;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PostgreSQLIdleSessionsTest {
    private static final Pattern STATE_FILTER = Pattern.compile("tagMatch\\('state','([^']+)'\\)");
    private static final String RULES = "oap-server/server-starter/src/main/resources/otel-rules/postgresql";

    @Test
    void includesSessionsIdleAfterAnAbortedTransaction() throws Exception {
        Path rules = Path.of(RULES);
        if (!Files.isDirectory(rules)) {
            rules = Path.of("../../..").resolve(RULES);
        }

        for (String file : new String[] {"postgresql-service.yaml", "postgresql-instance.yaml"}) {
            final String idleRule = Files.readAllLines(rules.resolve(file)).stream()
                .filter(line -> line.contains("pg_stat_activity_count") && line.contains("aborted"))
                .findFirst()
                .orElseThrow();
            final Matcher matcher = STATE_FILTER.matcher(idleRule);
            assertTrue(matcher.find(), file);

            final Sample[] selected = SampleFamilyBuilder.newBuilder(new Sample[] {
                sample("idle", 100),
                sample("idle in transaction", 20),
                sample("idle in transaction (aborted)", 7),
                sample("active", 100)
            }).build().tagMatch(new String[] {"state", matcher.group(1)}).samples;

            assertEquals(Set.of("idle", "idle in transaction", "idle in transaction (aborted)"),
                Arrays.stream(selected).map(sample -> sample.getLabels().get("state")).collect(Collectors.toSet()),
                file);
            assertEquals(127, Arrays.stream(selected).mapToDouble(Sample::getValue).sum(), 0, file);
        }
    }

    private static Sample sample(String state, double value) {
        return Sample.builder()
            .name("pg_stat_activity_count")
            .labels(ImmutableMap.of("state", state))
            .value(value)
            .build();
    }
}
