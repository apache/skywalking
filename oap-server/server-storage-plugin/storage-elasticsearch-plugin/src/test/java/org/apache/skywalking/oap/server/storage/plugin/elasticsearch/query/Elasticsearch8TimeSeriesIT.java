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

package org.apache.skywalking.oap.server.storage.plugin.elasticsearch.query;

import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.ElasticSearchQueryITSupport;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.ElasticSearchQueryITSupport.Mode;
import org.apache.skywalking.oap.server.storage.plugin.elasticsearch.base.HistoryDeleteEsDAOITBase;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The storage ITs on Elasticsearch 8, with the metrics stored in time series indices, on one server for every nested
 * IT.
 */
@Tag("slow")
@Tag("elastic-it")
@Testcontainers
public class Elasticsearch8TimeSeriesIT {
    @Container
    private static final ElasticsearchContainer SERVER = ElasticSearchQueryITSupport.elasticsearch("8.18.8");
    private static final Mode MODE = Mode.TIME_SERIES;

    @Nested
    class HistoryDelete extends HistoryDeleteEsDAOITBase {
        HistoryDelete() {
            super(SERVER, MODE);
        }
    }

    @Nested
    class Metadata extends MetadataQueryITBase {
        Metadata() {
            super(SERVER, MODE);
        }
    }

    @Nested
    class Metrics extends MetricsQueryITBase {
        Metrics() {
            super(SERVER, MODE);
        }
    }

    @Nested
    class MetricsPersistence extends MetricsPersistenceITBase {
        MetricsPersistence() {
            super(SERVER, MODE);
        }
    }

    @Nested
    class TimeSeriesIndex extends TimeSeriesIndexITBase {
        TimeSeriesIndex() {
            super(SERVER, MODE);
        }
    }

    @Nested
    class Topology extends TopologyQueryITBase {
        Topology() {
            super(SERVER, MODE);
        }
    }
}
