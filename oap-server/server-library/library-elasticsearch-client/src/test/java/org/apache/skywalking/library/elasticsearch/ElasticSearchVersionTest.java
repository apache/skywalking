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

package org.apache.skywalking.library.elasticsearch;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ElasticSearchVersionTest {
    @Test
    public void comparesVersions() {
        final ElasticSearchVersion es84 = ElasticSearchVersion.of("ElasticSearch", "8.4.3");
        final ElasticSearchVersion es85 = ElasticSearchVersion.of("ElasticSearch", "8.5.0");
        final ElasticSearchVersion es88 = ElasticSearchVersion.of("ElasticSearch", "8.8.2");
        final ElasticSearchVersion es89 = ElasticSearchVersion.of("ElasticSearch", "8.9.0");
        final ElasticSearchVersion es93 = ElasticSearchVersion.of("ElasticSearch", "9.3.0");
        final ElasticSearchVersion es94 = ElasticSearchVersion.of("ElasticSearch", "9.4.0");
        final ElasticSearchVersion openSearch3 = ElasticSearchVersion.of("OpenSearch", "3.1.0");

        assertTrue(es84.isEarlierThan(8, 5));
        assertFalse(es85.isEarlierThan(8, 5));
        assertTrue(es88.isEarlierThan(8, 9));
        assertFalse(es89.isEarlierThan(8, 9));
        assertTrue(es89.isEarlierThan(9, 4));
        assertTrue(es93.isEarlierThan(9, 4));
        assertFalse(es93.isEarlierThan(8, 9));
        assertFalse(es94.isEarlierThan(9, 4));
        assertTrue(openSearch3.isEarlierThan(8, 9));
    }

    @Test
    public void tellsOpenSearchFromElasticsearchOfTheSameVersion() {
        assertTrue(ElasticSearchVersion.of("OpenSearch", "8.16.0").isOpenSearch());
        assertTrue(ElasticSearchVersion.of("opensearch", "9.6.0").isOpenSearch());
        assertFalse(ElasticSearchVersion.of("ElasticSearch", "8.16.0").isOpenSearch());
    }
}
