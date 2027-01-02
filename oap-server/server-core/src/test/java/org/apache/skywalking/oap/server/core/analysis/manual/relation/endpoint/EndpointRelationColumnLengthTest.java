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

package org.apache.skywalking.oap.server.core.analysis.manual.relation.endpoint;

import org.apache.skywalking.oap.server.core.CoreModuleConfig;
import org.apache.skywalking.oap.server.core.analysis.IDManager;
import org.apache.skywalking.oap.server.core.storage.annotation.Column;
import org.apache.skywalking.oap.server.core.storage.annotation.SQLDatabase;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A JDBC database refuses a value that is longer than its column. The endpoint columns of the relation hold endpoint
 * IDs, so they have to hold the ID of the longest service and endpoint names that the default settings let through.
 */
public class EndpointRelationColumnLengthTest {
    @Test
    public void endpointColumnsHoldTheLongestEndpointIdOfTheDefaultNameLimits() throws Exception {
        final CoreModuleConfig config = new CoreModuleConfig();
        final String endpointId = IDManager.EndpointID.buildId(
            IDManager.ServiceID.buildId("s".repeat(config.getServiceNameMaxLength()), true),
            "e".repeat(config.getEndpointNameMaxLength())
        );

        for (final String field : new String[] {"sourceEndpoint", "destEndpoint"}) {
            final int length = EndpointRelationServerSideMetrics.class.getDeclaredField(field)
                                                                      .getAnnotation(Column.class)
                                                                      .length();
            assertTrue(
                length >= endpointId.length(),
                field + " holds " + length + " characters, an endpoint ID has up to " + endpointId.length()
            );
        }
    }

    /**
     * The JDBC storage creates no index of its own for a column of 256 characters or more, and the topology of an
     * endpoint is queried by these two columns.
     */
    @Test
    public void endpointColumnsHaveAnIndexWithTheTimeBucket() throws Exception {
        for (final String field : new String[] {"sourceEndpoint", "destEndpoint"}) {
            final SQLDatabase.CompositeIndex index =
                EndpointRelationServerSideMetrics.class.getDeclaredField(field)
                                                       .getAnnotation(SQLDatabase.CompositeIndex.class);
            assertNotNull(index, field + " has no index");
            assertArrayEquals(new String[] {EndpointRelationServerSideMetrics.TIME_BUCKET}, index.withColumns());
        }
    }
}
