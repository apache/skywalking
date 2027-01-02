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

package org.apache.skywalking.oap.server.core.config.group.openapi;

import org.apache.skywalking.oap.server.core.config.group.EndpointNameGrouping;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;

public class EndpointGroupingRuleReader4OpenapiTest {

    @Test
    public void testReadingRule() throws IOException {

        EndpointGroupingRuleReader4Openapi reader = new EndpointGroupingRuleReader4Openapi("openapi-definitions");
        EndpointGroupingRule4Openapi rule = reader.read();
        EndpointNameGrouping nameGrouping = new EndpointNameGrouping();
        nameGrouping.setEndpointGroupingRule4Openapi(rule);

        //default x-sw-service-name x-sw-endpoint-name-match-rule and x-sw-endpoint-name-format
        // test direct lookup
        String endpointName = nameGrouping.format("serviceA", "GET:/products")._1();
        Assertions.assertEquals("GET:/products", endpointName);

        endpointName = nameGrouping.format("serviceA", "GET:/products/123")._1();
        Assertions.assertEquals("GET:/products/{id}", endpointName);

        endpointName = nameGrouping.format("serviceA", "GET:/products/123/abc/ef")._1();
        Assertions.assertEquals("GET:/products/123/abc/ef", endpointName);

        endpointName = nameGrouping.format("serviceA", "GET:/products/123/relatedProducts")._1();
        Assertions.assertEquals("GET:/products/{id}/relatedProducts", endpointName);

        endpointName = nameGrouping.format("serviceA", "GET:/products/1/relatedProducts")._1();
        Assertions.assertEquals("GET:/products/{id}/relatedProducts", endpointName);

        //test custom x-sw-service-name same x-sw-endpoint-name-match-rule and x-sw-endpoint-name-format
        endpointName = nameGrouping.format("serviceA-1", "POST:/customer")._1();
        Assertions.assertEquals("POST:/customer", endpointName);

        endpointName = nameGrouping.format("serviceA-1", "<GET>:/customers/1")._1();
        Assertions.assertEquals("<GET>:/customers/{id}", endpointName);

        //test different x-sw-endpoint-name-match-rule and x-sw-endpoint-name-format
        endpointName = nameGrouping.format("serviceB", "GET:/products")._1();
        Assertions.assertEquals("/products:<GET>", endpointName);

        endpointName = nameGrouping.format("serviceB", "GET:/products/asia/cn")._1();
        Assertions.assertEquals("/products/{region}/{country}:<GET>", endpointName);

        //test match priority, not match /products/{region}/{country}:<GET>
        endpointName = nameGrouping.format("serviceB", "GET:/products/12/relatedProducts")._1();
        Assertions.assertEquals("/products/{id}/relatedProducts:<GET>", endpointName);

        //test not match, return the origin
        endpointName = nameGrouping.format("serviceA", "GET:/products/")._1();
        Assertions.assertNotEquals("GET:/products", endpointName);

        endpointName = nameGrouping.format("serviceA", "GET:/products/123/")._1();
        Assertions.assertEquals("GET:/products/123/", endpointName);

        endpointName = nameGrouping.format("serviceC", "GET:/products/123")._1();
        Assertions.assertEquals("GET:/products/123", endpointName);

        endpointName = nameGrouping.format("serviceA", "GET:/products/1/ratings/123")._1();
        Assertions.assertEquals("GET:/products/1/ratings/123", endpointName);

        endpointName = nameGrouping.format("serviceA-1", "<GET>:/customers/1/123")._1();
        Assertions.assertEquals("<GET>:/customers/1/123", endpointName);

        endpointName = nameGrouping.format("serviceB", "/products/:<GET>")._1();
        Assertions.assertEquals("/products/:<GET>", endpointName);

        endpointName = nameGrouping.format("serviceB", "{GET}:/products")._1();
        Assertions.assertEquals("{GET}:/products", endpointName);

        endpointName = nameGrouping.format("serviceB", "/products/1/2/3:<GET>")._1();
        Assertions.assertEquals("/products/1/2/3:<GET>", endpointName);

    }

    @Test
    public void testVariableInFirstLevel() {
        final EndpointNameGrouping nameGrouping = groupingOf(
            "", "/{tenant}", "/{tenant}/orders/{id}", "/v{version}/users/{id}", "/v1/health/{node}", "/products/{id}",
            "/products/{region}/{country}", "/{tenant}/stock/{id}", "/{tenant}/stock/total");

        assertFormat(nameGrouping, "GET:/acme", "GET:/{tenant}");
        assertFormat(nameGrouping, "GET:/acme/orders/123", "GET:/{tenant}/orders/{id}");
        assertFormat(nameGrouping, "GET:/v2/users/123", "GET:/v{version}/users/{id}");

        // the first level is also the one of other rules
        assertFormat(nameGrouping, "GET:/products", "GET:/{tenant}");
        assertFormat(nameGrouping, "GET:/v1/users/123", "GET:/v{version}/users/{id}");
        assertFormat(nameGrouping, "GET:/v1/health/node-a", "GET:/v1/health/{node}");
        assertFormat(nameGrouping, "GET:/products/123", "GET:/products/{id}");
        assertFormat(nameGrouping, "GET:/products/asia/cn", "GET:/products/{region}/{country}");

        // the path with fewer variables is matched first
        assertFormat(nameGrouping, "GET:/acme/stock/total", "GET:/{tenant}/stock/total");
        assertFormat(nameGrouping, "GET:/products/stock/total", "GET:/{tenant}/stock/total");

        // of the paths with as many variables, the longest one is matched
        assertFormat(nameGrouping, "GET:/products/orders/123", "GET:/products/{region}/{country}");

        // no rule fits
        assertFormat(nameGrouping, "GET:/", "GET:/");
        assertFormat(nameGrouping, "GET:/acme/", "GET:/acme/");
        assertFormat(nameGrouping, "GET:/acme/orders", "GET:/acme/orders");
        assertFormat(nameGrouping, "GET:/acme/users/123", "GET:/acme/users/123");
        assertFormat(nameGrouping, "POST:/acme/orders/123", "POST:/acme/orders/123");
        assertFormat(nameGrouping, "org.apache.Orders.find()", "org.apache.Orders.find()");
    }

    @Test
    public void testVariableInFirstLevelOfTheOnlyPath() {
        final EndpointNameGrouping nameGrouping = groupingOf("", "/{tenant}/orders/{id}");

        assertFormat(nameGrouping, "GET:/acme/orders/123", "GET:/{tenant}/orders/{id}");
        assertFormat(nameGrouping, "GET:/acme", "GET:/acme");
    }

    @Test
    public void testVariableInFirstLevelWithCustomMatchRule() {
        final EndpointNameGrouping nameGrouping = groupingOf(
            "x-sw-endpoint-name-match-rule: \"${PATH}:<${METHOD}>\"\n", "/{tenant}", "/{tenant}/orders/{id}", "/products/{id}");

        assertFormat(nameGrouping, "/acme:<GET>", "GET:/{tenant}");
        assertFormat(nameGrouping, "/acme/orders/123:<GET>", "GET:/{tenant}/orders/{id}");
        assertFormat(nameGrouping, "/products/orders/123:<GET>", "GET:/{tenant}/orders/{id}");
        assertFormat(nameGrouping, "/products/123:<GET>", "GET:/products/{id}");
        assertFormat(nameGrouping, "/acme/orders/123:<POST>", "/acme/orders/123:<POST>");
    }

    private static EndpointNameGrouping groupingOf(final String extensions, final String... paths) {
        final StringBuilder definition = new StringBuilder("openapi: 3.0.0\n").append(extensions).append("paths:\n");
        for (final String path : paths) {
            definition.append("  ").append(path).append(":\n    get:\n      summary: test\n");
        }
        final EndpointNameGrouping nameGrouping = new EndpointNameGrouping();
        nameGrouping.setEndpointGroupingRule4Openapi(
            new EndpointGroupingRuleReader4Openapi(Map.of("serviceA.api", definition.toString())).read());
        return nameGrouping;
    }

    private static void assertFormat(final EndpointNameGrouping nameGrouping, final String endpointName, final String expected) {
        Assertions.assertEquals(expected, nameGrouping.format("serviceA", endpointName)._1());
    }
}
